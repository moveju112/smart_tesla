package com.wemade.teslamacro.data.poll

import com.wemade.teslamacro.data.charge.isWithinStealthChargeWindow
import com.wemade.teslamacro.data.charge.stealthChargeNeedsConnection
import com.wemade.teslamacro.data.macro.RuleStore
import com.wemade.teslamacro.data.settings.AppSettings
import com.wemade.teslamacro.data.settings.DeviceMode
import com.wemade.teslamacro.data.settings.SettingsStore
import com.wemade.teslamacro.domain.gateway.LinkState
import com.wemade.teslamacro.domain.gateway.VehicleConnectionUnavailableException
import com.wemade.teslamacro.domain.gateway.VehicleGateway
import com.wemade.teslamacro.domain.macro.ActionStep
import com.wemade.teslamacro.domain.macro.Condition
import com.wemade.teslamacro.domain.macro.ConditionEvaluator
import com.wemade.teslamacro.domain.macro.GeoPoint
import com.wemade.teslamacro.domain.macro.MacroRule
import com.wemade.teslamacro.domain.macro.Trigger
import com.wemade.teslamacro.domain.model.Signal
import com.wemade.teslamacro.domain.macro.MacroEngine
import com.wemade.teslamacro.domain.macro.MacroRunner
import com.wemade.teslamacro.domain.macro.Reading
import com.wemade.teslamacro.domain.macro.TimeContext
import com.wemade.teslamacro.domain.macro.WeatherForecast
import com.wemade.teslamacro.domain.macro.describe
import com.wemade.teslamacro.domain.model.ShiftState
import com.wemade.teslamacro.domain.model.StateCategory
import com.wemade.teslamacro.domain.model.VehicleSnapshot
import com.wemade.teslamacro.domain.model.overlay
import kotlinx.coroutines.async
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Calendar

/** 착석의 실제 조회 시작 시각을 전달해 다른 조회 지연을 신선한 응답으로 오인하지 않는다. */
data class VehiclePresenceObservation(val present: Boolean, val observedAt: Long)

/**
 * 차량 상태를 주기적으로 읽어 매크로 엔진에 먹인다.
 *
 * 폴링 전략이 이 프로젝트의 성패를 가른다.
 * - 평상시: VCSEC(body-controller)만 저빈도로 본다. 인포테인먼트를 안 건드리니 차가 계속 잔다
 * - 사건 발생(문/탑승 변화): 짧은 시간 동안 필요한 카테고리를 집중 폴링한다
 *
 * 항상 전체를 고빈도로 읽으면 차가 잠들지 못해 방전된다.
 */
