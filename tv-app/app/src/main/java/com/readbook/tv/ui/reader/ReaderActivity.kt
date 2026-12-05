package com.readbook.tv.ui.reader

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.MotionEvent
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bumptech.glide.Glide
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import com.readbook.tv.ReadBookApp
import com.readbook.tv.data.api.ApiClient
import com.readbook.tv.data.api.WordLookupRequest
import com.readbook.tv.data.api.BookNarrationData
import com.readbook.tv.data.model.Bookmark
import com.readbook.tv.data.model.Chapter
import com.readbook.tv.data.model.ReaderContentBlocksJson
import com.readbook.tv.data.model.ReaderRenderCssJson
import com.readbook.tv.data.repository.BookRepository
import com.readbook.tv.databinding.ActivityReaderBinding
import com.readbook.tv.databinding.ItemReaderBookmarkBinding
import com.readbook.tv.service.AntiAddictionService
import com.readbook.tv.service.ReadingControlCoordinator
import com.readbook.tv.service.ReadingGateGuards
import com.readbook.tv.service.ReadingGateState
import com.readbook.tv.service.SyncService
import com.readbook.tv.ui.lock.LockActivity
import com.readbook.tv.ui.lock.LockDurationFormatter
import com.readbook.tv.util.AppBrightnessController
import com.readbook.tv.util.FontSize
import com.readbook.tv.util.PreferenceManager
import com.readbook.tv.util.RemoteControlHandler
import com.readbook.tv.util.Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID
import java.io.File
import android.util.Base64
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import android.view.View.MeasureSpec
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * 阅读器页面
 * 使用当前章节全文在本地按真实视口分页，避免服务端固定字符切页造成断句和半行。
 */
class ReaderActivity : AppCompatActivity(), RemoteControlHandler.RemoteControlCallback {

    private lateinit var binding: ActivityReaderBinding
    private lateinit var bookRepository: BookRepository
    private lateinit var preferenceManager: PreferenceManager
    private lateinit var readingControlCoordinator: ReadingControlCoordinator
    private lateinit var remoteControlHandler: RemoteControlHandler
    private val readerPhrases: ReaderPhrases
        get() = (application as ReadBookApp).readerPhrases
    private val nativeWords by lazy { NativeWordSelector(readerPhrases) { showWordLookup(it) } }
    private var selectingWords = false
    private var lookupJob: Job? = null
    private var wordAudioJob: Job? = null
    private var wordAudioPlayer: ReaderWordAudioPlayer? = null
    private var lookupGeneration = 0
    private var lookupRequest: WordLookupRequest? = null
    private var lookupCanRetry = false
    private val paginationScript by lazy { assets.open("reader-pagination.js").bufferedReader().use { it.readText() } }
    private val narrationScript by lazy { assets.open("reader-narration.js").bufferedReader().use { it.readText() } }
    private var narrationData: BookNarrationData? = null
    private var narrationFile: File? = null
    private var narrationJob: Job? = null
    private var narrationResumeJob: Job? = null
    private var prefetchJob: Job? = null
    private val sessionChapters = ConcurrentHashMap<Int, Chapter>()
    private val inFlightChapters = ConcurrentHashMap<Int, Deferred<Chapter?>>()
    private val prefetchedAssets = ConcurrentHashMap.newKeySet<String>()
    private var narrationPlayer: ReaderNarrationPlayer? = null
    private var narrationState = ReaderNarrationPlayer.State.PAUSED
    private var narrationEnabled = true
    private var narrationPage: NarrationPage? = null
    private var narrationSources: Map<Int, String> = emptyMap()
    private var narrationGeneration = 0
    private var narrationStartedGeneration = -1
    private var narrationResumePosition: Long? = null
    private var narrationRange: NarrationRange? = null
    private var narrationTimeline: NarrationPageTimeline? = null
    private var narrationHighlight: NarrationHighlight? = null
    private var narrationHighlightPaused = false
    private val wordSelectionScript by lazy { assets.open("reader-word-selection.js").bufferedReader().use { it.readText() } }

    private var bookId: Long = 0
    private var totalPages: Int = 0
    private var currentPage = 1
    private var currentChapter = 1
    private var currentLocalPageIndex = 0
    private var printedPages = ReaderPrintedPages(emptyList())
    private var pageContent: String = ""
    private var chapters: List<Chapter> = emptyList()
    private var currentChapterMeta: Chapter? = null
    private var currentChapterPages: List<ReaderPage> = emptyList()
    private var currentHtmlChapter: HtmlChapterDocument? = null
    private var currentHtmlPageCount: Int = 0
    private var activeRenderMode = ReaderRenderMode.NATIVE

    private var isMenuVisible = false
    private val menuHandler = Handler(Looper.getMainLooper())
    private val menuHideRunnable = Runnable { hideMenu() }
    private var bookmarks: List<Bookmark> = emptyList()
    private var activeMenuTab = MenuTab.SETTINGS
    private var isNavigatingToLock = false
    private var hasLoadedProgressState = false
    private var remainingBaseTodaySeconds = 0L
    private var remainingBaseContinuousSeconds = 0L
    private var remainingBaseDate: String? = null
    private var remainingTimerStartedAtMs = 0L
    private val remainingTimeHandler = Handler(Looper.getMainLooper())
    private val remainingTimeRunnable = object : Runnable {
        override fun run() {
            refreshRemainingTimeDisplay()
            remainingTimeHandler.postDelayed(this, 1000L)
        }
    }

    companion object {
        private const val TAG = "ReaderActivity"
        private const val PREFS_READER_POSITION = "reader_local_position"
        const val EXTRA_BOOK_ID = "book_id"
        const val EXTRA_BOOK_TITLE = "book_title"
        const val EXTRA_TOTAL_PAGES = "total_pages"
        const val KEYCODE_HOME_CONFIRM_PROMPT = KeyEvent.KEYCODE_F12
    }

    internal var homeLauncherAction: () -> Unit = { launchTvHome() }

    private enum class MenuTab {
        SETTINGS,
        BOOKMARKS
    }

    private enum class ReaderRenderMode {
        NATIVE,
        XHTML
    }

    private sealed interface ReaderLayoutBlock {
        data class Text(val text: String) : ReaderLayoutBlock
        data class Image(
            val assetUrl: String,
            val alt: String?,
            val width: Int?,
            val height: Int?,
            val widthPercent: Float?,
        ) : ReaderLayoutBlock
    }

    private data class ReaderPage(
        val elements: List<PageElement>,
        val allowsVerticalScroll: Boolean = false,
    ) {
        fun previewText(): String? =
            elements.firstNotNullOfOrNull { element ->
                when (element) {
                    is PageElement.Text -> element.text
                    is PageElement.Image -> element.alt
                }
            }
    }

    private sealed interface PageElement {
        data class Text(val text: String) : PageElement
        data class Image(
            val assetUrl: String,
            val alt: String?,
            val displayWidthPx: Int,
            val displayHeightPx: Int,
        ) : PageElement
    }

    private data class HtmlChapterDocument(
        val baseUrl: String,
        val html: String,
        val cssTexts: List<String>,
        val lastChapterIndex: Int,
        val chapterIndex: Int,
    )

    private var onHtmlLayoutReady: ((Int) -> Unit)? = null

    private inner class ReaderWebBridge {
        @JavascriptInterface
        fun phraseRanges(text: String): String = readerPhrases.selectionRanges(text, allowSourceNewline = true)
            .filter { range -> range.any { text[it].isWhitespace() } }
            .joinToString(prefix = "[", postfix = "]") { "[${it.first},${it.last + 1}]" }

        @JavascriptInterface
        fun onWordSelected(json: String?) {
            if (json == null || json.length > 2000) return
            val selection = runCatching {
                val value = JSONObject(json)
                val word = value.getString("word")
                val context = value.getString("context")
                val start = value.getInt("selectionStart")
                require(ReaderWords.validTerm(word))
                require(context.length <= 600 && start >= 0 && context.substring(start, start + word.length) == word)
                ReaderWordSelection(word, context, start)
            }.getOrNull() ?: return
            runOnUiThread {
                if (!isFinishing && activeRenderMode == ReaderRenderMode.XHTML) showWordLookup(selection)
            }
        }

        @JavascriptInterface
        fun onLayoutReady(pageCount: String?, sourcePages: String?) {
            val resolvedPageCount = pageCount?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            runOnUiThread {
                if (onHtmlLayoutReady == null) return@runOnUiThread
                printedPages = ReaderPrintedPages(sourcePages.orEmpty().split(',').mapNotNull { it.toIntOrNull() }
                    .takeIf { it.size == resolvedPageCount }.orEmpty())
                onHtmlLayoutReady?.invoke(resolvedPageCount)
                onHtmlLayoutReady = null
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as ReadBookApp
        app.refreshReadingStateForToday()
        AppBrightnessController.applyWindowBackground(
            activity = this,
            preferenceManager = app.preferenceManager,
            theme = app.preferenceManager.theme
        )
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.remainingTimeText.bringToFront()
        binding.narrationStatus.bringToFront()
        binding.homeConfirmOverlay.bringToFront()
        bookRepository = app.bookRepository
        preferenceManager = app.preferenceManager
        readingControlCoordinator = app.readingControlCoordinator
        remoteControlHandler = RemoteControlHandler(this)

        bookId = intent.getLongExtra(EXTRA_BOOK_ID, 0)
        totalPages = intent.getIntExtra(EXTRA_TOTAL_PAGES, 1)

        if (!ensureReadingAllowedOrExit()) {
            return
        }

        applyTheme()
        applyBrightness()
        applyFontSize()
        startRemainingTimeTicker()
        setupRemoteControl()
        setupChapterWebView()
        setupMenuButtons()
        binding.wordLookupPanel.setOnClickListener { if (lookupCanRetry) lookupRequest?.let { performWordLookup(it) } }
        binding.wordSelectionHint.setOnClickListener { startWordSelection() }
        binding.homeConfirmOverlay.setOnClickListener { dismissHomeConfirm() }
        binding.homeConfirmStay.setOnClickListener { dismissHomeConfirm() }
        binding.homeConfirmLeave.setOnClickListener { confirmReturnHome() }
        loadBookmarks()
        setupNarration()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                readingControlCoordinator.state.collect { state ->
                    if (!ReadingGateGuards.canEnterReader(state)) {
                        closeReadingAndShowLock(state)
                    }
                }
            }
        }

        lifecycleScope.launch {
            loadProgress()
            hasLoadedProgressState = true
            loadCurrentChapterContent()
            SyncService.startSession(this@ReaderActivity, bookId, currentPage)
            SyncService.updateCurrentPage(this@ReaderActivity, currentPage)
            AntiAddictionService.startTimer(this@ReaderActivity)
        }
    }

    override fun onDestroy() {
        prefetchJob?.cancel()
        narrationJob?.cancel()
        narrationPlayer?.close()
        lookupJob?.cancel()
        wordAudioJob?.cancel()
        wordAudioPlayer?.close()
        if (hasLoadedProgressState) {
            runBlocking {
                bookRepository.updateCurrentPage(bookId, currentPage)
                saveLocalReaderPosition()
            }
        }
        SyncService.endSession(this)
        AntiAddictionService.stopTimer(this)
        remainingTimeHandler.removeCallbacks(remainingTimeRunnable)
        menuHandler.removeCallbacks(menuHideRunnable)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        ensureReadingAllowedOrExit()
        playCurrentNarration(force = true)
    }

