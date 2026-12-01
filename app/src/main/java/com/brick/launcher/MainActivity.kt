package com.brick.launcher

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.app.SearchManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CalendarContract
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Brick: a text-only launcher for the right thumb.
 *
 * Home is a short list of app names and folders, right-hand block / left-aligned text, at the
 * bottom of a flat single-colour screen; a small agenda (calendar + Todoist) sits top-left.
 * Swipe down anywhere → the full list slides down from the top, with a dial index of
 * ㄱ…ㅎ under the thumb. Swipe up → One UI's phone-wide search. Nothing reacts to touches that
 * start at the right edge, which belongs to the Good Lock back gesture.
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var repo: AppRepo
    private lateinit var font: Typeface
    private lateinit var skin: Skin
    /** The theme's full text colour, used only to light up apps with unread notifications. */
    private var bright = 0

    private lateinit var root: FrameLayout
    private lateinit var homeLayer: FrameLayout
    private lateinit var homeCols: LinearLayout
    private lateinit var pageDots: TextView
    private lateinit var agendaView: LinearLayout
    private lateinit var drawer: FrameLayout
    private lateinit var drawerBody: LinearLayout
    private lateinit var list: RecyclerView
    private lateinit var adapter: AppAdapter
    private lateinit var dock: LinearLayout
    private lateinit var indexBar: IndexBar
    private lateinit var input: EditText
    private var statusLine: StatusLine? = null
    /** Whether the UI was built with BarService's overlay running. */
    private var builtWithBar = false
    private var overlay: FrameLayout? = null      // menu, folder, prompt or settings
    private var overlayPanel: View? = null        // bottom-anchored panel that follows the keyboard
    private var menuAnchor: View? = null

    private var sysTop = 0
    private var sysBottom = 0
    private var imeBottom = 0

    private var drawerOpen = false
    private var launchedFromDrawer = false
    private var agendaAt = 0L

    private val dpf get() = resources.displayMetrics.density
    private fun dp(v: Float) = (v * dpf).toInt()
    private fun dp(v: Int) = dp(v.toFloat())
    private val px1 get() = max(1, dp(1))

    private val textScale get() = Prefs.TEXT_SCALES[prefs.textSize.coerceIn(0, Prefs.TEXT_SCALES.size - 1)]
    private val isInner get() = resources.configuration.screenWidthDp >= 600
    /** Gap kept between text and the right edge: the back-gesture strip stays untouched. */
    private val edge get() = dp(54)
    // Width from the current configuration: right after fold/unfold, root.width still holds the old screen.
    private val rootW get() = (resources.configuration.screenWidthDp * dpf).toInt().takeIf { it > 0 } ?: resources.displayMetrics.widthPixels

    // ── lifecycle ─────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        font = ResourcesCompat.getFont(this, R.font.d2coding) ?: Typeface.MONOSPACE
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
        }
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        root = FrameLayout(this)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val changed = bars.top != sysTop || bars.bottom != sysBottom || ime != imeBottom
            sysTop = bars.top; sysBottom = bars.bottom; imeBottom = ime
            if (changed) applyInsets()
            insets
        }
        root.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob ->
            if (b - t != ob - ot) root.post { renderHome() }
        }
        repo = AppRepo(this, rename = { prefs.renames[it] }) { onAppsChanged() }
        buildUi()
        repo.start()
        NotifyService.listen(onNotify)
        syncWallpaperIfNeeded()
        askHomeIfOpenedAsApp(intent)

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBack() }
        }
    }

    override fun onResume() {
        super.onResume()
        // The bar overlay was switched on/off in accessibility settings: re-lay the top.
        if (builtWithBar != BarService.active) { if (overlay != null) rebuildKeepingSettings() else buildUi() }
        applySetupIfPresent()
        if (System.currentTimeMillis() - agendaAt > 3 * 60_000L) refreshAgenda()
    }

    /** Apps shown as unread for a preview (set from the PC; not saved). */
    private var previewUnread: Set<String> = emptySet()

    private fun unreadOf(pkg: String): Int = (NotifyService.counts[pkg] ?: 0) + (if (pkg in previewUnread) 1 else 0)

    private val onNotify: () -> Unit = {
        renderHome()
        if (::adapter.isInitialized) adapter.notifyDataSetChanged()
    }

    /** Home + lock wallpaper follow the theme, so One UI's swipe-up/recents shows the same brick. */
    private fun syncWallpaperIfNeeded() {
        val sig = "${prefs.skin.id}-${prefs.texture}-v1"
        if (!prefs.wallpaperSync || prefs.wallpaperSig == sig) return
        Surface.applyWallpaper(this, prefs.skin, font, prefs.texture) { err -> if (err == null) prefs.wallpaperSig = sig }
    }

    override fun onDestroy() {
        NotifyService.unlisten(onNotify)
        repo.stop()
        super.onDestroy()
    }

    /** Android 12 and older (13+ uses the OnBackInvokedCallback registered in onCreate). */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { handleBack() }

    /** The home button while already home: close whatever is open. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        applySetupIfPresent()
        if (askHomeIfOpenedAsApp(intent)) return
        closeOverlay()
        if (reorderMode) stopReorder()
        if (drawerOpen) closeDrawer(animate = true)
        else if (homePage != 0) flipHomePage(0, 0f)
    }

    override fun onStop() {
        super.onStop()
        // Came back from an app launched out of the list: start from a clean home.
        if (launchedFromDrawer) { closeOverlay(); closeDrawer(animate = false); launchedFromDrawer = false }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Fold ↔ unfold: rebuild for the new width immediately, no restart.
        closeOverlay()
        val wasOpen = drawerOpen
        buildUi()
        if (wasOpen) openDrawer(animate = false)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CALENDAR) {
            prefs.calendarOn = AgendaSource.hasCalendar(this)
            refreshAgenda()
            if (overlay != null && settingsOpen) renderSettings()
        }
    }

    private fun handleBack() {
        when {
            reorderMode -> stopReorder()
            overlay != null -> closeOverlay()
            drawerOpen && input.text.isNotEmpty() -> input.setText("")
            drawerOpen -> closeDrawer(animate = true)
        }
    }

    // ── building ──────────────────────────────────────────────

    private fun buildUi() {
        // Everything is drawn at the quieter "unlit" level; full brightness is kept for unread apps.
        val base = prefs.skin
        bright = base.fg
        skin = base.copy(fg = blend(base.fg, base.bg, 0.08f))
        root.removeAllViews()
        root.setBackgroundColor(skin.bg)
        window.setBackgroundDrawable(ColorDrawable(skin.bg))
        val ctl = WindowInsetsControllerCompat(window, root)
        ctl.isAppearanceLightStatusBars = false
        ctl.isAppearanceLightNavigationBars = false
        // With the bar overlay (BarService) running, One UI's bar stays up under Brick's line, so
        // a pull from the top opens its shade in one go. Without it, hide the bar and draw our own.
        builtWithBar = BarService.active
        val ownLine = prefs.hideStatusBar && !builtWithBar
        if (ownLine) {
            ctl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctl.hide(WindowInsetsCompat.Type.statusBars())
        } else ctl.show(WindowInsetsCompat.Type.statusBars())

        // LCD skins: the unlit pixel grid sits under everything.
        if (prefs.texture && !skin.crt) root.addView(textureView(), FrameLayout.LayoutParams(-1, -1))

        // Home
        homeLayer = FrameLayout(this).apply {
            // Hold on empty home → settings. Longer than the system long-press so it doesn't
            // open by accident; moving the finger or lifting it early cancels.
            val hold = Runnable { performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); openSettings() }
            var hx = 0f; var hy = 0f
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { hx = e.x; hy = e.y; v.postDelayed(hold, SETTINGS_HOLD_MS) }
                    MotionEvent.ACTION_MOVE -> if (abs(e.x - hx) > slop || abs(e.y - hy) > slop) v.removeCallbacks(hold)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.removeCallbacks(hold)
                }
                true
            }
        }
        agendaView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        homeLayer.addView(agendaView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        homeCols = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        homeLayer.addView(homeCols, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))
        pageDots = text(10f, skin.dim).apply { letterSpacing = 0.2f }
        homeLayer.addView(pageDots, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END))
        root.addView(homeLayer, FrameLayout.LayoutParams(-1, -1))

        buildDrawer()
        root.addView(drawer, FrameLayout.LayoutParams(-1, -1))

        // One UI's status bar is hidden; this LCD line replaces it (over home and the list).
        if (ownLine) {
            statusLine = StatusLine(this, font).apply {
                fg = skin.fg; dim = skin.dim; bg = skin.bg
                // Tap → One UI's panels, like a pull (left half notifications, right half quick panel).
                setOnTouchListener { v, e -> if (e.actionMasked == MotionEvent.ACTION_UP) { openShade(e.rawX); v.performClick() }; true }
            }
            root.addView(statusLine, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        } else statusLine = null

        // CRT skins: scanlines over everything (touches pass through).
        if (prefs.texture && skin.crt) root.addView(textureView(), FrameLayout.LayoutParams(-1, -1))

        applyInsets()
        renderHome()
        renderDrawerList()
        renderAgenda(Agenda.fromJson(prefs.agendaCache))
    }

    private fun applyInsets() {
        if (!::homeCols.isInitialized) return
        (homeCols.layoutParams as FrameLayout.LayoutParams).apply {
            marginEnd = edge
            bottomMargin = sysBottom + homeLift()
        }
        homeCols.requestLayout()
        (pageDots.layoutParams as FrameLayout.LayoutParams).apply { marginEnd = edge + dp(6); bottomMargin = sysBottom + homeLift() - dp(22) }
        pageDots.requestLayout()
        val lineH = if (statusLine != null) dp(26) else 0
        statusLine?.let { s ->
            (s.layoutParams as FrameLayout.LayoutParams).apply { topMargin = sysTop + dp(2); marginStart = dp(24); marginEnd = dp(30) } // lined up with the agenda (24) and the right column; same in the shade and the overlay
            s.requestLayout()
        }
        (agendaView.layoutParams as FrameLayout.LayoutParams).apply {
            marginStart = dp(24)
            topMargin = sysTop + lineH + dp(48)
        }
        agendaView.requestLayout()
        drawerBody.setPadding(0, sysTop + lineH + dp(10), 0, max(sysBottom, imeBottom))
        overlayPanel?.let { p ->
            (p.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.gravity and Gravity.BOTTOM == Gravity.BOTTOM) { lp.bottomMargin = max(sysBottom, imeBottom) + dp(24); p.requestLayout() }
            }
        }
        renderHome()
    }

    private fun textureView(): View = View(this).apply {
        Surface.tile(skin, dp(3))?.let {
            background = BitmapDrawable(resources, it).apply { setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) }
        }
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun text(size: Float, color: Int = skin.fg): TextView = TextView(this).apply {
        typeface = font
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size * textScale)
        setTextColor(color)
        includeFontPadding = false
        if (skin.crt && color == skin.fg) setShadowLayer(dpf * 5, 0f, 0f, withAlpha(skin.fg, 0x70))
    }

    /** A small inverted label, like the "메뉴" tab on the Sharp dictionary. */
    private fun tag(label: String, size: Float = 12f): TextView = text(size, skin.bg).apply {
        text = label
        setTypeface(font, Typeface.BOLD)
        setShadowLayer(0f, 0f, 0f, 0)
        setBackgroundColor(skin.fg)
        setPadding(dp(6), dp(1), dp(6), dp(1))
    }

    private fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    /** Inverts (fg block, bg text) when pressed or marked active. */
    private fun invertingBackground(): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(skin.fg))
        addState(intArrayOf(android.R.attr.state_activated), ColorDrawable(skin.fg))
        addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
    }

    private fun invertingText(normal: Int = skin.fg) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf(android.R.attr.state_activated), intArrayOf()),
        intArrayOf(skin.bg, skin.bg, normal)
    )

    // ── home ──────────────────────────────────────────────────

    private sealed class HomeItem {
        abstract val key: String
        class App(val app: AppEntry) : HomeItem() { override val key get() = app.key }
        class Dir(val folder: Folder, val apps: List<AppEntry>) : HomeItem() { override val key get() = folder.key }
        /** One UI phone-wide search, placed and moved like an app. */
        object Search : HomeItem() { override val key get() = SEARCH_KEY }
    }

    private fun homeItems(): List<HomeItem> {
        val hidden = prefs.hidden
        val folders = prefs.folders
        return prefs.favorites.mapNotNull { k ->
            if (k == SEARCH_KEY) null // phone search is now a triple tap on empty space
            else if (k.startsWith("folder:")) folders[k.removePrefix("folder:")]?.let { f ->
                HomeItem.Dir(f, f.apps.mapNotNull { repo.byKey(it) }.filter { it.key !in hidden })
            } else repo.byKey(k)?.takeIf { it.key !in hidden }?.let { HomeItem.App(it) }
        }
    }

    private fun rowHeight() = dp(46 * textScale)

    private fun renderHome() {
        if (!::homeCols.isInitialized) return
        val h = root.height
        if (h == 0) { root.post { if (root.height > 0) renderHome() }; return }
        homeCols.removeAllViews()
        val items = homeItems()
        if (items.isEmpty()) {
            homeCols.addView(text(14f, skin.dim).apply {
                text = if (repo.apps.isEmpty()) "" else "홈이 비어 있어요\n▾ 아래로 내려서\n  앱을 길게 눌러 추가"
                setLineSpacing(0f, 1.5f)
            })
            return
        }
        // Every home item is reachable: the list is split into pages that fit the thumb zone,
        // and a sideways swipe in the middle of the screen flips between them.
        // Rows live between ~28% from the top and the lift above the bottom: the arc a right
        // thumb reaches without folding. 
        val area = (h - sysTop - sysBottom) * 0.72f - homeLift()
        val maxRows = max(1, (area / rowHeight()).toInt())
        val perPage = if (isInner) 2 * min(maxRows, (prefs.innerCount + 1) / 2) else min(prefs.coverCount, maxRows)
        homePages = max(1, (items.size + perPage - 1) / perPage)
        homePage = homePage.coerceIn(0, homePages - 1)
        val start = homePage * perPage
        val page = items.subList(start, min(items.size, start + perPage))
        if (isInner) {
            val perCol = (page.size + 1) / 2
            val right = page.take(perCol)
            val left = page.drop(perCol)
            if (left.isNotEmpty()) {
                homeCols.addView(column(left, start + perCol), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(40) })
            }
            homeCols.addView(column(right, start))
        } else {
            homeCols.addView(column(page, start))
        }
        val dots = if (homePages > 1) (0 until homePages).joinToString(" ") { if (it == homePage) "■" else "□" } else ""
        pageDots.text = if (!reorderMode) dots
            else (if (reorderPicked == null) "옮길 항목 탭" else "놓을 자리 탭") + " · 빈 곳 탭=끝  " + dots
    }

    /** x where the app list column begins; the empty dark area left of it closes the list on swipe-up. */
    private var listColumnStart = 0
    // Reorder mode: tap an item to pick it, tap another to put it in that spot (works across
    // pages: swipe while an item is picked). Empty space / back / home ends it.
    private var reorderMode = false
    private var reorderPicked: String? = null

    private fun startReorder(key: String) {
        reorderMode = true; reorderPicked = key
        renderHome()
    }

    private fun stopReorder() {
        reorderMode = false; reorderPicked = null
        renderHome()
    }

    private fun reorderTap(key: String) {
        val picked = reorderPicked
        if (picked == null || picked == key) {
            reorderPicked = if (picked == key) null else key
        } else {
            val f = prefs.favorites.toMutableList()
            val to = f.indexOf(key)
            if (to >= 0 && f.remove(picked)) { f.add(to.coerceAtMost(f.size), picked); prefs.favorites = f }
            homeCols.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            reorderPicked = null
        }
        renderHome()
    }

    private var homePage = 0
    private var homePages = 1

    /** Empty band above the bottom: the lowest corner is where a right thumb has to fold most. */
    private fun homeLift() = max(dp(72), ((root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels) * 0.11f).toInt())


    /** Slide the home list out, swap to page [to], slide it in from the other side. */
    private fun flipHomePage(to: Int, fromDx: Float) {
        val w = root.width.toFloat()
        if (to == homePage || to !in 0 until homePages) {
            homeCols.animate().translationX(0f).setDuration(160).start(); return
        }
        homeCols.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val dir = if (to > homePage) -1 else 1
        homeCols.animate().translationX(dir * w * 0.6f).alpha(0f).setDuration(110).withEndAction {
            homePage = to
            renderHome()
            homeCols.translationX = -dir * w * 0.3f
            homeCols.animate().translationX(0f).alpha(1f).setDuration(160).setInterpolator(DecelerateInterpolator()).start()
        }.start()
    }

    private fun column(items: List<HomeItem>, firstIndex: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.START
        items.forEachIndexed { i, it -> addView(homeRow(it, firstIndex + i), LinearLayout.LayoutParams(-2, rowHeight())) }
    }

    @SuppressLint("SetTextI18n")
    private fun homeRow(item: HomeItem, index: Int): View = LinearLayout(this).apply {
        if (reorderMode && item.key == reorderPicked) post { isActivated = true }
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), 0, dp(8), 0)
        background = invertingBackground()
        if (skin.numbered) {
            addView(text(11.5f, skin.bg).apply {
                text = (index + 1).toString()
                setTypeface(font, Typeface.BOLD)
                gravity = Gravity.CENTER
                minWidth = dp(22)
                setPadding(dp(3), dp(1), dp(3), dp(1))
                isDuplicateParentStateEnabled = true
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(skin.bg))
                    addState(intArrayOf(android.R.attr.state_activated), ColorDrawable(skin.bg))
                    addState(intArrayOf(), ColorDrawable(skin.fg))
                }
                setTextColor(ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf(android.R.attr.state_activated), intArrayOf()),
                    intArrayOf(skin.fg, skin.fg, skin.bg)))
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(12) })
        }
        when (item) {
            is HomeItem.App -> {
                addView(text(18f).apply {
                    text = item.app.label + if (item.app.isWork) " ·w" else ""
                    maxLines = 1
                    isDuplicateParentStateEnabled = true
                    setTextColor(invertingText())
                    unreadName(this, unreadOf(item.app.component.packageName) > 0, dimOthers = true)
                })
                setOnClickListener { if (reorderMode) reorderTap(item.key) else launch(item.app, this) }
                setOnLongClickListener {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    appMenu(this, item.app, Where.HOME); true
                }
            }
            HomeItem.Search -> {
                addView(text(18f).apply {
                    text = "⌕ 폰 검색"
                    maxLines = 1
                    isDuplicateParentStateEnabled = true
                    setTextColor(invertingText())
                })
                setOnClickListener { openGlobalSearch() }
                setOnLongClickListener {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    showPanel(this, "폰 검색", "메뉴", listOf(
                        PanelRow("위로", onClick = { closeOverlay(); moveFavorite(SEARCH_KEY, -1) }),
                        PanelRow("아래로", onClick = { closeOverlay(); moveFavorite(SEARCH_KEY, 1) }),
                        PanelRow("홈에서 제거", onClick = { closeOverlay(); prefs.favorites = prefs.favorites - SEARCH_KEY; renderHome() }),
                    ), numbered = true); true
                }
            }
            is HomeItem.Dir -> {
                addView(text(18f).apply {
                    text = item.folder.name
                    maxLines = 1
                    isDuplicateParentStateEnabled = true
                    setTextColor(invertingText())
                    unreadName(this, item.apps.any { unreadOf(it.component.packageName) > 0 }, dimOthers = true)
                })
                addView(text(13f, skin.dim).apply {
                    text = "/"
                    isDuplicateParentStateEnabled = true
                    setTextColor(invertingText(skin.dim))
                })
                setOnClickListener { if (reorderMode) reorderTap(item.key) else openFolder(this, item.folder.id) }
                setOnLongClickListener {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    folderMenu(this, item.folder, fromHome = true); true
                }
            }
        }
    }

    /**
     * How an app with unread notifications stands out (setting "알림 표시 방식"):
     *  0 both: every other name is quieter, the unread one lit, bold and glowing
     *  1 brightness: others quieter, unread at full brightness (like a lit LCD segment)
     *  2 bold + glow: unread name bold with a strong phosphor glow
     *  3 cursor: a blinking ▌ after the name
     * Every name also gets the ambient Matrix decode. [dimOthers]: false in the long app list,
     * where dimming everything would hurt reading.
     */
    private fun unreadName(tv: TextView, unread: Boolean, @Suppress("UNUSED_PARAMETER") dimOthers: Boolean) {
        val st = prefs.unreadStyle
        val label = tv.text.toString().removePrefix("▸ ")
        // Recycled list rows: start from the row's own background/padding every time.
        @Suppress("UNCHECKED_CAST")
        val orig = (tv.getTag(R.id.orig_look) as? Pair<android.graphics.drawable.Drawable?, IntArray>)
            ?: Pair(tv.background, intArrayOf(tv.paddingLeft, tv.paddingTop, tv.paddingRight, tv.paddingBottom)).also { tv.setTag(R.id.orig_look, it) }
        tv.background = orig.first
        orig.second.let { tv.setPadding(it[0], it[1], it[2], it[3]) }
        tv.setTypeface(font, Typeface.NORMAL)
        if (skin.crt) tv.setShadowLayer(dpf * 5, 0f, 0f, withAlpha(skin.fg, 0x70)) else tv.setShadowLayer(0f, 0f, 0f, 0)
        tv.setTextColor(invertingText())
        var text: CharSequence = label
        when {
            !unread -> {}
            // 0: the name sits in a lit block (Sharp dictionary selection)
            st == 0 -> {
                tv.background = GradientDrawable().apply { setColor(bright) }
                tv.setPadding(dp(4), 0, dp(4), 0)
                tv.setTextColor(skin.bg)
                tv.setShadowLayer(0f, 0f, 0f, 0)
            }
            // 1: blown-out bright: the theme colour pushed most of the way to white, glowing
            st == 1 -> {
                val hot = blend(bright, Color.WHITE, 0.62f)
                tv.setTextColor(invertingText(hot))
                tv.setShadowLayer(dpf * 10, 0f, 0f, withAlpha(bright, 0xFF))
            }
            // 2: a prompt arrow in front
            st == 2 -> { text = "▸ $label"; tv.setTextColor(invertingText(bright)) }
            // 3: bold with a strong phosphor glow
            st == 3 -> {
                tv.setTypeface(font, Typeface.BOLD)
                tv.setTextColor(invertingText(bright))
                tv.setShadowLayer(dpf * 9, 0f, 0f, withAlpha(bright, 0xD0))
            }
        }
        tv.text = text
        Glitch.start(tv, text, unread = unread && st == 4)
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = (((a shr s) and 0xFF) * (1 - t) + ((b shr s) and 0xFF) * t).toInt() shl s
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }

    /** Unread mark after an app name: a small inverted count, like a lit LCD segment. */
    private fun badge(n: Int): TextView? = if (n <= 0) null else text(10.5f, skin.bg).apply {
        text = if (n > 9) "9+" else n.toString()
        setTypeface(font, Typeface.BOLD)
        setShadowLayer(0f, 0f, 0f, 0)
        gravity = Gravity.CENTER
        minWidth = dp(16)
        setPadding(dp(3), dp(1), dp(3), dp(1))
        background = GradientDrawable().apply { setColor(skin.fg); setStroke(px1, skin.bg) }
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) }
    }

    /** The same mark inside a single-line TextView (app list rows). */
    private fun badgeSpan(label: CharSequence, n: Int): CharSequence {
        if (n <= 0) return label
        val tag = " ${if (n > 9) "9+" else n} "
        return android.text.SpannableStringBuilder(label).append("  ").apply {
            val s = length
            append(tag)
            setSpan(android.text.style.BackgroundColorSpan(skin.fg), s, length, 0)
            setSpan(android.text.style.ForegroundColorSpan(skin.bg), s, length, 0)
            setSpan(android.text.style.RelativeSizeSpan(0.7f), s, length, 0)
        }
    }

    // ── agenda (top-left) ─────────────────────────────────────

    private fun refreshAgenda() {
        agendaAt = System.currentTimeMillis()
        if (!prefs.widgetOn || (!prefs.calendarOn && prefs.todoistToken.isEmpty())) {
            renderAgenda(null); return
        }
        val (maxE, maxT) = if (isInner) 5 to 12 else 3 to 8
        Thread {
            val a = AgendaSource.load(this, prefs, maxE, maxT)
            runOnUiThread {
                prefs.agendaCache = a.toJson()
                if (!isFinishing) renderAgenda(a)
            }
        }.start()
    }

    private fun renderAgenda(a: Agenda?) {
        if (!::agendaView.isInitialized) return
        agendaView.removeAllViews()
        if (a == null || !prefs.widgetOn || (a.events == null && a.tasks == null)) return
        val maxW = (rootW * if (isInner) 0.34f else 0.5f).toInt()
        val day = SimpleDateFormat("M.d E", Locale.KOREA).format(System.currentTimeMillis())
        agendaView.addView(text(12f, skin.dim).apply { text = "오늘 $day" }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(8) })

        fun section(label: String, lines: List<AgendaLine>, empty: String, onClick: () -> Unit) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = invertingBackground()
                setPadding(0, dp(2), dp(6), dp(4))
                setOnClickListener { onClick() }
            }
            box.addView(tag(label, 11f), LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(4) })
            if (lines.isEmpty()) box.addView(text(13f, skin.dim).apply { text = empty; isDuplicateParentStateEnabled = true; setTextColor(invertingText(skin.dim)) })
            for (l in lines) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isDuplicateParentStateEnabled = true }
                row.addView(text(13f, skin.dim).apply {
                    text = l.prefix; minWidth = dp(44); isDuplicateParentStateEnabled = true; setTextColor(invertingText(skin.dim))
                })
                row.addView(text(14f).apply {
                    text = l.text + if (l.late) " !" else ""
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    isDuplicateParentStateEnabled = true; setTextColor(invertingText())
                }, LinearLayout.LayoutParams(-2, -2))
                box.addView(row, LinearLayout.LayoutParams(-2, dp(21 * textScale)))
            }
            agendaView.addView(box, LinearLayout.LayoutParams(maxW, -2).apply { bottomMargin = dp(10) })
        }

        a.events?.let { section("일정", it, "일정 없음") { openCalendar() } }
        a.tasks?.let { section("관리함", it, a.taskError ?: "비어 있음") { openTodoist() } }
    }

    private fun openCalendar() {
        val uri = CalendarContract.CONTENT_URI.buildUpon().appendPath("time").appendPath(System.currentTimeMillis().toString()).build()
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun openTodoist() {
        val i = packageManager.getLaunchIntentForPackage("com.todoist")
        if (i != null) startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        else runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://app.todoist.com/app/today"))) }
    }

    // ── drawer ────────────────────────────────────────────────

    private fun buildDrawer() {
        drawer = FrameLayout(this).apply {
            setBackgroundColor(if (prefs.texture && !skin.crt) Color.TRANSPARENT else skin.bg)
            visibility = View.GONE
            isClickable = true // swallow touches that reach the empty parts
        }
        // The drawer covers home: give it the same textured surface.
        if (prefs.texture && !skin.crt) {
            drawer.addView(View(this).apply { setBackgroundColor(skin.bg) }, FrameLayout.LayoutParams(-1, -1))
            drawer.addView(textureView(), FrameLayout.LayoutParams(-1, -1))
        }
        drawerBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        drawer.addView(drawerBody, FrameLayout.LayoutParams(-1, -1))

        adapter = AppAdapter()
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            // Plain up/down scrolling browses the list; the dial rolls along with it, 1:1.
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (rv.scrollState == RecyclerView.SCROLL_STATE_IDLE || indexBar.visibility != View.VISIBLE) return
                    indexBar.follow(itemToDial(listPosition()))
                }
            })
        }
        drawerBody.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))

        val w = rootW
        dock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, edge - dp(8), dp(14))
        }
        dock.addView(View(this).apply { setBackgroundColor(skin.dim) }, LinearLayout.LayoutParams(-1, px1))
        indexBar = IndexBar(this, font).apply {
            fg = skin.fg; dim = skin.dim; bg = skin.bg
            scale = textScale
            onScrub = { d -> scrollListTo(dialToItem(d)) }
        }
        dock.addView(indexBar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        val prompt = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
        }
        prompt.addView(text(16f).apply { text = "> " })
        input = editText("검색 · 초성 · 발음").apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { renderDrawerList() }
            })
            setOnEditorActionListener { _, _, _ ->
                adapter.firstApp()?.let { launch(it, null) }; true
            }
        }
        prompt.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        prompt.addView(text(13f).apply {
            text = "⌕ 폰 전체"
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply { setStroke(px1, skin.dim); setColor(Color.TRANSPARENT) }
            setOnClickListener { openGlobalSearch() }
        })
        dock.addView(prompt, LinearLayout.LayoutParams(-1, -2))
        drawerBody.addView(dock, LinearLayout.LayoutParams(-1, -2).apply {
            // Inner screen: the dock lives on the right half, under the right thumb.
            if (isInner) marginStart = (w * 0.58f).toInt()
        })

        // List column: right-hand block, left-aligned text.
        // Pushed right, close to the thumb; long names end in "…".
        // Then nudged left by three small (12sp header) characters, so a couple more letters of long names show.
        val nudge = android.graphics.Paint().apply {
            typeface = font
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f * textScale, resources.displayMetrics)
        }.measureText("가가가").toInt()
        val start = (w * 0.64f).toInt() - nudge
        listColumnStart = start
        list.setPadding(start, dp(6), edge, dp(10))
    }

    private fun editText(hintText: String): EditText = EditText(this).apply {
        typeface = font
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f * textScale)
        setTextColor(skin.fg)
        setHintTextColor(skin.dim)
        hint = hintText
        background = null
        setPadding(0, dp(8), 0, dp(8))
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        if (Build.VERSION.SDK_INT >= 29) textCursorDrawable = GradientDrawable().apply {
            setColor(skin.fg); setSize(dp(8), dp(18))
        }
    }

    private fun renderDrawerList() {
        if (!::adapter.isInitialized) return
        val q = input.text?.toString().orEmpty()
        val hidden = prefs.hidden
        val folders = prefs.folders.values.sortedWith { a, b -> java.text.Collator.getInstance(Locale.KOREAN).compare(a.name, b.name) }
        if (q.isNotBlank()) {
            val dirs = folders.filter { it.name.contains(q.trim(), ignoreCase = true) || KoreanReading.matchesInitials(it.name, q) }
            adapter.submit(dirs.map { Row.Dir(it) } + repo.search(q, hidden).map { Row.App(it) })
            indexBar.visibility = View.GONE
        } else {
            val rows = ArrayList<Row>()
            // Folders first, under "/", like directories at the top of `ls`.
            if (folders.isNotEmpty()) {
                rows += Row.Header('/')
                folders.forEach { rows += Row.Dir(it) }
            }
            var cur: Char? = null
            for (a in repo.apps) {
                if (a.key in hidden) continue
                if (a.section != cur) { cur = a.section; rows += Row.Header(a.section) }
                rows += Row.App(a)
            }
            adapter.submit(rows)
            indexBar.letters = (if (folders.isNotEmpty()) listOf('/') else emptyList()) + KoreanReading.INDEX
            indexBar.available = rows.filterIsInstance<Row.Header>().map { it.ch }.toSet()
            indexBar.visibility = View.VISIBLE
            rebuildAnchors()
        }
        list.scrollToPosition(0)
        indexBar.reset()
    }

    // Dial ↔ list mapping: each section header is an anchor (dial index, adapter position);
    // positions in between are interpolated, so both move together continuously.
    private var anchors: List<Pair<Float, Float>> = emptyList()

    private fun rebuildAnchors() {
        val letters = indexBar.letters
        anchors = adapter.headers().mapNotNull { (ch, pos) ->
            val i = letters.indexOf(ch)
            if (i < 0) null else i.toFloat() to pos.toFloat()
        }
    }

    private fun interp(x: Float, pts: List<Pair<Float, Float>>): Float {
        if (pts.isEmpty()) return 0f
        if (x <= pts.first().first) return pts.first().second
        for (k in 0 until pts.size - 1) {
            val (x0, y0) = pts[k]; val (x1, y1) = pts[k + 1]
            if (x <= x1) return if (x1 == x0) y0 else y0 + (x - x0) / (x1 - x0) * (y1 - y0)
        }
        return pts.last().second
    }

    private fun dialToItem(d: Float) = interp(d, anchors)
    private fun itemToDial(p: Float) = interp(p, anchors.map { it.second to it.first })

    /** Fractional adapter position at the top of the list. */
    private fun listPosition(): Float {
        val lm = list.layoutManager as LinearLayoutManager
        val first = lm.findFirstVisibleItemPosition()
        if (first < 0) return 0f
        val v = lm.findViewByPosition(first) ?: return first.toFloat()
        val top = v.top - list.paddingTop
        return first + (-top.toFloat() / v.height.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    private fun scrollListTo(p: Float) {
        val lm = list.layoutManager as LinearLayoutManager
        val i = p.toInt().coerceIn(0, (adapter.itemCount - 1).coerceAtLeast(0))
        val h = dp(44 * textScale)
        lm.scrollToPositionWithOffset(i, -((p - i) * h).toInt())
    }

    private fun openDrawer(animate: Boolean) {
        drawerOpen = true
        drawer.visibility = View.VISIBLE
        val h = root.height.toFloat()
        if (!animate || h == 0f) { drawer.translationY = 0f; return }
        if (drawer.translationY == 0f) drawer.translationY = -h
        drawer.animate().translationY(0f).setDuration(220).setInterpolator(DecelerateInterpolator(1.6f)).setListener(null).start()
    }

    private fun closeDrawer(animate: Boolean) {
        drawerOpen = false
        hideKeyboard()
        val done = {
            drawer.visibility = View.GONE
            if (input.text.isNotEmpty()) input.setText("")
            list.scrollToPosition(0)
            indexBar.reset()
        }
        if (!animate) { drawer.animate().cancel(); drawer.translationY = -root.height.toFloat(); done(); return }
        drawer.animate().translationY(-root.height.toFloat()).setDuration(200)
            .setInterpolator(DecelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { drawer.animate().setListener(null); if (!drawerOpen) done() }
            }).start()
    }

    private fun hideKeyboard() {
        currentFocus?.clearFocus()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
    }

    @SuppressLint("WrongConstant")
    /** Pull from the top band: One UI's split shade in one go — left half → notifications, right half → quick settings. */
    private fun openShade(rawX: Float = 0f) {
        val loc = IntArray(2).also { root.getLocationOnScreen(it) }
        val right = rawX - loc[0] > root.width / 2f
        runCatching {
            val sb = getSystemService("statusbar") ?: return
            Class.forName("android.app.StatusBarManager")
                .getMethod(if (right) "expandSettingsPanel" else "expandNotificationsPanel").invoke(sb)
        }
    }

    /**
     * One-time import of a home layout (files/import.json, the oneui_layout.json format):
     * dock + home become the home list in that order, folders keep their apps, and folders
     * that only lived in the app drawer become list folders under "/". Apps are matched by name.
     */
    private fun importLayoutIfPresent() {
        val f = java.io.File(filesDir, "import.json")
        if (!f.exists() || repo.apps.isEmpty()) return
        runCatching {
            val o = org.json.JSONObject(f.readText())
            fun norm(s: String) = s.lowercase().replace(" ", "")
            val byName = HashMap<String, AppEntry>()
            for (a in repo.apps) byName.putIfAbsent(norm(a.label), a)
            fun find(name: String) = byName[norm(name)]
            val folders = LinkedHashMap<String, Folder>()
            for ((id, fo) in prefs.folders) folders[id] = fo
            fun folder(obj: org.json.JSONObject): String {
                val name = obj.getString("folder")
                val arr = obj.getJSONArray("apps")
                val keys = (0 until arr.length()).mapNotNull { find(arr.getString(it))?.key }
                val existing = folders.values.firstOrNull { it.name == name }
                return if (existing != null) {
                    folders[existing.id] = existing.copy(apps = (existing.apps + keys).distinct()); existing.id
                } else {
                    val id = "imp" + Integer.toHexString(name.hashCode())
                    folders[id] = Folder(id, name, keys.distinct()); id
                }
            }
            val fav = ArrayList<String>()
            for (section in listOf("dock", "home")) {
                val arr = o.optJSONArray(section) ?: continue
                for (i in 0 until arr.length()) {
                    val v = arr.get(i)
                    val key = if (v is org.json.JSONObject) "folder:" + folder(v) else find(v.toString())?.key
                    if (key != null && key !in fav) fav += key
                }
            }
            o.optJSONArray("drawer")?.let { arr -> for (i in 0 until arr.length()) (arr.get(i) as? org.json.JSONObject)?.let { folder(it) } }
            prefs.folders = folders
            prefs.favorites = fav
            f.renameTo(java.io.File(filesDir, "import.done.json"))
            Toast.makeText(this, "홈 가져오기: ${fav.size}개 · 폴더 ${folders.size}개", Toast.LENGTH_LONG).show()
        }.onFailure { Toast.makeText(this, "가져오기 실패: ${it.message}", Toast.LENGTH_LONG).show() }
    }

    /** One-time setup values pushed by the PC tools (files/setup.json): Todoist token, calendar. */
    private fun applySetupIfPresent() {
        val f = java.io.File(filesDir, "setup.json")
        if (!f.exists()) return
        runCatching {
            val o = org.json.JSONObject(f.readText())
            if (o.has("todoistToken")) prefs.todoistToken = o.getString("todoistToken")
            o.optJSONArray("favorites")?.let { a -> prefs.favorites = List(a.length()) { a.getString(it) } }
            o.optJSONObject("renames")?.let { r -> prefs.renames = prefs.renames + r.keys().asSequence().associateWith { r.getString(it) }; repo.reloadAsync() }
            o.optJSONArray("previewUnread")?.let { a -> previewUnread = List(a.length()) { a.getString(it) }.toSet() }
            if (o.has("unreadStyle")) prefs.unreadStyle = o.getInt("unreadStyle")
            renderHome(); adapter.notifyDataSetChanged()
            if (o.has("skin")) { prefs.skin = Skin.byId(o.getString("skin")); buildUi() }
            if (o.has("calendarOn")) prefs.calendarOn = o.getBoolean("calendarOn") && AgendaSource.hasCalendar(this)
        }
        f.delete()
        refreshAgenda()
    }

    private fun onAppsChanged() {
        importLayoutIfPresent()
        applySetupIfPresent()
        if (SEARCH_KEY in prefs.favorites) prefs.favorites = prefs.favorites - SEARCH_KEY
        renderHome()
        renderDrawerList()
    }

    // ── gestures: down = list, up = phone-wide search ─────────

    private val slop by lazy { ViewConfiguration.get(this).scaledTouchSlop }
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    // 0 none, 1 pulling list down, -1 swipe up on home, 2 pushing list up,
    // 3 sideways on home (pages), 4 pull down from the top band (notification shade)
    private var dragMode = 0
    private var velocity: VelocityTracker? = null
    private var fromTop = false

    /** Top band (status line and a bit below): swipes here belong to notifications, not the list. */
    private fun topBand() = sysTop + (if (statusLine != null) dp(26) else 0) + dp(56)

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (overlay != null) return super.dispatchTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX; downY = ev.rawY; dragMode = 0
                val loc = IntArray(2).also { root.getLocationOnScreen(it) }
                fromTop = ev.rawY - loc[1] < topBand()
                // Edge strips belong to the system: Good Lock back (right), One Hand Operation+ (both sides).
                val x = ev.rawX - loc[0]
                tracking = if (drawerOpen) {
                    x > dp(24) && x < root.width - dp(24) && !touchInside(indexBar, ev)
                } else {
                    // On home only the thumb zone listens: the right part of the screen below the
                    // top band. The agenda (top-left) and the left side never start a swipe there.
                    // The top band itself listens across the width: left half → One UI's
                    // notifications, right half → its quick panel.
                    val zoneLeft = root.width * (if (isInner) 0.5f else 0.3f)
                    if (fromTop) x > dp(24) && x < root.width - dp(24)
                    else x > zoneLeft && x < root.width - dp(24) && !touchInside(agendaView, ev)
                }
                velocity?.recycle(); velocity = VelocityTracker.obtain().also { it.addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(ev)
                val dx = ev.rawX - downX; val dy = ev.rawY - downY
                if (tracking && dragMode == 0 && !drawerOpen && homePages > 1 &&
                    abs(dx) > slop * 1.5f && abs(dx) > abs(dy) * 1.3f) {
                    dragMode = 3
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(cancel); cancel.recycle()
                    homeCols.animate().cancel()
                }
                if (tracking && dragMode == 0 && abs(dy) > slop * 1.5f && abs(dy) > abs(dx) * 1.3f) {
                    dragMode = when {
                        !drawerOpen && dy > 0 && fromTop -> 4
                        !drawerOpen && dy > 0 -> 1
                        // Open list: pushing up closes it when the list can't scroll further
                        // (end of list) or the drag started outside the list (dock).
                        drawerOpen && dy < 0 && (!touchInsideRaw(list, downX, downY) || downX - IntArray(2).also { root.getLocationOnScreen(it) }[0] < listColumnStart || !list.canScrollVertically(1)) -> 2
                        else -> 0
                    }
                    if (dragMode != 0) {
                        val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancel); cancel.recycle()
                        if (dragMode == 1) {
                            drawer.animate().cancel()
                            drawer.translationY = -root.height.toFloat()
                            drawer.visibility = View.VISIBLE
                        }
                    }
                }
                when (dragMode) {
                    1 -> { drawer.translationY = (-root.height + dy).coerceIn(-root.height.toFloat(), 0f); return true }
                    2 -> { drawer.translationY = dy.coerceIn(-root.height.toFloat(), 0f); return true }
                    -1, 4 -> return true
                    3 -> {
                        val atEnd = (dx > 0 && homePage == 0) || (dx < 0 && homePage == homePages - 1)
                        homeCols.translationX = if (atEnd) dx / 4f else dx
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocity?.addMovement(ev)
                velocity?.computeCurrentVelocity(1000)
                val vy = velocity?.yVelocity ?: 0f
                val vx = velocity?.xVelocity ?: 0f
                velocity?.recycle(); velocity = null
                val dy = ev.rawY - downY
                val h = root.height
                val up = ev.actionMasked == MotionEvent.ACTION_UP
                val mode = dragMode
                dragMode = 0
                if (mode == 0 && up && !drawerOpen && abs(ev.rawX - downX) < slop && abs(dy) < slop &&
                    !touchInside(homeCols, ev) && !touchInside(agendaView, ev) && statusLine?.let { touchInside(it, ev) } != true) {
                    emptyTap()
                }
                // App list: a tap on the empty dark area (left of the names) opens the search line.
                if (mode == 0 && up && drawerOpen && abs(ev.rawX - downX) < slop && abs(dy) < slop &&
                    ev.rawX - IntArray(2).also { root.getLocationOnScreen(it) }[0] < listColumnStart && !touchInside(dock, ev)) {
                    input.requestFocus()
                    getSystemService(InputMethodManager::class.java).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
                }
                when (mode) {
                    1 -> { if (up && (dy > h * 0.15f || vy > 1200)) openDrawer(true) else { drawerOpen = true; closeDrawer(true) }; return true }
                    2 -> { if (up && (-dy > h * 0.15f || vy < -1200)) closeDrawer(true) else openDrawer(true); return true }
                    -1 -> { if (up && (-dy > dp(60) || vy < -1000)) openGlobalSearch(); return true }
                    4 -> { if (up && (dy > dp(40) || vy > 1000)) openShade(downX); return true }
                    3 -> {
                        val dx = ev.rawX - downX
                        val go = up && (abs(dx) > root.width * 0.18f || abs(vx) > 1000)
                        flipHomePage(if (go) homePage + (if (dx < 0) 1 else -1) else homePage, dx)
                        return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    // Three quick taps on empty space → One UI phone-wide search (no icon, no gesture clash).
    private val tapTimes = LongArray(3)
    private var tapCount = 0

    private fun emptyTap() {
        if (reorderMode) { stopReorder(); return }
        val now = System.currentTimeMillis()
        if (tapCount > 0 && now - tapTimes[(tapCount - 1) % 3] > 350) tapCount = 0
        tapTimes[tapCount % 3] = now
        tapCount++
        if (tapCount >= 3 && now - tapTimes[(tapCount - 3) % 3] < 900) {
            tapCount = 0
            openGlobalSearch()
        }
    }

    private fun touchInside(v: View, ev: MotionEvent) = touchInsideRaw(v, ev.rawX, ev.rawY)

    private fun touchInsideRaw(v: View, x: Float, y: Float): Boolean {
        if (v.visibility != View.VISIBLE) return false
        val r = Rect(); if (!v.getGlobalVisibleRect(r)) return false
        return r.contains(x.toInt(), y.toInt())
    }

    // ── actions ───────────────────────────────────────────────

    private fun launch(app: AppEntry, from: View?) {
        val la = getSystemService(android.content.pm.LauncherApps::class.java)
        val bounds = from?.let { v -> Rect().also { v.getGlobalVisibleRect(it) } }
        val opts = from?.let { ActivityOptions.makeScaleUpAnimation(it, 0, 0, it.width, it.height).toBundle() }
        launchedFromDrawer = drawerOpen || overlay != null
        runCatching { la.startMainActivity(app.component, app.user, bounds, opts) }
            .onFailure { Toast.makeText(this, "열 수 없어요: ${app.label}", Toast.LENGTH_SHORT).show() }
    }

    /** One UI's own search over the whole phone (same as Slate Code's mouse). */
    private fun openGlobalSearch() {
        root.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        val attempts = listOf(
            Intent(Intent.ACTION_SEARCH).setComponent(
                ComponentName("com.sec.android.app.launcher", "com.sec.android.app.launcher.search.SearchActivity")),
            Intent(SearchManager.INTENT_ACTION_GLOBAL_SEARCH),
            Intent(Intent.ACTION_WEB_SEARCH),
        )
        for (i in attempts) {
            if (runCatching { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
        }
        Toast.makeText(this, "폰 전체 검색을 열 수 없어요", Toast.LENGTH_SHORT).show()
    }

    private fun appInfo(app: AppEntry) {
        runCatching {
            getSystemService(android.content.pm.LauncherApps::class.java)
                .startAppDetailsActivity(app.component, app.user, null, null)
        }
    }

    private fun uninstall(app: AppEntry) {
        runCatching {
            startActivity(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", app.component.packageName, null))
                .putExtra(Intent.EXTRA_USER, app.user)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun moveFavorite(key: String, delta: Int) {
        val f = prefs.favorites.toMutableList()
        val i = f.indexOf(key); if (i < 0) return
        val j = (i + delta).coerceIn(0, f.size - 1)
        if (i == j) return
        f.removeAt(i); f.add(j, key)
        prefs.favorites = f
        renderHome()
    }

    private fun toggleFavorite(app: AppEntry) {
        val f = prefs.favorites.toMutableList()
        if (app.key in f) f.remove(app.key) else f.add(app.key)
        prefs.favorites = f
        renderHome()
        adapter.notifyDataSetChanged()
        Toast.makeText(this, if (app.key in f) "홈에 추가: ${app.label}" else "홈에서 제거: ${app.label}", Toast.LENGTH_SHORT).show()
    }

    /** Custom name for an app; an empty name goes back to the app's own name. */
    private fun renameApp(app: AppEntry) {
        prompt("이름 바꾸기 · ${app.systemLabel}", app.label, "비우면 원래 이름") { name ->
            val m = prefs.renames.toMutableMap()
            if (name.isBlank() || name == app.systemLabel) m.remove(app.key) else m[app.key] = name
            prefs.renames = m
            repo.reloadAsync()
        }
    }

    private fun hide(app: AppEntry) {
        prefs.hidden = prefs.hidden + app.key
        prefs.favorites = prefs.favorites - app.key
        renderHome(); renderDrawerList()
    }

    // ── folders ───────────────────────────────────────────────

    private fun addToFolder(app: AppEntry, id: String) {
        val all = prefs.folders.toMutableMap()
        val f = all[id] ?: return
        if (app.key !in f.apps) all[id] = f.copy(apps = f.apps + app.key)
        prefs.folders = all
        // An app moved into a folder leaves the home list.
        if (app.key in prefs.favorites) prefs.favorites = prefs.favorites - app.key
        renderHome()
        Toast.makeText(this, "${f.name}에 넣음: ${app.label}", Toast.LENGTH_SHORT).show()
    }

    private fun newFolderWith(app: AppEntry) {
        prompt("새 폴더", "", "폴더 이름") { name ->
            val id = System.currentTimeMillis().toString(36)
            val all = prefs.folders.toMutableMap()
            all[id] = Folder(id, name.ifBlank { "폴더" }, listOf(app.key))
            prefs.folders = all
            val fav = prefs.favorites.toMutableList()
            val at = fav.indexOf(app.key)
            if (at >= 0) fav[at] = "folder:$id" else fav.add("folder:$id")
            prefs.favorites = fav
            renderHome()
        }
    }

    private fun removeFromFolder(app: AppEntry, id: String) {
        val all = prefs.folders.toMutableMap()
        val f = all[id] ?: return
        all[id] = f.copy(apps = f.apps - app.key)
        prefs.folders = all
        renderHome()
    }

    /** Folder → its apps go back onto the home list where the folder was. */
    /** Folder gone; its apps stay in the app list (not put back on home). Asks once. */
    private fun confirmDeleteFolder(anchor: View, f: Folder) {
        showPanel(if (anchor.isAttachedToWindow) anchor else root, f.name, "삭제?", listOf(
            PanelRow("삭제 (앱은 그대로)", onClick = {
                closeOverlay()
                prefs.favorites = prefs.favorites - f.key
                prefs.folders = prefs.folders - f.id
                renderHome(); renderDrawerList()
                Toast.makeText(this, "폴더 삭제: ${f.name}", Toast.LENGTH_SHORT).show()
            }),
            PanelRow("취소", onClick = { closeOverlay() }),
        ), numbered = false)
    }

    private fun dissolveFolder(f: Folder) {
        val fav = prefs.favorites.toMutableList()
        val at = fav.indexOf(f.key)
        fav.remove(f.key)
        val apps = f.apps.filter { it !in fav }
        fav.addAll(if (at >= 0) at else fav.size, apps)
        prefs.favorites = fav
        prefs.folders = prefs.folders - f.id
        renderHome()
    }

    private fun renameFolder(f: Folder) {
        prompt("이름 바꾸기", f.name, "폴더 이름") { name ->
            val all = prefs.folders.toMutableMap()
            all[f.id] = f.copy(name = name.ifBlank { f.name })
            prefs.folders = all
            renderHome()
        }
    }

    private fun openFolder(anchor: View, id: String) {
        val f = prefs.folders[id] ?: return
        val hidden = prefs.hidden
        val apps = f.apps.mapNotNull { repo.byKey(it) }.filter { it.key !in hidden }
        val rows = apps.map { a ->
            PanelRow(a.label, unread = unreadOf(a.component.packageName) > 0,
                onClick = { closeOverlay(); launch(a, anchor) },
                onLong = { v -> appMenu(v, a, Where.FOLDER, folderId = id) })
        }.ifEmpty { listOf(PanelRow("비어 있음", dim = true, onClick = {})) }
        showPanel(anchor, f.name, "폴더", rows, numbered = false, width = dp(230))
    }

    // ── menus (Sharp dictionary style panels) ─────────────────

    private enum class Where { HOME, DRAWER, FOLDER }

    private class PanelRow(
        val label: String,
        val dim: Boolean = false,
        val onClick: () -> Unit,
        val onLong: ((View) -> Unit)? = null,
        /** App rows: null = plain text; true/false = live name (Matrix decode), true adds the unread cursor. */
        val unread: Boolean? = null,
    )

    private fun appMenu(anchor: View, app: AppEntry, where: Where, folderId: String? = null) {
        val isFav = app.key in prefs.favorites
        val rows = ArrayList<PanelRow>()
        fun add(label: String, action: () -> Unit) { rows += PanelRow(label, onClick = { closeOverlay(); action() }) }
        when (where) {
            Where.HOME -> {
                add("위로") { moveFavorite(app.key, -1) }
                add("아래로") { moveFavorite(app.key, 1) }
                add("순서 바꾸기") { startReorder(app.key) }
                add("폴더에 넣기") { folderPicker(anchor, app) }
                add("홈에서 제거") { toggleFavorite(app) }
            }
            Where.DRAWER -> {
                add(if (isFav) "홈에서 제거" else "홈에 추가") { toggleFavorite(app) }
                add("폴더에 넣기") { folderPicker(anchor, app) }
                add("숨기기") { hide(app) }
            }
            Where.FOLDER -> {
                add("폴더에서 빼기") { removeFromFolder(app, folderId!!) }
            }
        }
        add("이름 바꾸기") { renameApp(app) }
        add("앱 정보") { appInfo(app) }
        add("삭제") { uninstall(app) }
        showPanel(anchor, app.label, "메뉴", rows, numbered = true)
    }

    /**
     * Home: the folder can leave home and keep living in the app list under "/".
     * App list: the folder itself can be deleted. Either way no app is uninstalled.
     */
    private fun folderMenu(anchor: View, f: Folder, fromHome: Boolean) {
        val onHome = f.key in prefs.favorites
        val rows = ArrayList<PanelRow>()
        if (fromHome) {
            rows += PanelRow("위로", onClick = { closeOverlay(); moveFavorite(f.key, -1) })
            rows += PanelRow("아래로", onClick = { closeOverlay(); moveFavorite(f.key, 1) })
            rows += PanelRow("순서 바꾸기", onClick = { closeOverlay(); startReorder(f.key) })
        }
        rows += PanelRow("이름 바꾸기", onClick = { closeOverlay(); renameFolder(f) })
        rows += if (onHome) PanelRow("홈에서 제거", onClick = {
            closeOverlay(); prefs.favorites = prefs.favorites - f.key; renderHome(); renderDrawerList()
        }) else PanelRow("홈에 추가", onClick = {
            closeOverlay(); prefs.favorites = prefs.favorites + f.key; renderHome(); renderDrawerList()
        })
        if (fromHome) rows += PanelRow("폴더 풀기 (앱은 홈으로)", onClick = { closeOverlay(); dissolveFolder(f) })
        else rows += PanelRow("폴더 삭제", onClick = { closeOverlay(); confirmDeleteFolder(anchor, f) })
        showPanel(anchor, f.name, "메뉴", rows, numbered = true)
    }

    private fun folderPicker(anchor: View, app: AppEntry) {
        val rows = prefs.folders.values.map { f -> PanelRow(f.name, onClick = { closeOverlay(); addToFolder(app, f.id) }) } +
            PanelRow("새 폴더…", onClick = { closeOverlay(); newFolderWith(app) })
        // The anchor may be gone (re-rendered); fall back to the root.
        showPanel(if (anchor.isAttachedToWindow) anchor else root, app.label, "폴더", rows, numbered = true)
    }

    /**
     * A bordered panel with an inverted tab, placed to the LEFT of the pressed row so the
     * thumb never covers it. Rows invert when pressed.
     */
    private fun showPanel(anchor0: View, title: String, tabRight: String, rows: List<PanelRow>, numbered: Boolean, width: Int = dp(196)) {
        // Measure the anchor before closing the current panel (it may live inside it).
        val a = Rect()
        val anchor = if (anchor0.isAttachedToWindow && anchor0.getGlobalVisibleRect(a) && overlay?.let { isDescendant(anchor0, it) } != true) anchor0 else root
        if (anchor === anchor0 && anchor0.isAttachedToWindow) anchor0.getGlobalVisibleRect(a)
        closeOverlay()
        val o = FrameLayout(this).apply {
            isClickable = true
            setOnClickListener { closeOverlay() }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(skin.bg); setStroke(px1, skin.fg) }
            setPadding(px1, px1, px1, px1)
            isClickable = true
        }
        val tab = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(skin.fg)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        tab.addView(text(12f, skin.bg).apply {
            text = title; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setTypeface(font, Typeface.BOLD); setShadowLayer(0f, 0f, 0f, 0)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        tab.addView(text(12f, skin.bg).apply { text = tabRight; setTypeface(font, Typeface.BOLD); setShadowLayer(0f, 0f, 0f, 0) },
            LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        panel.addView(tab, LinearLayout.LayoutParams(-1, -2))

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        rows.forEachIndexed { i, pr ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), 0, dp(14), 0)
                background = invertingBackground()
                setOnClickListener { pr.onClick() }
                pr.onLong?.let { cb -> setOnLongClickListener { v -> performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); cb(v); true } }
            }
            if (numbered) row.addView(text(11f).apply {
                text = (i + 1).toString(); gravity = Gravity.CENTER
                isDuplicateParentStateEnabled = true
                setTextColor(invertingText())
                background = GradientDrawable().apply { setStroke(px1, skin.dim) }
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
            row.addView(text(15f, if (pr.dim) skin.dim else skin.fg).apply {
                text = pr.label; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                isDuplicateParentStateEnabled = true; setTextColor(invertingText(if (pr.dim) skin.dim else skin.fg))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            pr.unread?.let { u -> unreadName(row.getChildAt(row.childCount - 1) as TextView, u, dimOthers = true) }
            body.addView(row, LinearLayout.LayoutParams(-1, dp(44 * textScale)))
        }
        val maxBody = (root.height - sysTop - sysBottom) * 0.6f
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(body) }
        body.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, min(body.measuredHeight, maxBody.toInt())))

        panel.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
        val mh = panel.measuredHeight
        val r = Rect().also { root.getGlobalVisibleRect(it) }
        val textLeft = a.left + (if (anchor is TextView) anchor.paddingStart else 0) - r.left
        var x = textLeft - width - dp(10)
        if (anchor === root) x = root.width - width - edge
        if (x < dp(12)) x = dp(12)
        var y = if (anchor === root) root.height - sysBottom - mh - dp(24) else a.centerY() - r.top - mh / 2
        y = y.coerceIn(sysTop + dp(8), max(sysTop + dp(8), root.height - sysBottom - mh - dp(8)))
        o.addView(panel, FrameLayout.LayoutParams(width, -2).apply { leftMargin = x; topMargin = y })
        overlay = o
        if (anchor !== root) menuAnchor = anchor.also { it.isActivated = true }
        root.addView(o, FrameLayout.LayoutParams(-1, -1))
    }

    private fun isDescendant(v: View, parent: View): Boolean {
        var p = v.parent
        while (p != null) { if (p === parent) return true; p = p.parent }
        return false
    }

    /** Text input panel at the bottom right, riding on top of the keyboard. */
    private fun prompt(title: String, initial: String, hintText: String, onOk: (String) -> Unit) {
        closeOverlay()
        val o = FrameLayout(this).apply { isClickable = true; setOnClickListener { closeOverlay() } }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(skin.bg); setStroke(px1, skin.fg) }
            setPadding(px1, px1, px1, px1)
            isClickable = true
        }
        panel.addView(tag(title, 12f).apply { setPadding(dp(8), dp(4), dp(8), dp(4)) }, LinearLayout.LayoutParams(-1, -2))
        val et = editText(hintText).apply {
            setText(initial); setSelection(initial.length)
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        panel.addView(et, LinearLayout.LayoutParams(-1, -2))
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        fun btn(label: String, action: () -> Unit) = buttons.addView(text(15f).apply {
            text = label; gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            background = invertingBackground(); setTextColor(invertingText())
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-2, dp(44)))
        val ok = { val v = et.text.toString().trim(); hideKeyboard(); closeOverlay(); onOk(v) }
        btn("취소") { hideKeyboard(); closeOverlay() }
        btn("확인") { ok() }
        et.setOnEditorActionListener { _, _, _ -> ok(); true }
        panel.addView(buttons, LinearLayout.LayoutParams(-1, -2))
        o.addView(panel, FrameLayout.LayoutParams(if (isInner) rootW / 2 - edge else -1, -2, Gravity.BOTTOM or Gravity.END).apply {
            marginStart = dp(24); marginEnd = edge
            bottomMargin = max(sysBottom, imeBottom) + dp(24)
        })
        overlay = o
        overlayPanel = panel
        root.addView(o, FrameLayout.LayoutParams(-1, -1))
        et.requestFocus()
        et.post { getSystemService(InputMethodManager::class.java).showSoftInput(et, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun closeOverlay() {
        overlay?.let { root.removeView(it) }
        overlay = null
        overlayPanel = null
        settingsOpen = false
        menuAnchor?.isActivated = false
        menuAnchor = null
    }

    // ── settings ──────────────────────────────────────────────

    private var settingsOpen = false
    private var showingHidden = false

    private fun openSettings() {
        closeOverlay()
        showingHidden = false
        val o = FrameLayout(this).apply { setBackgroundColor(skin.bg); isClickable = true }
        if (prefs.texture && !skin.crt) o.addView(textureView(), FrameLayout.LayoutParams(-1, -1))
        overlay = o
        settingsOpen = true
        root.addView(o, FrameLayout.LayoutParams(-1, -1))
        renderSettings()
    }

    private fun renderSettings() {
        val o = overlay ?: return
        while (o.childCount > (if (prefs.texture && !skin.crt) 1 else 0)) o.removeViewAt(o.childCount - 1)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tag(if (showingHidden) "숨긴 앱" else "설정", 13f).apply { setPadding(dp(10), dp(2), dp(10), dp(2)) },
            LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END; bottomMargin = dp(10) })

        fun group(label: String) {
            col.addView(text(11f, skin.dim).apply { text = label; setPadding(dp(6), dp(12), 0, dp(4)) })
        }
        fun row(label: String, value: String, onClick: () -> Unit) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), 0, dp(6), 0)
                background = invertingBackground()
                setOnClickListener { onClick() }
            }
            r.addView(text(16f).apply { text = label; isDuplicateParentStateEnabled = true; setTextColor(invertingText()); maxLines = 1 },
                LinearLayout.LayoutParams(0, -2, 1f))
            if (value.isNotEmpty()) r.addView(text(14f, skin.dim).apply {
                text = "▸ $value"; isDuplicateParentStateEnabled = true; setTextColor(invertingText(skin.dim))
            })
            col.addView(r, LinearLayout.LayoutParams(-1, dp(44)))
            col.addView(View(this).apply { setBackgroundColor(withAlpha(skin.dim, 0x99)) }, LinearLayout.LayoutParams(-1, px1))
        }

        if (showingHidden) {
            val hidden = prefs.hidden
            val apps = repo.apps.filter { it.key in hidden }
            if (apps.isEmpty()) row("숨긴 앱이 없어요", "") {}
            for (a in apps) row(a.label, "보이기") { prefs.hidden = prefs.hidden - a.key; renderDrawerList(); renderHome(); renderSettings() }
            row("◂ 뒤로", "") { showingHidden = false; renderSettings() }
        } else {
            group("화면")
            row("테마", skin.label) {
                val i = Skin.ALL.indexOfFirst { it.id == skin.id }
                prefs.skin = Skin.ALL[(i + 1) % Skin.ALL.size]
                rebuildKeepingSettings()
                if (prefs.wallpaperSync) applyWallpaper(quiet = true)
            }
            row("질감 (LCD 픽셀·주사선)", if (prefs.texture) "켬" else "끔") {
                prefs.texture = !prefs.texture
                rebuildKeepingSettings()
                if (prefs.wallpaperSync) applyWallpaper(quiet = true)
            }
            row("바탕·잠금화면 맞추기", if (prefs.wallpaperSync) "자동" else "적용") {
                prefs.wallpaperSync = true
                applyWallpaper(quiet = false)
                renderSettings()
            }
            row("글자 크기", Prefs.TEXT_LABELS[prefs.textSize.coerceIn(0, Prefs.TEXT_LABELS.size - 1)]) {
                prefs.textSize = (prefs.textSize + 1) % Prefs.TEXT_SCALES.size
                rebuildKeepingSettings()
            }
            row("상태바 덮기 (접근성)", if (BarService.active) "켬" else "끔") {
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
            if (BarService.active) row("덮는 곳", if (prefs.barAll) "모든 앱" else "홈만") {
                prefs.barAll = !prefs.barAll; renderSettings()
            } else row("LCD 상태줄 (상태바 숨김)", if (prefs.hideStatusBar) "켬" else "끔") {
                prefs.hideStatusBar = !prefs.hideStatusBar
                rebuildKeepingSettings()
            }
            group("홈")
            row("접은 화면 한 페이지", prefs.coverCount.toString()) {
                prefs.coverCount = if (prefs.coverCount >= 16) 6 else prefs.coverCount + 1
                renderHome(); renderSettings()
            }
            row("펼친 화면 한 페이지", prefs.innerCount.toString()) {
                prefs.innerCount = if (prefs.innerCount >= 28) 8 else prefs.innerCount + 2
                renderHome(); renderSettings()
            }
            row("숨긴 앱", "${prefs.hidden.size}개") { showingHidden = true; renderSettings() }
            row("알림 표시 방식", arrayOf("반전 블록", "초밝게", "▸ 화살표", "굵게·발광", "커서 ▌")[prefs.unreadStyle.coerceIn(0, 4)]) {
                prefs.unreadStyle = (prefs.unreadStyle + 1) % 5
                renderHome(); adapter.notifyDataSetChanged(); renderSettings()
            }
            row("앱 알림 표시", if (NotifyService.granted(this)) "켬" else "권한 필요") {
                runCatching { startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) }
            }
            group("위젯 (왼쪽 위)")
            row("위젯 표시", if (prefs.widgetOn) "켬" else "끔") {
                prefs.widgetOn = !prefs.widgetOn; refreshAgenda(); renderSettings()
            }
            row("캘린더", if (prefs.calendarOn) "켬" else "끔") {
                if (prefs.calendarOn) { prefs.calendarOn = false; refreshAgenda(); renderSettings() }
                else if (AgendaSource.hasCalendar(this)) { prefs.calendarOn = true; refreshAgenda(); renderSettings() }
                else requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), REQ_CALENDAR)
            }
            row("Todoist", if (prefs.todoistToken.isEmpty()) "연결" else "연결됨") {
                prompt("Todoist API 토큰", prefs.todoistToken, "설정 › 연동 › 개발자 › API 토큰") { t ->
                    prefs.todoistToken = t
                    refreshAgenda()
                    Toast.makeText(this, if (t.isEmpty()) "Todoist 연결 해제" else "Todoist 연결", Toast.LENGTH_SHORT).show()
                }
            }
            group("기본")
            row("기본 홈 앱으로 설정", "") { requestHomeRole() }
            row("One UI로 돌아가기", "") {
                Toast.makeText(this, "'One UI 홈'을 선택하세요", Toast.LENGTH_LONG).show()
                runCatching { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
            }
            row("닫기", "") { closeOverlay() }
        }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = false
            addView(col)
        }
        o.addView(scroll, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            marginStart = if (isInner) (rootW * 0.5f).toInt() else dp(24)
            marginEnd = edge
            topMargin = sysTop + dp(8)
            bottomMargin = sysBottom + dp(24)
        })
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun rebuildKeepingSettings() {
        val wasHidden = showingHidden
        closeOverlay()
        buildUi()
        openSettings()
        showingHidden = wasHidden
        renderSettings()
    }

    private fun applyWallpaper(quiet: Boolean) {
        Surface.applyWallpaper(this, prefs.skin, font, prefs.texture) { err ->
            if (err != null) Toast.makeText(this, "배경화면 설정 실패: $err", Toast.LENGTH_LONG).show()
            else { prefs.wallpaperSig = "${prefs.skin.id}-${prefs.texture}-v1"; if (!quiet) Toast.makeText(this, "바탕·잠금화면을 ${prefs.skin.label}로 맞췄어요", Toast.LENGTH_SHORT).show() }
        }
    }

    /**
     * Tapping "Brick" in One UI or Slate Code (not as the home app yet) switches to Brick:
     * the same one-tap prompt as Slate Code's "켜기" entry.
     */
    private fun askHomeIfOpenedAsApp(i: Intent?): Boolean {
        if (i?.hasCategory(Intent.CATEGORY_LAUNCHER) != true || Build.VERSION.SDK_INT < 29) return false
        val rm = getSystemService(RoleManager::class.java)
        if (rm.isRoleHeld(RoleManager.ROLE_HOME)) return false
        requestHomeRole()
        return true
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_HOME)) {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    @Suppress("DEPRECATION")
    private fun requestHomeRole() {
        if (Build.VERSION.SDK_INT >= 29) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_HOME) && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                runCatching { startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), 1) }
                    .onSuccess { return }
            } else if (rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                Toast.makeText(this, "이미 기본 홈 앱이에요", Toast.LENGTH_SHORT).show(); return
            }
        }
        runCatching { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
    }

    // ── list adapter ──────────────────────────────────────────

    private sealed class Row {
        class Header(val ch: Char) : Row()
        class App(val app: AppEntry) : Row()
        class Dir(val folder: Folder) : Row()
    }

    private inner class AppAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<Row> = emptyList()

        @SuppressLint("NotifyDataSetChanged")
        fun submit(r: List<Row>) { rows = r; notifyDataSetChanged() }

        fun firstApp(): AppEntry? = rows.firstNotNullOfOrNull { (it as? Row.App)?.app }

        fun headers(): List<Pair<Char, Int>> =
            rows.mapIndexedNotNull { i, r -> (r as? Row.Header)?.let { it.ch to i } }

        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Header) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val v: View = if (viewType == 0) {
                LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), dp(14), 0, dp(4))
                    addView(text(12f, skin.dim), LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
                    addView(View(this@MainActivity).apply { setBackgroundColor(withAlpha(skin.dim, 0xAA)) },
                        LinearLayout.LayoutParams(0, px1, 1f))
                    layoutParams = RecyclerView.LayoutParams(-1, -2)
                }
            } else {
                text(17f).apply {
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(6), 0, dp(6), 0)
                    background = invertingBackground()
                    setTextColor(invertingText())
                    layoutParams = RecyclerView.LayoutParams(-1, dp(44 * textScale))
                }
            }
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val r = rows[position]) {
                is Row.Header -> ((holder.itemView as LinearLayout).getChildAt(0) as TextView).text = r.ch.toString()
                is Row.Dir -> (holder.itemView as TextView).apply {
                    Glitch.stop(this)
                    text = "${r.folder.name}/"
                    setOnClickListener { openFolder(this, r.folder.id) }
                    setOnLongClickListener {
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        folderMenu(this, r.folder, fromHome = false); true
                    }
                }
                is Row.App -> (holder.itemView as TextView).apply {
                    val fav = r.app.key in prefs.favorites
                    Glitch.stop(this)
                    text = r.app.label + (if (r.app.isWork) " ·w" else "") + (if (fav) " ·" else "")
                    unreadName(this, unreadOf(r.app.component.packageName) > 0, dimOthers = false)
                    setOnClickListener { launch(r.app, this) }
                    setOnLongClickListener {
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        appMenu(this, r.app, Where.DRAWER); true
                    }
                }
            }
        }
    }

    private companion object {
        const val REQ_CALENDAR = 21
        /** Hold time on empty home before settings open (system long-press is ~0.4s). */
        const val SETTINGS_HOLD_MS = 1000L
        const val SEARCH_KEY = "brick:search"
    }
}
