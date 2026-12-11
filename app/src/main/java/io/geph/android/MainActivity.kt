package io.geph.android

import android.annotation.SuppressLint
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import io.geph.android.SafeLog as Log
import android.view.MotionEvent
import android.view.View.OVER_SCROLL_NEVER
import android.webkit.*
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import com.frybits.harmony.getHarmonySharedPreferences
import io.geph.android.tun2socks.TunnelManager
import io.geph.android.tun2socks.TunnelState
import io.geph.android.tun2socks.TunnelVpnService
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.PrintWriter
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    // -------------------------------------------------------------------
    // Fields for the main (VPN-based) daemon / service.
    // -------------------------------------------------------------------
    private var mWebView: WebView? = null
    private var vpnReceiver: Receiver? = null
    @Volatile private var pageGeneration = 0L
    @Volatile private var bridgeReady = false

    // Current daemon configuration
    private var daemonArgs: DaemonArgs? = null

    private val accountEventSink by lazy { createAccountEventSink(applicationContext) }
    private val reviewPrompter by lazy { createReviewPrompter(applicationContext) }
    private val reviewPromptHandler by lazy { Handler(Looper.getMainLooper()) }
    private val reviewPromptRunnable = Runnable {
        maybeShowReviewPrompt()
        scheduleReviewPromptCheck()
    }


    // -------------------------------------------------------------------
    // The fallback daemon, used ONLY for "daemon_rpc" when the VPN daemon's
    // control Unix socket isn't reachable (e.g. the VPN service isn't running).
    // -------------------------------------------------------------------
    private var fallbackDaemon: GephDaemon? = null

    private val prepareVpnLauncher = registerForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            startTunnelService(applicationContext)
        }
    }

    private val exportLogsLauncher = registerForActivityResult(CreateDocument("text/plain")) { uri ->
        if (uri == null) {
            return@registerForActivityResult
        }
        thread {
            runCatching {
                contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { writer ->
                    writer.write(collectDebugLogs())
                }
            }.onFailure { error ->
                Log.e(TAG, "Failed to export logs", error)
                runOnUiThread {
                    Toast.makeText(this, "Failed to export logs", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // -------------------------------------------------------------------
    // Standard activity methods
    // -------------------------------------------------------------------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindWindowInsets()
        bindActivity()
        bindBackHandler()
        accountEventSink.initialize()

        val filter =
                IntentFilter().apply {
                    addAction(TunnelVpnService.TUNNEL_VPN_DISCONNECT_BROADCAST)
                    addAction(TunnelVpnService.TUNNEL_VPN_START_BROADCAST)
                    addAction(TunnelVpnService.TUNNEL_VPN_START_SUCCESS_EXTRA)
                }
        val receiver = Receiver()
        vpnReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // Start update service after the daemon is launched

        if (BuildConfig.BUILD_TYPE == "releaseAPK") {
            if (Build.VERSION.SDK_INT >= 33) {
                val permissionState = ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                )
                if (permissionState == PackageManager.PERMISSION_DENIED) {
                    ActivityCompat.requestPermissions(
                        this,
                        arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                        1
                    )
                }
            }
            startAutoUpdateService()
        }

        maybeShowReviewPrompt()
    }

    override fun onResume() {
        super.onResume()
        if (bridgeReady) mWebView?.evaluateJavascript("window.dispatchEvent(new Event('vpn_protection_changed'))", null)
        if (isServiceRunning) {
            val intent = intent
            if (intent != null && intent.action == ACTION_STOP_VPN_SERVICE) {
                intent.action = null
                stopVpn()
            }
        }
        maybeShowReviewPrompt()
    }

    override fun onDestroy() {
        super.onDestroy()
        vpnReceiver?.let(::unregisterReceiver)
        fallbackDaemon?.stopDaemon()
        fallbackDaemon = null
        bridgeReady = false
        pageGeneration++
        mWebView?.removeJavascriptInterface("Android")
        mWebView?.destroy()
        mWebView = null
        reviewPromptHandler.removeCallbacks(reviewPromptRunnable)

        Log.d(TAG, "destroying MainActivity")
    }

    // -------------------------------------------------------------------
    // WebView initialization
    // -------------------------------------------------------------------
    @SuppressLint("ClickableViewAccessibility", "SetJavaScriptEnabled")
    private fun bindActivity() {
        mWebView = findViewById(R.id.main_webview)
        val wview = mWebView!!
        wview.settings.javaScriptEnabled = true
        wview.settings.domStorageEnabled = true
        wview.settings.javaScriptCanOpenWindowsAutomatically = false
        wview.settings.allowFileAccess = false
        wview.settings.allowContentAccess = false
        wview.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        wview.settings.setSupportMultipleWindows(false)
        wview.settings.setSupportZoom(false)
        wview.settings.builtInZoomControls = false
        wview.settings.displayZoomControls = false
        wview.setOnTouchListener { _, event ->
            event.actionMasked == MotionEvent.ACTION_POINTER_DOWN || event.pointerCount > 1
        }
        wview.overScrollMode = OVER_SCROLL_NEVER
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        wview.webChromeClient = WebChromeClient()

        // asset loader
        val assetLoader =
                WebViewAssetLoader.Builder()
                        .addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(this))
                        .build()

        wview.webViewClient =
                object : WebViewClient() {
                    override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                    ): WebResourceResponse? {
                        if (request == null) {
                            throw RuntimeException("request is null")
                        }
                        if (request.method != "GET" || !WebSecurity.isAsset(request.url)) return WebSecurity.blocked()
                        val resp = assetLoader.shouldInterceptRequest(request.url) ?: return WebSecurity.blocked()
                        if (request.url.path?.endsWith(".js") == true) resp.mimeType = "text/javascript"
                        if (request.url.path == "/htmlbuild/index.html") {
                            val html = resp.data.bufferedReader().use { it.readText() }
                            val secured = html.replace("<head>", "<head><script src=\"/init.js\"></script>")
                            resp.data = secured.byteInputStream()
                            resp.responseHeaders = mapOf("Content-Security-Policy" to WebSecurity.contentPolicy(secured))
                        }
                        return resp
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        pageGeneration++
                        bridgeReady = url != null && WebSecurity.isDocument(Uri.parse(url))
                        if (!bridgeReady) {
                            view?.stopLoading()
                            view?.removeJavascriptInterface("Android")
                        }
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (request.isForMainFrame && WebSecurity.isDocument(request.url)) return false
                        if (request.isForMainFrame && request.hasGesture()) openExternal(request.url.toString())
                        return true
                    }

                    @Suppress("DEPRECATION")
                    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                        if (WebSecurity.isDocument(Uri.parse(url))) return false
                        openExternal(url)
                        return true
                    }
                }

        wview.addJavascriptInterface(NativeBridge(), "Android")
        wview.loadUrl("https://appassets.androidplatform.net/htmlbuild/index.html")
    }

    private fun bindWindowInsets() {
        if (Build.VERSION.SDK_INT < 35) return

        // Android 16 no longer honors the edge-to-edge opt-out. Keep the
        // WebView's viewport inside the bars, cutout and keyboard instead.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val container = findViewById<android.view.View>(R.id.main_container)
        container.fitsSystemWindows = false
        container.setBackgroundColor(Color.BLACK)
        WindowCompat.getInsetsController(window, container).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val safeArea = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom)
            // The WebView already has a resized viewport; don't inset it twice.
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(container)
    }

    private fun bindBackHandler() {
        onBackPressedDispatcher.addCallback(
                this,
                object : OnBackPressedCallback(true) {
                    override fun handleOnBackPressed() {
                        val webView = mWebView
                        if (webView != null && webView.canGoBack()) {
                            webView.goBack()
                            return
                        }

                        // No WebView history left; let the default activity back behavior run.
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
        )
    }

    // -------------------------------------------------------------------
    // JavaScript interface: dispatch calls from WebView to Kotlin
    // -------------------------------------------------------------------
    inner class NativeBridge {
        @JavascriptInterface fun jsVersion(): String = BuildConfig.VERSION_NAME
        @JavascriptInterface fun jsHasPlay(): String = runCatching {
            packageManager.getPackageInfo("com.android.vending", 0)
            "true"
        }.getOrDefault("false")

        @JavascriptInterface
        fun callRpc(verb: String, jsonArgs: String, requestId: String) {
            if (!bridgeReady || !requestId.matches(Regex("[0-9]{1,15}")) || jsonArgs.length > 1_048_576) return
            val generation = pageGeneration
            val wbview = mWebView ?: return
            thread {
                val outcome = runCatching { callRpcInner(verb, jsonArgs) }
                runOnUiThread {
                    if (mWebView !== wbview || !bridgeReady || pageGeneration != generation) return@runOnUiThread
                    val payload = outcome.getOrNull() ?: "Native operation failed"
                    wbview.evaluateJavascript(
                        "window.__nativeReply(${JSONObject.quote(requestId)},${outcome.isSuccess},${quoteJavaScriptString(payload)})", null
                    )
                }
            }
        }
    }

    private fun openExternal(url: String) {
        val uri = Uri.parse(url)
        if (!WebSecurity.isExternal(uri)) return
        runCatching { CustomTabsIntent.Builder().build().launchUrl(this, uri) }.onFailure {
            Toast.makeText(this, R.string.browser_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun quoteJavaScriptString(value: String): String {
        return JSONObject.quote(value)
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")
    }

    // -------------------------------------------------------------------
    // The actual handling of RPC calls
    // -------------------------------------------------------------------
    fun callRpcInner(verb: String?, jsonArgs: String?): String {
        val args = JSONArray(jsonArgs)
        require(verb in setOf("start_daemon", "restart_daemon", "stop_daemon", "daemon_rpc", "get_app_list", "get_lan_addresses", "set_exit_constraint", "get_app_icon", "export_logs", "get_debug_logs", "open_browser", "open_vpn_settings", "vpn_protection_status"))
        val expected = if (verb in setOf("start_daemon", "restart_daemon", "daemon_rpc", "set_exit_constraint", "get_app_icon", "open_browser")) 1 else 0
        require(args.length() == expected)
        when (verb) {
            "start_daemon" -> {
                // Create daemon args and start VPN service
                rpcStartDaemon(args.getJSONObject(0))
                return "null"
            }
            "restart_daemon" -> {
                rpcRestartDaemon(args.getJSONObject(0))
                return "null"
            }
            "stop_daemon" -> {
                // Stop the VPN service
                stopVpn()
                return "null"
            }
            "daemon_rpc" -> {
                val command = args.getString(0)
                val response = try {
                    localSocketRpc(TunnelManager.vpnControlSockPath(applicationContext), command)
                } catch (e: Exception) {
                    Log.w(TAG, "daemon_rpc unix socket failed, falling back", e)
                    if (!command.contains("\"method\":\"stop\"")) {
                        fallbackDaemonRpc(command)
                    } else {
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"\"}"
                    }
                }
                observeAccountStatusResponse(command, response)
                return response
            }
            "get_app_list" -> {
                return rpcGetAppList()
            }
            "get_lan_addresses" -> {
                return rpcGetLanAddresses()
            }
            "set_exit_constraint" -> {
                val exit = Json.parseToJsonElement(jsonArgs!!).jsonArray[0]
                return rpcSetExitConstraint(exit)
            }
            "get_app_icon" -> {
                return rpcGetAppIcon(args.getString(0))
            }
            "export_logs" -> {
                rpcExportLogs()
                return "null"
            }
            "get_debug_logs" -> {
                return JSONObject.quote(collectDebugLogs())
            }
            "open_browser" -> {
                val url = args.getString(0)
                require(WebSecurity.isExternal(Uri.parse(url)))
                runOnUiThread { openExternal(url) }
                return "null"
            }
            "vpn_protection_status" -> {
                val result = java.util.concurrent.atomic.AtomicReference("{\"always_on\":null,\"lockdown\":null}")
                val done = java.util.concurrent.CountDownLatch(1)
                val receiver = object : android.os.ResultReceiver(Handler(Looper.getMainLooper())) {
                    override fun onReceiveResult(code: Int, data: Bundle?) {
                        if (data != null && data.containsKey("always_on")) {
                            result.set(JSONObject().put("always_on", data.getBoolean("always_on"))
                                .put("lockdown", data.getBoolean("lockdown")).toString())
                        }
                        done.countDown()
                    }
                }
                sendBroadcast(Intent(TunnelVpnService.ACTION_QUERY_PROTECTION).setPackage(packageName).putExtra("receiver", receiver))
                done.await(2, java.util.concurrent.TimeUnit.SECONDS)
                return result.get()
            }
            "open_vpn_settings" -> {
                runOnUiThread {
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_VPN_SETTINGS)) }
                        .onFailure { Toast.makeText(this, R.string.vpn_settings_unavailable, Toast.LENGTH_SHORT).show() }
                }
                return "null"
            }
        }
        throw Exception("Unknown RPC verb: $verb")
    }

    private fun observeAccountStatusResponse(command: String, response: String) {
        runCatching {
            val request = JSONObject(command)
            if (request.optString("method") != "broker_rpc") {
                return
            }

            val params = request.optJSONArray("params") ?: return
            if (params.optString(0) != "get_user_info_by_cred") {
                return
            }

            val userInfo = JSONObject(response).optJSONObject("result") ?: return
            recordAccountLevel(userInfo)
        }.onFailure { error ->
            Log.w(TAG, "Failed to observe account status response", error)
        }
    }

    private fun recordAccountLevel(userInfo: JSONObject) {
        val userId =
                if (userInfo.has("user_id") && !userInfo.isNull("user_id")) {
                    userInfo.optLong("user_id").toString()
                } else {
                    "unknown"
                }
        val plusExpiresUnix =
                if (userInfo.has("plus_expires_unix") && !userInfo.isNull("plus_expires_unix")) {
                    userInfo.optLong("plus_expires_unix", 0L)
                } else {
                    0L
                }
        val level = if (plusExpiresUnix > 0L) "Plus" else "Free"
        val prefs = applicationContext.getSharedPreferences("account-level-events", MODE_PRIVATE)
        val key = "last-level:$userId"
        val previousLevel = prefs.getString(key, null)

        if (previousLevel == "Free" && level == "Plus") {
            accountEventSink.onPlusTransition()
        }

        prefs.edit().putString(key, level).apply()
    }

    // -------------------------------------------------------------------
    // "start_daemon" calls here: sets up the main VPN-based service
    // -------------------------------------------------------------------
    private fun rpcStartDaemon(args: JSONObject) {
        try {
            val jsonString = args.toString()
            val json = Json { ignoreUnknownKeys = true }
            daemonArgs = json.decodeFromString(DaemonArgs.serializer(), jsonString)

            // Store the DaemonArgs in shared preferences as JSON for the VPN service
            val prefs = applicationContext.getHarmonySharedPreferences("daemon")
            prefs.edit()
                    .putString(
                            TunnelManager.DAEMON_ARGS,
                            Json.encodeToString(DaemonArgs.serializer(), daemonArgs!!)
                    )
                    .apply()

            // Start the VPN service
            startVpn()

            // Block until daemon is reachable on its control socket (mirrors desktop wait_daemon_start)
            val socketPath = TunnelManager.vpnControlSockPath(applicationContext)
            if (!waitForLocalSocket(socketPath, 30_000)) {
                throw Exception("daemon did not become reachable within 30 seconds")
            }
            Thread.sleep(500)
            return

        } catch (e: Exception) {
            Log.e(TAG, "Error starting daemon: ${e.message}", e)
            throw e
        }
    }

    // -------------------------------------------------------------------
    // "set_exit_constraint" calls here: persists the new exit and, if the
    // tunnel is up, restarts the engine in place (the VpnService and tun stay
    // up throughout, so traffic blackholes rather than leaks during the swap)
    // -------------------------------------------------------------------
    private fun rpcSetExitConstraint(exit: JsonElement): String {
        val json = Json { ignoreUnknownKeys = true }
        val prefs = applicationContext.getHarmonySharedPreferences("daemon")
        val argsJson = prefs.getString(TunnelManager.DAEMON_ARGS, null)
                ?: return "null" // never started; nothing to update
        val newArgs = json.decodeFromString(DaemonArgs.serializer(), argsJson).copy(exit = exit)
        persistArgsAndRestartEngine(newArgs)
        return "null"
    }

    // -------------------------------------------------------------------
    // "restart_daemon" calls here: the GUI re-sends the full DaemonArgs when a
    // tunnel setting is changed while connected. Persist them and swap the
    // engine in place, exactly like set_exit_constraint.
    // -------------------------------------------------------------------
    private fun rpcRestartDaemon(argsObj: JSONObject) {
        val json = Json { ignoreUnknownKeys = true }
        val newArgs = json.decodeFromString(DaemonArgs.serializer(), argsObj.toString())
        daemonArgs = newArgs
        persistArgsAndRestartEngine(newArgs)
    }

    /**
     * Durably persist new DaemonArgs and, if the tunnel is currently up, swap
     * the engine in place (the VpnService and tun stay up throughout, so
     * traffic blackholes rather than leaks during the swap). If the tunnel is
     * down, the new args simply apply on the next connect.
     */
    private fun persistArgsAndRestartEngine(newArgs: DaemonArgs) {
        val json = Json { ignoreUnknownKeys = true }
        val prefs = applicationContext.getHarmonySharedPreferences("daemon")
        // commit(), not apply(): the VPN service process re-reads these on
        // restart, so the write must be durable before we send the intent.
        prefs.edit()
                .putString(
                        TunnelManager.DAEMON_ARGS,
                        json.encodeToString(DaemonArgs.serializer(), newArgs)
                )
                .commit()

        // Probe the engine's control socket to see whether the tunnel is up at
        // all (works across processes, unlike TunnelState). start_time doubles
        // as the restart ack: the new engine reports a different one.
        val socketPath = TunnelManager.vpnControlSockPath(applicationContext)
        val startTimeReq = """{"jsonrpc":"2.0","id":1,"method":"start_time","params":[]}"""
        val oldStartTime = try {
            localSocketRpc(socketPath, startTimeReq)
        } catch (e: Exception) {
            // Not connected: the new args simply apply on the next connect.
            return
        }

        val restartIntent =
                Intent(this, TunnelVpnService::class.java).apply {
                    action = TunnelVpnService.ACTION_RESTART_ENGINE
                }
        startService(restartIntent)

        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            try {
                if (localSocketRpc(socketPath, startTimeReq) != oldStartTime) {
                    return
                }
            } catch (_: Exception) {
                // mid-swap; keep waiting
            }
            Thread.sleep(250)
        }
        throw Exception("engine did not come back within 30 seconds")
    }

    // -------------------------------------------------------------------
    // Start the auto-update service with the daemon RPC function
    // -------------------------------------------------------------------
    private fun startAutoUpdateService() {
        ensureFallbackDaemon()
        val daemonRpcFunction = { method: String, args: JSONArray ->
            val jsonRequest =
                    JSONObject().apply {
                        put("jsonrpc", "2.0")
                        put("id", 100)
                        put("method", method)


                        put("params", args)
                    }

            callRpcInner("daemon_rpc", JSONArray().put(jsonRequest.toString()).toString())
        }

        thread {
            UpdateChecker(
                applicationContext,
                daemonRpcFunction,
            ).checkForUpdates()
        }
    }

    // -------------------------------------------------------------------
    // "export_logs" calls here
    // -------------------------------------------------------------------
    @JavascriptInterface
    fun rpcExportLogs() {
        exportLogsLauncher.launch("geph-debugpack.log")
    }

    // -------------------------------------------------------------------
    // Example: get list of installed apps
    // -------------------------------------------------------------------
    fun rpcGetAppList(): String {
        val pm = packageManager
        val packages = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        val bigArray = JSONArray()
        for (packageInfo in packages) {
            if (packageInfo.packageName == applicationContext.packageName) continue
            val jsonObject =
                    JSONObject().apply {
                        put("id", packageInfo.packageName)
                        put("friendly_name", packageInfo.loadLabel(pm))
                    }
            bigArray.put(jsonObject)
        }
        return bigArray.toString()
    }

    // -------------------------------------------------------------------
    // Non-loopback IPv4 addresses of this device, for the GUI's
    // "listen on all interfaces" display
    // -------------------------------------------------------------------
    fun rpcGetLanAddresses(): String {
        val addresses = JSONArray()
        java.net.NetworkInterface.getNetworkInterfaces()?.toList()
                ?.filter { it.isUp && !it.isLoopback }
                ?.flatMap { it.inetAddresses.toList() }
                ?.filter { it is java.net.Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.forEach { addresses.put(it.hostAddress) }
        return addresses.toString()
    }

    // -------------------------------------------------------------------
    // Example: get app icon
    // -------------------------------------------------------------------
    fun rpcGetAppIcon(packageName: String?): String {
        val pm = packageManager
        val icon = drawableToBitmap(pm.getApplicationIcon(packageName!!))
        val b64 = encodeToBase64(icon).replace("\n", "")
        return "\"data:image/png;base64,$b64\""
    }

    // -------------------------------------------------------------------
    // Methods for the main (VPN-based) daemon
    // -------------------------------------------------------------------
    protected fun prepareAndStartTunnelService() {
        Log.d(TAG, "Starting VpnService")
        if (prepareVpnService()) {
            startTunnelService(applicationContext)
        }
    }

    @Throws(ActivityNotFoundException::class)
    protected fun prepareVpnService(): Boolean {
        val prepareVpnIntent = VpnService.prepare(baseContext)
        if (prepareVpnIntent != null) {
            prepareVpnLauncher.launch(prepareVpnIntent)
            return false
        }
        return true
    }

    protected fun startTunnelService(context: Context?) {
        Log.i(TAG, "Starting tunnel service")
        val startTunnelVpn = Intent(context, TunnelVpnService::class.java)
        try {
            ContextCompat.startForegroundService(this, startTunnelVpn)
            TunnelState.getTunnelState().setStartingTunnelManager()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start tunnel vpn service", e)
        }
    }

    // -------------------------------------------------------------------
    // VPN controls
    // -------------------------------------------------------------------
    fun startVpn() {
        prepareAndStartTunnelService()
    }

    fun stopVpn() {
        Log.e(TAG, "Attempting to stop VPN")
        val stopTunnelVpn =
                Intent(this, TunnelVpnService::class.java).apply {
                    action = TunnelVpnService.ACTION_STOP_VPN
                }
        startService(stopTunnelVpn)
    }

    // -------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------
    /**
     * Simple helper to retrieve the service status
     * @return true iff the service is alive and running; false otherwise
     */
    protected val isServiceRunning: Boolean
        get() {
            val tunnelState = TunnelState.getTunnelState()
            return tunnelState.startingTunnelManager || tunnelState.tunnelManager != null
        }

    private fun maybeShowReviewPrompt() {
        reviewPrompter.maybePrompt(this)
        scheduleReviewPromptCheck()
    }

    private fun scheduleReviewPromptCheck() {
        reviewPromptHandler.removeCallbacks(reviewPromptRunnable)
        if (!ReviewPromptState.shouldScheduleReviewPrompt(applicationContext)) {
            return
        }

        val delayMs = ReviewPromptState.remainingContinuousVpnRuntimeMs(applicationContext)
        if (delayMs > 0L) {
            reviewPromptHandler.postDelayed(reviewPromptRunnable, delayMs)
        }
    }

    private inner class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                TunnelVpnService.TUNNEL_VPN_DISCONNECT_BROADCAST -> {
                    maybeShowReviewPrompt()
                }
                TunnelVpnService.TUNNEL_VPN_START_BROADCAST -> {
                    if (intent.getBooleanExtra(
                                    TunnelVpnService.TUNNEL_VPN_START_SUCCESS_EXTRA,
                                    false
                            )
                    ) {
                        maybeShowReviewPrompt()
                    }
                }
                TunnelVpnService.TUNNEL_VPN_START_SUCCESS_EXTRA -> {
                    Log.d(TAG, "broadcast: TUNNEL_VPN_START_SUCCESS_EXTRA")
                }
            }
        }
    }

    @Synchronized
    private fun ensureFallbackDaemon(): GephDaemon {
        val current = fallbackDaemon
        if (current != null && current.isAlive) {
            return current
        }
        current?.stopDaemon()
        fallbackDaemon = null

        val fallbackConfig = buildJsonObject {
            for ((key, value) in configTemplate(applicationContext)) {
                put(key, value)
            }
            put("cache", applicationContext.filesDir.resolve("cache_fallback").absolutePath)
            put("control_listen_unix", TunnelManager.fallbackControlSockPath(applicationContext))
        }
        return GephDaemon(applicationContext, fallbackConfig).also {
            Log.d(TAG, "STARTING FALLBACK DAEMON")
            fallbackDaemon = it
        }
    }

    @Synchronized
    private fun fallbackDaemonRpc(command: String): String {
        val socketPath = TunnelManager.fallbackControlSockPath(applicationContext)

        ensureFallbackDaemon()
        if (waitForLocalSocket(socketPath, 5_000)) {
            try {
                return localSocketRpc(socketPath, command)
            } catch (e: Exception) {
                Log.w(TAG, "fallback rpc failed, restarting daemon", e)
            }
        } else {
            Log.w(TAG, "fallback daemon did not bind socket in time, restarting")
        }

        fallbackDaemon?.stopDaemon()
        fallbackDaemon = null
        ensureFallbackDaemon()
        if (!waitForLocalSocket(socketPath, 5_000)) {
            throw IllegalStateException("fallback daemon did not become reachable")
        }
        return localSocketRpc(socketPath, command)
    }

    /**
     * Connect to a daemon's control RPC Unix socket, send one line-delimited
     * JSON-RPC request, and read back the one-line response.
     */
    private fun localSocketRpc(socketPath: String, command: String): String {
        val socket = LocalSocket()
        try {
            socket.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            val out = PrintWriter(socket.outputStream, true)
            val input = BufferedReader(InputStreamReader(socket.inputStream))
            out.println(command)
            return input.readLine() ?: throw IOException("daemon closed connection without responding")
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Poll-connect to the given Unix socket path until it accepts a connection
     * or the timeout elapses. Used to wait for a freshly-spawned daemon to
     * bind its control socket.
     */
    private fun waitForLocalSocket(socketPath: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var sleepMs = 5L
        while (System.currentTimeMillis() < deadline) {
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
                return true
            } catch (_: Exception) {
                Thread.sleep(sleepMs)
                sleepMs = (sleepMs * 2).coerceAtMost(500)
            } finally {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
        return false
    }

    private fun collectDebugLogs(): String {
        return runCatching {
            val process = ProcessBuilder("logcat", "-d", "-v", "brief", "GephDaemon:D", "MainActivity:D", "TunnelVpnService:D", "TunnelManager:D", "Bridge:I", "*:S")
                .redirectErrorStream(true)
                .start()
            process.inputStream.bufferedReader().use { reader ->
                reader.lineSequence().map(Log::redact).joinToString("\n")
            }
        }.getOrElse {
            "Unable to collect diagnostics"
        }
    }

    // -------------------------------------------------------------------
    // Companion object and other constants
    // -------------------------------------------------------------------
    companion object {
        const val ACTION_STOP_VPN_SERVICE = "stop_vpn_immediately"
        private val TAG = MainActivity::class.java.simpleName

        fun encodeToBase64(image: Bitmap): String {
            val baos = ByteArrayOutputStream()
            image.compress(Bitmap.CompressFormat.PNG, 100, baos)
            val b = baos.toByteArray()
            return Base64.encodeToString(b, Base64.DEFAULT)
        }

        fun drawableToBitmap(drawable: Drawable): Bitmap {
            if (drawable is BitmapDrawable) {
                return drawable.bitmap
            }
            val width = 32
            val height = 32
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            return bitmap
        }
    }
}
