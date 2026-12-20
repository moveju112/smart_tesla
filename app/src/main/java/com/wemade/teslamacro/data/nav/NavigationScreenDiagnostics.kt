package com.wemade.teslamacro.data.nav

import com.wemade.teslable.DiagLog

// 화면 구조 진단 (판독 실패 즉시 기록 -> 최근 화면 구조 보관 -> 찾지 못함 때 한꺼번에 기록)
/**
 * 실차 재현은 운전자가 태블릿을 만질 때만 가능해 한 번의 실패로 판독 규칙을 고칠 수 있게 화면 구조를 남긴다.
 * 진단 로그는 서버로 올라가고 공유되므로 장소·주소 원문 대신 위치·버튼·view id·글자 길이/종류와 알려진 조작 문구만 쓴다.
 */
internal object NavigationScreenDiagnostics {
    private data class Snapshot(val at: Long, val label: String, val shape: String)
    // 안내 중 전체 화면은 자주 바뀌므로 목적지 영역과 따로 보관해 직전 경로 화면이 밀려나지 않게 한다.
    private val regions = ArrayDeque<Snapshot>()
    private val screens = ArrayDeque<Snapshot>()
    private var lastFailure: String? = null

    /** 목적지 영역 판독 결과를 보관한다. 같은 구조가 이어지면 다시 넣지 않는다. */
    @Synchronized
    fun rememberRegion(at: Long, label: String, entries: List<NavigationScreenText>) =
        keep(regions, Snapshot(at, label, redactedScreenShape(entries).take(SNAPSHOT_CHARS)))

    /** 영역 이름이 바뀐 경우를 구분하도록 전체 화면의 view id 목록과 배치를 보관한다. */
    @Synchronized
    fun rememberScreen(at: Long, label: String, entries: List<NavigationScreenText>, viewIds: Collection<String>) {
        val ids = "ids=" + viewIds.take(MAX_IDS).joinToString(",") + " | "
        keep(screens, Snapshot(at, label, (ids + redactedScreenShape(entries)).take(SNAPSHOT_CHARS)))
    }

    private fun keep(queue: ArrayDeque<Snapshot>, snapshot: Snapshot) {
        if (queue.lastOrNull()?.let { it.label == snapshot.label && it.shape == snapshot.shape } == true) return
        queue.addLast(snapshot)
        while (queue.size > KEEP_EACH) queue.removeFirst()
    }

    /** 판독 실패는 바로 남기되 같은 구조의 반복 실패는 한 번만 쓴다. */
    @Synchronized
    fun failedRead(area: String, reason: String, entries: List<NavigationScreenText>) {
        val shape = redactedScreenShape(entries)
        if (shape == lastFailure) return
        lastFailure = shape
        write("$area 미판독 · 사유=$reason · 항목 ${entries.size}개", shape)
    }

    /** 찾지 못함 시점에 최근 화면 흐름을 함께 남겨 재현 없이 원인 화면을 구분한다. */
    @Synchronized
    fun dump(now: Long, reason: String) {
        val window = (regions + screens).filter { now - it.at in 0..WINDOW_MILLIS }.sortedBy { it.at }
        DiagLog.add("테슬라 내비 연동 — 화면 구조 기록 · $reason · 최근 ${window.size}개")
        window.forEach { write("${(now - it.at) / 1_000}초 전 ${it.label}", it.shape) }
    }

    @Synchronized
    fun clear() { regions.clear(); screens.clear(); lastFailure = null }

    // 업로드 상한(줄당 1,000자) 안에 들도록 나눠 쓴다.
    private fun write(title: String, shape: String) {
        val parts = shape.chunked(LINE_CHARS).ifEmpty { listOf("(글자 없음)") }
        parts.forEachIndexed { index, part ->
            DiagLog.add("테슬라 내비 연동 — 화면 구조 [$title ${index + 1}/${parts.size}] $part")
        }
    }

    private const val KEEP_EACH = 4
    private const val WINDOW_MILLIS = 90_000L
    private const val MAX_IDS = 80
    private const val SNAPSHOT_CHARS = 2_400
    private const val LINE_CHARS = 800
}

// 알려진 조작·자리표시 문구는 장소 정보가 아니므로 그대로 남겨 판독 규칙과 직접 대조한다.
private val SCREEN_LABELS = setOf(
    "출발", "도착", "경유", "출발지 입력", "도착지 입력", "경유지 입력", "현재 위치", "내 위치", "길찾기",
    "내비게이션 - 안내 중", "안심주행", "출입구 변경", "출입구 선택", "출발지와 도착지 바꾸기", "경유지 추가",
    "출발지 도착지 전환", "닫기", "더보기", "입구", "출구", "안내시작", "안내종료", "나중에 출발", "지도", "검색",
    "음성 검색", "내 위치 보기", "실시간 추천", "경로 옵션", "뒤로", "뒤로 가기", "저장", "공유", "전화", "출발지", "도착지",
    "Enter destination", "Enter starting point", "Enter stop", "대중교통", "자동차", "도보", "자전거", "택시",
)
private val ARRIVAL = Regex("^(오전|오후)?\\s*\\d{1,2}:\\d{2}\\s*([AaPp]\\.?[Mm]\\.?)?$")
private val DISTANCE = Regex("^\\d+(\\.\\d+)?\\s*(m|km)$")
private val DURATION = Regex("^(\\d+\\s*시간)?\\s*(\\d+\\s*분)?$")

// 화면 글자 가림 (알려진 문구·시각·거리 -> 그대로/종류, 나머지 -> 같은 글자끼리 같은 번호·길이·문자 종류)
/** 같은 글자는 같은 번호로 묶어 text와 설명이 겹치는지, 몇 줄인지, 어떤 규칙에서 걸렸는지 원문 없이 판단하게 한다. */
internal fun redactedScreenShape(entries: List<NavigationScreenText>): String {
    val numbers = mutableMapOf<String, Int>()
    return entries.sortedWith(compareBy<NavigationScreenText> { it.top }.thenBy { it.left }).joinToString(" ") { entry ->
        val text = entry.text.trim()
        val token = when {
            text in SCREEN_LABELS -> "\"$text\""
            text.isEmpty() -> "<빈칸>"
            ARRIVAL.matches(text) -> "<시각>"
            DISTANCE.matches(text) -> "<거리>"
            DURATION.matches(text) -> "<시간>"
            text.all { it.isDigit() } -> "<숫자${text.length}>"
            else -> {
                val number = numbers.getOrPut(text) { numbers.size + 1 }
                val rejected = if (TeslaNavigationDestination.normalize(text) == null) "x" else ""
                "#$number(${text.length}${textKinds(text)}$rejected)"
            }
        }
        "${entry.top},${entry.left}${if (entry.isButton) "B" else ""}${entry.viewId?.let { "@$it" } ?: ""}=$token"
    }
}

/** 한글(H)·숫자(D)·영문(L)·기호(S)·공백(_) 포함 여부만 남긴다. */
private fun textKinds(text: String): String = buildString {
    if (text.any { it in '가'..'힣' }) append('H')
    if (text.any { it.isDigit() }) append('D')
    if (text.any { it in 'a'..'z' || it in 'A'..'Z' }) append('L')
    if (text.any { !it.isLetterOrDigit() && !it.isWhitespace() }) append('S')
    if (text.any { it.isWhitespace() }) append('_')
}
