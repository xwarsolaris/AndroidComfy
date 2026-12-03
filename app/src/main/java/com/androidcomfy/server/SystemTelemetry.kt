package com.androidcomfy.server

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SystemTelemetry(
    @SerialName("ram_used_mb") val ramUsedMb: Long,
    @SerialName("ram_total_mb") val ramTotalMb: Long,
    @SerialName("ram_available_mb") val ramAvailableMb: Long,
    @SerialName("low_memory") val lowMemory: Boolean,
    @SerialName("thermal_status") val thermalStatus: String,
    @SerialName("thermal_headroom") val thermalHeadroom: Float? = null,
)

interface TelemetryProvider {
    fun snapshot(): SystemTelemetry
}

class AndroidTelemetryProvider(private val context: Context) : TelemetryProvider {
    override fun snapshot(): SystemTelemetry {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val totalMb = memInfo.totalMem / (1024L * 1024L)
        val availMb = memInfo.availMem / (1024L * 1024L)
        val usedMb = (totalMb - availMb).coerceAtLeast(0L)

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalStatus = mapThermalStatus(pm.currentThermalStatus)
        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val raw = pm.getThermalHeadroom(10)
                if (raw.isNaN() || raw.isInfinite() || raw < 0f) null else raw
            }.getOrNull()
        } else {
            null
        }

        return SystemTelemetry(
            ramUsedMb = usedMb,
            ramTotalMb = totalMb,
            ramAvailableMb = availMb,
            lowMemory = memInfo.lowMemory,
            thermalStatus = thermalStatus,
            thermalHeadroom = headroom,
        )
    }

    private fun mapThermalStatus(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN($status)"
    }
}
