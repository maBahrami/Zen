package com.mabahrami.margin

import android.app.AlertDialog
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.widget.PopupWindow
import android.content.res.ColorStateList
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "Margin"
        private val COLORS = intArrayOf(
            0xFF000000.toInt(), // black
            0xFF1E5BD8.toInt(), // blue
            0xFFD32F2F.toInt(), // red
            0xFF2E7D32.toInt(), // green
            0xFFEF6C00.toInt(), // orange
            0xFF7B1FA2.toInt(), // purple
            0xFFFFD60A.toInt(), // yellow
        )
        private const val YELLOW = 0xFFFFD60A.toInt()

        // Apple-style dark palette
        private const val BG = 0xFF000000.toInt()           // window / title bar
        private const val SURFACE = 0xFF1C1C1E.toInt()      // floating bars
        private const val SURFACE2 = 0xFF2C2C2E.toInt()     // active tab, pressed
        private const val SEPARATOR = 0xFF38383A.toInt()
        private const val TEXT = 0xFFFFFFFF.toInt()
        private const val TEXT_DIM = 0xFF8E8E93.toInt()
        /** Eraser sizes on the slider (radius 4 .. 40 dp). */
        private const val ERASER_STOPS = 37
        private const val ACCENT = 0xFF0A84FF.toInt()       // systemBlue

        /** Widest a popup menu gets (dp); longer names are shortened in the middle. */
        private const val MENU_MAX_W = 380
    }

    private val docs = ArrayList<Doc>()
    private var active: Doc? = null

    /** The active side's canvas (the only one when not side by side). Pen bar, menus and Undo act on it. */
    private lateinit var pdfView: PdfView
    /** Left (or only) canvas and right canvas; the right one is shown only side by side. */
    private lateinit var paneA: PdfView
    private lateinit var paneB: PdfView
    private lateinit var splitHandle: View
    /** Two documents side by side. */
    private var split = false
    /** Width share of the left side (0.2 .. 0.8). */
    private var splitRatio = 0.5f
    private lateinit var tabBar: LinearLayout
    private lateinit var tabScroll: HorizontalScrollView
    private lateinit var tabCount: TextView
    private lateinit var penBtn: ImageView
    private lateinit var eraserBtn: ImageView
    private lateinit var hlBtn: ImageView
    private lateinit var lassoBtn: ImageView
    private lateinit var lassoBar: LinearLayout
    /** Current tool is the highlighter (pen and highlighter each remember their own colour and width). */
    private var hlMode = false
    private lateinit var undoBtn: ImageView
    private lateinit var redoBtn: ImageView
    private lateinit var pagesBtn: ImageView
    private lateinit var insertBtn: ImageView
    private lateinit var selBar: LinearLayout
    private lateinit var lockBtn: TextView
    private lateinit var layerBtn: TextView
    /** Image menu items hidden while the image is locked. */
    private val unlockedOnlyItems = ArrayList<View>()
    private lateinit var pressAnchor: View
    private lateinit var pagesPanel: PagesPanel
    private lateinit var pageBadge: TextView
    /** Magnifier next to the page counter: tap to lock / unlock the zoom of the file. */
    private lateinit var zoomBtn: ImageView
    /** "Closed … · Undo" bar shown for a few seconds after a tab is closed. */
    private lateinit var undoBar: LinearLayout
    private lateinit var undoText: TextView
    private val hideUndo = Runnable { hideUndoBar() }
    private lateinit var pagesPanelDivider: View
    /** Where the next inserted image goes (set by the long-press menu), or null for screen centre. */
    private var pendingPlace: PlacePoint? = null
    /** Page index to insert a PDF after (long-press menu), or -1 for the current page. */
    private var insertAfterIndex = -1
    private lateinit var widthLabel: TextView
    private lateinit var widthSeek: SeekBar
    private lateinit var widthTrack: WidthTrack
    private lateinit var titleBar: View
    /** The row of pills inside the floating top bar. */
    private lateinit var topBarRow: View
    /** Holder of the floating pen toolbar (sits just below the top bar). */
    private lateinit var paletteBox: View
    private var topInsetPx = -1
    private lateinit var titleDivider: View
    private val focusOnlyViews = ArrayList<View>()
    /** Focus mode: 0 = off, 1 = status bar hidden, 2 = status bar, navigation bar and top bar hidden. */
    private var focusLevel = 0
    private lateinit var focusBtn: ImageView
    private lateinit var darkBtn: ImageView
    private val swatches = ArrayList<Pair<Int, View>>()
    private lateinit var prefs: SharedPreferences
    private val shownUnsaved = HashMap<String, Boolean>()

    // One thread owns all PdfRenderer work; one thread does all state writes (keeps them ordered).
    private val renderExec = Executors.newSingleThreadExecutor()
    private val renderDispatcher = renderExec.asCoroutineDispatcher()
    private val ioExec = Executors.newSingleThreadExecutor()
    /** Runs on the state-writing thread, so it comes after writes already queued there. */
    private val ioDispatcher = ioExec.asCoroutineDispatcher()
    private val main = Handler(Looper.getMainLooper())

    private val dirtyDocs = LinkedHashSet<Doc>()
    private val flushRunnable = Runnable { flushSaves() }
    private var pendingSaveId: String? = null
    private var pendingExportId: String? = null
    /** Pages to export (select mode), or null for the whole document. */
    private var pendingExportPages: List<Page>? = null
    /** The app was restarted while the picker was open for a page export: the choice is gone. */
    private var pendingExportPagesLost = false
    private var pendingInsertId: String? = null
    private var pendingCameraPath: String? = null

    /**
     * The open tabs have been read back after the app started. Until then, results from the system windows
     * (a file picked to save into, a photo taken…) wait: after Android closed Zen in the background, they can
     * arrive before the tab they belong to is open again, and must not be dropped.
     */
    private var restored = false
    private val afterRestore = ArrayList<() -> Unit>()
    private fun whenRestored(f: () -> Unit) {
        if (restored) f() else afterRestore.add(f)
    }

    private val openLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) whenRestored { importAll(uris, fromPicker = true) }
        }

    /** The file picker for PDFs, starting in a given folder (a favourite). */
    private class OpenPdfsIn : androidx.activity.result.contract.ActivityResultContract<Uri?, List<Uri>>() {
        override fun createIntent(context: android.content.Context, input: Uri?): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf"))
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                if (input != null) putExtra(DocumentsContract.EXTRA_INITIAL_URI, input)
            }

        override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
            if (resultCode != android.app.Activity.RESULT_OK || intent == null) return emptyList()
            val out = ArrayList<Uri>()
            val clip = intent.clipData
            if (clip != null) {
                for (k in 0 until clip.itemCount) clip.getItemAt(k).uri?.let { out.add(it) }
            } else {
                intent.data?.let { out.add(it) }
            }
            return out
        }
    }

    private val openInFolderLauncher =
        registerForActivityResult(OpenPdfsIn()) { uris ->
            if (uris.isNotEmpty()) whenRestored { importAll(uris, fromPicker = true) }
        }

    /** Picks a folder to add to the favourites. */
    private val pickFavoriteLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) addFavoriteFolder(uri)
        }

    /** The save button in the top bar (where the folder menu for "Save as new file" opens). */
    private var saveBtnView: View? = null

    /** "Save as new file": the system save window, starting in a chosen folder if there is one. */
    private class CreatePdfAt : androidx.activity.result.contract.ActivityResultContract<Pair<String, Uri?>, Uri?>() {
        override fun createIntent(context: android.content.Context, input: Pair<String, Uri?>): Intent =
            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/pdf"
                putExtra(Intent.EXTRA_TITLE, input.first)
                input.second?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
            }

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
            if (resultCode == android.app.Activity.RESULT_OK) intent?.data else null
    }

    private val saveLauncher =
        registerForActivityResult(CreatePdfAt()) { uri -> whenRestored {
            val d = docs.firstOrNull { it.id == pendingSaveId }
            pendingSaveId = null
            if (uri != null && d != null) {
                keepWriteAccess(uri)
                writeDoc(d, uri, isSave = true, fromPicker = true)
            } else if (d != null) closeAfterSave.remove(d.id) // no place chosen: the tab stays open
        } }

    private val pickImageLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> whenRestored {
            val d = docs.firstOrNull { it.id == pendingInsertId }
            pendingInsertId = null
            if (uri != null && d != null) insertImage(d, { contentResolver.openInputStream(uri) }, cropAfter = false)
        } }

    private val takePhotoLauncher =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { ok -> whenRestored {
            val d = docs.firstOrNull { it.id == pendingInsertId }
            val path = pendingCameraPath
            pendingInsertId = null
            pendingCameraPath = null
            if (ok && d != null && path != null) {
                val f = File(path)
                insertImage(d, { if (f.exists()) f.inputStream() else null }, cropAfter = true, cleanup = f)
            } else if (path != null) {
                File(path).delete()
            }
        } }

    private val pickPdfLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> whenRestored {
            val d = docs.firstOrNull { it.id == pendingInsertId }
            pendingInsertId = null
            if (uri != null && d != null) insertPdf(d, uri)
        } }

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri -> whenRestored {
            val d = docs.firstOrNull { it.id == pendingExportId }
            pendingExportId = null
            val only = pendingExportPages
            val lost = pendingExportPagesLost
            pendingExportPages = null
            pendingExportPagesLost = false
            if (uri != null && d != null) {
                // never export the whole document when only some pages were chosen
                if (lost) toast("The page selection was lost · select the pages and export again")
                else writeDoc(d, uri, isSave = false, fromPicker = true, only = only)
            }
        } }

    // ======================= lifecycle =======================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.statusBarColor = BG
        @Suppress("DEPRECATION")
        window.navigationBarColor = BG
        prefs = getSharedPreferences("settings", MODE_PRIVATE)
        pendingSaveId = savedInstanceState?.getString("pendingSave")
        pendingExportId = savedInstanceState?.getString("pendingExport")
        pendingExportPagesLost = savedInstanceState?.getBoolean("pendingExportSel", false) == true
        pendingInsertId = savedInstanceState?.getString("pendingInsert")
        pendingCameraPath = savedInstanceState?.getString("pendingCamera")
        paneA = makePane()
        paneB = makePane()
        prefs.getFloat("eraser_dp", 14f).coerceIn(4f, 40f).let { paneA.eraserDp = it; paneB.eraserDp = it }
        pdfView = paneA
        splitRatio = prefs.getFloat("split_ratio", 0.5f).coerceIn(0.2f, 0.8f)
        Dark.setStyle(prefs.getInt("dark_style", 0))
        setContentView(buildUi())
        // keep the last few images that pass through the clipboard (screenshots from the Mac and others)
        try {
            getSystemService(ClipboardManager::class.java)?.addPrimaryClipChangedListener(clipListener)
        } catch (e: Exception) {
        }
        loadTool()
        // "focus" (on/off) is the setting from v1.0: on meant everything hidden
        val savedFocus = prefs.getInt("focus_level", if (prefs.getBoolean("focus", false)) 2 else 0)
        setFocusLevel(savedFocus) // the status bar is always hidden now (level 1 at least)
        restoreSession(if (savedInstanceState == null) intent else null)
        ioExec.execute {
            try {
                Store.purgeTrash(applicationContext)
            } catch (e: Exception) {
                Log.w(TAG, "purge", e)
            }
        }
    }

    /**
     * One canvas. Both sides share these callbacks; anything that drives the bars, menus or page counter
     * only listens to the active side (the other side just keeps its document's autosave going).
     */
    private fun makePane(): PdfView {
        val v = PdfView(this, renderExec)
        v.onTouchStart = { pane ->
            hideSwapButton()
            if (split && pane !== pdfView) switchPane(pane)
        }
        v.onChange = { d ->
            markDirty(d)
            if (v === pdfView) {
                updateButtons()
                if (pagesPanel.visibility == View.VISIBLE) pagesPanel.refresh()
                updatePageBadge()
            }
        }
        v.onSelection = { item -> if (v === pdfView) updateSelBar(item) }
        v.onPenButtonClick = { x, y ->
            if (v !== pdfView && split) switchPane(v)
            if (v === pdfView) showPenWheel(v, x, y)
        }
        v.onLongPressPage = { x, y, pt -> if (v === pdfView) showPageMenu(x + v.left, y, pt) }
        v.onSelectionRect = { l, t, r, b -> if (v === pdfView) placeSelBar(l, t, r, b) }
        v.onLassoRect = { r ->
            if (v === pdfView) {
                if (r == null) popOut(lassoBar)
                else {
                    popIn(lassoBar)
                    placeBar(lassoBar, r.left, r.top, r.right, r.bottom)
                }
            }
        }
        v.onAddPageBetween = { at -> if (v === pdfView && active != null) askNewPage(at) }
        v.onSidePlus = { _, _ -> if (v === pdfView && active != null) showMargins() }
        v.onPullAddPage = { atStart, plusX, plusY ->
            if (v === pdfView) active?.let {
                // the New page window grows out of the "+" (not out of where the finger first touched)
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                lastTouchX = loc[0] + plusX
                lastTouchY = loc[1] + plusY
                askNewPage(if (atStart) 0 else it.pageCount, likeDoc = true)
            }
        }
        // (older versions only had left / right)
        v.fastSide = prefs.getInt("fast_side", if (prefs.getBoolean("fast_left", false)) PdfView.FAST_LEFT else PdfView.FAST_RIGHT)
        v.onFastScrollTap = { x, y -> if (v === pdfView) showFastScrollMenu(v, x, y) }
        v.onZoomLocked = { if (v === pdfView) zoomLockedHint() }
        v.onCurrentPage = { i ->
            v.doc?.let { rememberPage(it, i) }
            if (v === pdfView) {
                if (pagesPanel.visibility == View.VISIBLE) pagesPanel.setCurrent(i)
                updatePageBadge(i)
            }
        }
        return v
    }

    /** Tap on the fast-scroll handle: offer to move it to the other side of the window. */
    private fun showFastScrollMenu(v: PdfView, x: Float, y: Float) {
        pressAnchor.translationX = v.left + x
        pressAnchor.translationY = y
        val side = v.fastSide
        fun choose(newSide: Int) {
            prefs.edit().putInt("fast_side", newSide).remove("fast_left").apply()
            paneA.fastSide = newSide
            paneB.fastSide = newSide
            pdfView.flashFastScroll() // show it in its new place
        }
        val items = ArrayList<GItem>()
        if (side != PdfView.FAST_LEFT) items.add(GItem("Scroll bar on the left side") { choose(PdfView.FAST_LEFT) })
        if (side != PdfView.FAST_RIGHT) items.add(GItem("Scroll bar on the right side") { choose(PdfView.FAST_RIGHT) })
        if (side != PdfView.FAST_BOTH) items.add(GItem("Scroll bar on both sides") { choose(PdfView.FAST_BOTH) })
        showGenieMenu(pressAnchor, items)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        whenRestored { handleIntent(intent) } // a file opened from another app while the tabs are still loading
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingSave", pendingSaveId)
        outState.putString("pendingExport", pendingExportId)
        outState.putBoolean("pendingExportSel", pendingExportPages != null || pendingExportPagesLost)
        outState.putString("pendingInsert", pendingInsertId)
        outState.putString("pendingCamera", pendingCameraPath)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(saveLastPages)
        saveLastPages.run() // where you are in each document
        // Save working state (incl. viewport) and wait briefly so nothing is lost if the app is killed.
        dirtyDocs.addAll(docs)
        main.removeCallbacks(flushRunnable)
        val f = flushSaves()
        saveSession()
        try {
            f?.get(2, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "save wait", e)
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // out of sight (a picker, Drive, another app): keep the most recent pages so coming back is quick;
        // only real memory pressure clears everything
        val all = level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (all || level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            paneA.trimCache(all)
            paneB.trimCache(all)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            getSystemService(ClipboardManager::class.java)?.removePrimaryClipChangedListener(clipListener)
        } catch (e: Exception) {
        }
        main.removeCallbacks(flushRunnable)
        val all = ArrayList(docs)
        paneA.release()
        paneB.release()
        renderExec.execute { for (d in all) d.closeRenderer() }
        renderExec.shutdown()
        ioExec.shutdown()
    }

    // ======================= UI =======================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun rounded(fill: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
    }

    private fun oval(fill: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
    }

    /** Soft round touch highlight, like iOS. */
    private fun ripple(content: Drawable? = null): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), content, oval(Color.WHITE))

    /** Text pill (used in dialogs and the crop screen). */
    private fun button(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        setTextColor(TEXT)
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(8), dp(16), dp(8))
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), rounded(SURFACE2, 18), null)
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** Line-icon button, 40dp touch target. */
    private fun iconButton(icon: Int, desc: String, onClick: () -> Unit): ImageView = ImageView(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(TEXT)
        contentDescription = desc
        tooltipText = desc
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = ripple()
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** Glass-like floating surface: translucent dark with a hairline light edge. */
    private fun glass(radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(0xEB1C1C1E.toInt())
        setStroke(1, 0x26FFFFFF)
    }

    private fun setToolSelected(v: ImageView, on: Boolean) {
        v.background = if (on) ripple(oval(0x330A84FF)) else ripple()
        v.imageTintList = ColorStateList.valueOf(if (on) ACCENT else TEXT)
    }

    private fun iconLp(startDp: Int = 0, size: Int = 38) = LinearLayout.LayoutParams(dp(size), dp(size)).apply { marginStart = dp(startDp) }

    /** Title-bar icon: 36dp target, 18dp glyph, soft white. */
    private fun barIcon(icon: Int, desc: String, onClick: () -> Unit): ImageView =
        iconButton(icon, desc, onClick).apply {
            setPadding(dp(9), dp(9), dp(9), dp(9))
            imageTintList = ColorStateList.valueOf(0xFFD1D1D6.toInt())
        }

    private fun barLp(startDp: Int = 0) = iconLp(startDp, 36)

    /** Compact buttons for the floating pen bar. */
    private fun palLp(startDp: Int = 0) = iconLp(startDp, 34)

    private fun palDivider(): LinearLayout.LayoutParams = LinearLayout.LayoutParams(1, dp(16)).apply { marginStart = dp(8); marginEnd = dp(8) }

    private fun lp(startDp: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { marginStart = dp(startDp) }

    private fun divider(): View = View(this).apply { setBackgroundColor(SEPARATOR) }

    private fun buildUi(): View {
        // the pages fill the window; the top bar floats over them
        val root = FrameLayout(this).apply {
            setBackgroundColor(BG)
        }

        // ---- top bar (like macOS Preview): groups of buttons in rounded pills, floating over the pages ----
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        topBarRow = bar
        fun pill(vararg views: View): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = glass(20)
            elevation = dp(3).toFloat()
            // narrow buttons side by side keep the pills short (the glyph stays 18dp)
            for (v in views) {
                v.setPadding(dp(7), dp(9), dp(7), dp(9))
                addView(v, LinearLayout.LayoutParams(dp(32), dp(36)))
            }
        }
        fun pillLp(startDp: Int) = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(startDp) }
        // Open and New note
        lateinit var openBtn: ImageView
        openBtn = barIcon(R.drawable.ic_open, "Open") { showOpenMenu(openBtn) }
        bar.addView(pill(openBtn, barIcon(R.drawable.ic_new, "New note") { askNewNote() }), pillLp(0))
        // the tabs, with a dim vertical line between files. The lines are drawn, not views, so each tab stays
        // one child of the bar (the reordering and scrolling code counts on that). None next to the active tab
        // (its pill already sets it apart), and none while a tab is being dragged.
        val sepPaint = android.graphics.Paint().apply { color = 0x2EFFFFFF }
        tabBar = object : LinearLayout(this) {
            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                super.dispatchDraw(canvas)
                if (draggingTab != null) return
                val activeAt = tabUnits().indexOfFirst { u -> u.any { it === active } }
                val h = dp(14).toFloat()
                for (k in 1 until childCount) {
                    if (k == activeAt || k - 1 == activeAt) continue
                    val prev = getChildAt(k - 1)
                    val x = ((prev.right + getChildAt(k).left) / 2).toFloat()
                    val cy = height / 2f
                    canvas.drawRect(x, cy - h / 2f, x + 1f, cy + h / 2f, sepPaint)
                }
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setWillNotDraw(false)
        }
        tabScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            // fade the edges so it's clear there are more tabs to scroll to
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(28))
            addView(tabBar)
        }
        // count of open tabs; tap for a list with full names
        tabCount = TextView(this).apply {
            textSize = 12f
            setTextColor(TEXT)
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minWidth = dp(26)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
                GradientDrawable().apply { cornerRadius = dp(7).toFloat(); setStroke(dp(1), 0xFF8E8E93.toInt()) }, null)
            contentDescription = "All open tabs"
            isClickable = true
            visibility = View.GONE
            setOnClickListener { v -> showTabList(v) }
        }
        // tab counter and tabs in one long pill; it takes the space between the other pills, so its
        // length stays the same however many tabs are open (the tabs scroll inside it)
        val tabPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), 0, dp(5), 0)
            background = glass(20)
            elevation = dp(3).toFloat()
        }
        tabPill.addView(tabCount, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)).apply {
            marginStart = dp(2); marginEnd = dp(4)
        })
        tabPill.addView(tabScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(tabPill, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
            marginStart = dp(10); marginEnd = dp(10)
        })
        insertBtn = barIcon(R.drawable.ic_plus, "Insert") { showInsertMenu(insertBtn) }
        pagesBtn = barIcon(R.drawable.ic_pages, "Pages") { togglePages() }
        // page tools
        bar.addView(pill(barIcon(R.drawable.ic_search, "Search") { toggleSearch() }, pagesBtn,
            barIcon(R.drawable.ic_margins, "Margins") { showMargins() }, insertBtn).also { homeHides.add(it) }, pillLp(0))
        // file & view
        lateinit var saveBtn: ImageView
        saveBtn = barIcon(R.drawable.ic_save, "Save or export") { showSaveMenu(saveBtn) }
        saveBtnView = saveBtn
        focusBtn = barIcon(R.drawable.ic_focus, "Focus mode") { setFocusLevel(2) }
        bar.addView(pill(saveBtn, barIcon(R.drawable.ic_share, "Share") { active?.let { share(it) } }).also { homeHides.add(it) }, pillLp(10))
        // view: focus mode and the light / dark view of the open document, at the far right
        darkBtn = barIcon(R.drawable.ic_dark, "Dark view (hold for styles)") { toggleDark() }
        darkBtn.setOnLongClickListener { showDarkStyles(darkBtn); true }
        bar.addView(pill(focusBtn, darkBtn).also { homeHides.add(it) }, pillLp(10))
        // a soft fade from the window colour behind the bar keeps it readable over the pages scrolling underneath;
        // the area itself takes no touches, so the pages under the fade can still be used
        val topArea = FrameLayout(this).apply {
            this@MainActivity.titleBar = this
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xF2000000.toInt(), 0xB3000000.toInt(), 0x00000000))
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8), dp(6), dp(8), dp(16))
            addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        bar.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (bottom != oldBottom) bar.post { updateTopInset() }
        }
        titleDivider = View(this)

        // ---- canvas with floating tool palette and image bar ----
        val stage = FrameLayout(this)
        stageView = stage
        // two canvases side by side (the right one and the handle only when two documents are shown)
        val paneRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        paneRow.addView(paneA, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        splitHandle = makeSplitHandle(paneRow).apply { visibility = View.GONE }
        paneRow.addView(splitHandle, LinearLayout.LayoutParams(dp(14), ViewGroup.LayoutParams.MATCH_PARENT))
        paneB.visibility = View.GONE
        paneRow.addView(paneB, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        stage.addView(paneRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        paneRowView = paneRow
        pressAnchor = View(this)
        stage.addView(pressAnchor, FrameLayout.LayoutParams(dp(1), dp(1), Gravity.TOP or Gravity.START))

        val palette = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = glass(20)
            elevation = dp(6).toFloat()
            // the selected colour is taller than the colour strip: let it show beyond the strip
            clipChildren = false
        }
        // shown only in focus mode, when the top bar is hidden
        lateinit var fInsert: ImageView
        lateinit var fPages: ImageView
        fInsert = iconButton(R.drawable.ic_plus, "Insert") { showInsertMenu(fInsert) }
        fPages = iconButton(R.drawable.ic_pages, "Pages") { togglePages() }
        lateinit var fSave: ImageView
        fSave = iconButton(R.drawable.ic_save, "Save or export") { showSaveMenu(fSave) }

        penBtn = iconButton(R.drawable.ic_pen, "Pen (tap again for line style)") {
            // first tap selects the pen (leaving eraser / lasso / highlighter); a second tap opens line styles
            if (pdfView.eraserMode || pdfView.lassoMode || hlMode) setTool(false) else showPenStyleMenu()
        }
        hlBtn = iconButton(R.drawable.ic_highlighter, "Highlighter (tap again for straight / free)") {
            if (hlMode && !pdfView.eraserMode && !pdfView.lassoMode) showHighlighterMenu() else setTool(true)
        }
        eraserBtn = iconButton(R.drawable.ic_eraser, "Eraser (or hold the S Pen button)") { setEraser(true) }
        palette.addView(penBtn, palLp())
        palette.addView(hlBtn, palLp(1))
        palette.addView(eraserBtn, palLp(1))
        lassoBtn = iconButton(R.drawable.ic_lasso, "Select (lasso)") { setLasso(!pdfView.lassoMode) }
        palette.addView(lassoBtn, palLp(1))
        palette.addView(divider(), palDivider())
        // colours: one continuous strip of rectangles, rounded at the ends
        // the strip isn't clipped, so the selected colour can stand out a little (its ends are rounded per swatch)
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        for ((k, c) in COLORS.withIndex()) {
            val v = View(this)
            // first tap: the shade this slot shows; tapping the colour in use again: all its shades
            v.setOnClickListener {
                if (familyOf(pdfView.penColor) == c && !pdfView.eraserMode && !pdfView.lassoMode) showShades(v.parent as? View ?: v)
                else setColor(slotColor(k))
            }
            swatches.add(c to v)
            strip.addView(v, LinearLayout.LayoutParams(dp(24), dp(28)))
        }
        palette.addView(strip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        palette.addView(divider(), palDivider())
        palette.addView(holdRepeat(iconButton(R.drawable.ic_minus, "Thinner") { }) { stepWidth(-1) }, LinearLayout.LayoutParams(dp(28), dp(34)))
        val seek = SeekBar(this).apply {
            max = 39 // pen: 40 stops (0.25 .. 10 pt); setTool() sets the highlighter's own count
            setPadding(dp(11), dp(10), dp(11), dp(10))
            // keep the sideways-scrolling toolbar from stealing the drag
            setOnTouchListener { v, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
            // a wedge track (thin to thick) filled in the current colour, and a plain white disc as the thumb
            widthTrack = WidthTrack(resources.displayMetrics.density)
            progressDrawable = widthTrack
            minHeight = widthTrack.intrinsicHeight
            maxHeight = widthTrack.intrinsicHeight
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(1, 0x40000000)
                setSize(dp(20), dp(20))
            }
            thumbOffset = dp(10)
            splitTrack = false
            // the theme's tints would recolour both drawings, so clear them
            progressTintList = null
            thumbTintList = null
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (fromUser) {
                        if (pdfView.eraserMode) setEraserSize(eraserAt(p)) else setWidth(widthAt(p))
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        seek.progress = ((prefs.getFloat("width", 1.5f) / 0.25f).roundToInt() - 1).coerceIn(0, 39)
        widthSeek = seek
        palette.addView(seek, LinearLayout.LayoutParams(dp(140), ViewGroup.LayoutParams.WRAP_CONTENT))
        palette.addView(holdRepeat(iconButton(R.drawable.ic_plus, "Thicker") { }) { stepWidth(1) }, LinearLayout.LayoutParams(dp(28), dp(34)))
        widthLabel = TextView(this).apply {
            textSize = 11f
            setTextColor(TEXT_DIM)
            minWidth = dp(26)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        palette.addView(widthLabel, lp(0))
        palette.addView(divider(), palDivider())
        undoBtn = iconButton(R.drawable.ic_undo, "Undo") { pdfView.undo() }
        redoBtn = iconButton(R.drawable.ic_redo, "Redo") { pdfView.redo() }
        palette.addView(undoBtn, palLp())
        palette.addView(redoBtn, palLp())
        // focus mode only, next to the pen toolbar: a pill with Insert · Pages · Save, then Exit on its own
        val fExit = iconButton(R.drawable.ic_unfocus, "Exit focus mode") { setFocusLevel(1) }
        fun focusPill(vararg views: View): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
            background = glass(20)
            elevation = dp(6).toFloat()
            for ((k, v) in views.withIndex()) addView(v, palLp(if (k == 0) 0 else 1))
        }
        val pagePill = focusPill(fInsert, fPages, fSave)
        val exitPill = focusPill(fExit).apply { setPadding(dp(2), dp(2), dp(2), dp(2)); gravity = Gravity.CENTER }
        val paletteRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            addView(palette)
            // the extra pills take the pen toolbar's height, so all three are equally thick
            addView(pagePill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { marginStart = dp(10) })
            addView(exitPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { marginStart = dp(10) })
        }
        // Exit is a circle: as wide as it is tall
        palette.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) exitPill.post { exitPill.minimumWidth = bottom - top; exitPill.requestLayout() }
        }
        focusOnlyViews.addAll(listOf(pagePill, exitPill))
        for (v in focusOnlyViews) v.visibility = View.GONE
        val paletteScroll = HorizontalScrollView(this).apply {
            paletteBox = this
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(12), dp(8), dp(12), dp(12)) // room for the shadow
            addView(paletteRow)
        }
        stage.addView(paletteScroll, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ))
        stage.addView(buildSearchBar(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply { marginEnd = dp(12); topMargin = dp(60) })

        // iOS-style edit menu for the selected image: text items with thin separators
        selBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glass(12)
            elevation = dp(10).toFloat()
            clipToOutline = true
            visibility = View.GONE
        }
        fun menuItem(label: String, color: Int = TEXT, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(color)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, rounded(Color.WHITE, 0))
            isClickable = true
            setOnClickListener { onClick() }
        }
        fun sep() = divider()
        // a locked image's menu shows only Unlock and Copy; the rest is listed in unlockedOnly
        fun bar(v: View, unlockedOnly: Boolean = false, isSep: Boolean = false) {
            if (isSep) selBar.addView(v, LinearLayout.LayoutParams(1, dp(22))) else selBar.addView(v)
            if (unlockedOnly) unlockedOnlyItems.add(v)
        }
        lockBtn = menuItem("Lock") { toggleLock() }
        bar(lockBtn)
        bar(sep(), unlockedOnly = true, isSep = true)
        bar(menuItem("Crop") { cropSelected() }, unlockedOnly = true)
        bar(sep(), unlockedOnly = true, isSep = true)
        // in front of the writing or behind it
        layerBtn = menuItem("To front") { pdfView.changeSelected { it.front = !it.front }; pdfView.selectedImage?.let { updateSelBar(it) } }
        bar(layerBtn, unlockedOnly = true)
        bar(sep(), isSep = true)
        bar(menuItem("Copy") { copySelected(cut = false) })
        bar(sep(), unlockedOnly = true, isSep = true)
        bar(menuItem("Cut") { copySelected(cut = true) }, unlockedOnly = true)
        bar(sep(), unlockedOnly = true, isSep = true)
        bar(menuItem("Delete", 0xFFFF453A.toInt()) { pdfView.deleteSelected() }, unlockedOnly = true)
        // dim "current / total" page counter, bottom right
        pageBadge = TextView(this).apply {
            textSize = 12f
            setTextColor(0x99FFFFFF.toInt())
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = rounded(0x661C1C1E, 12)
            visibility = View.GONE
        }
        // bottom right: zoom lock (magnifier) · page counter
        zoomBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_zoom)
            imageTintList = ColorStateList.valueOf(0x99FFFFFF.toInt())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), oval(0x661C1C1E), null)
            contentDescription = "Lock zoom"
            tooltipText = "Lock zoom"
            visibility = View.GONE
            isClickable = true
            setOnClickListener { active?.let { setZoomLocked(it, !it.zoomLocked) } }
        }
        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        badgeRow.addView(zoomBtn, LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(6) })
        badgeRow.addView(pageBadge)
        stage.addView(badgeRow, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END,
        ).apply { setMargins(0, 0, dp(14), dp(14)) })
        // after closing a tab: "Closed “name”  Undo" for 3 seconds
        undoBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(4), dp(6), dp(4))
            background = glass(18)
            elevation = dp(10).toFloat()
            visibility = View.GONE
        }
        undoText = TextView(this).apply {
            textSize = 13f
            setTextColor(TEXT)
            maxLines = 1
            maxWidth = dp(320)
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        undoBar.addView(undoText)
        undoBar.addView(TextView(this).apply {
            text = "Undo"
            textSize = 14f
            setTextColor(ACCENT)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(14), dp(8), dp(12), dp(8))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, rounded(Color.WHITE, 14))
            isClickable = true
            setOnClickListener { undoLastClose() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8)
        })
        stage.addView(undoBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply { setMargins(0, 0, 0, dp(18)) })
        // bar for the lasso selection
        lassoBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glass(12)
            elevation = dp(10).toFloat()
            clipToOutline = true
            visibility = View.GONE
        }
        lassoBar.addView(menuItem("Copy") { copyLasso(cut = false) })
        lassoBar.addView(sep(), LinearLayout.LayoutParams(1, dp(22)))
        lassoBar.addView(menuItem("Cut") { copyLasso(cut = true) })
        lassoBar.addView(sep(), LinearLayout.LayoutParams(1, dp(22)))
        lassoBar.addView(menuItem("Color") { showRecolor() })
        lassoBar.addView(sep(), LinearLayout.LayoutParams(1, dp(22)))
        lassoBar.addView(menuItem("Delete", 0xFFFF453A.toInt()) { pdfView.lassoDelete() })
        stage.addView(lassoBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        ))
        stage.addView(selBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        ))
        // page overview on the left, canvas on the right
        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pagesPanel = PagesPanel(this, renderExec).apply { visibility = View.GONE }
        pagesPanel.onPageTap = { i -> pdfView.scrollToPage(i) }
        pagesPanel.onPageMenu = { anchor, i -> showThumbMenu(anchor, i) }
        pagesPanel.onClose = { setPagesVisible(false) }
        pagesPanel.onPageMoved = { from, to, page -> pdfView.pageMoved(from, to, page) }
        pagesPanel.onAddPage = { addPageLikeLast() }
        pagesPanel.onCopyPages = { ps -> withPages(ps) { d, idx -> copyPages(d, idx, cut = false) } }
        pagesPanel.onCutPages = { ps -> withPages(ps) { d, idx -> copyPages(d, idx, cut = true) } }
        pagesPanel.onDeletePages = { ps ->
            val d = active
            if (d != null && pdfView.doc === d) {
                val there = ps.filter { d.pages.contains(it) }
                when {
                    there.isEmpty() -> {}
                    there.size >= d.pageCount -> toast("Can't delete every page")
                    pdfView.deletePages(there) -> {
                        pagesPanel.endSelection()
                        pagesPanel.refresh()
                        toast(if (there.size == 1) "Page deleted (Undo brings it back)" else "${there.size} pages deleted (Undo brings them back)")
                    }
                    else -> toast("Couldn't delete right now · try again")
                }
            }
        }
        pagesPanel.onExportPages = { ps -> active?.let { d -> startExport(d, ps.filter { d.pages.contains(it) }) } }
        body.addView(pagesPanel, LinearLayout.LayoutParams(dp(PagesPanel.WIDTH_DP), ViewGroup.LayoutParams.MATCH_PARENT))
        pagesPanelDivider = divider().apply { visibility = View.GONE }
        body.addView(pagesPanelDivider, LinearLayout.LayoutParams(1, ViewGroup.LayoutParams.MATCH_PARENT))
        body.addView(stage, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(topArea, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        return root
    }

    private fun loadTool() {
        pdfView.hlStraight = prefs.getBoolean("hl_straight", false)
        pdfView.penStyle = prefs.getInt("line_style", if (prefs.getBoolean("dashed", false)) LINE_DASHED else LINE_SOLID)
        setTool(prefs.getBoolean("tool_hl", false))
        refreshTool()
        updateButtons()
    }

    private fun refreshTool() {
        penBtn.setImageResource(when (pdfView.penStyle) {
            LINE_DASHED -> R.drawable.ic_pen_dashed
            LINE_DOTTED -> R.drawable.ic_pen_dotted
            LINE_WAVY -> R.drawable.ic_pen_wavy
            else -> R.drawable.ic_pen
        })
        val drawing = !pdfView.eraserMode && !pdfView.lassoMode
        setToolSelected(penBtn, drawing && !hlMode)
        setToolSelected(lassoBtn, pdfView.lassoMode)
        hlBtn.setImageResource(if (pdfView.hlStraight) R.drawable.ic_highlighter_straight else R.drawable.ic_highlighter)
        setToolSelected(hlBtn, drawing && hlMode)
        setToolSelected(eraserBtn, pdfView.eraserMode)
        // the pen and highlighter icons wear their own colour (the blue circle still marks the active tool);
        // the toolbar is dark, so black ink shows as white, as on dark paper
        val opaque = 0xFF000000.toInt()
        penBtn.imageTintList = ColorStateList.valueOf(Dark.ink(prefs.getInt("color", COLORS[0])) or opaque)
        hlBtn.imageTintList = ColorStateList.valueOf(Dark.ink(prefs.getInt("hl_color", YELLOW)) or opaque)
        // in dark view the palette shows the colours as they are drawn there (black shows as white)
        val dark = active?.dark == true
        paletteDark = dark
        val r = dp(7).toFloat()
        for ((k, pair) in swatches.withIndex()) {
            val (c, v) = pair
            // with the eraser or the lasso, no colour is in use
            // (a shade picked from the drop-down counts as its main colour)
            val selected = c == familyOf(pdfView.penColor) && !pdfView.eraserMode && !pdfView.lassoMode
            // (highlights keep their own colours in dark view, so the highlighter palette doesn't change)
            val shown = slotColor(k).let { if (dark && !hlMode) Dark.ink(it) else it }
            val first = k == 0
            val last = k == swatches.size - 1
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(shown)
                // the strip's rounded ends; a raised (selected) swatch is rounded all round, slightly
                val e = if (selected) dp(3).toFloat() else 0f
                val l = if (first) r else e
                val rr = if (last) r else e
                cornerRadii = floatArrayOf(l, l, rr, rr, rr, rr, l, l)
            }
            // the current colour is taller than the others (all keep the same width) and lifted a little
            v.animate().cancel()
            v.animate().scaleX(1f).scaleY(if (selected) 1.25f else 1f)
                .translationZ(if (selected) dp(4).toFloat() else 0f)
                .setDuration(140).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
        // with the eraser on, the slider sets the eraser's size (grey); otherwise the pen's or highlighter's
        // width, its filled part in the tool's colour (black shows as white on the dark toolbar)
        if (pdfView.eraserMode) {
            widthTrack.color = 0xFF8E8E93.toInt()
            if (widthSeek.max != ERASER_STOPS - 1) widthSeek.max = ERASER_STOPS - 1
            val p = eraserStopOf(pdfView.eraserDp)
            if (widthSeek.progress != p) widthSeek.progress = p
            widthLabel.text = "${pdfView.eraserDp.roundToInt()}"
        } else {
            widthTrack.color = Dark.ink(pdfView.penColor) or 0xFF000000.toInt()
            if (widthSeek.max != widthStops() - 1) widthSeek.max = widthStops() - 1
            val p = stopOf(pdfView.penWidth)
            if (widthSeek.progress != p) widthSeek.progress = p
            val w = pdfView.penWidth
            widthLabel.text = if (w % 1f == 0f) "${w.toInt()}" else String.format("%.2f", w).trimEnd('0').trimEnd('.')
        }
        widthTrack.invalidateSelf()
    }

    // eraser: radius 4 .. 40 dp on screen, 1 dp steps (37 stops)
    private fun eraserAt(stop: Int) = (4 + stop.coerceIn(0, ERASER_STOPS - 1)).toFloat()
    private fun eraserStopOf(r: Float) = (r.roundToInt() - 4).coerceIn(0, ERASER_STOPS - 1)

    private fun setEraserSize(r: Float) {
        val v = r.coerceIn(eraserAt(0), eraserAt(ERASER_STOPS - 1))
        paneA.eraserDp = v
        paneB.eraserDp = v
        prefs.edit().putFloat("eraser_dp", v).apply()
        refreshTool()
    }

    // pen: 0.25 .. 10 pt in 0.25 steps (40 stops); highlighter: 3 .. 50 pt in 1 pt steps (48 stops)
    private fun widthMin() = if (hlMode) 3f else 0.25f
    private fun widthStep() = if (hlMode) 1f else 0.25f
    private fun widthStops() = if (hlMode) 48 else 40
    private fun widthAt(stop: Int) = widthMin() + stop.coerceIn(0, widthStops() - 1) * widthStep()
    private fun widthMax() = widthAt(widthStops() - 1)
    private fun stopOf(w: Float) = ((w - widthMin()) / widthStep()).roundToInt().coerceIn(0, widthStops() - 1)
    private fun colorKey() = if (hlMode) "hl_color" else "color"
    private fun widthKey() = if (hlMode) "hl_width" else "width"

    /** Switches between pen and highlighter; each keeps its own colour and width. */
    private fun setTool(highlighter: Boolean) {
        hlMode = highlighter
        prefs.edit().putBoolean("tool_hl", highlighter).apply()
        pdfView.highlighter = highlighter
        pdfView.eraserMode = false
        pdfView.lassoMode = false
        pdfView.penColor = prefs.getInt(colorKey(), if (highlighter) YELLOW else COLORS[0])
        pdfView.penWidth = prefs.getFloat(widthKey(), if (highlighter) 12f else 1.5f).coerceIn(widthMin(), widthMax())
        widthSeek.max = widthStops() - 1
        widthSeek.progress = stopOf(pdfView.penWidth)
        refreshTool()
    }

    /** − / + buttons. */
    /** [v] does [action] once when pressed, then again every 80 ms for as long as it's held. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun <T : View> holdRepeat(v: T, action: () -> Unit): T {
        val repeat = object : Runnable {
            override fun run() {
                if (!v.isPressed) return
                action()
                v.postDelayed(this, 80)
            }
        }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    v.isPressed = true
                    action()
                    v.postDelayed(repeat, 400)
                }
                MotionEvent.ACTION_MOVE -> if (e.x < 0 || e.y < 0 || e.x > v.width || e.y > v.height) {
                    v.isPressed = false; v.removeCallbacks(repeat)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    v.removeCallbacks(repeat)
                }
            }
            true
        }
        return v
    }

    private fun stepWidth(dir: Int) {
        val unit = widthStep()
        val w = pdfView.penWidth
        if (pdfView.eraserMode) {
            // with the eraser on, − / + change the eraser's size (2 dp a step)
            setEraserSize(pdfView.eraserDp + dir * 2f)
            return
        }
        val step = if (!hlMode && (w > 3f || (dir < 0 && w > 3.25f))) 0.5f else unit
        val nw = ((w + dir * step) / unit).roundToInt() * unit
        setWidth(nw.coerceIn(widthMin(), widthMax()))
    }

    /**
     * Two steps. Level 1 (the normal view) shows the top bar, with the status bar (clock, wifi, battery) hidden.
     * Level 2 (focus mode) also hides the navigation bar and the top bar; the floating toolbar then gets
     * Insert/Pages/Save/Exit. (Level 0, everything shown, is gone: asking for it gives level 1.)
     */
    private fun setFocusLevel(level: Int) {
        if (level.coerceIn(1, 2) != focusLevel) smoothLayout()
        focusLevel = level.coerceIn(1, 2)
        prefs.edit().putInt("focus_level", focusLevel).remove("focus").apply()
        val full = focusLevel == 2
        val barBack = full != (titleBar.visibility == View.GONE)
        titleBar.visibility = if (full) View.GONE else View.VISIBLE
        // the top bar is back: its tabs show the file on screen (it may have changed while the bar was hidden)
        if (barBack && !full) tabScroll.post { tabScroll.post { scrollToActiveTab(smooth = false) } }
        titleDivider.visibility = titleBar.visibility
        updateTopInset()
        // status bar hidden: a finger swipe from the top edge shows the clock and battery without moving the pages
        val dead = if (focusLevel >= 1) dp(36).toFloat() else 0f
        paneA.topDeadZonePx = dead
        paneB.topDeadZonePx = dead
        for (v in focusOnlyViews) v.visibility = if (full) View.VISIBLE else View.GONE
        focusBtn.imageTintList = ColorStateList.valueOf(0xFFD1D1D6.toInt())
        window.insetsController?.let { c ->
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            when (focusLevel) {
                0 -> c.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                1 -> {
                    c.show(WindowInsets.Type.navigationBars())
                    c.hide(WindowInsets.Type.statusBars())
                }
                else -> c.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // bars can come back after dialogs or app switches: hide them again
        if (hasFocus && focusLevel > 0) setFocusLevel(focusLevel)
        // Android lets an app read the clipboard only while it has the focus: catch what came in meanwhile
        if (hasFocus) recordClipboardImage()
        // back in Zen: the file on screen may have been changed elsewhere meanwhile
        if (hasFocus) active?.let { checkChangedElsewhere(it) }
    }

    // ---------------- the file changed elsewhere (a laptop, another app) ----------------

    /**
     * Whether the file changed between two stamps ("size;time"). A new size always counts. The same size counts
     * only if the time moved by more than 2 minutes: cloud apps like Drive restamp a file a little after an
     * upload finishes, and that alone must not look like a change made elsewhere.
     */
    private fun stampChanged(old: String?, now: String?): Boolean {
        if (old == null || now == null || old == now) return false
        val a = old.split(';'); val b = now.split(';')
        if (a.size != 2 || b.size != 2) return true
        if (a[0] != b[0]) return true
        val ta = a[1].toLongOrNull() ?: return true
        val tb = b[1].toLongOrNull() ?: return true
        return kotlin.math.abs(tb - ta) > 2 * 60_000L
    }

    /** Asks the file's storage whether it changed since Zen read or wrote it; if so (and not asked yet), asks what to do. */
    private fun checkChangedElsewhere(d: Doc) {
        val uri = d.originUri?.let { Uri.parse(it) } ?: return
        val known = d.originStamp ?: return
        if (d.busy || d.closed) return
        lifecycleScope.launch {
            val now = withContext(Dispatchers.IO) { remoteStamp(uri) } ?: return@launch
            if (!stampChanged(known, now) || now == d.stampAsked || d.closed || active !== d || d.busy) return@launch
            askChangedElsewhere(d, now, saving = null)
        }
    }

    /**
     * “name” changed elsewhere: load the new version (this tab goes to Recently closed, so nothing is lost), or
     * keep working on this one. When it comes up while saving ([saving] != null), the choice is to replace it.
     */
    private fun askChangedElsewhere(d: Doc, now: String, saving: (() -> Unit)?) {
        d.stampAsked = now
        hideNotice()
        val b = ZenBuilder()
            .setTitle("“${baseName(d.name)}” was changed elsewhere")
            .setMessage(
                (if (saving != null) "Since Zen opened it, the file was changed somewhere else (for example on your laptop). " +
                    "Saving now replaces that newer version with this one."
                else "Since Zen opened it, the file was changed somewhere else (for example on your laptop).") +
                    (if (d.unsaved) " This tab also has changes that aren't saved." else "") +
                    "\n\nLoading the new version moves this tab to Recently closed, so it can still be reopened."
            )
            .setPositiveButton("Load new version") { _, _ -> closeAfterSave.remove(d.id); reloadFromOrigin(d) }
        if (saving != null) {
            b.setNeutralButton("Replace it") { _, _ -> saving() }
            b.setNegativeButton("Cancel") { _, _ -> closeAfterSave.remove(d.id) }
        } else {
            b.setNegativeButton("Keep this version", null)
        }
        val dlg = compactShow(b.create(), 380)
        if (saving != null) dlg.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(0xFFFF453A.toInt())
    }

    /** Opens the file again from where it came from; the current tab goes to Recently closed. */
    private fun reloadFromOrigin(d: Doc) {
        val uri = d.originUri?.let { Uri.parse(it) } ?: return
        if (d.busy || d.closed) return
        closeDoc(d)
        importAll(listOf(uri), fromPicker = true)
    }

    // ---------------- recent clipboard images ----------------

    /** How many recent clipboard images are kept. */
    private val clipHistoryMax = 6
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { recordClipboardImage() }
    /** The clipboard item last looked at (its time stamp), so the same one isn't read again on every focus. */
    private var lastClipStamp = -1L

    private fun clipHistoryDir() = File(filesDir, "clip_history")

    /** The kept images, newest first. */
    private fun clipHistory(): List<File> =
        (clipHistoryDir().listFiles()?.filter { it.isFile && it.name.endsWith(".img") } ?: emptyList())
            .sortedByDescending { it.lastModified() }

    /**
     * An image on Android's clipboard that didn't come from Zen: a copy is kept (the newest [clipHistoryMax]),
     * so earlier screenshots can still be pasted after newer ones replaced them on the clipboard.
     */
    private fun recordClipboardImage() {
        val uri = clipboardImageUri() ?: return
        if (uri.authority == "$packageName.files") return // Zen's own copies
        val stamp = try {
            getSystemService(ClipboardManager::class.java)?.primaryClipDescription?.timestamp ?: 0L
        } catch (e: Exception) {
            0L
        }
        if (stamp != 0L && stamp == lastClipStamp) return
        lastClipStamp = stamp
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { inp ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(64 * 1024)
                    var total = 0
                    while (true) {
                        val n = inp.read(chunk)
                        if (n < 0) break
                        total += n
                        if (total > 40 * 1024 * 1024) return@launch // too big to keep
                        buf.write(chunk, 0, n)
                    }
                    buf.toByteArray()
                } ?: return@launch
                if (bytes.isEmpty()) return@launch
                val md5 = java.security.MessageDigest.getInstance("MD5").digest(bytes)
                    .joinToString("") { "%02x".format(it) }
                val dir = clipHistoryDir().apply { mkdirs() }
                val f = File(dir, "$md5.img")
                if (f.exists()) {
                    f.setLastModified(System.currentTimeMillis()) // seen again: newest
                } else {
                    val tmp = File(dir, "$md5.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(f)) tmp.delete()
                }
                // only the newest few stay
                for (old in clipHistory().drop(clipHistoryMax)) old.delete()
            } catch (t: Throwable) {
                Log.w(TAG, "clipboard history", t)
            }
        }
    }

    /** A small picture of an image file (decoded at a reduced size). */
    private fun decodeFileThumb(f: File, maxSide: Int): android.graphics.Bitmap? = try {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    } catch (t: Throwable) {
        null
    }

    /** Light / dark view of the open document. Display only: saved and exported files keep the original colours. */
    private fun toggleDark() {
        val d = active ?: return
        d.dark = !d.dark
        pdfView.invalidate()
        // a soft fade between light and dark
        pdfView.animate().cancel()
        pdfView.alpha = 0.4f
        pdfView.animate().alpha(1f).setDuration(220).start()
        if (pagesPanel.visibility == View.VISIBLE) pagesPanel.refresh()
        updateDarkButton()
        markDirty(d) // remembers the choice in the working state (doesn't mark the file unsaved)
    }

    /** Holding the dark/light button: the dark view styles (the current one ticked). */
    private fun showDarkStyles(anchor: View) {
        val items = Dark.STYLES.mapIndexed { i, st ->
            GItem((if (i == Dark.styleIndex) "✓  " else "     ") + st.name,
                header = if (i == 0) "DARK VIEW" else null) { setDarkStyle(i) }
        }
        showGenieMenu(anchor, items)
    }

    /** Picks a dark style (display only, for every tab) and turns dark view on for this tab. */
    private fun setDarkStyle(i: Int) {
        Dark.setStyle(i)
        prefs.edit().putInt("dark_style", i).apply()
        paneA.darkStyleChanged()
        paneB.darkStyleChanged()
        val d = active
        if (d != null && !d.dark) toggleDark()
        if (pagesPanel.visibility == View.VISIBLE) pagesPanel.refresh()
        refreshTool()
    }

    /** Whether the palette currently shows dark-view colours. */
    private var paletteDark = false

    private fun updateDarkButton() {
        val d = active
        val dark = d?.dark == true
        if (dark != paletteDark) refreshTool() // the palette follows light / dark view
        darkBtn.setImageResource(if (dark) R.drawable.ic_light else R.drawable.ic_dark)
        val desc = if (dark) "Light view" else "Dark view"
        darkBtn.contentDescription = desc
        darkBtn.tooltipText = desc
        darkBtn.isEnabled = d != null
        darkBtn.alpha = if (d != null) 1f else 0.3f
    }

    private var wheelPop: PopupWindow? = null
    private var wheel: PenWheel? = null

    /** S Pen button clicked while hovering: the round pen menu, centred on the pen tip. Again: closes it. */
    /** A quick blur (three box-blur passes each way) of a small bitmap, in place. [radius] in its pixels. */
    private fun blurInPlace(bmp: android.graphics.Bitmap, radius: Int) {
        val w = bmp.width
        val h = bmp.height
        val r = radius.coerceIn(1, 40)
        val src = IntArray(w * h)
        bmp.getPixels(src, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)
        fun pass(a: IntArray, b: IntArray, len: Int, lines: Int, step: Int, lineStep: Int) {
            val div = 2 * r + 1
            for (l in 0 until lines) {
                var sa = 0; var sr = 0; var sg = 0; var sb = 0
                val base = l * lineStep
                for (k in -r..r) {
                    val p = a[base + k.coerceIn(0, len - 1) * step]
                    sa += p ushr 24; sr += (p shr 16) and 255; sg += (p shr 8) and 255; sb += p and 255
                }
                for (i in 0 until len) {
                    b[base + i * step] = ((sa / div) shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                    val out = a[base + (i - r).coerceIn(0, len - 1) * step]
                    val inn = a[base + (i + r + 1).coerceIn(0, len - 1) * step]
                    sa += (inn ushr 24) - (out ushr 24)
                    sr += ((inn shr 16) and 255) - ((out shr 16) and 255)
                    sg += ((inn shr 8) and 255) - ((out shr 8) and 255)
                    sb += (inn and 255) - (out and 255)
                }
            }
        }
        repeat(3) {
            pass(src, tmp, w, h, 1, w)   // across
            pass(tmp, src, h, w, w, 1)   // down
        }
        bmp.setPixels(src, 0, w, 0, 0, w, h)
    }

    private fun showPenWheel(v: PdfView, x: Float, y: Float) {
        wheel?.let { it.close(); return }
        if (active == null) return
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val opaque = 0xFF000000.toInt()
        val drawing = !pdfView.eraserMode && !pdfView.lassoMode
        fun icon(res: Int) = getDrawable(res)?.mutate()
        val tools = listOf(
            PenWheel.Item(PenWheel.TOOL, 0, icon(R.drawable.ic_pen),
                Dark.ink(prefs.getInt("color", COLORS[0])) or opaque, drawing && !hlMode),
            PenWheel.Item(PenWheel.TOOL, 1, icon(R.drawable.ic_highlighter),
                Dark.ink(prefs.getInt("hl_color", YELLOW)) or opaque, drawing && hlMode),
            PenWheel.Item(PenWheel.TOOL, 2, icon(R.drawable.ic_eraser), TEXT, pdfView.eraserMode),
            PenWheel.Item(PenWheel.TOOL, 3, icon(R.drawable.ic_lasso), TEXT, pdfView.lassoMode),
            PenWheel.Item(PenWheel.ACTION, 0, icon(R.drawable.ic_undo), TEXT, false),
            PenWheel.Item(PenWheel.ACTION, 1, icon(R.drawable.ic_redo), TEXT, false),
            PenWheel.Item(PenWheel.ACTION, 2, icon(R.drawable.ic_camera), TEXT, false),
            // line styles: shown beside the pen after a second tap on it
            PenWheel.Item(PenWheel.STYLE, LINE_SOLID, icon(R.drawable.ic_line_solid), TEXT, pdfView.penStyle == LINE_SOLID),
            PenWheel.Item(PenWheel.STYLE, LINE_WAVY, icon(R.drawable.ic_line_wavy), TEXT, pdfView.penStyle == LINE_WAVY),
            PenWheel.Item(PenWheel.STYLE, LINE_DASHED, icon(R.drawable.ic_line_dashed), TEXT, pdfView.penStyle == LINE_DASHED),
            PenWheel.Item(PenWheel.STYLE, LINE_DOTTED, icon(R.drawable.ic_line_dotted), TEXT, pdfView.penStyle == LINE_DOTTED),
            // highlighter: freehand (on top) or straight, beside it after a second tap
            PenWheel.Item(PenWheel.HL_STYLE, 0, icon(R.drawable.ic_line_curve), TEXT, !pdfView.hlStraight),
            PenWheel.Item(PenWheel.HL_STYLE, 1, icon(R.drawable.ic_line_solid), TEXT, pdfView.hlStraight),
        )
        // colours as the palette shows them (black shows white in dark view)
        val dark = active?.dark == true
        // colour ring in the order of the sketch: clockwise from the top
        val ringOrder = intArrayOf(0, 2, 4, 5, 3, 6, 1).map { slotColor(it) } // black, red, orange, purple, green, yellow, blue (as the palette shows them)
        val colours = ringOrder.map { c ->
            PenWheel.Item(PenWheel.COLOUR, c, null, if (dark && !hlMode) Dark.ink(c) else c, drawing && c == pdfView.penColor)
        }
        // size: the same stops as the toolbar slider (the eraser's size while the eraser is on)
        val lineColour = (if (dark && !hlMode) Dark.ink(pdfView.penColor) else pdfView.penColor) or opaque
        val erasing = pdfView.eraserMode
        val stop = if (erasing) eraserStopOf(pdfView.eraserDp) else stopOf(pdfView.penWidth)
        val w = PenWheel(this)
        w.setup(loc[0] + x, loc[1] + y, tools, colours, if (erasing) 0xFF8E8E93.toInt() else lineColour,
            if (erasing) ERASER_STOPS else widthStops(), stop,
            label = { st ->
                if (erasing) "${eraserAt(st).toInt()} dp" else {
                    val wd = widthAt(st)
                    (if (wd % 1f == 0f) "${wd.toInt()}" else String.format(java.util.Locale.US, "%.2f", wd).trimEnd('0').trimEnd('.')) + " pt"
                }
            },
            previewPx = { st -> if (erasing) eraserAt(st) * 2f * resources.displayMetrics.density else widthAt(st) * (active?.scale ?: 1f) })
        w.onSize = { st ->
            if (erasing && pdfView.eraserMode) setEraserSize(eraserAt(st)) else {
                if (pdfView.eraserMode || pdfView.lassoMode) setTool(hlMode)
                setWidth(widthAt(st))
            }
        }
        w.canDo = { v ->
            val d = active
            d != null && when (v) {
                0 -> d.canUndo
                1 -> d.canRedo
                else -> true
            }
        }
        w.onPick = { item ->
            if (item.kind == PenWheel.ACTION) {
                when (item.value) {
                    0 -> pdfView.undo()
                    1 -> pdfView.redo()
                    2 -> active?.let { d -> pendingPlace = null; takePhoto(d) } // same as Insert > Take photo
                }
            } else if (item.kind == PenWheel.HL_STYLE) {
                pdfView.hlStraight = item.value == 1
                prefs.edit().putBoolean("hl_straight", pdfView.hlStraight).apply()
                if (!hlMode || pdfView.eraserMode || pdfView.lassoMode) setTool(true)
                refreshTool()
            } else if (item.kind == PenWheel.STYLE) {
                pdfView.penStyle = item.value
                prefs.edit().putInt("line_style", item.value).apply()
                if (pdfView.eraserMode || pdfView.lassoMode || hlMode) setTool(false)
                refreshTool()
            } else if (item.kind == PenWheel.TOOL) when (item.value) {
                0 -> setTool(false)
                1 -> setTool(true)
                2 -> setEraser(true)
                3 -> setLasso(true)
            } else setColor(item.value)
        }
        val pop = PopupWindow(w, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            animationStyle = 0
            isClippingEnabled = false
            setOnDismissListener {
                if (wheel === w) {
                    wheel = null
                    wheelPop = null
                }
            }
        }
        w.onClosed = { try { pop.dismiss() } catch (e: Exception) {} }
        wheel = w
        // frosted glass: a small, blurred picture of the screen behind the wheel
        try {
            val root = window.decorView
            val scale = 0.25f
            val bw = (root.width * scale).toInt()
            val bh = (root.height * scale).toInt()
            if (bw > 0 && bh > 0) {
                val bmp = android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(bmp)
                c.scale(scale, scale)
                root.draw(c)
                blurInPlace(bmp, dp(6))
                val rl = IntArray(2)
                root.getLocationOnScreen(rl)
                w.setBackdrop(bmp, rl[0].toFloat(), rl[1].toFloat(), scale)
            }
        } catch (t: Throwable) {
            // no glass then: the band is simply dark
        }
        wheelPop = pop
        try {
            pop.showAtLocation(window.decorView, Gravity.NO_GRAVITY, 0, 0)
        } catch (e: Exception) {
            wheel = null
            wheelPop = null
        }
    }

    /** Second tap on the highlighter: freehand (curvy line) or straight lines only. */
    private fun showHighlighterMenu() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = glass(14)
            elevation = dp(10).toFloat()
        }
        val popup = GeniePop(box)
        fun choice(icon: Int, desc: String, straight: Boolean) {
            val v = iconButton(icon, desc) {
                pdfView.hlStraight = straight
                prefs.edit().putBoolean("hl_straight", straight).apply()
                refreshTool()
                popup.dismiss()
            }
            setToolSelected(v, pdfView.hlStraight == straight)
            box.addView(v, LinearLayout.LayoutParams(dp(48), dp(40)).apply { marginStart = dp(2); marginEnd = dp(2) })
        }
        choice(R.drawable.ic_line_curve, "Freehand highlighter", false)
        choice(R.drawable.ic_line_solid, "Straight highlighter", true)
        popup.showAsDropDown(hlBtn, 0, dp(6))
    }

    /** Second tap on the pen: a small bubble with a solid and a dashed line to pick from. */
    private fun showPenStyleMenu() {
        // line styles in a row
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = glass(14)
            elevation = dp(10).toFloat()
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        card.addView(box)
        val popup = GeniePop(card)
        fun choice(icon: Int, desc: String, style: Int) {
            val v = iconButton(icon, desc) {
                pdfView.penStyle = style
                prefs.edit().putInt("line_style", style).apply()
                refreshTool()
                popup.dismiss()
            }
            setToolSelected(v, pdfView.penStyle == style)
            box.addView(v, LinearLayout.LayoutParams(dp(48), dp(40)).apply { marginStart = dp(2); marginEnd = dp(2) })
        }
        choice(R.drawable.ic_line_solid, "Solid line", LINE_SOLID)
        choice(R.drawable.ic_line_wavy, "Corrugated (wavy) line", LINE_WAVY)
        choice(R.drawable.ic_line_dashed, "Dashed line", LINE_DASHED)
        choice(R.drawable.ic_line_dotted, "Dotted line", LINE_DOTTED)
        popup.showAsDropDown(penBtn, 0, dp(6))
    }


    private fun setEraser(on: Boolean) {
        pdfView.eraserMode = on
        if (on) pdfView.lassoMode = false
        refreshTool()
    }

    /** Lasso tool: draw a loop with the pen to select strokes and images. */
    private fun setLasso(on: Boolean) {
        pdfView.lassoMode = on
        if (on) pdfView.eraserMode = false
        refreshTool()
    }

    /** "Color" on the lasso bar: pick a colour for the selected strokes. */
    private fun showRecolor() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = glass(14)
            elevation = dp(10).toFloat()
        }
        val popup = GeniePop(box)
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(Color.TRANSPARENT, 7)
            clipToOutline = true
        }
        val darkView = active?.dark == true
        for (c in COLORS) {
            strip.addView(View(this).apply {
                setBackgroundColor(if (darkView) Dark.ink(c) else c)
                isClickable = true
                setOnClickListener {
                    pdfView.lassoRecolor(c)
                    popup.dismiss()
                }
            }, LinearLayout.LayoutParams(dp(30), dp(30)))
        }
        box.addView(strip)
        popup.showAsDropDown(lassoBar, 0, dp(6))
    }

    /** Copies (or cuts) the lasso selection, images included, to Zen's clipboard. */
    private fun copyLasso(cut: Boolean) {
        val clip = pdfView.lassoCopy() ?: return
        lifecycleScope.launch {
            try {
                val copied = withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "selclip")
                    dir.deleteRecursively()
                    dir.mkdirs()
                    clip.images.map { ci ->
                        val f = File(dir, "${UUID.randomUUID()}.jpg")
                        ci.file.copyTo(f, overwrite = true)
                        ClipImage(f, ci.imgW, ci.imgH, ci.st)
                    }
                }
                Pics.selClip = LassoClip(clip.strokes, copied, clip.w, clip.h)
                try {
                    getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText(Pics.SEL_LABEL, Pics.SEL_LABEL))
                } catch (e: Exception) {
                    Log.w(TAG, "clipboard", e)
                }
                if (cut) pdfView.lassoDelete()
                toast(if (cut) "Cut. Hold on a page to paste." else "Copied. Hold on a page to paste.")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("Copy failed: ${t.message}")
            }
        }
    }

    /** True when the newest thing on Android's clipboard is a Zen lasso selection. */
    private fun clipboardHasSelection(): Boolean = try {
        Pics.selClip != null &&
            getSystemService(ClipboardManager::class.java)?.primaryClipDescription?.label?.toString() == Pics.SEL_LABEL
    } catch (e: Exception) {
        false
    }

    private fun pasteLasso(d: Doc) {
        val clip = Pics.selClip ?: return
        val place = pendingPlace
        pendingPlace = null
        lifecycleScope.launch {
            try {
                val rels = withContext(Dispatchers.IO) {
                    clip.images.map { ci ->
                        val rel = "images/${UUID.randomUUID()}.jpg"
                        val target = File(d.dir, rel)
                        target.parentFile?.mkdirs()
                        ci.file.copyTo(target, overwrite = true)
                        rel
                    }
                }
                if (d.closed) return@launch
                if (active !== d) activate(d)
                pdfView.lassoPaste(clip, rels, place)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("Paste failed: ${t.message}")
            }
        }
    }

    // ---------------- shades: more colours under each main colour ----------------

    /** The shade a palette slot shows (its main colour until another shade is chosen); pen and highlighter apart. */
    private fun slotKey(k: Int) = (if (hlMode) "hl_slot_" else "slot_") + k
    private fun slotColor(k: Int): Int = prefs.getInt(slotKey(k), COLORS[k])

    /** Which main colour [c] belongs to (itself, or the main colour of one of its shades), or 0. */
    private fun familyOf(c: Int): Int {
        for ((k, m) in COLORS.withIndex()) if (m == c || slotColor(k) == c) return m
        return 0
    }

    /**
     * Drop-down under the colour strip, exactly as wide as the strip: under each main colour a slider through
     * its shades (light at the top, dark at the bottom). Moving one changes that slot of the strip and the pen
     * at once. "Reset to default" puts every slot back to its main colour. Pen and highlighter keep their own.
     */
    private fun showShades(anchor: View) {
        val dark = active?.dark == true && !hlMode
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(4))
            background = glass(8)
            elevation = dp(10).toFloat()
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val sliders = ArrayList<ShadeSlider>()
        for ((k, main) in COLORS.withIndex()) {
            val sl = ShadeSlider(this, main) { c -> if (dark) Dark.ink(c) else c }
            sl.setColor(slotColor(k))
            sl.contentDescription = "Shade"
            sl.onChange = { c, done ->
                prefs.edit().putInt(slotKey(k), c).apply()
                // a lasso selection is recoloured once, on release (not at every step of the drag)
                if (!pdfView.hasLasso || done) setColor(c) else refreshTool()
            }
            sliders.add(sl)
            // each slider as wide as the swatch above it
            row.addView(sl, LinearLayout.LayoutParams(0, dp(150), 1f))
        }
        box.addView(row)
        box.addView(TextView(this).apply {
            text = "Reset to default"
            textSize = 12f
            setTextColor(ACCENT)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(4), dp(8), dp(4), dp(6))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, rounded(Color.WHITE, 6))
            isClickable = true
            setOnClickListener {
                val fam = familyOf(pdfView.penColor)
                val e = prefs.edit()
                for (k in COLORS.indices) e.remove(slotKey(k))
                e.apply()
                for ((k, sl) in sliders.withIndex()) sl.setColor(COLORS[k])
                // the colour in use goes back to its main colour too
                if (fam != 0 && !pdfView.eraserMode && !pdfView.lassoMode) setColor(fam) else refreshTool()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(4); marginEnd = dp(4)
        })
        GeniePop(box, widthPx = anchor.width).showAsDropDown(anchor, 0, dp(6))
    }

    private fun setColor(c: Int) {
        if (pdfView.hasLasso) {
            pdfView.lassoRecolor(c)
            return
        }
        // the lasso tool on (nothing selected): a colour means "write" — the pen, with its last size
        if (pdfView.lassoMode) setTool(false)
        pdfView.penColor = c
        pdfView.eraserMode = false
        prefs.edit().putInt(colorKey(), c).apply()
        refreshTool()
    }

    private fun setWidth(w: Float) {
        pdfView.penWidth = w
        prefs.edit().putFloat(widthKey(), w).apply()
        val p = stopOf(w)
        if (widthSeek.progress != p) widthSeek.progress = p
        refreshTool()
    }

    private fun updateButtons() {
        val d = active
        undoBtn.isEnabled = d?.canUndo == true
        undoBtn.alpha = if (undoBtn.isEnabled) 1f else 0.3f
        redoBtn.isEnabled = d?.canRedo == true
        redoBtn.alpha = if (redoBtn.isEnabled) 1f else 0.3f
        updateDarkButton()
        // refresh the "unsaved" dot on tabs only when it actually changes
        if (docs.any { shownUnsaved[it.id] != it.unsaved }) rebuildTabs()
    }

    /**
     * Tabs in order, as units: a single file, or the side-by-side pair (left, right) kept together.
     * Each unit is one child of the tab bar, so reordering moves a pair as a whole.
     */
    private fun tabUnits(): List<List<Doc>> {
        val out = ArrayList<List<Doc>>()
        var k = 0
        while (k < docs.size) {
            val d = docs[k]
            val next = docs.getOrNull(k + 1)
            val p = pairOf(d)
            if (p != null && d === p.left && next != null && next === p.right) {
                out.add(listOf(d, next)); k += 2
            } else {
                out.add(listOf(d)); k += 1
            }
        }
        return out
    }

    /** Safari-style tabs: the active one is a soft pill, others are quiet text. The side-by-side pair shares one capsule. */
    private fun rebuildTabs() {
        tabBar.removeAllViews()
        shownUnsaved.clear()
        for (unit in tabUnits()) {
            if (unit.size == 1) {
                val tab = makeTab(unit[0], null)
                tabBar.addView(tab, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)
                ).apply { marginEnd = dp(4) })
            } else {
                // a pair: both names next to each other in one outlined capsule (blue while shown side by side)
                val pair = pairOf(unit[0])
                val onScreen = split && pair != null && pair === shownPair
                val group = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        // grey inside, a blue border holding the two together (stronger while shown side by side)
                        setColor(0x14FFFFFF)
                        setStroke(dp(1), if (onScreen) 0x800A84FF.toInt() else 0x400A84FF)
                    }
                    contentDescription = "Side by side: ${baseName(unit[0].name)} and ${baseName(unit[1].name)}"
                }
                // the pair's icon: tap it to ungroup
                group.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_side_by_side)
                    imageTintList = ColorStateList.valueOf(if (onScreen) ACCENT else TEXT_DIM)
                    setPadding(dp(6), dp(6), dp(4), dp(6))
                    contentDescription = "Side by side options"
                    tooltipText = "Side by side options"
                    background = ripple()
                    isClickable = true
                    setOnClickListener { v -> pair?.let { showPairMenu(v, it) } }
                }, LinearLayout.LayoutParams(dp(28), dp(26)))
                for ((k, d) in unit.withIndex()) {
                    if (k > 0) group.addView(View(this).apply { setBackgroundColor(0x40FFFFFF) },
                        LinearLayout.LayoutParams(1, dp(14)).apply { marginStart = dp(1); marginEnd = dp(1) })
                    group.addView(makeTab(d, group), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)))
                }
                tabBar.addView(group, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)
                ).apply { marginEnd = dp(4) })
            }
        }
        afterTabsBuilt()
    }

    /** One tab. [dragView]: the view that moves when the tab is dragged (its pair's capsule), or null for the tab itself. */
    private fun makeTab(d: Doc, dragView: View?): View {
        shownUnsaved[d.id] = d.unsaved
        val isActive = d === active
        // the active file is a soft blue pill, alone or inside a pair's capsule
        val blue = isActive
        val tab = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(4), 0)
            background = RippleDrawable(
                ColorStateList.valueOf(0x22FFFFFF),
                if (blue) rounded(0x590A84FF, 10) else if (isActive) rounded(SURFACE2, 10) else null,
                rounded(Color.WHITE, 10),
            )
            isClickable = true
            // first tap opens the file; a tap on the file that's already open shows its options
            setOnClickListener { v -> if (d === active && homeView == null) showTabMenu(v, d) else activate(d) }
            // hold to pick the tab (or its pair) up, then drag sideways to reorder
            setOnLongClickListener { v -> startTabDrag(dragView ?: v, d); true }
            setOnTouchListener { v, e -> handleTabDrag(dragView ?: v, d, e) }
        }
        if (d.unsaved) {
            tab.addView(View(this).apply { background = oval(if (blue) Color.WHITE else if (isActive) ACCENT else TEXT_DIM) },
                LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(7) })
        }
        tab.addView(TextView(this).apply {
            text = baseName(d.name)
            textSize = 13f
            setTextColor(if (isActive) TEXT else TEXT_DIM)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            // long names are shortened in the middle; the active tab gets a bit more room
            maxWidth = dp(if (isActive) 200 else if (docs.size > 5) 110 else 150)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        })
        if (isActive) {
            // only the active tab can be closed, so a stray tap on another tab just switches to it
            tab.addView(ImageView(this).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(if (blue) 0xD9FFFFFF.toInt() else TEXT_DIM)
                contentDescription = "Close tab"
                setPadding(dp(7), dp(7), dp(7), dp(7))
                background = ripple()
                isClickable = true
                setOnClickListener { confirmClose(d) }
            }, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginStart = dp(12) })
        } else {
            tab.setPadding(dp(14), 0, dp(14), 0)
        }
        return tab
    }

    /** Tap on the pair's icon in the tab bar. */
    private fun showPairMenu(anchor: View, pair: DocPair) {
        if (!pairs.contains(pair)) return
        // if the pair is on screen, the file you were working in stays, full width
        showGenieMenu(anchor, listOf(GItem("Ungroup side by side") {
            if (pairs.contains(pair)) ungroup(pair, keep = if (pairOf(active) === pair) active else null)
        }))
    }

    /** Moves the tab unit holding [d] one place left (-1) or right (+1); the docs order follows. */
    private fun moveUnit(d: Doc, dir: Int) {
        val units = tabUnits().toMutableList()
        val i = units.indexOfFirst { u -> u.any { it === d } }
        val j = i + dir
        if (i < 0 || j !in units.indices) return
        java.util.Collections.swap(units, i, j)
        docs.clear()
        for (u in units) docs.addAll(u)
    }

    /** Options for a tab: tap the open file's tab again, or hold a tab and let go without dragging. */
    private fun showTabMenu(anchor: View, d: Doc) {
        val items = ArrayList<GItem>()
        // every action re-checks: the tab may have changed while the menu was open
        items.add(GItem("Rename…") { if (docs.contains(d)) showRenameDialog(d) })
        if (!split && d !== active && active != null) {
            items.add(GItem("Open side by side with this file") { if (docs.contains(d) && !split && d !== active) openSideBySide(d) })
        }
        if (split && !inPair(d)) {
            items.add(GItem("Show on the other side") { if (docs.contains(d) && split && !inPair(d)) showOnOtherSide(d) })
        }
        if (inPair(d)) {
            items.add(GItem("Ungroup side by side") {
                pairOf(d)?.let { p -> ungroup(p, keep = if (pairOf(active) === p) active else null) }
            })
        }
        items.add(GItem("Close tab") { if (docs.contains(d)) confirmClose(d) })
        showGenieMenu(anchor, items)
    }

    /** One row of a genie menu. */
    private class GItem(
        val label: String,
        val enabled: Boolean = true,
        val color: Int = 0,
        /** Leading icon (0 = none). */
        val icon: Int = 0,
        /** The main action of the menu: blue, a bit bolder, set apart by a line below it. */
        val primary: Boolean = false,
        /** Small grey title above this row, starting a new section (with a thin line). */
        val header: String? = null,
        /** Holding the row (e.g. to remove a favourite). */
        val longAction: (() -> Unit)? = null,
        /** A bordered button with [label] in dim text, centred (no icon). */
        val iconOnly: Boolean = false,
        /** A short dim line under the label, explaining it. */
        val sub: String? = null,
        val action: () -> Unit,
    )

    /**
     * A popup that flows out of its anchor like the macOS genie effect and back into it when it closes
     * (a tap outside, or [dismiss]). Same calls as a PopupWindow, so every popup in the app uses it.
     */
    private inner class GeniePop(
        private val content: View,
        widthPx: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        /** Widest the popup may get (px); 0 = the screen. */
        private val maxWidthPx: Int = 0,
    ) {
        private val genie = GenieLayout(this@MainActivity).apply { setPadding(dp(10), dp(4), dp(10), dp(14)) } // shadow room
        private val window: android.widget.PopupWindow
        private val source = RectF()
        private var closing = false
        /** Set once the closing animation is done: the window really goes away now. */
        private var reallyClose = false

        init {
            content.visibility = View.INVISIBLE // shown by the opening animation
            genie.addView(content, FrameLayout.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT))
            // Every way the popup closes (a tap outside, Back, choosing a row) goes through dismiss();
            // instead of vanishing, it first flows back into where it came from.
            window = object : android.widget.PopupWindow(genie, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true) {
                override fun dismiss() {
                    if (reallyClose || !genie.isAttachedToWindow || isFinishing || isDestroyed) {
                        super.dismiss()
                    } else {
                        this@GeniePop.dismiss()
                    }
                }
            }
            window.animationStyle = 0 // the genie effect replaces the system animation
            window.isOutsideTouchable = true
        }

        val isShowing: Boolean get() = window.isShowing

        fun showAsDropDown(anchor: View, xoff: Int, yoff: Int) {
            if (!anchor.isAttachedToWindow) return
            // measure first: with a known size Android can open it above the anchor when there's no room below
            // (otherwise a popup near the bottom of the screen ends up off-screen)
            val dm = resources.displayMetrics
            val maxW = if (maxWidthPx > 0) minOf(dm.widthPixels, maxWidthPx + dp(20)) else dm.widthPixels
            genie.measure(
                View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
                // at most 70% of the screen's height; longer menus scroll
                View.MeasureSpec.makeMeasureSpec((dm.heightPixels * 0.7f).toInt(), View.MeasureSpec.AT_MOST),
            )
            window.width = genie.measuredWidth
            window.height = genie.measuredHeight
            try {
                window.showAsDropDown(anchor, xoff - dp(10), yoff - dp(4)) // the padding keeps the content where it was
            } catch (e: Exception) {
                return
            }
            // start on the first frame, once measured (nothing is drawn before the animation)
            genie.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (genie.viewTreeObserver.isAlive) genie.viewTreeObserver.removeOnPreDrawListener(this)
                    if (genie.isAttachedToWindow && !closing) {
                        val a = IntArray(2)
                        val g = IntArray(2)
                        genie.getLocationOnScreen(g)
                        if (anchor.isAttachedToWindow) {
                            anchor.getLocationOnScreen(a)
                            source.set((a[0] - g[0]).toFloat(), (a[1] - g[1]).toFloat(),
                                (a[0] - g[0] + anchor.width).toFloat(), (a[1] - g[1] + anchor.height).toFloat())
                        } else {
                            source.set(content.left.toFloat(), 0f, content.right.toFloat(), 0f)
                        }
                        genie.open(source, content)
                    } else content.visibility = View.VISIBLE
                    return true
                }
            })
        }

        /** Flows back into the anchor, closes, then runs [then]. */
        fun dismiss(then: (() -> Unit)? = null) {
            if (closing) return
            closing = true
            if (!window.isShowing) {
                reallyClose = true
                then?.invoke(); return
            }
            genie.close(source, content) {
                reallyClose = true
                try {
                    if (window.isShowing) window.dismiss()
                } catch (ignored: Exception) {
                }
                then?.invoke()
            }
        }
    }

    /** A menu of text rows in a genie popup; the chosen action runs once the menu has gone back. */
    private fun showGenieMenu(anchor: View, items: List<GItem>) {
        if (items.isEmpty() || !anchor.isAttachedToWindow) return
        // the card: as wide as its rows need (long names are shortened in the middle), never wider than
        // [MENU_MAX_W]; a long menu scrolls instead of filling the screen
        val card = FrameLayout(this).apply {
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = glass(14)
            elevation = dp(10).toFloat()
            minimumWidth = dp(210)
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val pop = GeniePop(card, maxWidthPx = dp(MENU_MAX_W))
        fun line() = View(this).apply { setBackgroundColor(0x26FFFFFF) }
        for ((k, item) in items.withIndex()) {
            if (item.header != null) {
                if (k > 0) box.addView(line(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    topMargin = dp(4); bottomMargin = dp(2); marginStart = dp(8); marginEnd = dp(8)
                })
                box.addView(TextView(this).apply {
                    text = item.header
                    textSize = 11f
                    setTextColor(TEXT_DIM)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setPadding(dp(14), dp(6), dp(14), dp(2))
                })
            }
            if (item.iconOnly) {
                box.addView(FrameLayout(this).apply {
                    contentDescription = item.label
                    tooltipText = item.label
                    background = RippleDrawable(ColorStateList.valueOf(0x22FFFFFF),
                        GradientDrawable().apply {
                            cornerRadius = dp(9).toFloat()
                            setStroke(dp(1), 0x55FFFFFF)
                        }, rounded(Color.WHITE, 9))
                    isClickable = item.enabled
                    if (item.enabled) setOnClickListener { pop.dismiss(item.action) }
                    addView(TextView(this@MainActivity).apply {
                        text = item.label
                        textSize = 13f
                        setTextColor(TEXT_DIM)
                        maxLines = 1
                        gravity = Gravity.CENTER
                    }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                    topMargin = dp(4); bottomMargin = dp(2); marginStart = dp(8); marginEnd = dp(8)
                })
                continue
            }
            box.addView(TextView(this).apply {
                text = if (item.sub == null) item.label else android.text.SpannableStringBuilder(item.label).apply {
                    append("\n")
                    val at = length
                    append(item.sub)
                    setSpan(android.text.style.RelativeSizeSpan(0.82f), at, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(android.text.style.ForegroundColorSpan(TEXT_DIM), at, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                textSize = if (item.primary) 17f else 14f
                if (item.primary) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(if (!item.enabled) TEXT_DIM else if (item.primary) ACCENT else if (item.color != 0) item.color else TEXT)
                maxLines = if (item.sub == null) 1 else 3
                // (middle shortening only works on one line)
                ellipsize = if (item.sub == null) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
                if (item.sub != null) setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(dp(14), dp(if (item.primary) 15 else 10), dp(14), dp(if (item.primary) 15 else 10))
                if (item.icon != 0) {
                    val ic = androidx.core.content.ContextCompat.getDrawable(this@MainActivity, item.icon)?.mutate()
                    ic?.setTint(if (!item.enabled) TEXT_DIM else if (item.primary) ACCENT else 0xFFD1D1D6.toInt())
                    val isz = if (item.primary) dp(22) else dp(18)
                    ic?.setBounds(0, 0, isz, isz)
                    setCompoundDrawablesRelative(ic, null, null, null)
                    compoundDrawablePadding = dp(10)
                }
                if (item.enabled) {
                    background = RippleDrawable(ColorStateList.valueOf(0x22FFFFFF),
                        if (item.primary) rounded(0x1A0A84FF, 9) else null, rounded(Color.WHITE, 9))
                    isClickable = true
                    setOnClickListener { pop.dismiss(item.action) }
                    item.longAction?.let { la -> setOnLongClickListener { pop.dismiss(la); true } }
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // the main action is set apart from the rest
            if (item.primary && k + 1 < items.size && items[k + 1].header == null) {
                box.addView(line(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                    topMargin = dp(4); bottomMargin = dp(4); marginStart = dp(8); marginEnd = dp(8)
                })
            }
        }
        pop.showAsDropDown(anchor, 0, 0)
    }

    private fun showRenameDialog(d: Doc) {
        val current = baseName(d.name)
        val input = EditText(this).apply {
            setText(current)
            setSingleLine()
            setSelectAllOnFocus(true)
            setTextColor(TEXT)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
            addView(TextView(this@MainActivity).apply {
                text = if (d.saveUri != null) "The saved file will be renamed too." else "Used as the file name when you save."
                textSize = 12f
                setTextColor(TEXT_DIM)
                setPadding(0, dp(6), 0, 0)
            })
        }
        val dialog = ZenBuilder()
            .setTitle("Rename")
            .setView(box)
            .setPositiveButton("Rename") { _, _ ->
                val n = input.text.toString().trim().replace('/', '_')
                if (n.isNotEmpty() && n != current) renameDoc(d, n)
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        compactShow(dialog, 360)
        input.requestFocus()
    }

    /** Renames the tab and, if it has been saved, the file on the tablet. */
    private fun renameDoc(d: Doc, base: String) {
        val newName = "$base.pdf"
        val target = d.saveUri
        if (target == null) {
            d.name = newName
            markDirty(d)
            rebuildTabs()
            return
        }
        lifecycleScope.launch {
            val renamed = withContext(Dispatchers.IO) {
                try {
                    DocumentsContract.renameDocument(contentResolver, Uri.parse(target), newName)
                } catch (e: Exception) {
                    null
                }
            }
            d.name = newName
            if (renamed != null) {
                keepWriteAccess(renamed)
                d.saveUri = renamed.toString()
                if (d.originUri == target) d.originUri = renamed.toString()
                toast("Renamed")
            } else {
                toast("Tab renamed; this location doesn't allow renaming the saved file")
            }
            markDirty(d)
            rebuildTabs()
        }
    }

    /** Keeps the active tab visible and updates the tab counter. */
    /** The overview's name of [d]: a small dot in front while it has unsaved changes, as on its tab. */
    private fun markUnsaved(tv: TextView, d: Doc, shown: Boolean) {
        if (d.unsaved) {
            val dot = oval(if (shown) ACCENT else TEXT_DIM).apply { setBounds(0, 0, dp(6), dp(6)) }
            tv.setCompoundDrawablesRelative(dot, null, null, null)
            tv.compoundDrawablePadding = dp(6)
        } else tv.setCompoundDrawablesRelative(null, null, null, null)
    }

    /** Called after the tabs are rebuilt (the overview keeps its names in step). */
    private var onTabsRebuilt: (() -> Unit)? = null

    private fun afterTabsBuilt() {
        onTabsRebuilt?.invoke()
        tabCount.text = docs.size.toString()
        tabCount.visibility = if (docs.size >= 2) View.VISIBLE else View.GONE
        tabBar.post { scrollToActiveTab(smooth = true) }
    }

    /** Scrolls the tabs so the file on screen shows (no-op while the top bar is hidden: it has no width then). */
    private fun scrollToActiveTab(smooth: Boolean) {
        val i = tabUnits().indexOfFirst { u -> u.any { it === active } }
        if (i < 0) return
        val v = tabBar.getChildAt(i) ?: return
        val viewW = tabScroll.width
        if (viewW <= 0) return
        val l = v.left - dp(24)
        val r = v.right + dp(24)
        val x = tabScroll.scrollX
        val to = if (l < x) maxOf(0, l) else if (r > x + viewW) r - viewW else return
        if (smooth) tabScroll.smoothScrollTo(to, 0) else tabScroll.scrollTo(to, 0)
    }

    /** Full list of open tabs: the current one is highlighted, tap to switch, swipe left or right to close. */
    private fun showTabList(anchor: View) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = glass(14)
            elevation = dp(10).toFloat()
        }
        val popup = GeniePop(box, dp(300))
        box.addView(TextView(this).apply {
            text = "Swipe a file left or right to close it"
            textSize = 11f
            setTextColor(TEXT_DIM)
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(6))
        })
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        for (d in docs) {
            val isActive = d === active
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
                background = RippleDrawable(ColorStateList.valueOf(0x22FFFFFF),
                    if (isActive) rounded(0x330A84FF, 9) else null, rounded(Color.WHITE, 9))
                isClickable = true
            }
            if (d.unsaved) {
                row.addView(View(this).apply { background = oval(if (isActive) ACCENT else TEXT_DIM) },
                    LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(8) })
            }
            row.addView(TextView(this).apply {
                text = baseName(d.name)
                textSize = 14f
                setTextColor(if (isActive) ACCENT else TEXT)
                typeface = Typeface.create(if (isActive) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            // Swipe horizontally to close; a plain tap switches to the file.
            var downX = 0f
            var downY = 0f
            var swiping = false
            row.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX; downY = e.rawY; swiping = false
                        v.animate().cancel()
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX
                        if (!swiping && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(e.rawY - downY)) {
                            swiping = true
                            v.isPressed = false
                            v.parent.requestDisallowInterceptTouchEvent(true)
                            v.cancelLongPress()
                        }
                        if (swiping) {
                            v.translationX = dx
                            v.alpha = (1f - Math.abs(dx) / v.width).coerceIn(0.15f, 1f)
                        }
                        swiping
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!swiping) {
                            if (e.actionMasked == MotionEvent.ACTION_UP) {
                                popup.dismiss()
                                activate(d)
                            }
                            v.isPressed = false
                            return@setOnTouchListener true
                        }
                        val dx = v.translationX
                        if (e.actionMasked == MotionEvent.ACTION_UP && Math.abs(dx) > v.width * 0.35f) {
                            val dir = if (dx > 0) 1f else -1f
                            v.animate().translationX(dir * v.width).alpha(0f).setDuration(140).withEndAction {
                                val needsAsk = d.busy || d.unsaved
                                if (needsAsk || d === active || docs.size <= 1) {
                                    popup.dismiss()
                                    confirmClose(d)
                                } else {
                                    closeDoc(d)
                                    box.removeView(v)
                                }
                            }.start()
                        } else {
                            v.animate().translationX(0f).alpha(1f).setDuration(160).start()
                        }
                        true
                    }
                    else -> false
                }
            }
            box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                bottomMargin = dp(2)
            })
        }
        popup.showAsDropDown(anchor, 0, dp(6))
    }

    // ---------------- tab reordering ----------------

    private var draggingTab: Doc? = null
    private var tabDragLastRawX = 0f
    private var tabDragStartRawX = 0f
    private var tabDragMoved = false

    // dragging a tab onto another one (and resting there) offers to show the two side by side
    private var dropTarget: Doc? = null
    private var dropTargetView: View? = null
    private var dropArmed = false
    private val armDrop = Runnable {
        val v = dropTargetView ?: return@Runnable
        if (dropTarget == null) return@Runnable
        dropArmed = true
        // the target lights up: let go here to be asked
        v.foreground = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0x330A84FF)
            setStroke(dp(2), ACCENT)
        }
        v.animate().scaleX(1.06f).scaleY(1.06f).setDuration(120).start()
        v.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
    }

    private fun clearDropTarget() {
        main.removeCallbacks(armDrop)
        dropTargetView?.let {
            it.foreground = null
            it.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
        dropTarget = null
        dropTargetView = null
        dropArmed = false
    }

    /** Asked only after dropping a tab onto another one. */
    private fun askSideBySideFromDrop(dragged: Doc, target: Doc) {
        if (!docs.contains(dragged) || !docs.contains(target) || dragged === target) return
        ZenBuilder()
            .setTitle("Show side by side?")
            .setMessage("“${baseName(target.name)}” on the left and “${baseName(dragged.name)}” on the right, grouped in one tab.")
            .setPositiveButton("Show side by side") { _, _ -> groupPair(target, dragged, focus = dragged) }
            .setNegativeButton("Cancel", null)
            .create()
            .let { compactShow(it, 360) }
    }

    private fun startTabDrag(v: View, d: Doc) {
        draggingTab = d
        tabDragMoved = false
        tabDragStartRawX = tabDragLastRawX
        v.parent?.requestDisallowInterceptTouchEvent(true)
        v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        v.elevation = dp(6).toFloat()
        v.animate().scaleX(1.06f).scaleY(1.06f).alpha(0.92f).setDuration(120).start()
    }

    /**
     * Moves the held tab with the finger. Passing most of a neighbour swaps them; resting over the middle
     * of another single tab for a moment lights it up, and letting go there asks about side by side.
     */
    private fun handleTabDrag(v: View, d: Doc, e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) tabDragLastRawX = e.rawX
        if (draggingTab !== d) return false // normal tap / long-press handling
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (!tabDragMoved && kotlin.math.abs(e.rawX - tabDragStartRawX) > dp(8)) tabDragMoved = true
                v.translationX += e.rawX - tabDragLastRawX
                tabDragLastRawX = e.rawX
                val i = tabBar.indexOfChild(v)
                val centre = v.left + v.translationX + v.width / 2f
                // over the middle of another single tab: a drop target (only single tabs, not a pair)
                val units = tabUnits()
                var target: Doc? = null
                var targetView: View? = null
                if (units.getOrNull(i)?.size == 1) {
                    for (k in 0 until tabBar.childCount) {
                        if (k == i) continue
                        val c = tabBar.getChildAt(k)
                        val u = units.getOrNull(k) ?: continue
                        if (u.size == 1 && centre > c.left + c.width * 0.25f && centre < c.left + c.width * 0.75f) {
                            target = u[0]; targetView = c; break
                        }
                    }
                }
                if (target !== dropTarget) {
                    clearDropTarget()
                    if (target != null) {
                        dropTarget = target
                        dropTargetView = targetView
                        main.postDelayed(armDrop, 450)
                    }
                }
                // reorder only once the tab has passed most of its neighbour (the middle is for dropping)
                if (i + 1 < tabBar.childCount) {
                    val next = tabBar.getChildAt(i + 1)
                    if (centre > next.left + next.width * 0.75f) {
                        clearDropTarget()
                        val shift = next.width + ((next.layoutParams as? ViewGroup.MarginLayoutParams)?.marginEnd ?: 0)
                        tabBar.removeViewAt(i + 1)
                        tabBar.addView(next, i)
                        moveUnit(d, 1)
                        v.translationX -= shift
                    }
                }
                if (i - 1 >= 0) {
                    val prev = tabBar.getChildAt(i - 1)
                    if (centre < prev.left + prev.width * 0.25f) {
                        clearDropTarget()
                        val shift = prev.width + ((prev.layoutParams as? ViewGroup.MarginLayoutParams)?.marginEnd ?: 0)
                        tabBar.removeViewAt(i - 1)
                        tabBar.addView(prev, i)
                        moveUnit(d, -1)
                        v.translationX += shift
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                draggingTab = null
                v.elevation = 0f
                val dropOn = if (dropArmed && e.actionMasked == MotionEvent.ACTION_UP) dropTarget else null
                clearDropTarget()
                if (dropOn != null) {
                    // dropped onto another tab: ask (this is the only way side by side asks first)
                    v.animate().translationX(0f).scaleX(1f).scaleY(1f).alpha(1f).setDuration(150)
                        .withEndAction { rebuildTabs() }.start()
                    saveSession()
                    askSideBySideFromDrop(d, dropOn)
                    return true
                }
                val justHeld = !tabDragMoved && e.actionMasked == MotionEvent.ACTION_UP
                v.animate().translationX(0f).scaleX(1f).scaleY(1f).alpha(1f).setDuration(150)
                    .withEndAction { if (!justHeld) rebuildTabs() }.start()
                if (justHeld) showTabMenu(v, d) else saveSession()
            }
        }
        return true
    }

    private fun updatePageBadge(current: Int = pdfView.currentPageIndex()) {
        val d = active
        if (d == null || d.pageCount == 0) {
            pageBadge.visibility = View.GONE
            zoomBtn.visibility = View.GONE
            return
        }
        // the magnifier: blue with a lock while the zoom is fixed
        zoomBtn.setImageResource(if (d.zoomLocked) R.drawable.ic_zoom_locked else R.drawable.ic_zoom)
        zoomBtn.imageTintList = ColorStateList.valueOf(if (d.zoomLocked) ACCENT else 0x99FFFFFF.toInt())
        val zd = if (d.zoomLocked) "Unlock zoom" else "Lock zoom"
        zoomBtn.contentDescription = zd
        zoomBtn.tooltipText = zd
        zoomBtn.visibility = View.VISIBLE
        pageBadge.text = "${current.coerceIn(0, d.pageCount - 1) + 1} / ${d.pageCount}"
        pageBadge.visibility = View.VISIBLE
    }

    private fun setZoomLocked(d: Doc, on: Boolean) {
        if (!docs.contains(d)) return
        d.zoomLocked = on
        markDirty(d) // remembered with the file's view (not written into saved PDFs)
        updatePageBadge()
        toast(if (on) "Zoom locked" else "Zoom unlocked")
    }

    private var zoomHintAt = 0L

    /** "Zoom is locked" once, not a queue of the same message after every pinch: again only after 6 s. */
    private fun zoomLockedHint() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - zoomHintAt < 6000) return
        zoomHintAt = now
        toast("Zoom is locked · tap the magnifier to unlock")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private var noticeView: View? = null

    /**
     * A notice like a toast, but sized to its text (system toasts cut off after two lines): a bold title and
     * a few lines under it, near the bottom of the screen for 5 seconds. Tap to close it early.
     */
    /** Takes the notice away now (e.g. "Saving…" when the save didn't happen). */
    private fun hideNotice() {
        noticeView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        noticeView = null
    }

    /** [hold]: stays until replaced or hidden (for "Saving…"), instead of 5 seconds. */
    private fun showNotice(title: String, vararg lines: String?, hold: Boolean = false) {
        val stage = stageView ?: run { toast(title); return }
        val replacing = noticeView != null
        noticeView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(10), dp(18), dp(11))
            background = glass(16)
            elevation = dp(10).toFloat()
            alpha = 0f
            translationY = dp(12).toFloat()
            isClickable = true
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(TEXT)
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        for (l in lines) {
            if (l.isNullOrEmpty()) continue
            box.addView(TextView(this).apply {
                text = l
                textSize = 13f
                setTextColor(TEXT_DIM)
                gravity = Gravity.CENTER
                maxWidth = dp(460)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        }
        fun hide() {
            box.animate().cancel()
            box.animate().alpha(0f).translationY(dp(12).toFloat()).setDuration(180)
                .withEndAction { (box.parent as? ViewGroup)?.removeView(box); if (noticeView === box) noticeView = null }.start()
        }
        box.setOnClickListener { hide() }
        stage.addView(box, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
        ).apply { bottomMargin = dp(72) })
        noticeView = box
        if (replacing) { box.alpha = 1f; box.translationY = 0f } // swaps in place, no second pop
        else box.animate().alpha(1f).translationY(0f).setDuration(200).start()
        if (!hold) box.postDelayed({ if (box.parent != null) hide() }, 5000)
    }

    // ======================= tabs =======================

    /**
     * Shows [d]. A file of the side-by-side pair opens the pair (with [d] as the active side);
     * any other file opens full width, and the pair stays together for later.
     */
    private fun activate(d: Doc) {
        hideHome() // showing a file leaves Zen's home
        val before = active
        if (d !== before) captureShot() // a small picture of the file being left, for the overview
        if (inPair(d)) {
            showPair(d)
        } else {
            if (split) leaveSplitView()
            active = d
            if (paneA.doc !== d) pdfView.setDoc(d)
        }
        if (active !== before && pagesPanel.visibility == View.VISIBLE) {
            pagesPanel.setDoc(active)
            pagesPanel.setCurrent(pdfView.currentPageIndex())
        }
        updatePageBadge()
        rebuildTabs()
        updateButtons()
        saveSession()
        if (active !== before && ::searchBar.isInitialized && searchBar.visibility == View.VISIBLE) runSearch()
        if (active !== before) active?.let { checkChangedElsewhere(it) }
    }

    // ======================= side by side =======================

    /** Two files grouped side by side (left, right). A pair stays together until ungrouped or closed. */
    private class DocPair(var left: Doc, var right: Doc)

    /** All side-by-side groups; any number of them, each of exactly two files. */
    private val pairs = ArrayList<DocPair>()

    /** The pair on screen right now (side by side), or null. */
    private var shownPair: DocPair? = null

    private fun pairOf(d: Doc?): DocPair? = if (d == null) null else pairs.firstOrNull { it.left === d || it.right === d }

    private fun inPair(d: Doc?) = pairOf(d) != null

    private fun otherPane(): PdfView = if (pdfView === paneA) paneB else paneA

    /** Pen bar settings follow the active side. */
    private fun copyTools(from: PdfView, to: PdfView) {
        to.penColor = from.penColor
        to.penWidth = from.penWidth
        to.penStyle = from.penStyle
        to.highlighter = from.highlighter
        to.hlStraight = from.hlStraight
        to.eraserMode = from.eraserMode
        to.lassoMode = from.lassoMode
    }

    /** Clears the active side's image / lasso selection (their bars belong to that side). */
    private fun dropSelection() {
        pdfView.clearSelection()
        pdfView.clearLasso()
        popOut(selBar)
        popOut(lassoBar)
    }

    /** Makes [v] the active canvas (tools move along). Doesn't touch tabs or panels. */
    private fun usePane(v: PdfView) {
        if (v === pdfView) return
        dropSelection()
        copyTools(pdfView, v)
        pdfView = v
        paneA.activeMark = split && v === paneA
        paneB.activeMark = split && v === paneB
    }

    /** Shows the pair side by side, with [d]'s side active. */
    private fun showPair(d: Doc) {
        val p = pairOf(d) ?: return
        if (!split) {
            usePane(paneA)
            dropSelection()
            smoothLayout()
            split = true
            if (paneA.doc !== p.left) paneA.setDoc(p.left)
            if (paneB.doc !== p.right) paneB.setDoc(p.right)
            applySplitLayout()
        } else if (shownPair !== p) {
            // another pair was on screen: both sides switch to this one
            usePane(paneA)
            dropSelection()
            if (paneA.doc !== p.left) paneA.setDoc(p.left)
            if (paneB.doc !== p.right) paneB.setDoc(p.right)
        }
        shownPair = p
        usePane(if (paneB.doc === d) paneB else paneA)
        active = d
    }

    /** Back to one full-width canvas (the pair stays grouped). The caller decides what it shows. */
    private fun leaveSplitView() {
        hideSwapButton()
        if (!split) return
        usePane(paneA)
        dropSelection()
        smoothLayout()
        split = false
        shownPair = null
        paneB.setDoc(null)
        applySplitLayout()
    }

    /** Touching the other side makes it the active side. */
    private fun switchPane(v: PdfView) {
        if (v === pdfView) return
        val d = v.doc ?: return
        usePane(v)
        active = d
        if (pagesPanel.visibility == View.VISIBLE) {
            pagesPanel.setDoc(d)
            pagesPanel.setCurrent(v.currentPageIndex())
        }
        updatePageBadge()
        rebuildTabs()
        updateButtons()
        saveSession()
        // the search and the "changed elsewhere" check follow the active side
        if (::searchBar.isInitialized && searchBar.visibility == View.VISIBLE) runSearch()
        checkChangedElsewhere(d)
    }

    private fun applySplitLayout() {
        val lpA = paneA.layoutParams as LinearLayout.LayoutParams
        val lpB = paneB.layoutParams as LinearLayout.LayoutParams
        lpA.weight = if (split) splitRatio else 1f
        lpB.weight = if (split) 1f - splitRatio else 0f
        paneA.layoutParams = lpA
        paneB.layoutParams = lpB
        paneB.visibility = if (split) View.VISIBLE else View.GONE
        splitHandle.visibility = paneB.visibility
        paneA.activeMark = split && pdfView === paneA
        paneB.activeMark = split && pdfView === paneB
        // side by side, each side is a window with gently rounded corners
        val corner = if (split) dp(12).toFloat() else 0f
        paneA.cornerRadiusPx = corner
        paneB.cornerRadiusPx = corner
        // two canvases share the memory one canvas would use
        paneA.setMemoryShare(if (split) 0.5f else 1f)
        paneB.setMemoryShare(0.5f)
    }

    /** Keeps each pair next to each other in the tab order (left, then right). */
    private fun keepPairTogether() {
        pairs.removeAll { !docs.contains(it.left) || !docs.contains(it.right) || it.left === it.right }
        for (p in pairs) {
            docs.remove(p.right)
            docs.add(docs.indexOf(p.left) + 1, p.right)
        }
    }

    /** Groups the current file (left) with [d] (right) and shows them side by side, [d] active. */
    private fun openSideBySide(d: Doc) {
        val a = active ?: return
        groupPair(a, d, focus = d)
    }

    /**
     * Groups [left] and [right] side by side and shows them, [focus] active. Other pairs stay; a file
     * can only be in one pair, so a pair either file was in before is ungrouped.
     */
    private fun groupPair(left: Doc, right: Doc, focus: Doc) {
        if (left === right || !docs.contains(left) || !docs.contains(right)) return
        if (split) leaveSplitView()
        pairs.removeAll { it.left === left || it.right === left || it.left === right || it.right === right }
        pairs.add(DocPair(left, right))
        keepPairTogether()
        active = null // so activate() refreshes everything for the pair
        activate(focus)
    }

    /** While the pair is shown: puts [d] on the side that isn't active, in place of its file. */
    private fun showOnOtherSide(d: Doc) {
        if (!split || inPair(d)) return
        val p = shownPair ?: return
        val other = otherPane()
        val replaced = other.doc
        if (p.left === replaced) p.left = d else p.right = d
        other.clearSelection()
        other.clearLasso()
        other.setDoc(d)
        keepPairTogether()
        rebuildTabs()
        saveSession()
    }

    /** Ungroups [pair]. If it was on screen, [keep] stays, full width. */
    private fun ungroup(pair: DocPair, keep: Doc?) {
        if (!pairs.remove(pair)) return
        if (split && shownPair === pair) {
            leaveSplitView()
            val k = keep ?: active
            if (k != null) {
                active = null // so activate() refreshes everything for it
                activate(k)
                return
            }
        }
        rebuildTabs()
        saveSession()
    }

    /**
     * Grip between the two sides. Drag: change their widths. Tap: a swap button appears on it (tap that
     * to swap the two files left and right). Hold: half and half. Drag it to the far left or right and
     * keep it there for a moment: asks whether to ungroup (the side that's still big stays, full width).
     */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun makeSplitHandle(row: LinearLayout): View {
        val handle = FrameLayout(this).apply {
            setBackgroundColor(BG)
            contentDescription = "Drag to resize, tap for the swap button, hold for half and half"
        }
        // a tall rounded bar with short horizontal grooves: different from the slim scroll handle
        val grip = GripDots(this)
        handle.addView(grip, FrameLayout.LayoutParams(dp(7), dp(68), Gravity.CENTER))
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var dragging = false
        var held = false
        // widths stay between 20% and 80%; only while the grip is pushed against an edge can it go further
        var startRatio = 0.5f
        var atEdge = 0          // -1 far left, 1 far right, 0 neither
        var edgeAsked = false
        val edgeAsk = Runnable {
            if (!split || atEdge == 0) return@Runnable
            edgeAsked = true
            handle.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
            askUngroupFromEdge(keepRight = atEdge < 0, restoreRatio = startRatio)
        }
        val hold = Runnable {
            held = true
            splitRatio = 0.5f
            applySplitLayout()
            prefs.edit().putFloat("split_ratio", splitRatio).apply()
            handle.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
        handle.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    grip.color = ACCENT
                    downX = e.rawX; downY = e.rawY
                    dragging = false
                    held = false
                    atEdge = 0
                    edgeAsked = false
                    startRatio = splitRatio
                    hideSwapButton()
                    handle.postDelayed(hold, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && !held && Math.hypot((e.rawX - downX).toDouble(), (e.rawY - downY).toDouble()) > slop) {
                        dragging = true
                        handle.removeCallbacks(hold)
                    }
                    if (dragging && !edgeAsked && row.width > 0) {
                        val loc = IntArray(2)
                        row.getLocationOnScreen(loc)
                        val r = ((e.rawX - loc[0]) / row.width).coerceIn(0.04f, 0.96f)
                        if (Math.abs(r - splitRatio) > 0.002f) {
                            splitRatio = r
                            applySplitLayout()
                        }
                        // pushed against an edge: hold there for a moment to be asked about ungrouping
                        val edge = if (r < 0.1f) -1 else if (r > 0.9f) 1 else 0
                        if (edge != atEdge) {
                            atEdge = edge
                            handle.removeCallbacks(edgeAsk)
                            if (edge != 0) {
                                grip.color = 0xFFFF9F0A.toInt() // orange: keep holding
                                handle.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                                handle.postDelayed(edgeAsk, 700)
                            } else {
                                grip.color = ACCENT
                            }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handle.removeCallbacks(hold)
                    handle.removeCallbacks(edgeAsk)
                    grip.color = GripDots.IDLE
                    if (edgeAsked) {
                        // the ungroup question decides what happens next
                    } else if (dragging) {
                        // let go near an edge without waiting: back inside the normal range
                        if (splitRatio < 0.2f || splitRatio > 0.8f) {
                            splitRatio = splitRatio.coerceIn(0.2f, 0.8f)
                            applySplitLayout()
                        }
                        prefs.edit().putFloat("split_ratio", splitRatio).apply()
                    } else if (!held && e.actionMasked == MotionEvent.ACTION_UP) showSwapButton(e.y)
                    atEdge = 0
                }
            }
            true
        }
        return handle
    }

    /**
     * The grip was held against an edge: ungroup? [keepRight] = the right side is the big one and stays.
     * Cancel puts the widths back as they were before the drag.
     */
    private fun askUngroupFromEdge(keepRight: Boolean, restoreRatio: Float) {
        if (!split) return
        val keep = if (keepRight) paneB.doc else paneA.doc
        var done = false
        fun restore() {
            if (done) return
            done = true
            if (split) {
                splitRatio = restoreRatio.coerceIn(0.2f, 0.8f)
                applySplitLayout()
                prefs.edit().putFloat("split_ratio", splitRatio).apply()
            }
        }
        ZenBuilder()
            .setTitle("Ungroup side by side?")
            .setMessage(keep?.let { "“${baseName(it.name)}” stays open, full width. Both files stay open in their tabs." }
                ?: "Both files stay open in their tabs.")
            .setPositiveButton("Ungroup") { _, _ ->
                done = true
                // the next pair opens with the widths from before this drag
                splitRatio = restoreRatio.coerceIn(0.2f, 0.8f)
                prefs.edit().putFloat("split_ratio", splitRatio).apply()
                shownPair?.let { ungroup(it, keep = keep ?: active) }
            }
            .setNegativeButton("Cancel") { _, _ -> restore() }
            .setOnDismissListener { restore() }
            .create()
            .let { compactShow(it, 340) }
    }

    // round "swap sides" button shown on the grip after a tap; hides by itself after a few seconds
    private var swapBtn: ImageView? = null
    private val hideSwapRunnable = Runnable { hideSwapButton() }

    /** Shows the swap button on the grip at height [y] (grip coordinates). */
    private fun showSwapButton(y: Float) {
        if (!split) return
        val row = splitHandle.parent as? View ?: return
        val stage = row.parent as? FrameLayout ?: return
        val size = dp(44)
        val b = swapBtn ?: ImageView(this).apply {
            setImageResource(R.drawable.ic_swap)
            imageTintList = ColorStateList.valueOf(TEXT)
            contentDescription = "Swap sides"
            tooltipText = "Swap sides"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(11), dp(11), dp(11), dp(11))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), oval(ACCENT), null)
            elevation = dp(8).toFloat()
            isClickable = true
            setOnClickListener {
                hideSwapButton()
                swapSides()
            }
            stage.addView(this, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.START))
            swapBtn = this
        }
        b.translationX = row.left + splitHandle.left + splitHandle.width / 2f - size / 2f
        b.translationY = (row.top + y - size / 2f).coerceIn(dp(8).toFloat(), maxOf(dp(8).toFloat(), stage.height - size - dp(8).toFloat()))
        b.animate().cancel()
        b.visibility = View.VISIBLE
        b.scaleX = 0.6f; b.scaleY = 0.6f; b.alpha = 0f
        b.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(140).start()
        b.bringToFront()
        main.removeCallbacks(hideSwapRunnable)
        main.postDelayed(hideSwapRunnable, 3000)
    }

    private fun hideSwapButton() {
        main.removeCallbacks(hideSwapRunnable)
        val b = swapBtn ?: return
        if (b.visibility != View.VISIBLE) return
        b.animate().cancel()
        b.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(120)
            .withEndAction { b.visibility = View.GONE }.start()
    }

    /**
     * Swaps the two files left and right. The canvases themselves change places (nothing is re-rendered),
     * and each file keeps its width.
     */
    private fun swapSides() {
        if (!split) return
        val p = shownPair ?: return
        val row = splitHandle.parent as? LinearLayout ?: return
        dropSelection()
        smoothLayout() // the two sides slide past each other
        val l = p.left
        p.left = p.right
        p.right = l
        keepPairTogether()
        val t = paneA
        paneA = paneB
        paneB = t
        row.removeView(paneA)
        row.removeView(paneB)
        row.addView(paneA, 0)          // left of the handle
        row.addView(paneB)             // right of the handle
        splitRatio = 1f - splitRatio
        prefs.edit().putFloat("split_ratio", splitRatio).apply()
        applySplitLayout()
        splitHandle.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
        rebuildTabs()
        saveSession()
    }

    // ======================= continue where you left off =======================

    private var stageView: FrameLayout? = null

    /** Page you were last on, per document (by where it came from and by name); the last 200 documents. */
    private val lastPagePrefs by lazy { getSharedPreferences("last_pages", MODE_PRIVATE) }
    private val lastPages: LinkedHashMap<String, Int> by lazy {
        val m = LinkedHashMap<String, Int>(64, 0.75f, true)
        try {
            val o = org.json.JSONObject(lastPagePrefs.getString("map", "{}") ?: "{}")
            for (k in o.keys()) m[k] = o.optInt(k, 0)
        } catch (e: Exception) {
        }
        m
    }
    /** Tabs just opened with a "Continue" offer: their page isn't recorded for a few seconds. */
    private val openedAt = HashMap<String, Long>()

    private fun pageKeys(d: Doc): List<String> = listOfNotNull(d.originUri?.let { "u:$it" }, "n:${d.name}")

    private fun lastPageOf(d: Doc): Int = pageKeys(d).firstNotNullOfOrNull { lastPages[it] } ?: 0

    private val saveLastPages = Runnable {
        try {
            lastPagePrefs.edit().putString("map", org.json.JSONObject(lastPages as Map<*, *>).toString()).apply()
        } catch (e: Exception) {
        }
    }

    private fun rememberPage(d: Doc, page: Int) {
        val t = openedAt[d.id]
        if (t != null) {
            if (android.os.SystemClock.uptimeMillis() - t < 5000) return // still offering "Continue"
            openedAt.remove(d.id)
        }
        val keys = pageKeys(d)
        if (keys.all { lastPages[it] == page }) return
        for (k in keys) lastPages[k] = page
        while (lastPages.size > 400) lastPages.remove(lastPages.keys.first()) // 2 keys per document: 200 documents
        main.removeCallbacks(saveLastPages)
        main.postDelayed(saveLastPages, 1500)
    }

    /** "Continue where you left" for 4 seconds; a tap jumps there. Never blocks the document. */
    private fun showResumeChip(d: Doc, page: Int) {
        val stage = stageView ?: return
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(TextView(context).apply {
                text = "Continue where you left"
                textSize = 17f
                setTextColor(TEXT)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            setPadding(dp(28), dp(16), dp(28), dp(16))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF),
                // a soft blue, so it stands out on dark pages too
                GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(0xF2234A78.toInt()); setStroke(dp(1), 0x804DA3FF.toInt()) }, null)
            elevation = dp(10).toFloat()
            alpha = 0f
            translationY = -dp(12).toFloat()
            isClickable = true
        }
        fun hide() {
            chip.animate().cancel()
            chip.animate().alpha(0f).translationY(-dp(12).toFloat()).setDuration(180)
                .withEndAction { (chip.parent as? ViewGroup)?.removeView(chip) }.start()
        }
        chip.setOnClickListener {
            if (docs.contains(d)) {
                if (active !== d) activate(d)
                openedAt.remove(d.id)
                pdfView.post { pdfView.scrollToPage(page) }
            }
            hide()
        }
        stage.addView(chip, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply {
            // in the upper part of the screen, towards the middle
            setMargins(0, maxOf(dp(90), (stage.height * 0.3f).toInt()), 0, 0)
        })
        chip.animate().alpha(1f).translationY(0f).setDuration(200).start()
        chip.postDelayed({ if (chip.parent != null) hide() }, 4000)
    }

    private fun addDoc(d: Doc, makeActive: Boolean, insertBefore: Doc? = null) {
        val at = if (insertBefore != null && !insertBefore.closed) docs.indexOf(insertBefore) else -1
        if (at >= 0) docs.add(at, d) else docs.add(d)
        if (makeActive || active == null) activate(d) else rebuildTabs()
    }

    private fun confirmClose(d: Doc) {
        if (d.busy) {
            toast("Wait until saving finishes")
            return
        }
        // Any unsaved change (the dot next to the name) means: always ask first.
        if (!d.unsaved) {
            closeDoc(d)
            return
        }
        ZenBuilder()
            .setTitle("Close “${d.name}”?")
            .setMessage("This tab has changes that haven't been saved to a file. " +
                "If you close it, you can still reopen it from the folder icon (Recently closed) for 7 days.")
            .setPositiveButton("Save first") { _, _ ->
                activate(d)
                // once it's saved, the tab closes by itself
                closeAfterSave[d.id] = System.currentTimeMillis()
                save(d)
            }
            .setNeutralButton("Close anyway") { _, _ -> closeDoc(d) }
            .setNegativeButton("Cancel", null)
            .create()
            .let { compactShow(it, 360) }
            .getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(0xFFFF453A.toInt())
    }

    /**
     * Tabs to close as soon as their save succeeds ("Save first" when closing), with when that was asked.
     * Forgotten if the save is cancelled or fails, or after a few minutes (the save window was left open).
     */
    private val closeAfterSave = HashMap<String, Long>()

    private fun wantsCloseAfterSave(d: Doc): Boolean {
        val at = closeAfterSave.remove(d.id) ?: return false
        return System.currentTimeMillis() - at < 5 * 60_000L
    }

    private fun closeDoc(d: Doc) {
        pairOf(d)?.let { p ->
            // closing one of a pair ungroups it; if it was on screen, its partner stays, full width
            ungroup(p, keep = if (p.left === d) p.right else p.left)
        }
        d.closed = true
        docShots.remove(d.id)?.recycle()
        docThumbs.remove(d.id)?.recycle()
        paneA.forgetDoc(d) // its pages leave the caches right away
        paneB.forgetDoc(d)
        searchTexts.keys.removeIf { it.startsWith(d.id + "/") }
        val idx = docs.indexOf(d)
        docs.remove(d)
        dirtyDocs.remove(d)
        if (active === d) {
            active = null
            val next = if (docs.isEmpty()) null else docs[idx.coerceIn(0, docs.size - 1)]
            if (next != null) {
                activate(next)
            } else {
                pdfView.setDoc(null)
                pagesPanel.setDoc(null)
                updatePageBadge()
                rebuildTabs()
                updateButtons()
                saveSession()
            }
        } else {
            rebuildTabs()
            saveSession()
        }
        renderExec.execute { d.closeRenderer() }
        // write the final state, then keep the tab in "Recently closed" for 7 days instead of deleting it
        val finalState = Store.serialize(d)
        val ctx = applicationContext
        ioExec.execute {
            try {
                Store.writeAtomic(File(d.dir, "state.json"), finalState)
            } catch (e: Exception) {
                Log.e(TAG, "final save", e)
            }
            try {
                Store.moveToTrash(ctx, d.dir)
            } catch (e: Exception) {
                Log.e(TAG, "trash", e)
            }
        }
        showUndoBar(d.id, d.name, idx)
    }

    // ---------------- undo close ----------------

    private var lastClosedId: String? = null
    private var lastClosedIndex = -1

    /** "Closed “name”  Undo" at the bottom for 3 seconds (a newer close replaces it). */
    private fun showUndoBar(id: String, name: String, index: Int) {
        lastClosedId = id
        lastClosedIndex = index
        undoText.text = "Closed “${baseName(name)}”"
        main.removeCallbacks(hideUndo)
        undoBar.animate().cancel()
        undoBar.visibility = View.VISIBLE
        undoBar.alpha = 0f
        undoBar.translationY = dp(16).toFloat()
        undoBar.animate().alpha(1f).translationY(0f).setDuration(180)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        undoBar.bringToFront()
        main.postDelayed(hideUndo, 3000)
    }

    private fun hideUndoBar() {
        main.removeCallbacks(hideUndo)
        if (undoBar.visibility != View.VISIBLE) return
        undoBar.animate().cancel()
        undoBar.animate().alpha(0f).translationY(dp(16).toFloat()).setDuration(160)
            .withEndAction { undoBar.visibility = View.GONE }.start()
    }

    /** Brings the last closed tab back (from Recently closed) to where it was in the tab bar. */
    private fun undoLastClose() {
        val id = lastClosedId ?: return
        val at = lastClosedIndex
        lastClosedId = null
        hideUndoBar()
        lifecycleScope.launch {
            // on the writing thread: after its final save and move to Recently closed have finished
            val c = withContext(ioDispatcher) {
                try {
                    Store.listTrash(this@MainActivity).firstOrNull { it.dir.name == id }
                } catch (e: Exception) {
                    null
                }
            }
            if (c == null) {
                toast("Couldn't find the closed tab")
                return@launch
            }
            reopenClosed(c, at)
        }
    }

    /** Open icon: open a PDF, or bring back a recently closed tab. */
    private fun showOpenMenu(anchor: View) {
        lifecycleScope.launch {
            val closed = withContext(Dispatchers.IO) {
                try { Store.listTrash(this@MainActivity) } catch (e: Exception) { emptyList() }
            }.take(10)
            val items = ArrayList<GItem>()
            items.add(GItem("Open PDF…", icon = R.drawable.ic_open, primary = true) { openLauncher.launch(arrayOf("application/pdf")) })
            // favourite folders: the file picker opens right there
            val favs = favoriteFolders()
            for ((k, f) in favs.withIndex()) {
                items.add(GItem(f.second, icon = R.drawable.ic_folder_star,
                    header = if (k == 0) "FAVORITE FOLDERS" else null,
                    longAction = { askRemoveFavorite(f.first, f.second) }) { openInFavorite(f.first) })
            }
            // just a bordered + (its description is read out by screen readers)
            items.add(GItem("Add favorite folder", icon = R.drawable.ic_plus, iconOnly = true,
                header = if (favs.isEmpty()) "FAVORITE FOLDERS" else null) { pickFavorite() })
            val fmt = SimpleDateFormat("d MMM, HH:mm", Locale.getDefault())
            if (closed.isEmpty()) {
                items.add(GItem("No recently closed tabs", enabled = false, header = "RECENTLY CLOSED") {})
            } else {
                for ((k, c) in closed.withIndex()) {
                    items.add(GItem("Reopen “${baseName(c.name)}” · closed ${fmt.format(Date(c.closedAt))}",
                        header = if (k == 0) "RECENTLY CLOSED" else null) { reopenClosed(c) })
                }
            }
            showGenieMenu(anchor, items)
        }
    }

    // ---------------- favourite folders ----------------

    /**
     * Where the saved file [uri] is: its whole folder path, like "Internal storage/Documents/Notes", or null if
     * it can't be told. Read from the file's id where the storage app uses paths (the tablet's own storage,
     * SD cards, Downloads). Other storage apps (like Drive) don't give a path: there a favourite folder holding
     * the file gives its name.
     */
    private fun folderNameOf(uri: Uri): String? = try {
        val docId = DocumentsContract.getDocumentId(uri)
        fun fromPath(abs: String): String? {
            val dir = abs.substringBeforeLast('/', "")
            return when {
                dir.startsWith("/storage/emulated/0") -> "Internal storage" + dir.removePrefix("/storage/emulated/0")
                dir.isNotEmpty() -> dir.trimStart('/')
                else -> null
            }
        }
        when {
            uri.authority == "com.android.externalstorage.documents" && docId.contains(':') -> {
                val volume = docId.substringBefore(':')
                val inside = docId.substringAfter(':').trim('/')
                val top = if (volume == "primary") "Internal storage" else "SD card"
                if (inside.contains('/')) top + "/" + inside.substringBeforeLast('/') else top
            }
            uri.authority == "com.android.providers.downloads.documents" ->
                (if (docId.startsWith("raw:")) fromPath(docId.removePrefix("raw:")) else null) ?: "Downloads"
            else -> {
                // no path: name the storage app (like "Google Drive"), with the favourite folder if it's in one
                val app = storageAppName(uri.authority)
                val fav = favoriteFolders().firstOrNull { (tree, _) ->
                    try {
                        val t = Uri.parse(tree)
                        t.authority == uri.authority && docId.startsWith(DocumentsContract.getTreeDocumentId(t).trimEnd('/') + "/")
                    } catch (e: Exception) {
                        false
                    }
                }?.second
                when {
                    app != null && fav != null && fav != app -> "$app/$fav"
                    else -> app ?: fav
                }
            }
        }
    } catch (e: Exception) {
        null
    }

    /** Name of the app behind a storage location (like "Google Drive"), or null. */
    private fun storageAppName(authority: String?): String? {
        if (authority == null) return null
        if (authority.startsWith("com.google.android.apps.docs")) return "Google Drive"
        return try {
            val info = packageManager.resolveContentProvider(authority, 0) ?: return null
            info.applicationInfo.loadLabel(packageManager).toString().ifEmpty { null }
        } catch (e: Exception) {
            null
        }
    }

    /** Favourite folders (tree uri, name), in the order they were added. */
    private fun favoriteFolders(): List<Pair<String, String>> = try {
        val arr = org.json.JSONArray(prefs.getString("fav_folders", "[]"))
        (0 until arr.length()).mapNotNull { k ->
            arr.optJSONObject(k)?.let { o ->
                val u = o.optString("uri")
                if (u.isEmpty()) null else u to o.optString("name").ifEmpty { "Folder" }
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun saveFavoriteFolders(list: List<Pair<String, String>>) {
        val arr = org.json.JSONArray()
        for ((u, n) in list) arr.put(org.json.JSONObject().put("uri", u).put("name", n))
        prefs.edit().putString("fav_folders", arr.toString()).apply()
    }

    private fun pickFavorite() {
        try {
            pickFavoriteLauncher.launch(null)
        } catch (e: Exception) {
            toast("No app available to pick folders")
        }
    }

    /** A folder picked in the system picker: kept (with permission to look inside) as a favourite. */
    private fun addFavoriteFolder(tree: Uri) {
        try {
            contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            // not needed to jump there; only nice to have
        }
        lifecycleScope.launch {
            val name = withContext(Dispatchers.IO) {
                try {
                    val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                    contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                } catch (e: Exception) {
                    null
                }
            } ?: tree.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.ifEmpty { null } ?: "Folder"
            val list = favoriteFolders().filter { it.first != tree.toString() } + (tree.toString() to name)
            saveFavoriteFolders(list)
            toast("“$name” added to favorite folders")
        }
    }

    /** Opens the file picker inside the favourite folder. */
    private fun openInFavorite(treeUri: String) {
        val start = try {
            val tree = Uri.parse(treeUri)
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        } catch (e: Exception) {
            null
        }
        try {
            openInFolderLauncher.launch(start)
        } catch (e: Exception) {
            toast("No app available to open files")
        }
    }

    private fun askRemoveFavorite(treeUri: String, name: String) {
        ZenBuilder()
            .setTitle("Remove “$name”?")
            .setMessage("It's only removed from your favorite folders; the folder and its files stay as they are.")
            .setPositiveButton("Remove") { _, _ ->
                saveFavoriteFolders(favoriteFolders().filter { it.first != treeUri })
                try {
                    contentResolver.releasePersistableUriPermission(Uri.parse(treeUri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) {
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
            .let { compactShow(it, 340) }
    }

    /** [at]: tab position to put it back at, or -1 for the end. */
    private fun reopenClosed(c: Store.Closed, at: Int = -1) {
        lifecycleScope.launch {
            try {
                val dir = withContext(Dispatchers.IO) { Store.restoreFromTrash(this@MainActivity, c) }
                val d = withContext(renderDispatcher) { openDoc(dir.name, dir, c.name) }
                if (docs.any { it.id == d.id }) { // already back
                    renderExec.execute { d.closeRenderer() }
                    return@launch
                }
                docs.add(if (at >= 0) at.coerceIn(0, docs.size) else docs.size, d)
                keepPairTogether()
                active = null
                activate(d)
                markDirty(d)
                saveSession()
                if (at < 0) toast("Reopened ${baseName(d.name)}")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "reopen", t)
                toast("Couldn't reopen: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    // ======================= pages =======================

    private fun togglePages() = setPagesVisible(pagesPanel.visibility != View.VISIBLE)

    /** The page overview on the left (thumbnails with ⋮ page actions). */
    private fun setPagesVisible(on: Boolean) {
        if (on && active == null) {
            toast("Open a PDF first")
            return
        }
        if ((pagesPanel.visibility == View.VISIBLE) != on) smoothLayout()
        pagesPanel.visibility = if (on) View.VISIBLE else View.GONE
        pagesPanelDivider.visibility = pagesPanel.visibility
        if (on) {
            pagesPanel.setDoc(active)
            pagesPanel.setCurrent(pdfView.currentPageIndex())
            pagesPanel.scrollToCurrent()
        } else {
            pagesPanel.setDoc(null)
        }
        setToolSelected(pagesBtn, on)
        if (!on) pagesBtn.imageTintList = ColorStateList.valueOf(0xFFD1D1D6.toInt())
    }

    /**
     * Tablets make dialogs very wide by default; keep them compact.
     * [widthDp] is the visible card width (the window adds 24dp inset on each side).
     */
    /**
     * Gives an AlertDialog the app's look: a sensible width (never wider than 90% of the screen),
     * a rounded card with a hairline edge, and calm blue buttons without all-caps.
     */
    /**
     * The top bar floats over the pages: the pen toolbar and the page list sit just below it, and the
     * pages start below it (and scroll under it). In full focus mode the bar is hidden and nothing is kept free.
     */
    private fun updateTopInset() {
        if (!::topBarRow.isInitialized || !::searchBar.isInitialized || !::pagesPanel.isInitialized) return
        val h = if (titleBar.visibility == View.VISIBLE && topBarRow.height > 0) topBarRow.bottom else 0
        if (h == topInsetPx) return
        topInsetPx = h
        (paletteBox.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.topMargin = h; paletteBox.layoutParams = it }
        for (v in listOf<View>(pagesPanel, pagesPanelDivider)) {
            (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.topMargin = h; v.layoutParams = it }
        }
        paneA.topInset = h.toFloat()
        paneB.topInset = h.toFloat()
        // the search bar sits under the top bar, right of the pen toolbar's row
        (searchBar.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.topMargin = h + dp(60); searchBar.layoutParams = it }
    }

    // ======================= search =======================

    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchCount: TextView
    private var searchResults: List<PdfSearch.Hit> = emptyList()
    private var searchIdx = -1
    private var searchJob: kotlinx.coroutines.Job? = null
    /** Text of each source PDF already read (doc id / file name), so a search runs fast after the first. */
    private val searchTexts = java.util.concurrent.ConcurrentHashMap<String, Array<PdfSearch.PageText?>>()
    private val searchLater = Runnable { runSearch() }

    /** A floating bar: the word to find, "3 of 12", previous / next, and close. */
    private fun buildSearchBar(): View {
        searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(4), dp(2))
            background = glass(20)
            elevation = dp(6).toFloat()
            visibility = View.GONE
        }
        searchBar.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_search)
            imageTintList = ColorStateList.valueOf(TEXT_DIM)
        }, LinearLayout.LayoutParams(dp(16), dp(16)))
        searchInput = EditText(this).apply {
            hint = "Search in this document"
            textSize = 14f
            setTextColor(TEXT)
            setHintTextColor(TEXT_DIM)
            background = null
            setSingleLine()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    // search as you type, a moment after the last key
                    removeCallbacks(searchLater)
                    postDelayed(searchLater, 350)
                }
            })
            setOnEditorActionListener { _, _, _ ->
                removeCallbacks(searchLater)
                if (searchResults.isNotEmpty() && searchJob?.isActive != true) stepSearch(1) else runSearch()
                hideKeyboard()
                true
            }
        }
        searchBar.addView(searchInput, LinearLayout.LayoutParams(dp(190), ViewGroup.LayoutParams.WRAP_CONTENT))
        searchCount = TextView(this).apply {
            textSize = 12f
            setTextColor(TEXT_DIM)
            minWidth = dp(54)
            gravity = Gravity.CENTER
        }
        searchBar.addView(searchCount)
        searchBar.addView(barIcon(R.drawable.ic_chevron_up, "Previous") { stepSearch(-1) }, LinearLayout.LayoutParams(dp(34), dp(36)))
        searchBar.addView(barIcon(R.drawable.ic_chevron_down, "Next") { stepSearch(1) }, LinearLayout.LayoutParams(dp(34), dp(36)))
        searchBar.addView(barIcon(R.drawable.ic_close, "Close search") { closeSearch() }, LinearLayout.LayoutParams(dp(34), dp(36)))
        return searchBar
    }

    private fun toggleSearch() {
        if (searchBar.visibility == View.VISIBLE) closeSearch() else openSearch()
    }

    private fun openSearch() {
        if (active == null) { toast("Open a PDF first"); return }
        popIn(searchBar)
        searchInput.requestFocus()
        searchInput.selectAll()
        (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.showSoftInput(searchInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        if (searchInput.text.isNotBlank()) runSearch()
    }

    private fun closeSearch() {
        searchInput.removeCallbacks(searchLater)
        searchJob?.cancel()
        hideKeyboard()
        popOut(searchBar)
        searchResults = emptyList()
        searchIdx = -1
        paneA.setSearchHits(emptyList(), -1)
        paneB.setSearchHits(emptyList(), -1)
    }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
            ?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchInput.clearFocus()
    }

    /** Looks for the typed word in the active document's text; marks every place and shows the first one from here on. */
    private fun runSearch() {
        if (!::searchBar.isInitialized || searchBar.visibility != View.VISIBLE) return
        val d = active ?: return
        val view = pdfView
        val q = searchInput.text.toString().trim()
        searchJob?.cancel()
        paneA.setSearchHits(emptyList(), -1)
        paneB.setSearchHits(emptyList(), -1)
        if (q.isEmpty()) {
            searchResults = emptyList(); searchIdx = -1
            searchCount.text = ""
            return
        }
        searchCount.text = "…"
        val pages = d.pages.toList()
        val sources = d.sources.toList()
        searchJob = lifecycleScope.launch {
            val hits = withContext(Dispatchers.IO) {
                val out = ArrayList<PdfSearch.Hit>()
                for (p in pages) {
                    if (p.src < 0) continue
                    val sp = sources.getOrNull(p.file) ?: continue
                    val key = d.id + "/" + sp.name
                    val texts = searchTexts[key] ?: try {
                        PdfSearch.extract(File(d.dir, sp.name), sp.w, sp.h).also { searchTexts[key] = it }
                    } catch (t: Throwable) {
                        Log.e(TAG, "search text", t)
                        null
                    } ?: continue
                    val t = texts.getOrNull(p.src) ?: continue
                    out.addAll(PdfSearch.find(p, t, q))
                }
                out
            }
            if (active !== d || pdfView !== view) return@launch
            searchResults = hits
            // the first place from the page on screen onwards
            val here = view.currentPageIndex()
            searchIdx = if (hits.isEmpty()) -1 else hits.indexOfFirst { d.pages.indexOf(it.page) >= here }.let { if (it < 0) 0 else it }
            view.setSearchHits(hits, searchIdx)
            if (searchIdx >= 0) view.showSearchHit(searchIdx)
            updateSearchCount()
        }
    }

    /** Previous (−1) or next (+1) place, going round at the ends. */
    private fun stepSearch(dir: Int) {
        val n = searchResults.size
        if (n == 0) return
        searchIdx = ((searchIdx + dir) % n + n) % n
        pdfView.showSearchHit(searchIdx)
        updateSearchCount()
    }

    private fun updateSearchCount() {
        val n = searchResults.size
        searchCount.text = when {
            n == 0 -> "No matches"
            else -> "${searchIdx + 1} of $n"
        }
    }

    /**
     * Animates the next layout change (bars appearing or hiding, panels opening, the two sides moving)
     * instead of jumping. The tab bar and the floating bars place themselves and are left out.
     */
    private fun smoothLayout() {
        val root = findViewById<ViewGroup>(android.R.id.content) ?: return
        if (!root.isLaidOut) return
        val t = android.transition.AutoTransition().apply {
            duration = 240
            interpolator = android.view.animation.PathInterpolator(0.2f, 0.8f, 0.2f, 1f)
            excludeChildren(tabScroll, true)
            excludeChildren(pagesPanel, true)
            excludeTarget(selBar, true)
            excludeTarget(lassoBar, true)
            excludeTarget(pageBadge, true)
            excludeTarget(zoomBtn, true)
            swapBtn?.let { excludeTarget(it, true) }
        }
        try {
            android.transition.TransitionManager.beginDelayedTransition(root, t)
        } catch (e: Exception) {
            // never let an animation get in the way
        }
    }

    /** A floating bar that was hidden appears with a short pop instead of blinking in. */
    /** A floating bar going away shrinks and fades instead of blinking out. */
    private fun popOut(v: View) {
        if (v.visibility != View.VISIBLE || v.tag == "hiding") return
        v.tag = "hiding"
        v.animate().cancel()
        v.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f).setDuration(130)
            .setInterpolator(android.view.animation.AccelerateInterpolator())
            .withEndAction {
                if (v.tag == "hiding") {
                    v.visibility = View.GONE
                    v.tag = null
                }
            }.start()
    }

    private fun popIn(v: View) {
        if (v.tag == "hiding") {
            // it was just going away: come back instead
            v.tag = null
            v.animate().cancel()
            v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120).start()
            return
        }
        if (v.visibility == View.VISIBLE) return
        v.visibility = View.VISIBLE
        v.alpha = 0f
        v.scaleX = 0.85f
        v.scaleY = 0.85f
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    /** Where the screen was last touched (raw px), so a window can grow out of what was tapped. */
    private var lastTouchX = -1f
    private var lastTouchY = -1f

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_UP) {
            lastTouchX = ev.rawX
            lastTouchY = ev.rawY
        }
        penGate(ev)?.let { return it }
        if (tabSwipe(ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    // ---- S Pen pressure gate for everything (buttons, menus): the same thresholds as the ink ----
    // A pen hovering just above the glass (near the speaker magnets, say) can report a faint touch; it shouldn't
    // press a button. A touch counts from when it presses past PEN_TOUCH, and ends when it fades below PEN_LIFT.
    private val PEN_TOUCH = 0.05f
    private val PEN_LIFT = 0.04f
    /** 0: not gating; 1: pen down but not pressing yet; 2: pressing (passed on); 3: faded (waiting to press again). */
    private var penState = 0

    /** Handles a pen-only touch; null when the event goes on as usual, else the result to return. */
    private fun penGate(ev: MotionEvent): Boolean? {
        val pen = ev.pointerCount == 1 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS
        fun send(action: Int): Boolean {
            val c = MotionEvent.obtain(ev)
            c.action = action
            val r = super.dispatchTouchEvent(c)
            c.recycle()
            return r
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!pen) { penState = 0; return null }
                if (ev.pressure >= PEN_TOUCH) { penState = 2; return null }
                penState = 1
                return true // not yet: it may only be hovering
            }
            MotionEvent.ACTION_MOVE -> when (penState) {
                0 -> return null
                1, 3 -> {
                    // pressing now: the touch starts here
                    if (pen && ev.pressure >= PEN_TOUCH) { penState = 2; send(MotionEvent.ACTION_DOWN) }
                    return true
                }
                else -> {
                    if (!pen) return null
                    if (ev.pressure < PEN_LIFT) {
                        // the pen let go (it's still near the glass): the touch ends here
                        penState = 3
                        send(MotionEvent.ACTION_UP)
                        return true
                    }
                    return null
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val st = penState
                penState = 0
                return if (st == 1 || st == 3) true else null
            }
            else -> return if (penState == 1 || penState == 3) true else null
        }
    }

    // ---------------- 3 or 4 finger swipe: the next / previous open file ----------------

    // ---- home (swipe down with 3+ fingers): the ensō, with only Open / New and the open files in the top bar ----

    /** Top bar pills that the home hides. */
    private val homeHides = ArrayList<View>()
    private var homeView: View? = null
    /** What the home hid, with how it was, to put it back exactly. */
    private val homeRestore = ArrayList<Pair<View, Int>>()
    private var homeFocus = 0

    private fun showHome() {
        if (homeView != null) return
        val row = paneRowView ?: return
        val stage = row.parent as? ViewGroup ?: return
        window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        dropSelection()
        if (::searchBar.isInitialized && searchBar.visibility == View.VISIBLE) toggleSearch()
        if (pagesPanel.visibility == View.VISIBLE) togglePages()
        // the top bar must show (it's hidden in full focus mode); focus mode comes back when a file is shown
        homeFocus = focusLevel
        if (focusLevel == 2) setFocusLevel(1)
        val cover = FrameLayout(this).apply {
            setBackgroundColor(BG)
            isClickable = true // the pages underneath can't be touched
            alpha = 0f
        }
        val dm = resources.displayMetrics
        val size = (minOf(row.width, row.height) * 0.84f).toInt().coerceAtMost((520 * dm.density).toInt())
        cover.addView(ImageView(this).apply { setImageResource(R.drawable.ic_launcher_fg) },
            FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        stage.addView(cover, stage.indexOfChild(row) + 1, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        homeView = cover
        cover.animate().alpha(1f).setDuration(220).start()
        homeRestore.clear()
        smoothLayout()
        for (v in homeHides + listOf(paletteBox, pageBadge.parent as View)) {
            homeRestore.add(v to v.visibility)
            v.visibility = View.GONE
        }
    }

    /** Back from the home to the file shown. */
    private fun hideHome() {
        val cover = homeView ?: return
        homeView = null
        smoothLayout()
        for ((v, vis) in homeRestore) v.visibility = vis
        homeRestore.clear()
        if (homeFocus == 2) setFocusLevel(2)
        cover.animate().cancel()
        cover.animate().alpha(0f).setDuration(200).withEndAction { (cover.parent as? ViewGroup)?.removeView(cover) }.start()
    }

    /**
     * How far apart the fingers are now compared with when they joined (mean distance from their centre),
     * or null while the fingers are too close together to tell.
     */
    private fun pinchSpread(ev: MotionEvent): Float? {
        var cx0 = 0f; var cy0 = 0f; var cx1 = 0f; var cy1 = 0f; var n = 0
        for (i in 0 until ev.pointerCount) {
            if (ev.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) continue
            val st = swipeStart.get(ev.getPointerId(i)) ?: continue
            val r = rawOf(ev, i)
            cx0 += st[0]; cy0 += st[1]; cx1 += r[0]; cy1 += r[1]; n++
        }
        if (n < 3) return null
        cx0 /= n; cy0 /= n; cx1 /= n; cy1 /= n
        var d0 = 0f; var d1 = 0f
        for (i in 0 until ev.pointerCount) {
            if (ev.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) continue
            val st = swipeStart.get(ev.getPointerId(i)) ?: continue
            val r = rawOf(ev, i)
            d0 += kotlin.math.hypot(st[0] - cx0, st[1] - cy0)
            d1 += kotlin.math.hypot(r[0] - cx1, r[1] - cy1)
        }
        if (d0 / n < dp(20)) return null
        return d1 / d0
    }

    /** When the last finger landed (fingers rarely land together, so switching files waits for them). */
    private var lastFingerDownAt = 0L

    // ---- double tap with 4 or 5 fingers: save in place ----
    private var touchDownAt = 0L
    private var maxFingers = 0
    private var fingersMoved = false
    private var lastMultiTapAt = 0L

    /** Saves the file on screen in place (or opens the Save window if it has nowhere to go back to). */
    private fun quickSave() {
        window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        val d = active ?: return
        val target = d.saveUri ?: d.originUri
        if (target != null) writeDoc(d, Uri.parse(target), isSave = true, fromPicker = false)
        else showSaveDialog(d)
    }

    // ---- double tap with two or more fingers: save in place ----
    private var lastTwoTapAt = 0L
    /** The S Pen took part in this touch (a palm and the pen aren't a two-finger tap). */
    private var penInTouch = false

    private fun twoFingerTap(ev: MotionEvent) {
        val tap = maxFingers >= 2 && !fingersMoved && !swipeSwitched && !penInTouch && ev.eventTime - touchDownAt < 300
        if (!tap || homeView != null || overviewView != null) {
            lastTwoTapAt = 0L
            return
        }
        if (ev.eventTime - lastTwoTapAt < 400) {
            lastTwoTapAt = 0L
            quickSave()
        } else lastTwoTapAt = ev.eventTime
    }

    /** This swipe went up and opened the overview (not a slide). */
    private var swipeUp = false

    // ---- overview (full focus mode, swipe up with 3+ fingers): every open file as a card, like on a Mac ----

    /** Small pictures of each file (or side-by-side pair, under its left file's id) as last seen. */
    private val docShots = HashMap<String, android.graphics.Bitmap>()
    /** A drawn page for files not seen yet this session (used until a screen picture exists). */
    private val docThumbs = HashMap<String, android.graphics.Bitmap>()
    private var overviewView: View? = null

    /** Keeps a small picture of what's on screen now, under the shown file (or pair). */
    private fun captureShot() {
        val row = paneRowView ?: return
        val cur = active ?: return
        if (row.width <= 0 || row.height <= 0) return
        val key = (tabUnits().firstOrNull { u -> u.any { it === cur } }?.get(0) ?: cur).id
        val k = 0.3f
        try {
            val bmp = android.graphics.Bitmap.createBitmap(
                (row.width * k).toInt().coerceAtLeast(1), (row.height * k).toInt().coerceAtLeast(1),
                android.graphics.Bitmap.Config.ARGB_8888,
            )
            val c = android.graphics.Canvas(bmp)
            c.scale(k, k)
            val tx = row.translationX
            row.translationX = 0f
            row.draw(c)
            row.translationX = tx
            docShots.put(key, bmp)?.recycle()
        } catch (t: Throwable) {
            Log.w(TAG, "overview picture", t)
        }
    }

    private fun showOverview() {
        if (overviewView != null) return
        val row = paneRowView ?: return
        val stage = row.parent as? ViewGroup ?: return
        captureShot()
        val units = tabUnits().toMutableList() // reordered by dragging a card
        if (units.isEmpty() || stage.width <= 0) return
        window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        val sw = stage.width.toFloat()
        // one row, four cards across the screen; more are reached by sliding the row
        val gap = dp(20)
        val cardW = ((sw - gap * 5) / 4).toInt()
        val aspect = if (row.width > 0) row.height.toFloat() / row.width else 0.65f
        val imgH = (cardW * aspect).toInt()

        val dim = android.graphics.drawable.ColorDrawable(0xE6000000.toInt()).apply { alpha = 0 }
        val root = FrameLayout(this).apply {
            background = dim
            isClickable = true
        }
        var closing = false
        lateinit var close: (Int) -> Unit // index of the chosen card, or -1 for none
        root.setOnClickListener { close(-1) }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            isFillViewport = true
            setOnClickListener { close(-1) }
        }
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER // fewer than four: centred
            isClickable = true
            setOnClickListener { close(-1) }
        }
        /** Puts the cards in the row in their order, with a small + before, between and after them. */
        var relayoutRow: () -> Unit = {}
        scroll.addView(line, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val cards = ArrayList<View>()
        val pics = ArrayList<View>()
        /** Each name under a card and its file, so a rename shows here too. */
        val nameLabels = ArrayList<Pair<TextView, Doc>>()
        var shownAt = 0
        for ((k, unit) in units.withIndex()) {
            val shown = unit.any { it === active }
            if (shown) shownAt = k
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                setOnClickListener { close(cards.indexOf(this)) }
            }
            val shot = docShots[unit[0].id]
            val pic: View = if (shot != null && !shot.isRecycled) ImageView(this).apply {
                setImageBitmap(shot)
                scaleType = ImageView.ScaleType.CENTER_CROP
            } else ImageView(this).apply {
                // not seen yet in this session: the page it was left at (drawn once, then kept)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val first = unit[0]
                val kept = docThumbs[first.id]?.takeIf { !it.isRecycled }
                if (kept != null) setImageBitmap(kept)
                else if (first.pageCount > 0) {
                    val page = first.pages[lastPageOf(first).coerceIn(0, first.pageCount - 1)]
                    pagesPanel.thumbnail(first, page, cardW) { bmp ->
                        if (bmp != null && !first.closed) {
                            docThumbs.put(first.id, bmp)?.recycle()
                            setImageBitmap(bmp)
                        }
                    }
                }
            }
            val bw = dp(2)
            pic.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0xFF1C1C1E.toInt())
                // the file on screen now: a dim blue border
                setStroke(bw, if (shown) 0x990A84FF.toInt() else 0x00000000)
            }
            pic.clipToOutline = true
            pic.setPadding(bw, bw, bw, bw)
            val frame = FrameLayout(this)
            frame.addView(pic, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            if (unit.size == 2) {
                // a side-by-side pair: its icon on top of the card, in the middle; tap it to show the two separately
                frame.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_side_by_side)
                    imageTintList = ColorStateList.valueOf(if (shown) ACCENT else TEXT)
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), oval(0xCC1C1C1E.toInt()), null)
                    elevation = dp(4).toFloat()
                    contentDescription = "Show separately"
                    tooltipText = "Show separately"
                    setOnClickListener {
                        if (closing) return@setOnClickListener
                        val p = pairOf(unit[0]) ?: return@setOnClickListener
                        ZenBuilder()
                            .setTitle("Show separately?")
                            .setMessage("“${baseName(p.left.name)}” and “${baseName(p.right.name)}” will be two separate tabs again.")
                            .setPositiveButton("Show separately") { _, _ ->
                                if (pairs.contains(p)) {
                                    // then straight to one of them (the one in use, or the left one)
                                    val keep = if (active === p.left || active === p.right) active else p.left
                                    for (x in unit) docShots.remove(x.id) // the pair's picture belonged to both
                                    close(-1)
                                    ungroup(p, keep = keep)
                                    if (keep != null && docs.contains(keep) && active !== keep) activate(keep)
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .create()
                            .let { compactShow(it, 360) }
                    }
                }, FrameLayout.LayoutParams(dp(32), dp(32), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(8) })
            }
            card.addView(frame, LinearLayout.LayoutParams(cardW, imgH))
            // the name(s) under the card: tap one to rename that file (the tabs and this card follow)
            val names = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                if (unit.size == 2) {
                    // a pair looks as it does in the top bar: one outlined capsule (bluer while it's on screen),
                    // the side-by-side icon in front, and a thin line between the two names
                    setPadding(dp(2), dp(2), dp(4), dp(2))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(0x14FFFFFF)
                        setStroke(dp(1), if (shown) 0x800A84FF.toInt() else 0x400A84FF)
                    }
                    addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_side_by_side)
                        imageTintList = ColorStateList.valueOf(if (shown) ACCENT else TEXT_DIM)
                        setPadding(dp(6), dp(5), dp(4), dp(5))
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }, LinearLayout.LayoutParams(dp(26), dp(24)))
                } else gravity = Gravity.CENTER
            }
            for ((j, doc) in unit.withIndex()) {
                if (j > 0) names.addView(View(this).apply { setBackgroundColor(0x40FFFFFF) },
                    LinearLayout.LayoutParams(1, dp(14)).apply { marginStart = dp(1); marginEnd = dp(1) })
                val nameView = TextView(this).apply {
                    text = baseName(doc.name)
                    textSize = 12f
                    setTextColor(if (shown) TEXT else 0xFFD1D1D6.toInt())
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                    background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, rounded(Color.WHITE, 6))
                    contentDescription = "Rename ${baseName(doc.name)}"
                    setOnClickListener { if (!closing && docs.contains(doc)) showRenameDialog(doc) }
                }
                markUnsaved(nameView, doc, shown)
                nameLabels.add(nameView to doc)
                names.addView(nameView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (unit.size == 1) width = ViewGroup.LayoutParams.WRAP_CONTENT
                    if (unit.size == 1) weight = 0f
                })
            }
            card.addView(names, LinearLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            card.alpha = 0f // they appear with the opening animation
            cards.add(card)
            // hold a card and move it sideways to reorder the files (the tabs follow). The views keep their places
            // while dragging (moving a view would end the touch); the others shift aside, and the row is put in
            // its new order when the finger lifts.
            var dragging = false
            var lastRawX = 0f
            var fromIdx = 0
            var slot = 0
            // resting over another single file's card: it lights up, and letting go there shows the two side by side
            var hoverOn: View? = null
            var pairWith: View? = null
            val armPair = Runnable {
                val h = hoverOn
                if (dragging && h != null) {
                    pairWith = h
                    window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    h.animate().scaleX(0.9f).scaleY(0.9f).alpha(0.75f).setDuration(140).start()
                }
            }
            fun disarm() {
                card.removeCallbacks(armPair)
                pairWith?.animate()?.scaleX(1f)?.scaleY(1f)?.alpha(1f)?.setDuration(140)?.start()
                pairWith = null
                hoverOn = null
            }
            card.setOnLongClickListener {
                if (closing) return@setOnLongClickListener false
                dragging = true
                fromIdx = cards.indexOf(card)
                slot = fromIdx
                card.parent?.requestDisallowInterceptTouchEvent(true)
                window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                card.elevation = dp(12).toFloat()
                card.animate().scaleX(1.06f).scaleY(1.06f).setDuration(120).start()
                true
            }
            // flick or drag a card up to close that file (or pair)
            var downRawX = 0f
            var downRawY = 0f
            var lifting = false
            val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
            card.setOnTouchListener { _, e ->
                val step = (cardW + gap).toFloat()
                if (!dragging && !closing) {
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { downRawX = e.rawX; downRawY = e.rawY; lifting = false }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = e.rawX - downRawX
                            val dy = e.rawY - downRawY
                            if (!lifting && -dy > slop * 2 && -dy > kotlin.math.abs(dx) * 1.3f) {
                                lifting = true
                                card.cancelLongPress()
                                card.isPressed = false
                                card.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                            if (lifting) {
                                val up = minOf(0f, dy)
                                card.translationY = up
                                card.alpha = (1f + up / (imgH * 1.6f)).coerceIn(0.2f, 1f)
                                return@setOnTouchListener true
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (lifting) {
                            lifting = false
                            val up = -card.translationY
                            val unit = units.getOrNull(cards.indexOf(card))
                            if (e.actionMasked == MotionEvent.ACTION_UP && up > imgH * 0.45f && unit != null) {
                                if (unit.any { it.unsaved || it.busy }) {
                                    // unsaved changes: ask first, the usual way (the overview steps aside)
                                    card.animate().translationY(0f).alpha(1f).setDuration(160).start()
                                    close(-1)
                                    for (x in unit) if (docs.contains(x)) confirmClose(x)
                                } else {
                                    card.animate().translationY(-root.height.toFloat()).alpha(0f).setDuration(200)
                                        .withEndAction {
                                            val k = cards.indexOf(card)
                                            if (k >= 0) { cards.removeAt(k); units.removeAt(k) }
                                            relayoutRow()
                                            for (x in unit) if (docs.contains(x) && !x.closed) closeDoc(x)
                                            if (cards.isEmpty()) close(-1)
                                        }.start()
                                    window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                                }
                            } else card.animate().translationY(0f).alpha(1f).setDuration(160).start()
                            return@setOnTouchListener true
                        }
                    }
                }
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> lastRawX = e.rawX
                    MotionEvent.ACTION_MOVE -> if (dragging) {
                        card.parent?.requestDisallowInterceptTouchEvent(true)
                        card.translationX += e.rawX - lastRawX
                        lastRawX = e.rawX
                        // near the screen's edge: the row scrolls along (the card stays under the finger)
                        val edge = dp(48)
                        val by = when {
                            e.rawX < edge -> -dp(14)
                            e.rawX > root.width - edge -> dp(14)
                            else -> 0
                        }
                        if (by != 0) {
                            val before = scroll.scrollX
                            scroll.scrollBy(by, 0)
                            card.translationX += scroll.scrollX - before
                        }
                        // a card gives way only once the held one has gone a quarter past its middle, so the held
                        // card can rest over its middle (for side by side) without it moving
                        val rel = card.translationX / step
                        val moveBy = if (rel >= 0) maxOf(0, kotlin.math.floor(rel - 0.25f).toInt())
                            else -maxOf(0, kotlin.math.floor(-rel - 0.25f).toInt())
                        val target = (fromIdx + moveBy).coerceIn(0, cards.size - 1)
                        // over the middle of another card (both single files)?
                        val myCx = card.left + card.translationX + card.width / 2f
                        val myUnit = units.getOrNull(cards.indexOf(card))
                        val over = cards.firstOrNull { c ->
                            c !== card && units.getOrNull(cards.indexOf(c))?.size == 1 && myUnit?.size == 1 &&
                                kotlin.math.abs(c.left + c.translationX + c.width / 2f - myCx) < cardW * 0.22f
                        }
                        if (over !== hoverOn) {
                            disarm()
                            if (over != null) { hoverOn = over; card.postDelayed(armPair, 400) }
                        }
                        if (target != slot) {
                            slot = target
                            for ((k, c) in cards.withIndex()) {
                                if (c === card) continue
                                val shift = when {
                                    k in (fromIdx + 1)..slot -> -step
                                    k in slot until fromIdx -> step
                                    else -> 0f
                                }
                                if (c.translationX != shift) c.animate().translationX(shift).setDuration(160).start()
                            }
                            window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                        val partner = if (e.actionMasked == MotionEvent.ACTION_UP) pairWith else null
                        val partnerDoc = partner?.let { units.getOrNull(cards.indexOf(it))?.get(0) }
                        val myDoc = units.getOrNull(cards.indexOf(card))?.get(0)
                        disarm()
                        if (partnerDoc != null && myDoc != null && partnerDoc !== myDoc) {
                            // dropped on another file: everything goes back where it was, then it asks about side by
                            // side (it on the left, this one on the right)
                            dragging = false
                            card.elevation = 0f
                            card.animate().translationX(0f).scaleX(1f).scaleY(1f).setDuration(160).start()
                            for (c in cards) if (c !== card) c.animate().translationX(0f).setDuration(160).start()
                            ZenBuilder()
                                .setTitle("Show side by side?")
                                .setMessage("“${baseName(partnerDoc.name)}” on the left and “${baseName(myDoc.name)}” on the right, grouped in one tab.")
                                .setPositiveButton("Show side by side") { _, _ ->
                                    if (!closing && docs.contains(partnerDoc) && docs.contains(myDoc)) {
                                        close(-1)
                                        groupPair(partnerDoc, myDoc, focus = myDoc)
                                        saveSession()
                                    }
                                }
                                .setNegativeButton("Cancel", null)
                                .create()
                                .let { compactShow(it, 360) }
                            return@setOnTouchListener true
                        }
                        dragging = false
                        val from = fromIdx
                        val to = slot
                        card.post {
                            if (to != from) {
                                // the files' order, then the row's
                                val u = units.removeAt(from); units.add(to, u)
                                val c = cards.removeAt(from); cards.add(to, c)
                                docs.clear()
                                for (x in units) docs.addAll(x)
                                for (v in cards) if (v !== card) { v.animate().cancel(); v.translationX = 0f }
                                relayoutRow()
                                card.translationX -= (to - from) * step
                                rebuildTabs()
                                saveSession()
                            }
                            card.elevation = 0f
                            card.animate().translationX(0f).scaleX(1f).scaleY(1f).setDuration(180).start()
                        }
                    }
                }
                false // the card still gets its tap and hold
            }
            pics.add(pic)
        }
        relayoutRow = {
            line.removeAllViews()
            // a dim + in each gap: a new note right there in the order (before the card after it, or at the end)
            fun plus(before: Doc?): View = TextView(this).apply {
                text = "+"
                textSize = 18f
                setTextColor(0x59FFFFFF)
                gravity = Gravity.CENTER
                background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, oval(Color.WHITE))
                contentDescription = "New note here"
                setOnClickListener {
                    if (closing) return@setOnClickListener
                    close(-1)
                    askNewNote(insertBefore = before)
                }
            }
            for (k in 0..cards.size) {
                line.addView(plus(units.getOrNull(k)?.get(0)), LinearLayout.LayoutParams(gap, imgH))
                cards.getOrNull(k)?.let { c ->
                    c.animate().cancel()
                    line.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
            }
        }
        relayoutRow()
        // renamed (here or anywhere): the names under the cards follow the tabs
        onTabsRebuilt = {
            for ((tv, doc) in nameLabels) {
                tv.text = baseName(doc.name)
                markUnsaved(tv, doc, doc === active)
                tv.contentDescription = "Rename ${baseName(doc.name)}"
            }
        }
        stage.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overviewView = root

        val ease = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
        // opening: the dark fades in over the page (which stays as it is) and the cards rise into place
        fun openRowBody() {
            // the file on screen starts in the middle of the row (as far as the row allows)
            scroll.scrollTo((gap + shownAt * (cardW + gap) + cardW / 2 - scroll.width / 2).coerceAtLeast(0), 0)
            android.animation.ValueAnimator.ofInt(0, 255).apply {
                duration = 220
                addUpdateListener { dim.alpha = it.animatedValue as Int }
                start()
            }
            // the row grows out of the middle of the screen: every card starts there, small, and spreads out
            // sideways to its place (the farther it goes, the longer it takes)
            val midX = root.width / 2f
            for (c in cards) {
                val cx = c.left + c.width / 2f - scroll.scrollX
                val dx = midX - cx
                c.translationX = dx
                c.scaleX = 0.4f; c.scaleY = 0.4f
                c.alpha = 0f
                val far = (kotlin.math.abs(dx) / root.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                c.animate().translationX(0f).scaleX(1f).scaleY(1f).alpha(1f)
                    .setStartDelay(20L).setDuration((300 + 180 * far).toLong()).setInterpolator(ease).start()
            }
            // the + signs come in once the cards are in place
            for (k in 0 until line.childCount) {
                val v = line.getChildAt(k)
                if (v in cards) continue
                v.alpha = 0f
                v.animate().alpha(1f).setStartDelay(320L).setDuration(200).start()
            }
        }
        // once laid out (the cards' places are known), before the first frame is drawn
        root.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                root.viewTreeObserver.removeOnPreDrawListener(this)
                openRowBody()
                return true
            }
        })

        // closing: the cards sink and fade, then the dark fades away
        close = close@{ chosen ->
            if (closing) return@close
            closing = true
            overviewView = null
            onTabsRebuilt = null
            if (chosen in units.indices && (units[chosen].none { it === active } || homeView != null) && docs.contains(units[chosen][0])) {
                activate(units[chosen][0]) // underneath, while the overview covers it
            }
            // the row draws back into the middle of the screen
            for (k in 0 until line.childCount) line.getChildAt(k).let { v -> if (v !in cards) v.animate().alpha(0f).setDuration(120).start() }
            val midX = root.width / 2f
            for ((k, c) in cards.withIndex()) {
                c.animate().cancel()
                val cx = c.left + c.width / 2f - scroll.scrollX
                c.animate().alpha(0f).translationX(midX - cx).scaleX(0.4f).scaleY(0.4f)
                    .setStartDelay(if (k == chosen) 40L else 0L).setDuration(240).setInterpolator(ease).start()
            }
            android.animation.ValueAnimator.ofInt(dim.alpha, 0).apply {
                duration = 240
                startDelay = 60
                addUpdateListener { dim.alpha = it.animatedValue as Int }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: android.animation.Animator) {
                        (root.parent as? ViewGroup)?.removeView(root)
                    }
                })
                start()
            }
        }
    }

    /** The row holding the page canvases (what slides when swiping between files). */
    private var paneRowView: View? = null

    /** A swipe with 3+ fingers is under way: the pages got a cancel and see nothing until all fingers are up. */
    private var swiping = false
    /** This swipe already switched files (one switch per swipe). */
    private var swipeSwitched = false
    /** Where each finger was when it joined the swipe (raw px), by pointer id. */
    private val swipeStart = android.util.SparseArray<FloatArray>()

    private fun fingers(ev: MotionEvent, skip: Int = -1): Int {
        var n = 0
        for (k in 0 until ev.pointerCount) if (k != skip && ev.getToolType(k) == MotionEvent.TOOL_TYPE_FINGER) n++
        return n
    }

    private fun hasPen(ev: MotionEvent): Boolean {
        for (k in 0 until ev.pointerCount) {
            val t = ev.getToolType(k)
            if (t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER) return true
        }
        return false
    }

    /** Raw screen position of pointer [k] (rawX/rawY only cover the first one). */
    private fun rawOf(ev: MotionEvent, k: Int): FloatArray {
        val ox = ev.rawX - ev.x
        val oy = ev.rawY - ev.y
        return floatArrayOf(ev.getX(k) + ox, ev.getY(k) + oy)
    }

    /**
     * Three or four fingers moved together sideways: left shows the next open file, right the previous one, in the
     * tabs' order (a side-by-side pair counts as one). Returns true while the swipe owns the touches.
     */
    private fun tabSwipe(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swiping = false
                swipeStart.clear()
                touchDownAt = ev.eventTime
                maxFingers = 1
                fingersMoved = false
                swipeSwitched = false
                penInTouch = hasPen(ev)
                swipeStart.put(ev.getPointerId(0), rawOf(ev, 0))
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val k = ev.actionIndex
                swipeStart.put(ev.getPointerId(k), rawOf(ev, k))
                maxFingers = maxOf(maxFingers, fingers(ev))
                lastFingerDownAt = ev.eventTime
                if (!swiping && overviewView == null && fingers(ev) >= 3 && !hasPen(ev) && docs.isNotEmpty()) {
                    swiping = true
                    swipeSwitched = false
                    // the fingers start counting from here
                    for (i in 0 until ev.pointerCount) swipeStart.put(ev.getPointerId(i), rawOf(ev, i))
                    // whatever the pages were doing with the first fingers (pinch, ink) stops
                    val c = MotionEvent.obtain(ev)
                    c.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(c)
                    c.recycle()
                    return true
                }
                return swiping
            }
            MotionEvent.ACTION_MOVE -> {
                if (hasPen(ev)) penInTouch = true
                if (!swiping) {
                    // two fingers: did they move (then it's a pinch or pan, not a tap)?
                    if (!fingersMoved) for (i in 0 until ev.pointerCount) {
                        val st = swipeStart.get(ev.getPointerId(i)) ?: continue
                        val r = rawOf(ev, i)
                        if (kotlin.math.hypot(r[0] - st[0], r[1] - st[1]) > dp(12)) { fingersMoved = true; break }
                    }
                    return false
                }
                if (overviewView != null) return true
                var sx = 0f; var sy = 0f; var n = 0
                for (i in 0 until ev.pointerCount) {
                    if (ev.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) continue
                    val st = swipeStart.get(ev.getPointerId(i)) ?: continue
                    val r = rawOf(ev, i)
                    sx += r[0] - st[0]; sy += r[1] - st[1]; n++
                }
                if (n < 3) return true // a finger was lifted: hold where it is
                val dx = sx / n
                val dy = sy / n
                if (kotlin.math.hypot(dx, dy) > dp(20)) fingersMoved = true
                if (!swipeSwitched) {
                    val spread = pinchSpread(ev)
                    if (dy > dp(60) && dy > 1.5f * kotlin.math.abs(dx)) {
                        // a swipe down: focus mode on / off
                        swipeSwitched = true
                        swipeUp = true
                        window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                        setFocusLevel(if (focusLevel == 2) 1 else 2)
                    } else if (homeView != null) {
                        // on the home: only up (overview) and down
                        if (dy < -dp(60) && -dy > 1.5f * kotlin.math.abs(dx)) {
                            swipeSwitched = true
                            swipeUp = true
                            showOverview()
                        }
                    } else if (dy < -dp(60) && -dy > 1.5f * kotlin.math.abs(dx)) {
                        // a swipe up shows every open file to pick from
                        swipeSwitched = true
                        swipeUp = true
                        showOverview()
                    } else if (fingers(ev) in 3..4 &&
                        (spread == null || spread in 0.85f..1.18f) &&
                        kotlin.math.abs(dx) > dp(32) && kotlin.math.abs(dx) > 1.2f * kotlin.math.abs(dy)) {
                        // switching files: three or four fingers moving together
                        // (not spreading or closing, which is a pinch)
                        swipeSwitched = true
                        slideStart(if (dx < 0) 1 else -1, dx)
                    }
                } else slideTo(dx)
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                swipeStart.remove(ev.getPointerId(ev.actionIndex))
                return swiping
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                swipeStart.clear()
                if (ev.actionMasked == MotionEvent.ACTION_UP) twoFingerTap(ev)
                if (swiping) {
                    swiping = false
                    if (swipeSwitched && !swipeUp) slideEnd(ev.actionMasked == MotionEvent.ACTION_UP)
                    swipeUp = false
                    return true
                }
                return false
            }
        }
        return swiping
    }

    // ---- the slide: the file on screen moves with the fingers and the next one comes in beside it (like macOS) ----

    /** 1: towards the next file (fingers left), -1: the previous one. */
    private var slideDir = 0
    /** The file shown before the slide (to go back to), or null when there's nothing that way (a short rubber band). */
    private var slideFrom: Doc? = null
    /** A picture of what was on screen, moving with the fingers above the incoming file. */
    private var slideShot: ImageView? = null
    private var slideAnim: android.animation.ValueAnimator? = null
    /** Recent offsets with their times, for the speed when the fingers lift. */
    private var slideD = 0f
    private var slidePrevD = 0f
    private var slidePrevT = 0L
    private var slideLastT = 0L

    private fun slideGap() = dp(24).toFloat()

    private fun slideStart(dir: Int, dx: Float) {
        slideAnim?.end()
        edgeHoldFired = false
        val row = paneRowView ?: return
        val stage = row.parent as? ViewGroup ?: return
        slideDir = dir
        slideFrom = null
        val units = tabUnits()
        val cur = units.indexOfFirst { u -> u.any { it === active } }
        val next = units.getOrNull((if (cur < 0) 0 else cur) + dir)
        if (next != null && row.width > 0 && row.height > 0) {
            // a picture of the screen as it is, then the next file goes live underneath it
            val shot = try {
                android.graphics.Bitmap.createBitmap(row.width, row.height, android.graphics.Bitmap.Config.ARGB_8888)
                    .also { row.draw(android.graphics.Canvas(it)) }
            } catch (t: Throwable) {
                null
            }
            if (shot != null) {
                val iv = ImageView(this).apply { setImageBitmap(shot); scaleType = ImageView.ScaleType.FIT_XY }
                stage.addView(iv, stage.indexOfChild(row) + 1, FrameLayout.LayoutParams(row.width, row.height))
                iv.x = row.left.toFloat(); iv.y = row.top.toFloat()
                slideShot = iv
                slideFrom = active
                window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                activate(next[0]) // a pair opens side by side
            }
        }
        slideD = 0f; slidePrevD = 0f
        slidePrevT = android.os.SystemClock.uptimeMillis(); slideLastT = slidePrevT
        slideTo(dx)
    }

    /** Places both screens for a finger offset [dx] (only towards the chosen side). */
    private fun slideTo(dx: Float) {
        val row = paneRowView ?: return
        val w = row.width.toFloat()
        val d = if (slideDir > 0) minOf(dx, 0f) else maxOf(dx, 0f)
        val now = android.os.SystemClock.uptimeMillis()
        if (now - slideLastT > 0) { slidePrevD = slideD; slidePrevT = slideLastT }
        slideD = d; slideLastT = now
        val shot = slideShot
        if (shot != null) {
            shot.translationX = d.coerceIn(-w, w)
            row.translationX = slideDir * (w + slideGap()) + d
        } else {
            // nothing that way: it gives a little and springs back; pulled and held there, it offers a new note
            row.translationX = d * 0.25f
            if (kotlin.math.abs(d) > dp(90)) {
                if (!edgeHoldPosted && !edgeHoldFired) {
                    edgeHoldPosted = true
                    row.postDelayed(edgeHold, 500)
                }
            } else if (edgeHoldPosted) {
                edgeHoldPosted = false
                row.removeCallbacks(edgeHold)
            }
        }
    }

    /** Held past the first or last file: the New note window (once per swipe). */
    private var edgeHoldPosted = false
    private var edgeHoldFired = false
    private val edgeHold = Runnable {
        edgeHoldPosted = false
        if (!swiping || slideShot != null || edgeHoldFired) return@Runnable
        edgeHoldFired = true
        window.decorView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        // past the first file: the new note goes first; past the last: at the end
        askNewNote(insertBefore = if (slideDir < 0) tabUnits().firstOrNull()?.get(0) else null)
    }

    /** Fingers lifted: finishes the switch if moved far or fast enough, otherwise slides back. */
    private fun slideEnd(lifted: Boolean) {
        val row = paneRowView ?: return
        if (edgeHoldPosted) { edgeHoldPosted = false; row.removeCallbacks(edgeHold) }
        val w = row.width.toFloat()
        val dt = (slideLastT - slidePrevT).coerceAtLeast(1L)
        val speed = (slideD - slidePrevD) / dt * 1000f // px per second, towards the left when negative
        val toward = -slideDir * speed // positive: moving on towards the next file
        val commit = lifted && slideShot != null &&
            (kotlin.math.abs(slideD) > w * 0.3f || toward > dp(600))
        val from = slideD
        val to = if (commit) -slideDir * (w + slideGap()) else 0f
        val shot = slideShot
        val back = slideFrom
        val anim = android.animation.ValueAnimator.ofFloat(from, to)
        anim.duration = (180 + 160 * kotlin.math.abs(to - from) / maxOf(w, 1f)).toLong().coerceAtMost(320L)
        anim.interpolator = android.view.animation.DecelerateInterpolator(1.8f)
        anim.addUpdateListener {
            val d = it.animatedValue as Float
            if (shot != null) {
                shot.translationX = d
                row.translationX = slideDir * (w + slideGap()) + d
            } else row.translationX = d * 0.25f
        }
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            private var done = false
            override fun onAnimationEnd(a: android.animation.Animator) {
                if (done) return
                done = true
                if (slideAnim === anim) slideAnim = null
                row.translationX = 0f
                if (shot != null) {
                    // slid back: the first file again, under the picture of it, which then goes away
                    if (!commit && back != null && docs.contains(back) && !back.closed) activate(back)
                    shot.post {
                        (shot.parent as? ViewGroup)?.removeView(shot)
                        (shot.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.recycle()
                    }
                }
                if (slideShot === shot) slideShot = null
                slideFrom = null
            }
        })
        slideAnim = anim
        anim.start()
    }


    /**
     * Shows a dialog in the app's look ([compact]) that grows smoothly out of the point last tapped
     * (and fades away when closed).
     */
    /** Button actions of each dialog made with [ZenBuilder], so the dialog can animate away before running them. */
    private val dialogButtons = java.util.WeakHashMap<AlertDialog, Map<Int, android.content.DialogInterface.OnClickListener?>>()
    private val closingDialogs = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Dialog, Boolean>())

    /** How dark the screen gets behind a dialog. */
    private val dialogDim = 0.45f

    /** Fades the darkening behind [dialog] from [from] to [to] along with its animation. */
    private fun animateDim(dialog: Dialog, from: Float, to: Float, ms: Long) {
        val win = dialog.window ?: return
        if (from == to) return
        android.animation.ValueAnimator.ofFloat(from, to).apply {
            duration = ms
            addUpdateListener {
                try {
                    if (dialog.isShowing) win.setDimAmount(it.animatedValue as Float)
                } catch (ignored: Exception) {
                }
            }
            start()
        }
    }

    /**
     * Grows [dialog] out of the point last tapped (the reverse is [closeDialog]); its darkening fades in
     * at the same time. Call right after show().
     */
    private fun growIn(dialog: Dialog, dim: Float) {
        val decor = dialog.window?.decorView ?: return
        decor.alpha = 0f
        if (dim > 0f) {
            dialog.window?.setDimAmount(0f)
            animateDim(dialog, 0f, dim, 220)
        }
        decor.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnPreDrawListener(this)
                val loc = IntArray(2)
                decor.getLocationOnScreen(loc)
                if (lastTouchX >= 0f && decor.width > 0) {
                    decor.pivotX = lastTouchX - loc[0]
                    decor.pivotY = lastTouchY - loc[1]
                } else {
                    decor.pivotX = decor.width / 2f
                    decor.pivotY = decor.height / 2f
                }
                decor.scaleX = 0.35f
                decor.scaleY = 0.35f
                decor.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0.9f, 0.25f, 1f)).start()
                return true
            }
        })
    }

    /** AlertDialog.Builder that remembers its button actions (see [takeOverClosing]). */
    private inner class ZenBuilder : AlertDialog.Builder(this@MainActivity) {
        private val handlers = HashMap<Int, android.content.DialogInterface.OnClickListener?>()

        override fun setPositiveButton(text: CharSequence?, listener: android.content.DialogInterface.OnClickListener?): AlertDialog.Builder {
            handlers[AlertDialog.BUTTON_POSITIVE] = listener
            return super.setPositiveButton(text, listener)
        }

        override fun setNegativeButton(text: CharSequence?, listener: android.content.DialogInterface.OnClickListener?): AlertDialog.Builder {
            handlers[AlertDialog.BUTTON_NEGATIVE] = listener
            return super.setNegativeButton(text, listener)
        }

        override fun setNeutralButton(text: CharSequence?, listener: android.content.DialogInterface.OnClickListener?): AlertDialog.Builder {
            handlers[AlertDialog.BUTTON_NEUTRAL] = listener
            return super.setNeutralButton(text, listener)
        }

        override fun create(): AlertDialog = super.create().also { dialogButtons[it] = HashMap(handlers) }
    }

    /**
     * Like minimising on macOS: the dialog shrinks back into the point it grew out of, then [then] runs
     * (a button's action, or cancelling) and the window closes.
     */
    private fun closeDialog(dialog: Dialog, then: () -> Unit) {
        if (!closingDialogs.add(dialog)) return
        val decor = dialog.window?.decorView
        // the darkening behind it fades out together with the dialog
        val dim = dialog.window?.attributes?.dimAmount ?: 0f
        if (dim > 0f && decor != null && decor.isAttachedToWindow) animateDim(dialog, dim, 0f, 200)
        fun finish() {
            try {
                dialog.window?.setWindowAnimations(0) // no second (system) animation
                then()
            } finally {
                try {
                    if (dialog.isShowing) dialog.dismiss()
                } catch (ignored: Exception) {
                }
            }
        }
        if (decor == null || !decor.isAttachedToWindow) {
            finish(); return
        }
        decor.animate().cancel()
        decor.animate().alpha(0f).scaleX(0.12f).scaleY(0.12f).setDuration(200)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.4f))
            .withEndAction { finish() }
            .start()
    }

    /**
     * The dialog's buttons, a tap outside it and Back all close it with [closeDialog] instead of vanishing.
     * Button actions run in the same order as before (action, then close).
     */
    private fun takeOverClosing(dialog: Dialog) {
        val handlers = (dialog as? AlertDialog)?.let { dialogButtons[it] }
        if (handlers != null && dialog is AlertDialog) {
            for ((which, listener) in handlers) {
                dialog.getButton(which)?.setOnClickListener {
                    closeDialog(dialog) { listener?.onClick(dialog, which) }
                }
            }
        }
        val win = dialog.window ?: return
        val cb = win.callback ?: return
        val decor = win.decorView
        win.callback = object : android.view.Window.Callback by cb {
            private var swallow = false

            override fun dispatchTouchEvent(e: MotionEvent): Boolean {
                if (swallow) {
                    if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) swallow = false
                    return true
                }
                val outside = e.actionMasked == MotionEvent.ACTION_OUTSIDE ||
                    (e.actionMasked == MotionEvent.ACTION_DOWN &&
                        (e.x < 0f || e.y < 0f || e.x > decor.width || e.y > decor.height))
                if (outside) {
                    swallow = e.actionMasked == MotionEvent.ACTION_DOWN
                    closeDialog(dialog) { dialog.cancel() }
                    return true
                }
                return cb.dispatchTouchEvent(e)
            }

            override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
                if (e.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                    if (e.action == android.view.KeyEvent.ACTION_UP && !e.isCanceled) closeDialog(dialog) { dialog.cancel() }
                    return true
                }
                return cb.dispatchKeyEvent(e)
            }
        }
    }

    private fun compactShow(dialog: AlertDialog, widthDp: Int): AlertDialog {
        // the growing in comes from us; the system only does a quick fade-out when it closes
        dialog.window?.setWindowAnimations(R.style.ZenDialogAnim)
        dialog.show()
        compact(dialog, widthDp)
        takeOverClosing(dialog)
        growIn(dialog, dialogDim)
        return dialog
    }

    private fun compact(dialog: AlertDialog, widthDp: Int): AlertDialog {
        val screen = resources.displayMetrics.widthPixels
        val w = minOf(dp(widthDp), (screen * 0.9f).toInt())
        dialog.window?.let { win ->
            win.setBackgroundDrawable(GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0xFF1C1C1E.toInt())
                setStroke(1, 0x26FFFFFF)
            })
            win.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
            win.setDimAmount(0.45f)
        }
        for (which in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            dialog.getButton(which)?.apply {
                isAllCaps = false
                textSize = 15f
                setTextColor(if (which == AlertDialog.BUTTON_POSITIVE) ACCENT else 0xFFB0B0B8.toInt())
                typeface = Typeface.create(if (which == AlertDialog.BUTTON_POSITIVE) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            }
        }
        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            textSize = 14f
            setTextColor(TEXT_DIM)
            setLineSpacing(0f, 1.15f)
        }
        return dialog
    }

    /** Small iOS-style segmented control. */
    private fun segmented(options: List<String>, selected: Int, onSelect: (Int) -> Unit): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = rounded(0xFF2C2C2E.toInt(), 10)
        }
        val items = ArrayList<TextView>()
        fun style(sel: Int) {
            for ((k, v) in items.withIndex()) {
                v.background = if (k == sel) rounded(0xFF636366.toInt(), 8) else null
                v.setTextColor(if (k == sel) TEXT else TEXT_DIM)
            }
        }
        for ((k, label) in options.withIndex()) {
            val v = TextView(this).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                minWidth = dp(64)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                isClickable = true
                setOnClickListener { style(k); onSelect(k) }
            }
            items.add(v)
            bar.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        style(selected)
        return bar
    }

    /** New page: size (same as document / A4 / A5) and paper (blank / lined / grid). */
    /**
     * [likeDoc]: start from this document's own pages (pull past the last page) instead of the last
     * choices in this window: like the last page added to it, or else like its first page.
     */
    private fun askNewPage(index: Int, likeDoc: Boolean = false) {
        val d = active ?: return
        var size = prefs.getInt("newpage_size", 0)
        var paper = prefs.getInt("newpage_paper", PAPER_BLANK)
        var landscape = prefs.getBoolean("newpage_landscape", false)
        if (likeDoc) {
            val src = d.sources.firstOrNull()
            val docW = if (src != null && src.w.isNotEmpty()) src.w[0] else 595
            val docH = if (src != null && src.h.isNotEmpty()) src.h[0] else 842
            val last = d.lastAdded
            if (last != null) {
                val lo = minOf(last[0], last[1])
                val hi = maxOf(last[0], last[1])
                size = when {
                    lo == minOf(docW, docH) && hi == maxOf(docW, docH) -> 0
                    lo == 595 && hi == 842 -> 1
                    lo == 420 && hi == 595 -> 2
                    else -> 0
                }
                landscape = last[0] > last[1]
                paper = last[2]
            } else {
                val first = d.pages.firstOrNull()
                size = 0
                landscape = if (first != null) first.w > first.h else docW > docH
                paper = if (first != null && first.isBlank) first.paper else PAPER_BLANK
            }
        }
        paper = paper.coerceIn(PAPER_BLANK, PAPER_GRID)
        size = size.coerceIn(0, 2)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
        }
        fun label(t: String) = TextView(this).apply {
            text = t
            textSize = 12f
            setTextColor(TEXT_DIM)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(5))
        }
        fun wrapLp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        // page size in points for the current choices
        fun dims(): Pair<Int, Int> {
            val (w0, h0) = when (size) {
                1 -> 595 to 842                 // A4
                2 -> 420 to 595                 // A5
                else -> {
                    val src = d.sources.firstOrNull()
                    if (src != null && src.w.isNotEmpty()) src.w[0] to src.h[0] else 595 to 842
                }
            }
            return if (landscape) maxOf(w0, h0) to minOf(w0, h0) else minOf(w0, h0) to maxOf(w0, h0)
        }
        val preview = PaperPreview(this)
        fun refresh() {
            val (w, h) = dims()
            preview.set(w, h, paper)
        }
        box.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))
        box.addView(label("Size"))
        box.addView(segmented(listOf("Document", "A4", "A5"), size) { size = it; refresh() }, wrapLp())
        box.addView(label("Orientation"))
        box.addView(segmented(listOf("Portrait", "Landscape"), if (landscape) 1 else 0) { landscape = it == 1; refresh() }, wrapLp())
        box.addView(label("Paper"))
        box.addView(segmented(listOf("Blank", "Lined", "Grid"), paper) { paper = it; refresh() }, wrapLp())
        refresh()
        ZenBuilder()
            .setTitle("New page")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                if (active !== d) return@setPositiveButton
                if (!likeDoc) {
                    prefs.edit().putInt("newpage_size", size).putInt("newpage_paper", paper)
                        .putBoolean("newpage_landscape", landscape).apply()
                }
                val (w, h) = dims()
                val at = index.coerceIn(0, d.pageCount)
                pdfView.insertBlankPage(at, w, h, paper)
                if (likeDoc) {
                    // show the new page right away
                    pdfView.post { pdfView.scrollToPage(at) }
                    if (pagesPanel.visibility == View.VISIBLE) {
                        pagesPanel.setCurrent(at)
                        pagesPanel.scrollToCurrent()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
            .let { compactShow(it, 340) }
    }

    /** "+" in the page overview: a new page at the end with the last page's size, paper and margins. */
    private fun addPageLikeLast() {
        val d = active ?: return
        val last = d.pages.lastOrNull()
        val page = Page(0, -1, last?.w ?: 595, last?.h ?: 842, if (last != null && last.isBlank) last.paper else PAPER_BLANK)
        if (last != null) {
            page.mL = last.mL
            page.mR = last.mR
            page.mPaper = last.mPaper
        }
        val at = d.pageCount
        pdfView.insertPages(at, listOf(page))
        pdfView.post { pdfView.scrollToPage(at) }
        pagesPanel.setCurrent(at)
        pagesPanel.scrollToCurrent()
    }

    /** ⋮ on a thumbnail. */
    private fun showThumbMenu(anchor: View, i: Int) {
        val d = active ?: return
        fun ok() = active === d && i in 0 until d.pageCount
        showGenieMenu(anchor, listOf(
            GItem("Insert blank page after") { if (ok()) askNewPage(i + 1) },
            GItem("Insert PDF after this page") { if (ok()) { insertAfterIndex = i; pickPdf(d) } },
            GItem("Copy page") { if (ok()) copyPages(d, listOf(i), cut = false) },
            GItem("Cut page") { if (ok()) copyPages(d, listOf(i), cut = true) },
            GItem(pasteLabel(), enabled = PageClipboard.clip != null) { if (ok()) pastePages(d, i + 1) },
            GItem("Delete page", color = 0xFFFF453A.toInt()) { if (ok() && !pdfView.deletePage(i)) toast("Can't delete the only page") },
        ))
    }

    /** Runs [f] with the active tab and the indices of [ps] in it (pages no longer there are skipped). */
    private fun withPages(ps: List<Page>, f: (Doc, List<Int>) -> Unit) {
        val d = active ?: return
        val idx = ps.map { d.pages.indexOf(it) }.filter { it >= 0 }
        if (idx.isNotEmpty()) f(d, idx)
    }

    private fun pasteLabel(): String {
        val n = PageClipboard.clip?.pages?.size ?: 1
        return if (n == 1) "Paste page after" else "Paste $n pages after"
    }

    /**
     * Copies pages [idx] of [d] to Zen's page clipboard: private snapshots of their PDFs and images, so they
     * paste fine later even if this tab is closed. With [cut] the pages are deleted, but only once the copy
     * is safely stored (Undo brings them back).
     */
    private fun copyPages(d: Doc, idx: List<Int>, cut: Boolean) {
        if (active !== d || pdfView.doc !== d) return
        val pages = idx.filter { it in 0 until d.pageCount }.distinct().sorted().map { d.pages[it] }
        if (pages.isEmpty()) return
        if (cut && pages.size >= d.pageCount) {
            toast(if (d.pageCount == 1) "Can't cut the only page" else "Can't cut every page")
            return
        }
        // read the pages now (main thread); only the files are copied in the background
        class Raw(val p: Page, val srcName: String?, val srcFile: File?, val strokes: List<Stroke>, val imgs: List<ClipImage>)
        val raws = pages.map { p ->
            val sp = if (p.isBlank) null else d.sources.getOrNull(p.file)
            val usable = sp != null && p.src < sp.w.size
            Raw(
                p,
                if (usable) sp!!.name else null,
                if (usable) File(d.dir, sp!!.name) else null,
                ArrayList(p.strokes),
                p.images.map { ClipImage(File(d.dir, it.file), it.imgW, it.imgH, it.state()) },
            )
        }
        val ownL = pages.map { it.mL }
        val ownR = pages.map { it.mR }
        val ownP = pages.map { it.mPaper }
        val effL = pages.map { d.leftOf(it) }
        val effR = pages.map { d.rightOf(it) }
        val effP = pages.map { d.marginPaperOf(it) }
        lifecycleScope.launch {
            try {
                val root = File(cacheDir, "pageclip")
                val dir = File(root, UUID.randomUUID().toString())
                val result = withContext(Dispatchers.IO) {
                    dir.mkdirs()
                    // one snapshot per PDF, however many pages use it
                    val files = HashMap<String, File>()
                    var k = 0
                    for (r in raws) {
                        val nm = r.srcName ?: continue
                        if (files.containsKey(nm)) continue
                        val src = r.srcFile ?: continue
                        if (!src.exists()) continue
                        val f = File(dir, "pdf_${k++}.pdf")
                        src.copyTo(f, overwrite = true)
                        files[nm] = f
                    }
                    val clipPages = raws.mapIndexed { n, r ->
                        val imgs = r.imgs.mapNotNull { ci ->
                            if (!ci.file.exists()) return@mapNotNull null
                            val f = File(dir, "${UUID.randomUUID()}.jpg")
                            ci.file.copyTo(f, overwrite = true)
                            ClipImage(f, ci.imgW, ci.imgH, ci.st)
                        }
                        // a page whose PDF is missing comes back as a blank page of the same size
                        val hasPdf = r.srcName != null && files.containsKey(r.srcName)
                        ClipPage(
                            r.p.w, r.p.h, r.p.paper,
                            if (hasPdf) r.srcName else null, if (hasPdf) r.p.src else -1,
                            ownL[n], ownR[n], ownP[n], effL[n], effR[n], effP[n],
                            r.strokes, imgs,
                        )
                    }
                    PageClip(d.id, clipPages, files)
                }
                PageClipboard.clip = result
                // older snapshots are no longer needed
                withContext(Dispatchers.IO) {
                    root.listFiles()?.forEach { if (it != dir) it.deleteRecursively() }
                }
                val n = result.pages.size
                val what = if (n == 1) "Page" else "$n pages"
                if (cut && !d.closed && active === d && pdfView.doc === d) {
                    val deleted = pdfView.deletePages(pages)
                    pagesPanel.endSelection()
                    pagesPanel.refresh()
                    toast(if (deleted) "$what cut · paste from a page's ⋮ menu (Undo brings it back)"
                        else "$what copied, but couldn't be removed right now")
                } else {
                    pagesPanel.endSelection()
                    toast("$what copied · paste from a page's ⋮ menu")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "copy pages", t)
                toast("Copy failed: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /** Pastes the copied pages into [d] at index [at]: the same PDF if they came from this tab, otherwise a copy of it. */
    private fun pastePages(d: Doc, at: Int) {
        val clip = PageClipboard.clip ?: return
        lifecycleScope.launch {
            val newFiles = ArrayList<File>()
            val newSources = ArrayList<Pair<String, SourcePdf>>()
            var attached = false
            try {
                val index = HashMap<String, Int>()
                for (nm in clip.pages.mapNotNull { it.srcName }.distinct()) {
                    if (clip.docId == d.id) {
                        val k = d.sources.indexOfFirst { it.name == nm && it.w.isNotEmpty() }
                        if (k >= 0) {
                            index[nm] = k
                            continue
                        }
                    }
                    val snap = clip.files[nm] ?: continue
                    val name = "src_${UUID.randomUUID()}.pdf"
                    val file = File(d.dir, name)
                    withContext(Dispatchers.IO) {
                        val tmp = File(d.dir, "$name.tmp")
                        snap.inputStream().use { inp -> FileOutputStream(tmp).use { out -> inp.copyTo(out); out.fd.sync() } }
                        if (!tmp.renameTo(file)) throw IOException("can't store the file")
                    }
                    newFiles.add(file)
                    newSources.add(nm to withContext(renderDispatcher) { openSource(file, name) })
                }
                val rels = withContext(Dispatchers.IO) {
                    clip.pages.map { cp ->
                        cp.images.mapNotNull { ci ->
                            if (!ci.file.exists()) return@mapNotNull null
                            val rel = "images/${UUID.randomUUID()}.jpg"
                            val target = File(d.dir, rel)
                            target.parentFile?.mkdirs()
                            ci.file.copyTo(target, overwrite = true)
                            newFiles.add(target)
                            rel to ci
                        }
                    }
                }
                if (d.closed) throw CancellationException("tab closed")
                for ((nm, sp) in newSources) {
                    d.sources.add(sp)
                    index[nm] = d.sources.size - 1
                }
                attached = true
                val same = clip.docId == d.id
                val pages = clip.pages.mapIndexed { n, cp ->
                    val fi = cp.srcName?.let { index[it] }
                    val okPdf = fi != null && cp.srcIndex >= 0 && cp.srcIndex < d.sources[fi].w.size
                    val pg = if (okPdf) Page(fi!!, cp.srcIndex, cp.w, cp.h, cp.paper) else Page(0, -1, cp.w, cp.h, cp.paper)
                    if (same) {
                        pg.mL = cp.ownL; pg.mR = cp.ownR; pg.mPaper = cp.ownPaper
                    } else {
                        // keep the margins it had; nothing extra where they match this tab's
                        pg.mL = cp.effL.takeIf { it != d.marginL }
                        pg.mR = cp.effR.takeIf { it != d.marginR }
                        pg.mPaper = cp.effPaper.takeIf { it != d.marginPaper }
                    }
                    pg.strokes.addAll(cp.strokes)
                    for ((rel, ci) in rels[n]) pg.images.add(ImageItem(rel, ci.imgW, ci.imgH).apply { set(ci.st) })
                    pg
                }
                if (active !== d) activate(d)
                val before = d.pageCount
                pdfView.insertPages(at.coerceIn(0, d.pageCount), pages)
                if (d.pageCount == before) {
                    toast("Couldn't paste right now · try again")
                    return@launch
                }
                pagesPanel.refresh()
                toast(if (pages.size == 1) "Page pasted" else "${pages.size} pages pasted")
            } catch (t: Throwable) {
                // undo the half-done paste: nothing is left behind in the tab
                if (!attached) {
                    for ((_, sp) in newSources) renderExec.execute { sp.close() }
                    withContext(NonCancellable + Dispatchers.IO) { newFiles.forEach { it.delete() } }
                }
                if (t is CancellationException) {
                    if (d.closed) return@launch
                    throw t
                }
                Log.e(TAG, "paste pages", t)
                toast("Paste failed: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun showPagesMenu(anchor: View) {
        val d = active ?: return
        val cur = pdfView.currentPageIndex().coerceIn(0, maxOf(0, d.pageCount - 1))
        val n = cur + 1
        showGenieMenu(anchor, listOf(
            GItem("Insert blank page after page $n") { if (active === d) askNewPage(cur + 1) },
            GItem("Insert blank page before page $n") { if (active === d) askNewPage(cur) },
            GItem("Add blank page at the end") { if (active === d) askNewPage(d.pageCount) },
            GItem("Delete page $n", color = 0xFFFF453A.toInt()) {
                if (active === d) {
                    if (pdfView.deletePage(cur)) toast("Page $n deleted (Undo brings it back)")
                    else toast("Can't delete the only page")
                }
            },
        ))
    }

    // ======================= opening =======================

    private fun handleIntent(intent: Intent) {
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            else -> null
        }
        if (uri != null) importAll(listOf(uri), fromPicker = false)
    }

    private fun restoreSession(startIntent: Intent?) {
        lifecycleScope.launch {
            // read before tabs open: opening them saves the session (and with it these settings) again
            // pairs as "left:right;left:right" (older versions kept one pair in split_left / split_right)
            val pairIds = (prefs.getString("split_pairs", null)
                ?: listOfNotNull(prefs.getString("split_left", null), prefs.getString("split_right", null))
                    .takeIf { it.size == 2 }?.joinToString(":") ?: "")
                .split(';').mapNotNull { e -> e.split(':').takeIf { it.size == 2 }?.let { it[0] to it[1] } }
            val (ids, activeId) = withContext(Dispatchers.IO) { Store.loadSession(this@MainActivity) }
            for (id in ids) {
                val dir = File(Store.root(this@MainActivity), id)
                try {
                    val d = withContext(renderDispatcher) { openDoc(id, dir, null) }
                    addDoc(d, false)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    Log.e(TAG, "restore $id", t)
                    toast("Couldn't restore a tab: ${t.message}")
                }
            }
            // side by side, as it was left
            for ((lId, rId) in pairIds) {
                val left = docs.firstOrNull { it.id == lId }
                val right = docs.firstOrNull { it.id == rId }
                if (left != null && right != null && left !== right && !inPair(left) && !inPair(right)) {
                    pairs.add(DocPair(left, right))
                }
            }
            keepPairTogether()
            // the pair opens side by side if one of its files was the active one
            (docs.firstOrNull { it.id == activeId } ?: docs.firstOrNull())?.let {
                active = null
                activate(it)
            }
            startIntent?.let { handleIntent(it) }
            restored = true
            val waiting = ArrayList(afterRestore)
            afterRestore.clear()
            for (f in waiting) f()
        }
    }

    /** New note window: light or dark page, paper, size and orientation, with a live preview. */
    /** [insertBefore]: the new note goes just before this file in the order (null: at the end). */
    private fun askNewNote(insertBefore: Doc? = null) {
        var dark = prefs.getBoolean("newnote_dark", false)
        var paper = prefs.getInt("newnote_paper", PAPER_BLANK).coerceIn(PAPER_BLANK, PAPER_GRID)
        var size = prefs.getInt("newnote_size", 0).coerceIn(0, 1)            // 0 = A4, 1 = A5
        var landscape = prefs.getBoolean("newnote_landscape", false)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
        }
        fun label(t: String) = TextView(this).apply {
            text = t
            textSize = 12f
            setTextColor(TEXT_DIM)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(5))
        }
        fun wrapLp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        fun dims(): Pair<Int, Int> {
            val (w0, h0) = if (size == 1) 420 to 595 else 595 to 842
            return if (landscape) h0 to w0 else w0 to h0
        }
        val preview = PaperPreview(this)
        fun refresh() {
            val (w, h) = dims()
            preview.set(w, h, paper, dark)
        }
        box.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(170)))
        box.addView(label("Page"))
        box.addView(segmented(listOf("Light", "Dark"), if (dark) 1 else 0) { dark = it == 1; refresh() }, wrapLp())
        box.addView(label("Paper"))
        box.addView(segmented(listOf("Blank", "Lined", "Grid"), paper) { paper = it; refresh() }, wrapLp())
        box.addView(label("Size"))
        box.addView(segmented(listOf("A4", "A5"), size) { size = it; refresh() }, wrapLp())
        box.addView(label("Orientation"))
        box.addView(segmented(listOf("Portrait", "Landscape"), if (landscape) 1 else 0) { landscape = it == 1; refresh() }, wrapLp())
        refresh()
        ZenBuilder()
            .setTitle("New note")
            .setView(box)
            .setPositiveButton("Create") { _, _ ->
                prefs.edit().putBoolean("newnote_dark", dark).putInt("newnote_paper", paper)
                    .putInt("newnote_size", size).putBoolean("newnote_landscape", landscape).apply()
                val (w, h) = dims()
                newNote(w, h, paper, dark, insertBefore)
            }
            .setNegativeButton("Cancel", null)
            .create()
            .let { compactShow(it, 340) }
    }

    /**
     * A new tab with one blank page of [w] x [h] points and [paper] ruling, shown in dark view if [dark];
     * saved like any other document.
     */
    private fun newNote(w: Int, h: Int, paper: Int, dark: Boolean, insertBefore: Doc? = null) {
        lifecycleScope.launch {
            val id = UUID.randomUUID().toString()
            val dir = File(Store.root(this@MainActivity), id)
            try {
                withContext(Dispatchers.IO) {
                    dir.mkdirs()
                    val tmp = File(dir, "source.pdf.tmp")
                    com.tom_roush.pdfbox.pdmodel.PDDocument().use { doc ->
                        doc.addPage(com.tom_roush.pdfbox.pdmodel.PDPage(
                            com.tom_roush.pdfbox.pdmodel.common.PDRectangle(w.toFloat(), h.toFloat())))
                        doc.save(tmp)
                    }
                    if (!tmp.renameTo(File(dir, "source.pdf"))) throw IOException("can't create the note")
                }
                val name = "Note " + SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.getDefault()).format(Date()) + ".pdf"
                val d = withContext(renderDispatcher) { openDoc(id, dir, name) }
                // the note's page is a Zen blank page, so it carries the chosen paper (and later pages can match it)
                if (d.pages.size == 1) {
                    val first = d.pages[0]
                    d.pages[0] = Page(0, -1, first.w, first.h, paper)
                }
                d.dark = dark
                d.unsaved = false
                addDoc(d, true, insertBefore)
                markDirty(d)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "new note", t)
                withContext(Dispatchers.IO) { dir.deleteRecursively() }
                toast("Couldn't create a note: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private var importJob: kotlinx.coroutines.Job? = null

    private fun importAll(uris: List<Uri>, fromPicker: Boolean) {
        importJob = lifecycleScope.launch {
            try {
                for (u in uris) importOne(u, fromPicker)
            } finally {
                hideLoading()
            }
        }
    }

    // ---------------- opening: "Downloading…" while a file is fetched, and a local copy of cloud files ----------------

    private var loadingView: View? = null
    private var loadingText: TextView? = null
    private var loadingBar: android.widget.ProgressBar? = null
    private var loadingShowAt: Runnable? = null

    /** Files on the tablet itself (no download needed). */
    private fun isLocalUri(uri: Uri): Boolean = uri.scheme == "file" || uri.authority in setOf(
        "com.android.externalstorage.documents", "com.android.providers.downloads.documents",
        "com.android.providers.media.documents", "media", "$packageName.files",
    )

    /**
     * While a file is being fetched: Zen's home (the ensō) instead of the previous document, and a card with the
     * file's name, how much has come in, and Cancel. Shown only if opening takes more than a moment.
     */
    private fun showLoading(name: String, remote: Boolean) {
        val stage = stageView ?: return
        hideLoading()
        val cover = FrameLayout(this).apply {
            setBackgroundColor(BG)
            isClickable = true // the pages underneath can't be touched meanwhile
            alpha = 0f
        }
        val dm = resources.displayMetrics
        val logoSize = (minOf(dm.widthPixels, dm.heightPixels) * 0.6f).toInt().coerceAtMost(dp(420))
        cover.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_fg)
            alpha = 0.35f
        }, FrameLayout.LayoutParams(logoSize, logoSize, Gravity.CENTER))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(16), dp(22), dp(10))
            background = glass(16)
            elevation = dp(10).toFloat()
        }
        card.addView(TextView(this).apply {
            text = if (remote) "Downloading" else "Opening"
            textSize = 15f
            setTextColor(TEXT)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        card.addView(TextView(this).apply {
            text = name
            textSize = 13f
            setTextColor(TEXT_DIM)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            gravity = Gravity.CENTER
            maxWidth = dp(320)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            progressTintList = ColorStateList.valueOf(ACCENT)
            indeterminateTintList = ColorStateList.valueOf(ACCENT)
            max = 1000
        }
        card.addView(bar, LinearLayout.LayoutParams(dp(260), dp(10)).apply { topMargin = dp(12) })
        val amount = TextView(this).apply {
            textSize = 12f
            setTextColor(TEXT_DIM)
        }
        card.addView(amount, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        card.addView(TextView(this).apply {
            text = "Cancel"
            textSize = 14f
            setTextColor(ACCENT)
            setPadding(dp(16), dp(8), dp(16), dp(6))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, rounded(Color.WHITE, 10))
            isClickable = true
            setOnClickListener { importJob?.cancel() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        cover.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        loadingView = cover
        loadingText = amount
        loadingBar = bar
        // quick opens never flash the card: it comes in only after a moment
        val show = Runnable {
            if (loadingView === cover) {
                stage.addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                cover.animate().alpha(1f).setDuration(180).start()
            }
        }
        loadingShowAt = show
        main.postDelayed(show, 300)
    }

    /** How much of the file has come in ([total] < 0: size unknown). */
    private fun loadingProgress(done: Long, total: Long) {
        val t = loadingText ?: return
        val bar = loadingBar ?: return
        fun mb(b: Long) = String.format(Locale.US, "%.1f", b / 1_048_576.0)
        if (total > 0) {
            bar.isIndeterminate = false
            bar.progress = (done * 1000 / total).toInt().coerceIn(0, 1000)
            t.text = "${mb(done)} of ${mb(total)} MB"
        } else t.text = "${mb(done)} MB"
    }

    private fun hideLoading() {
        loadingShowAt?.let { main.removeCallbacks(it) }
        loadingShowAt = null
        val v = loadingView ?: return
        loadingView = null
        loadingText = null
        loadingBar = null
        v.animate().cancel()
        v.animate().alpha(0f).setDuration(160).withEndAction { (v.parent as? ViewGroup)?.removeView(v) }.start()
    }

    /** Local copies of files from cloud storage (like Drive): opened again unchanged, they need no download. */
    private fun remoteCacheDir() = File(filesDir, "remote_cache")

    /** Size and last change of a document as its storage app reports them (no download), or null. */
    private fun remoteStamp(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
            if (!c.moveToFirst() || c.isNull(0) || c.isNull(1)) null
            else "${c.getLong(0)};${c.getLong(1)}"
        }
    } catch (e: Exception) {
        null
    }

    private fun remoteKey(uri: Uri): String =
        java.security.MessageDigest.getInstance("MD5").digest(uri.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Keeps the cache to the newest 30 files and 1 GB. */
    private fun pruneRemoteCache() {
        val files = remoteCacheDir().listFiles()?.filter { it.name.endsWith(".pdf") }?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        for ((k, f) in files.withIndex()) {
            total += f.length()
            if (k >= 30 || total > 1024L * 1024 * 1024) {
                f.delete()
                File(f.parentFile, f.name.removeSuffix(".pdf") + ".meta").delete()
                File(f.parentFile, f.name.removeSuffix(".pdf") + ".foreign").delete()
            }
        }
    }

    private suspend fun importOne(uri: Uri, fromPicker: Boolean) {
        // already open in a tab: just show that tab (no second copy of the same file)
        val key = uri.toString()
        docs.firstOrNull { !it.closed && (it.originUri == key || it.saveUri == key) }?.let { open ->
            if (active !== open) activate(open)
            return
        }
        val id = UUID.randomUUID().toString()
        val dir = File(Store.root(this), id)
        var name = "document.pdf"
        var done = false
        try {
            name = withContext(Dispatchers.IO) { queryName(uri) } ?: name
            val remote = !isLocalUri(uri)
            showLoading(name, remote)
            val openStamp = withContext(Dispatchers.IO) { remoteStamp(uri) }
            var changedOutside = false
            val editable = withContext(Dispatchers.IO) {
                dir.mkdirs()
                val tmp = File(dir, "source.pdf.tmp")
                // a cloud file opened before and unchanged since (same size and date): the local copy, no download
                val stamp = if (remote) remoteStamp(uri) else null
                val key = if (remote) remoteKey(uri) else null
                val cached = key?.let { File(remoteCacheDir(), "$it.pdf") }
                val meta = key?.let { File(remoteCacheDir(), "$it.meta") }
                // Zen read or wrote this file before, and it changed since: someone else changed it
                val metaText = if (meta != null && meta.exists()) try { meta.readText() } catch (e: Exception) { null } else null
                val seenChanged = stamp != null && metaText != null && stampChanged(metaText, stamp)
                // found changed elsewhere on an earlier open, and not changed since: still open it as it is
                val foreign = key?.let { File(remoteCacheDir(), "$it.foreign") }
                val wasForeign = stamp != null && foreign != null && foreign.exists() &&
                    !stampChanged(try { foreign.readText() } catch (e: Exception) { null } ?: "", stamp)
                if (stamp != null && cached != null && cached.exists() && metaText != null && !seenChanged) {
                    cached.setLastModified(System.currentTimeMillis())
                    cached.copyTo(tmp, overwrite = true)
                } else {
                    val total = try {
                        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
                        } ?: -1L
                    } catch (e: Exception) {
                        -1L
                    }
                    val input = contentResolver.openInputStream(uri) ?: throw IOException("can't read the file")
                    input.use { inp ->
                        FileOutputStream(tmp).use { out ->
                            val buf = ByteArray(128 * 1024)
                            var got = 0L
                            var lastShown = 0L
                            while (true) {
                                ensureActive() // Cancel stops the download here
                                val n = inp.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                got += n
                                val now = android.os.SystemClock.uptimeMillis()
                                if (now - lastShown > 100) {
                                    lastShown = now
                                    val g = got
                                    main.post { loadingProgress(g, total) }
                                }
                            }
                            out.fd.sync()
                        }
                    }
                    // keep a copy for next time
                    if (stamp != null && cached != null && meta != null) {
                        try {
                            remoteCacheDir().mkdirs()
                            tmp.copyTo(cached, overwrite = true)
                            meta.writeText(stamp)
                            pruneRemoteCache()
                        } catch (e: Exception) {
                            Log.w(TAG, "remote cache", e)
                        }
                    }
                }
                val src = File(dir, "source.pdf")
                if (!tmp.renameTo(src)) throw IOException("can't store the file")
                // A file saved by Margin carries the original + editable strokes inside it.
                val un = Exporter.unpack(src, dir, seenChanged || wasForeign)
                try {
                    if (un == Exporter.Unpacked.CHANGED && stamp != null && foreign != null) {
                        remoteCacheDir().mkdirs()
                        foreign.writeText(stamp)
                    } else if (un == Exporter.Unpacked.EDITABLE) {
                        foreign?.delete()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "foreign mark", e)
                }
                changedOutside = un == Exporter.Unpacked.CHANGED
                un == Exporter.Unpacked.EDITABLE
            }
            val d = withContext(renderDispatcher) { openDoc(id, dir, name) }
            d.name = name
            d.unsaved = false
            d.scale = 0f // fit to screen on first view
            d.dark = true // documents open in dark view (a tap on the dark/light button switches)
            // remember where the file came from, so "Save in-place" can write back to it
            if (fromPicker) keepWriteAccess(uri)
            d.originUri = uri.toString()
            d.originStamp = openStamp
            d.saveUri = if (editable && fromPicker) uri.toString() else null
            val resume = lastPageOf(d) // before the new tab starts recording its own page
            if (resume > 0) openedAt[d.id] = android.os.SystemClock.uptimeMillis()
            hideLoading()
            addDoc(d, true)
            done = true
            markDirty(d)
            if (resume in 1 until d.pageCount) showResumeChip(d, resume)
            if (changedOutside) compactShow(
                ZenBuilder()
                    .setTitle("Changed in another app")
                    .setMessage("“${baseName(name)}” was changed in another app after Zen saved it. " +
                        "It opens as that app left it, so its changes show, but the ink drawn earlier in Zen " +
                        "is now part of the page and can't be edited or erased.")
                    .setPositiveButton("OK", null)
                    .create(), 380
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.e(TAG, "import", t)
            withContext(Dispatchers.IO) { dir.deleteRecursively() }
            toast("Couldn't open $name: ${t.message ?: "unknown error"}")
        } finally {
            if (!done) {
                hideLoading()
                // cancelled: leave nothing half-copied behind
                withContext(NonCancellable + Dispatchers.IO) { if (!File(dir, "state.json").exists()) dir.deleteRecursively() }
            }
        }
    }

    /** Tries to keep long-term read/write access to a document Uri. */
    private fun keepWriteAccess(uri: Uri): Boolean = try {
        contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        true
    } catch (e: Exception) {
        false
    }

    private fun queryName(uri: Uri): String? {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
        } catch (ignored: Exception) {
        }
        if (name.isNullOrBlank()) name = uri.lastPathSegment?.substringAfterLast('/')
        return name
    }

    /** Opens one PDF file with PdfRenderer and reads its page sizes. Runs on the render thread. */
    private fun openSource(file: File, name: String): SourcePdf {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val renderer = try {
            PdfRenderer(pfd)
        } catch (t: Throwable) {
            try { pfd.close() } catch (ignored: Throwable) {}
            throw IOException(if (t is SecurityException) "password-protected PDFs aren't supported" else "not a valid PDF")
        }
        try {
            val n = renderer.pageCount
            if (n <= 0) throw IOException("the PDF has no pages")
            val w = IntArray(n)
            val h = IntArray(n)
            for (i in 0 until n) {
                val p = renderer.openPage(i)
                try {
                    w[i] = maxOf(1, p.width)
                    h[i] = maxOf(1, p.height)
                } finally {
                    p.close()
                }
            }
            val sp = SourcePdf(name, w, h)
            sp.pfd = pfd
            sp.renderer = renderer
            return sp
        } catch (t: Throwable) {
            try { renderer.close() } catch (ignored: Throwable) {}
            try { pfd.close() } catch (ignored: Throwable) {}
            throw t
        }
    }

    /** Runs on the render thread. */
    private fun openDoc(id: String, dir: File, fallbackName: String?): Doc {
        val stateFile = File(dir, "state.json")
        // the working state, or its previous version if the latest copy is damaged
        val stateText: String? = Store.readJsonText(stateFile)
        val names = try {
            stateText?.let { Store.sourceNames(it) } ?: listOf("source.pdf")
        } catch (e: Exception) {
            listOf("source.pdf")
        }
        val sources = ArrayList<SourcePdf>()
        try {
            sources.add(openSource(File(dir, "source.pdf"), "source.pdf"))
            for (k in 1 until names.size) {
                val nm = names[k]
                sources.add(
                    try {
                        openSource(File(dir, nm), nm)
                    } catch (e: Exception) {
                        SourcePdf(nm, IntArray(0), IntArray(0)) // missing file: its pages show as blank
                    }
                )
            }
            var state: Store.State? = null
            if (stateText != null) {
                try {
                    state = Store.parse(stateText, sources)
                } catch (e: Exception) {
                    // keep the unreadable file aside instead of overwriting it
                    stateFile.renameTo(File(dir, "state.corrupt.${System.currentTimeMillis()}.json"))
                }
            }
            val d = Doc(id, dir, state?.name ?: fallbackName ?: "document.pdf", sources[0])
            for (k in 1 until sources.size) d.sources.add(sources[k])
            state?.applyTo(d)
            return d
        } catch (t: Throwable) {
            for (sp in sources) sp.close()
            throw t
        }
    }

    // ======================= working-state autosave =======================

    private fun markDirty(d: Doc) {
        dirtyDocs.add(d)
        main.removeCallbacks(flushRunnable)
        main.postDelayed(flushRunnable, 200)
    }

    private fun flushSaves(): Future<*>? {
        if (dirtyDocs.isEmpty()) return null
        // only a quick snapshot here (main thread); making the text and writing it happens on the save thread
        val jobs = dirtyDocs.filter { !it.closed }.map { File(it.dir, "state.json") to Store.snapshot(it) }
        dirtyDocs.clear()
        if (jobs.isEmpty()) return null
        return try {
            ioExec.submit {
                for ((f, snap) in jobs) {
                    try {
                        if (f.parentFile?.exists() == true) Store.writeAtomic(f, snap.toJson())
                    } catch (e: Throwable) {
                        Log.e(TAG, "save failed", e)
                    }
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun saveSession() {
        prefs.edit()
            .putString("split_pairs", pairs.joinToString(";") { "${it.left.id}:${it.right.id}" })
            .remove("split_left")
            .remove("split_right")
            .apply()
        val text = Store.sessionText(docs.map { it.id }, active?.id)
        val f = Store.sessionFile(this)
        try {
            ioExec.execute {
                try {
                    Store.writeAtomic(f, text)
                } catch (e: Exception) {
                    Log.e(TAG, "session save failed", e)
                }
            }
        } catch (ignored: Exception) {
        }
    }

    // ======================= margins =======================

    private fun showMargins() {
        val d = active ?: return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }

        // live preview of the page in the middle of the screen
        val pi = pdfView.currentPageIndex().coerceIn(0, maxOf(0, d.pageCount - 1))
        val page = d.pages.getOrNull(pi)
        val preview = MarginPreview(this, (page?.w ?: 595).toFloat(), (page?.h ?: 842).toFloat())

        // scope: only the page on screen (the default) or all pages
        var thisPageOnly = page != null
        val segment = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = rounded(0xFF2C2C2E.toInt(), 10)
        }
        fun segItem(label: String): TextView = TextView(this).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            isClickable = true
        }
        val segAll = segItem("All pages")
        val segOne = segItem("This page (${pi + 1})")
        segment.addView(segOne, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        segment.addView(segAll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(segment, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })
        preview.setMargins(
            if (thisPageOnly && page != null) d.leftOf(page) else d.marginL,
            if (thisPageOnly && page != null) d.rightOf(page) else d.marginR,
        )
        box.addView(TextView(this).apply {
            text = "Drag the blue edges to set each margin."
            textSize = 12f
            setTextColor(TEXT_DIM)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6)
        })
        // as tall as the page needs (the preview sizes itself to its width)
        box.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        })
        if (page != null && !page.isBlank) {
            lifecycleScope.launch {
                val bmp = withContext(renderDispatcher) {
                    try {
                        val r = d.sources.getOrNull(page.file)?.renderer
                        if (r == null || d.closed || page.src >= r.pageCount) null
                        else {
                            val pg = r.openPage(page.src)
                            try {
                                val w = 480
                                val h = maxOf(1, (w * page.h.toFloat() / page.w).toInt())
                                val b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                                b.eraseColor(Color.WHITE)
                                pg.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                b
                            } finally {
                                pg.close()
                            }
                        }
                    } catch (t: Throwable) {
                        null
                    }
                }
                preview.pageBitmap = bmp
            }
        }

        var marginPaper = if (thisPageOnly && page != null) d.marginPaperOf(page) else d.marginPaper
        preview.setPaper(marginPaper)
        val paperBox = FrameLayout(this)
        fun buildPaperSegment() {
            paperBox.removeAllViews()
            paperBox.addView(segmented(listOf("Blank", "Lined", "Grid"), marginPaper) {
                marginPaper = it
                preview.setPaper(it)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        }
        buildPaperSegment()
        fun styleSegment() {
            for ((v, on) in listOf(segAll to !thisPageOnly, segOne to thisPageOnly)) {
                v.background = if (on) rounded(0xFF636366.toInt(), 8) else null
                v.setTextColor(if (on) TEXT else TEXT_DIM)
            }
        }
        fun switchScope(one: Boolean) {
            if (one && page == null) return
            // the chosen margins and paper stay as they are: only where they'll apply changes
            thisPageOnly = one
            styleSegment()
        }
        segAll.setOnClickListener { switchScope(false) }
        segOne.setOnClickListener { switchScope(true) }
        styleSegment()
        box.addView(paperBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })
        box.addView(TextView(this).apply {
            text = "72 pt = 1 inch. The original page is never scaled."
            textSize = 12f
            setTextColor(TEXT_DIM)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(4))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        ZenBuilder()
            .setTitle("Margins")
            .setView(box)
            .setPositiveButton("Apply") { _, _ ->
                if (docs.contains(d) && active === d) {
                    if (thisPageOnly && page != null) pdfView.setPageMargins(d.pages.indexOf(page), preview.left, preview.right, marginPaper)
                    else pdfView.setMargins(preview.left, preview.right, marginPaper)
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
            .let { compactShow(it, 720) } // wide enough to see the page beside margins up to 1.5 times its width
    }

    // ======================= save / export / share =======================

    private fun baseName(name: String): String =
        if (name.endsWith(".pdf", ignoreCase = true)) name.dropLast(4) else name

    /** Save = PDF that also carries the original + editable strokes. Re-saves go to the same file. */
    private fun save(d: Doc) {
        if (d.busy) {
            toast("Busy, try again in a moment")
            return
        }
        val target = d.saveUri
        if (target != null) writeDoc(d, Uri.parse(target), isSave = true, fromPicker = false)
        else showSaveDialog(d)
    }

    /** One icon for saving: Save (editable in Margin), Save as / rename, or Export a plain PDF. */
    private fun showSaveMenu(anchor: View) {
        val d = active ?: run { toast("Open a PDF first"); return }
        showGenieMenu(anchor, listOf(
            GItem(if (d.saveUri != null) "Save" else "Save…",
                sub = "Your annotations stay editable") { if (active === d) save(d) },
            GItem("Save as / Rename…",
                sub = "Your annotations stay editable") { if (active === d) showSaveDialog(d) },
            GItem("Export as plain PDF…",
                sub = "Annotations become part of the page and can't be edited") { if (active === d) startExport(d) },
        ))
    }

    /** First save (or Save as): save in place, optionally renaming, or save as a new file. */
    private fun showSaveDialog(d: Doc) {
        if (d.busy) {
            toast("Busy, try again in a moment")
            return
        }
        val current = baseName(d.name)
        val input = EditText(this).apply {
            setText(current)
            setSingleLine()
            setSelectAllOnFocus(true)
            setTextColor(TEXT)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        box.addView(TextView(this).apply {
            text = "File name"
            textSize = 13f
            setTextColor(TEXT_DIM)
        })
        box.addView(input)
        val inPlaceTarget = d.saveUri ?: d.originUri
        box.addView(TextView(this).apply {
            text = if (inPlaceTarget != null)
                "Save in-place overwrites the file you opened (renaming it if you changed the name). " +
                    "The untouched original stays inside it, so nothing is lost and Margin can still edit everything."
            else "This tab has no file to save back to, so choose a location."
            textSize = 12f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(8), 0, 0)
        })
        val b = ZenBuilder().setTitle("Save").setView(box)
        fun chosenName(): String {
            val n = input.text.toString().trim().replace('/', '_')
            return if (n.isEmpty()) current else n
        }
        if (inPlaceTarget != null) {
            b.setPositiveButton("Save in-place") { _, _ ->
                val n = chosenName()
                writeDoc(d, Uri.parse(inPlaceTarget), isSave = true, fromPicker = false,
                    renameTo = if (n != current) "$n.pdf" else null)
            }
        }
        b.setNegativeButton("Cancel") { _, _ -> closeAfterSave.remove(d.id) } // not saved: the tab stays
        val dlg = b.create()
        // save as a new file: right here, your favourite folders (the save window opens inside the one you
        // pick) and any other folder
        box.addView(TextView(this).apply {
            text = "SAVE AS A NEW FILE IN"
            textSize = 11f
            letterSpacing = 0.06f
            setTextColor(TEXT_DIM)
            setPadding(0, dp(16), 0, dp(4))
        })
        fun row(icon: Int, label: String, other: Boolean = false, action: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                if (other) {
                    // set apart: an outlined button, dimmer, not one of the folders
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = ripple(GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(0x1AFFFFFF)
                    })
                } else {
                    setPadding(dp(4), dp(10), dp(4), dp(10))
                    background = ripple()
                }
                isClickable = true
                setOnClickListener {
                    dlg.dismiss()
                    if (docs.contains(d)) action()
                }
            }
            r.addView(ImageView(this).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(if (other) TEXT_DIM else ACCENT)
            }, LinearLayout.LayoutParams(dp(20), dp(20)))
            r.addView(TextView(this).apply {
                text = label
                textSize = if (other) 14f else 15f
                setTextColor(if (other) TEXT_DIM else TEXT)
                setPadding(dp(12), 0, 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (other) topMargin = dp(10)
            })
        }
        for (f in favoriteFolders()) {
            row(R.drawable.ic_folder_star, f.second) { pickSaveLocation(d, chosenName(), folderStart(f.first)) }
        }
        row(R.drawable.ic_open, "Choose another folder…", other = true) { pickSaveLocation(d, chosenName()) }
        compactShow(dlg, 380)
    }

    /** The document uri a picker can start in, for a favourite folder's tree uri (null if it can't). */
    private fun folderStart(treeUri: String): Uri? = try {
        val tree = Uri.parse(treeUri)
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    } catch (e: Exception) {
        null
    }

    private fun pickSaveLocation(d: Doc, base: String = baseName(d.name), start: Uri? = null) {
        pendingSaveId = d.id
        try {
            saveLauncher.launch("$base.pdf" to start)
        } catch (e: Exception) {
            pendingSaveId = null
            toast("No app available to save files")
        }
    }

    private fun startExport(d: Doc, only: List<Page>? = null) {
        if (d.busy) {
            toast("Busy, try again in a moment")
            return
        }
        if (only != null && only.isEmpty()) return
        pendingExportId = d.id
        pendingExportPages = only
        pendingExportPagesLost = false
        try {
            exportLauncher.launch(baseName(d.name) + (if (only != null) "_pages.pdf" else "_export.pdf"))
        } catch (e: Exception) {
            pendingExportId = null
            pendingExportPages = null
            toast("No app available to save files")
        }
    }

    private fun writeDoc(
        d: Doc, uri: Uri, isSave: Boolean, fromPicker: Boolean, renameTo: String? = null, only: List<Page>? = null,
        /** Save even if the file was changed elsewhere since Zen read it (the user said so). */
        force: Boolean = false,
    ) {
        if (d.busy || d.closed) return
        // saving over the file this tab came from: first make sure nobody changed it meanwhile (a laptop, Drive)
        if (isSave && !fromPicker && !force && d.originStamp != null && uri.toString() == d.originUri) {
            d.busy = true
            lifecycleScope.launch {
                val now = withContext(Dispatchers.IO) { remoteStamp(uri) }
                d.busy = false
                if (d.closed) return@launch
                if (now != null && stampChanged(d.originStamp, now)) askChangedElsewhere(d, now, saving = { writeDoc(d, uri, true, false, renameTo, only, force = true) })
                else writeDoc(d, uri, true, false, renameTo, only, force = true)
            }
            return
        }
        val full = Exporter.snapshot(d, withEditData = isSave)
        val job = if (only == null || isSave) full else {
            // export just the chosen pages, in document order
            val keep = only.toHashSet()
            val pages = full.pages.filterIndexed { i, _ -> d.pages.getOrNull(i)?.let { it in keep } == true }
            if (pages.isEmpty()) {
                toast("Those pages are no longer in the document")
                return
            }
            Exporter.Job(full.sources, full.marginL, full.marginR, pages, null, emptyList())
        }
        val versionAtStart = d.version
        d.busy = true
        // saving shows in the notice box, which the "Saved" notice then replaces (one message, not two)
        if (isSave) showNotice("Saving…", d.name, hold = true) else toast("Exporting…")
        lifecycleScope.launch {
            var retryWithPicker = false
            var closeNow = false
            try {
                // writing to a cloud file: Zen's local copy is refreshed too, so reopening it needs no download
                val copy = if (isSave && !isLocalUri(uri)) File(remoteCacheDir(), remoteKey(uri) + ".pdf") else null
                withContext(Dispatchers.IO) {
                    File(remoteCacheDir(), remoteKey(uri) + ".meta").delete() // stale until written below
                    Exporter.writeTo(applicationContext, job, uri, keepCopy = copy)
                }
                if (isSave) {
                    var finalUri = uri
                    var renameFailed = false
                    if (renameTo != null) {
                        val renamed = withContext(Dispatchers.IO) {
                            try {
                                DocumentsContract.renameDocument(contentResolver, uri, renameTo)
                            } catch (e: Exception) {
                                null
                            }
                        }
                        if (renamed != null) {
                            finalUri = renamed
                            keepWriteAccess(renamed)
                            d.name = renameTo
                        } else renameFailed = true
                    } else if (fromPicker) {
                        // picked a new file: show its real name on the tab
                        withContext(Dispatchers.IO) { queryName(uri) }?.let { d.name = it }
                    }
                    d.saveUri = finalUri.toString()
                    d.originUri = finalUri.toString()
                    // what the file looks like now that Zen wrote it (so this isn't taken for a change elsewhere)
                    val stamp = withContext(Dispatchers.IO) { remoteStamp(finalUri) }
                    d.originStamp = stamp
                    d.stampAsked = null
                    if (copy != null) withContext(Dispatchers.IO) {
                        try {
                            if (stamp != null && finalUri == uri && copy.exists()) {
                                File(remoteCacheDir(), remoteKey(uri) + ".meta").writeText(stamp)
                                pruneRemoteCache()
                            } else copy.delete()
                        } catch (e: Exception) {
                        }
                    }
                    if (d.version == versionAtStart) d.unsaved = false
                    markDirty(d)
                    rebuildTabs()
                    updateButtons()
                    // say what was saved and where: the file's name, then its folder (when it can be told)
                    val where = withContext(Dispatchers.IO) { folderNameOf(finalUri) }
                    val head = if (renameFailed) "Saved, but this location doesn't allow renaming" else "Saved"
                    showNotice(head, d.name, where?.let { "in $it" })
                    // saved as part of closing: close now (unless something changed while it was saving)
                    if (wantsCloseAfterSave(d)) {
                        if (!d.unsaved) closeNow = true else toast("Changed while saving · not closed")
                    }
                } else {
                    if (only != null) pagesPanel.endSelection()
                    toast("Exported")
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "write", t)
                if (isSave && !fromPicker) {
                    // the old file is gone or no longer writable: ask where to save instead
                    d.saveUri = null
                    if (d.originUri == uri.toString()) d.originUri = null
                    markDirty(d)
                    retryWithPicker = true
                    hideNotice()
                } else {
                    if (isSave) { closeAfterSave.remove(d.id); hideNotice() }
                    toast((if (isSave) "Save" else "Export") + " failed: ${t.message ?: t.javaClass.simpleName}")
                }
            } finally {
                d.busy = false
            }
            if (closeNow && docs.contains(d) && !d.closed) closeDoc(d)
            if (retryWithPicker && !d.closed) {
                toast("Choose where to save")
                pickSaveLocation(d)
            }
        }
    }

    private fun share(d: Doc) {
        if (d.busy) {
            toast("Busy, try again in a moment")
            return
        }
        val job = Exporter.snapshot(d, withEditData = false)
        val fileName = baseName(d.name).replace('/', '_') + ".pdf"
        d.busy = true
        toast("Preparing…")
        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "share")
                    dir.mkdirs()
                    dir.listFiles()?.forEach { it.delete() }
                    val f = File(dir, fileName)
                    Exporter.build(job, f)
                    f
                }
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, "Share PDF"))
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "share", t)
                toast("Share failed: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                d.busy = false
            }
        }
    }

    // ======================= images & inserted PDFs =======================

    private fun pickImage(d: Doc) {
        pendingInsertId = d.id
        try {
            pickImageLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (e: Exception) {
            pendingInsertId = null
            toast("No gallery app available")
        }
    }

    private fun pickPdf(d: Doc) {
        pendingInsertId = d.id
        try {
            pickPdfLauncher.launch(arrayOf("application/pdf"))
        } catch (e: Exception) {
            pendingInsertId = null
            toast("No file picker available")
        }
    }

    /** Long-press on empty page space: menu at the finger, inserts go where you pressed. */
    private fun showPageMenu(x: Float, y: Float, pt: PlacePoint) {
        val d = active ?: return
        val pageIndex = d.pages.indexOf(pt.page)
        if (pageIndex < 0) return
        pressAnchor.translationX = x
        pressAnchor.translationY = y
        val page = pt.page
        lifecycleScope.launch {
            // a picture that's part of the PDF itself, under the finger?
            val found: PdfImages.Found? = if (page.isBlank) null else withContext(Dispatchers.IO) {
                try {
                    val sp = d.sources.getOrNull(page.file)
                    if (sp == null) null
                    else PdfImages.findAt(File(d.dir, sp.name), page.src, page.w, page.h, pt.x, pt.y)
                } catch (t: Throwable) {
                    Log.w(TAG, "find image", t)
                    null
                }
            }
            if (active !== d) return@launch
            // the menu flows out of the point that was held
            val items = ArrayList<GItem>()
            items.add(GItem("Paste", enabled = canPaste()) {
                if (active === d) { pendingPlace = pt; paste(d) }
            })
            items.add(GItem("Clipboard") { if (active === d) showClipboard(d, pt) })
            if (found != null) items.add(GItem("Copy this image") { if (active === d) copyPdfImage(found) })
            items.add(GItem("Blank page after this page") {
                val idx = d.pages.indexOf(pt.page)
                if (active === d && idx >= 0) askNewPage(idx + 1)
            })
            items.add(GItem("Delete this page", color = 0xFFFF453A.toInt()) {
                val page = pt.page
                val idx = d.pages.indexOf(page)
                if (active !== d || idx < 0) return@GItem
                if (d.pageCount <= 1) {
                    toast("Can't delete the only page")
                    return@GItem
                }
                // ask first: a page can hold a lot of work
                ZenBuilder()
                    .setTitle("Delete page ${idx + 1}?")
                    .setMessage("Everything on it goes too. Undo brings it back.")
                    .setPositiveButton("Delete") { _, _ ->
                        val at = d.pages.indexOf(page) // it may have moved meanwhile
                        if (active === d && at >= 0) {
                            if (pdfView.deletePage(at)) toast("Page ${at + 1} deleted (Undo brings it back)")
                            else toast("Can't delete the only page")
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .create()
                    .let { compactShow(it, 360) }
            })
            showGenieMenu(pressAnchor, items)
        }
    }

    private fun showInsertMenu(anchor: View) {
        val d = active ?: run { toast("Open a PDF first"); return }
        pendingPlace = null
        insertAfterIndex = -1
        showGenieMenu(anchor, listOf(
            GItem("Image from gallery") { if (docs.contains(d)) pickImage(d) },
            GItem("Take photo") { if (docs.contains(d)) takePhoto(d) },
            GItem("PDF file (pages after page ${pdfView.currentPageIndex() + 1})") { if (docs.contains(d)) pickPdf(d) },
            GItem("Paste image", enabled = canPaste()) { if (docs.contains(d)) paste(d) },
        ))
    }

    private fun takePhoto(d: Doc) {
        try {
            val dir = File(cacheDir, "camera")
            dir.mkdirs()
            val f = File(dir, "photo_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            pendingInsertId = d.id
            pendingCameraPath = f.path
            takePhotoLauncher.launch(uri)
        } catch (e: ActivityNotFoundException) {
            pendingInsertId = null
            pendingCameraPath = null
            toast("No camera app available")
        } catch (e: Exception) {
            pendingInsertId = null
            pendingCameraPath = null
            toast("Camera failed: ${e.message}")
        }
    }

    /** Stores the picture as an upright JPEG in the tab's folder and places it on the current page. */
    private fun insertImage(d: Doc, open: () -> java.io.InputStream?, cropAfter: Boolean, cleanup: File? = null) {
        lifecycleScope.launch {
            try {
                val rel = "images/${UUID.randomUUID()}.jpg"
                val size = withContext(Dispatchers.IO) {
                    try {
                        Pics.importAsJpeg(open, File(d.dir, rel))
                    } finally {
                        cleanup?.delete()
                    }
                }
                if (d.closed) return@launch
                if (active !== d) activate(d)
                val item = ImageItem(rel, size.first, size.second)
                val place = pendingPlace
                pendingPlace = null
                pdfView.placeImage(item, at = place)
                if (cropAfter) cropSelected()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "insert image", t)
                toast("Couldn't add the image: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /** Copies another PDF into the tab and inserts all its pages after the current page. */
    private fun insertPdf(d: Doc, uri: Uri) {
        lifecycleScope.launch {
            val name = "src_${UUID.randomUUID()}.pdf"
            val file = File(d.dir, name)
            try {
                withContext(Dispatchers.IO) {
                    val tmp = File(d.dir, "$name.tmp")
                    val input = contentResolver.openInputStream(uri) ?: throw IOException("can't read the file")
                    input.use { inp -> FileOutputStream(tmp).use { out -> inp.copyTo(out); out.fd.sync() } }
                    if (!tmp.renameTo(file)) throw IOException("can't store the file")
                }
                val sp = withContext(renderDispatcher) { openSource(file, name) }
                if (d.closed) {
                    renderExec.execute { sp.close() }
                    return@launch
                }
                d.sources.add(sp)
                val fi = d.sources.size - 1
                val pages = (0 until sp.w.size).map { Page(fi, it, sp.w[it], sp.h[it]) }
                if (active !== d) activate(d)
                val after = if (insertAfterIndex >= 0) insertAfterIndex else pdfView.currentPageIndex()
                insertAfterIndex = -1
                pdfView.insertPages(after + 1, pages)
                toast("Inserted ${pages.size} page" + (if (pages.size == 1) "" else "s"))
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.e(TAG, "insert pdf", t)
                withContext(Dispatchers.IO) { file.delete(); File(d.dir, "$name.tmp").delete() }
                toast("Couldn't insert the PDF: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private val selRect = FloatArray(4)

    /** Puts a floating bar just above a rect (or below it if there's no room), kept on screen. */
    private fun placeBar(bar: View, l: Float, t: Float, r: Float, b: Float) {
        val bw = bar.width
        val bh = bar.height
        if (bw == 0 || bh == 0) {
            bar.post { if (bar.width > 0) placeBar(bar, l, t, r, b) }
            return
        }
        val sw = pdfView.width.toFloat()
        val sh = pdfView.height.toFloat()
        val gap = dp(10).toFloat()
        val m = dp(6).toFloat()
        // above the selection by default (clear of the top bar and the pen toolbar); below it only when
        // there's no room above; a selection filling the screen keeps the bar at the bottom
        val minTop = topInsetPx.coerceAtLeast(0) + dp(60).toFloat()
        var y = t - gap - bh
        if (y < minTop) y = b + gap
        if (y + bh > sh - m) y = sh - bh - m
        y = y.coerceIn(m, maxOf(m, sh - bh - m))
        // side by side: the right side starts further right
        bar.translationX = pdfView.left + ((l + r) / 2f - bw / 2f).coerceIn(m, maxOf(m, sw - bw - m))
        bar.translationY = y
    }

    private fun placeSelBar(l: Float, t: Float, r: Float, b: Float) {
        selRect[0] = l; selRect[1] = t; selRect[2] = r; selRect[3] = b
        if (selBar.visibility != View.VISIBLE) return
        val bw = selBar.width
        val bh = selBar.height
        if (bw == 0 || bh == 0) {
            // not measured yet: try again right after layout
            selBar.post { placeSelBar(selRect[0], selRect[1], selRect[2], selRect[3]) }
            return
        }
        val sw = pdfView.width.toFloat()
        val sh = pdfView.height.toFloat()
        val gap = dp(10).toFloat()
        val m = dp(6).toFloat()
        // above the image by default; below it only when there's no room above
        var y = t - gap - bh
        if (y < topInsetPx.coerceAtLeast(0) + dp(60)) y = b + gap // (keeps clear of the top bar and the pen bar)
        if (y + bh > sh - m) y = m                              // image fills the screen: stay on screen, at the top
        y = y.coerceIn(m, maxOf(m, sh - bh - m))
        val x = ((l + r) / 2f - bw / 2f).coerceIn(m, maxOf(m, sw - bw - m))
        selBar.translationX = pdfView.left + x
        selBar.translationY = y
    }

    private fun updateSelBar(item: ImageItem?) {
        // the menu waits for a tap on the image, and hides while it's dragged or resized
        if (item == null || !pdfView.selectionMenu) {
            popOut(selBar)
            return
        }
        lockBtn.text = if (item.locked) "Unlock" else "Lock"
        val wasLocked = unlockedOnlyItems.firstOrNull()?.visibility == View.GONE
        for (v in unlockedOnlyItems) v.visibility = if (item.locked) View.GONE else View.VISIBLE
        // its width changed: centre it over the image again once it's measured
        if (wasLocked != item.locked && selBar.visibility == View.VISIBLE)
            selBar.post { placeSelBar(selRect[0], selRect[1], selRect[2], selRect[3]) }
        layerBtn.text = if (item.front) "To back" else "To front"
        popIn(selBar)
    }

    private fun toggleLock() {
        pdfView.changeSelected { it.locked = !it.locked }
        val sel = pdfView.selectedImage
        if (sel?.locked == true) pdfView.clearSelection()
        else updateSelBar(sel) // unlocked: the full menu
    }

    private fun copySelected(cut: Boolean) {
        val d = active ?: return
        val item = pdfView.selectedImage ?: return
        val src = File(d.dir, item.file)
        lifecycleScope.launch {
            try {
                val copy = withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "clip")
                    dir.deleteRecursively()
                    dir.mkdirs()
                    val f = File(dir, "clip.jpg")
                    src.copyTo(f, overwrite = true)
                    f
                }
                setClip(Pics.Clip(copy, item.imgW, item.imgH, item.w, item.h, item.cl, item.ct, item.cr, item.cb))
                if (cut && pdfView.selectedImage === item) pdfView.deleteSelected()
                toast(if (cut) "Cut. Hold on a page to paste." else "Copied. Hold on a page to paste.")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("Copy failed: ${t.message}")
            }
        }
    }

    /** Puts an image on Margin's clipboard and on Android's clipboard. */
    private fun setClip(c: Pics.Clip) {
        Pics.clip = c
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", c.file)
            getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newUri(contentResolver, "Zen image", uri))
        } catch (e: Exception) {
            Log.w(TAG, "system clipboard", e)
        }
    }

    /** Copies a picture that is part of the PDF page itself. */
    private fun copyPdfImage(found: PdfImages.Found) {
        lifecycleScope.launch {
            try {
                val c = withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "clip")
                    dir.deleteRecursively()
                    dir.mkdirs()
                    val f = File(dir, "clip.jpg")
                    val size = Pics.saveJpeg(found.bitmap, f)
                    Pics.Clip(f, size.first, size.second, found.w, found.h, 0f, 0f, 1f, 1f)
                }
                setClip(c)
                toast("Image copied. Hold on a page to paste.")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("Copy failed: ${t.message}")
            }
        }
    }

    /** An image on Android's clipboard (e.g. a screenshot from Mac2Tab), if there is one. */
    private fun clipboardImageUri(): Uri? {
        try {
            val cm = getSystemService(ClipboardManager::class.java) ?: return null
            val clip = cm.primaryClip ?: return null
            val desc = clip.description
            var descIsImage = false
            for (k in 0 until desc.mimeTypeCount) {
                if (desc.getMimeType(k).startsWith("image/")) descIsImage = true
            }
            for (k in 0 until clip.itemCount) {
                val uri = clip.getItemAt(k).uri ?: continue
                if (descIsImage) return uri
                val type = try { contentResolver.getType(uri) } catch (e: Exception) { null }
                if (type != null && type.startsWith("image/")) return uri
            }
        } catch (e: Exception) {
            Log.w(TAG, "clipboard", e)
        }
        return null
    }

    private fun canPaste(): Boolean =
        clipboardHasSelection() || clipboardImageUri() != null || Pics.clip?.file?.exists() == true

    /**
     * "Clipboard": a small window showing what's on the tablet's clipboard (a picture, a Zen selection or
     * text), with Paste when it can go on the page.
     */
    private fun showClipboard(d: Doc, pt: PlacePoint) {
        lifecycleScope.launch {
            val cm = getSystemService(ClipboardManager::class.java)
            val sel = if (clipboardHasSelection()) Pics.selClip else null
            val uri = if (sel == null) clipboardImageUri() else null
            val own = Pics.clip?.takeIf { it.file.exists() }
            val text: String? = if (sel == null && uri == null) try {
                cm?.primaryClip?.let { c -> if (c.itemCount > 0) c.getItemAt(0).coerceToText(this@MainActivity)?.toString() else null }
                    ?.takeIf { it.isNotBlank() }
            } catch (e: Exception) {
                null
            } else null
            val maxSide = dp(320)
            // a picture to show: the clipboard's image, Zen's own copied image, or a drawing of the selection
            val pic: android.graphics.Bitmap? = withContext(Dispatchers.IO) {
                try {
                    when {
                        sel != null -> drawSelectionPreview(sel, maxSide)
                        uri != null -> decodeUriThumb(uri, maxSide)
                        text == null && own != null -> Pics.decodeForScreen(own.file, maxSide)
                        else -> null
                    }
                } catch (t: Throwable) {
                    null
                }
            }
            // recent clipboard images (newest first): tap one to paste it here
            recordClipboardImage()
            val recent = withContext(Dispatchers.IO) {
                clipHistory().mapNotNull { f -> decodeFileThumb(f, dp(200))?.let { f to it } }
            }
            if (active !== d) return@launch
            // with recent images to pick from, a picture on the clipboard needs no big preview of its own
            val showTop = sel != null || text != null || recent.isEmpty()
            val box = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(24), dp(6), dp(24), dp(2))
            }
            val caption = when {
                sel != null -> "Zen selection · ${sel.strokes.size} stroke${if (sel.strokes.size == 1) "" else "s"}" +
                    if (sel.images.isNotEmpty()) " · ${sel.images.size} image${if (sel.images.size == 1) "" else "s"}" else ""
                // an image Android won't let Zen open (its app keeps it private): say whose it is
                uri != null && pic == null -> "An image from ${providerAppName(uri)}, which doesn't let other apps open it"
                uri != null || (text == null && own != null) -> "Image"
                text != null -> "Text (can't be pasted onto the page)"
                else -> "The clipboard is empty"
            }
            if (pic != null && showTop) {
                box.addView(ImageView(this@MainActivity).apply {
                    setImageBitmap(pic)
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    background = rounded(0xFF2C2C2E.toInt(), 8)
                    clipToOutline = true
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                })
            } else if (text != null) {
                box.addView(ScrollView(this@MainActivity).apply {
                    addView(TextView(this@MainActivity).apply {
                        this.text = text
                        textSize = 14f
                        setTextColor(TEXT)
                        setTextIsSelectable(true)
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = rounded(0xFF2C2C2E.toInt(), 8)
                    })
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    // long text scrolls inside a fixed height
                    if (text.length > 300) dp(220) else ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) })
            }
            if (pic == null && text == null && showTop) {
                // nothing to preview: a placeholder card, with a short line saying why
                box.addView(FrameLayout(this@MainActivity).apply {
                    background = rounded(0xFF2C2C2E.toInt(), 8)
                    addView(ImageView(this@MainActivity).apply {
                        setImageResource(if (uri != null) R.drawable.ic_image else R.drawable.ic_clipboard_empty)
                        imageTintList = ColorStateList.valueOf(TEXT_DIM)
                    }, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
                }, LinearLayout.LayoutParams(dp(220), dp(130)).apply { bottomMargin = dp(8) })
                box.addView(TextView(this@MainActivity).apply {
                    this.text = caption
                    textSize = 12f
                    setTextColor(TEXT_DIM)
                    gravity = Gravity.CENTER
                })
            }
            lateinit var dlg: AlertDialog
            if (recent.isNotEmpty()) {
                box.addView(TextView(this@MainActivity).apply {
                    this.text = "RECENT · tap one to paste it"
                    textSize = 11f
                    setTextColor(TEXT_DIM)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setPadding(0, dp(6), 0, dp(6))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                // a grid: 3 to a row, 2 rows
                val grid = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                var row: LinearLayout? = null
                for ((k, pair) in recent.withIndex()) {
                    val (f, bmp) = pair
                    if (k % 3 == 0) {
                        row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
                        grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            if (k > 0) topMargin = dp(8)
                        })
                    }
                    row!!.addView(ImageView(this@MainActivity).apply {
                        setImageBitmap(bmp)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        background = rounded(0xFF2C2C2E.toInt(), 6)
                        clipToOutline = true
                        foreground = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, rounded(Color.WHITE, 6))
                        isClickable = true
                        contentDescription = "Paste this image"
                        setOnClickListener {
                            closeDialog(dlg) {
                                dlg.cancel()
                                if (active === d && f.exists()) {
                                    pendingPlace = pt
                                    insertImage(d, { f.inputStream() }, cropAfter = false)
                                }
                            }
                        }
                    }, LinearLayout.LayoutParams(dp(100), dp(100)).apply { if (k % 3 > 0) marginStart = dp(8) })
                }
                box.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                })
            }
            // (with a preview, the preview speaks for itself)
            val b = ZenBuilder().setTitle("Clipboard").setView(box)
            if (canPaste()) b.setPositiveButton("Paste here") { _, _ ->
                if (active === d) { pendingPlace = pt; paste(d) }
            }
            b.setNegativeButton("Close", null)
            dlg = b.create()
            compactShow(dlg, 380)
        }
    }

    /**
     * The file behind a link from Zen's own file share (images it copied, shared or photographed), or null
     * for any other link. Zen reads these files directly instead of through the link.
     */
    private fun ownFileFor(uri: Uri): File? {
        if (uri.authority != "$packageName.files") return null
        val seg = uri.pathSegments
        if (seg.size < 2 || seg[0] !in setOf("share", "camera", "clip")) return null
        return try {
            val base = File(cacheDir, seg[0]).canonicalFile
            val f = File(base, seg.drop(1).joinToString("/")).canonicalFile
            if (f.path.startsWith(base.path + File.separator)) f else null // never outside those folders
        } catch (e: Exception) {
            null
        }
    }

    /** Opens an image link from the clipboard, reading Zen's own copies straight from their files. */
    private fun openClipUri(uri: Uri): java.io.InputStream? =
        ownFileFor(uri)?.let { f -> if (f.exists()) f.inputStream() else null } ?: contentResolver.openInputStream(uri)

    /** Name of the app a content link belongs to (e.g. "mac2tab"), for messages. */
    private fun providerAppName(uri: Uri): String = try {
        val info = uri.authority?.let { packageManager.resolveContentProvider(it, 0) }
        info?.applicationInfo?.loadLabel(packageManager)?.toString() ?: "another app"
    } catch (e: Exception) {
        "another app"
    }

    /** A small picture of an image on the clipboard (decoded at a reduced size). */
    private fun decodeUriThumb(uri: Uri, maxSide: Int): android.graphics.Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openClipUri(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        return openClipUri(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
    }

    /** Draws a copied Zen selection (its strokes and images) small, on white, to show it. */
    private fun drawSelectionPreview(sel: LassoClip, maxSide: Int): android.graphics.Bitmap? {
        val w = sel.w.coerceAtLeast(1f)
        val h = sel.h.coerceAtLeast(1f)
        val pad = 8f
        val sc = (maxSide - 2 * pad) / maxOf(w, h)
        val bw = (w * sc + 2 * pad).toInt().coerceAtLeast(1)
        val bh = (h * sc + 2 * pad).toInt().coerceAtLeast(1)
        val bmp = android.graphics.Bitmap.createBitmap(bw, bh, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val c = android.graphics.Canvas(bmp)
        c.translate(pad, pad)
        c.scale(sc, sc)
        val bp = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        for (im in sel.images) {
            val ib = Pics.decodeForScreen(im.file, 400) ?: continue
            val st = im.st
            val src = android.graphics.Rect((st.cl * ib.width).toInt(), (st.ct * ib.height).toInt(),
                (st.cr * ib.width).toInt(), (st.cb * ib.height).toInt())
            c.drawBitmap(ib, src, RectF(st.x, st.y, st.x + st.w, st.y + st.h), bp)
        }
        val ink = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        val inkFill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
        }
        for (st in sel.strokes) {
            ink.color = st.color
            ink.alpha = if (st.highlighter) (HIGHLIGHT_ALPHA * 255).toInt() else 255
            ink.strokeWidth = maxOf(st.width, 1f / sc)
            ink.pathEffect = linePattern(st.style, st.width)?.let { android.graphics.DashPathEffect(it, 0f) }
            Pressure.draw(c, st, ink, inkFill)
        }
        return bmp
    }

    /** Pastes the clipboard image: Margin's own copy keeps its size and crop; others are imported. */
    private fun paste(d: Doc) {
        if (clipboardHasSelection()) {
            pasteLasso(d)
            return
        }
        val uri = clipboardImageUri()
        val own = Pics.clip
        if (uri != null && !(uri.authority == "$packageName.files" && own != null && own.file.exists())) {
            val mine = ownFileFor(uri)
            if (uri.authority == "$packageName.files" && (mine == null || !mine.exists())) {
                pendingPlace = null
                toast("The copied image is no longer available · copy it again")
                return
            }
            // an image Zen copied itself is read straight from its file (Android may refuse the app its own link)
            insertImage(d, { if (mine != null) mine.inputStream() else contentResolver.openInputStream(uri) }, cropAfter = false)
        } else if (own != null && own.file.exists()) {
            pasteImage(d)
        } else {
            pendingPlace = null
            toast("There's no image on the clipboard")
        }
    }

    private fun pasteImage(d: Doc) {
        val c = Pics.clip ?: return
        lifecycleScope.launch {
            try {
                val rel = "images/${UUID.randomUUID()}.jpg"
                withContext(Dispatchers.IO) {
                    val target = File(d.dir, rel)
                    target.parentFile?.mkdirs()
                    c.file.copyTo(target, overwrite = true)
                }
                if (d.closed) return@launch
                if (active !== d) activate(d)
                val item = ImageItem(rel, c.imgW, c.imgH)
                item.cl = c.cl; item.ct = c.ct; item.cr = c.cr; item.cb = c.cb
                val place = pendingPlace
                pendingPlace = null
                pdfView.placeImage(item, c.w, c.h, place)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                toast("Paste failed: ${t.message}")
            }
        }
    }

    /** Full-screen crop editor for the selected image. */
    private fun cropSelected() {
        val d = active ?: return
        val item = pdfView.selectedImage ?: return
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { Pics.decodeForScreen(File(d.dir, item.file), 4096) }
            if (bmp == null) {
                toast("Couldn't load the image")
                return@launch
            }
            val crop = CropView(this@MainActivity, bmp, item.cl, item.ct, item.cr, item.cb)
            val dialog = Dialog(this@MainActivity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            val box = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.BLACK)
            }
            box.addView(crop, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            val bar = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(8), dp(8), dp(12))
            }
            bar.addView(button("Cancel") { closeDialog(dialog) {} })
            bar.addView(button("Reset") { crop.reset() }, lp(10))
            bar.addView(button("Done") {
                val r = crop.result()
                if (pdfView.selectedImage === item) {
                    pdfView.changeSelected {
                        it.cl = r[0]; it.ct = r[1]; it.cr = r[2]; it.cb = r[3]
                        // keep the width, adjust height to the new shape
                        it.h = it.w / it.cropAspect
                    }
                }
                closeDialog(dialog) {}
            }, lp(10))
            box.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            dialog.setContentView(box)
            dialog.window?.setWindowAnimations(R.style.ZenDialogAnim)
            dialog.show()
            // grows out of the image (where Crop was tapped) and shrinks back into it when it closes
            takeOverClosing(dialog)
            growIn(dialog, 0f)
        }
    }
}
