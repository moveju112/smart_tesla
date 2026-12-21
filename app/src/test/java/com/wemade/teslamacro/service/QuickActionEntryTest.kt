package com.wemade.teslamacro.service

import com.wemade.teslamacro.domain.command.VehicleCommand
import org.junit.Assert.*
import org.junit.Test

/** 외부 호출은 허용 목록에 있는 동작만 차량 명령으로 바꾼다. */
class QuickActionEntryTest {
    /** 충전 시작·중지와 UI의 온도·한도 범위 전체가 차량 명령에 연결되고 범위 밖 값은 거절된다. */
    @Test fun everyQuickActionChoiceMapsToAVehicleCommand() {
        assertEquals(VehicleCommand.SetCharging(true), QuickActionActivity.ACTIONS["charge_start"])
        assertEquals(VehicleCommand.SetCharging(false), QuickActionActivity.ACTIONS["charge_stop"])
        for (tenths in 150..280 step 5) {
            val command = QuickActionActivity.ACTIONS.getValue("set_temperature_$tenths")
            assertEquals(VehicleCommand.SetTemperature(tenths / 10.0), command)
        }
        for (percent in 50..100) {
            val command = QuickActionActivity.ACTIONS.getValue("set_charge_limit_$percent")
            assertEquals(VehicleCommand.SetChargeLimit(percent), command)
        }
        for (invalid in listOf("set_temperature_149", "set_temperature_285", "set_temperature_NaN",
            "set_charge_limit_49", "set_charge_limit_101")) assertNull(QuickActionActivity.ACTIONS[invalid])
    }
}
