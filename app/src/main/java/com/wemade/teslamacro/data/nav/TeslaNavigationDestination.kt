package com.wemade.teslamacro.data.nav

/** ADB는 공식 앱 공유 실행에만 사용하며 차량 BLE 전송을 의미하지 않는다. */
enum class TeslaNavigationLaunchMode(val label: String) {
    ADB_FIRST("ADB 우선"), STANDARD("일반 방식");

    companion object {
        /** 알 수 없는 저장값은 일반 실행 대체 경로가 있는 ADB 우선으로 복원한다. */
        fun of(value: String?): TeslaNavigationLaunchMode = entries.firstOrNull { it.name == value } ?: ADB_FIRST
    }
}

/** 화면에서 읽은 목적지는 같은 내비의 새 안내 알림과 결합할 때만 전송한다. */
internal class TeslaNavigationDestination {
    private data class Candidate(val text: String, val observedAt: Long)
    private data class Guidance(val key: String, var startedAt: Long, var sent: String? = null)
    private val candidates = mutableMapOf<String, Candidate>()
    private val guidance = mutableMapOf<String, Guidance>()

    /** 길찾기 미리보기는 보관만 하고 이미 시작된 안내의 짧은 대기 구간에서만 결합한다. */
    fun screen(packageName: String, text: String, now: Long, reserveForGuidance: Boolean = true): String? {
        if (!supports(packageName)) return null
        val normalized = normalize(text) ?: return null
        candidates[packageName] = Candidate(normalized, now)
        if (!reserveForGuidance) return null
        val active = guidance[packageName] ?: return null
        if (now - active.startedAt !in 0..5_000 || active.sent != null) return null
        return reserve(active, normalized)
    }

    /** 안내 상태가 확인된 알림만 목적지로 해석하며 앱 이름이나 회전 안내는 전송하지 않는다. */
    fun notification(packageName: String, key: String, title: String, text: String, now: Long): String? {
        if (!supports(packageName)) return null
        if (!isTeslaNavigationGuidance(packageName, title, text)) return null
        val active = guidance[packageName]?.takeIf { it.key == key }
            ?: Guidance(key, now).also { guidance[packageName] = it }
        val direct = when (packageName) {
            "com.skt.tmap.ku", "com.skt.skaf.l001mtm091" -> text.split('>').lastOrNull { it.isNotBlank() }
            "com.locnall.KimGiSa" -> Regex("^목적지\\s*:\\s*(.+)$").matchEntire(text)?.groupValues?.get(1)
            else -> null
        }?.let(::normalize)
        val cached = if (active.sent == null) candidates[packageName]?.takeIf { now - it.observedAt in 0..60_000 }?.text else null
        return (direct ?: cached)?.let { reserve(active, it) }
    }

    /** 같은 안내 알림이 유지된 채 목적지만 바뀌면 직전 전송값과 다를 때만 다시 예약한다. */
    fun reroute(packageName: String, text: String): String? {
        val active = guidance[packageName] ?: return null
        return reserve(active, normalize(text) ?: return null)
    }

    /** 안심주행에서 길안내로 바뀐 시점을 새 안내 시작으로 보고 최근 1분 화면 후보를 결합한다. */
    fun restart(packageName: String, now: Long): String? {
        val active = guidance[packageName] ?: return null
        active.startedAt = now
        return candidates[packageName]?.takeIf { now - it.observedAt in 0..60_000 }?.text?.let { reserve(active, it) }
    }

    /** 안심주행 진입 전 후보와 미전송 예약을 버리되 살아 있는 안내 알림은 유지한다. */
    fun safeDrive(packageName: String) {
        candidates.remove(packageName)
        guidance[packageName]?.sent = null
    }

    /** 해당 안내 알림이 사라지면 새 안내에서 과거 목적지를 재사용하지 않는다. */
    fun removed(packageName: String, key: String) {
        if (guidance[packageName]?.key == key) {
            guidance.remove(packageName)
            candidates.remove(packageName)
        }
    }

    /** 설정 OFF는 화면 캐시와 전송 예약까지 제거한다. */
    fun clear() { candidates.clear(); guidance.clear() }

    /** 화면 후보가 보완한 안내를 정확한 알림 키와 연결한다. */
    fun activeKey(packageName: String): String? = guidance[packageName]?.key

