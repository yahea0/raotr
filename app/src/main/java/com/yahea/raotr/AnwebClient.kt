package com.yahea.raotr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class AnwebClient(
    private val binder: WifiNetworkBinder,
    private val prefs: PrefsStore
) {
    private enum class AuthProto { UNKNOWN, TOKEN_CPE, DIGEST_JSONRPC }

    private val authMutex = Mutex()
    private val rpcId = AtomicInteger(10)
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    @Volatile private var authProto = AuthProto.UNKNOWN
    @Volatile private var accessToken: String = ""
    @Volatile private var tokenExpiresAt: Long = 0L
    @Volatile private var digestRealm = "domain"
    @Volatile private var digestNonce = ""
    @Volatile private var digestQop = "auth"
    @Volatile private var digestNc = 1

    @Volatile private var cachedConfigTree: JSONObject? = null
    @Volatile private var cachedDatamodelTree: JSONObject? = null
    @Volatile private var discoveredReconnectHint: String = ""
    @Volatile private var discoveredJsEndpoints: String = ""
    @Volatile private var dnsPaths: List<String> = emptyList()
    @Volatile private var modemModePaths: List<String> = emptyList()
    @Volatile private var healthCheckNodes: List<String> = emptyList()
    @Volatile private var mtuPaths: List<String> = emptyList()

    private fun baseUrl(cfg: RouterConfig): String {
        val clean = cfg.routerIp.removePrefix("http://").removePrefix("https://").trimEnd('/')
        return "http://$clean"
    }

    suspend fun authenticate(force: Boolean = false): Boolean = authMutex.withLock {
        withContext(Dispatchers.IO) {
            val cfg = prefs.loadConfig()
            val now = System.currentTimeMillis()
            if (!force && authProto == AuthProto.TOKEN_CPE && accessToken.isNotEmpty() && now < tokenExpiresAt - 25_000L) {
                return@withContext true
            }

            val client = binder.buildWifiClient(timeoutSec = 6L)
            val base = baseUrl(cfg)

            // 1. Read public /devinfo for quick model/version check even before login
            try {
                val infoReq = Request.Builder().url("$base/devinfo?area=version").get().build()
                client.newCall(infoReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val txt = resp.body?.string().orEmpty()
                        parseDevInfo(txt)
                    }
                }
            } catch (_: Exception) {
            }

            // 2. Bootstrap ANWEB cookies
            if (force) binder.clearCookies()
            try {
                val cookieReq = Request.Builder().url("$base/cookies").get().build()
                client.newCall(cookieReq).execute().close()
            } catch (_: Exception) {
            }

            // 3. Try modern ANWEB POST /login?
            val loginPayload = JSONObject().apply {
                put("login", cfg.username)
                put("password", cfg.password)
                put("staysigned", false)
            }.toString()

            try {
                val loginReq = Request.Builder()
                    .url("$base/login?")
                    .post(loginPayload.toRequestBody(jsonMedia))
                    .header("Referer", "$base/admin/index.html")
                    .build()

                client.newCall(loginReq).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (resp.isSuccessful && bodyStr.contains("AccessToken")) {
                        val root = JSONObject(bodyStr)
                        val result = root.optJSONObject("result") ?: root
                        val status = result.optInt("Status", 0)
                        val tok = result.optString("AccessToken", "")
                        if (tok.isNotEmpty() && status == 0) {
                            accessToken = tok
                            val timeoutSec = result.optLong("AccessTimeout", 300L).coerceAtLeast(60L)
                            tokenExpiresAt = System.currentTimeMillis() + (timeoutSec * 1000L)
                            authProto = AuthProto.TOKEN_CPE
                            binder.injectCookie(cfg.routerIp, "DMSD-Access-Token", tok)
                            AppRuntime.updateState {
                                it.copy(
                                    routerReachable = true,
                                    routerAuthenticated = true,
                                    authProtocol = "ANWEB Token (/cpe)"
                                )
                            }
                            return@withContext true
                        }
                    } else if (resp.code == 401) {
                        val authHdr = resp.header("WWW-Authenticate").orEmpty()
                        if (authHdr.contains("Digest", ignoreCase = true)) {
                            parseDigestChallenge(authHdr)
                        }
                    }
                }
            } catch (e: Exception) {
                AppRuntime.addLog("WARN", "AUTH", "تعذر الاتصال بـ /login?: ${e.message}")
            }

            // 4. Fallback: probe Digest challenge on /jsonrpc or /cpe
            for (endpoint in listOf("/jsonrpc", "/cpe")) {
                try {
                    val probeReq = Request.Builder()
                        .url("$base$endpoint")
                        .post("""{"jsonrpc":"2.0","method":"GetRPCMethods","params":{},"id":1}""".toRequestBody(jsonMedia))
                        .build()
                    client.newCall(probeReq).execute().use { resp ->
                        if (resp.code == 401) {
                            val hdr = resp.header("WWW-Authenticate").orEmpty()
                            if (hdr.contains("Digest", ignoreCase = true)) {
                                parseDigestChallenge(hdr)
                                authProto = AuthProto.DIGEST_JSONRPC
                                val testHdr = buildDigestAuthHeader(cfg, "POST", endpoint)
                                val authedReq = Request.Builder()
                                    .url("$base$endpoint")
                                    .post("""{"jsonrpc":"2.0","method":"GetRPCMethods","params":{},"id":2}""".toRequestBody(jsonMedia))
                                    .header("Authorization", testHdr)
                                    .build()
                                client.newCall(authedReq).execute().use { r2 ->
                                    if (r2.isSuccessful) {
                                        AppRuntime.updateState {
                                            it.copy(
                                                routerReachable = true,
                                                routerAuthenticated = true,
                                                authProtocol = "ANWEB Digest ($endpoint)"
                                            )
                                        }
                                        return@withContext true
                                    }
                                }
                            }
                        } else if (resp.isSuccessful) {
                            authProto = AuthProto.TOKEN_CPE
                            AppRuntime.updateState {
                                it.copy(routerReachable = true, routerAuthenticated = true, authProtocol = "ANWEB Direct")
                            }
                            return@withContext true
                        }
                    }
                } catch (_: Exception) {
                }
            }

            AppRuntime.updateState {
                it.copy(routerAuthenticated = false)
            }
            false
        }
    }

    private fun parseDevInfo(raw: String) {
        try {
            val json = JSONObject(raw)
            val model = json.optString("model", json.optString("ModelName", "")).ifEmpty { "D-Link DWR-921" }
            val fw = json.optString("version", json.optString("SoftwareVersion", json.optString("fw_ver", "--")))
            AppRuntime.updateState {
                it.copy(
                    routerReachable = true,
                    routerModel = model,
                    firmwareVersion = fw
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun parseDigestChallenge(header: String) {
        Regex("""realm="([^"]+)"""").find(header)?.groupValues?.getOrNull(1)?.let { digestRealm = it }
        Regex("""nonce="([^"]+)"""").find(header)?.groupValues?.getOrNull(1)?.let { digestNonce = it }
        Regex("""qop="([^"]+)"""").find(header)?.groupValues?.getOrNull(1)?.let { digestQop = it.split(",").first().trim() }
        digestNc = 1
    }

    private fun md5(input: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun buildDigestAuthHeader(cfg: RouterConfig, method: String, uri: String): String {
        val ncHex = "%08x".format(digestNc++)
        val cnonce = UUID.randomUUID().toString().replace("-", "").take(16)
        val ha1 = md5("${cfg.username}:$digestRealm:${cfg.password}")
        val ha2 = md5("$method:$uri")
        val resp = if (digestQop.isNotEmpty()) {
            md5("$ha1:$digestNonce:$ncHex:$cnonce:$digestQop:$ha2")
        } else {
            md5("$ha1:$digestNonce:$ha2")
        }
        return buildString {
            append("""Digest username="${cfg.username}", realm="$digestRealm", nonce="$digestNonce", uri="$uri", response="$resp"""")
            if (digestQop.isNotEmpty()) {
                append(""", qop=$digestQop, nc=$ncHex, cnonce="$cnonce"""")
            }
        }
    }

    suspend fun callRpc(method: String, params: JSONObject = JSONObject(), retryAuth: Boolean = true): JSONObject? =
        withContext(Dispatchers.IO) {
            if (!authenticate(false)) return@withContext null
            val cfg = prefs.loadConfig()
            val base = baseUrl(cfg)
            val endpoint = if (authProto == AuthProto.DIGEST_JSONRPC) "/jsonrpc" else "/cpe"
            val client = binder.buildWifiClient(timeoutSec = 9L)

            val bodyJson = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("method", method)
                put("params", params)
                put("id", rpcId.incrementAndGet())
            }.toString()

            val reqBuilder = Request.Builder()
                .url("$base$endpoint")
                .post(bodyJson.toRequestBody(jsonMedia))
                .header("Referer", "$base/admin/index.html")

            if (authProto == AuthProto.DIGEST_JSONRPC && digestNonce.isNotEmpty()) {
                reqBuilder.header("Authorization", buildDigestAuthHeader(cfg, "POST", endpoint))
            } else if (accessToken.isNotEmpty()) {
                reqBuilder.header("DMSD-Access-Token", accessToken)
            }

            try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 401 && retryAuth) {
                        val hdr = resp.header("WWW-Authenticate").orEmpty()
                        if (hdr.contains("Digest", ignoreCase = true)) parseDigestChallenge(hdr)
                        if (authenticate(true)) {
                            return@withContext callRpc(method, params, retryAuth = false)
                        }
                        return@withContext null
                    }
                    val txt = resp.body?.string().orEmpty()
                    if (txt.isEmpty()) return@withContext null
                    val parsed = JSONObject(txt)
                    val err = parsed.optJSONObject("error")
                    if (err != null && err.optInt("code", 0) == 10003 && retryAuth) {
                        if (authenticate(true)) {
                            return@withContext callRpc(method, params, retryAuth = false)
                        }
                    }
                    parsed
                }
            } catch (e: Exception) {
                AppRuntime.addLog("ERR", "RPC", "فشل $method: ${e.message}")
                null
            }
        }

    suspend fun discoverAndSync(): Boolean = withContext(Dispatchers.IO) {
        if (!authenticate(false)) return@withContext false

        val cfg = prefs.loadConfig()
        val base = baseUrl(cfg)

        // Fetch full or network config via ANWEB GetConfig
        val configResp = callRpc("GetConfig", JSONObject().apply {
            put("ParameterNames", JSONArray().put("Device."))
        })

        if (configResp?.has("result") == true) {
            cachedConfigTree = configResp.optJSONObject("result")
        }

        // Fetch formal TR-181 Datamodel schema once for action discovery
        if (cachedDatamodelTree == null) {
            val dmResp = callRpc("GetDatamodel", JSONObject().apply {
                put("ParameterNames", JSONArray().put("Device."))
            })
            val dmResult = dmResp?.optJSONObject("result")
            if (dmResult != null) {
                cachedDatamodelTree = dmResult.optJSONObject("Datamodel") ?: dmResult
            }
        }

        // Mine ANWEB frontend js_list.js once to capture exact Reconnect RPC hints
        if (discoveredReconnectHint.isEmpty()) {
            try {
                val client = binder.buildWifiClient(timeoutSec = 8L)
                val jsReq = Request.Builder()
                    .url("$base/concat?type=js&path=admin/js_list")
                    .get()
                    .build()
                client.newCall(jsReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val jsText = resp.body?.string().orEmpty()
                        extractJsHints(jsText)
                    }
                }
            } catch (_: Exception) {
            }
        }

        val foundConns = mutableListOf<WanConnection>()
        val foundDns = linkedSetOf<String>()
        val foundModemModes = linkedSetOf<String>()
        val foundHealth = linkedSetOf<String>()
        val foundMtu = linkedSetOf<String>()
        var defaultGwPath = ""
        var signalSummary = ""
        var operatorName = ""
        var modemType = ""
        var modelName = ""
        var fwVer = ""

        val rootTree = cachedConfigTree
        if (rootTree != null) {
            walkJson(rootTree, "", 0) { path, obj ->
                val keys = obj.keys().asSequence().toList()

                if (path.endsWith("DeviceInfo") || path.contains("DeviceInfo")) {
                    obj.optString("ModelName", "").ifEmpty { obj.optString("ProductClass", "") }.let {
                        if (it.isNotEmpty()) modelName = it
                    }
                    obj.optString("SoftwareVersion", "").ifEmpty { obj.optString("FirmwareVersion", "") }.let {
                        if (it.isNotEmpty()) fwVer = it
                    }
                }

                // Default Gateway tracking
                for (k in keys) {
                    if (k.equals("DefaultGateway", true) || k.equals("DefaultConnection", true)) {
                        val v = obj.optString(k, "")
                        if (v.isNotEmpty()) defaultGwPath = v
                    }
                    if (k.contains("DNS", true) && !k.contains("Yandex", true) && obj.opt(k) is String) {
                        val p = if (path.isEmpty()) k else "$path.$k"
                        if (p.contains("Network", true) || p.contains("WAN", true) || p.contains("DNS", true)) {
                            foundDns.add(p)
                        }
                    }
                    if (k.equals("MTU", true) || k.equals("MaxMTUSize", true)) {
                        val p = if (path.isEmpty()) k else "$path.$k"
                        if (p.contains("Connection", true) || p.contains("WAN", true) || p.contains("IP", true)) {
                            foundMtu.add(p)
                        }
                    }
                    if (k.contains("NetworkMode", true) || k.contains("PreferMode", true) ||
                        k.contains("ModemMode", true) || k.contains("AccessTechnology", true) ||
                        k.equals("Mode", true) && path.contains("Modem", true)
                    ) {
                        val p = if (path.isEmpty()) k else "$path.$k"
                        foundModemModes.add(p)
                        val v = obj.optString(k, "")
                        if (v.isNotEmpty() && v != "null") modemType = v
                    }
                    if (k.contains("HealthCheck", true) || path.contains("HealthCheck", true)) {
                        foundHealth.add(path)
                    }
                    if (k.contains("Signal", true) || k.equals("RSSI", true) || k.equals("RSRP", true) || k.equals("SINR", true)) {
                        val v = obj.optString(k, "")
                        if (v.isNotEmpty() && v != "0" && v != "null") {
                            signalSummary = if (signalSummary.isEmpty()) "$k: $v" else "$signalSummary | $k: $v"
                        }
                    }
                    if (k.contains("Operator", true) || k.equals("SPN", true) || k.equals("Provider", true)) {
                        val v = obj.optString(k, "")
                        if (v.isNotEmpty() && v != "null") operatorName = v
                    }
                }

                // Detect WAN Connections (Pelephone-1 (auto), mobile, etc.)
                val name = obj.optString("Name", "")
                    .ifEmpty { obj.optString("Alias", "") }
                    .ifEmpty { obj.optString("ConnectionName", "") }
                val hasWanShape = keys.any {
                    it.equals("ConnectionType", true) || it.equals("Type", true) ||
                        it.equals("Status", true) || it.equals("ConnectionStatus", true) ||
                        it.equals("IPAddress", true) || it.equals("ExternalIPAddress", true)
                }
                if (name.isNotEmpty() && hasWanShape &&
                    (path.contains("Connection", true) || path.contains("WAN", true) ||
                        path.contains("Interface", true) || path.contains("LTE", true) ||
                        name.equals("mobile", true) || name.contains("Pelephone", true))
                ) {
                    val status = obj.optString("ConnectionStatus", "")
                        .ifEmpty { obj.optString("Status", "Unknown") }
                    val cType = obj.optString("ConnectionType", "")
                        .ifEmpty { obj.optString("Type", "Mobile Internet") }
                    val ip = obj.optString("ExternalIPAddress", "")
                        .ifEmpty { obj.optString("IPAddress", "--") }
                    val gw = obj.optString("DefaultGateway", "")
                        .ifEmpty { obj.optString("Gateway", "--") }
                    val dns1 = obj.optString("DNSServers", "")
                        .ifEmpty { obj.optString("PrimaryDNS", "") }
                    val dns2 = obj.optString("SecondaryDNS", "")
                    val dnsJoined = listOf(dns1, dns2).filter { it.isNotEmpty() && it != "0.0.0.0" }.joinToString(", ")
                        .ifEmpty { "تلقائي من المزود" }
                    val hcObj = obj.optJSONObject("HealthCheck")
                    val hcEnabled = hcObj?.optBoolean("Enable", false) ?: obj.optBoolean("HealthCheckEnable", false)
                    val hcIp = hcObj?.optString("Address", "1.1.1.1") ?: obj.optString("HealthCheckAddress", "1.1.1.1")
                    val mtu = obj.optInt("MTU", obj.optInt("MaxMTUSize", 1500))
                    val connected = status.equals("Connected", true) ||
                        status.equals("Up", true) ||
                        status.equals("1", true) ||
                        (ip != "--" && ip != "0.0.0.0" && ip.isNotEmpty())
                    val isDef = (defaultGwPath.isNotEmpty() && (defaultGwPath == path || defaultGwPath == name)) ||
                        obj.optBoolean("DefaultGateway", false) ||
                        obj.optBoolean("IsDefault", false)

                    foundConns.add(
                        WanConnection(
                            path = path,
                            name = name,
                            type = cType,
                            status = status,
                            connected = connected,
                            isDefaultGateway = isDef,
                            ipAddress = ip.ifEmpty { "--" },
                            gateway = gw.ifEmpty { "--" },
                            dnsServers = dnsJoined,
                            networkMode = obj.optString("NetworkMode", obj.optString("Mode", modemType.ifEmpty { "Auto/3G" })),
                            mtu = mtu,
                            healthCheckEnabled = hcEnabled,
                            healthCheckIp = hcIp.ifEmpty { "1.1.1.1" }
                        )
                    )
                }
            }
        }

        dnsPaths = foundDns.toList()
        modemModePaths = foundModemModes.toList()
        healthCheckNodes = foundHealth.toList()
        mtuPaths = foundMtu.toList()

        // Ensure UI always shows clear status even on stripped firmware trees
        val summary = buildString {
            append("تم اكتشاف ${foundConns.size} اتصال WAN")
            if (dnsPaths.isNotEmpty()) append(" • ${dnsPaths.size} عقد DNS")
            if (discoveredReconnectHint.isNotEmpty()) append(" • $discoveredReconnectHint")
        }

        AppRuntime.updateState { st ->
            st.copy(
                routerReachable = true,
                routerModel = modelName.ifEmpty { st.routerModel },
                firmwareVersion = fwVer.ifEmpty { st.firmwareVersion },
                modemSignalText = signalSummary.ifEmpty { st.modemSignalText },
                modemNetworkType = modemType.ifEmpty { st.modemNetworkType },
                modemOperator = operatorName.ifEmpty { st.modemOperator },
                connections = foundConns,
                discoveredSummary = summary
            )
        }
        AppRuntime.addLog("INFO", "DISCOVERY", summary)
        true
    }

    private fun extractJsHints(jsText: String) {
        if (jsText.isEmpty()) return
        val hints = mutableListOf<String>()
        Regex("""method["']?\s*[:=]\s*["']Execute["'][^}]{0,220}""").findAll(jsText).take(3).forEach {
            hints.add(it.value.take(90))
        }
        Regex("""reconnect[a-zA-Z0-9_]*\s*\([^)]*\)""", RegexOption.IGNORE_CASE).findAll(jsText).take(3).forEach {
            hints.add(it.value.take(60))
        }
        discoveredReconnectHint = if (hints.isNotEmpty()) "JS: ${hints.first()}" else "JS scanned"
        discoveredJsEndpoints = hints.joinToString(" | ")
    }

    private fun walkJson(obj: JSONObject, prefix: String, depth: Int, visitor: (String, JSONObject) -> Unit) {
        if (depth > 12) return
        if (prefix.isNotEmpty()) visitor(prefix, obj)
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k == "#attr") continue
            val nextPath = if (prefix.isEmpty()) k else "$prefix.$k"
            when (val child = obj.opt(k)) {
                is JSONObject -> walkJson(child, nextPath, depth + 1, visitor)
                is JSONArray -> {
                    for (i in 0 until child.length()) {
                        val item = child.optJSONObject(i)
                        if (item != null) {
                            walkJson(item, "$nextPath.${i + 1}", depth + 1, visitor)
                        }
                    }
                }
            }
        }
    }

    /**
     * تنشيط الشبكة بطريقة ذكية بدون قطع الاتصال نهائياً (0ms Downtime):
     * 1) قياس زمن الاستجابة للراوتر ومزامنة الجلسة.
     * 2) تحفيز الراوتر نفسه لإرسال حزمة Ping من مودم الـ 3G عبر /websocket أو RPC لإيقاظ قناة CELL_DCH.
     * 3) إرسال نبضات تنشيط متوازية للـ DNS و TCP عبر الواي فاي لتحديث جداول NAT.
     */
    suspend fun smartZeroDropRefresh(): Triple<Boolean, Int, String> = withContext(Dispatchers.IO) {
        val cfg = prefs.loadConfig()
        val tRouter0 = System.nanoTime()
        val routerTcp = binder.measureTcpRtt(cfg.routerIp, 80, 1800)
        val routerMs = if (routerTcp > 0) routerTcp else ((System.nanoTime() - tRouter0) / 1_000_000L).toInt()

        // Step 1: Gentle router-side wake-up ping via ANWEB WebSocket / RPC (strict IP only, zero drop)
        var routerKickOk = false
        if (authenticate(false)) {
            routerKickOk = triggerRouterSidePing(cfg.routerIp, cfg.probeHost)
        }

        // Step 2: Parallel non-disruptive phone keepalive probes bound strictly to Wi-Fi
        val probes = listOf(
            async { binder.sendUdpDnsProbe(cfg.probeHost, "cloudflare.com", 2000) },
            async { binder.sendUdpDnsProbe(cfg.secondaryProbeHost, "google.com", 2000) },
            async { binder.measureTcpRtt(cfg.probeHost, 443, 2000) }
        ).awaitAll()

        val validProbes = probes.filter { it > 0 }
        val avgMs = if (validProbes.isNotEmpty()) validProbes.average().toInt() else -1
        val ok = validProbes.isNotEmpty()

        AppRuntime.addSample(avgMs, routerTcp, ok)
        AppRuntime.updateState { it.copy(refreshCount = it.refreshCount + 1) }

        val msg = if (ok) {
            val kickNote = if (routerKickOk) " + تنشيط المودم داخلياً" else ""
            "تم تنشيط الشبكة بدون انقطاع (${avgMs}ms$kickNote)"
        } else {
            "التنشيط الذكي كشف توقفاً صامتاً في الـ 3G — يُنصح بإعادة اتصال WAN"
        }
        AppRuntime.addLog(if (ok) "OK" else "WARN", "REFRESH", msg)
        Triple(ok, avgMs, msg)
    }

    private suspend fun triggerRouterSidePing(routerIp: String, targetIp: String): Boolean {
        val safeIp = Regex("""^\d{1,3}(\.\d{1,3}){3}$""").find(targetIp)?.value ?: "1.1.1.1"
        if (accessToken.isEmpty()) return false
        return try {
            val client = binder.buildWifiClient(timeoutSec = 4L)
            val wsReq = Request.Builder()
                .url("ws://$routerIp/websocket")
                .header("Origin", "http://$routerIp")
                .header("Cookie", "DMSD-Access-Token=$accessToken")
                .build()

            val done = CompletableDeferred<Boolean>()
            val ws = client.newWebSocket(wsReq, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("init 1")
                    webSocket.send("""sysutils:{"method":"ping","params":{"host":"$safeIp","-c":"1","-W":"1"}}""")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("\"end\":true") || text.contains("bytes from") || text.contains("PING")) {
                        done.complete(true)
                        webSocket.close(1000, "ok")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    done.complete(false)
                }
            })
            val res = withTimeoutOrNull(2600L) { done.await() } ?: false
            ws.cancel()
            res
        } catch (_: Exception) {
            false
        }
    }

    /**
     * تنفيذ RECONNECT لبروفايل mobile (أو أي بروفايل محدد) عبر ANWEB JSON-RPC 2.0
     */
    suspend fun reconnectWan(requestedName: String = ""): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val cfg = prefs.loadConfig()
        val targetName = requestedName.ifEmpty { cfg.targetConnection }.ifEmpty { "mobile" }

        AppRuntime.updateState { it.copy(busyAction = "جاري إعادة اتصال $targetName...") }
        AppRuntime.addLog("INFO", "RECONNECT", "بدء إعادة اتصال البروفايل: $targetName")

        try {
            if (!authenticate(false)) {
                return@withContext false to "تعذر تسجيل الدخول للراوتر (${cfg.routerIp}) — تأكد من الاتصال بواي فاي الراوتر"
            }

            // Discover connections if not cached
            if (AppRuntime.currentState().connections.isEmpty()) {
                discoverAndSync()
            }

            val conns = AppRuntime.currentState().connections
            val targetConn = conns.firstOrNull { it.name.equals(targetName, true) }
                ?: conns.firstOrNull { it.isDefaultGateway }
                ?: conns.firstOrNull { it.name.contains("mobile", true) }
                ?: conns.firstOrNull()

            val candidatePaths = mutableListOf<String>()
            if (targetConn != null) {
                candidatePaths.add(targetConn.path)
            }
            // Standard ANWEB WAN paths on DWR-921 C1/C3 as fallback
            candidatePaths.addAll(
                listOf(
                    "Device.Network.Connection.2",
                    "Device.Network.Connection.1",
                    "Device.IP.Interface.2",
                    "Device.IP.Interface.1"
                )
            )

            var rpcSucceeded = false
            var methodUsed = ""

            // Strategy 1: Native ANWEB Execute Reconnect action
            for (path in candidatePaths.distinct()) {
                val actions = listOf(
                    "Execute" to JSONObject().apply {
                        put("Command", "$path.Reconnect")
                    },
                    "Execute" to JSONObject().apply {
                        put("ParameterNames", JSONArray().put("$path.Reconnect"))
                    },
                    "Execute" to JSONObject().apply {
                        put("Object", path)
                        put("Method", "Reconnect")
                    }
                )
                for ((method, params) in actions) {
                    val res = callRpc(method, params)
                    if (res != null && !res.has("error")) {
                        rpcSucceeded = true
                        methodUsed = "Execute($path.Reconnect)"
                        break
                    }
                }
                if (rpcSucceeded) break
            }

            // Strategy 2: Soft Enable=false -> ApplyChanges -> Enable=true -> ApplyChanges
            if (!rpcSucceeded) {
                for (path in candidatePaths.distinct().take(3)) {
                    val disableRes = setSingleParam("$path.Enable", false)
                    if (disableRes) {
                        callRpc("ApplyChanges", JSONObject())
                        delay(700L)
                        val enableRes = setSingleParam("$path.Enable", true)
                        callRpc("ApplyChanges", JSONObject())
                        if (enableRes) {
                            rpcSucceeded = true
                            methodUsed = "Toggle($path.Enable)"
                            break
                        }
                    }
                }
            }

            if (!rpcSucceeded) {
                AppRuntime.addLog("WARN", "RECONNECT", "لم يستجب المسار المباشر، استخدم تبويب الراوتر المباشر للتحقق من اسم العقدة")
                return@withContext false to "الراوتر لم يقبل أمر Reconnect القياسي — افتح تبويب الراوتر المباشر لإتمامه بضغطة"
            }

            // Wait and verify real internet restoration
            val tStart = System.currentTimeMillis()
            var recovered = false
            var finalPing = -1
            for (attempt in 1..15) {
                delay(1000L)
                val p = binder.sendUdpDnsProbe(cfg.probeHost, "cloudflare.com", 1600)
                if (p > 0) {
                    recovered = true
                    finalPing = p
                    break
                }
            }
            val sec = "%.1f".format((System.currentTimeMillis() - tStart) / 1000.0)
            AppRuntime.updateState {
                it.copy(
                    healCount = it.healCount + 1,
                    lastHealTime = System.currentTimeMillis()
                )
            }
            if (recovered) {
                AppRuntime.addSample(finalPing, binder.measureTcpRtt(cfg.routerIp, 80, 1200), true)
            }
            discoverAndSync()

            val msg = if (recovered) {
                "تم إعادة الاتصال ($methodUsed) وعاد الإنترنت خلال $sec ثانية (${finalPing}ms)"
            } else {
                "تم إرسال أمر إعادة الاتصال ($methodUsed) — المودم يعيد التسجيل على الشبكة"
            }
            AppRuntime.addLog("OK", "RECONNECT", msg)
            true to msg
        } finally {
            AppRuntime.updateState { it.copy(busyAction = "") }
        }
    }

    suspend fun resetCellularModem(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        AppRuntime.updateState { it.copy(busyAction = "إعادة إنعاش شريحة المودم الداخلية...") }
        try {
            val res = callRpc("Execute", JSONObject().apply {
                put("Command", "Device.USB.Modem.1.Reset")
            }) ?: callRpc("Execute", JSONObject().apply {
                put("ParameterNames", JSONArray().put("Device.USB.Modem.1.Reset"))
            })
            val ok = res != null && !res.has("error")
            val msg = if (ok) {
                "تم إرسال أمر Reset للمودم الداخلي (Device.USB.Modem.1.Reset)"
            } else {
                "المودم لم يقبل إعادة التعيين عن بُعد — جرب إعادة اتصال WAN"
            }
            AppRuntime.addLog(if (ok) "OK" else "WARN", "MODEM", msg)
            ok to msg
        } finally {
            AppRuntime.updateState { it.copy(busyAction = "") }
        }
    }

    private suspend fun setSingleParam(paramPath: String, value: Any): Boolean {
        val spv = callRpc("SetParameterValues", JSONObject().apply {
            put("Parameters", JSONObject().apply { put(paramPath, value) })
        })
        if (spv != null && !spv.has("error")) return true

        val arr = JSONArray().put(
            JSONObject().apply {
                put("Name", paramPath)
                put("Value", value)
            }
        )
        val spvArr = callRpc("SetParameterValues", JSONObject().apply {
            put("ParameterList", arr)
        })
        return spvArr != null && !spvArr.has("error")
    }

    suspend fun applyDnsPreset(primary: String, secondary: String, label: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            AppRuntime.updateState { it.copy(busyAction = "تطبيق DNS السريع ($label)...") }
            try {
                if (!authenticate(false)) return@withContext false to "تعذر الدخول للراوتر"
                if (dnsPaths.isEmpty()) discoverAndSync()

                var applied = 0
                val candidates = dnsPaths.toMutableList()
                val conns = AppRuntime.currentState().connections
                conns.firstOrNull { it.name.equals(prefs.loadConfig().targetConnection, true) }?.let { c ->
                    candidates.add("${c.path}.ObtainDNSServers")
                    candidates.add("${c.path}.DNSServers")
                    candidates.add("${c.path}.PrimaryDNS")
                    candidates.add("${c.path}.SecondaryDNS")
                }

                for (p in candidates.distinct()) {
                    when {
                        p.endsWith("ObtainDNSServers", true) || p.endsWith("AutoDNS", true) -> {
                            if (setSingleParam(p, false)) applied++
                        }
                        p.endsWith("DNSServers", true) -> {
                            if (setSingleParam(p, "$primary,$secondary")) applied++
                        }
                        p.contains("Primary", true) || p.endsWith("DNS1", true) -> {
                            if (setSingleParam(p, primary)) applied++
                        }
                        p.contains("Secondary", true) || p.endsWith("DNS2", true) -> {
                            if (setSingleParam(p, secondary)) applied++
                        }
                    }
                }
                if (applied > 0) {
                    callRpc("ApplyChanges", JSONObject())
                    callRpc("SaveConfig", JSONObject())
                    AppRuntime.updateState { it.copy(activeDnsLabel = "$label ($primary)") }
                    val msg = "تم حقن $label ($primary / $secondary) في إعدادات الراوتر وحفظه"
                    AppRuntime.addLog("OK", "DNS", msg)
                    true to msg
                } else {
                    AppRuntime.updateState { it.copy(activeDnsLabel = "$label (وضع الفحص)") }
                    false to "لم يتمكن RPC من تعديل DNS تلقائياً — يمكنك ضبطه من تبويب الراوتر المباشر"
                }
            } finally {
                AppRuntime.updateState { it.copy(busyAction = "") }
            }
        }

    suspend fun enableRouterHealthCheck(enable: Boolean, checkIp: String = "1.1.1.1"): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            AppRuntime.updateState { it.copy(busyAction = "ضبط الفاحص الداخلي للراوتر...") }
            try {
                if (!authenticate(false)) return@withContext false to "تعذر الدخول للراوتر"
                if (healthCheckNodes.isEmpty()) discoverAndSync()

                val conns = AppRuntime.currentState().connections
                val targetPath = conns.firstOrNull { it.name.equals(prefs.loadConfig().targetConnection, true) }?.path
                    ?: "Device.Network.Connection.2"

                val hcRoots = (healthCheckNodes + listOf("$targetPath.HealthCheck", targetPath)).distinct()
                var okCount = 0
                for (root in hcRoots) {
                    if (setSingleParam("$root.Enable", enable) || setSingleParam("$root.HealthCheckEnable", enable)) {
                        okCount++
                    }
                    setSingleParam("$root.Address", checkIp)
                    setSingleParam("$root.HealthCheckAddress", checkIp)
                }
                if (okCount > 0) {
                    callRpc("ApplyChanges", JSONObject())
                    callRpc("SaveConfig", JSONObject())
                    discoverAndSync()
                    val msg = "تم تفعيل Health Check داخل الراوتر على $checkIp وحفظ الإعدادات"
                    AppRuntime.addLog("OK", "HEALTH", msg)
                    true to msg
                } else {
                    false to "يرجى تفعيل خيار Health Check يدوياً من صفحة WAN -> mobile داخل تبويب الراوتر"
                }
            } finally {
                AppRuntime.updateState { it.copy(busyAction = "") }
            }
        }

    suspend fun setModem3GLock(lock3G: Boolean): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        AppRuntime.updateState { it.copy(busyAction = if (lock3G) "تثبيت مودم الراوتر على 3G..." else "تبديل لوضع Auto...") }
        try {
            if (!authenticate(false)) return@withContext false to "تعذر الدخول للراوتر"
            if (modemModePaths.isEmpty()) discoverAndSync()

            val targetValues = if (lock3G) listOf("3G", "3G only", "WCDMA", "UMTS", "umts") else listOf("Auto", "auto")
            var done = false
            for (path in modemModePaths) {
                for (v in targetValues) {
                    if (setSingleParam(path, v)) {
                        done = true
                        break
                    }
                }
                if (done) break
            }
            if (done) {
                callRpc("ApplyChanges", JSONObject())
                callRpc("SaveConfig", JSONObject())
                discoverAndSync()
                val msg = if (lock3G) "تم تثبيت المودم على 3G لمنع التذبذب مع 4G الضعيف" else "تم تفعيل الوضع التلقائي Auto"
                AppRuntime.addLog("OK", "3G-LOCK", msg)
                true to msg
            } else {
                false to "تغيير وضع 3G Only يتم أحياناً من صفحة تعديل mobile داخل تبويب الراوتر المباشر"
            }
        } finally {
            AppRuntime.updateState { it.copy(busyAction = "") }
        }
    }

    suspend fun applyOptimalMtu(mtuValue: Int = 1420): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        AppRuntime.updateState { it.copy(busyAction = "ضبط حجم الحزم MTU = $mtuValue...") }
        try {
            if (!authenticate(false)) return@withContext false to "تعذر الدخول للراوتر"
            if (mtuPaths.isEmpty()) discoverAndSync()

            var updated = false
            for (p in mtuPaths) {
                if (setSingleParam(p, mtuValue)) {
                    updated = true
                    break
                }
            }
            if (updated) {
                callRpc("ApplyChanges", JSONObject())
                callRpc("SaveConfig", JSONObject())
                discoverAndSync()
                val msg = "تم ضبط MTU على $mtuValue لتقليل تقطيع حزم الـ 3G"
                AppRuntime.addLog("OK", "MTU", msg)
                true to msg
            } else {
                false to "لم يتم العثور على عقدة MTU قابلة للكتابة تلقائياً"
            }
        } finally {
            AppRuntime.updateState { it.copy(busyAction = "") }
        }
    }

    suspend fun runDnsBenchmark(): JSONArray = withContext(Dispatchers.IO) {
        val candidates = listOf(
            "Cloudflare" to "1.1.1.1",
            "AdGuard (حجب إعلانات)" to "94.140.14.14",
            "Google" to "8.8.8.8",
            "Quad9" to "9.9.9.9",
            "الراوتر الحالي" to prefs.loadConfig().routerIp
        )
        val results = JSONArray()
        for ((name, ip) in candidates) {
            val ms = binder.sendUdpDnsProbe(ip, "google.com", 2200)
            results.put(
                JSONObject().apply {
                    put("name", name)
                    put("ip", ip)
                    put("ms", ms)
                }
            )
        }
        AppRuntime.addLog("INFO", "BENCH", "اكتمل اختبار سرعة خوادم DNS")
        results
    }

    suspend fun runSpeedProbe(): JSONObject = withContext(Dispatchers.IO) {
        AppRuntime.updateState { it.copy(busyAction = "قياس سرعة التحميل والثبات عبر 3G...") }
        try {
            val cfg = prefs.loadConfig()
            val ping1 = binder.sendUdpDnsProbe(cfg.probeHost, "cloudflare.com", 2500)
            val ping2 = binder.sendUdpDnsProbe(cfg.secondaryProbeHost, "google.com", 2500)
            val client = binder.buildWifiClient(timeoutSec = 12L)

            val url = "https://speed.cloudflare.com/__down?bytes=350000"
            val req = Request.Builder().url(url).get().build()
            val t0 = System.nanoTime()
            var bytesRead = 0L
            var mbps = 0.0
            try {
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val stream = resp.body?.byteStream()
                        val buf = ByteArray(8192)
                        while (stream != null) {
                            val r = stream.read(buf)
                            if (r <= 0) break
                            bytesRead += r
                        }
                        val sec = ((System.nanoTime() - t0) / 1_000_000_000.0).coerceAtLeast(0.05)
                        mbps = ((bytesRead * 8.0) / 1_000_000.0) / sec
                    }
                }
            } catch (e: Exception) {
                AppRuntime.addLog("WARN", "SPEED", "تعذر إتمام اختبار السرعة: ${e.message}")
            }

            val obj = JSONObject().apply {
                put("downloadMbps", String.format("%.2f", mbps).toDouble())
                put("bytes", bytesRead)
                put("ping1Ms", ping1)
                put("ping2Ms", ping2)
                put("ok", bytesRead > 0)
            }
            AppRuntime.addLog("INFO", "SPEED", "نتيجة الفحص: ${obj.optDouble("downloadMbps")} Mbps | بنج ${ping1}ms")
            obj
        } finally {
            AppRuntime.updateState { it.copy(busyAction = "") }
        }
    }
}
