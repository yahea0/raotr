package com.yahea.raotr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: PrefsStore
    private lateinit var binder: WifiNetworkBinder
    private lateinit var client: AnwebClient

    private lateinit var rootLayout: FrameLayout
    private lateinit var uiWebView: WebView
    private lateinit var routerWebView: WebView
    private var routerTabOpen = false

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = PrefsStore(this)
        binder = WifiNetworkBinder(this)
        binder.startTracking()
        client = AnwebClient(binder, prefs)

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#080D16"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        uiWebView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#080D16"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        routerWebView = WebView(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP
            ).apply {
                topMargin = dpToPx(54)
                bottomMargin = dpToPx(74)
            }
        }

        rootLayout.addView(uiWebView)
        rootLayout.addView(routerWebView)
        setContentView(rootLayout)

        setupUiWebView()
        setupRouterWebView()
        observeAppRuntime()
        requestNeededPermissions()

        if (prefs.isWatchdogRequested()) {
            KeepAliveService.start(this)
        }

        lifecycleScope.launch(Dispatchers.IO) {
            client.discoverAndSync()
            client.smartZeroDropRefresh()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (routerTabOpen && routerWebView.canGoBack()) {
                    routerWebView.goBack()
                } else if (routerTabOpen) {
                    setRouterWebVisibility(false, "")
                    emitEvent("TAB_CHANGED", JSONObject().put("tab", "dashboard"))
                } else if (uiWebView.canGoBack()) {
                    uiWebView.goBack()
                } else {
                    finish()
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupUiWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        uiWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        uiWebView.addJavascriptInterface(NativeBridge(), "RaotrNative")

        uiWebView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                emitStateSnapshot()
            }
        }
        uiWebView.webChromeClient = WebChromeClient()
        uiWebView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupRouterWebView() {
        routerWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }

        routerWebView.webChromeClient = WebChromeClient()
        routerWebView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val cfg = prefs.loadConfig()
                val userJs = JSONObject.quote(cfg.username)
                val passJs = JSONObject.quote(cfg.password)

                // Safe one-shot AngularJS auto-login injector for D-Link DWR-921 ANWEB
                val autoLoginScript = """
                    (function() {
                        if (window.__raotrLoginAttempted) return;
                        var tries = 0;
                        var timer = setInterval(function() {
                            tries++;
                            if (tries > 20) { clearInterval(timer); return; }
                            var passEl = document.querySelector('input[type="password"]');
                            if (!passEl || passEl.offsetParent === null) return;
                            var form = passEl.closest('form') || document;
                            var userEl = form.querySelector('input[type="text"], input[name*="login"], input[ng-model*="login"]');
                            if (userEl) {
                                userEl.value = $userJs;
                                userEl.dispatchEvent(new Event('input', { bubbles: true }));
                                userEl.dispatchEvent(new Event('change', { bubbles: true }));
                            }
                            passEl.value = $passJs;
                            passEl.dispatchEvent(new Event('input', { bubbles: true }));
                            passEl.dispatchEvent(new Event('change', { bubbles: true }));
                            var btn = form.querySelector('button[type="submit"], input[type="submit"], button.btn-primary, button');
                            if (btn) {
                                window.__raotrLoginAttempted = true;
                                clearInterval(timer);
                                setTimeout(function() { btn.click(); }, 180);
                            }
                        }, 250);
                    })();
                """.trimIndent()
                view?.evaluateJavascript(autoLoginScript, null)
            }
        }
    }

    private fun setRouterWebVisibility(show: Boolean, targetUrl: String) {
        runOnUiThread {
            routerTabOpen = show
            binder.bindProcessForWebView(show || prefs.loadConfig().bindWifiStrictly)
            if (show) {
                routerWebView.visibility = View.VISIBLE
                val cfg = prefs.loadConfig()
                val cleanIp = cfg.routerIp.removePrefix("http://").trimEnd('/')
                val dest = targetUrl.ifEmpty { "http://$cleanIp/admin/index.html#/network/wan/info" }
                if (routerWebView.url.isNullOrEmpty() || routerWebView.url != dest) {
                    routerWebView.evaluateJavascript("window.__raotrLoginAttempted = false;", null)
                    routerWebView.loadUrl(dest)
                }
            } else {
                routerWebView.visibility = View.GONE
            }
        }
    }

    private fun observeAppRuntime() {
        lifecycleScope.launch {
            AppRuntime.state.collectLatest { st ->
                emitEvent("STATE", st.toJson())
            }
        }
        lifecycleScope.launch {
            AppRuntime.samples.collect { sample ->
                emitEvent("SAMPLE", sample.toJson())
            }
        }
        lifecycleScope.launch {
            AppRuntime.logs.collect { log ->
                emitEvent("LOG", log.toJson())
            }
        }
    }

    private fun emitStateSnapshot() {
        val snap = JSONObject().apply {
            put("state", AppRuntime.currentState().toJson())
            put("config", prefs.loadConfig().toJson())
            put("samples", AppRuntime.snapshotSamplesJson())
            put("logs", AppRuntime.snapshotLogsJson())
            put("batteryOptimized", isBatteryOptimized())
        }
        emitEvent("SNAPSHOT", snap)
    }

    private fun emitEvent(type: String, payload: Any) {
        val envelope = JSONObject().apply {
            put("type", type)
            put("payload", payload)
        }.toString()
        val quoted = JSONObject.quote(envelope)
        runOnUiThread {
            if (::uiWebView.isInitialized) {
                uiWebView.evaluateJavascript("window.__onRaotrEvent && window.__onRaotrEvent($quoted);", null)
            }
        }
    }

    private fun requestNeededPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            if (granted != PackageManager.PERMISSION_GRANTED) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun isBatteryOptimized(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return !pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    inner class NativeBridge {
        @JavascriptInterface
        fun getSnapshot(): String {
            return JSONObject().apply {
                put("state", AppRuntime.currentState().toJson())
                put("config", prefs.loadConfig().toJson())
                put("samples", AppRuntime.snapshotSamplesJson())
                put("logs", AppRuntime.snapshotLogsJson())
                put("batteryOptimized", isBatteryOptimized())
            }.toString()
        }

        @JavascriptInterface
        fun smartRefresh() {
            lifecycleScope.launch(Dispatchers.IO) {
                val (ok, ms, msg) = client.smartZeroDropRefresh()
                emitEvent("TOAST", JSONObject().put("ok", ok).put("ms", ms).put("message", msg))
                RaotrWidgetProvider.refreshAllWidgets(this@MainActivity)
            }
        }

        @JavascriptInterface
        fun reconnectWan(targetName: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                val (ok, msg) = client.reconnectWan(targetName)
                emitEvent("TOAST", JSONObject().put("ok", ok).put("message", msg))
                RaotrWidgetProvider.refreshAllWidgets(this@MainActivity)
            }
        }

        @JavascriptInterface
        fun resetModem() {
            lifecycleScope.launch(Dispatchers.IO) {
                val (ok, msg) = client.resetCellularModem()
                emitEvent("TOAST", JSONObject().put("ok", ok).put("message", msg))
            }
        }

        @JavascriptInterface
        fun discoverRouter() {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = client.discoverAndSync()
                val msg = if (ok) "تم فحص ومزامنة عقد الراوتر بنجاح" else "تعذر الوصول لصفحة الراوتر (${prefs.loadConfig().routerIp})"
                emitEvent("TOAST", JSONObject().put("ok", ok).put("message", msg))
            }
        }

        @JavascriptInterface
        fun applyDns(primary: String, secondary: String, label: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                val (ok, msg) = client.applyDnsPreset(primary, secondary, label)
                emitEvent("TOAST", JSONObject().put("ok", ok).put("message", msg))
            }
        }

        @JavascriptInterface
        fun setHealthCheck(enable: Boolean, ip: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                val (ok, msg) = client.enableRouterHealthCheck(enable, ip)
                emitEvent("TOAST", JSONObject().put("ok", ok).put("message", msg))
            }
        }

        @JavascriptInterface
        fun set3GLock(lock3G: Boolean) {
            lifecycleScope.launch(Dispatchers.IO) {
                val (ok, msg) = client.setModem3GLock(lock3G)
                emitEvent("TOAST", JSONObject().put("ok", ok).put("message", msg))
            }
        }

        @JavascriptInterface
        fun applyMtu(mtu: Int) {
            lifecycleScope.launch(Dispatchers.IO) {
                val (ok, msg) = client.applyOptimalMtu(mtu)
                emitEvent("TOAST", JSONObject().put("ok", ok).put("message", msg))
            }
        }

        @JavascriptInterface
        fun runDnsBenchmark() {
            lifecycleScope.launch(Dispatchers.IO) {
                val arr = client.runDnsBenchmark()
                emitEvent("DNS_BENCH", arr)
            }
        }

        @JavascriptInterface
        fun runSpeedProbe() {
            lifecycleScope.launch(Dispatchers.IO) {
                val res = client.runSpeedProbe()
                emitEvent("SPEED_RESULT", res)
            }
        }

        @JavascriptInterface
        fun toggleWatchdog(enable: Boolean) {
            if (enable) {
                KeepAliveService.start(this@MainActivity)
            } else {
                KeepAliveService.stop(this@MainActivity)
            }
        }

        @JavascriptInterface
        fun saveConfig(jsonStr: String) {
            val updated = prefs.saveConfig(JSONObject(jsonStr))
            binder.bindProcessForWebView(updated.bindWifiStrictly || routerTabOpen)
            emitEvent("CONFIG_SAVED", updated.toJson())
            emitEvent("TOAST", JSONObject().put("ok", true).put("message", "تم حفظ الإعدادات وتطبيقها"))
        }

        @JavascriptInterface
        fun setRouterView(show: Boolean, url: String) {
            setRouterWebVisibility(show, url)
        }

        @JavascriptInterface
        fun reloadRouterView() {
            runOnUiThread {
                routerWebView.evaluateJavascript("window.__raotrLoginAttempted = false;", null)
                routerWebView.reload()
            }
        }

        @JavascriptInterface
        fun requestIgnoreBatteryOptimization() {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        binder.bindProcessForWebView(false)
        binder.stopTracking()
        super.onDestroy()
    }
}
