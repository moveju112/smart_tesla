package com.wemade.teslamacro.data.nav

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import com.wemade.teslable.DiagLog
import com.wemade.teslamacro.data.settings.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 알림과 접근성은 한 예약기를 공유해 목적지 하나를 공식 앱에 한 번만 넘긴다. */
internal class TeslaNavigationShare(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val navigator: NaverNavigator,
    private val scope: CoroutineScope,
    private val currentPoint: suspend () -> com.wemade.teslamacro.domain.macro.GeoPoint? = { null },
    private val lookup: suspend (String, com.wemade.teslamacro.domain.macro.GeoPoint?) -> List<TeslaDestinationCandidate> = navigator::teslaDestinationCandidates,
    private val regionOf: suspend (com.wemade.teslamacro.domain.macro.GeoPoint) -> String? = { navigator.addressOf(it) },
    private val notify: suspend (String) -> Unit = { message ->
        withContext(Dispatchers.Main) { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val tracker = TeslaNavigationDestination()
    private val lock = Mutex()
    private val mutableSelection = MutableStateFlow<TeslaDestinationSelection?>(null)
    val selection = mutableSelection.asStateFlow()
    private var revision = 0L
    private var source: Pair<String, String>? = null
    private var startedAt = 0L
    private var resolution: Job? = null
    private var ignored: String? = null
    private var repeatedAt = -30_001L
    private data class RouteDistanceObservation(val destination: String, val observedAt: Long, val meters: Int)
    @Volatile private var routeObservation: RouteDistanceObservation? = null
    private var naverMode: Pair<Long, NaverGuidanceMode>? = null
    private var safeDrive = false
    private var pendingNaverDestination: String? = null
    private var pendingNaverRouteMeters: Int? = null

    /** 안내 알림에 포함된 목적지와 같은 앱의 최신 화면 후보만 결합한다. */
    suspend fun notification(packageName: String, key: String, title: String, text: String) = lock.withLock {
        if (!enabled()) return@withLock
        val guiding = isTeslaNavigationGuidance(packageName, title, text)
        val known = tracker.activeKey(packageName) == key
        val destination = tracker.notification(packageName, key, title, text, clock())
        if (destination != null) {
            DiagLog.add("테슬라 내비 연동 — 안내 알림 감지 · 목적지 확인")
            if (!known) environment(packageName)
            resolve(destination, packageName, tracker.activeKey(packageName).orEmpty())
        } else if (guiding && !known) {
            DiagLog.add("테슬라 내비 연동 — 안내 알림 감지 · 화면 목적지 대기")
            environment(packageName)
            awaitScreen(packageName, key)
        } else if (guiding && source == null && clock() - repeatedAt > 30_000) {
            // 대기 없이 같은 안내 알림만 갱신되는 경우를 기록해 재시작 미감지를 구분한다.
            repeatedAt = clock()
            DiagLog.add("테슬라 내비 연동 — 같은 안내 알림 갱신 · 새 안내로 보지 않음")
        } else if (!guiding && ignored != text) {
            ignored = text
            DiagLog.add("테슬라 내비 연동 — 안내 아님 알림 무시")
        }
    }

    // 화면 목적지 대기 (안내 시작 -> 5초 내 화면 판독 없음 -> 찾지 못함 토스트)
    /** 화면에서 목적지를 못 읽어도 조용히 끝내지 않고 찾지 못했다고 짧게 알린다. */
    private fun awaitScreen(packageName: String, key: String) {
        invalidate("새 길안내 수신")
        source = packageName to key
        startedAt = clock()
        val id = revision
        resolution = scope.launch {
            kotlinx.coroutines.delay(5_000)
            lock.withLock {
                if (id != revision || !enabled() || !fresh()) return@withLock
                // 자동 전환은 화면이 알림보다 먼저 온다. 대기 시간 안의 직전 관측도 인정하되 오래된 모드는 재사용하지 않는다.
                if (packageName == NAVER && naverMode?.takeIf { it.first >= startedAt - SAFE_DRIVE_CARRY_MILLIS }?.second == NaverGuidanceMode.SAFE_DRIVE) {
                    tracker.safeDrive(NAVER)
                    pendingNaverDestination = null
                    safeDrive = true
                    DiagLog.add("테슬라 내비 연동 — 안심주행 판정 · 목적지 입력 생략")
                    return@withLock
                }
                DiagLog.add("테슬라 내비 연동 — 화면 목적지 없음 · 찾지 못함 알림")
                notFound("안내 시작 후 5초 화면 목적지 없음", packageName)
            }
        }
    }

    /** 입력창 없이 짧은 토스트만 띄우고 대기 상태는 유지해 늦게 판독된 목적지는 계속 공유한다. */
    private fun notFound(reason: String, packageName: String?, screen: Boolean = true) {
        // 재현 기회가 적어 실패 순간의 환경과 직전 화면 구조를 함께 남긴다. 화면과 무관한 주소 조회 실패는 환경만 남긴다.
        environment(packageName)
        if (screen) NavigationScreenDiagnostics.dump(clock(), reason)
        scope.launch { notify(NOT_FOUND_MESSAGE) }
    }

    /** 앱 업데이트 전후 화면 변경을 구분하도록 내비 버전·화면·잠금 상태를 남긴다. */
    private fun environment(packageName: String?) {
        DiagLog.add("테슬라 내비 연동 — 환경 · ${navigationLaunchEnvironment(context, packageName)}")
    }

    // 네이버 화면 모드 기록 (안심주행 대기 중 길안내 화면 -> 새 안내로 목적지 결합·입력)
    /** 안심주행 중 도착지를 정하면 같은 알림이 이어지므로 화면에 도착 시각이 나타난 순간을 새 안내 시작으로 본다. */
    suspend fun naverScreen(mode: NaverGuidanceMode?) = lock.withLock {
        val now = clock()
        if (naverMode?.second != mode) {
            DiagLog.add("테슬라 내비 연동 — 네이버 화면 모드 ${mode?.name ?: "미확인"}")
        }
        naverMode = mode?.let { now to it }
        if (mode == null) return@withLock
        if (source?.first != NAVER || !enabled()) return@withLock
        if (mode == NaverGuidanceMode.SAFE_DRIVE) {
            if (!safeDrive) tracker.safeDrive(NAVER)
            // 늦게 판독된 안심주행도 이전 목적지 조회를 취소한다.
            // 취소에 늦게 응답하는 조회도 결과를 반영하지 못하도록 요청 번호를 폐기한다.
            revision++
            resolution?.cancel()
            resolution = null
            mutableSelection.value = null
            pendingNaverDestination = null
            pendingNaverRouteMeters = null
            routeObservation = null
            safeDrive = true
            return@withLock
        }
        pendingNaverDestination?.let {
            resolve(it, NAVER, source!!.second, confirmedNaverRoute = true, routeMeters = pendingNaverRouteMeters)
            return@withLock
        }
        if (mode != NaverGuidanceMode.ROUTE || !safeDrive || !enabled()) return@withLock
        val key = source?.second ?: return@withLock
        safeDrive = false
        val destination = tracker.restart(NAVER, now)
        DiagLog.add("테슬라 내비 연동 — 안심주행 중 길안내 시작 감지 · 후보=${if (destination == null) "없음" else "있음"}")
        if (destination != null) resolve(destination, NAVER, key, confirmedNaverRoute = true)
        else {
            startedAt = now
            DiagLog.add("테슬라 내비 연동 — 화면 목적지 없음 · 찾지 못함 알림")
            notFound("안심주행 중 길안내 전환 · 최근 화면 목적지 없음", NAVER)
        }
    }

    /** 화면만 고르는 동작은 전송하지 않고 안내 시작이 확인됐을 때만 공유한다. */
    suspend fun screen(packageName: String, destination: String) = lock.withLock {
        if (!enabled()) return@withLock
        tracker.screen(packageName, destination, clock(),
            reserveForGuidance = packageName != NAVER || !safeDrive
        )?.let { resolve(it, packageName, tracker.activeKey(packageName).orEmpty()) }
    }

    /** 안내 종료는 조회와 선택도 무효화해 과거 안내를 뒤늦게 전송하지 않는다. */
    suspend fun removed(packageName: String, key: String, reason: Int? = null) = lock.withLock {
        if (tracker.activeKey(packageName) == key) DiagLog.add("테슬라 내비 연동 — 안내 알림 제거 · 사유=${reason ?: -1}")
        tracker.removed(packageName, key)
        if (source == (packageName to key)) invalidate("안내 알림 종료 · 사유=${reason ?: -1}")
    }

    /** 안내 중 경로 미리보기에서 바꾼 목적지로 안내가 이어지면 새 안내처럼 조회·공유한다. */
    suspend fun reroute(packageName: String, destination: String) = lock.withLock {
        if (!enabled()) return@withLock
        val key = tracker.activeKey(packageName) ?: return@withLock
        tracker.reroute(packageName, destination)?.let {
            DiagLog.add("테슬라 내비 연동 — 안내 중 목적지 변경 감지")
            resolve(it, packageName, key)
        }
    }

    /** 같은 화면에서 읽은 목적지와 거리만 묶고 거리 미확인은 이전 값으로 대신하지 않는다. */
    fun routeDistance(meters: Int?, destination: String) {
        val normalized = TeslaNavigationDestination.normalize(destination)
        routeObservation = if (meters != null && meters in 1..1_000_000 && normalized != null)
            RouteDistanceObservation(normalized, clock(), meters) else null
    }

    /** 최근 관측이어도 다른 목적지의 거리이면 후보 선택에 쓰지 않는다. */
    private fun routeBound(destination: String): Int? = routeObservation?.takeIf {
        it.destination == destination && clock() - it.observedAt in 0..60_000
    }?.meters

    /** 진단 기록을 안내 중으로 한정하기 위해 해당 내비의 안내 알림이 살아 있는지 알려준다. */
    suspend fun guiding(packageName: String): Boolean = lock.withLock { tracker.activeKey(packageName) != null }

    /** OFF는 화면 캐시·위치 조회·선택 대기까지 함께 제거한다. */
    suspend fun clear() = lock.withLock { tracker.clear(); invalidate("연동 설정 OFF") }

    /** 모드 저장과 예약 취소를 같은 잠금에서 처리해 테스트 후보가 실제 공유로 바뀌지 않게 한다. */
    suspend fun setTestMode(enabled: Boolean) = lock.withLock {
        tracker.clear()
        invalidate("테스트 모드 변경")
        settingsStore.setTeslaNavigationTestMode(enabled)
    }

    /** 늦은 조회 응답과 이전 선택 버튼을 현재 요청에 적용하지 않는다. */
    private fun invalidate(reason: String) {
        if (mutableSelection.value != null || resolution?.isActive == true) {
            DiagLog.add("테슬라 내비 연동 — 목적지 확인 대기 종료 · $reason")
        }
        revision++
        resolution?.cancel()
        resolution = null
        source = null
        safeDrive = false
        pendingNaverDestination = null
        pendingNaverRouteMeters = null
        routeObservation = null
        mutableSelection.value = null
    }

    /** OFF 이후 이벤트는 조회와 전송 권한을 얻지 못한다. */
    private suspend fun enabled(): Boolean {
        val settings = settingsStore.settings.first()
        if (settings.teslaNavigationShareEnabled || settings.teslaNavigationTestMode) return true
        tracker.clear()
        invalidate("연동 설정 OFF")
        return false
    }

    /** 조회는 알림 잠금 밖에서 실행하고 새 안내·OFF가 이전 결과를 폐기할 수 있게 한다. */
    private suspend fun resolve(query: String, packageName: String, key: String,
                                confirmedNaverRoute: Boolean = false,
                                routeMeters: Int? = if (packageName == NAVER) routeBound(query) else null) {
        // 네이버 알림은 안심주행과 같으므로 캐시만으로 차량 공유를 시작하지 않는다.
        if (packageName == NAVER && !confirmedNaverRoute) {
            awaitScreen(packageName, key)
            pendingNaverDestination = query
            pendingNaverRouteMeters = routeMeters
            return
        }
        invalidate("새 길안내 수신")
        source = packageName to key
        startedAt = clock()
        val id = revision
        val testRequest = settingsStore.settings.first().teslaNavigationTestMode
        resolution = scope.launch { findCandidates(id, query, testRequest, routeMeters) }
    }

    // 목적지 자동 결정 (조회 -> 경로 거리로 먼 동명 제외 -> 가장 그럴듯한 후보 -> 없으면 지역+이름)
    /** 사용자 결정대로 선택창 없이 한 곳을 정해 공유하고, 테스트 모드는 같은 결과를 보조창에 보여준다. */
    private suspend fun findCandidates(id: Long, query: String, testRequest: Boolean, route: Int? = null) {
        try {
            val sourcePoint = teslaDestinationPoint(query)
            val near = if (sourcePoint == null) currentPoint() else null
            val found = if (sourcePoint != null) listOf(TeslaDestinationCandidate(query, sourcePoint))
                else rankedTeslaCandidates(matchingTeslaAddressCandidates(query, lookup(query, near)), near)
            val bounded = withinTeslaRouteDistance(found, near, route)
            val best = bestTeslaCandidate(bounded, near, route)
                ?: fallbackTeslaCandidate(query, near?.let { runCatching { regionOf(it) }.getOrNull() })
            DiagLog.add("테슬라 내비 연동 — 목적지 자동 선택 · 경로=${route ?: -1}m · 후보 ${found.size}→${bounded.size}")
            lock.withLock {
                if (id != revision || !enabled() || !fresh()) return@withLock
                val testMode = testRequest || settingsStore.settings.first().teslaNavigationTestMode
                if (testMode) showPreview(id, query, best)
                else {
                    mutableSelection.value = null
                    share(best.shareText, id)
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            lock.withLock {
                if (id == revision && enabled() && fresh()) {
                    DiagLog.add("테슬라 내비 연동 — 주소 조회 실패 · 찾지 못함 알림")
                    notFound("주소 조회 실패", source?.first, screen = false)
                }
            }
        }
    }

    /** 오래 방치한 선택은 현재 주행의 목적지로 재사용하지 않는다. */
    private fun fresh(): Boolean = clock() - startedAt in 0..300_000

    // 테스트 모드 결과 표시 (보냈을 목적지 -> 보조창)
    /** 실제 공유 대신 테슬라로 보냈을 주소·좌표를 같은 보조창에 남겨 안내 종료·닫기 전까지 확인하게 한다. */
    private fun showPreview(id: Long, query: String, candidate: TeslaDestinationCandidate) {
        DiagLog.add("테슬라 내비 테스트 — 보낼 목적지 표시 · 실제 공유 차단")
        mutableSelection.value = TeslaDestinationSelection(id, query, candidate)
    }

    /** 보조창 닫기는 자동 재전송 없이 해당 안내의 대기를 끝낸다. */
    suspend fun dismiss(id: Long) = lock.withLock { if (mutableSelection.value?.id == id) invalidate("보조창 닫기") }

    /** 백그라운드 선택 요청도 레이아웃을 늘리지 않는 일시 알림으로 전달한다. */
    private suspend fun feedback(message: String) = withContext(Dispatchers.Main) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    /** 전달 직전에 설정·잠금을 재검사하고 접수와 차량 수신을 구분한다. */
    private suspend fun share(destination: String, id: Long) {
        try {
            val settings = settingsStore.settings.first()
            if (settings.teslaNavigationTestMode) {
                DiagLog.add("테슬라 내비 테스트 — 목적지 확인 완료 · 실제 공유 차단")
                feedback("테스트 목적지 확인 완료 · 차량에 보내지 않았어요")
                return
            }
            navigator.shareTeslaDestination(destination, settings.teslaNavigationLaunchMode == TeslaNavigationLaunchMode.ADB_FIRST) {
                check(id == revision && fresh()) { "길안내를 다시 시작해 주세요" }
                check(settingsStore.settings.first().teslaNavigationShareEnabled) { "테슬라 내비 연동이 꺼져 있어요" }
                check(!settingsStore.settings.first().teslaNavigationTestMode) { "테스트 모드에서는 차량에 보내지 않아요" }
                val keyguard = context.getSystemService(KeyguardManager::class.java)
                check(!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) { "휴대폰 잠금을 해제하고 길안내를 다시 시작해 주세요" }
            }.getOrThrow()
            DiagLog.add("테슬라 내비 연동 — 공식 앱에 목적지 공유 요청 전달 · 차량 수신 미확인")
            withContext(Dispatchers.Main) { Toast.makeText(context, "테슬라 앱에 목적지 공유를 요청했어요", Toast.LENGTH_SHORT).show() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            DiagLog.add("테슬라 내비 연동 — 공유 실패 ${error.javaClass.simpleName} · 자동 재전송 안 함")
            withContext(Dispatchers.Main) {
                Toast.makeText(context, if (error is DestinationLaunchException || error is IllegalStateException)
                    error.message ?: "테슬라 앱과 공유 권한을 확인해 주세요"
                    else "테슬라 앱과 공유 권한을 확인해 주세요", Toast.LENGTH_LONG).show()
            }
        }
    }
}

private const val NAVER = "com.nhn.android.nmap"
// 자동 안심주행은 화면 판정이 안내 알림보다 실측 8.8~9.4초 먼저 왔다(2026-12-14·16·19·20). 그 사이 다른 모드가 판독되면 갱신되므로 이 창은 오래된 기록만 거른다.
private const val SAFE_DRIVE_CARRY_MILLIS = 30_000L
internal const val NOT_FOUND_MESSAGE = "목적지를 찾지 못했어요"
