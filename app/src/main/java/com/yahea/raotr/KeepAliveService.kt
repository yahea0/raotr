package com.yahea.raotr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class KeepAliveService : Service() {

    companion object {
        const val CHANNEL_WATCHDOG = "raotr_watchdog_channel"
        const val CHANNEL_ALERTS = "raotr_alerts_channel"
        const val NOTIFICATION_ID = 9210

        const val ACTION_START = "com.yahea.raotr.START_WATCHDOG"
        const val ACTION_STOP = "com.yahea.raotr.STOP_WATCHDOG"
        const val ACTION_SOFT_REFRESH = "com.yahea.raotr.SOFT_REFRESH"
        const val ACTION_RECONNECT_NOW = "com.yahea.raotr.RECONNECT_NOW"

        fun start(context: Context) {
            val intent = Intent(context, KeepAliveService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, KeepAliveService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        fun triggerSoftRefresh(context: Context) {
            val intent = Intent(context, KeepAliveService::class.java).apply { action = ACTION_SOFT_REFRESH }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun triggerReconnect(context: Context) {
            val intent = Intent(context, KeepAliveService::class.java).apply { action = ACTION_RECONNECT_NOW }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: PrefsStore
    private lateinit var binder: WifiNetworkBinder
    private lateinit var client: AnwebClient
    private var loopJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var consecutiveFailures = 0
    private var lastAutoHealMs = 0L

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsStore(this)
        binder = WifiNetworkBinder(this)
        binder.startTracking()
        client = AnwebClient(binder, prefs)
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prefs.setWatchdogRequested(false)
                stopLoop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SOFT_REFRESH -> {
                ensureForeground()
                scope.launch {
                    client.smartZeroDropRefresh()
                    updateNotification()
                    RaotrWidgetProvider.refreshAllWidgets(this@KeepAliveService)
                }
                return START_STICKY
            }
            ACTION_RECONNECT_NOW -> {
                ensureForeground()
                scope.launch {
                    client.reconnectWan()
                    consecutiveFailures = 0
                    updateNotification()
                    RaotrWidgetProvider.refreshAllWidgets(this@KeepAliveService)
                }
                return START_STICKY
            }
            else -> {
                prefs.setWatchdogRequested(true)
                ensureForeground()
                startWatchdogLoop()
                return START_STICKY
            }
        }
    }

    private fun ensureForeground() {
        startForeground(NOTIFICATION_ID, buildNotification())
        AppRuntime.updateState { it.copy(watchdogRunning = true) }
    }

    private fun startWatchdogLoop() {
        if (loopJob?.isActive == true) return
        AppRuntime.addLog("OK", "WATCHDOG", "تم تشغيل حارس الاستقرار الدائم في الخلفية")
        manageWakeLock()

        loopJob = scope.launch {
            // Initial router discovery
            client.discoverAndSync()
            while (isActive) {
                val cfg = prefs.loadConfig()
                manageWakeLock()
                binder.refreshWifiMetrics()

                val wifiNet = binder.findWifiNetwork()
                if (wifiNet == null) {
                    AppRuntime.updateState { it.copy(routerReachable = false, internetOnline = false) }
                    updateNotification("بانتظار الاتصال بواي فاي الراوتر...")
                    delay(8000L)
                    continue
                }

                // 1) Measure local router link & send ultra-light non-disruptive keepalive packet
                val routerMs = binder.measureTcpRtt(cfg.routerIp, 80, 1800)
                var netMs = binder.sendUdpDnsProbe(cfg.probeHost, "cloudflare.com", 2100)
                if (netMs <= 0) {
                    netMs = binder.sendUdpDnsProbe(cfg.secondaryProbeHost, "google.com", 2100)
                }

                val ok = netMs > 0
                AppRuntime.updateState { it.copy(routerReachable = routerMs > 0) }
                AppRuntime.addSample(netMs, routerMs, ok)

                if (ok) {
                    if (consecutiveFailures > 0) {
                        AppRuntime.addLog("OK", "WATCHDOG", "استقرت الشبكة (${netMs}ms)")
                    }
                    consecutiveFailures = 0
                } else if (routerMs > 0) {
                    consecutiveFailures++
                    AppRuntime.addLog("WARN", "WATCHDOG", "توقف صامت بالـ 3G ($consecutiveFailures/${cfg.autoHealFailThreshold})")

                    // Before hard reconnect, attempt 1 gentle router-side smart refresh on failure #1
                    if (consecutiveFailures == 1) {
                        val (softOk, softMs, _) = client.smartZeroDropRefresh()
                        if (softOk) {
                            consecutiveFailures = 0
                            AppRuntime.addLog("OK", "WATCHDOG", "نجح التنشيط الذكي بدون قطع (${softMs}ms)")
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (cfg.autoHealEnabled &&
                        consecutiveFailures >= cfg.autoHealFailThreshold &&
                        now - lastAutoHealMs > 30_000L
                    ) {
                        lastAutoHealMs = now
                        consecutiveFailures = 0
                        AppRuntime.addLog("WARN", "AUTO-HEAL", "تفعيل إعادة الاتصال الذكية تلقائياً...")
                        val (healed, msg) = client.reconnectWan()
                        sendAlertNotification(
                            if (healed) "تم إصلاح انقطاع الراوتر تلقائياً" else "تنبيه انقطاع الراوتر",
                            msg
                        )
                    }
                }

                updateNotification()
                RaotrWidgetProvider.refreshAllWidgets(this@KeepAliveService)
                delay(cfg.heartbeatIntervalSec * 1000L)
            }
        }
    }

    private fun stopLoop() {
        loopJob?.cancel()
        loopJob = null
        releaseWakeLock()
        AppRuntime.updateState { it.copy(watchdogRunning = false) }
        AppRuntime.addLog("INFO", "WATCHDOG", "تم إيقاف حارس الخلفية")
    }

    private fun manageWakeLock() {
        val want = prefs.loadConfig().keepScreenAwakeLock
        if (want && wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RAOTR::KeepAliveLock").apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L)
            }
        } else if (!want && wakeLock != null) {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val quiet = NotificationChannel(
                CHANNEL_WATCHDOG,
                "حارس استقرار RAOTR",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "يبقي اتصال 3G نشطاً في الخلفية بدون صوت"
                setShowBadge(false)
            }
            val alerts = NotificationChannel(
                CHANNEL_ALERTS,
                "تنبيهات الإصلاح التلقائي",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(quiet)
            nm.createNotificationChannel(alerts)
        }
    }

    private fun buildNotification(customText: String? = null): Notification {
        val st = AppRuntime.currentState()
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val refreshIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, KeepAliveService::class.java).apply { action = ACTION_SOFT_REFRESH },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val reconnectIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, KeepAliveService::class.java).apply { action = ACTION_RECONNECT_NOW },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val statusTxt = customText ?: if (!st.wifiConnected) {
            "بانتظار الواي فاي..."
        } else if (st.internetOnline) {
            "متصل • البنج ${st.currentPingMs}ms • إنعاش: ${st.refreshCount} • إصلاح: ${st.healCount}"
        } else {
            "الشبكة متوقفة • جاري الفحص (${st.healCount})"
        }

        return NotificationCompat.Builder(this, CHANNEL_WATCHDOG)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("RAOTR • حارس استقرار DWR-921")
            .setContentText(statusTxt)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "تنشيط ذكي", refreshIntent)
            .addAction(0, "إعادة اتصال", reconnectIntent)
            .build()
    }

    private fun updateNotification(customText: String? = null) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(customText))
    }

    private fun sendAlertNotification(title: String, body: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val notif = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .build()
        nm.notify(9211, notif)
    }

    override fun onDestroy() {
        stopLoop()
        binder.stopTracking()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
