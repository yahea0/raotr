package com.yahea.raotr

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class RouterConfig(
    val routerIp: String = "192.168.0.1",
    val username: String = "admin",
    val password: String = "admin01",
    val targetConnection: String = "mobile",
    val probeHost: String = "1.1.1.1",
    val secondaryProbeHost: String = "8.8.8.8",
    val heartbeatIntervalSec: Int = 12,
    val autoHealEnabled: Boolean = true,
    val autoHealFailThreshold: Int = 3,
    val bindWifiStrictly: Boolean = true,
    val keepScreenAwakeLock: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("routerIp", routerIp)
        put("username", username)
        put("password", password)
        put("targetConnection", targetConnection)
        put("probeHost", probeHost)
        put("secondaryProbeHost", secondaryProbeHost)
        put("heartbeatIntervalSec", heartbeatIntervalSec)
        put("autoHealEnabled", autoHealEnabled)
        put("autoHealFailThreshold", autoHealFailThreshold)
        put("bindWifiStrictly", bindWifiStrictly)
        put("keepScreenAwakeLock", keepScreenAwakeLock)
    }
}

data class WanConnection(
    val path: String,
    val name: String,
    val type: String,
    val status: String,
    val connected: Boolean,
    val isDefaultGateway: Boolean,
    val ipAddress: String,
    val gateway: String,
    val dnsServers: String,
    val networkMode: String,
    val mtu: Int,
    val healthCheckEnabled: Boolean,
    val healthCheckIp: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("path", path)
        put("name", name)
        put("type", type)
        put("status", status)
        put("connected", connected)
        put("isDefaultGateway", isDefaultGateway)
        put("ipAddress", ipAddress)
        put("gateway", gateway)
        put("dnsServers", dnsServers)
        put("networkMode", networkMode)
        put("mtu", mtu)
        put("healthCheckEnabled", healthCheckEnabled)
        put("healthCheckIp", healthCheckIp)
    }
}

data class PingSample(
    val timestamp: Long,
    val internetMs: Int,
    val routerMs: Int,
    val ok: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("timestamp", timestamp)
        put("internetMs", internetMs)
        put("routerMs", routerMs)
        put("ok", ok)
    }
}

data class LogEntry(
    val timestamp: Long,
    val level: String,
    val tag: String,
    val message: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("timestamp", timestamp)
        put("level", level)
        put("tag", tag)
        put("message", message)
    }
}

data class RouterState(
    val wifiConnected: Boolean = false,
    val wifiRssiDbm: Int = -127,
    val wifiLinkMbps: Int = 0,
    val wifiFreqMhz: Int = 0,
    val routerReachable: Boolean = false,
    val routerAuthenticated: Boolean = false,
    val authProtocol: String = "unknown",
    val routerModel: String = "D-Link DWR-921",
    val firmwareVersion: String = "--",
    val modemSignalText: String = "--",
    val modemNetworkType: String = "3G / HSPA+",
    val modemOperator: String = "Rami Levy / Pelephone",
    val internetOnline: Boolean = false,
    val currentPingMs: Int = -1,
    val routerPingMs: Int = -1,
    val jitterMs: Int = 0,
    val packetLossPct: Int = 0,
    val watchdogRunning: Boolean = false,
    val busyAction: String = "",
    val healCount: Int = 0,
    val refreshCount: Int = 0,
    val lastHealTime: Long = 0L,
    val activeDnsLabel: String = "تلقائي",
    val connections: List<WanConnection> = emptyList(),
    val discoveredSummary: String = "لم يتم الفحص بعد"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("wifiConnected", wifiConnected)
        put("wifiRssiDbm", wifiRssiDbm)
        put("wifiLinkMbps", wifiLinkMbps)
        put("wifiFreqMhz", wifiFreqMhz)
        put("routerReachable", routerReachable)
        put("routerAuthenticated", routerAuthenticated)
        put("authProtocol", authProtocol)
        put("routerModel", routerModel)
        put("firmwareVersion", firmwareVersion)
        put("modemSignalText", modemSignalText)
        put("modemNetworkType", modemNetworkType)
        put("modemOperator", modemOperator)
        put("internetOnline", internetOnline)
        put("currentPingMs", currentPingMs)
        put("routerPingMs", routerPingMs)
        put("jitterMs", jitterMs)
        put("packetLossPct", packetLossPct)
        put("watchdogRunning", watchdogRunning)
        put("busyAction", busyAction)
        put("healCount", healCount)
        put("refreshCount", refreshCount)
        put("lastHealTime", lastHealTime)
        put("activeDnsLabel", activeDnsLabel)
        put("discoveredSummary", discoveredSummary)
        val arr = JSONArray()
        connections.forEach { arr.put(it.toJson()) }
        put("connections", arr)
    }
}

object AppRuntime {
    private val _state = MutableStateFlow(RouterState())
    val state = _state.asStateFlow()

    private val _logs = MutableSharedFlow<LogEntry>(replay = 60, extraBufferCapacity = 60)
    val logs = _logs.asSharedFlow()

    private val _samples = MutableSharedFlow<PingSample>(replay = 36, extraBufferCapacity = 36)
    val samples = _samples.asSharedFlow()

    private val recentSamples = ArrayDeque<PingSample>(40)
    private val recentLogs = ArrayDeque<LogEntry>(80)

    fun currentState(): RouterState = _state.value

    fun updateState(transform: (RouterState) -> RouterState) {
        _state.value = transform(_state.value)
    }

    fun addLog(level: String, tag: String, message: String) {
        val entry = LogEntry(System.currentTimeMillis(), level, tag, message)
        synchronized(recentLogs) {
            if (recentLogs.size >= 80) recentLogs.removeFirst()
            recentLogs.addLast(entry)
        }
        _logs.tryEmit(entry)
    }

    fun addSample(internetMs: Int, routerMs: Int, ok: Boolean) {
        val sample = PingSample(System.currentTimeMillis(), internetMs, routerMs, ok)
        synchronized(recentSamples) {
            if (recentSamples.size >= 36) recentSamples.removeFirst()
            recentSamples.addLast(sample)
        }
        _samples.tryEmit(sample)

        val snapshot = synchronized(recentSamples) { recentSamples.toList() }
        val okList = snapshot.filter { it.ok && it.internetMs > 0 }.map { it.internetMs }
        val jitter = if (okList.size >= 2) {
            okList.zipWithNext { a, b -> kotlin.math.abs(a - b) }.average().toInt()
        } else 0
        val loss = if (snapshot.isNotEmpty()) {
            ((snapshot.count { !it.ok } * 100.0) / snapshot.size).toInt()
        } else 0

        updateState {
            it.copy(
                internetOnline = ok,
                currentPingMs = internetMs,
                routerPingMs = routerMs,
                jitterMs = jitter,
                packetLossPct = loss
            )
        }
    }

    fun snapshotSamplesJson(): JSONArray {
        val arr = JSONArray()
        synchronized(recentSamples) {
            recentSamples.forEach { arr.put(it.toJson()) }
        }
        return arr
    }

    fun snapshotLogsJson(): JSONArray {
        val arr = JSONArray()
        synchronized(recentLogs) {
            recentLogs.forEach { arr.put(it.toJson()) }
        }
        return arr
    }
}
