package com.yahea.raotr

import android.content.Context
import org.json.JSONObject

class PrefsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("raotr_prefs", Context.MODE_PRIVATE)

    fun loadConfig(): RouterConfig {
        return RouterConfig(
            routerIp = prefs.getString("routerIp", "192.168.0.1") ?: "192.168.0.1",
            username = prefs.getString("username", "admin") ?: "admin",
            password = prefs.getString("password", "admin01") ?: "admin01",
            targetConnection = prefs.getString("targetConnection", "mobile") ?: "mobile",
            probeHost = prefs.getString("probeHost", "1.1.1.1") ?: "1.1.1.1",
            secondaryProbeHost = prefs.getString("secondaryProbeHost", "8.8.8.8") ?: "8.8.8.8",
            heartbeatIntervalSec = prefs.getInt("heartbeatIntervalSec", 12).coerceIn(5, 60),
            autoHealEnabled = prefs.getBoolean("autoHealEnabled", true),
            autoHealFailThreshold = prefs.getInt("autoHealFailThreshold", 3).coerceIn(2, 10),
            bindWifiStrictly = prefs.getBoolean("bindWifiStrictly", true),
            keepScreenAwakeLock = prefs.getBoolean("keepScreenAwakeLock", false)
        )
    }

    fun saveConfig(json: JSONObject): RouterConfig {
        val current = loadConfig()
        val updated = RouterConfig(
            routerIp = json.optString("routerIp", current.routerIp).trim().ifEmpty { "192.168.0.1" },
            username = json.optString("username", current.username).trim().ifEmpty { "admin" },
            password = json.optString("password", current.password),
            targetConnection = json.optString("targetConnection", current.targetConnection).trim().ifEmpty { "mobile" },
            probeHost = json.optString("probeHost", current.probeHost).trim().ifEmpty { "1.1.1.1" },
            secondaryProbeHost = json.optString("secondaryProbeHost", current.secondaryProbeHost).trim().ifEmpty { "8.8.8.8" },
            heartbeatIntervalSec = json.optInt("heartbeatIntervalSec", current.heartbeatIntervalSec).coerceIn(5, 60),
            autoHealEnabled = json.optBoolean("autoHealEnabled", current.autoHealEnabled),
            autoHealFailThreshold = json.optInt("autoHealFailThreshold", current.autoHealFailThreshold).coerceIn(2, 10),
            bindWifiStrictly = json.optBoolean("bindWifiStrictly", current.bindWifiStrictly),
            keepScreenAwakeLock = json.optBoolean("keepScreenAwakeLock", current.keepScreenAwakeLock)
        )
        prefs.edit()
            .putString("routerIp", updated.routerIp)
            .putString("username", updated.username)
            .putString("password", updated.password)
            .putString("targetConnection", updated.targetConnection)
            .putString("probeHost", updated.probeHost)
            .putString("secondaryProbeHost", updated.secondaryProbeHost)
            .putInt("heartbeatIntervalSec", updated.heartbeatIntervalSec)
            .putBoolean("autoHealEnabled", updated.autoHealEnabled)
            .putInt("autoHealFailThreshold", updated.autoHealFailThreshold)
            .putBoolean("bindWifiStrictly", updated.bindWifiStrictly)
            .putBoolean("keepScreenAwakeLock", updated.keepScreenAwakeLock)
            .apply()
        return updated
    }

    fun setWatchdogRequested(enabled: Boolean) {
        prefs.edit().putBoolean("watchdogRequested", enabled).apply()
    }

    fun isWatchdogRequested(): Boolean = prefs.getBoolean("watchdogRequested", true)
}
