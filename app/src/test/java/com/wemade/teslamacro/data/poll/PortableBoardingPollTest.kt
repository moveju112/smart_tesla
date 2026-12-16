package com.wemade.teslamacro.data.poll

import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.cash.paparazzi.Paparazzi
import com.wemade.teslamacro.data.macro.RuleStore
import com.wemade.teslamacro.data.settings.DeviceMode
import com.wemade.teslamacro.data.settings.SettingsStore
import com.wemade.teslamacro.domain.command.VehicleCommand
import com.wemade.teslamacro.domain.gateway.EnrollmentState
import com.wemade.teslamacro.domain.gateway.LinkState
import com.wemade.teslamacro.domain.gateway.VehicleConnectionUnavailableException
import com.wemade.teslamacro.domain.gateway.VehicleGateway
import com.wemade.teslamacro.domain.macro.ActionStep
import com.wemade.teslamacro.domain.macro.Condition
import com.wemade.teslamacro.domain.macro.GeoPoint
import com.wemade.teslamacro.domain.macro.ForecastMetric
import com.wemade.teslamacro.domain.macro.MacroRule
import com.wemade.teslamacro.domain.macro.MacroRunner
import com.wemade.teslamacro.domain.macro.Reading
import com.wemade.teslamacro.domain.macro.Trigger
import com.wemade.teslamacro.domain.model.Signal
import com.wemade.teslamacro.domain.model.StateCategory
import com.wemade.teslamacro.domain.model.VehicleSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 기존 Android 테스트 환경으로 실제 폴러의 확인·종료·중복 방지 흐름을 가상 시간에 검증한다. */
@OptIn(ExperimentalCoroutinesApi::class)
class PortableBoardingPollTest {
    @get:Rule
    val paparazzi = Paparazzi()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /** 앱을 내린 뒤에도 확인된 주행을 읽고 P단 수신 뒤 연결을 놓는다. */
    @Test fun historyKeepsDrivingInBackgroundAndReleasesAtPark() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setHistoryEnabled(true)
        var shift = com.wemade.teslamacro.domain.model.ShiftState.DRIVE
        fixture.gateway.onRead = {
            fixture.snapshot(true).map { it.copy(shiftState = shift,
                categoryReadAt = it.categoryReadAt + (StateCategory.DRIVE to it.timestampMillis)) }
        }
        fixture.poller.setAppVisible(true)
        fixture.start()
        fixture.poller.setAppVisible(false)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(LinkState.Ready, fixture.gateway.linkState.value)
        assertTrue(fixture.gateway.reads.size >= 24)
        assertTrue(fixture.gateway.reads.last().contains(StateCategory.LOCATION))
        shift = com.wemade.teslamacro.domain.model.ShiftState.PARK
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 차체 응답만 살아 있어도 D/R 수신이 멈추면 기록용 연결은 만료된다. */
    @Test fun historyReleasesWhenOnlyPartialResponsesRemain() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setHistoryEnabled(true)
        fixture.gateway.onRead = {
            fixture.snapshot(true).map { it.copy(shiftState = com.wemade.teslamacro.domain.model.ShiftState.DRIVE,
                categoryReadAt = it.categoryReadAt + (StateCategory.DRIVE to it.timestampMillis)) }
        }
        fixture.poller.setAppVisible(true)
        fixture.start()
        fixture.poller.setAppVisible(false)
        fixture.gateway.onRead = { fixture.snapshot(true) }
        advanceTimeBy(105_000)
        runCurrent()
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 목적지 수신만 켠 휴대 기기도 탑승을 확인하고 기존 정책대로 BLE를 놓는다. */
    @Test fun portableDestinationConfirmsPresenceWithoutChangingMode() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onRead = { fixture.snapshot(true) }
        val presence = mutableListOf<Boolean>()
        backgroundScope.launch { fixture.poller.freshPresence.collect { presence += it.present } }
        fixture.start()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf(true), presence)
        assertEquals(DeviceMode.PORTABLE, fixture.settings.settings.first().deviceMode)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertEquals(0, fixture.locationReads)
        assertEquals(0, fixture.forecastReads)
        val reads = fixture.gateway.reads.size
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(reads, fixture.gateway.reads.size)
        fixture.poller.stop()
    }

    /** 휴대 모드의 최초 착석 뒤 40초·90초가 지나도 단발 확인만으로 새 요청을 실행할 수 있다. */
    @Test fun portableDestinationRechecksAfterIdleAndReleasesConnection() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.start()
        for (wait in listOf(40_000L, 90_000L)) {
            advanceTimeBy(wait)
            runCurrent()
            val observation = fixture.poller.confirmDestinationPresence()
            assertEquals(true, observation?.present)
            assertEquals(testScheduler.currentTime, observation?.observedAt)
            assertEquals(setOf(StateCategory.BODY_CONTROLLER), fixture.gateway.reads.last())
            assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        }
        assertEquals(0, fixture.locationReads)
        assertEquals(0, fixture.forecastReads)
        fixture.poller.stop()
    }

    /** 사용자 연결 해제는 목적지 자동 재확인으로 취소하지 않는다. */
    @Test fun destinationConfirmationRespectsManualDisconnect() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.start()
        fixture.poller.disconnectUntilNextUse()
        val connections = fixture.gateway.connections
        assertNull(fixture.poller.confirmDestinationPresence())
        assertEquals(connections, fixture.gateway.connections)
        fixture.poller.stop()
    }

    /** 연결 지연이 예산을 넘으면 확인을 중단하고 휴대 모드 연결 소유권을 반환한다. */
    @Test fun destinationConfirmationTimeoutReleasesConnection() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onConnect = { delay(30_000L); Result.success(Unit) }
        assertNull(fixture.poller.confirmDestinationPresence())
        assertEquals(20_000L, testScheduler.currentTime)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
    }

    /** 목적지 수신도 빈 차에서는 60초 확인만 하고 전원 유지로 다시 연결하지 않는다. */
    @Test fun portableDestinationStopsCheckingEmptyCar() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.start()
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertEquals(0, fixture.boardings)
        assertEquals(1, fixture.gateway.connections)
        val reads = fixture.gateway.reads.size
        assertTrue(reads in 20..32)
        fixture.poller.setVehiclePowerConnected(true)
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(reads, fixture.gateway.reads.size)
        fixture.poller.stop()
    }

    /** 전원 복귀 뒤 늦게 켜진 블루투스도 새 VCSEC 착석 응답을 받은 뒤에만 수신 준비를 알린다. */
    @Test fun destinationWaitsForBluetoothReadinessBeforeCountingVehicleConnections() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        var vehicleConnections = 0
        fixture.gateway.onConnect = {
            if (testScheduler.currentTime < 6_000L) {
                Result.failure(VehicleConnectionUnavailableException("블루투스 준비 중"))
            } else {
                vehicleConnections++
                Result.success(Unit)
            }
        }
        fixture.gateway.onRead = { fixture.snapshot(true) }
        val presence = mutableListOf<Boolean>()
        backgroundScope.launch { fixture.poller.freshPresence.collect { presence += it.present } }
        fixture.start()
        advanceTimeBy(5_999)
        runCurrent()

        assertEquals(0, vehicleConnections)
        assertTrue(presence.isEmpty())
        assertTrue(fixture.gateway.reads.isEmpty())
        advanceTimeBy(2_001)
        runCurrent()

        assertTrue(fixture.gateway.connections > 2)
        assertEquals(1, vehicleConnections)
        assertEquals(listOf(true), presence)
        assertEquals(1, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 거치 목적지 수신은 첫 60초가 지나도 휴지 후 재접속해 신선한 착석 응답을 얻는다. */
    @Test fun mountedDestinationRecoversAfterInitialDeadline() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onConnect = {
            if (testScheduler.currentTime < 90_000L)
                Result.failure(VehicleConnectionUnavailableException("블루투스 준비 중"))
            else Result.success(Unit)
        }
        fixture.gateway.onRead = { fixture.snapshot(true) }
        val presence = mutableListOf<Boolean>()
        backgroundScope.launch { fixture.poller.freshPresence.collect { presence += it.present } }
        fixture.start()
        advanceTimeBy(60_000)
        runCurrent()
        val attempts = fixture.gateway.connections
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        advanceTimeBy(59_999)
        runCurrent()
        assertEquals(attempts, fixture.gateway.connections)
        assertTrue(presence.isEmpty())
        advanceTimeBy(30_001)
        runCurrent()
        assertTrue(fixture.gateway.connections > attempts)
        assertTrue(presence.contains(true))
        assertEquals(1, fixture.boardings)
        fixture.poller.stop()
    }

    /** 실제 연결 실패 두 번도 영구 중단하지 않고 휴지 뒤 다음 확인 예산으로 복구한다. */
    @Test fun mountedDestinationRetriesRealFailuresAfterRest() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onConnect = { attempt ->
            if (attempt <= 2) Result.failure(IllegalStateException("차량 연결 실패"))
            else Result.success(Unit)
        }
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.start()
        advanceTimeBy(59_000)
        runCurrent()
        assertEquals(2, fixture.gateway.connections)
        advanceTimeBy(40_000)
        runCurrent()
        assertEquals(3, fixture.gateway.connections)
        assertEquals(1, fixture.boardings)
        fixture.poller.stop()
    }

    /** 수신 해제·전원 해제는 만료 뒤 예약된 자동 복구도 막는다. */
    @Test fun mountedDestinationRecoveryRespectsStopConditions() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onConnect = { Result.failure(VehicleConnectionUnavailableException("준비 중")) }
        fixture.start()
        advanceTimeBy(60_000)
        runCurrent()
        val attempts = fixture.gateway.connections
        fixture.settings.setDestinationReceiveEnabled(false)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(attempts, fixture.gateway.connections)
        fixture.poller.setVehiclePowerConnected(false)
        fixture.settings.setDestinationReceiveEnabled(true)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(attempts, fixture.gateway.connections)
        fixture.poller.stop()
    }

    /** 첫 확인 창이 끝난 뒤 수동으로 끊어도 예약된 복구가 사용자 선택을 덮지 않는다. */
    @Test fun mountedDestinationRecoveryRespectsManualDisconnect() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onConnect = { Result.failure(VehicleConnectionUnavailableException("준비 중")) }
        fixture.start()
        advanceTimeBy(60_000)
        runCurrent()
        fixture.poller.disconnectUntilNextUse()
        val attempts = fixture.gateway.connections
        fixture.gateway.onConnect = { Result.success(Unit) }
        fixture.gateway.onRead = { fixture.snapshot(true) }
        advanceTimeBy(180_000)
        runCurrent()
        assertEquals(attempts, fixture.gateway.connections)
        assertEquals(0, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 재확인에서도 미착석 응답은 탑승으로 취급하지 않고 확인 창 종료 시 연결을 놓는다. */
    @Test fun mountedDestinationRecoveryStillRequiresPresence() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onRead = { fixture.snapshot(false) }
        fixture.start()
        advanceTimeBy(180_000)
        runCurrent()
        assertTrue(fixture.gateway.connections >= 2)
        assertEquals(0, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 주차 중 차가 깨어 있어 전원이 유지돼도 빈 차 재확인이 2분마다 끝없이 이어지지 않는다. */
    @Test fun mountedDestinationRecoveryBacksOffWhileCarStaysEmpty() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onRead = { fixture.snapshot(false) }
        fixture.start()
        advanceTimeBy(10 * 60_000L)
        runCurrent()
        val early = fixture.gateway.connections
        assertTrue("처음 10분은 기존 간격으로 재확인해야 한다: $early", early >= 5)
        advanceTimeBy(3 * 60 * 60_000L)
        runCurrent()
        val idle = fixture.gateway.connections - early
        // 고정 2분 간격이면 3시간에 90번 접속한다. 최대 15분 휴지면 15번을 넘지 않는다.
        assertTrue("빈 차 재확인이 줄지 않았다: $idle", idle <= 15)
        assertEquals(0, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        // 늘어난 간격에서도 늦은 탑승은 최대 휴지 + 확인 창 안에 잡는다.
        fixture.gateway.onRead = { fixture.snapshot(true) }
        advanceTimeBy(16 * 60_000L)
        runCurrent()
        assertEquals(1, fixture.boardings)
        fixture.poller.stop()
    }

    /** 전원이 다시 들어오면 늘어난 휴지를 버리고 처음 간격으로 재확인한다. */
    @Test fun mountedDestinationRecoveryBackoffResetsOnPowerReconnect() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onRead = { fixture.snapshot(false) }
        fixture.start()
        advanceTimeBy(2 * 60 * 60_000L)
        runCurrent()
        fixture.poller.setVehiclePowerConnected(false)
        runCurrent()
        fixture.poller.setVehiclePowerConnected(true)
        runCurrent()
        val before = fixture.gateway.connections
        advanceTimeBy(5 * 60_000L)
        runCurrent()
        assertTrue("전원 재연결 뒤 간격이 초기화되지 않았다", fixture.gateway.connections - before >= 2)
        fixture.poller.stop()
    }

    /** 블루투스가 끝내 준비되지 않아도 원래 60초 마감 뒤에는 늦은 수신을 시도하지 않는다. */
    @Test fun destinationBluetoothReadinessExpiresAtOriginalDeadline() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onConnect = {
            Result.failure(VehicleConnectionUnavailableException("블루투스 준비 중"))
        }
        fixture.start()
        advanceTimeBy(59_999)
        runCurrent()

        assertTrue(fixture.gateway.connections > 2)
        assertTrue(fixture.gateway.linkState.value is LinkState.Failed)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        val attemptsAtDeadline = fixture.gateway.connections
        fixture.gateway.onConnect = { Result.success(Unit) }
        fixture.gateway.onRead = { fixture.snapshot(true) }
        advanceTimeBy(90_000)
        runCurrent()

        assertEquals(attemptsAtDeadline, fixture.gateway.connections)
        assertEquals(0, fixture.boardings)
        assertTrue(fixture.gateway.reads.isEmpty())
        fixture.poller.stop()
    }

    /** 준비 대기 뒤에도 실제 차량 연결 실패는 두 번에서 끝내 과도한 재접속을 막는다. */
    @Test fun destinationLimitsRealConnectionFailuresAfterBluetoothBecomesReady() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        var vehicleConnections = 0
        fixture.gateway.onConnect = {
            if (testScheduler.currentTime < 4_000L) {
                Result.failure(VehicleConnectionUnavailableException("블루투스 준비 중"))
            } else {
                vehicleConnections++
                Result.failure(IllegalStateException("차량 연결 실패"))
            }
        }
        fixture.start()
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(2, vehicleConnections)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        val attempts = fixture.gateway.connections
        advanceTimeBy(90_000)
        runCurrent()

        assertEquals(attempts, fixture.gateway.connections)
        assertTrue(fixture.gateway.reads.isEmpty())
        fixture.poller.stop()
    }

    /** 준비 중 수동 연결 해제를 받으면 블루투스가 켜져도 같은 요청을 다시 시작하지 않는다. */
    @Test fun destinationBluetoothWaitStopsAfterManualDisconnect() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onConnect = {
            Result.failure(VehicleConnectionUnavailableException("블루투스 준비 중"))
        }
        fixture.start()
        advanceTimeBy(3_000)
        runCurrent()
        fixture.poller.disconnectUntilNextUse()
        fixture.gateway.onConnect = { Result.success(Unit) }
        val attempts = fixture.gateway.connections
        advanceTimeBy(90_000)
        runCurrent()

        assertEquals(attempts, fixture.gateway.connections)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertTrue(fixture.gateway.reads.isEmpty())
        fixture.poller.stop()
    }

    /** 전원 해제로 확인 창이 취소되면 남은 준비 대기가 실제 접속으로 이어지지 않는다. */
    @Test fun destinationBluetoothWaitStopsWhenPowerDisconnects() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onConnect = {
            Result.failure(VehicleConnectionUnavailableException("블루투스 준비 중"))
        }
        fixture.start()
        advanceTimeBy(3_000)
        runCurrent()
        fixture.poller.setVehiclePowerConnected(false)
        fixture.gateway.onConnect = { Result.success(Unit) }
        val attempts = fixture.gateway.connections
        advanceTimeBy(90_000)
        runCurrent()

        assertEquals(attempts, fixture.gateway.connections)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertTrue(fixture.gateway.reads.isEmpty())
        fixture.poller.stop()
    }

    /** 취소를 Result로 바꾸는 실제 연결 지연도 총 60초와 두 번의 접속 상한을 지킨다. */
    @Test fun destinationSlowConnectionsKeepOriginalDeadline() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.gateway.onConnect = { runCatching { delay(45_000) } }
        fixture.start()
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(2, fixture.gateway.connections)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertTrue(fixture.gateway.reads.isEmpty())
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(2, fixture.gateway.connections)
        fixture.poller.stop()
    }

    @Test
    fun `미착석과 UNKNOWN 다음 착석을 추가 조회 없이 한번 전달하고 연결을 놓는다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture()
        fixture.gateway.onRead = { count ->
            fixture.snapshot(when (count) { 1 -> false; 2 -> null; else -> true })
        }
        fixture.start()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(1, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertEquals(0, fixture.locationReads)
        assertEquals(0, fixture.forecastReads)
        assertTrue(fixture.gateway.reads.all { it == setOf(StateCategory.BODY_CONTROLLER) })
        val readsAfterBoarding = fixture.gateway.reads.size
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(1, fixture.boardings)
        assertEquals(readsAfterBoarding, fixture.gateway.reads.size)
        fixture.poller.stop()
    }

    @Test
    fun `빈 차는 60초에 연결을 놓고 같은 전원에서 다시 시작하지 않는다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture()
        fixture.start()
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertEquals(0, fixture.boardings)
        assertEquals(1, fixture.gateway.connections)
        assertTrue(fixture.gateway.reads.size in 20..32)
        val readsAtDeadline = fixture.gateway.reads.size
        fixture.poller.setVehiclePowerConnected(true)
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(readsAtDeadline, fixture.gateway.reads.size)
        assertEquals(1, fixture.gateway.connections)
        fixture.poller.stop()
    }

    @Test
    fun `일시 연결 실패와 읽기 실패를 지나 착석을 확인한다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture()
        fixture.gateway.onConnect = { count ->
            if (count == 1) Result.failure(IllegalStateException("일시 연결 실패"))
            else Result.success(Unit)
        }
        fixture.gateway.onRead = { count ->
            if (count == 1) Result.failure(IllegalStateException("일시 읽기 실패"))
            else fixture.snapshot(true)
        }
        fixture.start()
        advanceTimeBy(10_000)
        runCurrent()

        assertEquals(2, fixture.gateway.connections)
        assertEquals(1, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    @Test
    fun `취소를 실패 Result로 바꾸는 느린 연결도 총 60초와 두번을 넘지 않는다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture()
        fixture.gateway.onConnect = {
            runCatching { delay(45_000) }
        }
        fixture.start()
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(2, fixture.gateway.connections)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertEquals(0, fixture.gateway.reads.size)
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(2, fixture.gateway.connections)
        fixture.poller.stop()
    }

    @Test
    fun `전원 재연결 뒤 이전 요청의 늦은 착석 응답을 버리고 새 응답을 기다린다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture()
        val newPresence = CompletableDeferred<Unit>()
        fixture.gateway.onRead = { count ->
            if (count == 1) delay(5_000)
            if (count > 2) newPresence.await()
            fixture.snapshot(count != 2)
        }
        fixture.start()
        advanceTimeBy(1_000)
        runCurrent()
        fixture.poller.setVehiclePowerConnected(false)
        fixture.poller.enforceConnectionGuard()
        fixture.poller.setVehiclePowerConnected(true)
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(0, fixture.boardings)
        newPresence.complete(Unit)
        advanceTimeBy(3_000)
        runCurrent()

        assertEquals(1, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    @Test
    fun `수동 해제 중 들어온 착석 응답은 자동 실행하지 않는다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture()
        fixture.gateway.onRead = {
            delay(5_000)
            fixture.snapshot(true)
        }
        fixture.start()
        advanceTimeBy(1_000)
        runCurrent()
        fixture.poller.disconnectUntilNextUse()
        advanceTimeBy(90_000)
        runCurrent()

        assertEquals(0, fixture.boardings)
        assertEquals(1, fixture.gateway.connections)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 휴대 모드에서 직접 부른 매크로는 대기 단계 사이에 연결 보호로 끊기지 않고 끝나면 놓는다. */
    @Test
    fun `직접 실행 매크로는 끝날 때까지 휴대 모드 연결을 유지한다`() = runTest {
        val fixture = fixture(autoStart = false)
        val rule = MacroRule(
            id = "portable-manual-run", name = "창문 열고 닫기",
            triggers = listOf(Trigger.Manual),
            actions = listOf(ActionStep.Run(VehicleCommand.ClimateOn), ActionStep.Wait(60),
                ActionStep.Run(VehicleCommand.ClimateOff)),
        )
        fixture.poller.setAppVisible(true)
        fixture.start()
        runCurrent()
        assertEquals(LinkState.Ready, fixture.gateway.linkState.value)
        fixture.poller.setAppVisible(false)

        fixture.poller.holdConnectionWhileMacroRuns(rule.id, backgroundScope)
        fixture.runner.launch(rule, 0L)
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()
        fixture.poller.enforceConnectionGuard()
        assertEquals(LinkState.Ready, fixture.gateway.linkState.value)

        advanceTimeBy(40_000)
        runCurrent()
        assertEquals(listOf(VehicleCommand.ClimateOn, VehicleCommand.ClimateOff), fixture.gateway.commands)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    @Test
    fun `앱 화면과 직접 명령은 안심운전 전용 제한 없이 기존 조회를 유지한다`() = runTest {
        val fixture = fixture()
        fixture.poller.setAppVisible(true)
        fixture.poller.beginCommandConnection()
        fixture.start()
        runCurrent()

        assertTrue(fixture.gateway.reads.first().contains(StateCategory.CLIMATE))
        assertEquals(1, fixture.locationReads)
        assertEquals(LinkState.Ready, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    @Test
    fun `전면의 미착석 응답 뒤 잠가도 남은 확인 창으로 착석을 잡는다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture()
        var seated = false
        fixture.gateway.onRead = { fixture.snapshot(seated) }
        fixture.poller.setAppVisible(true)
        fixture.start()
        assertEquals(0, fixture.boardings)
        assertEquals(LinkState.Ready, fixture.gateway.linkState.value)

        fixture.poller.setAppVisible(false)
        seated = true
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(1, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertEquals(setOf(StateCategory.BODY_CONTROLLER), fixture.gateway.reads.last())
        fixture.poller.stop()
    }

    /** 거치 전원 상승이 착석보다 빨라도 앱을 열지 않고 탑승을 잡으며 기존 조회를 유지한다. */
    @Test
    fun `거치는 미착석과 UNKNOWN 뒤 착석을 한번 전달하고 연결을 유지한다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture(mode = DeviceMode.MOUNTED)
        fixture.gateway.onRead = { count ->
            fixture.snapshot(when (count) { 1 -> false; 2 -> null; else -> true })
        }
        fixture.start()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(1, fixture.boardings)
        assertEquals(LinkState.Ready, fixture.gateway.linkState.value)
        assertTrue(fixture.gateway.reads.first().contains(StateCategory.CLIMATE))
        assertTrue(fixture.locationReads > 0)
        assertTrue(fixture.forecastReads > 0)
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(1, fixture.boardings)
        assertEquals(LinkState.Ready, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 빈 거치 차량의 인증 연결을 확인 창 안으로 제한하고 같은 전원으로 재시작하지 않는다. */
    @Test
    fun `거치 미탑승은 60초에 종료하고 같은 전원에서 다시 확인하지 않는다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture(mode = DeviceMode.MOUNTED)
        fixture.start()
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        assertEquals(0, fixture.boardings)
        assertTrue(fixture.gateway.reads.size in 20..32)
        val readsAtDeadline = fixture.gateway.reads.size
        fixture.poller.setVehiclePowerConnected(true)
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(readsAtDeadline, fixture.gateway.reads.size)
        assertEquals(1, fixture.gateway.connections)
        fixture.poller.stop()
    }

    /** 전원을 끊기 전에 시작한 조회가 뒤늦게 성공해도 자동 안내를 열지 않는다. */
    @Test
    fun `거치 확인 중 전원이 끊기면 늦은 착석 응답을 버린다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture(mode = DeviceMode.MOUNTED)
        fixture.gateway.onRead = {
            delay(5_000)
            fixture.snapshot(true)
        }
        fixture.start()
        advanceTimeBy(1_000)
        runCurrent()
        fixture.poller.setVehiclePowerConnected(false, endAppSession = true)
        fixture.poller.enforceConnectionGuard()
        advanceTimeBy(90_000)
        runCurrent()

        assertEquals(0, fixture.boardings)
        assertEquals(1, fixture.gateway.connections)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 사용자가 연결을 중단한 뒤의 늦은 응답으로 자동 안내가 되살아나지 않게 한다. */
    @Test
    fun `거치 확인 중 수동 해제하면 늦은 착석 응답을 버린다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture(mode = DeviceMode.MOUNTED)
        fixture.gateway.onRead = {
            delay(5_000)
            fixture.snapshot(true)
        }
        fixture.start()
        advanceTimeBy(1_000)
        runCurrent()
        fixture.poller.disconnectUntilNextUse()
        advanceTimeBy(90_000)
        runCurrent()

        assertEquals(0, fixture.boardings)
        assertEquals(1, fixture.gateway.connections)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 자동 안내를 끈 거치는 기존처럼 첫 미착석 확인만으로 연결 사유를 끝낸다. */
    @Test
    fun `거치 자동 안내가 꺼져 있으면 첫 미착석 뒤 추가 조회하지 않는다`() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.start()
        advanceTimeBy(121_000)
        runCurrent()

        assertEquals(1, fixture.gateway.reads.size)
        assertEquals(0, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 차량 응답 뒤 위치 조회가 지연돼도 확인 시간 종료 후 탑승으로 처리하지 않는다. */
    @Test
    fun `거치 위치 조회가 60초를 넘으면 안내 없이 연결을 종료한다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture(mode = DeviceMode.MOUNTED, locationDelayMillis = 90_000L)
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.start()
        advanceTimeBy(60_000)
        runCurrent()

        assertEquals(1, fixture.locationReads)
        assertEquals(0, fixture.boardings)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        val readsAtDeadline = fixture.gateway.reads.size
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(0, fixture.boardings)
        assertEquals(readsAtDeadline, fixture.gateway.reads.size)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 위치를 기다리는 동안 전원이 끊기면 앞서 읽은 착석값도 자동 실행에 쓰지 않는다. */
    @Test
    fun `거치 위치 조회 중 전원이 끊기면 늦은 안내를 버린다`() = runTest {
        requireNavigatorSafeDrive()
        val fixture = fixture(mode = DeviceMode.MOUNTED, locationDelayMillis = 5_000L)
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.start()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, fixture.locationReads)
        fixture.poller.setVehiclePowerConnected(false, endAppSession = true)
        fixture.poller.enforceConnectionGuard()
        advanceTimeBy(90_000)
        runCurrent()

        assertEquals(0, fixture.boardings)
        assertEquals(1, fixture.gateway.connections)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** GPS·예보 지연 중에도 트렁크→동승석→운전석 순서의 상태를 계속 읽는다. */
    @Test
    fun `늦은 GPS와 예보가 운전석 이벤트를 막지 않는다`() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false, doorMacro = true,
            locationDelayMillis = 12_000L, forecastDelayMillis = 90_000L)
        fixture.gateway.onRead = { count -> fixture.snapshot(false, driver = count >= 4,
            passenger = count >= 3, trunk = count >= 2) }
        fixture.start()
        advanceTimeBy(20_000)
        runCurrent()
        assertTrue(fixture.gateway.reads.size >= 5)
        assertEquals(1, fixture.gateway.commands.size)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, fixture.gateway.commands.size)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 전원 해제 후 늦게 완료되는 위치는 문 매크로를 실행할 수 없다. */
    @Test
    fun `문 이벤트 보류 중 전원을 끊으면 GPS가 돌아와도 실행하지 않는다`() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false, doorMacro = true,
            locationDelayMillis = 12_000L)
        fixture.gateway.onRead = { count -> fixture.snapshot(false, driver = count >= 2) }
        fixture.start()
        advanceTimeBy(6_000)
        runCurrent()
        fixture.poller.setVehiclePowerConnected(false, endAppSession = true)
        fixture.poller.enforceConnectionGuard()
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(0, fixture.gateway.commands.size)
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 문을 열어 둔 채 늦게 착석해도 문 매크로는 재발동하지 않는다. */
    @Test
    fun `운전석 문 열고 늦게 타면 안내는 한 번만 실행한다`() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false, doorMacro = true)
        fixture.gateway.onRead = { count -> fixture.snapshot(count >= 12, driver = count >= 2) }
        fixture.start()
        advanceTimeBy(70_000)
        runCurrent()
        assertEquals(1, fixture.gateway.commands.size)
        fixture.poller.stop()
    }

    /** 새 폴러 인스턴스에서도 직전 실제 실행의 쿨다운을 복원한다. */
    @Test
    fun `폴러를 다시 만들어도 문 매크로 쿨다운이 유지된다`() = runTest {
        val first = fixture(mode = DeviceMode.MOUNTED, autoStart = false, doorMacro = true)
        first.rules.upsert(first.rules.rules.value.first { it.id == "door-poll-test" }.copy(cooldownSeconds = 300))
        first.gateway.onRead = { count -> first.snapshot(true, driver = count >= 2) }
        first.start()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, first.gateway.commands.size)
        first.poller.stop()

        val restarted = Fixture(this, first.settings, first.rules, 0L, 0L)
        restarted.gateway.onRead = { count -> restarted.snapshot(true, driver = count >= 2) }
        restarted.start()
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, restarted.gateway.commands.size)
        restarted.poller.stop()
    }

    /** 만료된 예보를 새 조회 실패 뒤에도 참인 조건으로 재사용하지 않는다. */
    @Test
    fun `예보 만료 후 실패하면 옛 예보를 버린다`() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED)
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.forecastResult = com.wemade.teslamacro.domain.macro.WeatherForecast(todayMaxTempC = 30.0)
        fixture.start()
        assertEquals(30.0, fixture.reading.value?.weather?.todayMaxTempC)
        fixture.forecastResult = null
        advanceTimeBy(3_630_000)
        runCurrent()
        assertTrue(fixture.forecastReads >= 2)
        assertEquals(null, fixture.reading.value?.weather)
        fixture.poller.stop()
    }

    /** 오늘 예보를 날짜가 바뀐 매크로 판정에 넘기지 않는다. */
    @Test
    fun `현지 자정에는 캐시가 한시간 미만이어도 오늘 예보를 다시 읽는다`() = runTest {
        val calendar = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.SEPTEMBER, 30, 23, 59, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val fixture = fixture(mode = DeviceMode.MOUNTED, epoch = calendar.timeInMillis)
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.forecastResult = com.wemade.teslamacro.domain.macro.WeatherForecast(todayMaxTempC = 30.0)
        fixture.start()
        assertEquals(30.0, fixture.reading.value?.weather?.todayMaxTempC)

        fixture.forecastResult = null
        advanceTimeBy(61_000)
        runCurrent()
        assertTrue(fixture.forecastReads >= 2)
        assertEquals(null, fixture.reading.value?.weather)
        fixture.poller.stop()
    }

    /** 비동기 문 감시 예보도 전날 수집값이면 다음날 실행 조건에 싣지 않는다. */
    @Test
    fun `문 감시 중 현지 자정이 지나면 전날 예보를 버린다`() = runTest {
        val calendar = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.SEPTEMBER, 30, 23, 59, 30)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false, doorMacro = true,
            epoch = calendar.timeInMillis)
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.forecastResult = com.wemade.teslamacro.domain.macro.WeatherForecast(todayMaxTempC = 30.0)
        fixture.start()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(30.0, fixture.reading.value?.weather?.todayMaxTempC)

        fixture.forecastResult = null
        advanceTimeBy(31_000)
        runCurrent()
        assertTrue(fixture.forecastReads >= 2)
        assertEquals(null, fixture.reading.value?.weather)
        fixture.poller.stop()
    }

    /** 자정 직전에 시작한 비동기 요청이 늦게 끝나도 어제 예보로 취급한다. */
    @Test
    fun `문 감시의 자정 횡단 예보 응답은 요청 시각으로 판정한다`() = runTest {
        val calendar = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.SEPTEMBER, 30, 23, 59, 50)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false, doorMacro = true,
            forecastDelayMillis = 20_000, epoch = calendar.timeInMillis)
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.forecastResult = com.wemade.teslamacro.domain.macro.WeatherForecast(todayMaxTempC = 30.0)
        fixture.start()
        advanceTimeBy(24_000)
        runCurrent()

        assertTrue(fixture.forecastReads >= 1)
        assertEquals(null, fixture.reading.value?.weather)
        fixture.poller.stop()
    }

    /** 화면이 보이는 동안 2분 제한 없이 연결하고 실제 화면 이탈 때 해제한다. */
    @Test fun foregroundConnectionLastsUntilPause() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.poller.setAppVisible(true)
        fixture.start()
        advanceTimeBy(250_000)
        runCurrent()
        assertEquals(LinkState.Ready, fixture.gateway.linkState.value)
        fixture.poller.setAppVisible(false)
        runCurrent()
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 거치 화면이 계속 떠 있어도 전원 해제에 따른 연결 종료 정책은 유지한다. */
    @Test fun vehiclePowerLossEndsVisibleConnectionSession() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.poller.setAppVisible(true)
        fixture.start()
        assertEquals(LinkState.Ready, fixture.gateway.linkState.value)
        fixture.poller.setVehiclePowerConnected(false, endAppSession = true)
        runCurrent()
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 집중 조회가 끝나도 활성 조건의 기어 조회를 계속한다. */
    @Test fun occupiedVehicleKeepsPollingRequiredDriveState() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setProtectPhoneKey(false)
        fixture.rules.upsert(MacroRule("drive-condition", "기어 조건", triggers = listOf(Trigger.Manual),
            conditions = listOf(Condition.SignalIs(Signal.PARKED, true)),
            actions = listOf(ActionStep.Run(VehicleCommand.ClimateOn))))
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.start()
        advanceTimeBy(240_000)
        runCurrent()
        fixture.gateway.reads.clear()
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue(fixture.gateway.reads.isNotEmpty())
        assertTrue(fixture.gateway.reads.all { StateCategory.DRIVE in it })
        fixture.poller.stop()
    }

    /** 기어 UNKNOWN·부분 응답·통신 실패 모두 이전 P단 조건을 재사용하지 않는다. */
    @Test fun missingDriveStateInvalidatesPreviousParkCondition() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setProtectPhoneKey(false)
        fixture.rules.upsert(MacroRule("drive-condition", "기어 조건", triggers = listOf(Trigger.Manual),
            conditions = listOf(Condition.SignalIs(Signal.PARKED, true)),
            actions = listOf(ActionStep.Run(VehicleCommand.ClimateOn))))
        fixture.start()
        for (failure in 0..2) {
            fixture.gateway.onRead = { fixture.snapshot(true).map { it.copy(
                shiftState = com.wemade.teslamacro.domain.model.ShiftState.PARK,
                categoryReadAt = it.categoryReadAt + (StateCategory.DRIVE to it.timestampMillis)) } }
            fixture.poller.focusOn(StateCategory.DRIVE)
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue(com.wemade.teslamacro.domain.macro.ConditionEvaluator.holds(
                Condition.SignalIs(Signal.PARKED, true), fixture.reading.value!!))
            fixture.gateway.onRead = {
                when (failure) {
                    0 -> fixture.snapshot(true).map { it.copy(
                        categoryReadAt = it.categoryReadAt + (StateCategory.DRIVE to it.timestampMillis)) }
                    1 -> fixture.snapshot(true)
                    else -> Result.failure(IllegalStateException("가짜 조회 실패"))
                }
            }
            fixture.poller.focusOn(StateCategory.DRIVE)
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(null, Signal.PARKED.booleanOf(fixture.reading.value!!.snapshot))
        }
        fixture.poller.stop()
    }

    /** 자동 실행을 끈 규칙도 실행 중에는 위치·예보를 읽고 종료 뒤에는 조회를 멈춘다. */
    @Test fun disabledManualMacroLoadsContextOnlyWhileRunning() = runTest {
        val fixture = fixture(autoStart = false)
        fixture.rules.delete("portable-poll-test")
        val rule = MacroRule("manual-context", "수동 조건 대기", enabled = false,
            triggers = listOf(Trigger.Manual),
            actions = listOf(
                ActionStep.WaitUntil(Condition.NearLocation(0.0, 0.0, 400), 120),
                ActionStep.WaitUntil(Condition.ForecastInRange(ForecastMetric.MAX_TEMP, gte = 20.0), 120),
                ActionStep.Run(VehicleCommand.ClimateOn)))
        fixture.rules.upsert(rule)
        fixture.poller.setAppVisible(true)
        fixture.start()
        fixture.poller.holdConnectionWhileMacroRuns(rule.id, backgroundScope)
        fixture.runner.launch(rule, 0L)
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(fixture.locationReads > 0)
        assertTrue(fixture.forecastReads > 0)
        // 실행 중 편집·삭제는 현재 실행이 이미 가진 조건을 조회 대상에서 빼지 않는다.
        fixture.rules.delete(rule.id)
        val forecasts = fixture.forecastReads
        // 빈 차의 120초 절전 주기를 기다리지 않고 실행 중 규칙의 새 조회를 요청한다.
        fixture.poller.nudge()
        advanceTimeBy(20_000)
        runCurrent()
        assertTrue(fixture.forecastReads > forecasts)
        fixture.runner.cancelAll()
        runCurrent()
        val stoppedLocationReads = fixture.locationReads
        val stoppedForecastReads = fixture.forecastReads
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(stoppedLocationReads, fixture.locationReads)
        assertEquals(stoppedForecastReads, fixture.forecastReads)
        fixture.poller.stop()
    }

    /** 출발 전 수신은 기존 연결의 기어를 2초 주기로 읽고 종료 뒤 원래 조회로 돌아간다. */
    @Test fun destinationReceptionReadsGearQuicklyWithoutKeepingAnIdlePortableConnection() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false)
        fixture.settings.setProtectPhoneKey(false)
        fixture.settings.setDestinationReceiveEnabled(true)
        fixture.rules.delete("portable-poll-test")
        val readTimes = mutableListOf<Long>()
        val shifts = mutableListOf<com.wemade.teslamacro.domain.model.ShiftState>()
        backgroundScope.launch { fixture.poller.freshDrive.collect { shifts += it } }
        fixture.gateway.onRead = {
            readTimes += testScheduler.currentTime
            fixture.snapshot(true).map { snapshot ->
                if (StateCategory.DRIVE in fixture.gateway.reads.last()) snapshot.copy(
                    shiftState = com.wemade.teslamacro.domain.model.ShiftState.PARK,
                    categoryReadAt = snapshot.categoryReadAt + (StateCategory.DRIVE to snapshot.timestampMillis))
                else snapshot
            }
        }
        fixture.poller.setDestinationReceptionActive(true)
        fixture.start()
        advanceTimeBy(6_001)
        runCurrent()
        assertTrue(readTimes.size >= 3)
        assertTrue(readTimes.zipWithNext().all { (first, next) -> next - first <= 2_000 })
        assertTrue(fixture.gateway.reads.all { StateCategory.DRIVE in it })
        assertTrue(shifts.contains(com.wemade.teslamacro.domain.model.ShiftState.PARK))
        fixture.poller.setDestinationReceptionActive(false)
        runCurrent()
        assertFalse(StateCategory.DRIVE in fixture.gateway.reads.last())
        fixture.settings.setDeviceMode(DeviceMode.PORTABLE)
        fixture.poller.setDestinationReceptionActive(true)
        fixture.poller.enforceConnectionGuard()
        assertEquals(LinkState.Idle, fixture.gateway.linkState.value)
        fixture.poller.stop()
    }

    /** 느린 위치 조회는 매크로 판정을 기다리게 해도 신선한 착석 이벤트를 지연시키지 않는다. */
    @Test fun destinationPresenceIsDeliveredBeforeSlowLocationLookup() = runTest {
        val fixture = fixture(mode = DeviceMode.MOUNTED, autoStart = false, locationDelayMillis = 20_000)
        fixture.settings.setProtectPhoneKey(false)
        val observations = mutableListOf<VehiclePresenceObservation>()
        backgroundScope.launch { fixture.poller.freshPresence.collect { observations += it } }
        fixture.gateway.onRead = { fixture.snapshot(true) }
        fixture.start()
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(observations.any { it.present })
        assertNull(fixture.reading.value)
        fixture.poller.stop()
    }

    /** 네이버 지도 안심운전 탑승 확인은 재개발 전까지 숨겨 꺼져 있어, 기능을 다시 열 때만 검증한다. */
    private fun requireNavigatorSafeDrive() =
        org.junit.Assume.assumeTrue(com.wemade.teslamacro.data.settings.FeatureAvailability.NAVIGATOR_SAFE_DRIVE)

    /** 저장 상태를 초기화하고 휴대 기본값을 유지한 채 거치 모드도 같은 폴러로 검증한다. */
    private suspend fun TestScope.fixture(
        mode: DeviceMode = DeviceMode.PORTABLE,
        autoStart: Boolean = true,
        locationDelayMillis: Long = 0L,
        forecastDelayMillis: Long = 0L,
        doorMacro: Boolean = false,
        epoch: Long = System.currentTimeMillis(),
    ): Fixture {
        val context = object : ContextWrapper(paparazzi.context) {
            /** 매크로 파일도 테스트 종료 때 함께 지워지도록 임시 폴더로 격리한다. */
            override fun getFilesDir(): File = temporaryFolder.root
        }
        val settings = SettingsStore(
            context,
            PreferenceDataStoreFactory.create(
                scope = backgroundScope,
                produceFile = { File(temporaryFolder.root, "settings.preferences_pb") },
            ),
        )
        settings.setVin("5YJS0000000000000")
        settings.setEnrolled(true)
        settings.setDeviceMode(mode)
        settings.setAutoStartNavigatorSafeDrive(autoStart)
        settings.savePresence(false)
        val rules = RuleStore(context)
        rules.upsert(MacroRule(
            id = "portable-poll-test",
            name = "조회 지연 회귀",
            triggers = listOf(Trigger.Manual),
            conditions = listOf(
                Condition.NearLocation(),
                Condition.InRange(Signal.INSIDE_TEMP, gte = 20.0),
                Condition.ForecastInRange(ForecastMetric.MAX_TEMP, gte = 20.0),
            ),
            actions = listOf(ActionStep.Run(VehicleCommand.ClimateOn)),
        ))
        if (doorMacro) rules.upsert(MacroRule(
            id = "door-poll-test", name = "운전석 안내 회귀",
            triggers = listOf(Trigger.SignalBecomes(Signal.DOOR_DRIVER_FRONT, true)),
            conditions = listOf(Condition.NearLocation(0.0, 0.0, 400)),
            actions = listOf(ActionStep.Run(VehicleCommand.ClimateOn)),
            cooldownSeconds = 0,
        ))
        return Fixture(this, settings, rules, locationDelayMillis, forecastDelayMillis, epoch)
    }

    /** 실제 StatePoller에 저장소와 가짜 BLE만 연결하며 시간을 코루틴 스케줄러와 맞춘다. */
    private class Fixture(
        val scope: TestScope,
        val settings: SettingsStore,
        val rules: RuleStore,
        locationDelayMillis: Long,
        forecastDelayMillis: Long,
        private val epoch: Long = System.currentTimeMillis(),
    ) {
        val gateway = TestGateway()
        var boardings = 0
        var locationReads = 0
        var forecastReads = 0
        var forecastResult: com.wemade.teslamacro.domain.macro.WeatherForecast? = null
        val reading = MutableStateFlow<Reading?>(null)
        val runner = MacroRunner(gateway, scope.backgroundScope, reading)
        val poller = StatePoller(
            gateway = gateway,
            ruleStore = rules,
            settingsStore = settings,
            runner = runner,
            latestReading = reading,
            now = { epoch + scope.testScheduler.currentTime },
            presenceClock = { scope.testScheduler.currentTime },
            locationReader = {
                locationReads++
                delay(locationDelayMillis)
                GeoPoint(0.0, 0.0)
            },
            forecastReader = { _, _ -> forecastReads++; delay(forecastDelayMillis); forecastResult },
            historyIsRealVehicle = { true },
        )

        init {
            gateway.onRead = { snapshot(false) }
        }

        /** VCSEC 소유권까지 포함해 옛 스냅샷이 아닌 새 차량 응답을 만든다. */
        fun snapshot(present: Boolean?, driver: Boolean = false, passenger: Boolean = false,
                     trunk: Boolean = false): Result<VehicleSnapshot> = Result.success(
            VehicleSnapshot(
                timestampMillis = epoch + scope.testScheduler.currentTime,
                isUserPresent = present,
                doorOpen = mapOf(
                    com.wemade.teslamacro.domain.model.Door.DRIVER_FRONT to driver,
                    com.wemade.teslamacro.domain.model.Door.PASSENGER_FRONT to passenger,
                    com.wemade.teslamacro.domain.model.Door.TRUNK to trunk,
                ),
                isLocked = true,
                categoryReadAt = mapOf(StateCategory.BODY_CONTROLLER to epoch + scope.testScheduler.currentTime),
            )
        )

        /** 이벤트 수신을 먼저 연결해 폴러가 보낸 탑승 횟수를 그대로 센다. */
        fun start() {
            scope.backgroundScope.launch { poller.boardingEvents.collect { boardings++ } }
            poller.setVehiclePowerConnected(true)
            poller.start(scope.backgroundScope)
            scope.runCurrent()
        }
    }

    /** 연결·조회 지연과 실패만 바꾸고 실제 폴러의 연결 정책은 그대로 실행한다. */
    private class TestGateway : VehicleGateway {
        override val linkState = MutableStateFlow<LinkState>(LinkState.Idle)
        override val enrollmentState = MutableStateFlow<EnrollmentState>(EnrollmentState.Enrolled)
        var connections = 0
        val commands = mutableListOf<VehicleCommand>()
        val reads = mutableListOf<Set<StateCategory>>()
        var onConnect: suspend (Int) -> Result<Unit> = { Result.success(Unit) }
        var onRead: suspend (Int) -> Result<VehicleSnapshot> = { Result.success(VehicleSnapshot.Empty) }

        /** 실패도 링크 상태에 반영해 재연결 분기를 실제처럼 태운다. */
        override suspend fun connect(vin: String, allowProbe: Boolean): Result<Unit> {
            connections++
            linkState.value = LinkState.Scanning
            return onConnect(connections).also {
                linkState.value = if (it.isSuccess) LinkState.Ready else LinkState.Failed("테스트 실패")
            }
        }

        /** 연결 해제를 관측 가능한 상태로 남긴다. */
        override suspend fun disconnect() { linkState.value = LinkState.Idle }

        /** 이 테스트는 등록 절차를 실행하지 않는다. */
        override suspend fun requestKeyEnrollment() = Result.success(Unit)

        /** 직접 차량 명령 대신 조회·연결 정책만 검증한다. */
        override suspend fun send(command: VehicleCommand): Result<Unit> {
            commands += command
            return Result.success(Unit)
        }

        /** 단일 조회도 같은 응답 제어를 사용한다. */
        override suspend fun read(category: StateCategory) = readBundle(setOf(category))

        /** 실제 요청 카테고리를 기록해 VCSEC 외 조회가 추가되면 실패하게 한다. */
        override suspend fun readBundle(categories: Set<StateCategory>): Result<VehicleSnapshot> {
            reads += categories
            return onRead(reads.size)
        }
    }
}
