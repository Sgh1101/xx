package com.xvd.downloader

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.util.Size
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.ImageButton
import androidx.appcompat.widget.SwitchCompat
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        /** 이보다 오래된 WebView 는 업데이트 안내 */
        private const val MIN_WEBVIEW = 120
    }

    private lateinit var pageLink: View
    private lateinit var pageWeb: View
    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar
    private lateinit var input: EditText
    private lateinit var btnFetch: TextView
    private lateinit var status: TextView
    private lateinit var results: LinearLayout
    private lateinit var hint: View
    private lateinit var pageHistory: View
    private lateinit var pageSettings: View
    private lateinit var btnWifi: TextView
    private lateinit var historyList: LinearLayout
    private lateinit var tabBar: View
    private lateinit var loginHint: View
    private var barToggledAt = 0L
    private var scrollAcc = 0
    private var fullView: View? = null
    private var fullCallback: WebChromeClient.CustomViewCallback? = null

    private val io = Executors.newCachedThreadPool()
    private val ui = Handler(Looper.getMainLooper())
    private var tab = 0
    private var webLoaded = false
    private var busy = false
    private var renderedSig = ""
    private var xvdScript = ""
    private var useDocStart = false
    private var scriptHandler: ScriptHandler? = null
    private val thumbIo = Executors.newFixedThreadPool(2)
    private val thumbs = LruCache<String, Bitmap>(100)
    private val historyListener: () -> Unit = {
        updateBadge()
        if (tab == 2) renderHistory(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        pageLink = findViewById(R.id.pageLink)
        pageWeb = findViewById(R.id.pageWeb)
        webView = findViewById(R.id.webView)
        progress = findViewById(R.id.progress)
        input = findViewById(R.id.input)
        btnFetch = findViewById(R.id.btnFetch)
        status = findViewById(R.id.status)
        results = findViewById(R.id.results)
        hint = findViewById(R.id.hint)
        pageHistory = findViewById(R.id.pageHistory)
        pageSettings = findViewById(R.id.pageSettings)
        btnWifi = findViewById(R.id.btnWifi)
        historyList = findViewById(R.id.historyList)
        tabBar = findViewById(R.id.tabBar)
        loginHint = findViewById(R.id.loginHint)

        Downloads.init(this)
        Pairs.schedule(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        if (Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }

        findViewById<View>(R.id.tabLink).setOnClickListener { selectTab(0) }
        findViewById<View>(R.id.tabWeb).setOnClickListener {
            // X 탭에서 한 번 더 누르면 맨 위로
            if (tab == 1) webView.evaluateJavascript("window.scrollTo({top:0,behavior:'smooth'})", null) else selectTab(1)
        }
        findViewById<View>(R.id.tabHistory).setOnClickListener { selectTab(2) }
        findViewById<View>(R.id.tabSettings).setOnClickListener { selectTab(3) }
        btnWifi.setOnClickListener { setWifiOnly(!Settings.wifiOnly(this)) }
        findViewById<View>(R.id.btnShare).setOnClickListener { openShare(null) }
        findViewById<View>(R.id.btnPauseAll).setOnClickListener { Downloads.pauseAll() }
        findViewById<View>(R.id.btnResumeAll).setOnClickListener { Downloads.resumeAll() }
        findViewById<View>(R.id.btnCancelAll).setOnClickListener {
            confirm("받는 중인 파일을 모두 중지할까요?", "모두 중지") { Downloads.cancelAll() }
        }
        findViewById<View>(R.id.btnClearHistory).setOnClickListener {
            confirm("끝난 항목을 목록에서 지울까요?\n받은 파일은 그대로 남아요.", "비우기") { Downloads.clearFinished() }
        }
        findViewById<View>(R.id.btnPaste).setOnClickListener {
            if (input.text.isBlank()) pasteFromClipboard() else input.setText("")
        }
        btnFetch.setOnClickListener { if (input.text.isBlank()) pasteFromClipboard() else fetch() }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateInputButtons()
        })
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) { fetch(); true } else false
        }

        val prefs = getSharedPreferences("xvd", Context.MODE_PRIVATE)
        loginHint.visibility = if (prefs.getBoolean("hint_closed", false) || isLoggedIn()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.loginHintClose).setOnClickListener {
            loginHint.visibility = View.GONE
            prefs.edit().putBoolean("hint_closed", true).apply()
        }

        setupWebView()
        checkWebViewVersion()
        setupSettings()
        selectTab(0)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    fullView != null -> exitFullscreen()
                    tab == 1 && webView.canGoBack() -> webView.goBack()
                    tab != 0 -> selectTab(0)
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })

        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        Downloads.addListener(historyListener)
        Downloads.resumeFromBackground()
        updateBadge()
        if (tab == 2) renderHistory(true)
    }

    override fun onStop() {
        Downloads.removeListener(historyListener)
        if (!Settings.background(this)) Downloads.pauseForBackground()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** X 앱 공유 메뉴로 들어온 링크를 자동으로 처리 */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        selectTab(0)
        input.setText(text)
        fetch()
    }

    // ---------------- 탭 ----------------

    private fun selectTab(t: Int) {
        tab = t
        showTabBar(true)
        pageLink.visibility = if (t == 0) View.VISIBLE else View.GONE
        pageWeb.visibility = if (t == 1) View.VISIBLE else View.GONE
        pageHistory.visibility = if (t == 2) View.VISIBLE else View.GONE
        pageSettings.visibility = if (t == 3) View.VISIBLE else View.GONE
        styleTab(R.id.tabLink, R.id.tabLinkIcon, R.id.tabLinkText, t == 0)
        styleTab(R.id.tabWeb, R.id.tabWebIcon, R.id.tabWebText, t == 1)
        styleTab(R.id.tabHistory, R.id.tabHistoryIcon, R.id.tabHistoryText, t == 2)
        styleTab(R.id.tabSettings, R.id.tabSettingsIcon, R.id.tabSettingsText, t == 3)
        if (t == 1 && !webLoaded) {
            webLoaded = true
            webView.loadUrl("https://x.com/")
        }
        if (t == 2) renderHistory(true)
    }

    private fun styleTab(tabId: Int, iconId: Int, textId: Int, selected: Boolean) {
        val color = ContextCompat.getColor(this, if (selected) R.color.accent else R.color.muted)
        findViewById<View>(tabId).isSelected = selected
        findViewById<ImageView>(iconId).setColorFilter(color)
        findViewById<TextView>(textId).setTextColor(color)
    }

    /** X 화면을 넓게 쓰도록 하단바를 숨기거나 보이기 */
    private fun showTabBar(show: Boolean) {
        scrollAcc = 0
        val v = if (show) View.VISIBLE else View.GONE
        if (tabBar.visibility == v) return
        tabBar.visibility = v
        barToggledAt = SystemClock.uptimeMillis()
    }

    private fun onWebScroll(y: Int, oldY: Int) {
        if (tab != 1) return
        // 하단바가 바뀌며 생긴 스크롤 위치 변화로 다시 깜빡이지 않도록 잠깐 무시
        if (SystemClock.uptimeMillis() - barToggledAt < 400) { scrollAcc = 0; return }
        val dy = y - oldY
        if ((dy > 0) != (scrollAcc > 0)) scrollAcc = 0
        scrollAcc += dy
        when {
            y < dp(8) || scrollAcc < -dp(24) -> showTabBar(true)
            scrollAcc > dp(24) -> showTabBar(false)
        }
    }

    /** 영상·사진 크게 보기에서는 하단바를 숨기고, 다른 화면으로 가면 다시 보임 */
    private fun onWebUrlChanged(url: String?) {
        if (tab == 1) showTabBar(!Regex("/status/\\d+/(video|photo)/").containsMatchIn(url.orEmpty()))
    }

    // ---------------- 영상 전체화면 ----------------

    private fun enterFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullView != null) { callback.onCustomViewHidden(); return }
        fullView = view
        fullCallback = callback
        view.setBackgroundColor(Color.BLACK)
        (window.decorView as ViewGroup).addView(
            view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun exitFullscreen() {
        val view = fullView ?: return
        val callback = fullCallback
        fullView = null
        fullCallback = null
        (window.decorView as ViewGroup).removeView(view)
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        callback?.onCustomViewHidden()
    }

    // ---------------- 링크로 받기 ----------------

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) {
            toast("클립보드가 비어 있어요")
        } else {
            input.setText(text)
            fetch()
        }
    }

    /** 입력칸이 비었으면 붙여넣기, 글자가 있으면 지우기 버튼으로 */
    private fun updateInputButtons() {
        val empty = input.text.isBlank()
        findViewById<ImageButton>(R.id.btnPaste).apply {
            setImageResource(if (empty) R.drawable.ic_paste else R.drawable.ic_close)
            contentDescription = if (empty) "붙여넣기" else "지우기"
        }
        btnFetch.text = when {
            busy -> "불러오는 중…"
            empty -> "붙여넣고 가져오기"
            else -> "가져오기"
        }
        btnFetch.alpha = if (busy) 0.6f else 1f
    }

    private fun setStatus(msg: String?, error: Boolean = false) {
        status.visibility = if (msg == null) View.GONE else View.VISIBLE
        status.text = msg
        status.setTextColor(ContextCompat.getColor(this, if (error) R.color.danger else R.color.muted))
    }

    private fun fetch() {
        if (busy) return
        val raw = input.text.toString().trim()
        val id = TweetFetcher.parseId(raw)
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
        if (id == null) {
            setStatus("올바른 X 트윗 링크가 아니에요.", error = true)
            return
        }
        busy = true
        updateInputButtons()
        setStatus(null)
        results.removeAllViews()
        io.execute {
            val outcome = runCatching { TweetFetcher.fetch(id) }
            ui.post {
                busy = false
                updateInputButtons()
                outcome.onSuccess { render(it) }
                    .onFailure { setStatus(it.message ?: "가져오기에 실패했어요.", error = true) }
            }
        }
    }

    private fun render(tweet: TweetFetcher.Tweet) {
        hint.visibility = View.GONE
        results.removeAllViews()
        if (Settings.autoStart(this)) autoDownload(tweet)
        if (tweet.medias.size > 1) {
            results.addView(downloadButton("모두 받기 (${tweet.medias.size}개)", true) { autoDownload(tweet) })
        }
        tweet.medias.forEachIndexed { idx, media ->
            val card = LayoutInflater.from(this).inflate(R.layout.item_video, results, false)
            card.findViewById<TextView>(R.id.title).text = tweet.text.ifBlank { "@${tweet.user}" }
            card.findViewById<TextView>(R.id.sub).text =
                "@${tweet.user}" + when { media.photo -> " · 사진"; media.gif -> " · GIF"; else -> " · 영상" }
            val thumb = card.findViewById<ImageView>(R.id.thumb)
            media.thumb?.let { loadImage(it, thumb) }

            val box = card.findViewById<LinearLayout>(R.id.qualities)
            val best = Settings.pick(this, media.variants)
            media.variants.forEach { v ->
                val label = if (media.photo) "원본 사진" else (if (v.height > 0) "${v.height}p" else "원본") +
                    if (v.bitrate > 0) "  ·  %.1f Mbps".format(v.bitrate / 1_000_000.0) else ""
                // 설정한 화질에 맞는 것을 눈에 띄게
                val b = downloadButton(label, tweet.medias.size == 1 && v == best) {
                    val suffix = if (tweet.medias.size > 1) "_${idx + 1}" else ""
                    download(v.url, "${tweet.user}_${tweet.id}$suffix.${TweetFetcher.ext(v.url, media.photo)}")
                }
                box.addView(b)
            }
            results.addView(card)
        }
    }

    private fun downloadButton(label: String, primary: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = "↓  $label"
        setTextColor(if (primary) Color.WHITE else ContextCompat.getColor(context, R.color.accent))
        textSize = 15f
        if (primary) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), 0, dp(16), 0)
        setBackgroundResource(if (primary) R.drawable.bg_button_primary else R.drawable.bg_button_quality)
        foreground = ContextCompat.getDrawable(context, R.drawable.fg_ripple)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    /** 설정의 화질 규칙대로 미디어마다 하나씩 골라 바로 받기 (사진은 원본) */
    private fun autoDownload(tweet: TweetFetcher.Tweet) {
        var added = 0
        tweet.medias.forEachIndexed { idx, media ->
            val v = Settings.pick(this, media.variants) ?: return@forEachIndexed
            val suffix = if (tweet.medias.size > 1) "_${idx + 1}" else ""
            if (Downloads.enqueue(this, v.url, "${tweet.user}_${tweet.id}$suffix.${TweetFetcher.ext(v.url, media.photo)}")) added++
        }
        toast(if (added > 0) "${added}개를 기록 탭에 추가했어요" else "이미 받았거나 받는 중이에요")
    }

    private fun loadImage(url: String, target: ImageView) {
        io.execute {
            val bmp: Bitmap? = runCatching {
                URL(url).openStream().use { BitmapFactory.decodeStream(it) }
            }.getOrNull()
            if (bmp != null) ui.post { target.setImageBitmap(bmp) }
        }
    }

    // ---------------- 다운로드 ----------------

    private fun download(url: String, filename: String): Boolean {
        val added = Downloads.enqueue(this, url, filename)
        toast(if (added) "기록 탭에 추가했어요" else "이미 받았거나 받는 중이에요")
        return added
    }

    // ---------------- X 브라우저 (계정 일괄 다운로드) ----------------

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        // true 면 '방금 화면을 만진 경우'에만 재생이 허용돼서, 넘겨 볼 때 자동재생이 됐다 안 됐다 함
        s.mediaPlaybackRequiresUserGesture = false
        // 로그인 화면이 막히지 않도록 일반 모바일 크롬처럼 보이게 함
        s.userAgentString = s.userAgentString.replace("; wv", "").replace(Regex("Version/\\d+\\.\\d+ "), "")
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(Bridge(), "XVDBridge")
        xvdScript = assets.open("xvd.js").bufferedReader().use { it.readText() }
        useDocStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        syncInjection(reloadIfAdded = false)

        webView.setOnScrollChangeListener { _, _, y, _, oldY -> onWebScroll(y, oldY) }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host.orEmpty()
                val ok = host == "x.com" || host.endsWith(".x.com") ||
                    host == "twitter.com" || host.endsWith(".twitter.com")
                if (!ok && request.url.scheme?.startsWith("http") == true) {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url)) // 외부 링크는 브라우저로
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (!useDocStart && isLoggedIn()) view.evaluateJavascript(xvdScript, null)
            }

            // 로그인 직후(주소가 바뀔 때) 스크립트를 켜고 한 번 새로고침
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                syncInjection(reloadIfAdded = true)
                if (isLoggedIn()) loginHint.visibility = View.GONE // 로그인했으면 안내가 자리를 차지하지 않게
                onWebUrlChanged(url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                syncInjection(reloadIfAdded = true)
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) = enterFullscreen(view, callback)
            override fun onHideCustomView() = exitFullscreen()

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }
    }

    /** xvd.js 가 호출하는 다리. X 페이지에서 오는 호출이므로 주소를 엄격히 검증한다. */
    private fun isLoggedIn(): Boolean =
        CookieManager.getInstance().getCookie("https://x.com")?.contains("auth_token=") == true

    /**
     * 다운로드용 스크립트는 로그인한 뒤에만 넣는다.
     * 로그인 화면에서는 X 원래 코드만 돌게 해서 로그인 과정에 끼어들지 않도록 함.
     */
    private fun syncInjection(reloadIfAdded: Boolean) {
        if (!useDocStart) return
        if (isLoggedIn()) {
            if (scriptHandler == null) {
                scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                    webView, xvdScript,
                    setOf("https://x.com", "https://www.x.com", "https://mobile.x.com", "https://twitter.com", "https://mobile.twitter.com")
                )
                if (reloadIfAdded) webView.reload()
            }
        } else {
            scriptHandler?.remove()
            scriptHandler = null
        }
    }

    /** 폰의 WebView(앱 속 브라우저 부품)가 오래되면 X 화면이 깨지고 로그인 버튼이 먹통이 됨 → 업데이트 안내 */
    private fun checkWebViewVersion() {
        val pkg = WebViewCompat.getCurrentWebViewPackage(this)
        val info = findViewById<TextView>(R.id.webviewInfo)
        if (pkg == null) {
            info.text = "WebView 정보를 읽을 수 없어요"
            return
        }
        val ver = pkg.versionName.orEmpty()
        val major = ver.substringBefore('.').toIntOrNull() ?: 0
        info.text = "WebView 버전: $ver (${pkg.packageName})"
        if (major in 1 until MIN_WEBVIEW) {
            val warn = findViewById<TextView>(R.id.webviewWarn)
            warn.text = "⚠ 이 폰의 WebView가 오래됐어요 (버전 $major). X 화면이 깨지고 로그인이 안 될 수 있어요.\n" +
                "여기를 눌러 ‘Android System WebView’를 업데이트한 뒤 앱을 다시 켜 주세요."
            warn.visibility = View.VISIBLE
            warn.setOnClickListener { openStore(pkg.packageName) }
        }
    }

    private fun openStore(packageName: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$packageName")))
        }
    }

    private fun variantOf(url: String, bitrate: Int): TweetFetcher.Variant {
        val m = Regex("""/(\d{2,4})x(\d{2,4})/""").find(url)
        val h = m?.let { minOf(it.groupValues[1].toInt(), it.groupValues[2].toInt()) } ?: 0
        return TweetFetcher.Variant(url, h, bitrate)
    }

    inner class Bridge {
        @JavascriptInterface
        fun popSize(): Int = Settings.popSize(this@MainActivity)

        /** 팝업에서 호출: 가로챈 데이터가 없을 때 트윗 번호로 직접 영상·사진을 찾아 받기 */
        @JavascriptInterface
        fun downloadTweet(id: String, user: String) {
            if (!id.matches(Regex("\\d{5,25}"))) return
            io.execute {
                val r = runCatching { TweetFetcher.fetch(id) }
                r.onSuccess { tw ->
                    var added = 0
                    val who = tw.user.ifBlank { user }.replace(Regex("[^A-Za-z0-9_]"), "_")
                    tw.medias.forEachIndexed { idx, media ->
                        val v = Settings.pick(this@MainActivity, media.variants) ?: return@forEachIndexed
                        val suffix = if (tw.medias.size > 1) "_${idx + 1}" else ""
                        if (Downloads.enqueue(this@MainActivity, v.url, "${who}_${id}$suffix.${TweetFetcher.ext(v.url, media.photo)}")) added++
                    }
                    ui.post { toast(if (added > 0) "${added}개를 기록 탭에 추가했어요" else "이미 받았거나 받는 중이에요") }
                }.onFailure { e ->
                    ui.post { toast(e.message ?: "미디어를 찾지 못했어요") }
                }
            }
        }

        @JavascriptInterface
        fun download(json: String) {
            val arr = runCatching { JSONArray(json) }.getOrNull() ?: return
            var added = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("filename").replace(Regex("[^A-Za-z0-9._-]"), "_")
                if (name.isBlank()) continue
                if (o.optString("kind") == "photo") {
                    val url = o.optString("url")
                    if (url.startsWith("https://pbs.twimg.com/media/") && Downloads.enqueue(this@MainActivity, url, name)) added++
                    continue
                }
                val cands = ArrayList<TweetFetcher.Variant>()
                val vs = o.optJSONArray("variants")
                if (vs != null) {
                    for (j in 0 until vs.length()) {
                        val v = vs.optJSONObject(j) ?: continue
                        cands.add(variantOf(v.optString("url"), v.optInt("bitrate")))
                    }
                } else {
                    cands.add(variantOf(o.optString("url"), 0))
                }
                val pick = Settings.pick(this@MainActivity, cands.filter { it.url.startsWith("https://video.twimg.com/") })
                if (pick == null || name.isBlank()) continue
                if (Downloads.enqueue(this@MainActivity, pick.url, name)) added++
            }
            val skipped = arr.length() - added
            ui.post {
                toast(
                    if (added > 0) "${added}개를 기록 탭에 추가했어요" + if (skipped > 0) " (${skipped}개는 이미 있음)" else ""
                    else "이미 받았거나 받는 중이에요"
                )
            }
        }
    }

    // ---------------- 기록 ----------------

    private fun mb(b: Long) = "%.1fMB".format(b / 1_048_576.0)

    private fun statusText(t: Downloads.Task): String {
        val pct = if (t.total > 0) (t.bytes * 100 / t.total).toInt() else -1
        val size = if (t.total > 0) "${mb(t.bytes)} / ${mb(t.total)}" else mb(t.bytes)
        return when (t.state) {
            Downloads.State.QUEUED -> "대기 중"
            Downloads.State.RUNNING -> (if (pct >= 0) "받는 중 $pct%  ·  " else "받는 중  ·  ") + size
            Downloads.State.PAUSED -> (
                when {
                    t.waitNet -> "Wi-Fi 연결을 기다리는 중"
                    t.waitBg -> "앱 밖에서는 일시정지"
                    else -> "일시정지"
                }
                ) + (if (pct >= 0) " $pct%" else "") + "  ·  " + size
            Downloads.State.DONE -> (if (isPhoto(t)) "사진  ·  " else "영상  ·  ") + mb(if (t.total > 0) t.total else t.bytes)
            Downloads.State.FAILED -> "실패: ${t.error ?: "알 수 없는 오류"}"
            Downloads.State.CANCELED -> "중지됨"
        }
    }

    private fun renderHistory(force: Boolean) {
        val list = Downloads.snapshot()
        val sig = list.joinToString(",") { it.id + it.state.name }
        val rebuild = force || sig != renderedSig
        if (rebuild) {
            renderedSig = sig
            updateHistoryButtons(list)
            updateHistorySummary(list)
            historyList.removeAllViews()
            if (list.isEmpty()) {
                historyList.addView(TextView(this).apply {
                    text = "아직 받은 파일이 없어요\n\n링크를 붙여넣거나 X 탭에서 ↓ 버튼을 눌러 보세요"
                    setTextColor(ContextCompat.getColor(context, R.color.muted))
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(80), 0, 0)
                })
                return
            }
        }
        val fmt = SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA)
        list.forEachIndexed { i, t ->
            val row: View = if (rebuild) {
                LayoutInflater.from(this).inflate(R.layout.item_history, historyList, false).also {
                    it.tag = t.id
                    historyList.addView(it)
                    bindRow(it, t)
                }
            } else historyList.getChildAt(i)
            row.findViewById<TextView>(R.id.hSub).text = statusText(t) + if (t.state == Downloads.State.DONE) "  ·  " + fmt.format(Date(t.time)) else ""
            val bar = row.findViewById<ProgressBar>(R.id.hProgress)
            bar.visibility = if (t.state == Downloads.State.DONE || t.state == Downloads.State.CANCELED ||
                (t.state == Downloads.State.FAILED && t.bytes == 0L)
            ) View.GONE else View.VISIBLE
            bar.progress = if (t.total > 0) (t.bytes * 1000 / t.total).toInt() else 0
        }
    }

    private fun isPhoto(t: Downloads.Task) = Downloads.mimeOf(t.name).startsWith("image/")

    /** 계정_트윗번호_순서.mp4 → @계정 (순서) */
    private fun titleOf(t: Downloads.Task): String {
        val m = Regex("""^(.+)_\d{5,25}(?:_(\d{1,2}))?\.\w+$""").find(t.name) ?: return t.name
        val n = m.groupValues[2]
        return "@" + m.groupValues[1] + if (n.isEmpty()) "" else " ($n)"
    }

    /** 받은 파일의 미리보기. 없거나 읽지 못하면 종류 아이콘 */
    private fun bindThumb(view: ImageView, t: Downloads.Task) {
        val cached = thumbs.get(t.id)
        if (cached != null) { showThumb(view, cached); return }
        view.scaleType = ImageView.ScaleType.CENTER_INSIDE
        view.setPadding(dp(16), dp(16), dp(16), dp(16))
        view.setColorFilter(ContextCompat.getColor(this, R.color.muted))
        view.setImageResource(if (isPhoto(t)) R.drawable.ic_photo else R.drawable.ic_video)
        val uri = t.uri?.let { Uri.parse(it) } ?: return
        if (t.state != Downloads.State.DONE) return
        thumbIo.execute {
            val bmp = thumbs.get(t.id) ?: runCatching { loadThumb(uri, isPhoto(t)) }.getOrNull() ?: return@execute
            thumbs.put(t.id, bmp)
            ui.post { showThumb(view, bmp) }
        }
    }

    private fun showThumb(view: ImageView, bmp: Bitmap) {
        view.scaleType = ImageView.ScaleType.CENTER_CROP
        view.setPadding(0, 0, 0, 0)
        view.clearColorFilter()
        view.setImageBitmap(bmp)
    }

    private fun loadThumb(uri: Uri, photo: Boolean): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29) return contentResolver.loadThumbnail(uri, Size(dp(56), dp(56)), null)
        if (photo) return contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 8 })
        }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(this, uri)
            val f = r.frameAtTime ?: return null
            val k = dp(56).toFloat() / minOf(f.width, f.height)
            return Bitmap.createScaledBitmap(f, (f.width * k).toInt().coerceAtLeast(1), (f.height * k).toInt().coerceAtLeast(1), true)
        } finally {
            r.release()
        }
    }

    private fun updateHistorySummary(list: List<Downloads.Task>) {
        val active = list.count { it.state == Downloads.State.QUEUED || it.state == Downloads.State.RUNNING }
        val done = list.count { it.state == Downloads.State.DONE }
        findViewById<TextView>(R.id.historySummary).text =
            if (list.isEmpty()) "받은 영상과 사진이 여기에 모여요"
            else (if (active > 0) "받는 중 $active · " else "") + "완료 $done · 길게 누르면 보내기·지우기"
    }

    /** 하단 기록 탭에 받는 중인 개수 표시 */
    private fun updateBadge() {
        val n = Downloads.activeCount()
        findViewById<TextView>(R.id.tabHistoryBadge).apply {
            visibility = if (n > 0) View.VISIBLE else View.GONE
            text = if (n > 99) "99+" else n.toString()
        }
    }

    private fun confirm(msg: String, ok: String, onOk: () -> Unit) {
        AlertDialog.Builder(this).setMessage(msg)
            .setPositiveButton(ok) { _, _ -> onOk() }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 지금 쓸 수 있는 버튼만 보여주기 */
    private fun updateHistoryButtons(list: List<Downloads.Task>) {
        fun show(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }
        val active = list.any { it.state == Downloads.State.QUEUED || it.state == Downloads.State.RUNNING }
        val paused = list.any { it.state == Downloads.State.PAUSED }
        val failed = list.any { it.state == Downloads.State.FAILED }
        show(R.id.btnPauseAll, active)
        show(R.id.btnResumeAll, !active && (paused || failed))
        show(R.id.btnCancelAll, active || paused)
        show(R.id.btnClearHistory, failed || list.any { it.state == Downloads.State.DONE || it.state == Downloads.State.CANCELED })
    }

    /** 행의 제목과 버튼(상태가 바뀔 때만 다시 만들어짐) */
    private fun bindRow(row: View, t: Downloads.Task) {
        row.findViewById<TextView>(R.id.hTitle).text = titleOf(t)
        bindThumb(row.findViewById(R.id.hThumb), t)
        val action = row.findViewById<ImageView>(R.id.hAction)
        val cancel = row.findViewById<ImageView>(R.id.hCancel)
        val active = t.state == Downloads.State.QUEUED || t.state == Downloads.State.RUNNING
        val (icon, label) = when (t.state) {
            Downloads.State.QUEUED, Downloads.State.RUNNING -> R.drawable.ic_pause to "일시정지"
            Downloads.State.PAUSED -> R.drawable.ic_download to "이어받기"
            Downloads.State.DONE -> if (isPhoto(t)) R.drawable.ic_photo to "사진 보기" else R.drawable.ic_play to "재생"
            Downloads.State.FAILED -> R.drawable.ic_refresh to "재시도"
            Downloads.State.CANCELED -> R.drawable.ic_refresh to "다시 받기"
        }
        action.setImageResource(icon)
        action.contentDescription = label
        action.setColorFilter(ContextCompat.getColor(this, R.color.accent))
        cancel.setImageResource(R.drawable.ic_close)
        cancel.setColorFilter(ContextCompat.getColor(this, R.color.danger))
        cancel.visibility = if (t.state == Downloads.State.DONE || t.state == Downloads.State.CANCELED) View.GONE else View.VISIBLE
        action.setOnClickListener {
            when (t.state) {
                Downloads.State.DONE -> openVideo(t)
                else -> if (active) Downloads.pause(t.id) else {
                    if (!Downloads.canDownloadNow()) toast("Wi-Fi 전용이라 Wi-Fi에 연결되면 시작돼요")
                    Downloads.resume(t.id)
                }
            }
        }
        cancel.setOnClickListener { Downloads.cancel(t.id) }
        row.setOnClickListener { if (t.state == Downloads.State.DONE) openVideo(t) }
        row.setOnLongClickListener {
            showItemMenu(t)
            true
        }
    }

    /** 길게 눌렀을 때: 받은 파일이면 보내기·공유, 그 밖에는 지우기만 */
    private fun showItemMenu(t: Downloads.Task) {
        val remove = "목록에서 지우기" to {
            confirm("이 항목을 목록에서 지울까요?\n받은 파일은 그대로 남아요.", "지우기") { Downloads.remove(t.id) }
        }
        if (t.state != Downloads.State.DONE) { remove.second(); return }
        val menu = listOf(
            "옆 폰으로 보내기 (같은 Wi-Fi)" to { openShare(t) },
            "다른 앱으로 공유" to { shareToApp(t) },
            remove
        )
        AlertDialog.Builder(this).setTitle(titleOf(t))
            .setItems(menu.map { it.first }.toTypedArray()) { _, i -> menu[i].second() }
            .show()
    }

    /** null 이면 받은 파일 전부 */
    private fun openShare(t: Downloads.Task?) {
        startActivity(Intent(this, ShareActivity::class.java).apply {
            if (t != null) putStringArrayListExtra(ShareActivity.EXTRA_IDS, arrayListOf(t.id))
        })
    }

    private fun shareToApp(t: Downloads.Task) {
        val uri = t.uri?.let { Uri.parse(it) } ?: run { toast("파일을 열 수 없어요. 잠시 후 다시 눌러 보세요"); return }
        val send = Intent(Intent.ACTION_SEND).setType(Downloads.mimeOf(t.name)).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri)
        startActivity(Intent.createChooser(send, null))
    }

    private fun openVideo(t: Downloads.Task) {
        val uri = t.uri?.let { Uri.parse(it) }
        if (uri == null) { toast("파일을 열 수 없어요. 잠시 후 다시 눌러 보세요"); return }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, Downloads.mimeOf(t.name))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: Exception) {
            toast("재생할 수 없어요 (파일이 지워졌을 수 있어요)")
        }
    }

    // ---------------- 설정 ----------------

    private fun updateWifiChip() {
        val on = Settings.wifiOnly(this)
        btnWifi.text = if (on) "Wi-Fi만 켜짐" else "Wi-Fi만 꺼짐"
        btnWifi.setTextColor(ContextCompat.getColor(this, if (on) R.color.accent else R.color.muted))
    }

    private fun setWifiOnly(on: Boolean) {
        Settings.setWifiOnly(this, on)
        findViewById<SwitchCompat>(R.id.swWifi).isChecked = on
        updateWifiChip()
        Downloads.recheckNetwork()
        toast(if (on) "Wi-Fi에서만 받아요" else "모바일 데이터로도 받아요")
    }

    /** 조각난 선택 버튼(세그먼트) 만들기 */
    private fun segmented(container: LinearLayout, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        container.removeAllViews()
        labels.forEachIndexed { i, label ->
            container.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, if (i == selected) R.color.text else R.color.muted))
                if (i == selected) setBackgroundResource(R.drawable.bg_tab_selected) else background = null
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener {
                    onPick(i)
                    segmented(container, labels, i, onPick)
                }
            })
        }
    }

    private fun setupSettings() {
        val swWifi = findViewById<SwitchCompat>(R.id.swWifi)
        val swBg = findViewById<SwitchCompat>(R.id.swBg)
        val swAuto = findViewById<SwitchCompat>(R.id.swAuto)
        swWifi.isChecked = Settings.wifiOnly(this)
        swBg.isChecked = Settings.background(this)
        swAuto.isChecked = Settings.autoStart(this)
        swWifi.setOnCheckedChangeListener { v, on -> if (v.isPressed) setWifiOnly(on) }
        swBg.setOnCheckedChangeListener { _, on -> Settings.setBackground(this, on) }
        swAuto.setOnCheckedChangeListener { _, on -> Settings.setAutoStart(this, on) }
        updateWifiChip()

        val qValues = listOf(0, 1080, 720, 480)
        segmented(
            findViewById(R.id.segQuality), listOf("최대", "1080p", "720p", "480p"),
            qValues.indexOf(Settings.quality(this)).coerceAtLeast(0)
        ) { Settings.setQuality(this, qValues[it]) }

        val pValues = listOf(30, 36, 44)
        segmented(
            findViewById(R.id.segPopSize), listOf("아주 작게", "작게", "보통"),
            pValues.indexOf(Settings.popSize(this)).let { if (it < 0) 1 else it }
        ) {
            Settings.setPopSize(this, pValues[it])
            webView.evaluateJavascript("window.__xvdSetSize&&window.__xvdSetSize(${pValues[it]})", null)
        }
        findViewById<View>(R.id.btnResetPos).setOnClickListener {
            webView.evaluateJavascript(
                "try{localStorage.removeItem('xvd-pop-pos')}catch(e){};window.__xvdResetPos&&window.__xvdResetPos()", null
            )
            toast("버튼을 왼쪽 아래로 돌려놨어요")
        }

        val cValues = listOf(1, 2, 3, 5)
        segmented(
            findViewById(R.id.segConcurrent), listOf("1개", "2개", "3개", "5개"),
            cValues.indexOf(Settings.concurrent(this)).let { if (it < 0) 2 else it }
        ) { Settings.setConcurrent(this, cValues[it]) }
    }

    // ---------------- 유틸 ----------------

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        thumbIo.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }
}
