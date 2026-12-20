package com.wemade.teslamacro.data.nav

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.cash.paparazzi.Paparazzi
import com.wemade.teslamacro.data.settings.SettingsStore
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TeslaNavigationShareTest {
    @get:Rule val paparazzi = Paparazzi()
    @get:Rule val temporary = TemporaryFolder()
    private val naver = "com.nhn.android.nmap"

    /** 종료된 경로의 거리는 지우고 같은 목적지의 새 관측도 최댓값이 아닌 최신값을 쓴다. */
    @Test fun distanceBelongsToTheCurrentDestinationAndRoute() = runTest {
        val context = paparazzi.context
        val store = SettingsStore(context, PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.newFolder().resolve("settings.preferences_pb")
        })
        val near = com.wemade.teslamacro.domain.macro.GeoPoint(1.0, 1.0)
        val local = TeslaDestinationCandidate("가까운 후보", near.copy(latitude = 1.009))
        val distant = TeslaDestinationCandidate("먼 후보", near.copy(latitude = 1.69))
        val share = TeslaNavigationShare(context, store, NaverNavigator(context), backgroundScope,
            currentPoint = { near }, lookup = { _, _ -> listOf(local, distant) })
        // 새 경로의 긴 거리 자체는 버리지 않아 실제 먼 목적지도 선택할 수 있어야 한다.
        share.routeDistance(100_000, "중앙공원")
        startRoute(share, "중앙공원")
        runCurrent()
        assertEquals(distant, share.selection.value?.preview)
        share.clear()
        share.routeDistance(100_000, "중앙공원")
        share.routeDistance(1_000, "중앙공원")
        startRoute(share, "중앙공원")
        runCurrent()
        assertEquals(local, share.selection.value?.preview)
        share.clear()
        share.routeDistance(100_000, "다른 목적지")
        startRoute(share, "중앙공원")
        runCurrent()
        assertEquals(local, share.selection.value?.preview)
        share.clear()
        share.routeDistance(100_000, "중앙공원")
        share.routeDistance(null, "중앙공원")
        startRoute(share, "중앙공원")
        runCurrent()
        assertEquals(local, share.selection.value?.preview)
    }

    /** 좌표 목적지는 미리보기에 유지하되 로컬 진단 기록에는 원문을 남기지 않는다. */
    @Test fun coordinateDestinationDoesNotEnterDiagnosticLog() = runTest {
        val context = paparazzi.context
        val store = SettingsStore(context, PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.newFolder().resolve("settings.preferences_pb")
        })
        val share = TeslaNavigationShare(context, store, NaverNavigator(context), backgroundScope,
            lookup = { _, _ -> error("좌표는 지오코딩하지 않는다") })
        com.wemade.teslable.DiagLog.clear()
        startRoute(share, "1.123456,2.654321")
        runCurrent()
        assertNotNull(share.selection.value?.preview)
        val log = com.wemade.teslable.DiagLog.lines.value.joinToString("\n")
        assertFalse(log.contains("1.123456"))
        assertFalse(log.contains("2.654321"))
    }

    /** 실제 알림·화면 판독 순서로 공유 예약을 시작하되 테스트 모드가 실차 전송을 막는다. */
    private suspend fun startRoute(share: TeslaNavigationShare, destination: String) {
        share.screen(naver, destination)
        share.notification(naver, "route", "네이버 지도", "내비게이션 - 안내 중")
        share.naverScreen(NaverGuidanceMode.ROUTE)
    }

    /** 최근 검색 캐시가 있어도 안심주행에서는 조회를 시작하지 않는다. */
    @Test fun safeDriveDoesNotResolveCachedDestination() = runTest {
        val context = paparazzi.context
        val store = SettingsStore(context, PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.newFolder().resolve("settings.preferences_pb")
        })
        store.setTeslaNavigationTestMode(true)
        var lookups = 0
        val share = TeslaNavigationShare(context, store, NaverNavigator(context), backgroundScope,
            lookup = { _, _ -> lookups++; emptyList() })
        share.screen(naver, "서울역")
        share.notification(naver, "route", "네이버 지도", "내비게이션 - 안내 중")
        runCurrent()
        assertEquals(0, lookups)
        share.naverScreen(NaverGuidanceMode.SAFE_DRIVE)
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(0, lookups)
        assertNull(share.selection.value)
        // 반복 안심주행 프레임은 새 검색 후보를 지우거나 먼저 소비하지 않는다.
        share.screen(naver, "서울역")
        share.naverScreen(NaverGuidanceMode.SAFE_DRIVE)
        share.naverScreen(NaverGuidanceMode.ROUTE)
        runCurrent()
        assertEquals(1, lookups)
        share.naverScreen(NaverGuidanceMode.ROUTE)
        runCurrent()
        assertEquals(1, lookups)
    }

    /** 알림보다 먼저 판독된 안심주행은 찾지 못함 알림 없이 실제 길안내 전환을 기다린다. */
    @Test fun automaticSafeDriveBeforeNotificationWaitsForRealRoute() = runTest {
        val context = paparazzi.context
        val store = SettingsStore(context, PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.newFolder().resolve("settings.preferences_pb")
        })
        store.setTeslaNavigationTestMode(true)
        var lookups = 0
        val notices = mutableListOf<String>()
        val share = TeslaNavigationShare(context, store, NaverNavigator(context), backgroundScope,
            lookup = { _, _ -> lookups++; emptyList() }, notify = { notices += it })
        share.naverScreen(NaverGuidanceMode.SAFE_DRIVE)
        share.notification(naver, "route", "네이버 지도", "내비게이션 - 안내 중")
        runCurrent()
        advanceTimeBy(5_001)
        runCurrent()
        assertNull(share.selection.value)
        assertEquals(0, lookups)
        assertTrue(notices.isEmpty())
        share.screen(naver, "서울역")
        share.naverScreen(NaverGuidanceMode.ROUTE)
        runCurrent()
        assertEquals(1, lookups)
        share.naverScreen(NaverGuidanceMode.ROUTE)
        runCurrent()
        assertEquals(1, lookups)
    }

    /** 실기기에서 안심주행 화면은 알림보다 약 9초 먼저 판독됐다. 이때 찾지 못함 알림을 띄우지 않고 30초 넘은 기록은 쓰지 않는다. */
    @Test fun safeDriveSeenSecondsBeforeNotificationSuppressesNotFound() = runTest {
        val context = paparazzi.context
        val store = SettingsStore(context, PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.newFolder().resolve("settings.preferences_pb")
        })
        store.setTeslaNavigationTestMode(true)
        var now = 1_000_000L
        val notices = mutableListOf<String>()
        val share = TeslaNavigationShare(context, store, NaverNavigator(context), backgroundScope,
            notify = { notices += it }, clock = { now })
        share.naverScreen(NaverGuidanceMode.SAFE_DRIVE)
        now += 9_400
        share.notification(naver, "safe", "네이버 지도", "내비게이션 - 안내 중")
        runCurrent()
        now += 5_001
        advanceTimeBy(5_001)
        runCurrent()
        assertTrue(notices.isEmpty())
        share.clear()
        share.naverScreen(NaverGuidanceMode.SAFE_DRIVE)
        now += 31_000
        share.notification(naver, "later", "네이버 지도", "내비게이션 - 안내 중")
        runCurrent()
        now += 5_001
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(listOf(NOT_FOUND_MESSAGE), notices)
    }

    @Test fun unknownScreenInvalidatesSafeDriveBeforeNotification() = runTest {
        val context = paparazzi.context
        val store = SettingsStore(context, PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.newFolder().resolve("settings.preferences_pb")
        })
        store.setTeslaNavigationTestMode(true)
        val notices = mutableListOf<String>()
        val share = TeslaNavigationShare(context, store, NaverNavigator(context), backgroundScope, notify = { notices += it })
        share.naverScreen(NaverGuidanceMode.SAFE_DRIVE)
        share.naverScreen(null)
        share.notification(naver, "route", "네이버 지도", "내비게이션 - 안내 중")
        runCurrent()
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(listOf(NOT_FOUND_MESSAGE), notices)
    }

    /** 화면 목적지를 못 읽으면 입력창 대신 토스트만 한 번 띄우고, 늦게 판독된 목적지는 그대로 처리한다. */
    @Test fun unreadDestinationOnlyShowsNotFoundToast() = runTest {
        val context = paparazzi.context
        val store = SettingsStore(context, PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.newFolder().resolve("settings.preferences_pb")
        })
        store.setTeslaNavigationTestMode(true)
        val found = TeslaDestinationCandidate("서울 중구 한강대로 405")
        val notices = mutableListOf<String>()
        val share = TeslaNavigationShare(context, store, NaverNavigator(context), backgroundScope,
            lookup = { _, _ -> listOf(found) }, notify = { notices += it })
        share.notification(naver, "route", "네이버 지도", "내비게이션 - 안내 중")
        runCurrent()
        advanceTimeBy(5_001)
        runCurrent()
        assertNull(share.selection.value)
        assertEquals(listOf(NOT_FOUND_MESSAGE), notices)
        share.screen(naver, "서울역")
        share.naverScreen(NaverGuidanceMode.ROUTE)
        runCurrent()
        assertEquals(found, share.selection.value?.preview)
        assertEquals(1, notices.size)
    }

    /** 주소 조회가 실패해도 입력창 없이 찾지 못했다고만 알린다. */
    @Test fun lookupFailureOnlyShowsNotFoundToast() = runTest {
        val context = paparazzi.context
        val store = SettingsStore(context, PreferenceDataStoreFactory.create(scope = backgroundScope) {
            temporary.newFolder().resolve("settings.preferences_pb")
        })
        store.setTeslaNavigationTestMode(true)
        val notices = mutableListOf<String>()
        val share = TeslaNavigationShare(context, store, NaverNavigator(context), backgroundScope,
            lookup = { _, _ -> error("조회 실패") }, notify = { notices += it })
        startRoute(share, "서울역")
        runCurrent()
        assertNull(share.selection.value)
        assertEquals(listOf(NOT_FOUND_MESSAGE), notices)
    }
}
