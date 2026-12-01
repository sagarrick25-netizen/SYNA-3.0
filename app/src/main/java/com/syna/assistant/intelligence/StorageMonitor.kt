package com.syna.assistant.intelligence

import android.os.Environment
import android.os.StatFs
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Monitors internal device storage capacity without ever modifying or deleting user files.
 */
class StorageMonitor {

    data class StorageState(
        val totalBytes: Long,
        val availableBytes: Long,
        val usedBytes: Long,
        val usedPercent: Int
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("totalGb", bytesToGb(totalBytes))
            put("availableGb", bytesToGb(availableBytes))
            put("usedGb", bytesToGb(usedBytes))
            put("usedPercent", usedPercent)
        }

        private fun bytesToGb(bytes: Long): Double =
            ((bytes / (1024.0 * 1024.0 * 1024.0)) * 10.0).roundToInt() / 10.0
    }

    fun getState(): StorageState {
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            val available = stat.availableBytes
            val used = (total - available).coerceAtLeast(0L)
            val pct = if (total > 0L) ((used * 100.0) / total).roundToInt() else 0
            StorageState(total, available, used, pct.coerceIn(0, 100))
        } catch (_: Exception) {
            StorageState(0L, 0L, 0L, 0)
        }
    }

    fun evaluateWarning(state: StorageState): String? {
        return when {
            state.totalBytes <= 0L -> null
            state.usedPercent >= 95 -> "Device storage is critically full (${state.usedPercent}% used). Consider freeing up space manually."
            state.usedPercent >= 88 -> "Device storage is getting low (${state.usedPercent}% used)."
            else -> null
        }
    }
}
