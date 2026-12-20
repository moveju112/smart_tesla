package com.wemade.teslamacro.data.nav

import app.cash.paparazzi.Paparazzi
import com.wemade.teslable.DiagLog
import com.wemade.teslamacro.data.diag.maskDiagnosticLine
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class NavigationScreenDiagnosticsTest {
    // DiagLog가 android.util.Log를 쓰므로 기존 진단 테스트처럼 layoutlib 환경에서 실행한다.
    @get:Rule val paparazzi = Paparazzi()
    private val naver = "com.nhn.android.nmap"
    private val place = "수원역"
    private val address = "경기 수원시 팔달구 덕영대로 924"

    /** 판독 실패 사유가 규칙별로 달라 한 번의 실차 로그로 고칠 규칙을 고를 수 있다. */
    @Test fun `네이버 판독 실패는 규칙별 사유를 남긴다`() {
        fun reason(vararg entries: NavigationScreenText) = readTeslaDestinationFromScreen(naver, entries.toList()).reason
        assertEquals("도착지 칸 비어 있음", reason(NavigationScreenText(address, 0, 0), NavigationScreenText("도착지 입력", 60, 0)))
        assertEquals("도착 행 글자 2개", reason(NavigationScreenText("도착", 60, 0), NavigationScreenText(place, 60, 100),
            NavigationScreenText("$place 1호선", 60, 200)))
        assertEquals("라벨 없는 후보 3개(최대 2)", reason(NavigationScreenText(address, 0, 0), NavigationScreenText(place, 60, 0),
            NavigationScreenText("1호선", 90, 0)))
        assertEquals("후보 글자 없음", reason(NavigationScreenText("닫기", 0, 0)))
        val read = readTeslaDestinationFromScreen(naver, listOf(NavigationScreenText(address, 0, 0), NavigationScreenText(place, 60, 0)))
        assertEquals(place, read.destination)
        assertEquals("읽음", read.reason)
        assertEquals("출발·도착 문구 없음", readTeslaDestinationFromScreen("com.locnall.KimGiSa", listOf(NavigationScreenText(place, 0, 0))).reason)
    }

    /** 장소·주소 원문 없이 위치·버튼·view id·길이·문자 종류와 알려진 조작 문구만 남긴다. */
    @Test fun `화면 구조는 장소 글자를 가리고 배치를 남긴다`() {
        val shape = redactedScreenShape(listOf(
            NavigationScreenText(place, 285, 100, viewId = "tv_goal"), NavigationScreenText(address, 168, 100),
            NavigationScreenText(place, 285, 100), NavigationScreenText("닫기", 130, 0, isButton = true),
            NavigationScreenText("오후 1:05", 900, 0), NavigationScreenText("757m", 950, 0),
            NavigationScreenText("1.123456,2.654321", 990, 0),
        ))
        assertFalse(shape.contains(place))
        assertFalse(shape.contains("덕영대로"))
        assertFalse(shape.contains("1.123456"))
        assertEquals("130,0B=\"닫기\" 168,100=#1(19HD_) 285,100@tv_goal=#2(3H) 285,100=#2(3H) 900,0=<시각> 950,0=<거리> 990,0=#3(17DS)", shape)
    }

    /** 찾지 못함 기록은 최근 화면 흐름을 업로드 상한 안의 줄로 남기고 업로드 가림 대상이 아니다. */
    @Test fun `찾지 못함 때 최근 화면 구조를 원문 없이 기록한다`() {
        DiagLog.clear()
        NavigationScreenDiagnostics.clear()
        val many = List(120) { NavigationScreenText("$place $it", it * 10, 0, viewId = "item_$it") }
        NavigationScreenDiagnostics.rememberRegion(-200_000, "오래된 화면", listOf(NavigationScreenText(place, 0, 0)))
        NavigationScreenDiagnostics.rememberRegion(1_000, "route_search_bar 미판독", many)
        NavigationScreenDiagnostics.rememberRegion(1_100, "route_search_bar 미판독", many)
        // 안내 중 자주 바뀌는 전체 화면이 많아도 직전 목적지 영역은 남아야 한다.
        repeat(6) { NavigationScreenDiagnostics.rememberScreen(2_000L + it, "전체 화면 · 모드=ROUTE",
            listOf(NavigationScreenText("안내종료", it, 0)), listOf("map", "btn_end")) }
        NavigationScreenDiagnostics.failedRead("route_search_bar", "라벨 없는 후보 3개(최대 2)", many)
        NavigationScreenDiagnostics.failedRead("route_search_bar", "라벨 없는 후보 3개(최대 2)", many)
        NavigationScreenDiagnostics.dump(7_000, "안내 시작 후 5초 화면 목적지 없음")
        val lines = DiagLog.lines.value
        val joined = lines.joinToString("\n")
        assertFalse(joined.contains(place))
        assertTrue(joined.contains("사유=라벨 없는 후보 3개(최대 2)"))
        assertTrue(joined.contains("최근 5개"))
        assertTrue(joined.contains("6초 전 route_search_bar 미판독"))
        assertTrue(joined.contains("ids=map,btn_end"))
        assertFalse(joined.contains("오래된 화면"))
        // 같은 실패 구조는 한 번만 즉시 기록한다.
        assertEquals(1, lines.count { it.contains("미판독 · 사유=") && it.contains(" 1/") })
        lines.forEach {
            assertTrue(it.length < 1_000)
            assertEquals(it, maskDiagnosticLine(it))
        }
    }

    /**
     * 네이버 6.14.0.12 실차 덤프(2026-12-20, route_search_bar 9~12항목): 출발(84)·도착(166) 아래에
     * 이동수단 탭 행(230 또는 출입구 행 아래 312)이 생겨 라벨 없는 후보가 6개가 됐다. 탭과 출입구 행을 빼고 도착을 읽는다.
     */
    @Test fun `네이버 6_14 경로 화면의 이동수단 탭 행을 목적지 후보에서 뺀다`() {
        val head = listOf(
            NavigationScreenText("인천 검단구 청마로34번길 6", 84, 162), NavigationScreenText("닫기", 88, 1092),
            NavigationScreenText("경유지 추가", 123, 996), NavigationScreenText("출발지 도착지 전환", 129, 60),
            NavigationScreenText("더보기", 158, 1092), NavigationScreenText(place, 166, 162),
        )
        fun tabs(top: Int, car: String) = listOf(NavigationScreenText("대중교통", top, 113), NavigationScreenText(car, top, 384),
            NavigationScreenText("도보", top, 722), NavigationScreenText("자전거", top, 991))
        assertEquals(place, readTeslaDestinationFromScreen(naver, head + tabs(230, "자동차")).destination)
        assertEquals(place, readTeslaDestinationFromScreen(naver, head + tabs(230, "자동차 15분")).destination)
        // 출입구 행이 끼면 탭 행이 아래(312)로 밀린다.
        assertEquals(place, readTeslaDestinationFromScreen(naver, head + listOf(NavigationScreenText("수원역 동측출입구", 254, 64),
            NavigationScreenText("출입구 변경", 254, 979)) + tabs(312, "자동차 1시간")).destination)
        // 탭 이름만 같은 실제 장소명은 탭 행이 아니면 그대로 읽는다.
        assertEquals("도보", teslaDestinationFromScreen(naver, listOf(NavigationScreenText("현재 위치", 0, 0), NavigationScreenText("도보", 60, 0))))
    }

    /** 새 실패 요약은 서버 업로드에서 가려지지 않아 사유를 원격으로 볼 수 있다. */
    @Test fun `미판독 요약은 업로드에서 사유가 유지된다`() {
        val line = "테슬라 내비 연동 — 화면 목적지 미판독 · 사유=도착 행 글자 2개 · 항목 7개"
        assertEquals(line, maskDiagnosticLine(line))
    }
}