    /** 실행 전에 예약해 응답 유실이나 반복 알림이 같은 목적지를 다시 보내지 못하게 한다. */
    private fun reserve(active: Guidance, text: String): String? {
        if (active.sent == text) return null
        active.sent = text
        return text
    }

    companion object {
        val packages = setOf("com.skt.tmap.ku", "com.skt.skaf.l001mtm091", "com.locnall.KimGiSa", "com.nhn.android.nmap")

        /** 출처를 정확한 패키지 목록으로 제한한다. */
        fun supports(packageName: String): Boolean = packageName in packages

        /** 자리표시자·제어문자·과도한 입력을 목적지로 보내지 않는다. */
        fun normalize(value: String): String? {
            if (value.any { it.code < 32 && it !in "\n\r\t" }) return null
            val text = normalizeTeslaRoadSpacing(value.trim().replace(Regex("\\s+"), " "))
            // 긴 목적지 링크도 좌표를 먼저 확인해 장소명·경로 옵션 없이 고정된 위치만 남긴다.
            if (text.length <= 2048) teslaDestinationPoint(text)?.let { return "${it.latitude},${it.longitude}" }
            if (text.length !in 1..200) return null
            if (text in setOf("출발", "도착", "경유", "출발지 입력", "도착지 입력", "경유지 입력", "현재 위치", "내 위치", "길찾기", "내비게이션 - 안내 중", "안심주행", "출입구 변경", "출입구 선택", "출발지와 도착지 바꾸기", "경유지 추가",
                    // 네이버 경로 화면 0.9.200 실기기 판독에서 출발·도착 칸과 섞인 조작 글자.
                    "출발지 도착지 전환", "닫기", "더보기", "입구", "출구")) return null
            return text
        }
    }
}

internal data class NavigationScreenText(val text: String, val top: Int, val left: Int, val isButton: Boolean = false,
                                         val viewId: String? = null)

/** 실제 안내 판정을 공유해 테스트 보조창도 검색·안심주행 알림에는 뜨지 않게 한다. */
internal fun isTeslaNavigationGuidance(packageName: String, title: String, text: String): Boolean = when (packageName) {
    "com.skt.tmap.ku", "com.skt.skaf.l001mtm091" -> title == "경로주행" && text != "안심주행"
    "com.locnall.KimGiSa" -> title in listOf("길안내 주행 중", "보험을 켜고 길안내 주행 중")
    "com.nhn.android.nmap" -> text == "내비게이션 - 안내 중"
    else -> false
}

internal enum class NaverGuidanceMode { ROUTE, SAFE_DRIVE }

// 네이버 안내 화면 판정 (미리보기 제외 -> 도착 시각 -> 길안내, 안내종료만 -> 안심주행)
/** 두 모드의 알림 문구가 같아 화면으로 구분한다. 안심주행도 카메라 거리를, 경로 미리보기도 소요 시간을 보여 도착 시각만 근거로 쓴다. */
internal fun naverGuidanceMode(entries: List<NavigationScreenText>): NaverGuidanceMode? {
    val texts = entries.map { it.text.trim() }
    if ("안내시작" in texts) return null
    val arrival = Regex("^(오전|오후)?\\s*\\d{1,2}:\\d{2}\\s*([AaPp]\\.?[Mm]\\.?)?$")
    return when {
        texts.any(arrival::matches) -> NaverGuidanceMode.ROUTE
        "안내종료" in texts -> NaverGuidanceMode.SAFE_DRIVE
        else -> null
    }
}

/** 네이버 안내 중 경로 미리보기(안내시작 버튼)의 상단 출발·도착 칸만 골라 새 도착지를 읽는다. */
internal fun naverGuidanceRouteDestination(entries: List<NavigationScreenText>): String? {
    if (entries.none { it.text.trim() == "안내시작" }) return null
    // 상단 닫기·더보기 버튼 간격으로 출발·도착 칸 영역을 정해 지도 글자와 하단 경로 카드를 뺀다.
    val close = entries.filter { it.text.trim() == "닫기" }.minByOrNull { it.top } ?: return null
    val more = entries.filter { it.text.trim() == "더보기" && it.top > close.top }.minByOrNull { it.top } ?: return null
    val bottom = more.top + (more.top - close.top)
    return teslaDestinationFromScreen("com.nhn.android.nmap", entries.filter { it.top in close.top..bottom })
}

