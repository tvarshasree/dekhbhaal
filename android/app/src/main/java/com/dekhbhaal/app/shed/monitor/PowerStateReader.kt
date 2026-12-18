package com.dekhbhaal.app.shed.monitor

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.util.TimeZone

/** Reads the current power state from the sticky ACTION_BATTERY_CHANGED broadcast. Read-only. */
class PowerStateReader(context: Context) {

    private val appContext = context.applicationContext

    /**
     * @param pluggedOverride the state a connect/disconnect broadcast just announced. The sticky
     *   battery intent can briefly lag behind that broadcast, so the broadcast wins.
     */
    fun read(pluggedOverride: Boolean? = null): PowerReading {
        val battery: Intent? = ContextCompat.registerReceiver(
            appContext,
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val pluggedExtra = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
        val pluggedIn = pluggedOverride ?: (pluggedExtra > 0)
        val plugType = when {
            !pluggedIn -> PlugType.NONE
            else -> plugTypeOf(pluggedExtra)
        }
        return PowerReading(
            pluggedIn = pluggedIn,
            plugType = plugType,
            batteryPct = battery?.let(::batteryPercent),
            wallTimeMs = System.currentTimeMillis(),
            elapsedRealtimeMs = SystemClock.elapsedRealtime(),
            bootCount = Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1).takeIf { it >= 0 },
            timeZone = TimeZone.getDefault().id,
        )
    }

    private fun batteryPercent(intent: Intent): Int? {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else null
    }

    /** Maps BatteryManager.EXTRA_PLUGGED to a [PlugType]; 0 or unknown values give UNKNOWN. */
    fun plugTypeOf(extra: Int): PlugType = when (extra) {
        BatteryManager.BATTERY_PLUGGED_AC -> PlugType.AC
        BatteryManager.BATTERY_PLUGGED_USB -> PlugType.USB
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> PlugType.WIRELESS
        BATTERY_PLUGGED_DOCK -> PlugType.DOCK
        else -> PlugType.UNKNOWN
    }

    private companion object {
        /** BatteryManager.BATTERY_PLUGGED_DOCK (API 33); the literal keeps minSdk 26 lint-clean. */
        const val BATTERY_PLUGGED_DOCK = 8
    }
}
