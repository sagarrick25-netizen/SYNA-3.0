package com.syna.assistant

import com.syna.assistant.intelligence.BatteryMonitor
import com.syna.assistant.intelligence.StorageMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceIntelligenceTest {

    @Test
    fun `storage monitor warns at high usage without modifying files`() {
        val sm = StorageMonitor()
        val normal = StorageMonitor.StorageState(100_000_000_000L, 40_000_000_000L, 60_000_000_000L, 60)
        assertNull(sm.evaluateWarning(normal))

        val high = StorageMonitor.StorageState(100_000_000_000L, 4_000_000_000L, 96_000_000_000L, 96)
        assertNotNull(sm.evaluateWarning(high))
    }

    @Test
    fun `battery state json serialization preserves fields`() {
        val state = BatteryMonitor.BatteryState(
            percent = 14,
            isCharging = false,
            chargingSource = "None",
            temperatureCelsius = 33.5f,
            health = "Good"
        )
        val json = state.toJson()
        assertEquals(14, json.getInt("percent"))
        assertEquals(false, json.getBoolean("charging"))
        assertEquals("Good", json.getString("health"))
    }
}
