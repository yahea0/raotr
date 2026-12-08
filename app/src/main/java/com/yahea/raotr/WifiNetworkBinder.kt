package com.yahea.raotr

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class WifiNetworkBinder(private val context: Context) {
    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    @Volatile
    private var trackedWifiNetwork: Network? = null

    @Volatile
    private var lastCaps: NetworkCapabilities? = null

    private var registered = false

    private val sharedCookies = ConcurrentHashMap<String, MutableList<Cookie>>()

    private val cookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val host = url.host
            val list = sharedCookies.getOrPut(host) { mutableListOf() }
            synchronized(list) {
                for (cookie in cookies) {
                    list.removeAll { it.name == cookie.name }
                    list.add(cookie)
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val list = sharedCookies[url.host] ?: return emptyList()
            return synchronized(list) {
                val now = System.currentTimeMillis()
                list.removeAll { it.expiresAt < now }
                list.toList()
            }
        }
    }

    fun clearCookies() {
        sharedCookies.clear()
    }

    fun injectCookie(host: String, name: String, value: String) {
        val list = sharedCookies.getOrPut(host) { mutableListOf() }
        synchronized(list) {
            list.removeAll { it.name == name }
            list.add(
                Cookie.Builder()
                    .name(name)
                    .value(value)
                    .domain(host)
                    .path("/")
                    .build()
            )
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            trackedWifiNetwork = network
            refreshWifiMetrics()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                trackedWifiNetwork = network
                lastCaps = networkCapabilities
                refreshWifiMetrics()
            }
        }

        override fun onLost(network: Network) {
            if (trackedWifiNetwork == network) {
                trackedWifiNetwork = findWifiNetwork()
                refreshWifiMetrics()
            }
        }
    }

    fun startTracking() {
        if (registered) return
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, callback)
            registered = true
            trackedWifiNetwork = findWifiNetwork()
            refreshWifiMetrics()
        } catch (_: Exception) {
        }
    }

    fun stopTracking() {
        if (!registered) return
        try {
            cm.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        registered = false
    }

    @Suppress("DEPRECATION")
    fun findWifiNetwork(): Network? {
        val current = trackedWifiNetwork
        if (current != null) {
            val caps = cm.getNetworkCapabilities(current)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                lastCaps = caps
                return current
            }
        }
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                trackedWifiNetwork = net
                lastCaps = caps
                return net
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    fun refreshWifiMetrics() {
        val net = findWifiNetwork()
        if (net == null) {
            AppRuntime.updateState {
                it.copy(
                    wifiConnected = false,
                    wifiRssiDbm = -127,
                    wifiLinkMbps = 0,
                    wifiFreqMhz = 0
                )
            }
            return
        }
        var rssi = -127
        var linkSpeed = 0
        var freq = 0
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val info = (lastCaps ?: cm.getNetworkCapabilities(net))?.transportInfo as? WifiInfo
                if (info != null) {
                    rssi = info.rssi
                    linkSpeed = info.linkSpeed
                    freq = info.frequency
                }
            }
            if (linkSpeed <= 0) {
                val legacy = wifiManager.connectionInfo
                if (legacy != null) {
                    rssi = legacy.rssi
                    linkSpeed = legacy.linkSpeed
                    freq = legacy.frequency
                }
            }
        } catch (_: Exception) {
        }

        AppRuntime.updateState {
            it.copy(
                wifiConnected = true,
                wifiRssiDbm = rssi,
                wifiLinkMbps = linkSpeed.coerceAtLeast(0),
                wifiFreqMhz = freq.coerceAtLeast(0)
            )
        }
    }

    fun bindProcessForWebView(enable: Boolean) {
        try {
            if (enable) {
                val net = findWifiNetwork()
                if (net != null) {
                    cm.bindProcessToNetwork(net)
                }
            } else {
                cm.bindProcessToNetwork(null)
            }
        } catch (_: Exception) {
        }
    }

    fun buildWifiClient(timeoutSec: Long = 8L, followRedirects: Boolean = true): OkHttpClient {
        val wifiNet = findWifiNetwork()
        val builder = OkHttpClient.Builder()
            .cookieJar(cookieJar)
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(timeoutSec, TimeUnit.SECONDS)
            .followRedirects(followRedirects)
            .retryOnConnectionFailure(true)

        if (wifiNet != null) {
            builder.socketFactory(wifiNet.socketFactory)
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    return try {
                        wifiNet.getAllByName(hostname).toList()
                    } catch (e: Exception) {
                        Dns.SYSTEM.lookup(hostname)
                    }
                }
            })
        }
        return builder.build()
    }

    fun measureTcpRtt(host: String, port: Int, timeoutMs: Int = 2400): Int {
        val wifiNet = findWifiNetwork()
        val socket = wifiNet?.socketFactory?.createSocket() ?: Socket()
        return try {
            val addr = if (wifiNet != null) {
                wifiNet.getAllByName(host).firstOrNull() ?: InetAddress.getByName(host)
            } else {
                InetAddress.getByName(host)
            }
            val t0 = System.nanoTime()
            socket.connect(InetSocketAddress(addr, port), timeoutMs)
            val elapsed = ((System.nanoTime() - t0) / 1_000_000L).toInt()
            elapsed.coerceAtLeast(1)
        } catch (_: Exception) {
            -1
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    fun sendUdpDnsProbe(dnsServer: String, domain: String = "cloudflare.com", timeoutMs: Int = 2200): Int {
        val wifiNet = findWifiNetwork()
        return try {
            val sock = java.net.DatagramSocket()
            try {
                wifiNet?.bindSocket(sock)
                sock.soTimeout = timeoutMs
                val query = buildDnsQueryPacket(domain)
                val dest = InetAddress.getByName(dnsServer)
                val t0 = System.nanoTime()
                sock.send(java.net.DatagramPacket(query, query.size, dest, 53))
                val respBuf = ByteArray(512)
                sock.receive(java.net.DatagramPacket(respBuf, respBuf.size))
                val elapsed = ((System.nanoTime() - t0) / 1_000_000L).toInt()
                elapsed.coerceAtLeast(1)
            } finally {
                sock.close()
            }
        } catch (_: Exception) {
            -1
        }
    }

    private fun buildDnsQueryPacket(domain: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val id = (System.nanoTime() and 0xFFFF).toInt()
        out.write((id shr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(0x01); out.write(0x00)
        out.write(0x00); out.write(0x01)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        for (label in domain.split(".")) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        out.write(0x00); out.write(0x01)
        out.write(0x00); out.write(0x01)
        return out.toByteArray()
    }
}