    override fun onStop() {
        pauseNarration()
        wordAudioJob?.cancel()
        wordAudioPlayer?.stop()
        super.onStop()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (isHomeConfirmVisible()) {
            return super.dispatchTouchEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN && binding.wordLookupPanel.visibility == View.VISIBLE) {
            val position = IntArray(2)
            binding.wordLookupPanel.getLocationOnScreen(position)
            if (event.rawX < position[0] || event.rawX >= position[0] + binding.wordLookupPanel.width ||
                event.rawY < position[1] || event.rawY >= position[1] + binding.wordLookupPanel.height) {
                dismissWordLookup()
                // Pass this same click on to the underlying word, if there is one.
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KEYCODE_HOME_CONFIRM_PROMPT) {
            if (event.action == KeyEvent.ACTION_UP && !isHomeConfirmVisible()) {
                showHomeConfirm()
            }
            return true
        }
        if (isHomeConfirmVisible()) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (event.action == KeyEvent.ACTION_UP) dismissHomeConfirm()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) binding.homeConfirmStay.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) binding.homeConfirmLeave.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP) {
                        if (binding.homeConfirmLeave.hasFocus()) confirmReturnHome() else dismissHomeConfirm()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || event.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (event.action == KeyEvent.ACTION_UP) setNarrationEnabled(
                if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) true else if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) false else !narrationEnabled)
            return true
        }
        if (binding.wordLookupPanel.visibility == View.VISIBLE) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_MENU) {
                if (event.action == KeyEvent.ACTION_UP) dismissWordLookup()
                return true
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        selectingWords = true
                        dismissWordLookup(resumeNarration = false)
                        showWordSelectionHint()
                        moveWordSelection(
                            if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1,
                            vertical = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP) {
                        if (lookupCanRetry) lookupRequest?.let { performWordLookup(it) } else dismissWordLookup()
                    }
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }
        if (selectingWords) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) moveWordSelection(
                        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1,
                        vertical = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (event.action == KeyEvent.ACTION_UP) {
                        if (activeRenderMode == ReaderRenderMode.NATIVE) nativeWords.confirm()
                        else binding.chapterWebView.evaluateJavascript("window.__readbookWordConfirm && window.__readbookWordConfirm()", null)
                    }
                    return true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    if (event.action == KeyEvent.ACTION_UP) stopWordSelection()
                    return true
                }
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
            || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            || event.keyCode == KeyEvent.KEYCODE_DPAD_UP
            || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        ) {
            Log.d(TAG, "dispatchKeyEvent action=${event.action} keyCode=${event.keyCode} renderMode=$activeRenderMode")
        }
        if (isMenuVisible) {
            if (event.action == KeyEvent.ACTION_DOWN && ReaderMenuAutoHide.shouldResetOnKey(event.keyCode)) {
                restartMenuAutoHide()
            }
            if (ReaderMenuAutoHide.shouldCloseMenu(event.keyCode, event.action)) {
                hideMenu()
                return true
            }
            if (ReaderMenuAutoHide.shouldToggleMenu(event.keyCode, event.action)) {
                hideMenu()
                return true
            }
            if (ReaderMenuAutoHide.shouldKeepInReaderLayer(event.keyCode)) {
                return true
            }

            return super.dispatchKeyEvent(event)
        }

        if (remoteControlHandler.onKey(binding.root, event.keyCode, event)) {
            return true
        }

        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isHomeConfirmVisible()) return true
        if (binding.wordLookupPanel.visibility == View.VISIBLE) return super.onKeyDown(keyCode, event)
        if (isMenuVisible) {
            return super.onKeyDown(keyCode, event)
        }
        if (
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT
            || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            || keyCode == KeyEvent.KEYCODE_DPAD_UP
            || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            || keyCode == KeyEvent.KEYCODE_ENTER
            || keyCode == KeyEvent.KEYCODE_BACK
            || keyCode == KeyEvent.KEYCODE_MENU
        ) {
            Log.d(TAG, "onKeyDown keyCode=$keyCode renderMode=$activeRenderMode")
            if (remoteControlHandler.onKey(binding.root, keyCode, event)) {
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isHomeConfirmVisible()) return true
        if (binding.wordLookupPanel.visibility == View.VISIBLE) return super.onKeyUp(keyCode, event)
        if (isMenuVisible) {
            return super.onKeyUp(keyCode, event)
        }
        if (
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT
            || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            || keyCode == KeyEvent.KEYCODE_DPAD_UP
            || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
            || keyCode == KeyEvent.KEYCODE_ENTER
            || keyCode == KeyEvent.KEYCODE_BACK
            || keyCode == KeyEvent.KEYCODE_MENU
        ) {
            Log.d(TAG, "onKeyUp keyCode=$keyCode renderMode=$activeRenderMode")
            if (remoteControlHandler.onKey(binding.root, keyCode, event)) {
                return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun setupRemoteControl() {
        binding.root.setOnKeyListener(remoteControlHandler)
        binding.root.isFocusable = true
        binding.root.isFocusableInTouchMode = true
        binding.root.requestFocus()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupChapterWebView() {
        binding.chapterWebView.apply {
            setBackgroundColor(Color.TRANSPARENT)
            isFocusable = true
            isFocusableInTouchMode = false
            setOnKeyListener(remoteControlHandler)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addJavascriptInterface(ReaderWebBridge(), "ReadBookBridge")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    view?.evaluateJavascript(
                        "(function(){ if (window.__readbookWaitForReady) { window.__readbookWaitForReady(); } })();",
                        null
                    )
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return true
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val url = request?.url?.toString() ?: return null
                    if (!url.startsWith(ApiClient.getBaseUrl()) || !url.contains("/storage/parsed/")) {
                        return null
                    }

                    return runCatching {
                        val response = ApiClient.openAuthorizedResource(url)
                        val body = response.body ?: run {
                            response.close()
                            return@runCatching null
                        }
                        val contentType = body.contentType()
                        val mimeType = if (contentType != null) {
                            "${contentType.type}/${contentType.subtype}"
                        } else {
                            ReaderChapterPrefetcher.guessMimeType(url)
                        }
                        val encoding = contentType?.charset(Charsets.UTF_8)?.name() ?: "utf-8"
                        WebResourceResponse(
                            mimeType,
                            encoding,
                            body.byteStream()
                        ).apply {
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                                setStatusCodeAndReasonPhrase(response.code, response.message.ifBlank { "OK" })
                                response.headers.toMultimap().mapValues { entry -> entry.value.joinToString(",") }
                                    .also { responseHeaders = it }
                            }
                        }
                    }.getOrNull()
                }
            }
        }
    }

    private fun setupMenuButtons() {
        binding.tabSettings.setOnClickListener {
            switchMenuTab(MenuTab.SETTINGS)
        }
        binding.tabBookmarks.setOnClickListener {
            switchMenuTab(MenuTab.BOOKMARKS)
        }
        binding.fontSizeSmall.setOnClickListener {
            preferenceManager.fontSize = FontSize.SMALL
            applyFontSize()
            updateMenuSelection()
            restartMenuAutoHide()
            lifecycleScope.launch { reloadCurrentChapterContent(keepCurrentProgress = true) }
        }
        binding.fontSizeMedium.setOnClickListener {
            preferenceManager.fontSize = FontSize.MEDIUM
            applyFontSize()
            updateMenuSelection()
            restartMenuAutoHide()
            lifecycleScope.launch { reloadCurrentChapterContent(keepCurrentProgress = true) }
        }
        binding.fontSizeLarge.setOnClickListener {
            preferenceManager.fontSize = FontSize.LARGE
            applyFontSize()
            updateMenuSelection()
            restartMenuAutoHide()
            lifecycleScope.launch { reloadCurrentChapterContent(keepCurrentProgress = true) }
        }

        binding.themeYellow.setOnClickListener {
            preferenceManager.theme = Theme.YELLOW
            applyTheme()
            if (currentChapterMeta != null) renderCurrentPage()
            updateMenuSelection()
            restartMenuAutoHide()
        }
        binding.themeWhite.setOnClickListener {
            preferenceManager.theme = Theme.WHITE
            applyTheme()
            if (currentChapterMeta != null) renderCurrentPage()
            updateMenuSelection()
            restartMenuAutoHide()
        }
        binding.themeDark.setOnClickListener {
            preferenceManager.theme = Theme.DARK
            applyTheme()
            if (currentChapterMeta != null) renderCurrentPage()
            updateMenuSelection()
            restartMenuAutoHide()
        }

        binding.brightnessNormal.setOnClickListener {
            preferenceManager.readerBrightness = ReaderBrightness.BRIGHT
            applyBrightness()
            updateMenuSelection()
            restartMenuAutoHide()
        }
        binding.brightnessDim15.setOnClickListener {
            preferenceManager.readerBrightness = ReaderBrightness.DIM_15
            applyBrightness()
            updateMenuSelection()
            restartMenuAutoHide()
        }
        binding.brightnessDim30.setOnClickListener {
            preferenceManager.readerBrightness = ReaderBrightness.DIM_30
            applyBrightness()
            updateMenuSelection()
            restartMenuAutoHide()
        }
        binding.brightnessDim45.setOnClickListener {
            preferenceManager.readerBrightness = ReaderBrightness.DIM_45
            applyBrightness()
            updateMenuSelection()
            restartMenuAutoHide()
        }
    }

    private fun updateMenuSelection() {
        binding.tabSettings.isSelected = activeMenuTab == MenuTab.SETTINGS
        binding.tabBookmarks.isSelected = activeMenuTab == MenuTab.BOOKMARKS
        binding.fontSizeSmall.isSelected = preferenceManager.fontSize == FontSize.SMALL
        binding.fontSizeMedium.isSelected = preferenceManager.fontSize == FontSize.MEDIUM
        binding.fontSizeLarge.isSelected = preferenceManager.fontSize == FontSize.LARGE
        binding.themeYellow.isSelected = preferenceManager.theme == Theme.YELLOW
        binding.themeWhite.isSelected = preferenceManager.theme == Theme.WHITE
        binding.themeDark.isSelected = preferenceManager.theme == Theme.DARK
        binding.brightnessNormal.isSelected = preferenceManager.readerBrightness == ReaderBrightness.BRIGHT
        binding.brightnessDim15.isSelected = preferenceManager.readerBrightness == ReaderBrightness.DIM_15
        binding.brightnessDim30.isSelected = preferenceManager.readerBrightness == ReaderBrightness.DIM_30
        binding.brightnessDim45.isSelected = preferenceManager.readerBrightness == ReaderBrightness.DIM_45
    }

    private fun applyTheme() {
        val theme = preferenceManager.theme
        binding.root.setBackgroundColor(Color.parseColor(theme.backgroundColor))
        binding.contentText.setTextColor(Color.parseColor(theme.textColor))
        binding.pageInfoText.setTextColor(Color.parseColor(theme.secondaryColor))
        binding.titleText.setTextColor(Color.parseColor(theme.secondaryColor))
    }

    private fun applyFontSize() {
        binding.contentText.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            preferenceManager.fontSize.dp.toFloat()
        )
    }

    private fun applyBrightness() {
        AppBrightnessController.applyWindowBackground(
            activity = this,
            preferenceManager = preferenceManager,
            theme = preferenceManager.theme
        )
        AppBrightnessController.applyOverlay(binding.brightnessOverlay, preferenceManager)
    }

    private fun startRemainingTimeTicker() {
        remainingBaseTodaySeconds = preferenceManager.todayReadingSeconds
        remainingBaseContinuousSeconds = currentContinuousReadingSecondsForDisplay()
        remainingBaseDate = preferenceManager.todayDate
        remainingTimerStartedAtMs = SystemClock.elapsedRealtime()
        remainingTimeHandler.removeCallbacks(remainingTimeRunnable)
        refreshRemainingTimeDisplay()
        remainingTimeHandler.postDelayed(remainingTimeRunnable, 1000L)
    }

    private fun refreshRemainingTimeDisplay() {
        syncRemainingTimeBaseIfNeeded()
        val elapsedSeconds = ((SystemClock.elapsedRealtime() - remainingTimerStartedAtMs) / 1000L).coerceAtLeast(0L)
        val remainingSeconds = ReaderAvailableTime.remainingReadableSeconds(
            dailyLimitMinutes = preferenceManager.dailyLimitMinutes,
            todayReadingSeconds = remainingBaseTodaySeconds + elapsedSeconds,
            continuousLimitMinutes = preferenceManager.continuousLimitMinutes,
            continuousReadingSeconds = remainingBaseContinuousSeconds + elapsedSeconds
        )
        binding.remainingTimeText.text = getString(
            com.readbook.tv.R.string.reader_remaining_time,
            LockDurationFormatter.format(remainingSeconds)
        )
    }

    private fun syncRemainingTimeBaseIfNeeded() {
        val storedDate = preferenceManager.todayDate
        val storedTodaySeconds = preferenceManager.todayReadingSeconds
        val storedContinuousSeconds = currentContinuousReadingSecondsForDisplay()
        val elapsedSeconds = ((SystemClock.elapsedRealtime() - remainingTimerStartedAtMs) / 1000L).coerceAtLeast(0L)
        val displayedTodaySeconds = remainingBaseTodaySeconds + elapsedSeconds
        val shouldResetBase = storedDate != remainingBaseDate ||
            storedTodaySeconds > displayedTodaySeconds ||
            storedTodaySeconds < remainingBaseTodaySeconds ||
            storedContinuousSeconds < remainingBaseContinuousSeconds

        if (!shouldResetBase) return

        remainingBaseDate = storedDate
        remainingBaseTodaySeconds = storedTodaySeconds
        remainingBaseContinuousSeconds = storedContinuousSeconds
        remainingTimerStartedAtMs = SystemClock.elapsedRealtime()
    }

    private fun currentContinuousReadingSecondsForDisplay(): Long {
        val stoppedAt = preferenceManager.lastReadingStoppedAtEpochMs
        val restMillis = preferenceManager.restMinutes.coerceAtLeast(0) * 60_000L
        return if (
            stoppedAt > 0L &&
            System.currentTimeMillis() - stoppedAt >= restMillis
        ) {
            0L
        } else {
            preferenceManager.continuousReadingSeconds
        }
    }

    private suspend fun loadProgress() {
        val progress = bookRepository.getProgress(bookId)
        progress?.let {
            currentPage = it.currentPage
            currentChapter = it.currentChapter
        }
    }

    private fun saveProgress() {
        lifecycleScope.launch {
            bookRepository.updateCurrentPage(bookId, currentPage)
            saveLocalReaderPosition()
        }
    }

    private suspend fun loadCurrentChapterContent() {
        if (chapters.isEmpty()) {
            chapters = withContext(Dispatchers.IO) {
                bookRepository.getChapters(bookId).sortedBy { it.chapterIndex }
            }
        }
        reloadCurrentChapterContent(keepCurrentProgress = false)
    }

    private suspend fun reloadCurrentChapterContent(keepCurrentProgress: Boolean) {
        val loadStartedMs = SystemClock.elapsedRealtime()
        beginNarrationPage()
        binding.loadingIndicator.visibility = View.VISIBLE

        val chapterMeta = findChapterByServerPage(currentPage) ?: chapters.firstOrNull()
        if (chapterMeta == null) {
            showLoadError("missing_chapter_meta")
            return
        }

        val loadedChapter = fetchChapterForSession(chapterMeta.chapterIndex)
        val chapterFetchedMs = SystemClock.elapsedRealtime()

        if (loadedChapter == null) {
            showLoadError("missing_chapter_content")
            return
        }
        var chapterWithContent: Chapter = loadedChapter
        narrationSources = loadedChapter.renderHtml?.let { mapOf(loadedChapter.chapterIndex to ReaderNarrationTimeline.sourceHash(it)) }.orEmpty()

        // Some converted EPUBs put each printed page in its own spine file.
        // Pair adjacent files so the TV still shows a facing-page spread.
        var lastSourceChapter = chapterWithContent.chapterIndex
        if (isSeparatePrintedPage(chapterWithContent)) {
            val position = chapters.indexOfFirst { it.chapterIndex == chapterWithContent.chapterIndex }
            val firstPosition = position - position % 2
            val first = if (position == firstPosition) chapterWithContent else
                fetchChapterForSession(chapters[firstPosition].chapterIndex)
            val second = chapters.getOrNull(firstPosition + 1)?.let {
                if (it.chapterIndex == chapterWithContent.chapterIndex) chapterWithContent else
                    fetchChapterForSession(it.chapterIndex)
            }
            if (first != null && second != null && isSeparatePrintedPage(first) && isSeparatePrintedPage(second)) {
                chapterWithContent = first.copy(
                    endPage = second.endPage,
                    content = first.content.orEmpty() + "\n" + second.content.orEmpty(),
                    renderHtml = "<section data-reader-chapter=\"${first.chapterIndex}\">${first.renderHtml}</section><section data-reader-chapter=\"${second.chapterIndex}\" style=\"break-before:column\">${second.renderHtml}</section>",
                    renderCssJson = ReaderRenderCssJson.encode((ReaderRenderCssJson.decode(first.renderCssJson) +
                        ReaderRenderCssJson.decode(second.renderCssJson)).distinct())
                )
                lastSourceChapter = second.chapterIndex
                narrationSources = mapOf(first.chapterIndex to ReaderNarrationTimeline.sourceHash(first.renderHtml.orEmpty()),
                    second.chapterIndex to ReaderNarrationTimeline.sourceHash(second.renderHtml.orEmpty()))
            }
        }

        val previousPrintPosition = printedPages.positionAt(currentLocalPageIndex)
        val previousChapterIndex = currentChapter
        awaitContentViewport()

        currentChapterMeta = chapterWithContent
        currentChapter = chapterWithContent.chapterIndex

        val htmlDocument = buildHtmlChapterDocument(chapterWithContent, lastSourceChapter)
        if (htmlDocument != null) {
            val htmlPageCount = loadHtmlChapterIntoWebView(htmlDocument)
            if (htmlPageCount > 0) {
                activeRenderMode = ReaderRenderMode.XHTML
                currentHtmlChapter = htmlDocument
                currentHtmlPageCount = htmlPageCount.coerceAtLeast(1)
                currentChapterPages = emptyList()
                binding.nativeContentContainer.visibility = View.GONE
                binding.chapterWebView.visibility = View.VISIBLE
                currentLocalPageIndex = when {
                    keepCurrentProgress && previousChapterIndex == chapterWithContent.chapterIndex -> {
                        printedPages.screenFor(previousPrintPosition) ?: currentLocalPageIndex.coerceIn(0, currentHtmlPageCount - 1)
                    }
                    restoreLocalReaderPosition(chapterWithContent) -> {
                        currentLocalPageIndex
                    }
                    else -> {
                        mapServerPageToLocalIndex(chapterWithContent, currentPage, currentHtmlPageCount)
                    }
                }

                renderCurrentPage()
                binding.loadingIndicator.visibility = View.GONE
                Log.i(
                    TAG,
                    "ReaderPerf book=$bookId ch=${chapterWithContent.chapterIndex} pages=$currentHtmlPageCount " +
                        "fetchMs=${chapterFetchedMs - loadStartedMs} totalMs=${SystemClock.elapsedRealtime() - loadStartedMs}"
                )
                scheduleUpcomingPrefetch(chapterWithContent, lastSourceChapter)
                return
            }
        }

        val pages = buildReaderPages(chapterWithContent)
        if (pages.isEmpty()) {
            showLoadError("empty_local_pages")
            return
        }

        activeRenderMode = ReaderRenderMode.NATIVE
        printedPages = ReaderPrintedPages(emptyList())
        currentHtmlChapter = null
        currentHtmlPageCount = 0
        currentChapterPages = pages
        binding.chapterWebView.visibility = View.GONE
        binding.nativeContentContainer.visibility = View.VISIBLE
        currentLocalPageIndex = when {
            keepCurrentProgress && previousChapterIndex == chapterMeta.chapterIndex -> {
                currentLocalPageIndex.coerceIn(0, currentChapterPages.lastIndex)
            }
            restoreLocalReaderPosition(chapterWithContent) -> {
                currentLocalPageIndex
            }
            else -> {
                mapServerPageToLocalIndex(chapterWithContent, currentPage, currentChapterPages.size)
            }
        }

        renderCurrentPage()
        binding.loadingIndicator.visibility = View.GONE
        scheduleUpcomingPrefetch(chapterWithContent, lastSourceChapter)
    }

    private suspend fun fetchChapterForSession(chapterIndex: Int): Chapter? {
        sessionChapters[chapterIndex]?.let { return it }
        val existing = inFlightChapters[chapterIndex]
        if (existing != null && !existing.isCancelled) {
            return existing.await()
        }
        val deferred = lifecycleScope.async(Dispatchers.IO) {
            bookRepository.getChapterContent(bookId, chapterIndex)?.also {
                sessionChapters[chapterIndex] = it
            }
        }
        deferred.invokeOnCompletion { inFlightChapters.remove(chapterIndex, deferred) }
        val winner = inFlightChapters.putIfAbsent(chapterIndex, deferred)
        return if (winner != null && !winner.isCancelled) {
            deferred.cancel()
            winner.await()
        } else {
            if (winner != null) {
                inFlightChapters[chapterIndex] = deferred
            }
            deferred.await()
        }
    }

    private fun scheduleUpcomingPrefetch(current: Chapter, lastVisibleChapterIndex: Int) {
        if (isFinishing || isNavigatingToLock) return
        val targets = ReaderChapterPrefetcher.selectChaptersToPrefetch(chapters, lastVisibleChapterIndex)
        val baseOrigin = ApiClient.getBaseUrl()
        prefetchJob?.cancel()
        prefetchJob = lifecycleScope.launch(Dispatchers.IO) {
            // Let the active screen's images and fonts claim bandwidth first.
            delay(350)
            if (!isActive) return@launch

            // Warm remaining assets of the current multi-image chapter in the background.
            prefetchChapterAssets(current, baseOrigin)

            for (target in targets) {
                if (!isActive) return@launch
                val fetched = runCatching { fetchChapterForSession(target.chapterIndex) }.getOrNull() ?: continue
                prefetchChapterAssets(fetched, baseOrigin)
            }
        }
    }

    private suspend fun prefetchChapterAssets(chapter: Chapter, allowedBaseUrl: String) {
        val renderBaseUrl = chapter.renderBaseUrl?.takeIf { it.isNotBlank() } ?: return
        val cssTexts = ReaderRenderCssJson.decode(chapter.renderCssJson)
        val urls = ReaderChapterPrefetcher.extractAssetUrls(
            baseUrl = renderBaseUrl,
            html = chapter.renderHtml,
            cssTexts = cssTexts,
            allowedBaseUrl = allowedBaseUrl
        ).filter { it !in prefetchedAssets }
        if (urls.isEmpty()) return

        val semaphore = Semaphore(4)
        coroutineScope {
            urls.map { url ->
                async(Dispatchers.IO) {
                    if (!isActive) return@async
                    semaphore.withPermit {
                        if (!isActive) return@withPermit
                        if (ApiClient.prefetchAuthorizedResource(url)) {
                            prefetchedAssets.add(url)
                        }
                    }
                }
            }.awaitAll()
        }
    }

    private fun isSeparatePrintedPage(chapter: Chapter): Boolean =
        chapter.renderHtml?.let { Regex("\\bmbp_pagebreak\\b").findAll(it).count() == 1 } == true

    private fun buildHtmlChapterDocument(chapter: Chapter, lastChapterIndex: Int): HtmlChapterDocument? {
        val renderHtml = chapter.renderHtml?.takeIf { it.isNotBlank() } ?: return null
        val renderBaseUrl = chapter.renderBaseUrl?.takeIf { it.isNotBlank() } ?: return null
        val renderCssTexts = ReaderRenderCssJson.decode(chapter.renderCssJson)

        return HtmlChapterDocument(
            baseUrl = renderBaseUrl,
            html = renderHtml,
            cssTexts = renderCssTexts,
            lastChapterIndex = lastChapterIndex,
            chapterIndex = chapter.chapterIndex,
        )
    }

    private suspend fun loadHtmlChapterIntoWebView(document: HtmlChapterDocument): Int =
        suspendCancellableCoroutine { continuation ->
            binding.nativeContentContainer.visibility = View.GONE
            binding.chapterWebView.visibility = View.VISIBLE
            onHtmlLayoutReady = { pageCount ->
                if (continuation.isActive) {
                    continuation.resume(pageCount)
                }
            }

            binding.chapterWebView.post {
                binding.chapterWebView.loadDataWithBaseURL(
                    document.baseUrl,
                    buildPagedHtmlDocument(document),
                    "text/html",
                    "utf-8",
                    null
                )
            }

            continuation.invokeOnCancellation {
                onHtmlLayoutReady = null
            }
        }

    private fun buildPagedHtmlDocument(document: HtmlChapterDocument): String {
        val title = intent.getStringExtra(EXTRA_BOOK_TITLE).orEmpty()
        val illustratedSeries = title.startsWith("Nate the Great", ignoreCase = true) ||
            title.equals("The Case of the Fleeing Fang", ignoreCase = true)
        val cssBlock = document.cssTexts.joinToString("\n") { "<style>$it</style>" }
        val renderedHtml = ReaderChapterPrefetcher.deferImagesInHtml(document.html)
        val pagePaddingHorizontal = 0
        val pagePaddingTop = 0
        val pagePaddingBottom = 0

        return """
            <!DOCTYPE html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <title>${android.text.TextUtils.htmlEncode(intent.getStringExtra(EXTRA_BOOK_TITLE).orEmpty())}</title>
              <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover, user-scalable=no" />
              <style>
                html, body {
                  margin: 0;
                  padding: 0;
                  width: 100%;
                  height: 100%;
                  overflow: hidden;
                  background: transparent;
                }
                body {
                  -webkit-text-size-adjust: none;
                  font-size: 1.08em;
                }
                #page-stage {
                  width: 100vw;
                  height: 100vh;
                  overflow: hidden;
                  padding: 0;
                  box-sizing: border-box;
                  background: transparent;
                }
                #page-shell {
                  width: 100%;
                  height: 100%;
                  position: relative;
                  border-radius: 0;
                  background: transparent;
                  box-shadow: none;
                  overflow: hidden;
                }
                #page-scroll {
                  position: absolute;
                  left: ${pagePaddingHorizontal}px;
                  right: ${pagePaddingHorizontal}px;
                  top: ${pagePaddingTop}px;
                  bottom: ${pagePaddingBottom}px;
                  overflow: hidden;
                }
                #chapter-content {
                  visibility: hidden;
                  position: relative;
                  width: 100%;
                  height: 100%;
                  padding: 14px 0;
                  column-fill: auto;
                }
                #chapter-content,
                #chapter-content * {
                  box-sizing: border-box;
                }
                #chapter-content img,
                #chapter-content svg,
                #chapter-content video,
                #chapter-content canvas,
                #chapter-content table {
                  max-width: 100%;
                  height: auto;
                }
                #chapter-content img {
                  margin-left: auto;
                  margin-right: auto;
                  break-inside: avoid;
                  page-break-inside: avoid;
                }
                #chapter-content p,
                #chapter-content h1,
                #chapter-content h2,
                #chapter-content h3,
                #chapter-content h4,
                #chapter-content h5,
                #chapter-content h6,
                #chapter-content figure,
                #chapter-content ul,
                #chapter-content ol,
                #chapter-content table {
                  break-inside: avoid;
                  page-break-inside: avoid;
                }
                #chapter-content p {
                  padding-left: 30px;
                  padding-right: 30px;
                }
                #chapter-content .readbook-epub-body { break-inside: auto; }
              </style>
              $cssBlock
              <style>
                html, body { margin: 0 !important; padding: 0 !important; }
                body.readbook-publisher { font-size: ${preferenceManager.fontSize.dp / 1.9}px !important; }
                body.readbook-large-print:not(.readbook-fixed) #chapter-content p {
                  font-size: var(--readbook-type) !important; line-height: 1.18 !important;
                }
                .readbook-large-print #chapter-content .readbook-publisher-page {
                  padding: 38px 23px 15px;
                }
                .readbook-large-print #chapter-content .readbook-publisher-inner {
                  display: flow-root; overflow-wrap: anywhere;
                }
                .readbook-large-print #chapter-content .readbook-publisher-inner p {
                  margin-block: 0; white-space: normal;
                }
                .readbook-large-print #chapter-content .readbook-publisher-inner .centerpartner {
                  max-width: 100%;
                }
                .readbook-large-print #chapter-content .readbook-illustration :is(div,span,a) {
                  max-height: 100%;
                }
                .readbook-large-print #chapter-content .readbook-illustration img {
                  width: auto !important; max-height: 100%; max-width: 100%; object-fit: contain;
                }
                #chapter-content .readbook-wide .readbook-publisher-inner {
                  display: flex; align-items: center; gap: 20px;
                }
                #chapter-content .readbook-art {
                  flex: 0 0 40%; height: 100%; display: flex; flex-direction: column; justify-content: center;
                }
                #chapter-content .readbook-art > .readbook-illustration {
                  flex: 1 1 0; min-height: 0; margin: 0;
                }
                #chapter-content .readbook-text-window { flex: 1; min-width: 0; height: 100%; overflow: hidden; display: flex; align-items: center; }
                #chapter-content .readbook-text-columns { flex: 0 0 100%; min-width: 0; column-count: 1; column-fill: auto; column-gap: 0; }
                #chapter-content .readbook-text-columns :is(p,div,section) {
                  break-before: auto; break-after: auto; break-inside: auto;
                }
                #chapter-content .readbook-text-columns p { text-indent: 0; }
                #chapter-content .readbook-text-columns :is(.big, [class*="stickupcaps"]) {
                  font-size: 1.15em; line-height: 1; vertical-align: baseline;
                }
                #chapter-content .readbook-text-columns .centerpartner { display: block; }
                #chapter-content .readbook-sentence { text-wrap: pretty; }
                #chapter-content .readbook-sentence > p { display: inline; }
                #page-stage { background: #fff; color: #171717; }
                #page-scroll { top: 28px; bottom: 14px; }
                .readbook-publisher #page-scroll, .readbook-fixed #page-scroll { top: 0; bottom: 0; }
                .readbook-fixed #chapter-content p { padding: 0; }
                #reader-book-title {
                  z-index: 1;
                  display: block; position: absolute; top: 12px; left: 140px; right: 140px;
                  color: #777; text-align: center; font: 600 12px sans-serif; pointer-events: none;
                }
                #chapter-content .readbook-publisher-page {
                  flex: 0 0 auto; padding: 36px 30px 22px; overflow: hidden;
                  contain: layout style;
                }
                #chapter-content .readbook-word { cursor: pointer; }
                #chapter-content img[data-readbook-src]:not([src]) { opacity: 0; }
                #chapter-content .readbook-publisher-inner { height: 100%; }
                #chapter-content .readbook-publisher-inner > * { break-before: auto; break-after: auto; }
                #chapter-content .readbook-publisher-inner p { padding: 0; }
                #chapter-content .readbook-illustration {
                  display: flex; align-items: center; justify-content: center;
                  margin: 0 0 10px; padding: 0; overflow: hidden;
                }
                #chapter-content .readbook-illustration > * {
                  margin: 0 !important; padding: 0 !important; height: 100%; max-width: 100%;
                  display: flex; align-items: center; justify-content: center;
                }
                #chapter-content .readbook-illustration img {
                  width: auto; height: auto; max-width: 100%; max-height: 100%; object-fit: contain;
                }
                #readbook-narration-overlay {
                  position: absolute;
                  inset: 0;
                  pointer-events: none;
                  z-index: 2;
                  mix-blend-mode: multiply;
                  isolation: isolate;
                }
                .readbook-narration-sentence-layer,
                .readbook-narration-word-layer {
                  position: absolute;
                  inset: 0;
                  transition: opacity 160ms ease;
                }
                .readbook-narration-sentence-layer {
                  opacity: 0.46;
                }
                .readbook-narration-word-layer {
                  opacity: 0.90;
                }
                #readbook-narration-overlay.is-paused .readbook-narration-sentence-layer {
                  opacity: 0.28;
                }
                #readbook-narration-overlay.is-paused .readbook-narration-word-layer {
                  opacity: 0;
                }
                .readbook-narration-sentence-box {
                  position: absolute;
                  border-radius: 6px;
                  background: #FCE69C;
                }
                .readbook-narration-word-box {
                  position: absolute;
                  border-radius: 5px;
                  background: #FFD05B;
                  box-shadow: inset 0 -3px 0 #D97B0B;
                }
                .readbook-narration-word-box.is-gliding {
                  transition: left 68ms ease-out, width 68ms ease-out;
                }
                img.readbook-narration-image-active {
                  outline: 3px solid rgba(217, 130, 12, 0.72);
                  outline-offset: 4px;
                  border-radius: 8px;
                  transition: outline-color 160ms ease;
                }
                img.readbook-narration-image-paused {
                  outline-color: rgba(217, 130, 12, 0.32);
                }
              </style>
              <script>$paginationScript</script>
              <script>$wordSelectionScript</script>
              <script>$narrationScript</script>
            </head>
            <body class="${if (illustratedSeries) "readbook-large-print" else ""}" style="--readbook-type: ${preferenceManager.fontSize.dp * 0.8}px">
              <div id="page-stage">
                <div id="reader-book-title">${android.text.TextUtils.htmlEncode(intent.getStringExtra(EXTRA_BOOK_TITLE).orEmpty())}</div>
                <div id="page-shell">
                  <div id="page-scroll">
                    <div id="chapter-content" data-reader-chapter="${document.chapterIndex}">$renderedHtml</div>
                  </div>
                </div>
              </div>
            </body>
            </html>
        """.trimIndent()
    }

    private fun buildReaderPages(chapter: Chapter): List<ReaderPage> {
        val layoutBlocks = buildReaderLayoutBlocks(chapter)
        return paginateReaderLayoutBlocks(layoutBlocks)
    }

    private fun buildReaderLayoutBlocks(chapter: Chapter): List<ReaderLayoutBlock> {
        val contentBlocks = ReaderContentBlocksJson.decode(chapter.contentBlocksJson)
        if (contentBlocks.isEmpty()) {
            return listOf(ReaderLayoutBlock.Text(chapter.content.orEmpty()))
        }

        return contentBlocks.mapNotNull { block ->
            when {
                block.type == "image" && !block.assetUrl.isNullOrBlank() -> ReaderLayoutBlock.Image(
                    assetUrl = block.assetUrl,
                    alt = block.alt,
                    width = block.width,
                    height = block.height,
                    widthPercent = block.widthPercent,
                )
                block.type == "text" && !block.text.isNullOrBlank() -> ReaderLayoutBlock.Text(block.text)
                else -> null
            }
        }
    }

    private fun paginateReaderLayoutBlocks(blocks: List<ReaderLayoutBlock>): List<ReaderPage> {
        if (blocks.isEmpty()) {
            return listOf(ReaderPage(elements = listOf(PageElement.Text(""))))
        }

        val availableWidth = (
            binding.contentContainer.width -
                binding.contentContainer.paddingLeft -
                binding.contentContainer.paddingRight
            ).coerceAtLeast(1)
        val availableHeight = (
            binding.contentContainer.height -
                binding.contentContainer.paddingTop -
                binding.contentContainer.paddingBottom
            ).coerceAtLeast(1)
        val verticalSpacing = dpToPx(20)

        val pages = mutableListOf<ReaderPage>()
        var currentElements = mutableListOf<PageElement>()
        var remainingHeight = availableHeight

        fun flushCurrentPage(allowsVerticalScroll: Boolean = false) {
            if (currentElements.isEmpty()) {
                return
            }
            pages.add(ReaderPage(elements = currentElements.toList(), allowsVerticalScroll = allowsVerticalScroll))
            currentElements = mutableListOf()
            remainingHeight = availableHeight
        }

        for (block in blocks) {
            when (block) {
                is ReaderLayoutBlock.Text -> {
                    var remainingText = block.text.trim()
                    while (remainingText.isNotBlank()) {
                        val fit = fitTextIntoHeight(remainingText, availableWidth, remainingHeight)
                        if (fit == null) {
                            if (currentElements.isNotEmpty()) {
                                flushCurrentPage()
                                continue
                            }

                            val forcedPages = paginateWithTextView(remainingText)
                            forcedPages.forEach { pageText ->
                                pages.add(ReaderPage(elements = listOf(PageElement.Text(pageText))))
                            }
                            break
                        }

                        currentElements.add(PageElement.Text(fit.segment))
                        remainingHeight -= fit.usedHeight + verticalSpacing
                        remainingText = fit.rest.trimStart('\n')
                        if (remainingText.isNotBlank()) {
                            flushCurrentPage()
                        }
                    }
                }
                is ReaderLayoutBlock.Image -> {
                    val imageMetrics = ReaderImageSize.fit(
                        block.width, block.height, availableWidth, availableHeight, block.widthPercent
                    )
                    val element = PageElement.Image(
                        assetUrl = block.assetUrl,
                        alt = block.alt,
                        displayWidthPx = imageMetrics.first,
                        displayHeightPx = imageMetrics.second,
                    )

                    val requiredHeight = imageMetrics.second + if (currentElements.isEmpty()) 0 else verticalSpacing
                    if (requiredHeight <= remainingHeight) {
                        currentElements.add(element)
                        remainingHeight -= requiredHeight
                        continue
                    }

                    if (currentElements.isNotEmpty()) {
                        flushCurrentPage()
                    }

                    val allowsScroll = imageMetrics.second > availableHeight
                    currentElements.add(element)
                    flushCurrentPage(allowsVerticalScroll = allowsScroll)
                }
            }
        }

        flushCurrentPage()
        return pages.ifEmpty { listOf(ReaderPage(elements = listOf(PageElement.Text("")))) }
    }

    private suspend fun awaitContentViewport(): Pair<Int, Int> =
        suspendCancellableCoroutine { continuation ->
            binding.contentContainer.post {
                val width = (
                    binding.contentContainer.width -
                        binding.contentContainer.paddingLeft -
                        binding.contentContainer.paddingRight
                    ).coerceAtLeast(1)
                val height = (
                    binding.contentContainer.height -
                        binding.contentContainer.paddingTop -
                        binding.contentContainer.paddingBottom
                    ).coerceAtLeast(1)
                continuation.resume(
                    Pair(
                        width,
                        height
                    )
                )
            }
        }

    private fun paginateWithTextView(content: String): List<String> {
        val normalizedContent = formatReadingContent(content)

        if (normalizedContent.isBlank()) {
            return listOf("")
        }

        if (binding.contentText.visibility != View.VISIBLE) {
            binding.contentText.visibility = View.VISIBLE
        }

        val availableWidth = (
            binding.contentContainer.width -
                binding.contentContainer.paddingLeft -
                binding.contentContainer.paddingRight
            ).coerceAtLeast(1)
        val availableHeight = (
            binding.contentContainer.height -
                binding.contentContainer.paddingTop -
                binding.contentContainer.paddingBottom
            ).coerceAtLeast(1)

        val widthSpec = MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.EXACTLY)
        val heightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val pages = mutableListOf<String>()
        var start = 0

        while (start < normalizedContent.length) {
            var low = start + 1
            var high = normalizedContent.length
            var best = start

            while (low <= high) {
                val mid = (low + high) ushr 1
                binding.contentText.text = normalizedContent.substring(start, mid)
                binding.contentText.measure(widthSpec, heightSpec)

                if (binding.contentText.measuredHeight <= availableHeight) {
                    best = mid
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }

            if (best <= start) {
                best = minOf(start + 1, normalizedContent.length)
            }

            // Even a very small viewport must advance if a whole phrase cannot fit.
            val adjustedEnd = adjustMeasuredBreakPoint(normalizedContent, start, best).takeIf { it > start }
                ?: ReaderPageBreaks.adjustBreakPoint(normalizedContent, start, best)
            val pageText = normalizedContent.substring(start, adjustedEnd).trimEnd('\n')
            if (pageText.isNotBlank()) {
                pages.add(pageText)
            }

            start = adjustedEnd
            while (start < normalizedContent.length && normalizedContent[start] == '\n') {
                start++
            }
        }

        return pages.ifEmpty { listOf(normalizedContent) }
    }

    private data class FittedTextSegment(
        val segment: String,
        val rest: String,
        val usedHeight: Int,
    )

    private fun fitTextIntoHeight(content: String, availableWidth: Int, availableHeight: Int): FittedTextSegment? {
        val normalizedContent = formatReadingContent(content)
        if (normalizedContent.isBlank() || availableHeight <= dpToPx(40)) {
            return null
        }

        val widthSpec = MeasureSpec.makeMeasureSpec(availableWidth, MeasureSpec.EXACTLY)
        val heightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var start = 0
        var low = 1
        var high = normalizedContent.length
        var best = 0

        while (low <= high) {
            val mid = (low + high) ushr 1
            binding.contentText.text = normalizedContent.substring(start, mid)
            binding.contentText.measure(widthSpec, heightSpec)

            if (binding.contentText.measuredHeight <= availableHeight) {
                best = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }

        if (best <= start) {
            return null
        }

        val adjustedEnd = adjustMeasuredBreakPoint(normalizedContent, start, best)
        if (adjustedEnd == start) return null
        val segment = normalizedContent.substring(start, adjustedEnd).trimEnd('\n')
        binding.contentText.text = segment
        binding.contentText.measure(widthSpec, heightSpec)

        return FittedTextSegment(
            segment = segment,
            rest = normalizedContent.substring(adjustedEnd),
            usedHeight = binding.contentText.measuredHeight,
        )
    }

    private fun dpToPx(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).roundToInt()

    private fun formatReadingContent(content: String): String {
        return content
            .replace("\r\n", "\n")
            .replace(Regex("[\\t\\x0B\\f]+"), " ")
            .replace(Regex("[ ]+\n"), "\n")
            .replace(Regex("\n[ ]+"), "\n")
            .replace(Regex("\n{2,}"), "\n")
            .lines()
            .joinToString("\n") { line ->
                val trimmed = line.trim()
                when {
                    trimmed.isEmpty() -> ""
                    shouldIndentParagraph(trimmed) -> "\u3000\u3000$trimmed"
                    else -> trimmed
                }
            }
            .trim()
    }

    private fun shouldIndentParagraph(line: String): Boolean {
        if (line.length <= 12) {
            return false
        }
        if (!line.contains(Regex("[，。！？；：“”‘’、,\\.!?;:]"))) {
            return false
        }
        return true
    }

    private fun adjustMeasuredBreakPoint(text: String, start: Int, fittedEnd: Int): Int =
        readerPhrases.breakBeforePhrase(text, start, ReaderPageBreaks.adjustBreakPoint(text, start, fittedEnd))

    private fun currentLocalPageCount(): Int =
        when (activeRenderMode) {
            ReaderRenderMode.NATIVE -> currentChapterPages.size.coerceAtLeast(1)
            ReaderRenderMode.XHTML -> currentHtmlPageCount.coerceAtLeast(1)
        }

    private fun renderCurrentPage() {
        beginNarrationPage()
        val chapterMeta = currentChapterMeta
        if (chapterMeta == null) {
            showLoadError("render_slice_missing")
            return
        }

        val localPageCount = currentLocalPageCount()
        currentPage = mapLocalIndexToServerPage(chapterMeta, currentLocalPageIndex, localPageCount)

        when (activeRenderMode) {
            ReaderRenderMode.NATIVE -> {
                val content = currentChapterPages.getOrNull(currentLocalPageIndex)
                if (content == null) {
                    showLoadError("render_native_page_missing")
                    return
                }
                pageContent = content.previewText().orEmpty()
                showNativeContent(content)
                binding.nativeContentContainer.scrollTo(0, 0)
            }
            ReaderRenderMode.XHTML -> {
                if (currentHtmlChapter == null) {
                    showLoadError("render_html_page_missing")
                    return
                }
                pageContent = buildApproximatePagePreview(chapterMeta, currentLocalPageIndex, localPageCount)
                showHtmlContent(currentLocalPageIndex)
            }
        }

        updatePageInfo()
        updateBookmarkIndicator()
        saveProgress()
        SyncService.updateCurrentPage(this@ReaderActivity, currentPage)
    }

    private fun showNativeContent(content: ReaderPage) {
        dismissWordLookup(resumeNarration = false)
        stopWordSelection(resumeNarration = false)
        nativeWords.clear()
        binding.contentText.visibility = View.GONE
        binding.pageContentStack.removeAllViews()
        val theme = preferenceManager.theme

        content.elements.forEach { element ->
            when (element) {
                is PageElement.Text -> {
                    val textView = TextView(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).also { params ->
                            params.bottomMargin = dpToPx(20)
                        }
                        includeFontPadding = false
                        setLineSpacing(0f, 1.38f)
                        setTextColor(Color.parseColor(theme.textColor))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, preferenceManager.fontSize.dp.toFloat())
                        text = element.text
                    }
                    binding.pageContentStack.addView(textView)
                    nativeWords.bind(textView, element.text)
                }
                is PageElement.Image -> {
                    val imageView = ImageView(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            element.displayWidthPx,
                            element.displayHeightPx
                        ).also { params ->
                            params.gravity = Gravity.CENTER_HORIZONTAL
                            params.bottomMargin = dpToPx(20)
                        }
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        contentDescription = element.alt ?: "章节插图"
                    }
                    Glide.with(imageView)
                        .load(buildAuthorizedImageModel(element.assetUrl))
                        .fitCenter()
                        .into(imageView)
                    binding.pageContentStack.addView(imageView)
                }
            }
        }
    }

    private fun showHtmlContent(pageIndex: Int) {
        dismissWordLookup(resumeNarration = false)
        stopWordSelection(resumeNarration = false)
        binding.nativeContentContainer.visibility = View.GONE
        binding.chapterWebView.visibility = View.VISIBLE
        val epoch = narrationGeneration
        binding.chapterWebView.evaluateJavascript(
            "(function(){ if(window.__readbookShowPage) window.__readbookShowPage(${pageIndex.coerceAtLeast(0)}, ${currentHtmlPageCount.coerceAtLeast(1)}); return window.__readbookNarrationPage ? window.__readbookNarrationPage() : null; })();"
        ) { result ->
            if (epoch != narrationGeneration || isFinishing) return@evaluateJavascript
            narrationPage = runCatching {
                val json = JSONObject(result)
                fun keys(name: String): List<NarrationKey> {
                    val values = json.getJSONArray(name)
                    require(values.length() <= 5000)
                    return (0 until values.length()).map { val pair = values.getJSONArray(it); NarrationKey(pair.getInt(0), pair.getInt(1)) }
                }
                val sentences = if (json.has("sentences")) {
                    val items = json.getJSONArray("sentences")
                    require(items.length() <= 2000)
                    (0 until items.length()).map { index ->
                        val obj = items.getJSONObject(index)
                        val wordPairs = obj.getJSONArray("words")
                        val wordKeys = (0 until wordPairs.length()).map { i ->
                            val pair = wordPairs.getJSONArray(i)
                            NarrationKey(pair.getInt(0), pair.getInt(1))
                        }
                        NarrationSentence(obj.getInt("id"), wordKeys)
                    }
                } else emptyList()
                NarrationPage(keys("words"), keys("images"), sentences)
            }.getOrNull()
            playCurrentNarration()
        }
    }

    private fun buildApproximatePagePreview(chapter: Chapter, pageIndex: Int, pageCount: Int): String {
        val normalized = formatReadingContent(chapter.content.orEmpty())
        if (normalized.isBlank()) {
            return chapter.title.orEmpty()
        }

        val safePageCount = pageCount.coerceAtLeast(1)
        val start = ((normalized.length.toDouble() * pageIndex.toDouble()) / safePageCount.toDouble()).toInt()
            .coerceIn(0, normalized.length - 1)
        val end = ((normalized.length.toDouble() * (pageIndex + 1).toDouble()) / safePageCount.toDouble()).toInt()
            .coerceIn(start + 1, normalized.length)

        return normalized.substring(start, end).trim().ifBlank {
            normalized.take(80)
        }
    }

    private fun updatePageInfo() {
        binding.pageInfoText.text = "$currentPage/$totalPages"
        binding.progressBar.max = totalPages
        binding.progressBar.progress = currentPage.coerceIn(1, totalPages)
    }

    private fun buildAuthorizedImageModel(assetUrl: String): Any {
        val token = ApiClient.getDeviceToken()
        if (token.isNullOrBlank()) {
            return assetUrl
        }
        return GlideUrl(
            assetUrl,
            LazyHeaders.Builder()
                .addHeader("Authorization", "Bearer $token")
                .build()
        )
    }

    private fun scrollImagePage(direction: Int): Boolean {
        if (activeRenderMode != ReaderRenderMode.NATIVE) {
            return false
        }
        val currentReaderPage = currentChapterPages.getOrNull(currentLocalPageIndex) ?: return false
        if (!currentReaderPage.allowsVerticalScroll) {
            return false
        }

        val viewportHeight = binding.nativeContentContainer.height
        val contentHeight = binding.pageContentHost.height
        val maxScroll = (contentHeight - viewportHeight).coerceAtLeast(0)
        if (maxScroll <= 0) {
            return false
        }

        val currentScroll = binding.nativeContentContainer.scrollY
        val scrollStep = (viewportHeight * 0.78f).roundToInt().coerceAtLeast(1)
        val targetScroll = if (direction > 0) {
            (currentScroll + scrollStep).coerceAtMost(maxScroll)
        } else {
            (currentScroll - scrollStep).coerceAtLeast(0)
        }

        if (targetScroll == currentScroll) {
            return false
        }

        binding.nativeContentContainer.smoothScrollTo(0, targetScroll)
        return true
    }

    private fun nextPage() {
        Log.d(TAG, "nextPage renderMode=$activeRenderMode localPage=$currentLocalPageIndex localCount=${currentLocalPageCount()} currentPage=$currentPage")
        if (currentLocalPageIndex < currentLocalPageCount() - 1) {
            currentLocalPageIndex++
            renderCurrentPage()
            return
        }

        val lastChapter = currentHtmlChapter?.lastChapterIndex ?: currentChapter
        val nextChapter = chapters.firstOrNull { it.chapterIndex > lastChapter }
        if (nextChapter != null) {
            currentPage = nextChapter.startPage
            currentLocalPageIndex = 0
            lifecycleScope.launch { reloadCurrentChapterContent(keepCurrentProgress = false) }
        }
    }

    private fun previousPage() {
        Log.d(TAG, "previousPage renderMode=$activeRenderMode localPage=$currentLocalPageIndex currentPage=$currentPage")
        if (currentLocalPageIndex > 0) {
            currentLocalPageIndex--
            renderCurrentPage()
            return
        }

        val previousChapter = chapters.lastOrNull { it.chapterIndex < currentChapter }
        if (previousChapter != null) {
            currentPage = previousChapter.endPage
            lifecycleScope.launch { reloadCurrentChapterContent(keepCurrentProgress = false) }
        }
    }

    fun goToPage(page: Int) {
        val targetPage = page.coerceIn(1, totalPages)
        if (targetPage == currentPage && currentChapterMeta != null) {
            return
        }
        currentPage = targetPage
        lifecycleScope.launch { reloadCurrentChapterContent(keepCurrentProgress = false) }
    }

    private fun toggleMenu() {
        if (isMenuVisible) hideMenu() else showMenu()
    }

    private fun showMenu() {
        isMenuVisible = true
        activeMenuTab = MenuTab.SETTINGS
        switchMenuTab(activeMenuTab, requestFocus = false)
        updateMenuSelection()
        binding.menuPanel.visibility = View.VISIBLE
        binding.tabSettings.requestFocus()
        restartMenuAutoHide()
    }

    private fun hideMenu() {
        isMenuVisible = false
        binding.menuPanel.visibility = View.GONE
        menuHandler.removeCallbacks(menuHideRunnable)
        binding.root.requestFocus()
    }

    private fun setupNarration() {
        narrationEnabled = getSharedPreferences("reader_narration", MODE_PRIVATE).getBoolean("enabled", true)
        binding.narrationToggle.setOnClickListener { setNarrationEnabled(!narrationEnabled); restartMenuAutoHide() }
        binding.narrationReplay.setOnClickListener { setNarrationEnabled(true); restartMenuAutoHide() }
        binding.narrationStatus.setOnClickListener {
            if (narrationEnabled && narrationState == ReaderNarrationPlayer.State.PLAYING) setNarrationEnabled(false)
            else setNarrationEnabled(true)
        }
        binding.narrationToggle.text = if (narrationEnabled) "关闭自动朗读" else "开启自动朗读"
        startNarrationLoading()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SyncService.authorizedSessionBook.collect { authorizedBook ->
                    if (authorizedBook == bookId) playCurrentNarration()
                    else { narrationPlayer?.stop(); narrationStartedGeneration = -1; clearNarrationHighlight() }
                }
            }
        }
    }

    private fun startNarrationLoading() {
        if (narrationJob?.isActive == true) return
        narrationJob = lifecycleScope.launch {
            try {
                val data = narrationData ?: bookRepository.getNarration(bookId)
                narrationData = data
                if (data == null) {
                    binding.narrationStatus.visibility = View.GONE
                    binding.narrationReplay.isEnabled = false
                    return@launch
                }
                binding.narrationReplay.isEnabled = true
                binding.narrationStatus.visibility = View.VISIBLE
                if (!narrationEnabled) { binding.narrationStatus.text = "自动朗读已关闭"; return@launch }
                binding.narrationStatus.text = "正在加载朗读…"
                narrationFile = ReaderNarrationAssets(this@ReaderActivity).load(bookId, data)
                playCurrentNarration()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (narrationData != null) {
                    narrationState = ReaderNarrationPlayer.State.ERROR
                    binding.narrationStatus.text = "朗读暂不可用 · 点击重试"
                }
            }
        }
    }

    private fun setNarrationEnabled(enabled: Boolean) {
        narrationResumeJob?.cancel()
        narrationEnabled = enabled
        getSharedPreferences("reader_narration", MODE_PRIVATE).edit().putBoolean("enabled", enabled).apply()
        binding.narrationToggle.text = if (enabled) "关闭自动朗读" else "开启自动朗读"
        narrationResumePosition = null
        if (!enabled) {
            narrationPlayer?.stop(); narrationStartedGeneration = -1
            narrationState = ReaderNarrationPlayer.State.PAUSED
            binding.narrationStatus.text = "自动朗读已关闭"
            clearNarrationHighlight()
        } else if (narrationFile == null) startNarrationLoading()
        else playCurrentNarration(force = true)
    }

    private fun beginNarrationPage() {
        narrationResumeJob?.cancel()
        narrationGeneration++; narrationStartedGeneration = -1
        narrationPlayer?.stop(); narrationPage = null; narrationRange = null; narrationResumePosition = null
        narrationTimeline = null
        clearNarrationHighlight()
        if (narrationData != null && narrationEnabled) binding.narrationStatus.text = "正在准备朗读…"
    }

    private fun isHomeConfirmVisible(): Boolean =
        binding.homeConfirmOverlay.visibility == View.VISIBLE

    private fun isNarrationHeldByOverlay(): Boolean =
        ReaderWordLookupNarration.shouldHoldNarration(
            selectingWords = selectingWords,
            lookupPopupVisible = binding.wordLookupPanel.visibility == View.VISIBLE,
            homeConfirmVisible = isHomeConfirmVisible()
        )

    private fun pauseNarration(
        keepHighlight: Boolean = false,
        highlightOverride: NarrationHighlight? = null
    ) {
        narrationResumeJob?.cancel()
        val isComplete = narrationState == ReaderNarrationPlayer.State.COMPLETE
        val isActivelyRunning = narrationStartedGeneration == narrationGeneration
        narrationRange?.let { range ->
            narrationResumePosition = ReaderWordLookupNarration.nextResumePositionMs(
                range = range,
                currentPositionMs = narrationPlayer?.positionMs,
                existingResumeMs = narrationResumePosition,
                isActivelyRunning = isActivelyRunning,
                isComplete = isComplete
            )
        }
        if (isComplete) return
        narrationPlayer?.stop(); narrationStartedGeneration = -1
        if (narrationState != ReaderNarrationPlayer.State.ERROR) {
            narrationState = ReaderNarrationPlayer.State.PAUSED
            if (narrationData != null && narrationEnabled && narrationRange != null) {
                binding.narrationStatus.text = "朗读已暂停"
            }
        }
        val targetHighlight = highlightOverride ?: narrationHighlight
        if (keepHighlight && targetHighlight != null) {
            renderNarrationHighlight(targetHighlight, paused = true)
        } else {
            clearNarrationHighlight()
        }
    }

    private fun activeNarrationSelectionAnchor(): NarrationWordSpan? {
        val timeline = narrationTimeline ?: return null
        val positionMs = when {
            narrationState == ReaderNarrationPlayer.State.PLAYING ->
                narrationPlayer?.positionMs?.takeIf { it >= 0L }
            narrationResumeJob?.isActive == true ->
                narrationResumePosition
            else -> null
        } ?: return null
        return ReaderNarrationTimeline.selectionAnchorWord(timeline, positionMs)
    }

    private fun scheduleNarrationResume() {
        if (narrationState == ReaderNarrationPlayer.State.COMPLETE ||
            narrationState == ReaderNarrationPlayer.State.ERROR) return
        val epoch = narrationGeneration
        narrationResumeJob?.cancel()
        narrationResumeJob = lifecycleScope.launch {
            kotlinx.coroutines.delay(180)
            if (epoch == narrationGeneration && !isNarrationHeldByOverlay()) {
                playCurrentNarration(force = true)
            }
        }
    }

    private fun playCurrentNarration(force: Boolean = false) {
        val data = narrationData ?: return
        if (!narrationEnabled || isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
            SyncService.authorizedSessionBook.value != bookId ||
            isNarrationHeldByOverlay() || !ReadingGateGuards.canEnterReader(readingControlCoordinator.currentState())) return
        val page = narrationPage ?: return
        val timeline = runCatching { ReaderNarrationTimeline.pageTimeline(data, page, narrationSources) }.getOrNull()
        val range = timeline?.range
        narrationTimeline = timeline
        narrationRange = range
        if (timeline == null || range == null) {
            clearNarrationHighlight()
            binding.narrationStatus.text = "本页无对应朗读"
            return
        }
        val file = narrationFile ?: return
        if (!force && narrationStartedGeneration == narrationGeneration) return
        val resumeAt = narrationResumePosition
        if (resumeAt != null && resumeAt >= range.endMs) {
            clearNarrationHighlight()
            narrationState = ReaderNarrationPlayer.State.COMPLETE; binding.narrationStatus.text = "本页已读完 · 点击重播"; return
        }
        val actual = range.copy(startMs = resumeAt?.coerceIn(range.startMs, range.endMs - 1) ?: range.startMs)
        narrationResumePosition = null
        narrationStartedGeneration = narrationGeneration
        val player = narrationPlayer ?: ReaderNarrationPlayer(
            context = this,
            onState = { state ->
                narrationState = state
                binding.narrationStatus.text = when (state) {
                    ReaderNarrationPlayer.State.LOADING -> "正在准备朗读…"
                    ReaderNarrationPlayer.State.PLAYING -> "朗读中 · 点击暂停"
                    ReaderNarrationPlayer.State.COMPLETE -> "本页已读完 · 点击重播"
                    ReaderNarrationPlayer.State.PAUSED -> "朗读已暂停 · 点击播放"
                    ReaderNarrationPlayer.State.ERROR -> "朗读暂不可用 · 点击重试"
                }
                when (state) {
                    ReaderNarrationPlayer.State.COMPLETE,
                    ReaderNarrationPlayer.State.ERROR -> clearNarrationHighlight()
                    ReaderNarrationPlayer.State.PAUSED -> {
                        if (narrationHighlight != null) renderNarrationHighlight(narrationHighlight, paused = true)
                    }
                    else -> Unit
                }
            },
            onPosition = { positionMs ->
                updateNarrationHighlight(positionMs)
            }
        ).also { narrationPlayer = it }
        player.play(file, actual)
    }

    private fun updateNarrationHighlight(positionMs: Long) {
        if (isFinishing || activeRenderMode != ReaderRenderMode.XHTML) return
        val timeline = narrationTimeline ?: return
        val next = ReaderNarrationTimeline.highlightAt(timeline, positionMs)
        if (next == narrationHighlight && !narrationHighlightPaused) return
        renderNarrationHighlight(next, paused = false)
    }

    private fun renderNarrationHighlight(highlight: NarrationHighlight?, paused: Boolean) {
        if (highlight == null) {
            clearNarrationHighlight()
            return
        }
        if (highlight == narrationHighlight && paused == narrationHighlightPaused) return
        narrationHighlight = highlight
        narrationHighlightPaused = paused
        if (activeRenderMode != ReaderRenderMode.XHTML || isFinishing) return
        val payload = JSONObject().apply {
            highlight.sentenceId?.let { put("sentenceId", it) }
            put("words", org.json.JSONArray().apply {
                highlight.words.forEach { key ->
                    put(org.json.JSONArray().put(key.chapterIndex).put(key.index))
                }
            })
            highlight.image?.let { img ->
                put("image", org.json.JSONArray().put(img.chapterIndex).put(img.index))
            }
            put("paused", paused)
        }
        binding.chapterWebView.evaluateJavascript(
            "window.__readbookNarrationHighlight && window.__readbookNarrationHighlight($payload)",
            null
        )
    }

    private fun clearNarrationHighlight() {
        val hadHighlight = narrationHighlight != null || narrationHighlightPaused
        narrationHighlight = null
        narrationHighlightPaused = false
        if (!hadHighlight || activeRenderMode != ReaderRenderMode.XHTML || isFinishing) return
        binding.chapterWebView.evaluateJavascript(
            "window.__readbookNarrationClear && window.__readbookNarrationClear()",
            null
        )
    }

    private fun loadBookmarks() {
        lifecycleScope.launch {
            bookRepository.getBookmarks(bookId).collect { bookmarkList ->
                bookmarks = bookmarkList
                updateBookmarkIndicator()
                renderBookmarksMenu()
            }
        }
    }

    private fun updateBookmarkIndicator() {
        val hasBookmark = bookmarks.any { it.pageNumber == currentPage }
        binding.bookmarkIndicator.visibility = if (hasBookmark) View.VISIBLE else View.INVISIBLE
    }

    private fun addBookmark() {
        lifecycleScope.launch {
            val hasBookmark = bookRepository.hasBookmark(bookId, currentPage)
            if (hasBookmark) {
                Toast.makeText(this@ReaderActivity, getString(com.readbook.tv.R.string.bookmark_exists), Toast.LENGTH_SHORT).show()
            } else {
                val preview = RestAutoBookmark.buildPreview(pageContent)
                bookRepository.addBookmark(bookId, currentPage, preview)
                Toast.makeText(this@ReaderActivity, getString(com.readbook.tv.R.string.bookmark_added), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun switchMenuTab(tab: MenuTab, requestFocus: Boolean = true) {
        activeMenuTab = tab
        binding.settingsPanel.visibility = if (tab == MenuTab.SETTINGS) View.VISIBLE else View.GONE
        binding.bookmarksPanel.visibility = if (tab == MenuTab.BOOKMARKS) View.VISIBLE else View.GONE
        updateMenuSelection()
        restartMenuAutoHide()

        if (tab == MenuTab.BOOKMARKS) {
            renderBookmarksMenu()
            if (requestFocus) {
                focusBookmarkContent()
            }
        } else if (requestFocus) {
            binding.fontSizeMedium.requestFocus()
        }
    }

    private fun renderBookmarksMenu() {
        if (!::binding.isInitialized) return

        binding.bookmarksList.removeAllViews()
        binding.emptyBookmarksText.visibility = if (bookmarks.isEmpty()) View.VISIBLE else View.GONE

        bookmarks.forEach { bookmark ->
            val itemBinding = ItemReaderBookmarkBinding.inflate(
                LayoutInflater.from(this),
                binding.bookmarksList,
                false
            )
            itemBinding.bookmarkJump.text = getString(
                com.readbook.tv.R.string.bookmark_page_label,
                bookmark.pageNumber,
                bookmark.previewText.orEmpty()
            )
            itemBinding.bookmarkJump.setOnClickListener {
                jumpToBookmark(bookmark)
            }
            itemBinding.bookmarkDelete.setOnClickListener {
                lifecycleScope.launch {
                    bookRepository.deleteBookmark(bookmark)
                }
                restartMenuAutoHide()
            }
            binding.bookmarksList.addView(itemBinding.root)
        }
    }

    private fun focusBookmarkContent() {
        val firstJumpButton = binding.bookmarksList.getChildAt(0)?.findViewById<View>(com.readbook.tv.R.id.bookmarkJump)
        (firstJumpButton ?: binding.tabBookmarks).requestFocus()
    }

    private fun jumpToBookmark(bookmark: Bookmark) {
        hideMenu()
        goToPage(bookmark.pageNumber)
    }

    private fun restartMenuAutoHide() {
        if (!isMenuVisible) return
        menuHandler.removeCallbacks(menuHideRunnable)
        menuHandler.postDelayed(menuHideRunnable, 5000)
    }

    private fun findChapterByServerPage(page: Int): Chapter? =
        chapters.firstOrNull { page in it.startPage..it.endPage }

    private fun mapServerPageToLocalIndex(chapter: Chapter, serverPage: Int, localPageCount: Int): Int {
        if (localPageCount <= 1) return 0
        val serverOffset = (serverPage - chapter.startPage).coerceIn(0, chapter.pageCount - 1)
        val ratio = if (chapter.pageCount <= 1) 0f else {
            serverOffset.toFloat() / (chapter.pageCount - 1).toFloat()
        }
        return (ratio * (localPageCount - 1)).roundToInt().coerceIn(0, localPageCount - 1)
    }

    private fun mapLocalIndexToServerPage(chapter: Chapter, localIndex: Int, localPageCount: Int): Int {
        if (localPageCount <= 1 || chapter.pageCount <= 1) return chapter.startPage
        val ratio = localIndex.toFloat() / (localPageCount - 1).toFloat()
        val serverOffset = (ratio * (chapter.pageCount - 1)).roundToInt()
        return (chapter.startPage + serverOffset).coerceIn(chapter.startPage, chapter.endPage)
    }

    private suspend fun saveLocalReaderPosition() {
        val chapterMeta = currentChapterMeta ?: return
        val printPosition = printedPages.positionAt(currentLocalPageIndex)
        getSharedPreferences(PREFS_READER_POSITION, MODE_PRIVATE)
            .edit()
            .putInt("book_${bookId}_print_page", printPosition?.page ?: -1)
            .putInt("book_${bookId}_print_part", printPosition?.part ?: 0)
            .putInt("book_${bookId}_server_page", currentPage)
            .putInt("book_${bookId}_chapter", chapterMeta.chapterIndex)
            .putInt("book_${bookId}_local_page", currentLocalPageIndex)
            .putString("book_${bookId}_render_mode", activeRenderMode.name)
            .apply()
    }

    private fun restoreLocalReaderPosition(chapter: Chapter): Boolean {
        val preferences = getSharedPreferences(PREFS_READER_POSITION, MODE_PRIVATE)
        val savedServerPage = preferences.getInt("book_${bookId}_server_page", -1)
        val savedChapter = preferences.getInt("book_${bookId}_chapter", -1)
        val savedLocalPage = preferences.getInt("book_${bookId}_local_page", -1)
        val savedRenderMode = preferences.getString("book_${bookId}_render_mode", ReaderRenderMode.NATIVE.name)
        if (savedRenderMode != activeRenderMode.name) return false
        if (savedServerPage != currentPage || savedChapter != chapter.chapterIndex || savedLocalPage < 0) {
            return false
        }
        // Older versions saved the index of the facing-page spread.
        val source = preferences.getInt("book_${bookId}_print_page", savedLocalPage * 2)
        val part = preferences.getInt("book_${bookId}_print_part", 0)
        currentLocalPageIndex = printedPages.screenFor(ReaderPrintPosition(source, part))
            ?: savedLocalPage.coerceIn(0, currentLocalPageCount() - 1)
        return true
    }

    private fun showLoadError(reason: String) {
        Log.e(TAG, "load failed: $reason, bookId=$bookId, serverPage=$currentPage, chapter=$currentChapter")
        binding.chapterWebView.visibility = View.GONE
        binding.nativeContentContainer.visibility = View.VISIBLE
        binding.pageContentStack.removeAllViews()
        val errorView = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            includeFontPadding = false
            setLineSpacing(0f, 1.38f)
            setTextColor(Color.parseColor(preferenceManager.theme.textColor))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, preferenceManager.fontSize.dp.toFloat())
            text = "加载内容失败"
        }
        binding.pageContentStack.addView(errorView)
        binding.contentText.visibility = View.GONE
        binding.loadingIndicator.visibility = View.GONE
    }

    private fun ensureReadingAllowedOrExit(): Boolean {
        return if (ReadingGateGuards.canEnterReader(readingControlCoordinator.currentState())) {
            true
        } else {
            closeReadingAndShowLock(readingControlCoordinator.currentState())
            false
        }
    }

    private fun closeReadingAndShowLock(state: ReadingGateState) {
        if (isNavigatingToLock || isFinishing) return
        if (ReadingGateGuards.canEnterReader(state)) return

        isNavigatingToLock = true
        prefetchJob?.cancel()
        narrationPlayer?.stop()
        lifecycleScope.launch {
            if (RestAutoBookmark.shouldCreateFor(state) && hasLoadedProgressState) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        bookRepository.addBookmarkLocal(
                            bookId = bookId,
                            pageNumber = currentPage,
                            previewText = RestAutoBookmark.buildPreview(pageContent)
                        )
                    }
                }.onFailure { error ->
                    Log.w(TAG, "自动添加休息书签失败: ${error.message}")
                }
            }

            SyncService.endSession(this@ReaderActivity)
            AntiAddictionService.stopTimer(this@ReaderActivity)
            startActivity(Intent(this@ReaderActivity, LockActivity::class.java))
            finish()
        }
    }

    override fun onNavigate(direction: com.readbook.tv.util.Direction): Boolean {
        Log.d(TAG, "onNavigate direction=$direction renderMode=$activeRenderMode localPage=$currentLocalPageIndex")
        if (isMenuVisible) return false
        return when (direction) {
            com.readbook.tv.util.Direction.UP -> {
                val currentReaderPage = if (activeRenderMode == ReaderRenderMode.NATIVE) {
                    currentChapterPages.getOrNull(currentLocalPageIndex)
                } else {
                    null
                }
                if (currentReaderPage?.allowsVerticalScroll == true) {
                    if (scrollImagePage(direction = -1)) {
                        true
                    } else {
                        previousPage()
                        true
                    }
                } else {
                    false
                }
            }
            com.readbook.tv.util.Direction.DOWN -> {
                val currentReaderPage = if (activeRenderMode == ReaderRenderMode.NATIVE) {
                    currentChapterPages.getOrNull(currentLocalPageIndex)
                } else {
                    null
                }
                if (currentReaderPage?.allowsVerticalScroll == true) {
                    if (scrollImagePage(direction = 1)) {
                        true
                    } else {
                        nextPage()
                        true
                    }
                } else {
                    false
                }
            }
            com.readbook.tv.util.Direction.LEFT -> {
                previousPage()
                true
            }
            com.readbook.tv.util.Direction.RIGHT -> {
                nextPage()
                true
            }
        }
    }

    private fun startWordSelection() {
        if (isMenuVisible) hideMenu()
        if (activeRenderMode == ReaderRenderMode.NATIVE) {
            selectingWords = true
            if (!nativeWords.move(0)) {
                selectingWords = false
                Toast.makeText(this, "本页没有可选的英文单词", Toast.LENGTH_SHORT).show()
                return
            }
            pauseNarration(keepHighlight = true)
            showWordSelectionHint()
            return
        }
        val anchor = activeNarrationSelectionAnchor()
        val pausedHighlight = anchor?.let { NarrationHighlight(sentenceId = it.sentenceId, words = it.words) }
        selectingWords = true
        pauseNarration(keepHighlight = true, highlightOverride = pausedHighlight)
        showWordSelectionHint()
        if (anchor != null) {
            selectNarrationWordOrFirst(anchor.words)
        } else {
            moveWordSelection(0)
        }
    }

    private fun selectNarrationWordOrFirst(words: List<NarrationKey>) {
        val keys = org.json.JSONArray().apply {
            words.forEach { key ->
                put(org.json.JSONArray().put(key.chapterIndex).put(key.index))
            }
        }
        binding.chapterWebView.evaluateJavascript(
            "window.__readbookWordSelectNarration && window.__readbookWordSelectNarration($keys)"
        ) { result ->
            if (result != "true" && selectingWords) {
                stopWordSelection()
                Toast.makeText(this, "本页没有可选的英文单词", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showWordSelectionHint() {
        binding.wordSelectionHint.text = "上下换行 · 左右选词或词组 · 确认查义 · 返回结束"
        binding.wordSelectionHint.visibility = View.VISIBLE
    }

    private fun moveWordSelection(delta: Int, vertical: Boolean = false) {
        if (activeRenderMode == ReaderRenderMode.NATIVE) {
            if (!nativeWords.move(delta, vertical)) {
                stopWordSelection()
                Toast.makeText(this, "本页没有可选的英文单词", Toast.LENGTH_SHORT).show()
            }
        } else {
            binding.chapterWebView.evaluateJavascript("window.__readbookWordMove && window.__readbookWordMove($delta, $vertical)") { result ->
                if (result != "true" && selectingWords) {
                    stopWordSelection()
                    Toast.makeText(this, "本页没有可选的英文单词", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun stopWordSelection(resumeNarration: Boolean = true) {
        val wasActive = isNarrationHeldByOverlay()
        selectingWords = false
        nativeWords.clearHighlight()
        binding.chapterWebView.evaluateJavascript("window.__readbookWordClear && window.__readbookWordClear()", null)
        binding.wordSelectionHint.visibility = View.GONE
        if (ReaderWordLookupNarration.shouldResumeAfterExit(
                wasActive = wasActive,
                selectingWords = selectingWords,
                lookupPopupVisible = binding.wordLookupPanel.visibility == View.VISIBLE,
                allowResume = resumeNarration,
                homeConfirmVisible = isHomeConfirmVisible()
            )
        ) {
            scheduleNarrationResume()
        }
    }

    private fun showWordLookup(selection: ReaderWordSelection) {
        if (!ensureReadingAllowedOrExit()) return
        val request = WordLookupRequest(UUID.randomUUID().toString(), bookId, currentPage,
            selection.word, selection.context, selection.selectionStart)
        lookupRequest = request
        performWordLookup(request)
    }

    private fun performWordLookup(request: WordLookupRequest) {
        pauseNarration(keepHighlight = true)
        lookupJob?.cancel()
        wordAudioJob?.cancel()
        wordAudioPlayer?.stop()
        val generation = ++lookupGeneration
        binding.wordLookupPanel.visibility = View.VISIBLE
        val displayWord = ReaderWords.display(request.word)
        binding.lookupWord.text = displayWord
        binding.lookupMeaning.text = "正在查询中文释义…"
        lookupCanRetry = false
        binding.lookupScroll.scrollTo(0, 0)
        binding.wordLookupPanel.requestFocus()
        playWordAudio(request, generation)
        lookupJob = lifecycleScope.launch {
            try {
                val result = bookRepository.lookupWord(request)
                if (generation != lookupGeneration) return@launch
                binding.lookupWord.text = if (result.lemma != null && !result.lemma.equals(displayWord, true))
                    "${displayWord}  ·  ${result.lemma}" else displayWord
                binding.lookupMeaning.text = listOf(result.meaning, result.details.orEmpty())
                    .filter { it.isNotBlank() }.distinct().joinToString("\n\n")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation != lookupGeneration) return@launch
                binding.lookupMeaning.text = "暂时无法查询\n点击或按确认键重试"
                lookupCanRetry = true
            }
        }
    }

    private fun dismissWordLookup(resumeNarration: Boolean = true) {
        val wasActive = isNarrationHeldByOverlay()
        val started = SystemClock.uptimeMillis()
        ++lookupGeneration
        binding.wordLookupPanel.visibility = View.GONE
        lookupJob?.cancel()
        wordAudioJob?.cancel()
        wordAudioPlayer?.stop()
        lookupRequest = null
        binding.root.requestFocus()
        if (ReaderWordLookupNarration.shouldResumeAfterExit(
                wasActive = wasActive,
                selectingWords = selectingWords,
                lookupPopupVisible = binding.wordLookupPanel.visibility == View.VISIBLE,
                allowResume = resumeNarration,
                homeConfirmVisible = isHomeConfirmVisible()
            )
        ) {
            scheduleNarrationResume()
        }
        if (com.readbook.tv.BuildConfig.DEBUG) Log.i("ReaderInputTiming", "popup dismissed elapsed=${SystemClock.uptimeMillis() - started}")
    }

    private fun showHomeConfirm() {
        if (isHomeConfirmVisible()) return
        if (isMenuVisible) hideMenu()
        pauseNarration(keepHighlight = true)
        wordAudioJob?.cancel()
        wordAudioPlayer?.stop()
        binding.homeConfirmOverlay.visibility = View.VISIBLE
        binding.homeConfirmOverlay.bringToFront()
        binding.homeConfirmStay.requestFocus()
    }

    private fun dismissHomeConfirm(resumeNarration: Boolean = true) {
        val wasActive = isNarrationHeldByOverlay()
        binding.homeConfirmOverlay.visibility = View.GONE
        if (binding.wordLookupPanel.visibility == View.VISIBLE) {
            binding.wordLookupPanel.requestFocus()
        } else {
            binding.root.requestFocus()
        }
        if (ReaderWordLookupNarration.shouldResumeAfterExit(
                wasActive = wasActive,
                selectingWords = selectingWords,
                lookupPopupVisible = binding.wordLookupPanel.visibility == View.VISIBLE,
                allowResume = resumeNarration,
                homeConfirmVisible = isHomeConfirmVisible()
            )
        ) {
            scheduleNarrationResume()
        }
    }

    private fun confirmReturnHome() {
        dismissHomeConfirm(resumeNarration = false)
        narrationPlayer?.stop()
        wordAudioJob?.cancel()
        wordAudioPlayer?.stop()
        homeLauncherAction()
    }

    private fun launchTvHome() {
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(homeIntent) }
            .onFailure { Log.w(TAG, "failed to open launcher: ${it.message}") }
    }

    private fun playWordAudio(request: WordLookupRequest, generation: Int) {
        wordAudioJob = lifecycleScope.launch {
            var pendingFile: File? = null
            try {
                val data = bookRepository.getWordAudio(request.bookId, request.word)
                val file = withContext(Dispatchers.IO) {
                    require(data.audio.length <= 1_400_000)
                    val bytes = Base64.decode(data.audio, Base64.DEFAULT)
                    require(ReaderAudioValidation.matches(request.word, data, bytes))
                    File.createTempFile("reader-word-", ".mp3", cacheDir).also {
                        pendingFile = it
                        it.writeBytes(bytes)
                    }
                }
                if (generation != lookupGeneration || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
                val player = wordAudioPlayer ?: ReaderWordAudioPlayer(this@ReaderActivity) {
                    Toast.makeText(this@ReaderActivity, "英文发音暂不可用", Toast.LENGTH_SHORT).show()
                }.also { wordAudioPlayer = it }
                player.play(file)
                pendingFile = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation == lookupGeneration && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    Toast.makeText(this@ReaderActivity, "英文发音暂不可用", Toast.LENGTH_SHORT).show()
                }
            } finally {
                pendingFile?.delete()
            }
        }
    }

    override fun onConfirm(): Boolean {
        startWordSelection()
        return true
    }

    override fun onLongPress(): Boolean {
        addBookmark()
        return true
    }

    override fun onBack(): Boolean {
        if (isMenuVisible) {
            hideMenu()
            return true
        }
        narrationPlayer?.stop()
        finish()
        return true
    }

    override fun onMenu(): Boolean {
        toggleMenu()
        return true
    }

    override fun onFastPageChange(direction: com.readbook.tv.util.PageDirection): Boolean {
        when (direction) {
            com.readbook.tv.util.PageDirection.NEXT -> goToPage(currentPage + 10)
            com.readbook.tv.util.PageDirection.PREVIOUS -> goToPage(currentPage - 10)
        }
        return true
    }
}
