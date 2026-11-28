package com.readaloud.app

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Read Aloud: the web reader (assets/www/index.html) runs inside a WebView.
 * Android's WebView has no built-in speech, so speech goes through [SpeechBridge]
 * to Android's own text-to-speech engine.
 */
class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {

    private lateinit var web: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsFailed = false
    private var pendingSpeak: (() -> Unit)? = null
    private var voiceList: List<Voice> = emptyList()

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var sharedUri: Uri? = null
    private var pageLoaded = false
    private var pendingOpen: Uri? = null

    private val main = Handler(Looper.getMainLooper())
    private val releaseScreen = Runnable { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

    private val pickPdfs = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        fileCallback?.onReceiveValue(uris.toTypedArray())
        fileCallback = null
    }

    private val loader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/shared/") { _ ->
                val uri = sharedUri ?: return@addPathHandler null
                try {
                    WebResourceResponse("application/pdf", null, contentResolver.openInputStream(uri))
                } catch (e: Exception) {
                    null
                }
            }
            .build()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }

        web = WebView(this)
        web.setBackgroundColor(getColor(R.color.page_bg))
        // A WebView ignores its own padding, so the space for the status bar and
        // navigation bar goes on a plain container around it.
        val root = FrameLayout(this)
        root.setBackgroundColor(getColor(R.color.page_bg))
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            textZoom = 100
        }
        web.addJavascriptInterface(SpeechBridge(), "AndroidTTS")

        web.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == "appassets.androidplatform.net") return false
                try { startActivity(Intent(Intent.ACTION_VIEW, url)) } catch (_: Exception) {}
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                pageLoaded = true
                pendingOpen?.let { pendingOpen = null; openInPage(it) }
                if (ttsReady) js("window.__ttsVoicesChanged && window.__ttsVoicesChanged()")
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(emptyArray())
                fileCallback = callback
                return try {
                    pickPdfs.launch(arrayOf("application/pdf"))
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.__back && window.__back()) ? 1 : 0") { handled ->
                    if (handled != "1") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        tts = TextToSpeech(this, this)
        handleIntent(intent)
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val uri: Uri = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND ->
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            else -> null
        } ?: return
        if (pageLoaded) openInPage(uri) else pendingOpen = uri
    }

    private fun openInPage(uri: Uri) {
        sharedUri = uri
        var name = "Document"
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { name = it }
            }
        } catch (_: Exception) {
            uri.lastPathSegment?.let { name = it }
        }
        if (!name.lowercase(Locale.ROOT).endsWith(".pdf")) name += ".pdf"
        val url = "https://appassets.androidplatform.net/shared/" + System.currentTimeMillis()
        js("window.__openShared && window.__openShared(${JSONObject.quote(name)}, ${JSONObject.quote(url)})")
    }

    // ---------- Text to speech ----------

    override fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            ttsFailed = true
            pendingSpeak = null
            return
        }
        ttsReady = true
        voiceList = try {
            engine.voices.orEmpty()
                .filter { !it.isNetworkConnectionRequired && !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                .sortedWith(compareBy({ it.locale.toLanguageTag() }, { it.name }))
        } catch (_: Exception) {
            emptyList()
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = event("end", id)
            @Deprecated("Deprecated in Java")
            override fun onError(id: String) = event("error", id)
            override fun onError(id: String, errorCode: Int) = event("error", id)
            override fun onStop(id: String, interrupted: Boolean) {}
            override fun onRangeStart(id: String, start: Int, end: Int, frame: Int) =
                event("boundary", id, start, end - start)
        })
        pendingSpeak?.invoke()
        pendingSpeak = null
        if (pageLoaded) js("window.__ttsVoicesChanged && window.__ttsVoicesChanged()")
    }

    private fun event(type: String, id: String, a: Int = 0, b: Int = 0) {
        js("window.__ttsEvent && window.__ttsEvent('$type', ${JSONObject.quote(id)}, $a, $b)")
    }

    private fun js(code: String) {
        main.post { if (::web.isInitialized) web.evaluateJavascript(code, null) }
    }

    private fun voiceLabel(v: Voice, index: Int): String {
        val quality = if (v.quality >= Voice.QUALITY_HIGH) ", high quality" else ""
        return "${v.locale.displayLanguage} ${index + 1}$quality"
    }

    inner class SpeechBridge {
        @JavascriptInterface
        fun openUrl(url: String) {
            main.post {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun voices(): String {
            val arr = JSONArray()
            val counts = HashMap<String, Int>()
            for (v in voiceList) {
                val key = v.locale.toLanguageTag()
                val i = counts.getOrDefault(key, 0)
                counts[key] = i + 1
                arr.put(JSONObject().put("id", v.name).put("label", voiceLabel(v, i)).put("lang", key))
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun speak(id: String, text: String, rate: Double, voiceId: String) {
            main.post {
                main.removeCallbacks(releaseScreen)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            val action = action@{
                val engine = tts ?: return@action
                engine.setSpeechRate(rate.toFloat())
                val chosen = voiceList.firstOrNull { it.name == voiceId }
                try {
                    if (chosen != null) engine.voice = chosen
                    else engine.defaultVoice?.let { engine.voice = it }
                } catch (_: Exception) {}
                val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
                if (result != TextToSpeech.SUCCESS) event("error", id)
            }
            when {
                ttsFailed -> event("error", id)
                ttsReady -> main.post { action() }
                else -> pendingSpeak = { main.post { action() } }
            }
        }

        @JavascriptInterface
        fun stop() {
            pendingSpeak = null
            main.post {
                tts?.stop()
                main.removeCallbacks(releaseScreen)
                main.postDelayed(releaseScreen, 2000)
            }
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        web.destroy()
        super.onDestroy()
    }
}