private val NAVER_ROUTE_MODE_TAB = Regex("^(대중교통|자동차|도보|자전거|택시)(\\s.*)?$")

/** 내비별 고정 화면 영역에서 도착지를 읽으며 출발지와 입력 자리표시자는 제외한다. */
internal fun teslaDestinationFromScreen(packageName: String, entries: List<NavigationScreenText>): String? =
    readTeslaDestinationFromScreen(packageName, entries).destination

/** 실차 재현 기회가 적어 판독 실패가 어느 규칙에서 났는지 장소 글자 없이 사유로 남긴다. */
internal data class ScreenDestinationRead(val destination: String?, val reason: String)

internal fun readTeslaDestinationFromScreen(packageName: String, entries: List<NavigationScreenText>): ScreenDestinationRead {
    if (packageName == "com.locnall.KimGiSa") {
        val found = entries.firstNotNullOfOrNull { entry ->
            Regex("^출발\\s+.+?,\\s*도착\\s+(.+)$").matchEntire(entry.text.trim())
                ?.groupValues?.get(1)?.let(TeslaNavigationDestination::normalize)
        }
        return ScreenDestinationRead(found, if (found == null) "출발·도착 문구 없음" else "읽음")
    }
    if (packageName != "com.nhn.android.nmap") return ScreenDestinationRead(null, "지원하지 않는 내비")
    val placeholders = setOf("도착지 입력", "출발지 입력", "경유지 입력", "Enter destination", "Enter starting point", "Enter stop", "目的地入力", "出発地入力", "経由地入力", "输入目的地", "输入出发地", "输入经由地")
    // 도착지가 비어 있으면 출발지를 마지막 필드라고 오인하지 않는다.
    if (entries.any { it.text.trim() in setOf("도착지 입력", "Enter destination", "目的地入力", "输入目的地") }) return ScreenDestinationRead(null, "도착지 칸 비어 있음")
    val boundary = entries.filter { it.text.trim() in placeholders }.minOfOrNull { it.top }
    val allFields = entries.filter { !it.isButton && (boundary == null || it.top < boundary) }
        .sortedWith(compareBy<NavigationScreenText> { it.top }.thenBy { it.left })
        .mapNotNull { entry -> TeslaNavigationDestination.normalize(entry.text)?.let { entry.copy(text = it) } }
    // 도착지 아래 별도 출입구 행(응급실입구 등 장소마다 다른 이름)은 행 전체를 뺀다.
    // 구형 화면처럼 출입구 버튼이 도착지와 같은 행이면 그 행이 유일한 후보라 그대로 둔다.
    val entranceRows = entries.filter { it.text.trim() in setOf("출입구 변경", "출입구 선택") }.map { it.top }.toSet()
    // 네이버 6.14.0.12부터 출발·도착 칸 아래 이동수단 탭 행(대중교통·자동차·도보·자전거, 선택 탭은 소요 시간 포함)이
    // 같은 영역에 들어와 후보가 6개가 됐다(2026-12-20 실차 덤프). 탭 이름이 한 행에 둘 이상일 때만 행 전체를 빼 같은 이름의 장소는 남긴다.
    val modeTabRows = entries.groupBy { it.top }
        .filterValues { row -> row.count { NAVER_ROUTE_MODE_TAB.matches(it.text.trim()) } >= 2 }.keys
    val fields = allFields.filter { it.top !in entranceRows && it.top !in modeTabRows }.ifEmpty { allFields }
    // 도착 라벨이 노출된 화면은 그 행만 읽고, 라벨 없는 구형 화면은 출발·도착 두 필드일 때만 허용한다.
    val destinationLabel = entries.firstOrNull { it.text.trim() == "도착" }
    if (destinationLabel != null) {
        val row = fields.filter { it.top == destinationLabel.top }.map { it.text }.distinct()
        return ScreenDestinationRead(row.singleOrNull(), if (row.size == 1) "읽음" else "도착 행 글자 ${row.size}개")
    }
    val values = fields.map { it.text }.distinct()
    return when {
        values.isEmpty() -> ScreenDestinationRead(null, "후보 글자 없음")
        values.size > 2 -> ScreenDestinationRead(null, "라벨 없는 후보 ${values.size}개(최대 2)")
        else -> ScreenDestinationRead(values.last(), "읽음")
    }
}
