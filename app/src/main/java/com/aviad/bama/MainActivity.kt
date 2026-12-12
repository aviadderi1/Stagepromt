package com.aviad.bama

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.KeyEvent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.app.UiModeManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.provider.OpenableColumns
import android.util.Base64
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import kotlin.concurrent.thread
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private var pageReady = false
    private var pendingUri: Uri? = null
    private var pendingJs: String? = null
    private var pendingInstall: java.io.File? = null

    private fun startInstall(f: java.io.File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", f)
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            js("window.__updProg&&window.__updProg(101)")
        } catch (e: Exception) { js("window.__updErr&&window.__updErr(" + JSONObject.quote(e.message ?: "install") + ")") }
    }

    override fun onResume() {
        super.onResume()
        val f = pendingInstall
        if (f != null && (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())) { pendingInstall = null; startInstall(f) }
    }
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    /* ===== voice search ===== */
    private var recognizer: SpeechRecognizer? = null
    private var voiceLang = "he-IL"
    private var lastLvl = 0L

    private val isTv by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            (getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }

    private val micPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) startVoice(voiceLang) else voiceJs("err", "perm")
        }

    private val voiceIntentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val t = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (res.resultCode == Activity.RESULT_OK && !t.isNullOrBlank()) voiceJs("final", t) else voiceJs("end", "")
        }

    private fun voiceJs(kind: String, text: String) =
        js("window.__voice&&window.__voice(" + JSONObject.quote(kind) + "," + JSONObject.quote(text) + ")")

    private fun speechIntent(lang: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)

    /** System voice dialog (Google). Used when the in-app recognizer is not available. */
    private fun voiceDialog(lang: String) {
        try {
            voiceIntentLauncher.launch(speechIntent(lang).putExtra(RecognizerIntent.EXTRA_PROMPT,
                if (lang.startsWith("he")) "מה לחפש?" else "What to search?"))
            voiceJs("ready", "")
        } catch (_: Exception) { voiceJs("err", "none") }
    }

    private fun stopVoice() {
        recognizer?.let { try { it.cancel(); it.destroy() } catch (_: Exception) { } }
        recognizer = null
    }

    private fun startVoice(lang: String) {
        voiceLang = lang
        stopVoice()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { voiceDialog(lang); return }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermLauncher.launch(android.Manifest.permission.RECORD_AUDIO); return
        }
        val r = try { SpeechRecognizer.createSpeechRecognizer(this) } catch (_: Exception) { null }
        if (r == null) { voiceDialog(lang); return }
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { voiceJs("ready", "") }
            override fun onBeginningOfSpeech() { }
            override fun onRmsChanged(rmsdB: Float) {
                val now = System.currentTimeMillis()
                if (now - lastLvl > 90) { lastLvl = now; js("window.__voiceLvl&&window.__voiceLvl(" + rmsdB + ")") }
            }
            override fun onBufferReceived(buffer: ByteArray?) { }
            override fun onEndOfSpeech() { voiceJs("think", "") }
            override fun onError(error: Int) {
                if (recognizer !== r) return
                stopVoice()
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> voiceJs("err", "nomatch")
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> voiceJs("err", "perm")
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> voiceJs("err", "net")
                    12, 13 -> voiceDialog(lang) // language not supported / unavailable in the in-app engine
                    else -> voiceJs("err", "gen")
                }
            }
            override fun onResults(results: Bundle?) {
                if (recognizer !== r) return
                val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                stopVoice()
                if (t.isNullOrBlank()) voiceJs("err", "nomatch") else voiceJs("final", t)
            }
            override fun onPartialResults(partial: Bundle?) {
                val t = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!t.isNullOrBlank()) voiceJs("partial", t)
            }
            override fun onEvent(eventType: Int, params: Bundle?) { }
        })
        try { r.startListening(speechIntent(lang)) } catch (_: Exception) { stopVoice(); voiceDialog(lang) }
    }

    private val cast by lazy { CastServer(applicationContext) }
    private val ccDevices = LinkedHashMap<String, CastDevice>()
    private val chromecast by lazy {
        Chromecast(this, object : Chromecast.Listener {
            override fun onDevices(list: List<CastDevice>, scanning: Boolean) {
                list.forEach { ccDevices[it.id] = it }
                val arr = org.json.JSONArray()
                list.forEach { arr.put(it.toJson()) }
                js("window.__ccDevices && window.__ccDevices(" + arr.toString() + "," + scanning + ")")
            }

            override fun onStatus(deviceId: String?, state: String, message: String) {
                js("window.__ccStatus && window.__ccStatus(" + JSONObject.quote(deviceId ?: "") + "," +
                    JSONObject.quote(state) + "," + JSONObject.quote(message) + ")")
            }
        })
    }
    private var casting = false
    private var stage: StagePresentation? = null
    private val displayManager by lazy { getSystemService(Context.DISPLAY_SERVICE) as DisplayManager }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) { refreshStage() }
        override fun onDisplayRemoved(id: Int) { refreshStage() }
        override fun onDisplayChanged(id: Int) { }
    }

    private val pickLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val uri = res.data?.data
            if (res.resultCode == Activity.RESULT_OK && uri != null) sendPdf(uri)
            else js("window.__pdfCancel && window.__pdfCancel()")
        }

    private var fileReq: Triple<String, String, String>? = null   // id, kind, text

    private val saveLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val req = fileReq; fileReq = null
            val uri = res.data?.data
            if (req == null) return@registerForActivityResult
            if (res.resultCode != Activity.RESULT_OK || uri == null) { fileDone(req.first, false, "cancel"); return@registerForActivityResult }
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Exception) { }
            if (req.second == "savebin") writeBytes(req.first, uri, req.third) else writeUri(req.first, uri, req.third, uri.toString())
        }

    private val openLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val req = fileReq; fileReq = null
            val uri = res.data?.data
            if (req == null) return@registerForActivityResult
            if (res.resultCode != Activity.RESULT_OK || uri == null) { fileDone(req.first, false, "cancel"); return@registerForActivityResult }
            thread {
                try {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException("empty")
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    runOnUiThread {
                        js("window.__fileBegin()")
                        var i = 0
                        while (i < b64.length) { val e = minOf(i + 400_000, b64.length); js("window.__fileChunk('" + b64.substring(i, e) + "')"); i = e }
                        js("window.__fileEnd(" + JSONObject.quote(req.first) + ")")
                    }
                } catch (e: Exception) { fileDone(req.first, false, e.message ?: "read error") }
            }
        }

    private fun fileDone(id: String, ok: Boolean, msg: String) {
        runOnUiThread { js("window.__fileDone(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(msg) + ")") }
    }

    private fun writeBytes(id: String, uri: Uri, b64: String) {
        thread {
            try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val os = try { contentResolver.openOutputStream(uri, "wt") } catch (_: Exception) { contentResolver.openOutputStream(uri, "w") }
                (os ?: throw IllegalStateException("no stream")).use { it.write(bytes) }
                fileDone(id, true, uri.toString())
            } catch (e: Exception) { fileDone(id, false, e.message ?: "write error") }
        }
    }

    private fun writeUri(id: String, uri: Uri, text: String, result: String) {
        thread {
            try {
                val os = try { contentResolver.openOutputStream(uri, "wt") } catch (_: Exception) { contentResolver.openOutputStream(uri, "w") }
                (os ?: throw IllegalStateException("no stream")).use { it.write(text.toByteArray(Charsets.UTF_8)) }
                fileDone(id, true, result)
            } catch (e: Exception) { fileDone(id, false, e.message ?: "write error") }
        }
    }

    private val chooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val uri = res.data?.data
            fileCallback?.onReceiveValue(
                if (res.resultCode == Activity.RESULT_OK && uri != null) arrayOf(uri) else null
            )
            fileCallback = null
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        hideSystemBars()

        web = WebView(this)
        web.setBackgroundColor(0xFF111214.toInt())
        setContentView(web)
        // Edge-to-edge disables adjustResize: shrink the page by the keyboard height ourselves.
        val root = findViewById<android.view.View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            v.setPadding(0, 0, 0, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
            insets
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            textZoom = 100
            mediaPlaybackRequiresUserGesture = true
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest
            ): WebResourceResponse? = loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == "appassets.androidplatform.net") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageReady = true
                pendingUri?.let { pendingUri = null; sendPdf(it) }
                pendingJs?.let { pendingJs = null; web.postDelayed({ js(it) }, 600) }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                w: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/pdf")
                return try { chooserLauncher.launch(i); true } catch (e: Exception) { fileCallback = null; false }
            }
        }

        web.addJavascriptInterface(Bridge(), "Android")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.appBack && window.appBack()) ? 'y' : 'n'") { r ->
                    if (r == null || !r.contains("y")) finish()
                }
            }
        })

        handleIncoming(intent)
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        stopVoice()
        try { chromecast.stopScan(); chromecast.disconnect() } catch (_: Exception) { }
        stopCast()
        cast.shutdown()
        super.onDestroy()
    }

    /** Full-screen stage view on a wireless (Miracast) or HDMI display. */
    private inner class StagePresentation(ctx: Context, display: Display) : Presentation(ctx, display) {
        private var view: WebView? = null

        @SuppressLint("SetJavaScriptEnabled")
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val wv = WebView(context)
            wv.setBackgroundColor(Color.BLACK)
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            wv.settings.textZoom = 100
            wv.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
            wv.clearCache(true)
            wv.webViewClient = WebViewClient()
            setContentView(wv)
            wv.loadUrl("http://127.0.0.1:${cast.port}/?v=" + System.currentTimeMillis())
            view = wv
        }

        override fun onStop() {
            view?.destroy()
            view = null
            super.onStop()
        }
    }

    private fun stageDisplay(): Display? =
        displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull()

    private fun refreshStage() {
        runOnUiThread {
            if (!casting) return@runOnUiThread
            val d = stageDisplay()
            if (d == null) {
                if (stage != null) {
                    try { stage?.dismiss() } catch (_: Exception) { }
                    stage = null
                    js("window.__castDisplay && window.__castDisplay(null)")
                }
                return@runOnUiThread
            }
            if (stage?.display?.displayId == d.displayId) return@runOnUiThread
            try { stage?.dismiss() } catch (_: Exception) { }
            val p = StagePresentation(this, d)
            try {
                p.show()
                stage = p
                js("window.__castDisplay && window.__castDisplay(" + JSONObject.quote(d.name ?: "מסך חיצוני") + ")")
            } catch (e: Exception) {
                stage = null
            }
        }
    }

    private fun castInfoJson(): String {
        val o = JSONObject()
        o.put("port", cast.port)
        o.put("ips", org.json.JSONArray(CastServer.localIps()))
        o.put("display", stage?.display?.name ?: JSONObject.NULL)
        return o.toString()
    }

    private fun startCast(): String {
        if (!casting) {
            if (cast.start() == 0) return "{}"
            casting = true
            try { displayManager.registerDisplayListener(displayListener, null) } catch (_: Exception) { }
        }
        refreshStage()
        return castInfoJson()
    }

    private fun stopCast() {
        try { chromecast.disconnect() } catch (_: Exception) { }
        if (!casting) return
        casting = false
        try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Exception) { }
        try { stage?.dismiss() } catch (_: Exception) { }
        stage = null
        cast.stop()
    }

    override fun onPause() {
        super.onPause()
        if (recognizer != null) { stopVoice(); voiceJs("end", "") }
        web.evaluateJavascript("typeof persist==='function' && persist()", null)
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** PDF opened or shared into the app (VIEW / SEND). */
    private fun handleIncoming(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra("openAdmin", false)) {
            intent.removeExtra("openAdmin")
            val code = "window.__openAdmin&&window.__openAdmin()"
            if (pageReady) js(code) else pendingJs = code
            return
        }
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> streamUri(intent)
            else -> null
        }
        if (uri == null) return
        if (uri.host == "fbauth" && (uri.scheme == "stagepromt" || uri.scheme == "stagepromtm")) {
            val code = "window.__fbAuth&&window.__fbAuth(" + JSONObject.quote(uri.toString()) + ")"
            if (pageReady) js(code) else pendingJs = code
            return
        }
        if (pageReady) sendPdf(uri) else pendingUri = uri
    }

    @Suppress("DEPRECATION")
    private fun streamUri(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri

    /** Bluetooth page-turner pedals that send media keys: forward them to the page. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val name = when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> "MediaTrackNext"
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "MediaTrackPrevious"
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> "MediaPlayPause"
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "MediaFastForward"
            KeyEvent.KEYCODE_MEDIA_REWIND -> "MediaRewind"
            else -> null
        }
        if (event.keyCode == KeyEvent.KEYCODE_SEARCH || event.keyCode == KeyEvent.KEYCODE_VOICE_ASSIST) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) js("window.__voiceKey&&window.__voiceKey()")
            return true
        }
        if (name != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) js("window.__hwKey&&window.__hwKey('$name')")
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun js(code: String) {
        if (::web.isInitialized) web.evaluateJavascript(code, null)
    }

    private fun launchPicker(source: String) {
        val pkg = when (source) {
            "drive" -> "com.google.android.apps.docs"
            "dropbox" -> "com.dropbox.android"
            else -> null
        }
        if (pkg != null) {
            val direct = Intent(Intent.ACTION_GET_CONTENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/pdf")
                .setPackage(pkg)
            try {
                pickLauncher.launch(direct)
                return
            } catch (e: ActivityNotFoundException) {
                val name = if (source == "drive") "Google Drive" else "Dropbox"
                Toast.makeText(this, "בחר $name מהתפריט של בוחר הקבצים", Toast.LENGTH_LONG).show()
            } catch (e: Exception) { /* fall through to system picker */ }
        }
        val doc = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/pdf")
        try {
            pickLauncher.launch(doc)
        } catch (e: Exception) {
            js("window.__pdfError(" + JSONObject.quote("לא נמצא בוחר קבצים במכשיר") + ")")
        }
    }

    private fun sendPdf(uri: Uri) {
        thread {
            try {
                var name = "file.pdf"
                try {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0)?.let { name = it }
                    }
                } catch (_: Exception) {}
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("empty")
                if (bytes.size > 80 * 1024 * 1024) {
                    runOnUiThread { js("window.__pdfError(" + JSONObject.quote("הקובץ גדול מדי") + ")") }
                    return@thread
                }
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                runOnUiThread {
                    js("window.__pdfBegin(" + JSONObject.quote(name) + ")")
                    val step = 400_000
                    var i = 0
                    while (i < b64.length) {
                        val e = minOf(i + step, b64.length)
                        js("window.__pdfChunk('" + b64.substring(i, e) + "')")
                        i = e
                    }
                    js("window.__pdfEnd()")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    js("window.__pdfError(" + JSONObject.quote("לא ניתן לקרוא את הקובץ") + ")")
                }
            }
        }
    }

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

    /** Fetch a web page natively (no CORS) and hand the HTML back to the page. */
    private fun fetchPage(id: String, url: String, binary: Boolean = false, body: String? = null) {
        try {
            var u = URL(url)
            var conn: HttpURLConnection
            var hops = 0
            while (true) {
                conn = u.openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 12000
                conn.readTimeout = if (binary) 45000 else 15000
                conn.setRequestProperty("User-Agent", userAgent)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                conn.setRequestProperty("Accept-Language", "he-IL,he;q=0.9,en;q=0.8")
                if (body != null) {
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8")
                    conn.setRequestProperty("Accept", "application/json, text/plain, */*")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                if (code in 300..399 && hops < 8) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc == null) throw IllegalStateException("redirect")
                    u = URL(u, loc)
                    hops++
                    continue
                }
                break
            }
            val code = conn.responseCode
            if (code >= 400) throw IllegalStateException("HTTP $code")
            var bytes = conn.inputStream.use { it.readBytes() }
            if (!binary && bytes.size > 4 * 1024 * 1024) bytes = bytes.copyOf(4 * 1024 * 1024)
            val ctype = conn.contentType ?: "application/octet-stream"
            val text = if (binary) "data:" + ctype.substringBefore(';').trim() + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                else String(bytes, charsetOf(conn.contentType, bytes))
            conn.disconnect()
            val finalUrl = u.toString()
            runOnUiThread {
                js("window.__httpDone(" + JSONObject.quote(id) + ",true," + JSONObject.quote(text) + "," + JSONObject.quote(finalUrl) + ")")
            }
        } catch (e: Exception) {
            val msg = e.message ?: "error"
            runOnUiThread {
                js("window.__httpDone(" + JSONObject.quote(id) + ",false," + JSONObject.quote(msg) + ",'')")
            }
        }
    }

    private fun charsetOf(contentType: String?, bytes: ByteArray): Charset {
        val rx = Regex("charset=[\"']?([\\w-]+)", RegexOption.IGNORE_CASE)
        val name = contentType?.let { rx.find(it)?.groupValues?.get(1) }
            ?: rx.find(String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1))?.groupValues?.get(1)
        return try { if (name != null) Charset.forName(name) else Charsets.UTF_8 } catch (_: Exception) { Charsets.UTF_8 }
    }

    inner class Bridge {
        @JavascriptInterface
        fun isTv(): Boolean = this@MainActivity.isTv

        @JavascriptInterface
        fun voiceSearch(lang: String) {
            runOnUiThread { startVoice(if (lang.isBlank()) "he-IL" else lang) }
        }

        @JavascriptInterface
        fun voiceStop() {
            runOnUiThread { stopVoice() }
        }

        @JavascriptInterface
        fun pickPdf(source: String) {
            runOnUiThread { launchPicker(source) }
        }

        @JavascriptInterface
        fun showKeyboard() {
            runOnUiThread {
                web.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT)
                web.postDelayed({ imm.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT) }, 150)
            }
        }

        @JavascriptInterface
        fun adminWatch(refresh: String) {
            runOnUiThread {
                if (refresh.isNotEmpty() && Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 77)
            }
            try { SubmissionWorker.schedule(applicationContext, refresh) } catch (_: Exception) { }
        }

        @JavascriptInterface
        fun appInfo(): String {
            val code = try {
                val pi = packageManager.getPackageInfo(packageName, 0)
                if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
            } catch (_: Exception) { 0 }
            return JSONObject().put("code", code).put("pkg", packageName).put("phone", packageName.endsWith(".mobile")).toString()
        }

        @JavascriptInterface
        fun installUpdate(url: String) {
            thread {
                try {
                    val dir = java.io.File(cacheDir, "updates"); dir.mkdirs()
                    dir.listFiles()?.forEach { it.delete() }
                    val out = java.io.File(dir, "update.apk")
                    var u = URL(url); var conn: HttpURLConnection
                    var hops = 0
                    while (true) {
                        conn = u.openConnection() as HttpURLConnection
                        conn.instanceFollowRedirects = false
                        conn.connectTimeout = 20000; conn.readTimeout = 60000
                        conn.setRequestProperty("User-Agent", "StagePromt/1.0 (Android)")
                        val c = conn.responseCode
                        if (c in 300..399 && hops < 6) { u = URL(u, conn.getHeaderField("Location")); conn.disconnect(); hops++; continue }
                        if (c >= 400) throw IllegalStateException("HTTP $c")
                        break
                    }
                    val total = conn.contentLengthLong
                    var done = 0L; var last = -1
                    conn.inputStream.use { inp -> out.outputStream().use { o ->
                        val buf = ByteArray(65536)
                        while (true) { val n = inp.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            if (pct != last) { last = pct; runOnUiThread { js("window.__updProg&&window.__updProg($pct)") } } }
                    } }
                    conn.disconnect()
                    runOnUiThread {
                        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                            js("window.__updProg&&window.__updProg(-2)")
                            try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) } catch (_: Exception) { }
                            pendingInstall = out
                        } else startInstall(out)
                    }
                } catch (e: Exception) {
                    val msg = e.message ?: "error"
                    runOnUiThread { js("window.__updErr&&window.__updErr(" + JSONObject.quote(msg) + ")") }
                }
            }
        }

        @JavascriptInterface
        fun keepAwake(on: Boolean) {
            runOnUiThread {
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        @JavascriptInterface
        fun httpGetData(id: String, url: String) {
            thread { fetchPage(id, url, true) }
        }

        @JavascriptInterface
        fun aiReq(id: String, method: String, url: String, body: String, headers: String, binary: String) {
            thread {
                try {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 15000
                    conn.readTimeout = 120000
                    conn.instanceFollowRedirects = true
                    conn.requestMethod = method
                    conn.setRequestProperty("User-Agent", "StagePromt/1.0 (Android)")
                    try { val h = JSONObject(if (headers.isEmpty()) "{}" else headers); for (k in h.keys()) conn.setRequestProperty(k, h.getString(k)) } catch (_: Exception) { }
                    if (method == "POST") {
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    }
                    val code = conn.responseCode
                    val ctype = conn.contentType ?: ""
                    val stream = if (code >= 400) conn.errorStream else conn.inputStream
                    val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
                    conn.disconnect()
                    if (code >= 400) throw IllegalStateException("HTTP " + code + ": " + String(bytes, Charsets.UTF_8).take(300))
                    val text = if (binary == "1" && ctype.startsWith("image/")) "data:" + ctype.substringBefore(';').trim() + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
                        else String(bytes, Charsets.UTF_8)
                    runOnUiThread { js("window.__httpDone(" + JSONObject.quote(id) + ",true," + JSONObject.quote(text) + ",'')") }
                } catch (e: Exception) {
                    val msg = e.message ?: "error"
                    runOnUiThread { js("window.__httpDone(" + JSONObject.quote(id) + ",false," + JSONObject.quote(msg) + ",'')") }
                }
            }
        }

        @JavascriptInterface
        fun aiPost(id: String, url: String, body: String) {
            thread {
                try {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 15000
                    conn.readTimeout = 140000
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val stream = if (code >= 400) conn.errorStream else conn.inputStream
                    val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: "{\"error\":{\"code\":$code,\"message\":\"HTTP $code\"}}"
                    conn.disconnect()
                    runOnUiThread { js("window.__httpDone(" + JSONObject.quote(id) + ",true," + JSONObject.quote(text) + ",'')") }
                } catch (e: Exception) {
                    val msg = e.message ?: "error"
                    runOnUiThread { js("window.__httpDone(" + JSONObject.quote(id) + ",false," + JSONObject.quote(msg) + ",'')") }
                }
            }
        }

        @JavascriptInterface
        fun httpPost(id: String, url: String, body: String) {
            thread { fetchPage(id, url, false, body) }
        }

        @JavascriptInterface
        fun httpGet(id: String, url: String) {
            thread { fetchPage(id, url) }
        }

        @JavascriptInterface
        fun authScheme(): String = if (packageName.endsWith(".mobile")) "stagepromtm" else "stagepromt"

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun castStart(): String {
            val r = arrayOf("{}")
            val latch = java.util.concurrent.CountDownLatch(1)
            runOnUiThread { try { r[0] = startCast() } finally { latch.countDown() } }
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
            return r[0]
        }

        @JavascriptInterface
        fun castInfo(): String = castInfoJson()

        @JavascriptInterface
        fun saveFile(id: String, name: String, text: String) {
            runOnUiThread {
                fileReq = Triple(id, "save", text)
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/json").putExtra(Intent.EXTRA_TITLE, name)
                try { saveLauncher.launch(i) } catch (e: Exception) { fileReq = null; fileDone(id, false, "no picker") }
            }
        }

        @JavascriptInterface
        fun saveBinary(id: String, name: String, payload: String) {
            runOnUiThread {
                val mime = payload.substringBefore('|')
                fileReq = Triple(id, "savebin", payload.substringAfter('|'))
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mime).putExtra(Intent.EXTRA_TITLE, name)
                try { saveLauncher.launch(i) } catch (e: Exception) { fileReq = null; fileDone(id, false, "no picker") }
            }
        }

        @JavascriptInterface
        fun writeFile(id: String, uri: String, text: String) {
            writeUri(id, Uri.parse(uri), text, uri)
        }

        @JavascriptInterface
        fun pickImage(id: String, source: String, b: String) {
            runOnUiThread {
                fileReq = Triple(id, "open", "")
                val drive = source == "drive"
                val i = if (drive) Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*").setPackage("com.google.android.apps.docs")
                    else Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
                try { openLauncher.launch(i) } catch (e: Exception) {
                    if (drive) {
                        Toast.makeText(this@MainActivity, "בחר Google Drive מהתפריט של בוחר הקבצים", Toast.LENGTH_LONG).show()
                        try { openLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")) } catch (e2: Exception) { fileReq = null; fileDone(id, false, "no picker") }
                    } else { fileReq = null; fileDone(id, false, "no picker") }
                }
            }
        }

        @JavascriptInterface
        fun openFile(id: String, a: String, b: String) {
            runOnUiThread {
                fileReq = Triple(id, "open", "")
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "application/octet-stream", "text/plain", "*/*"))
                try { openLauncher.launch(i) } catch (e: Exception) { fileReq = null; fileDone(id, false, "no picker") }
            }
        }

        @JavascriptInterface
        fun scanQr(id: String, a: String, b: String) {
            runOnUiThread {
                try {
                    val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
                    GmsBarcodeScanning.getClient(this@MainActivity, opts).startScan()
                        .addOnSuccessListener { code -> fileDone(id, true, code.rawValue ?: "") }
                        .addOnCanceledListener { fileDone(id, false, "cancel") }
                        .addOnFailureListener { e -> fileDone(id, false, e.message ?: "scan error") }
                } catch (e: Exception) { fileDone(id, false, e.message ?: "scan error") }
            }
        }

        @JavascriptInterface
        fun shareStart(json: String): String {
            if (cast.start() == 0) return "{}"
            val token = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 10)
            cast.shares.clear()
            cast.shares[token] = json
            val ip = CastServer.localIps().firstOrNull() ?: return "{}"
            return JSONObject().put("url", "http://$ip:${cast.port}/share/$token").toString()
        }

        @JavascriptInterface
        fun shareStop() {
            cast.shares.clear()
            if (!casting) cast.stop()
        }

        @JavascriptInterface
        fun castStop() {
            runOnUiThread { stopCast() }
        }

        @JavascriptInterface
        fun ccScan() {
            runOnUiThread { chromecast.scan() }
        }

        @JavascriptInterface
        fun ccCast(id: String) {
            runOnUiThread {
                val d = ccDevices[id] ?: return@runOnUiThread
                startCast()
                val ips = CastServer.localIps()
                val prefix = d.host.substringBeforeLast('.') + "."
                val ip = ips.firstOrNull { it.startsWith(prefix) } ?: ips.firstOrNull()
                if (ip == null) {
                    js("window.__ccStatus(" + JSONObject.quote(id) + ",'error'," + JSONObject.quote("הטאבלט לא מחובר לרשת Wi-Fi") + ")")
                    return@runOnUiThread
                }
                chromecast.cast(d, "http://$ip:${cast.port}/?v=" + System.currentTimeMillis())
            }
        }

        @JavascriptInterface
        fun ccStop() {
            runOnUiThread { chromecast.disconnect() }
        }

        @JavascriptInterface
        fun castImg(key: String, b64: String) {
            try { if (cast.imgs.size > 60) cast.imgs.clear(); cast.imgs[key] = Base64.decode(b64, Base64.DEFAULT) } catch (_: Exception) { }
        }

        @JavascriptInterface
        fun castBg(id: String, b64: String) {
            try { cast.bg = Pair(id, Base64.decode(b64, Base64.DEFAULT)) } catch (_: Exception) { }
        }

        @JavascriptInterface
        fun castState(json: String) {
            if (casting) cast.push(json)
        }

        @JavascriptInterface
        fun toast(msg: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
        }
    }
}