class StatePoller(
    private val gateway: VehicleGateway,
    private val ruleStore: RuleStore,
    private val settingsStore: SettingsStore,
    private val runner: MacroRunner,
    /** 러너의 조건 대기가 참조하는 최신 상태 */
    private val latestReading: MutableStateFlow<Reading?> = MutableStateFlow(null),
    private val engine: MacroEngine = MacroEngine(),
    private val now: () -> Long = System::currentTimeMillis,
    /** 태블릿 위치. "출발지 근처" 조건을 쓰는 매크로가 있을 때만 호출된다 */
    private val locationReader: suspend () -> GeoPoint? = { null },
    /** 오늘 예보. 예보 조건을 쓰는 매크로가 있을 때만, 한 시간에 한 번 호출된다 */
    private val forecastReader: suspend (GeoPoint, Long) -> WeatherForecast? = { _, _ -> null },
    /** 15분 단위 충전 전류 그래프의 원본. 없으면 기록만 안 남고 폴링은 그대로 돈다 */
    private val chargeHistory: com.wemade.teslamacro.data.charge.ChargeHistoryStore? = null,
    private val vehicleHistory: com.wemade.teslamacro.data.history.VehicleHistoryStore? = null,
    private val historyIsRealVehicle: () -> Boolean = { false },
    private val presenceClock: () -> Long = android.os.SystemClock::elapsedRealtime,
) {
    private var job: Job? = null

    @Volatile
    private var vehiclePowerConnected = false

    /** 요청별 토큰을 비교해 이전 전원 연결의 늦은 응답이 새 확인 창을 끝내지 못하게 한다. */
    private val vehiclePowerWakeCheck =
        java.util.concurrent.atomic.AtomicReference<VehiclePowerWakeCheck?>(null)

    /** 거치 기기의 목적지 수신만 확인 창 사이에 휴지 시간을 두고 복구한다. */
    private val destinationRecoveryAt = java.util.concurrent.atomic.AtomicLong(0L)

    /** 착석 없이 끝난 연속 확인 창 수. 휴지 길이를 정하고 전원 변화·착석 확인에서 초기화한다. */
    private val destinationRecoveryStreak = java.util.concurrent.atomic.AtomicInteger(0)

    /** 사용자가 끊기 버튼을 누르면 다음 명시적 사용 전까지 자동 재연결을 막는다. */
    private val manualConnectionPause = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 같은 연결 정책을 폴링마다 반복 기록하지 않기 위한 마지막 판정값 */
    @Volatile
    private var lastConnectionDecision: VehicleConnectionDecision? = null

    @Volatile
    private var appVisible = false

    /** 짧은 전원 출렁임과 실제 하차 후 재탑승을 가르는 전원 해제 시작 시각 */
    private val vehiclePowerDisconnectedAt = java.util.concurrent.atomic.AtomicLong(0L)

    /** 충분히 오래 꺼졌다 켜진 뒤 첫 신선한 VCSEC 응답은 새 탑승 세션으로 본다 */
    private val resetBoardingSession = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 빅스비처럼 화면 밖에서 연결을 빌려 쓰는 요청 수 */
    private val commandConnections = java.util.concurrent.atomic.AtomicInteger(0)
    private val destinationChecks = java.util.concurrent.atomic.AtomicInteger(0)
    private val destinationCheckMutex = Mutex()

    private val historyDriveObservation = java.util.concurrent.atomic.AtomicReference<Pair<String, VehicleSnapshot>?>(null)

    private val _snapshot = MutableStateFlow(VehicleSnapshot.Empty)
    val snapshot: StateFlow<VehicleSnapshot> = _snapshot.asStateFlow()

    /** 신선한 차량 응답에서 실제 탑승 엣지가 확인될 때 한 번만 흐른다 */
    private val boardingChannel = Channel<Unit>(Channel.CONFLATED)
    val boardingEvents: Flow<Unit> = boardingChannel.receiveAsFlow()

    /** 병합된 옛 스냅샷이 아닌 이번 VCSEC 응답의 탑승값만 주행 음성 게이트에 전달한다. */
    private val _freshPresence = MutableSharedFlow<VehiclePresenceObservation>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val freshPresence: Flow<VehiclePresenceObservation> = _freshPresence.asSharedFlow()
    private val _freshDrive = MutableSharedFlow<ShiftState>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val freshDrive: Flow<ShiftState> = _freshDrive.asSharedFlow()
    @Volatile private var destinationReceptionActive = false

    /**
     * 주차가 시작된 시각과 그때 배터리. 타고 있는 동안은 null.
     * 지금 배터리와 견주면 주차 중 소모를 알 수 있다 — 이 앱이 제일 걱정하는 값이다.
     */
    private val _parkStart = MutableStateFlow<Pair<Long, Int?>?>(null)
    val parkStart: StateFlow<Pair<Long, Int?>?> = _parkStart.asStateFlow()

    private val lastFiredAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // 사용자가 다시 켜거나 조건을 고친 매크로의 "항상 감시" 래치 초기화 (편집 -> 엔진)
    fun rearmMacro(ruleId: String) = engine.rearmAlways(ruleId)

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch { loop() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun loop() = coroutineScope {
        val pollScope = this
        // 실행 전에 저장한 기록을 복구하되 시작 도중 들어온 수동 실행 기록은 덮지 않는다.
        settingsStore.macroLastFired().forEach { (id, timestamp) ->
            lastFiredAt.putIfAbsent(id, timestamp.coerceAtMost(now()))
        }
        // 재시작 전 탑승 상태를 읽어 둔다. 신선할 때만 믿는다 —
        // 밤새 꺼져 있던 태블릿의 기록은 그 사이 타고 내렸을 수 있어 의미가 없다
        // 앱이 꺼져 있던 사이의 주차도 이어서 센다
        if (settingsStore.lastPresence()?.first != true) {
            _parkStart.value = settingsStore.parkStart()
        }
        settingsStore.lastPresence()?.let { (present, savedAt) ->
            if (trustedPresence(present, savedAt, now(), PRESENCE_TRUST_MILLIS) != null) {
                presenceBeforeRestart = present
                presenceObservedAt = savedAt
                lastSavedPresence = present
                if (present) {
                    com.wemade.teslable.DiagLog.add(
                        "재시작 전 이미 탑승 중이었음 — 탑승 트리거 헛발동 방지"
                    )
                }
            }
        }

        // 링크가 "살아 있다가" 끊기는 순간 즉시 깨운다 — 안 깨우면 깊은 유휴 잠(최대 120초)을
        // 다 자고서야 끊김을 알아챈다. 시도 실패로 뜨는 Failed(Ready였던 적 없음)에는
        // 반응하지 않아 재연결 백오프를 망가뜨리지 않는다
        launch {
            var last: LinkState? = null
            gateway.linkState.collect { state ->
                if (last is LinkState.Ready && state !is LinkState.Ready) {
                    // 끊긴 순간의 값은 더 이상 사실이 아니다 — 특히 isCharging이 참으로 굳으면
                    // 재연결 순간(전체 읽기 전) 스텔스 충전이 자는 차에 명령을 쏜다
                    _snapshot.update {
                        it.copy(isCharging = null, isUserPresent = null, isLocked = null)
                    }
                    nudge()
                }
                last = state
            }
        }

        // 매크로가 끝난 뒤 남은 연결을 즉시 정리한다.
        // 전원 해제 시점에 실행 중이던 긴 대기 매크로도 마지막 단계까지 연결을 쓸 수 있다
        launch {
            runner.running.collect { running ->
                nudge()
                if (running.isEmpty()) enforceConnectionGuard()
            }
        }

        var previous: Reading? = null
        var lastUnavailableConnectionCheck: VehiclePowerWakeCheck? = null
        var doorLocationRead: Deferred<GeoPoint?>? = null
        var doorLocation: GeoPoint? = null
        var doorLocationReadAt = 0L
        var doorForecastRead: Deferred<WeatherForecast?>? = null
        var doorForecast: WeatherForecast? = null
        var doorForecastReadAt = 0L
        var doorForecastStartedAt = 0L
        var activeUntil = 0L
        var needFullRead = true   // 연결 직후 첫 사이클 — 자동화에 필요한 것만
        // 명령 후 확인 읽기로 요청된 카테고리 — 확인 창(짧게) 동안만 읽는다.
        // 1회 성공에 바로 끝내면 차량이 명령을 아직 반영하기 전의 정상 응답(옛값)으로
        // 낙관 표시가 되돌아간 채 재확인이 없다. 창(10초, 2초 주기 4~5회)이 흡수한다
        var focusCategories = setOf<StateCategory>()
        var focusUntil = 0L
        // 좀비 GATT 워치독: GATT는 "연결됨"인데 차가 전혀 응답하지 않는 상태(밤샘 BT 절전 후 실차 발생).
        // isConnected로는 못 잡아서, 읽기가 사이클 통째로 연속 전멸하면 강제로 끊고 다시 붙는다
        var failStreak = 0

        while (isActive) {
            // 주기 계산용 사이클 시작 시각 — 읽기 소요(실패 시 8초 타임아웃 포함)를
            // 주기에서 빼지 않으면 15초 주기가 읽기 시간만큼 들쭉날쭉해진다 (실차 로그 제보)
            val cycleStart = now()
            val settings = settingsStore.settings.first()
            var wakeCheck = vehiclePowerWakeCheck.get()
            val doorMacroCheck = needsDoorMacroWakeCheck(settings, ruleStore.rules.value)
            if ((settings.deviceMode == DeviceMode.PORTABLE || settings.needsBoardingNavigation || doorMacroCheck) &&
                wakeCheck?.expired(now()) == true
            ) {
                finishPowerWakeCheck(wakeCheck, "60초 확인 시간 종료")
            }
            if (settings.deviceMode == DeviceMode.MOUNTED && settings.destinationReceiveEnabled &&
                settings.isReady && vehiclePowerConnected && !manualConnectionPause.get() &&
                _snapshot.value.isUserPresent != true && destinationRecoveryAt.get() > 0L &&
                now() >= destinationRecoveryAt.get()
            ) {
                val recovery = VehiclePowerWakeCheck(now())
                if (vehiclePowerWakeCheck.compareAndSet(null, recovery)) {
                    destinationRecoveryAt.set(0L)
                    reconnectStrikes = 0
                    reconnectHoldUntil = 0L
                    com.wemade.teslable.DiagLog.add("목적지 수신 복구 — 착석 확인 재시작")
                }
            }
            wakeCheck = vehiclePowerWakeCheck.get()

            // 거치 모드도 전원 직후 미착석 응답 한 번으로 끝내지 않고 같은 확인 예산을 쓴다.
            val boardingCheck = wakeCheck?.takeIf {
                !it.expired(now()) && when (connectionDecision(settings).reason) {
                    VehicleConnectionReason.PORTABLE_SAFE_DRIVE_CHECK -> true
                    VehicleConnectionReason.MOUNTED_USE -> settings.needsBoardingNavigation || doorMacroCheck
                    else -> false
                }
            }
            val portableCheck = boardingCheck?.takeIf { settings.deviceMode == DeviceMode.PORTABLE }

            // 기본 보호 모드에서는 사람이 앱·명령·매크로를 쓰지 않는 빈 차와 인증 연결을
            // 유지하지 않는다. 공식 휴대폰 키가 유일한 근접 키로 판정될 여지를 남긴다
            if (!shouldKeepConnection(settings)) {
                engine.discardPendingDoorEvents()
                previous = null
                doorLocationRead?.cancel()
                doorLocationRead = null
                doorLocation = null
                doorLocationReadAt = 0L
                doorForecastRead?.cancel()
                doorForecastRead = null
                doorForecast = null
                doorForecastReadAt = 0L
                doorForecastStartedAt = 0L
                enforceConnectionGuard()
                sleep(NORMAL_POLL_SECONDS * 1000L)
                continue
            }

            // 1. 연결이 안 됐으면 붙이고 다시 돈다.
            //    키 등록까지 끝난 차만 — 등록 중인 차를 백그라운드가 건드리면 안 되고,
            //    등록 실패 상태로 집에서 30초마다 스캔을 돌려서도 안 된다
            if (gateway.linkState.value !is LinkState.Ready) {
                needFullRead = true   // 다음 연결 때 다시 전체 읽기
                // 연속 실패 백오프: 차가 없는 곳에서 매 주기 30초짜리 연결 대기를
                // 반복하지 않도록 시도 간격을 0→0→15→30→60초(상한)로 벌린다.
                // nudge(앱 전면 진입)와 연결 성공이 리셋한다
                if (settings.isReady && now() >= reconnectHoldUntil) {
                    // 성패는 connect()의 Result로 판정한다 — linkState는 flatMapLatest를
                    // 거쳐 비동기로 복제되므로 여기서 읽으면 성공이 실패로 집계될 수 있다
                    // 붙었으면 바로 읽으러 간다 — 여기서 한 주기를 자면
                    // 연결 후 30초 동안 화면이 비어 있는다 (실차 로그 2026-08-13 15:37)
                    if (boardingCheck != null && !boardingCheck.tryConnect(now())) {
                        finishPowerWakeCheck(boardingCheck, "연결 시도 2회 종료")
                        enforceConnectionGuard()
                        continue
                    }
                    val connected = if (boardingCheck != null) {
                        withTimeoutOrNull(boardingCheck.remainingMillis(now()).coerceAtMost(30_000L)) {
                            gateway.connect(settings.vin)
                        }
                    } else gateway.connect(settings.vin)
                    // 전원 해제·재연결 또는 수동 해제 중 끝난 이전 연결은 새 확인으로 쓰지 않는다.
                    if (boardingCheck != null && vehiclePowerWakeCheck.get() !== boardingCheck) {
                        enforceConnectionGuard()
                        continue
                    }
                    if (boardingCheck != null &&
                        connected?.exceptionOrNull() is VehicleConnectionUnavailableException
                    ) {
                        // 블루투스가 켜지는 대기는 차량 접속 2회를 쓰지 않되 기존 60초 창은 연장하지 않는다.
                        boardingCheck.refundUnavailableConnection()
                        if (lastUnavailableConnectionCheck !== boardingCheck) {
                            lastUnavailableConnectionCheck = boardingCheck
                            com.wemade.teslable.DiagLog.add("전원 상승 확인 대기 — Bluetooth 준비 중 · 최대 60초")
                        }
                        sleep(boardingCheck.remainingMillis(now()).coerceAtMost(2_000L).coerceAtLeast(1L))
                        continue
                    }
                    if (connected?.isSuccess == true) {
                        reconnectStrikes = 0
                        // Ready가 flatMapLatest를 타고 복제될 때까지 잠깐 기다린다 —
                        // 안 기다리면 루프 상단 검사가 옛 상태를 보고 connect를 또 부른다
                        withTimeoutOrNull(boardingCheck?.remainingMillis(now())?.coerceAtMost(2_000L) ?: 2_000L) {
                            gateway.linkState.first { it is LinkState.Ready }
                        }
                        continue
                    }
                    if (boardingCheck != null) {
                        com.wemade.teslable.DiagLog.add(
                            "전원 상승 감시 연결 대기 — ${boardingCheck.connectionAttempts}/2회 시도"
                        )
                        if (!boardingCheck.canConnect(now())) {
                            finishPowerWakeCheck(boardingCheck, "연결 확인 기회 종료")
                            enforceConnectionGuard()
                        }
                    }
                    reconnectStrikes++
                    // 상한 5초 — 차내 상시 전원 태블릿이라 공격적으로 가도 방전 걱정이 없고,
                    // 직행(autoConnect) 시도는 스캔이 없어 라디오 비용도 낮다.
                    // 시도 자체가 30초 대기라 실질 청취 점유율은 30/35 ≈ 86%
                    val holdSeconds = if (reconnectStrikes <= 1) 0 else 5
                    reconnectHoldUntil = now() + holdSeconds * 1000L
                    // 시도마다 적으면 차에서 떨어져 있는 내내 버퍼를 밀어낸다 —
                    // 백오프 진입 시 1회 + 100회마다 생존 신호만 남긴다
                    if (reconnectStrikes == 2 || reconnectStrikes % 100 == 0) {
                        com.wemade.teslable.DiagLog.add(
                            "재연결 대기 중 — 연속 ${reconnectStrikes}회 실패, ${holdSeconds}s 간격 재시도"
                        )
                    }
                }
                // 등록 전엔 느긋하게. 재연결 대기 중엔 백오프가 끝나는 시점까지만 잔다 —
                // 평상시 주기(15초)를 통째로 자면 백오프 0초여도 15초 귀머거리가 된다
                val sleepMs =
                    if (settings.isReady) (reconnectHoldUntil - now()).coerceAtLeast(1_000L)
                    else NORMAL_POLL_SECONDS * 1000L
                sleep(sleepMs)
                continue
            }
            reconnectStrikes = 0

            // 2. 카테고리 선택:
            //    - 연결 직후: 매크로와 스텔스 충전에 필요한 상태
            //    - 집중 폴링 창: 룰이 요구하는 것
            //    - 사람이 타고 있음: 공조·배터리도 갱신 — 타고 있는 동안 차는 어차피 안 잔다.
            //      (접속 시 한 번만 읽으면 주행 중 배터리가 화면에서 멈춰 있는다 — 실차 제보)
            //    - 평상시(빈 차): VCSEC만 (차를 재우기 위해)
            // 2-0. 명령 직후 확인 읽기 — 요청된 카테고리를 집중 창에 태우고 창을 연다.
            //      안 하면 명령 결과가 다음 정기 주기(최대 120초)까지 화면에 안 나타난다
            val focusRequested = pendingFocus.getAndSet(emptySet())
            if (focusRequested.isNotEmpty()) {
                focusCategories = focusCategories + focusRequested
                focusUntil = now() + FOCUS_CONFIRM_MS
                // 집중 창은 확인 창 길이만큼만 — 명령 한 번에 3분짜리 고빈도 창이 열리면
                // FOCUS_CONFIRM_MS로 아끼려던 인포테인먼트 비용이 그대로 나간다
                activeUntil = maxOf(activeUntil, focusUntil)
            }
            val isActiveWindow = now() < activeUntil
            if (now() >= focusUntil) focusCategories = setOf()
            val recordHistory = settings.historyEnabled && settings.isReady &&
                historyIsRealVehicle() && portableCheck == null
            val categories = when {
                // 안심운전 확인은 탑승값만 필요하다. 위치·다른 매크로 조회로 착석 감지를 늦추지 않는다.
                portableCheck != null -> setOf(StateCategory.BODY_CONTROLLER)
                // 제어 화면이 없어졌으므로 화면 표시용 전체 조회는 하지 않는다.
                needFullRead -> setOf(StateCategory.BODY_CONTROLLER) + requiredCategories(settings)
                // 집중 창에도 차체는 항상 본다(탑승·잠금 변화 감지가 멈추면 안 된다).
                // 타고 있으면 공조·배터리도 — 매크로가 안 써도 화면이 멈춰 보이면 안 된다
                isActiveWindow -> buildSet {
                    add(StateCategory.BODY_CONTROLLER)
                    addAll(requiredCategories(settings))
                    addAll(focusCategories)
                    if (_snapshot.value.isUserPresent == true) {
                        add(StateCategory.CLIMATE)
                        add(StateCategory.CHARGE)
                    }
                }
                _snapshot.value.isUserPresent == true -> setOf(
                    StateCategory.BODY_CONTROLLER,
                    StateCategory.CLIMATE,
                    StateCategory.CHARGE,
                ) + requiredCategories(settings)
                // 빈 차라도 충전 중이면 CHARGE는 계속 본다 — 안 보면 isCharging이 참으로 동결돼
                // 충전이 끝나도 스텔스가 밤새 자는 차에 명령을 쏘고, 깊은 유휴도 영영 못 든다.
                // 충전 중엔 차가 어차피 깨어 있어 추가 비용이 없다
                _snapshot.value.isCharging == true -> setOf(
                    StateCategory.BODY_CONTROLLER,
                    StateCategory.CHARGE,
                ) + requiredCategories(settings)
                // 켜진 룰이 요구하는 카테고리는 빈 차에서도 읽는다 — "주차 과열 보호"처럼
                // 빈 차가 본령인 룰이 하차 시점 값(몇 시간 전 46℃)으로 판정되는 걸 막는다.
                // 인포테인먼트 읽기가 차 수면을 방해하는 비용은 그 룰을 켠 사용자의 선택이다
                else -> setOf(StateCategory.BODY_CONTROLLER) + requiredCategories(settings)
            } + (if (portableCheck == null) dueSlowCategories() else emptySet()) +
                (if (recordHistory) setOf(StateCategory.DRIVE, StateCategory.LOCATION,
                    StateCategory.CHARGE, StateCategory.CLIMATE) else emptySet())
            if (portableCheck == null && needFullRead) {
                needFullRead = false
            }

            // 3. 한 번에 묶어 읽는다. 게이트웨이가 응답 크기를 보고 알아서 나눈다
            val presenceStartedAt = presenceClock()
            val result = if (boardingCheck != null) {
                withTimeoutOrNull(boardingCheck.remainingMillis(now())) {
                    gateway.readBundle(categories)
                } ?: Result.failure(IllegalStateException("안심운전 확인 시간 종료"))
            } else gateway.readBundle(categories)
            if (boardingCheck != null) {
                if (vehiclePowerWakeCheck.get() !== boardingCheck || boardingCheck.expired(now())) {
                    finishPowerWakeCheck(boardingCheck, "60초 확인 시간 종료")
                    enforceConnectionGuard()
                    continue
                }
                if (!connectionDecision(settingsStore.settings.first()).keep) {
                    finishPowerWakeCheck(boardingCheck, "전원 상승 감시 해제")
                    enforceConnectionGuard()
                    continue
                }
            }
            val fresh = result.getOrNull()
            // 위치·예보·기록 저장을 기다리기 전에 현재 차량 응답을 목적지 수신기에 전달한다.
            val observedPresence = fresh
                ?.takeIf { snapshot -> snapshot.categoryReadAt.keys.any(::ownsPresence) }
                ?.isUserPresent
            observedPresence?.let { _freshPresence.tryEmit(VehiclePresenceObservation(it, presenceStartedAt)) }
            fresh?.takeIf { StateCategory.DRIVE in it.categoryReadAt }
                ?.let { _freshDrive.tryEmit(it.shiftState) }
            val merged = fresh
                ?.let { fresh -> merge(_snapshot.value, fresh) }
                ?.let { withRideMinutes(it) }
                ?: _snapshot.value
            // 요청한 제어 상태를 못 읽었으면 이전 기어·충전값으로 자동 명령을 계속하지 않는다.
            val observed = merged.copy(
                shiftState = if (StateCategory.DRIVE in categories) fresh?.shiftState ?: ShiftState.UNKNOWN else merged.shiftState,
                speedKph = if (StateCategory.DRIVE in categories) fresh?.speedKph else merged.speedKph,
                isCharging = if (StateCategory.CHARGE in categories) fresh?.isCharging else merged.isCharging,
                chargingAmps = if (StateCategory.CHARGE in categories) fresh?.chargingAmps else merged.chargingAmps,
                maxChargingAmps = if (StateCategory.CHARGE in categories) fresh?.maxChargingAmps else merged.maxChargingAmps,
            )

            // 3-0. 충전 전류를 15분 칸에 적산한다. 읽은 사이클에서만 센다
            fresh?.let { chargeHistory?.record(it, now()) }

            // 주행 확인 응답만 연결 유지 근거로 보관하고 부분 응답으로 유효시간을 늘리지 않는다.
            if (fresh != null && (fresh.shiftState != ShiftState.UNKNOWN ||
                    fresh.isCharging == true || fresh.isUserPresent == false)) {
                historyDriveObservation.set(if (historyIsRealVehicle()) settings.vin to fresh else null)
            }

            // 기록 원본은 병합하지 않아 수신하지 않은 좌표·배터리를 복제하지 않는다.
            if (recordHistory && fresh != null) {
                val currentSettings = settingsStore.settings.first()
                if (currentSettings.historyEnabled && currentSettings.isReady && currentSettings.vin == settings.vin && historyIsRealVehicle()) {
                    vehicleHistory?.record(fresh, settings.vin, now())
                }
            }

            // 3-1. 좀비 GATT 워치독 — 한 사이클이 통째로 실패하는 게 이어지면 강제 재접속.
            //      하나라도 성공했으면 링크는 산 것이다 (빈 차 사이클도 VCSEC는 항상 응답해야 정상)
            if (categories.isNotEmpty() && result.isFailure) {
                failStreak++
                if (failStreak >= FAIL_STREAK_LIMIT) {
                    com.wemade.teslable.DiagLog.add(
                        "읽기 연속 전멸 ${failStreak}회 — 좀비 연결 의심, 강제 재연결"
                    )
                    gateway.disconnect()
                    failStreak = 0
                }
            } else {
                failStreak = 0
            }

            // 4. 사건이 보이면 집중 폴링 창을 연다.
            //    위치 캐시도 버린다 — 탑승 직전 실패(null)가 캐시에 남아 있으면
            //    "출발지 근처" 조건이 탑승 순간(1회성 엣지)에 오판되어 매크로가 영영 안 터진다
            if (isWakeEvent(previous?.snapshot, merged)) {
                activeUntil = now() + ACTIVE_WINDOW_MILLIS
                locationCachedAt = 0L
            }

            // 5. 매크로 판정 + 실행.
            //    GPS는 위치 조건이 실제로 걸려 있을 때만 읽는다 — 매 폴링마다 켜면 배터리를 먹는다
            // 위치·예보도 확인 예산에 포함해 늦은 조회가 종료된 탑승 요청을 되살리지 못하게 한다.
            val current = withTimeoutOrNull(boardingCheck?.remainingMillis(now()) ?: Long.MAX_VALUE) {
                // 문 감시는 GPS·예보를 기다리며 멈추지 않는다. 완료된 결과만 다음 판정에 합친다.
                if (doorMacroCheck) {
                    if (doorLocationRead?.isCompleted == true) {
                        doorLocation = doorLocationRead?.await()
                        doorLocationReadAt = now()
                        doorLocationRead = null
                    }
                    if (doorForecastRead?.isCompleted == true) {
                        doorForecast = doorForecastRead?.await()
                        doorForecastReadAt = doorForecastStartedAt
                        doorForecastRead = null
                    }
                    if ((needsLocation() || needsForecast()) && doorLocationRead == null &&
                        now() - doorLocationReadAt >= if (doorLocation == null) 2_000L else LOCATION_TTL_MS
                    ) {
                        doorLocationRead = pollScope.async { locationReader() }
                    }
                    val forecastLocation = doorLocation
                    if (needsForecast() && forecastLocation != null && doorForecastRead == null &&
                        (doorForecast == null || !sameLocalDay(doorForecastReadAt, now()) ||
                            now() - doorForecastReadAt >= FORECAST_TTL_MS) &&
                        now() - doorForecastReadAt >= if (doorForecast == null) 10_000L else 0L
                    ) {
                        val startedAt = now()
                        doorForecastStartedAt = startedAt
                        doorForecastRead = pollScope.async { forecastReader(forecastLocation, startedAt) }
                    }
                }
                val location = if (doorMacroCheck) doorLocation?.takeIf {
                    it.observedAtMillis == null || now() - it.observedAtMillis in 0..120_000L
                }
                    else if (portableCheck == null && needsLocation()) cachedLocation() else null
                val weather = if (doorMacroCheck) doorForecast.takeIf {
                    now() - doorForecastReadAt in 0 until FORECAST_TTL_MS &&
                        sameLocalDay(doorForecastReadAt, now())
                }
                    else if (portableCheck == null && needsForecast()) {
                        cachedForecast(location ?: cachedLocation())
                    } else null
                Reading(observed, TimeContext.of(now()), location, weather)
            }
            if (boardingCheck != null &&
                (current == null || vehiclePowerWakeCheck.get() !== boardingCheck ||
                    boardingCheck.expired(now()) ||
                    !connectionDecision(settingsStore.settings.first()).keep)
            ) {
                finishPowerWakeCheck(boardingCheck, "확인 시간 종료 또는 요청 해제")
                enforceConnectionGuard()
                continue
            }
            if (current == null) continue
            // 취소된 조회의 착석값이 연결 유지 사유로 남지 않도록 검증 뒤에만 반영한다.
            _snapshot.value = observed
            latestReading.value = current
            // 병합된 옛 착석값이 아닌 이번 VCSEC 응답으로만 휴지를 초기화한다.
            if (observedPresence == true) destinationRecoveryStreak.set(0)

            // 현재 응답으로 덮기 전에 직전 확인값의 유효시간을 판정한다.
            // 오래 끊긴 뒤의 true는 새 탑승이고, 주행 중 짧은 재연결의 true는 기존 탑승이다.
            val knownPresence = trustedPresence(
                presence = presenceBeforeRestart,
                observedAtMillis = presenceObservedAt,
                nowMillis = now(),
                trustMillis = PRESENCE_TRUST_MILLIS,
            )

            // 문 매크로는 착석 여부와 무관하게 60초 동안 변화를 기다린다.
            // 자동 안심운전만 쓰는 경우에는 기존처럼 착석 확인 즉시 종료한다.
            if (fresh?.categoryReadAt?.keys?.any(::ownsPresence) == true &&
                !doorMacroCheck && (!settings.needsBoardingNavigation || observedPresence == true)
            ) {
                wakeCheck?.let { finishPowerWakeCheck(it, "탑승 상태 확인 완료") }
            }
            // 보호 모드는 전원 해제 때 하차(false)를 읽지 않고 곧바로 GATT를 놓는다.
            // 충분히 오래 꺼졌다 다시 켜진 세션은 직전 true를 이어 쓰지 않아야
            // 첫 응답 true도 새 탑승으로 판정된다. 짧은 전원 출렁임은 이 표식을 만들지 않는다
            val startsNewVehicleSession = observedPresence != null &&
                resetBoardingSession.getAndSet(false)
            val evaluationPrevious = previous.takeUnless { startsNewVehicleSession }
            val evaluationKnownPresence = if (startsNewVehicleSession) false else knownPresence
            if (observedPresence == true &&
                engine.userBecamePresent(evaluationPrevious, current, evaluationKnownPresence)
            ) {
                boardingChannel.trySend(Unit)
            }
            if (boardingCheck != null) enforceConnectionGuard()

            // 휴대 모드는 백그라운드 자동화 주체가 아니다. 같은 룰을 거치·휴대 기기가
            // 동시에 발동하면 명령이 중복되고, 긴 대기 동안 휴대 기기가 차량 근접 키로 남는다.
            if (settings.deviceMode == DeviceMode.MOUNTED) {
                // 문 변화와 위치 판정을 함께 남기되 좌표와 매 폴링 반복 로그는 피한다.
                if (doorMacroCheck && fresh?.categoryReadAt?.keys?.any(::ownsPresence) == true &&
                    (evaluationPrevious == null || evaluationPrevious.snapshot.doorOpen != current.snapshot.doorOpen)
                ) {
                    com.wemade.teslable.DiagLog.add(
                        "문 매크로 감시 — 이전=${evaluationPrevious?.snapshot?.doorOpen} · 현재=${current.snapshot.doorOpen} · " +
                            "위치=${if (current.location != null) "확인" else "미확인"}"
                    )
                }
                engine.evaluate(
                    rules = ruleStore.rules.value,
                    previous = evaluationPrevious,
                    current = current,
                    lastFiredAtMillis = lastFiredAt,
                    knownPresenceBeforeRestart = evaluationKnownPresence,
                    allowPendingDoorRetry = fresh?.categoryReadAt?.keys?.any(::ownsPresence) == true,
                    // 트리거는 발동했는데 조건이 막았으면 무엇이 막았는지 남긴다
                    onBlocked = { rule, unmet ->
                        com.wemade.teslable.DiagLog.add(
                            "매크로 [${rule.name}] 보류 — " +
                                unmet.joinToString(", ") {
                                    describe(it) + blockedDetail(it, current)
                                } + " 불충족"
                        )
                    },
                ).forEach { rule ->
                    runner.launch(rule, current.time.epochMillis, onAccepted = { recordFired(rule.id) })
                }
            } else {
                engine.discardPendingDoorEvents()
            }

            // 이번 VCSEC 응답은 다음 판정부터 직전값으로 쓴다.
            // 실패 때 합쳐 둔 옛 스냅샷으로 시각을 갱신하면 오래된 true가 다시 신선해진다.
            if (observedPresence != null) {
                presenceBeforeRestart = observedPresence
                presenceObservedAt = now()

                // 재시작해도 직전 값을 알 수 있게 남기되, 바뀔 때만 DataStore에 쓴다.
                if (observedPresence != lastSavedPresence) {
                    lastSavedPresence = observedPresence
                    settingsStore.savePresence(observedPresence)
                    // 내린 순간이 주차의 시작이다. 그때 배터리를 함께 남겨야
                    // 나중에 "주차 동안 얼마나 줄었나"를 말할 수 있다
                    if (!observedPresence) {
                        settingsStore.saveParkStart(merged.batteryLevelPercent)
                        _parkStart.value = settingsStore.parkStart()
                    } else {
                        _parkStart.value = null
                    }
                }
            }

            previous = current
            // 이번 사이클에 사건이 감지돼 창이 열렸으면 바로 짧은 주기로 — 낡은 판정을 쓰면
            // 문 열림 직후 한 사이클(15초)을 통째로 기다리게 된다
            val interval = nextIntervalSeconds(
                inActiveWindow = boardingCheck != null || now() < activeUntil,
                snapshot = merged,
                activeSeconds = ACTIVE_POLL_SECONDS,
                idleSeconds = NORMAL_POLL_SECONDS,
            ).let {
                when {
                    settings.destinationReceiveEnabled && destinationReceptionActive -> minOf(it, ACTIVE_POLL_SECONDS)
                    recordHistory -> minOf(it, 5)
                    else -> it
                }
            }
            // 읽기에 쓴 시간을 빼서 주기를 일정하게 유지한다. 밑바닥 1초는 폭주 방지.
            // 단 실패가 낀 사이클은 경과를 빼지 않는다 — 타임아웃(8초×N)이 주기를 넘으면
            // 하한 1초로 떨어져 "느린 차일수록 쉼 없이 재시도"가 된다
            val elapsed = if (result.isFailure) 0L else now() - cycleStart
            val sleepMillis = (interval * 1000L - elapsed).coerceAtLeast(1_000L)
            sleep(if (boardingCheck != null) {
                sleepMillis.coerceAtMost(boardingCheck.remainingMillis(now()).coerceAtLeast(1L))
            } else sleepMillis)
        }
    }

    // ---- 폴러 깨우기 ----
    // 깊은 유휴(120초) 중에 사용자가 타면 다음 주기까지 화면이 낡아 보인다.
    // 앱이 전면에 오는 순간(대개 탑승) nudge()로 잠을 끊고 즉시 한 사이클 돈다
    private val nudges = Channel<Unit>(Channel.CONFLATED)

    // ---- 재연결 백오프 상태 ----
    // 필드인 이유: nudge()가 백오프를 풀어야 한다 (사용자가 앱을 열었으면 즉시 붙어봐야 한다)
    private var reconnectStrikes = 0

    @Volatile
    private var reconnectHoldUntil = 0L

    /** 차량 USB 전원 상태를 연결 정책에 반영한다. */
    fun setVehiclePowerConnected(connected: Boolean, endAppSession: Boolean = false) {
        val wasConnected = vehiclePowerConnected
        if (wasConnected != connected) engine.discardPendingDoorEvents()
        vehiclePowerConnected = connected
        if (connected) {
            if (!wasConnected) {
                destinationRecoveryAt.set(0L)
                destinationRecoveryStreak.set(0)
                vehiclePowerWakeCheck.set(VehiclePowerWakeCheck(now()))
                manualConnectionPause.set(false)
            }
            val disconnectedAt = vehiclePowerDisconnectedAt.getAndSet(0L)
            val connectedAt = now()
            if (startsNewVehicleSession(disconnectedAt, connectedAt)) {
                resetBoardingSession.set(true)
                com.wemade.teslable.DiagLog.add("차량 전원 복귀 — 새 탑승 세션으로 확인")
            } else if (disconnectedAt > 0L) {
                val disconnectedSeconds =
                    ((connectedAt - disconnectedAt).coerceAtLeast(0L) / 1_000L)
                com.wemade.teslable.DiagLog.add(
                    "차량 전원 복귀 — ${disconnectedSeconds}초 끊김, 기존 탑승 세션 유지"
                )
            }
        } else {
            destinationRecoveryAt.set(0L)
            destinationRecoveryStreak.set(0)
            vehiclePowerWakeCheck.set(null)
            // 동일한 해제 방송이 반복돼도 최초 시각을 지킨다. 매번 갱신하면 실제 하차가
            // 오래 이어져도 마지막 방송 기준 10분을 못 채워 다음 탑승을 놓칠 수 있다
            vehiclePowerDisconnectedAt.compareAndSet(0L, now())
        }
        // 상시 켜진 차내 화면은 Activity가 계속 전면일 수 있다.
        // 차량 전원이 끊긴 뒤까지 그 상태를 연결 사유로 쓰지 않는다
        if (!connected && endAppSession) appVisible = false
        nudge()
    }

    /** 완료한 요청만 비워 전원 재연결로 만들어진 새 확인 창을 보존한다. */
    private fun finishPowerWakeCheck(check: VehiclePowerWakeCheck, reason: String) {
        if (vehiclePowerWakeCheck.compareAndSet(check, null)) {
            val restMillis = destinationRecoveryRestMillis(destinationRecoveryStreak.getAndIncrement())
            destinationRecoveryAt.set(now() + restMillis)
            com.wemade.teslable.DiagLog.add("전원 상승 탑승 확인 종료 — $reason · 다음 확인 ${restMillis / 1_000L}초 뒤")
        }
    }

    /** 화면이 실제로 보이는 동안 연결을 유지하고 화면 이탈·차량 전원 해제 때 놓는다. */
    fun setAppVisible(visible: Boolean) {
        if (visible) manualConnectionPause.set(false)
        appVisible = visible
        nudge()
    }

    /** 출발 전 수신 중인 기존 연결에서만 기어를 빠르게 읽으며 새 연결 사유는 만들지 않는다. */
    fun setDestinationReceptionActive(active: Boolean) {
        if (destinationReceptionActive == active) return
        destinationReceptionActive = active
        nudge()
    }

    /** 화면 밖의 단발 명령이 연결을 쓰는 동안 보호 해제를 잠시 미룬다. */
    fun beginCommandConnection() {
        manualConnectionPause.set(false)
        commandConnections.incrementAndGet()
        nudge()
    }

    /** 목적지 실행에 필요한 차체만 최대 20초 확인하고 기존 연결 보호 정책으로 복귀한다. */
    suspend fun confirmDestinationPresence(): VehiclePresenceObservation? = destinationCheckMutex.withLock {
        val settings = settingsStore.settings.first()
        if (!settings.needsBoardingNavigation || !settings.isReady || manualConnectionPause.get()) return@withLock null
        destinationChecks.incrementAndGet()
        try {
            withTimeoutOrNull(20_000L) {
                if (gateway.linkState.value !is LinkState.Ready && gateway.connect(settings.vin).isFailure) return@withTimeoutOrNull null
                val startedAt = presenceClock()
                val response = gateway.readBundle(setOf(StateCategory.BODY_CONTROLLER)).getOrNull()
                val currentSettings = settingsStore.settings.first()
                if (manualConnectionPause.get() || !currentSettings.needsBoardingNavigation ||
                    currentSettings.vin != settings.vin || response?.categoryReadAt?.keys?.any(::ownsPresence) != true
                ) return@withTimeoutOrNull null
                response.isUserPresent?.let { VehiclePresenceObservation(it, startedAt) }
            }
        } finally {
            destinationChecks.decrementAndGet()
            withContext(NonCancellable) { enforceConnectionGuard() }
        }
    }

    // 사용자가 직접 부른 매크로의 연결 유지 (실행 시작 -> 종료까지 사용권)
    // 휴대 모드는 자동 매크로를 연결 사유로 쓰지 않는다. 빅스비·지금 실행은 단발 명령처럼 끝날 때까지 붙잡아
    // "창문 열기 → 대기 → 닫기"의 뒤 단계가 보호 해제로 끊기지 않게 한다
    fun holdConnectionWhileMacroRuns(ruleId: String, scope: CoroutineScope, startWaitMillis: Long = 2_000L) {
        beginCommandConnection()
        scope.launch {
            try {
                withTimeoutOrNull(startWaitMillis) { runner.running.first { ruleId in it } }
                runner.running.first { ruleId !in it }
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { endCommandConnection() }
            }
        }
    }

    /** 단발 명령이 끝나면 남은 사용자가 없는 연결을 정리한다. */
    suspend fun endCommandConnection() {
        commandConnections.updateAndGet { count -> (count - 1).coerceAtLeast(0) }
        nudge()
        enforceConnectionGuard()
    }

    /** 보호 모드가 연결을 허용하지 않는 상태면 GATT를 즉시 끊는다. */
    suspend fun enforceConnectionGuard() {
        val settings = settingsStore.settings.first()
        val decision = connectionDecision(settings)
        logConnectionDecision(decision)
        if (decision.keep) return
        if (gateway.linkState.value !is LinkState.Idle) {
            com.wemade.teslable.DiagLog.add("차량 BLE 연결 해제 — ${decision.reason.label}")
            gateway.disconnect()
        }
    }

    /** 사용자가 강제 종료하지 않아도 다음 명시적 사용 전까지 자동 연결을 멈춘다. */
    suspend fun disconnectUntilNextUse() {
        engine.discardPendingDoorEvents()
        manualConnectionPause.set(true)
        vehiclePowerWakeCheck.set(null)
        val decision = connectionDecision(settingsStore.settings.first())
        logConnectionDecision(decision)
        com.wemade.teslable.DiagLog.add(
            "사용자 요청 — 실행 중 매크로를 멈추고 차량 BLE를 다음 사용까지 일시정지"
        )
        if (gateway.linkState.value !is LinkState.Idle) gateway.disconnect()
        nudge()
    }

    /** 현재 연결을 필요로 하는 실제 사용자가 하나라도 있는지 판정한다. */
    private fun shouldKeepConnection(settings: AppSettings): Boolean {
        val decision = connectionDecision(settings)
        logConnectionDecision(decision)
        return decision.keep
    }

    /** 현재 사용 모드와 차량 상태를 순수 연결 판정 입력으로 모은다. */
    private fun connectionDecision(settings: AppSettings): VehicleConnectionDecision =
        decideVehicleConnection(
            deviceMode = settings.deviceMode,
            protectPhoneKey = settings.protectPhoneKey,
            autoStartNavigatorSafeDrive = settings.needsBoardingNavigation,
            vehiclePowerConnected = vehiclePowerConnected,
            vehiclePowerWakePending = vehiclePowerWakeCheck.get()?.let {
                (settings.deviceMode != DeviceMode.PORTABLE && !settings.needsBoardingNavigation &&
                    !needsDoorMacroWakeCheck(settings, ruleStore.rules.value)) ||
                    !it.expired(now())
            } == true,
            vehicleUserPresent = _snapshot.value.isUserPresent,
            appVisible = appVisible,
            commandActive = commandConnections.get() > 0,
            destinationCheckActive = destinationChecks.get() > 0,
            macroRunning = runner.running.value.isNotEmpty(),
            stealthChargeNeedsConnection = stealthChargeNeedsConnection(
                modified = settings.stealthChargeModified,
                enabled = settings.stealthCharging,
                inWindow = isWithinStealthChargeWindow(
                    nowMinutes = TimeContext.of(now()).minutesOfDay,
                    enabled = settings.stealthScheduleEnabled,
                    startMinutes = settings.stealthStartMinutes,
                    endMinutes = settings.stealthEndMinutes,
                ),
                chargingConfirmed = _snapshot.value.isCharging == true,
                nowMillis = now(),
            ),
            manuallyPaused = manualConnectionPause.get(),
            historyDriving = settings.historyEnabled && settings.isReady && historyIsRealVehicle() &&
                historyDriveObservation.get()?.let { (identity, observation) ->
                    identity == settings.vin && isHistoryDriveFresh(observation, now())
                } == true,
        )

    /** 연결 사유가 바뀐 순간만 남겨 실차 로그에서 유지 주체를 바로 찾게 한다. */
    private fun logConnectionDecision(decision: VehicleConnectionDecision) {
        if (decision == lastConnectionDecision) return
        lastConnectionDecision = decision
        val state = if (decision.keep) "유지" else "대기"
        com.wemade.teslable.DiagLog.add("차량 BLE 정책 — $state · ${decision.reason.label}")
    }

    /** 자고 있는 폴러를 지금 깨운다. 돌고 있는 중이면 다음 잠만 짧아질 뿐 부작용 없다 */
    fun nudge() {
        reconnectHoldUntil = 0L   // 사용자가 왔다 — 백오프 무시하고 즉시 시도
        // 스트라이크도 리셋 — 안 하면 깨운 뒤 첫 실패가 곧장 30초 무음으로 돌아간다
        reconnectStrikes = 0
        nudges.trySend(Unit)
    }

    // ---- 명령 후 확인 읽기 요청 ----
    // AtomicReference인 이유: UI 스레드의 추가 요청과 폴러의 비우기(getAndSet)가
    // 경합해도 요청이 유실되지 않는다
    private val pendingFocus =
        java.util.concurrent.atomic.AtomicReference<Set<StateCategory>>(emptySet())

    /** 수동 실행(목록·바로가기)도 쿨다운에 기록한다 — 방금 돈 매크로가 트리거로 곧장 또 돌지 않게 */
    suspend fun recordFired(ruleId: String) {
        val timestamp = now()
        settingsStore.saveMacroFired(ruleId, timestamp, ruleStore.rules.value.map { it.id }.toSet())
        lastFiredAt[ruleId] = timestamp
    }

    /** 명령 성공 직후 호출 — 해당 카테고리를 집중 폴링에 태우고 폴러를 즉시 깨운다 */
    fun focusOn(category: StateCategory) {
        pendingFocus.updateAndGet { it + category }
        nudge()
    }

    /** delay 대신 쓰는 잠 — nudge가 오면 즉시 깬다 */
    private suspend fun sleep(ms: Long) {
        withTimeoutOrNull(ms) { nudges.receive() }
    }

    // 앱이 주행 중에 재시작되면 그 시점부터 다시 세므로 실제보다 짧게 나올 수 있다 (감수)
    private val rideMeter = RideSessionMeter(now)

    /** 탑승 시작~지금까지, 하차 후엔 직전 세션 길이를 스냅샷에 싣는다 */
    private fun withRideMinutes(snapshot: VehicleSnapshot): VehicleSnapshot =
        snapshot.copy(rideMinutes = rideMeter.update(snapshot.isUserPresent))

    // ---- 위치 캐시 ----
    // 측위 실패가 8초를 먹는다. 매 사이클 부르면 집중 폴링(2초)이 10초 주기가 돼버려
    // 성공이든 실패든 60초 동안은 같은 답을 다시 쓴다
    private var locationCache: GeoPoint? = null
    private var locationCachedAt = 0L

    /** 마지막으로 DataStore에 쓴 탑승 상태. 같은 값을 되풀이해 쓰지 않기 위한 것 */
    private var lastSavedPresence: Boolean? = null

    /**
     * 마지막으로 **실제로 읽어서** 확인한 탑승 상태. 직전 값이 없을 때의 판정 근거다.
     *
     * 앱 시작 시엔 저장된 값으로 채우되 신선할 때만 — 오래된 값(밤새 꺼져 있던 태블릿)은
     * 그 사이 타고 내렸을 수 있어 null로 두고 1회 발동에 맡긴다.
     * 그 뒤로는 폴링이 읽는 대로 갱신한다. 안 하면 시작 시각의 값에 하루 종일 갇힌다.
     */
    private var presenceBeforeRestart: Boolean? = null

    /** [presenceBeforeRestart]를 차량에서 마지막으로 확인한 시각 */
    private var presenceObservedAt: Long? = null

    private companion object {
        /**
         * 재시작 전 탑승 기록을 믿는 시간. 업데이트 설치·프로세스 재시작은 초 단위로 끝나므로
         * 넉넉히 5분이면 충분하고, 그보다 오래된 기록은 그 사이 타고 내렸을 수 있다
         */
        const val PRESENCE_TRUST_MILLIS = 5 * 60 * 1000L

        const val LOCATION_TTL_MS = 60_000L

        /** 이 횟수만큼 사이클 전멸이 이어지면 좀비 연결로 보고 끊는다 */
        const val FAIL_STREAK_LIMIT = 3

        /**
         * 명령 후 확인 읽기 창. 집중 창(180초) 내내 인포테인먼트를 2초마다
         * 읽으면 차량 수면·배터리에 부담이라, 확인은 이 짧은 창으로 끝낸다
         */
        const val FOCUS_CONFIRM_MS = 10_000L

        /** 타이어 공기압·차량 소프트웨어처럼 하루에 몇 번이면 충분한 상태 */
        val SLOW_CATEGORIES = setOf(StateCategory.TIRES, StateCategory.SOFTWARE)

        /** 느린 상태를 다시 읽는 간격. 6시간이면 출퇴근마다 한 번씩은 갱신된다 */
        const val SLOW_READ_INTERVAL_MS = 6L * 60 * 60 * 1000

        /** 예보를 다시 받는 간격. 예보는 분 단위로 바뀌지 않는다 */
        const val FORECAST_TTL_MS = 60L * 60 * 1000
    }

    /** 예보 조건을 쓰는 켜진 매크로가 있는가 */
    private fun needsForecast(): Boolean = rulesForPolling().any { rule ->
        rule.conditions.any { it is Condition.ForecastInRange } ||
            rule.actions.any {
                it is ActionStep.WaitUntil && it.condition is Condition.ForecastInRange
            }
    }

    /**
     * 예보를 한 시간에 한 번만 받는다.
     *
     * 예보는 분 단위로 안 바뀌는데 폴링은 15초마다 돈다 — 캐시가 없으면
     * 남의 무료 API를 하루 수천 번 두드리게 된다.
     */
    private suspend fun cachedForecast(at: GeoPoint?): WeatherForecast? {
        if (at == null) return null
        val currentTime = now()
        if (forecastCache != null && currentTime - forecastFetchedAt in 0 until FORECAST_TTL_MS &&
            sameLocalDay(forecastFetchedAt, currentTime)
        ) return forecastCache
        forecastFetchedAt = currentTime
        val fresh = forecastReader(at, currentTime)
        if (fresh == null) {
            com.wemade.teslable.DiagLog.add("예보 읽기 실패 — 예보 조건은 불충족으로 처리")
        }
        forecastCache = fresh
        return fresh
    }

    /** '오늘' 예보를 다음날 조건에 재사용하지 않도록 기기 현지 날짜를 비교한다. */
    private fun sameLocalDay(fetchedAt: Long, currentTime: Long): Boolean {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = fetchedAt
        val year = calendar.get(Calendar.YEAR)
        val day = calendar.get(Calendar.DAY_OF_YEAR)
        calendar.timeInMillis = currentTime
        return calendar.get(Calendar.YEAR) == year && calendar.get(Calendar.DAY_OF_YEAR) == day
    }

    private var forecastCache: WeatherForecast? = null
    private var forecastFetchedAt = 0L

    private suspend fun cachedLocation(): GeoPoint? {
        if (now() - locationCachedAt < if (locationCache == null) 2_000L else LOCATION_TTL_MS) return locationCache
        locationCache = locationReader()
        locationCachedAt = now()
        // 위치 조건이 필요한 순간의 측위 실패는 매크로 오판 원인 1순위 — 흔적을 남긴다
        if (locationCache == null) {
            com.wemade.teslable.DiagLog.add("위치 읽기 실패 — 위치 조건은 불충족으로 처리")
        }
        return locationCache
    }

    // 위치 조건이 막았을 땐 "얼마나 벗어났는지"까지 남긴다 — 반경 조정 판단의 근거가 된다.
    // 좌표 원문은 남기지 않는다 (진단 로그는 공유되는 개인정보 통로다)
    private fun blockedDetail(condition: Condition, reading: Reading): String {
        if (condition !is Condition.NearLocation) return ""
        val here = reading.location ?: return " (위치 정보 없음)"
        val lat = condition.latitude ?: return " (저장 위치 없음)"
        val lng = condition.longitude ?: return " (저장 위치 없음)"
        val meters = ConditionEvaluator.distanceMeters(here.latitude, here.longitude, lat, lng)
        return " (거리 ${meters.toInt()}m / 반경 ${condition.radiusMeters}m)"
    }

    /** 자동 감시 또는 실제 실행 중인 매크로의 위치 조건을 조회한다. */
    private fun needsLocation(): Boolean = rulesForPolling().any { rule ->
        rule.conditions.any { it is Condition.NearLocation } ||
            rule.actions.any {
                it is ActionStep.WaitUntil && it.condition is Condition.NearLocation
            }
    }

    /**
     * 몇 시간에 한 번이면 충분한 상태(타이어·차량 소프트웨어)를 읽을 때가 됐는지 본다.
     *
     * **차가 깨어 있을 때만** 얹는다. 타이어 공기압 때문에 자는 차를 깨우면
     * 이 앱이 제일 조심하는 방전을 스스로 부른다 — 어차피 급한 값이 아니다.
     * 묶음 조회가 되는 차라면 이미 도는 요청에 얹혀 가므로 왕복도 안 늘어난다.
     */
    private fun dueSlowCategories(): Set<StateCategory> {
        val snapshot = _snapshot.value
        val awake = snapshot.isUserPresent == true || snapshot.isCharging == true
        if (!awake) return emptySet()

        val nowMillis = now()
        return SLOW_CATEGORIES.filterTo(mutableSetOf()) { category ->
            nowMillis - (slowReadAt[category] ?: 0L) >= SLOW_READ_INTERVAL_MS
        }.onEach { slowReadAt[it] = nowMillis }
    }

    /** 느린 상태를 마지막으로 읽은 시각 */
    private val slowReadAt = mutableMapOf<StateCategory, Long>()

    /** 실행 당시 규칙도 포함해 비활성·편집·삭제 뒤 남은 조건 대기가 최신 값을 읽게 한다. */
    private fun rulesForPolling(): List<MacroRule> =
        ruleStore.rules.value.filter { it.enabled } + runner.activeRules.value.values

    /** 자동 감시·실행 중 매크로와 스텔스 충전이 필요한 카테고리만 읽는다. */
    private fun requiredCategories(settings: AppSettings): Set<StateCategory> = buildSet {
        if (settings.destinationReceiveEnabled && destinationReceptionActive) add(StateCategory.DRIVE)
        addAll(rulesForPolling()
            .flatMap { it.requiredCategories }
        )
        if (settings.stealthCharging || settings.stealthChargeNeedsRestore) add(StateCategory.CHARGE)
        if (isEmpty()) add(StateCategory.BODY_CONTROLLER)
    }

    /** 문 열림·탑승 변화 = 사람이 차에 접근했다는 신호 */
    private fun isWakeEvent(previous: VehicleSnapshot?, current: VehicleSnapshot): Boolean {
        if (previous == null) return false
        return previous.doorOpen != current.doorOpen ||
            previous.isUserPresent != current.isUserPresent ||
            previous.isLocked != current.isLocked
    }

    /** 카테고리별 부분 응답을 누적 스냅샷에 덮어쓴다. null인 필드는 기존 값을 지키다 */
    /**
     * 새로 읽은 값을 기존 스냅샷에 얹는다.
     * 필드별 규칙은 [overlay]가 갖고, 여기서는 카테고리 소유권만 덧붙인다 —
     * 두 곳에 필드 목록을 두면 새 필드를 추가할 때 한쪽이 빠져 값이 조용히 사라진다.
     */
    private fun merge(base: VehicleSnapshot, incoming: VehicleSnapshot): VehicleSnapshot {
        val merged = base.overlay(incoming).copy(
            categoryReadAt = base.categoryReadAt + incoming.categoryReadAt,
        )
        // 탑승·잠금은 VCSEC 소유 필드 — VCSEC 읽기가 성공했는데 null(UNKNOWN)이면
        // "모름"이 진실이다. 기존 값을 유지하면 true가 동결돼 깊은 유휴에 영영 못 들고
        // 빈 차의 인포테인먼트를 계속 깨운다 (isCharging에만 있던 가드를 확장)
        val vcsecRead = incoming.categoryReadAt.keys.any { ownsPresence(it) }
        return if (vcsecRead) {
            merged.copy(isUserPresent = incoming.isUserPresent, isLocked = incoming.isLocked)
        } else {
            merged
        }
    }
}

/** 전원 상승별 확인 예산. 응답 실패·미착석에도 남은 시간 안에서만 다시 확인한다. */
internal class VehiclePowerWakeCheck(startedAtMillis: Long) {
    private val deadlineMillis = startedAtMillis + 60_000L
    var connectionAttempts: Int = 0
        private set

    /** 남은 시간을 연결·조회·대기의 상한으로 공유해 총 확인 시간이 늘어나지 않게 한다. */
    fun remainingMillis(nowMillis: Long): Long = (deadlineMillis - nowMillis).coerceAtLeast(0L)

    /** 늦은 응답으로 확인 창을 연장하지 않도록 마감을 함께 확인한다. */
    fun expired(nowMillis: Long): Boolean = remainingMillis(nowMillis) == 0L

    /** 일반 충전에서 차량을 찾는 연결 시도가 무한 반복되지 않게 한다. */
    fun canConnect(nowMillis: Long): Boolean = !expired(nowMillis) && connectionAttempts < 2

    /** 폴러 한 곳에서만 횟수를 소비하고, 전원 재연결은 새 토큰으로 시작한다. */
    fun tryConnect(nowMillis: Long): Boolean {
        if (!canConnect(nowMillis)) return false
        connectionAttempts++
        return true
    }

    /** 접속을 시작하지 못한 예약만 돌려주고 확인 마감은 그대로 유지한다. */
    fun refundUnavailableConnection() {
        connectionAttempts = (connectionAttempts - 1).coerceAtLeast(0)
    }
}

/**
 * 거치 목적지 수신의 빈 차 재확인 휴지. 처음 5번(약 10분)은 늦은 탑승을 놓치지 않게 60초로 두고,
 * 그 뒤엔 2·4·8분으로 늘려 15분에서 멈춘다. 주차 중 업데이트 다운로드·감시 모드로 차가 깨어 있으면
 * USB 전원이 계속 들어와, 고정 60초면 BLE·인포테인먼트 접속이 2분마다 끝없이 반복된다(실차 44시간 관측).
 */
internal fun destinationRecoveryRestMillis(emptyChecks: Int): Long {
    if (emptyChecks < DESTINATION_RECOVERY_FAST_CHECKS) return 60_000L
    val doublings = (emptyChecks - DESTINATION_RECOVERY_FAST_CHECKS + 1).coerceAtMost(4)
    return (60_000L shl doublings).coerceAtMost(DESTINATION_RECOVERY_MAX_REST_MILLIS)
}

private const val DESTINATION_RECOVERY_FAST_CHECKS = 5
private const val DESTINATION_RECOVERY_MAX_REST_MILLIS = 15L * 60_000L

/** 연결을 유지하거나 놓는 정확한 이유. 진단 로그와 단위 테스트가 같은 판정을 공유한다. */
internal enum class VehicleConnectionReason(val keep: Boolean, val label: String) {
    USER_PAUSED(false, "사용자가 다음 사용까지 일시정지"),
    HISTORY_DRIVING(true, "기록 켜짐 · 최근 주행 확인"),
    PORTABLE_IDLE(false, "휴대 모드 백그라운드"),
    MOUNTED_EMPTY(false, "거치 모드 전원은 있으나 빈 차 확인"),
    MOUNTED_UNCONFIRMED(false, "거치 모드 전원은 있으나 탑승 미확인"),
    NO_ACTIVE_USE(false, "차량 전원·앱·명령·매크로 사용 없음"),
    DIRECT_COMMAND(true, "직접 명령 실행 중"),
    DESTINATION_CHECK(true, "목적지 착석 재확인 (최대 20초)"),
    APP_VISIBLE(true, "앱 화면 사용 중"),
    PORTABLE_SAFE_DRIVE_CHECK(true, "휴대 모드 안심운전 탑승 확인 중 (최대 60초)"),
    STEALTH_CHARGING(true, "스텔스 충전 1회 대기·실행·원복 중"),
    MACRO_RUNNING(true, "거치 모드 매크로 실행 중"),
    PROTECTION_DISABLED(true, "휴대폰 키 간섭 방지 꺼짐"),
    MOUNTED_USE(true, "거치 모드 전원 상승 또는 탑승 확인"),
}

/** 연결 유지 여부와 로그 사유를 함께 반환한다. */
internal data class VehicleConnectionDecision(val reason: VehicleConnectionReason) {
    val keep: Boolean get() = reason.keep
}

/** 거치 모드의 켜진 문 열림 매크로만 기존 60초 전원 확인 예산을 함께 쓴다. */
internal fun needsDoorMacroWakeCheck(settings: AppSettings, rules: List<MacroRule>): Boolean =
    settings.deviceMode == DeviceMode.MOUNTED && rules.any { rule ->
        rule.enabled && rule.triggers.any { trigger ->
            trigger is Trigger.SignalBecomes && trigger.to &&
                trigger.signal in setOf(Signal.DOOR_DRIVER_FRONT, Signal.DOOR_PASSENGER_FRONT)
        }
    }

/** 사용 모드와 실제 사용 사유를 한곳에서 판정한다. */
internal fun decideVehicleConnection(
    deviceMode: DeviceMode,
    protectPhoneKey: Boolean,
    autoStartNavigatorSafeDrive: Boolean,
    vehiclePowerConnected: Boolean,
    vehiclePowerWakePending: Boolean,
    vehicleUserPresent: Boolean?,
    appVisible: Boolean,
    commandActive: Boolean,
    macroRunning: Boolean,
    stealthChargeNeedsConnection: Boolean,
    manuallyPaused: Boolean,
    historyDriving: Boolean = false,
    destinationCheckActive: Boolean = false,
): VehicleConnectionDecision = VehicleConnectionDecision(
    when {
        manuallyPaused -> VehicleConnectionReason.USER_PAUSED
        commandActive -> VehicleConnectionReason.DIRECT_COMMAND
        destinationCheckActive -> VehicleConnectionReason.DESTINATION_CHECK
        appVisible -> VehicleConnectionReason.APP_VISIBLE
        historyDriving -> VehicleConnectionReason.HISTORY_DRIVING
        deviceMode == DeviceMode.PORTABLE && autoStartNavigatorSafeDrive &&
            vehiclePowerConnected && vehiclePowerWakePending ->
            VehicleConnectionReason.PORTABLE_SAFE_DRIVE_CHECK
        // 휴대 모드는 충전 케이블·자동 매크로·보호 해제 설정을 연결 사유로 쓰지 않는다.
        // 기기 종류가 아니라 들고 나가는 사용 방식이므로 이탈 잠금을 방해하지 않아야 한다.
        deviceMode == DeviceMode.PORTABLE -> VehicleConnectionReason.PORTABLE_IDLE
        // 거치 모드만 1회 충전을 위해 보호를 잠시 미룬다. 완료 뒤 원래 정책으로 돌아간다.
        stealthChargeNeedsConnection -> VehicleConnectionReason.STEALTH_CHARGING
        macroRunning -> VehicleConnectionReason.MACRO_RUNNING
        !protectPhoneKey -> VehicleConnectionReason.PROTECTION_DISABLED
        vehiclePowerConnected && (vehiclePowerWakePending || vehicleUserPresent == true) ->
            VehicleConnectionReason.MOUNTED_USE
        vehiclePowerConnected && vehicleUserPresent == false -> VehicleConnectionReason.MOUNTED_EMPTY
        vehiclePowerConnected -> VehicleConnectionReason.MOUNTED_UNCONFIRMED
        else -> VehicleConnectionReason.NO_ACTIVE_USE
    }
)

/** 확인된 D/R만 잠시 연결을 유지하고 주차·충전·미수신·시계 역행은 허용하지 않는다. */
internal fun isHistoryDriveFresh(snapshot: VehicleSnapshot, nowMillis: Long): Boolean =
    (snapshot.shiftState == ShiftState.DRIVE || snapshot.shiftState == ShiftState.REVERSE) &&
        snapshot.isCharging != true && snapshot.categoryReadAt[StateCategory.DRIVE]?.let {
            nowMillis - it in 0..90_000L
        } == true

/** 전원이 충분히 오래 끊겼다가 돌아왔으면 새 탑승 세션으로 시작한다. */
internal fun startsNewVehicleSession(
    disconnectedAtMillis: Long,
    connectedAtMillis: Long,
    minimumOffMillis: Long = RIDE_SESSION_GRACE_MILLIS,
): Boolean = disconnectedAtMillis > 0L &&
    connectedAtMillis - disconnectedAtMillis >= minimumOffMillis

/** 탑승·잠금 필드를 보고하는 카테고리인가 (VCSEC 상태 응답 계열) */
private fun ownsPresence(category: StateCategory): Boolean =
    category == StateCategory.BODY_CONTROLLER || category == StateCategory.CLOSURES

/** 직전 탑승값이 재연결 판정에 쓸 만큼 최근인지 확인한다 */
internal fun trustedPresence(
    presence: Boolean?,
    observedAtMillis: Long?,
    nowMillis: Long,
    trustMillis: Long,
): Boolean? = presence?.takeIf {
    observedAtMillis != null && nowMillis - observedAtMillis in 0 until trustMillis
}

/** 깊은 유휴 주기. 평상시 주기보다 길게 쉬어 차량 수면을 보호한다. */
internal const val DEEP_IDLE_SECONDS = 120
internal const val NORMAL_POLL_SECONDS = 15
internal const val ACTIVE_POLL_SECONDS = 2
internal const val ACTIVE_WINDOW_MILLIS = 3 * 60 * 1000L

/**
 * 다음 폴링까지 몇 초 쉴지 정한다 — 순수 함수라 단위 테스트로 검증한다.
 *
 * 우선순위: 집중 창 > 깊은 유휴 > 평상시.
 * 깊은 유휴 = 잠기고 · 비었고 · 충전도 아님 — 차를 재우기 가장 좋은 상태라 더 아껴 읽는다.
 * 충전 중은 예외다: 차가 어차피 안 자고, 스텔스 충전·배터리 감시가 신선한 값을 원한다
 */
internal fun nextIntervalSeconds(
    inActiveWindow: Boolean,
    snapshot: VehicleSnapshot,
    activeSeconds: Int,
    idleSeconds: Int,
): Int = when {
    inActiveWindow -> activeSeconds
    snapshot.isLocked == true &&
        snapshot.isUserPresent != true &&
        snapshot.isCharging != true -> maxOf(DEEP_IDLE_SECONDS, idleSeconds)
    else -> idleSeconds
}

/** 목적지 수신도 사용 모드와 무관하게 기존 60초 탑승 확인 예산을 사용한다. */
internal val AppSettings.needsBoardingNavigation: Boolean
    get() = autoStartNavigatorSafeDrive || destinationReceiveEnabled
