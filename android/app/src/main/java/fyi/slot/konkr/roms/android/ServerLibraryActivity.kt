package fyi.slot.konkr.roms.android

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import fyi.slot.konkr.MainActivity
import fyi.slot.konkr.SlotKeys
import fyi.slot.konkr.SlotLog as Log
import fyi.slot.konkr.SlotModalDialog
import fyi.slot.konkr.SlotTransitions
import fyi.slot.konkr.SlotUi
import fyi.slot.konkr.roms.GetDecision
import fyi.slot.konkr.roms.LibMenuActions
import fyi.slot.konkr.roms.LibMenuState
import fyi.slot.konkr.roms.IgnoreRules
import fyi.slot.konkr.roms.LibRow
import fyi.slot.konkr.roms.LibSystem
import fyi.slot.konkr.roms.RomClass
import fyi.slot.konkr.roms.RomIndexData
import fyi.slot.konkr.roms.RomLiveText
import fyi.slot.konkr.roms.RomLocalFile
import fyi.slot.konkr.roms.RomGathered
import fyi.slot.konkr.roms.RomMarker
import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.roms.RomOp
import fyi.slot.konkr.roms.RomPlan
import fyi.slot.konkr.roms.RomPlanInput
import fyi.slot.konkr.roms.RomRun
import fyi.slot.konkr.roms.RomRunState
import fyi.slot.konkr.roms.RomServerIndexCache
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomSyncStore
import fyi.slot.konkr.roms.RomTime
import fyi.slot.konkr.roms.RomUiText
import fyi.slot.konkr.roms.ServerLibraryLayout
import fyi.slot.konkr.roms.ServerLibraryModel
import fyi.slot.konkr.roms.ServerLibraryPages
import fyi.slot.konkr.roms.romKey
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavFetched
import fyi.slot.konkr.saves.cloud.DavIndexQuery
import fyi.slot.konkr.saves.cloud.DavOk
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import fyi.slot.konkr.ui.SlotNotice
import fyi.slot.konkr.ui.SlotNoticeBanner
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPageHost

/**
 * Library > ROM Sync > Server Library (action 62, 40-app.md 4): systems on the left, the units of the picked system on
 * the right, live search, multi-select, Get / Fetch Missing / Sync This System, and a progress strip. A square panel
 * gets one list and a START menu instead ([ServerLibraryLayout], [buildCompactViews]). All decisions are in
 * [ServerLibraryModel]; this class draws, reads the controller (manual D-pad selection like AppsActivity, because list
 * focus swallows the KONKR pad) and wires the planner, the queue and the transfer service together.
 *
 * Started by name from MainActivity (WP-12). CI-unverified: not compiled or run locally.
 * Credentials are never logged; the server is reached through [RomRuntime.api].
 */
class ServerLibraryActivity : Activity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        SlotUi.panelDensityOverride(newBase)?.let(::applyOverrideConfiguration)
    }

    private companion object {
        const val TAG = "SlotServerLibrary"
        const val PANE_SYSTEMS = 0
        const val PANE_UNITS = 1
        const val PANE_BUTTONS = 2
        const val REQUEST_CHECK_EVERY = 30
    }

    private class Btn(val label: () -> String, val enabled: () -> Boolean, val visible: () -> Boolean, val view: TextView, val run: () -> Unit)

    private val loader = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-server-library").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var device: ServerLibraryDevice
    private lateinit var store: RomSyncStore
    private var serverKey = ""

    // data (UI thread reads; the loader thread posts changes)
    private var index: RomIndexData? = null
    private var rows: List<LibRow> = emptyList()
    private var shown: List<LibRow> = emptyList()
    private var systems: List<LibSystem> = emptyList()
    /** Systems with files on this device (listed even when the server has none of them yet). */
    private var deviceSystems: List<String> = emptyList()
    private var selectedSystem: String? = null
    private var query = ""
    private var showHidden = false
    private val selected = LinkedHashSet<String>()
    private var freeBytes = -1L
    private var headerNote: String? = null
    private var checking = false
    /** The last refresh got a list, and when that list was fetched: Sync plans with a new one only. */
    private var listRefreshed = false
    @Volatile private var listFetched: String? = null
    /** What the last refresh had to say; it stays while the same list is shown (loader thread). */
    private var listNote: String? = null
    private var generation = 0

    // cursor
    private var pane = PANE_UNITS
    private var systemCursor = 0
    private var rowCursor = 0
    private var buttonCursor = 0

    // views
    private lateinit var headerStatus: TextView
    private lateinit var search: EditText
    private lateinit var systemList: ListView
    private lateinit var rowList: ListView
    private lateinit var footerText: TextView
    private lateinit var noteText: TextView
    private lateinit var stripText: TextView
    private lateinit var stripRow: LinearLayout
    private lateinit var buttonRow: LinearLayout
    private lateinit var systemAdapter: BaseAdapter
    private lateinit var rowAdapter: BaseAdapter
    private val buttons = ArrayList<Btn>()

    // compact (square) screens only; decided once in onCreate
    private var compact = false
    private lateinit var systemBar: TextView
    private var host: SlotPageHost? = null
    /** The system and query the shown rows were filtered with. */
    private var shownFor: Pair<String?, String>? = null

    // transfer strip
    private var lastDone = 0L
    private var lastDoneAt = 0L
    private var lastPath: String? = null
    private var speed = 0L
    private var wasActive = false
    private var ticks = 0
    private val poll = object : Runnable {
        override fun run() {
            tick()
            ui.postDelayed(this, 1000L)
        }
    }

    private fun dp(v: Int) = SlotUi.dp(this, v)
    private fun alive() = !isFinishing && !isDestroyed
    private fun toast(text: String) = ui.post { if (alive()) SlotNotice.show(text) }

    private fun text(label: String, sp: Float, color: Int = SlotUi.ink): TextView = SlotUi.label(this, label, sp, color, upper = false)

    private fun plate(fill: Int, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(4).toFloat()
        if (stroke != null) setStroke(dp(2), stroke)
    }

    // --- prefs the ROM Sync page (WP-12) owns; hooks win, the defaults read the `slot-roms` file ------------------------

    private fun romPrefs() = getSharedPreferences(RomRuntime.PREFS_FILE, Context.MODE_PRIVATE)

    private fun modeOf(system: String): RomMode {
        ServerLibraryHooks.modeOf?.let { return it(system) }
        return RomRuntime.core(applicationContext).prefs.mode(system)
    }

    private fun deviceRules(): String = ServerLibraryHooks.deviceRules?.invoke() ?: (romPrefs().getString("device_rules", "") ?: "")

    private fun setDeviceRules(text: String) {
        val hook = ServerLibraryHooks.setDeviceRules
        if (hook != null) hook(text) else romPrefs().edit().putString("device_rules", text).apply()
    }

    private fun answeredSystems(): Set<String> =
        ServerLibraryHooks.pushAnswered?.invoke() ?: (romPrefs().getStringSet("push_answered", emptySet()) ?: emptySet())

    private fun setAnswered(all: Set<String>) {
        val hook = ServerLibraryHooks.setPushAnswered
        if (hook != null) hook(all) else romPrefs().edit().putStringSet("push_answered", HashSet(all)).apply()
    }

    // --- lifecycle ----------------------------------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        device = ServerLibraryDevice(applicationContext)
        store = RomSyncStore(RomRuntime.stateDir(applicationContext))
        compact = isCompactPanel()
        if (compact) buildCompactViews() else buildViews()
        SlotNoticeBanner.attach(this)
        loadAll(true)
    }

    override fun onResume() {
        super.onResume()
        val keepOn = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (MainActivity.keepScreenOn) window.addFlags(keepOn) else window.clearFlags(keepOn)
        ui.removeCallbacks(poll)
        ui.post(poll)
    }

    override fun onPause() {
        ui.removeCallbacks(poll)
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        loader.shutdownNow()
        SlotNotice.clear(RomUiText.PLANNING_TOPIC)
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        SlotTransitions.close(this)
    }

    // --- views --------------------------------------------------------------------------------------------------------

    private fun buildViews() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SlotUi.menuBackground)
            setPadding(SlotUi.menuPixel(this@ServerLibraryActivity, 32), SlotUi.menuPixel(this@ServerLibraryActivity, 24),
                SlotUi.menuPixel(this@ServerLibraryActivity, 32), dp(4))
            isFocusableInTouchMode = true
        }
        setContentView(root)

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(SlotUi.label(this, "SERVER LIBRARY", 16f), LinearLayout.LayoutParams(-2, -2))
        headerStatus = text("", 11f, SlotUi.muted).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        header.addView(headerStatus, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(10) })
        root.addView(header)

        search = newSearch()
        root.addView(search, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(4) })

        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        systemAdapter = SystemAdapter()
        systemList = newList(systemAdapter) { pos -> pane = PANE_SYSTEMS; chooseSystem(pos) }
        rowAdapter = RowAdapter()
        rowList = newList(rowAdapter) { pos -> pane = PANE_UNITS; rowCursor = pos; toggleRow(pos) }
        body.addView(systemList, LinearLayout.LayoutParams(0, -1, 2f))
        body.addView(rowList, LinearLayout.LayoutParams(0, -1, 5f).apply { leftMargin = dp(8) })
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        footerText = text("", 12f)
        root.addView(footerText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        noteText = text("", 11f, SlotUi.muted).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        root.addView(noteText, LinearLayout.LayoutParams(-1, -2))

        stripText = text("", 11f, SlotUi.accent).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        stripRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        stripRow.addView(stripText, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(stripRow, LinearLayout.LayoutParams(-1, -2))
        addStripButtons()

        buttonRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        root.addView(buttonRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        addFooterButtons()

        val legend = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for ((k, a) in listOf("A" to "SELECT", "X" to "ALL", "Y" to "SEARCH", "B" to "BACK")) {
            legend.addView(SlotUi.hint(this, SlotKeys.cap(k), a), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10); rightMargin = dp(10) })
        }
        root.addView(legend, LinearLayout.LayoutParams(-1, dp(30)))
        refreshAll()
        root.requestFocus()
    }

    private fun isCompactPanel(): Boolean {
        val bounds = runCatching { getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds }.getOrNull()
        val metrics = resources.displayMetrics
        return ServerLibraryLayout.compact(bounds?.width() ?: metrics.widthPixels, bounds?.height() ?: metrics.heightPixels)
    }

    /** One list at full width; the buttons of [buildViews] are rows of the START menu here. */
    private fun buildCompactViews() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SlotUi.menuBackground)
            setPadding(SlotUi.menuPixel(this@ServerLibraryActivity, 16), SlotUi.menuPixel(this@ServerLibraryActivity, 16),
                SlotUi.menuPixel(this@ServerLibraryActivity, 16), dp(4))
            isFocusableInTouchMode = true
        }
        setContentView(root)

        root.addView(SlotUi.label(this, "SERVER LIBRARY", 16f))
        headerStatus = text("", 11f, SlotUi.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        root.addView(headerStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })

        systemBar = text("", 14f).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = plate(SlotUi.surface)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setOnClickListener { openSystems() }
        }
        root.addView(systemBar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(4) })

        search = newSearch()
        search.visibility = View.GONE
        root.addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        rowAdapter = RowAdapter()
        rowList = newList(rowAdapter) { pos -> rowCursor = pos; toggleRow(pos) }
        root.addView(rowList, LinearLayout.LayoutParams(-1, 0, 1f))

        footerText = text("", 12f).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { openMenu() }
        }
        root.addView(footerText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        stripText = text("", 11f, SlotUi.accent).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        root.addView(stripText, LinearLayout.LayoutParams(-1, -2))

        val legend = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for ((k, a) in listOf("A" to "SELECT", "START" to "MENU", "B" to "BACK")) {
            legend.addView(SlotUi.hint(this, SlotKeys.cap(k), a), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10); rightMargin = dp(10) })
        }
        root.addView(legend, LinearLayout.LayoutParams(-1, dp(30)))
        refreshAll()
        root.requestFocus()
    }

    private fun newSearch(): EditText = EditText(this).apply {
        hint = "Search (Y)"
        setHintTextColor(SlotUi.muted)
        setTextColor(SlotUi.ink)
        typeface = SlotUi.font(this@ServerLibraryActivity)
        textSize = 13f
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        background = plate(SlotUi.surface)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString() ?: ""
                rowCursor = 0
                applyFilter()
            }
        })
        setOnEditorActionListener { _, _, _ -> leaveSearch(); true }
    }

    private fun newList(adapter: BaseAdapter, onTap: (Int) -> Unit): ListView = ListView(this).apply {
        this.adapter = adapter
        divider = null
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        itemsCanFocus = false
        isFocusable = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        setOnItemClickListener { _, _, pos, _ -> onTap(pos) }
    }

    private fun button(label: () -> String, enabled: () -> Boolean, visible: () -> Boolean, parent: LinearLayout, run: () -> Unit) {
        val v = text(label(), 12f).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            isClickable = true
        }
        val b = Btn(label, enabled, visible, v, run)
        v.setOnClickListener { if (b.enabled()) { pane = PANE_BUTTONS; b.run() } }
        buttons.add(b)
        parent.addView(v, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
    }

    private fun addStripButtons() {
        button({ if (RomRuntime.userPaused) "Resume" else "Pause" }, { true }, { stripActive() }, stripRow) { togglePause() }
        button({ "Cancel" }, { true }, { stripActive() }, stripRow) { cancelFile() }
        button({ "Cancel All" }, { true }, { stripActive() }, stripRow) { cancelEverything() }
    }

    private fun togglePause() {
        RomTransferService.send(applicationContext, if (RomRuntime.userPaused) RomTransferService.ACTION_RESUME else RomTransferService.ACTION_PAUSE)
        refreshButtons()
    }

    private fun cancelFile() {
        val ctx = applicationContext
        if (RomRuntime.cancelCurrent(ctx)) {
            toast(RomUiText.cancelledFile())
        } else {
            // Nothing is transferring right now (no engine): drop the file the strip names from the queue instead.
            val path = RomRuntime.live.get().path
            val q = RomRuntime.queue(ctx)
            val waiting = q.snapshot().firstOrNull { it.path == path && it.state != fyi.slot.konkr.roms.RomQState.DONE && it.state != fyi.slot.konkr.roms.RomQState.FAILED }
            if (waiting != null && RomRuntime.cancelItem(ctx, waiting.id)) {
                toast(RomUiText.removedFromQueue(waiting.path.substringAfterLast('/')))
            } else {
                toast(RomUiText.nothingTransferring())
            }
        }
        refreshButtons()
    }

    private fun cancelEverything() {
        RomRuntime.cancelAll(applicationContext)
        toast(RomUiText.queueCleared())
        refreshButtons()
    }

    private fun buttonStates() = ServerLibraryModel.buttons(selected.size, selectedSystem, selectedSystem?.let { modeOf(it) })

    private fun addFooterButtons() {
        button({ "Get" }, { buttonStates().get }, { true }, buttonRow) { onGet() }
        button({ "Ignore" }, { buttonStates().ignore }, { true }, buttonRow) { onIgnore() }
        button({ "Fetch Missing" }, { buttonStates().fetchMissing }, { true }, buttonRow) { onFetchMissing() }
        button({ "Sync This System" }, { buttonStates().sync }, { true }, buttonRow) { onSync() }
        button({ "Show Hidden: " + (if (showHidden) "ON" else "OFF") }, { true }, { true }, buttonRow) { toggleHidden() }
        button({ "Refresh" }, { !checking }, { true }, buttonRow) { loadAll(true) }
    }

    private fun toggleHidden() {
        showHidden = !showHidden
        refreshSystemsAndFilter()
    }

    private fun stripActive(): Boolean {
        val live = RomRuntime.live.get()
        return live.state != RomRunState.IDLE || RomRuntime.queue(applicationContext).pending() > 0
    }

    // --- adapters -----------------------------------------------------------------------------------------------------

    private inner class SystemAdapter : BaseAdapter() {
        override fun getCount() = systems.size + 1
        override fun getItem(position: Int): Any = position
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = (convertView as? TextView) ?: text("", 13f).apply { setPadding(dp(6), dp(5), dp(6), dp(5)); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            val total = systems.sumOf { it.count }
            v.text = if (position == 0) "All  ($total)" else systems[position - 1].let { it.name.uppercase(Locale.ROOT) + "  (" + it.count + ")" }
            val active = position == systemCursor
            v.background = plate(if (active) (if (pane == PANE_SYSTEMS) SlotUi.selected else SlotUi.surface) else Color.TRANSPARENT,
                if (active && pane == PANE_SYSTEMS) SlotUi.ink else null)
            return v
        }
    }

    private class RowTag(val check: TextView, val title: TextView, val marker: TextView)

    private inner class RowAdapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v: LinearLayout
            val tag: RowTag
            if (convertView is LinearLayout && convertView.tag is RowTag) {
                v = convertView
                tag = v.tag as RowTag
            } else {
                v = LinearLayout(this@ServerLibraryActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                }
                val check = text("", 13f)
                val title = text("", 13f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
                val marker = text("", 11f).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; maxLines = 1 }
                v.addView(check, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
                if (compact) {
                    marker.gravity = Gravity.START
                    val column = LinearLayout(this@ServerLibraryActivity).apply { orientation = LinearLayout.VERTICAL }
                    column.addView(title, LinearLayout.LayoutParams(-1, -2))
                    column.addView(marker, LinearLayout.LayoutParams(-1, -2))
                    v.addView(column, LinearLayout.LayoutParams(0, -2, 1f))
                } else {
                    v.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
                    v.addView(marker, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
                }
                tag = RowTag(check, title, marker)
                v.tag = tag
            }
            val r = shown[position]
            tag.check.text = if (r.id in selected) "[x]" else "[ ]"
            tag.title.text = r.line() + (r.detail?.let { "\n$it" } ?: "")
            tag.marker.text = r.marker.label ?: ""
            if (compact) tag.marker.visibility = if (r.marker.label == null) View.GONE else View.VISIBLE
            tag.marker.setTextColor(when (r.marker) {
                RomMarker.CONFLICT -> SlotUi.error
                RomMarker.UPDATE, RomMarker.PARTIAL, RomMarker.INCOMPLETE -> SlotUi.accent
                RomMarker.HIDDEN, RomMarker.REMOVED_HERE -> SlotUi.muted
                else -> SlotUi.ink
            })
            val active = position == rowCursor
            v.background = plate(if (active) (if (pane == PANE_UNITS) SlotUi.selected else SlotUi.surface) else Color.TRANSPARENT,
                if (active && pane == PANE_UNITS) SlotUi.ink else null)
            return v
        }
    }

    // --- state -> screen ----------------------------------------------------------------------------------------------

    private fun refreshAll() {
        if (compact) refreshSystemBar() else systemAdapter.notifyDataSetChanged()
        rowAdapter.notifyDataSetChanged()
        refreshFooter()
        refreshButtons()
        refreshHeader()
    }

    private fun refreshHeader() {
        headerStatus.text = when {
            checking -> "Checking this device..."
            else -> headerNote ?: ""
        }
    }

    private fun refreshFooter() {
        val t = ServerLibraryModel.totals(rows, selected)
        if (compact) {
            footerText.text = ServerLibraryLayout.footer(t, freeBytes)
            host?.update()
            return
        }
        footerText.text = ServerLibraryModel.footer(t, freeBytes)
        noteText.text = buttonStates().note ?: ""
    }

    private fun refreshButtons() {
        if (compact) {
            // the transfer line and an open menu; the list is left alone
            stripText.visibility = if (stripActive()) View.VISIBLE else View.GONE
            host?.update()
            return
        }
        val nav = navButtons()
        if (buttonCursor >= nav.size) buttonCursor = (nav.size - 1).coerceAtLeast(0)
        for (b in buttons) {
            val visible = b.visible()
            b.view.visibility = if (visible) View.VISIBLE else View.GONE
            b.view.text = b.label()
            val on = b.enabled()
            b.view.alpha = if (on) 1f else 0.4f
            val focused = pane == PANE_BUTTONS && nav.getOrNull(buttonCursor) === b
            b.view.background = plate(if (focused) SlotUi.selected else SlotUi.surface, if (focused) SlotUi.ink else null)
        }
        stripRow.visibility = if (stripActive()) View.VISIBLE else View.GONE
    }

    private fun navButtons(): List<Btn> = buttons.filter { it.visible() && it.enabled() }

    private fun refreshSystemsAndFilter() {
        systems = ServerLibraryModel.systems(ServerLibraryModel.visible(rows, showHidden), deviceSystems)
        if (selectedSystem != null && systems.none { it.name.equals(selectedSystem, ignoreCase = true) }) { selectedSystem = null; systemCursor = 0 }
        applyFilter()
        refreshAll()
    }

    /** Live search, off the UI thread; the newest request wins. */
    private fun applyFilter() {
        val gen = ++generation
        val all = rows
        val sys = selectedSystem
        val q = query
        val hidden = showHidden
        val names = systems.map { it.name }
        loader.execute {
            val vis = ServerLibraryModel.visible(all, hidden)
            val result = ServerLibraryModel.filter(vis, sys, q, names)
            ui.post {
                if (!alive() || gen != generation) return@post
                val keep = if (compact && shownFor == (sys to q)) shown.getOrNull(rowCursor)?.id else null
                shownFor = sys to q
                shown = result
                if (keep != null) result.indexOfFirst { it.id == keep }.let { if (it >= 0) rowCursor = it }
                rowCursor = rowCursor.coerceIn(0, (shown.size - 1).coerceAtLeast(0))
                rowAdapter.notifyDataSetChanged()
                refreshFooter()
                if (compact) refreshSystemBar()
            }
        }
    }

    // --- loading ------------------------------------------------------------------------------------------------------

    private fun displayTime(iso: String): String = try {
        SimpleDateFormat("MMM d HH:mm", Locale.getDefault()).format(Date(Instant.parse(iso).toEpochMilli()))
    } catch (e: Exception) {
        iso
    }

    /** Shows the cache at once, refreshes the listing when [refresh], then marks what is on the device. */
    private fun loadAll(refresh: Boolean, then: (() -> Unit)? = null) {
        checking = true
        ui.post { if (alive()) refreshAll() }
        loader.execute {
            try {
                ServerLibraryHooks.onOpened?.let { try { it(applicationContext) } catch (e: Exception) { Log.w(TAG, "request check failed: " + e.javaClass.simpleName) } }
                val prefs = RomRuntime.cloudPrefs(applicationContext)
                if (!RomRuntime.core(applicationContext).configured()) {
                    ui.post { if (alive()) { checking = false; headerNote = fyi.slot.konkr.roms.RomUiText.NOT_CONFIGURED; refreshAll() } }
                    return@execute
                }
                serverKey = prefs.url
                var cache: RomServerIndexCache? = store.loadServerIndex().value
                var note: String? = if (!refresh && cache?.fetched == listFetched) listNote else null
                val shownNote = note
                cache?.let { c -> val d = c.data(); ui.post { if (alive()) setIndex(d, shownNote) } }
                if (refresh) {
                    val api = RomRuntime.api(applicationContext)
                    val r = api?.index(DavIndexQuery(includeIgnored = true, units = true), cache?.etag)
                    val now = RomTime.iso(System.currentTimeMillis())
                    when {
                        r is DavOk<DavFetched> -> when (val v = r.value) {
                            is DavFetched.NotModified -> cache?.let { old ->
                                val fresh = RomServerIndexCache(old.etag, now, old.body)
                                store.saveServerIndex(fresh)
                                cache = fresh
                            }
                            is DavFetched.Changed -> try {
                                val fresh = RomServerIndexCache.fromBody(v.etag, now, String(v.bytes, Charsets.UTF_8))
                                store.saveServerIndex(fresh)
                                cache = fresh
                            } catch (e: Exception) {
                                note = "The server sent a list slot could not read."
                            }
                        }
                        r is DavFailure.Unauthorized -> note = "Sign-in failed. Check Library > Saves > Cloud Saves."
                        r is DavFailure.TooLarge -> note = "The server list is too big to load at once."
                        else -> note = null // offline: the cache note below
                    }
                    // this device's list on the PC comes along with the listing; never read and unreadable: not fresh
                    if (r is DavOk<DavFetched> && api != null && !RomRuntime.core(applicationContext).refreshPcRules(api).known) {
                        note = "This device's ignore list on the PC could not be read."
                    }
                    if (note == null && (r == null || r is DavFailure)) {
                        note = cache?.let { ServerLibraryModel.OFFLINE_PREFIX + displayTime(it.fetched) }
                            ?: "The server can't be reached and nothing is cached yet."
                    }
                    listNote = note
                }
                val finalCache = cache
                if (finalCache == null) {
                    ui.post { if (alive()) { checking = false; headerNote = note; refreshAll(); then?.invoke() } }
                    return@execute
                }
                val data = finalCache.data()
                device.setListing(data, refresh && note == null)
                ui.post {
                    if (!alive()) return@post
                    if (refresh) listRefreshed = note == null
                    listFetched = finalCache.fetched
                    setIndex(data, note)
                    refreshAll()
                }
                // what is on the device
                val sysAll = data.units.map { it.system.lowercase(Locale.ROOT) }.distinct()
                val readable = sysAll.filter { !device.unreadable(it) }
                // only the rows' markers come from this plan: it is never run
                val plan = RomSyncPlan.plan(makeInput(RomRun.SYNC, readable, data, device.gather(readable), -1L, readable.toSet(), emptyMap(), false, true))
                val newRows = ServerLibraryModel.rows(data, plan)
                val free = computeFree(newRows)
                val onDevice = try { device.deviceSystems() } catch (e: Exception) { emptyList() }
                ui.post {
                    if (!alive()) return@post
                    rows = newRows
                    deviceSystems = onDevice
                    checking = false
                    freeBytes = free
                    headerNote = note
                    refreshSystemsAndFilter()
                    then?.invoke()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Server Library load failed: " + e.javaClass.simpleName, e)
                ui.post { if (alive()) { checking = false; headerNote = "Something went wrong loading the library."; refreshAll(); then?.invoke() } }
            }
        }
    }

    private fun setIndex(data: RomIndexData, note: String?) {
        index = data
        rows = ServerLibraryModel.rows(data, null)
        headerNote = note
        refreshSystemsAndFilter()
    }

    private fun computeFree(from: List<LibRow>): Long {
        val sel = from.firstOrNull { it.id in selected }
        val path = sel?.unit?.primary
            ?: selectedSystem?.let { "$it/x" }
            ?: from.firstOrNull()?.let { it.system + "/x" }
            ?: return -1L
        return device.freeBytesFor(path)
    }

    private fun refreshFreeAsync() {
        val all = rows
        loader.execute {
            val f = computeFree(all)
            ui.post { if (alive()) { freeBytes = f; refreshFooter() } }
        }
    }

    private fun makeInput(
        run: RomRun, sysList: List<String>, idx: RomIndexData, got: RomGathered, free: Long,
        answered: Set<String>, modes: Map<String, RomMode>, withSheets: Boolean, listingOk: Boolean,
    ): RomPlanInput {
        val local = got.local
        val sheets = HashMap<String, String>()
        if (withSheets) {
            for (f in local) {
                val ext = f.path.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext == "m3u" || ext == "cue" || ext == "gdi") device.sheetText(f)?.let { sheets[f.path] = it }
            }
        }
        val state = store.loadIndex(serverKey).value
        val core = RomRuntime.core(applicationContext)
        return RomPlanInput(
            run = run, systems = sysList, index = idx, listingOk = listingOk, local = local, localSheets = sheets,
            rootStatus = got.rootStatus, siblings = got.siblings, deviceDirs = device.deviceDirs(),
            state = state, removedHere = store.loadRemoved().value, localOnly = store.loadLocalOnly().value,
            pushAnswered = answered, ignore = IgnoreRules.deviceLayered(idx.serverRules, deviceRules(), core.pcRulesText()), modes = modes,
            device = RomRuntime.cloudPrefs(applicationContext).deviceName, freeBytes = free, localHash = { core.planHash(it, state) },
            // the listing [idx] came from: a file synced after it is never "gone from the server" (FIX-KOTLIN C)
            listingFetched = listFetched ?: try { store.loadServerIndex().value?.fetched } catch (e: Exception) { null },
            // every plan of this screen that renames shows it and asks first (Get's CONFIRM, Sync)
            confirmConflicts = true,
        )
    }

    // --- cursor, selection, search ------------------------------------------------------------------------------------

    private fun chooseSystem(pos: Int) {
        systemCursor = pos.coerceIn(0, systems.size)
        selectedSystem = if (systemCursor == 0) null else systems[systemCursor - 1].name
        rowCursor = 0
        applyFilter()
        refreshAll()
        refreshFreeAsync()
    }

    private fun toggleRow(pos: Int) {
        val r = shown.getOrNull(pos) ?: return
        if (!selected.add(r.id)) selected.remove(r.id)
        rowAdapter.notifyDataSetChanged()
        refreshFooter()
        refreshButtons()
        refreshFreeAsync()
    }

    private fun selectAllShown() {
        val ids = shown.map { it.id }
        if (ids.isNotEmpty() && selected.containsAll(ids)) selected.removeAll(ids.toSet()) else selected.addAll(ids)
        rowAdapter.notifyDataSetChanged()
        refreshFooter()
        refreshButtons()
        refreshFreeAsync()
    }

    private fun openSearch() {
        if (compact) {
            search.visibility = View.VISIBLE
            search.post { focusSearch() } // it takes the focus once it is laid out
        } else focusSearch()
    }

    private fun focusSearch() {
        search.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun leaveSearch() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(search.windowToken, 0)
        search.clearFocus()
        window.decorView.requestFocus()
        pane = PANE_UNITS
        rowAdapter.notifyDataSetChanged()
        if (compact && query.isEmpty()) search.visibility = View.GONE
    }

    // --- compact screens ----------------------------------------------------------------------------------------------

    private fun refreshSystemBar() {
        val name = selectedSystem
        val count = if (name == null) systems.sumOf { it.count }
            else systems.firstOrNull { it.name.equals(name, ignoreCase = true) }?.count ?: 0
        systemBar.text = ServerLibraryLayout.systemBar(name, count)
    }

    private fun pageHost(): SlotPageHost = host ?: SlotPageHost(this).also { host = it }

    private fun systemsPage() = ServerLibraryPages.systems({ systems }, { selectedSystem }) { chooseSystem(it) }

    private fun openSystems() = pageHost().open(systemsPage())

    private fun menuState() = LibMenuState(
        selected = selected.size,
        system = selectedSystem,
        mode = selectedSystem?.let { modeOf(it) },
        shown = shown.size,
        allShownSelected = shown.isNotEmpty() && shown.all { it.id in selected },
        showHidden = showHidden,
        checking = checking,
        transfers = stripActive(),
        paused = RomRuntime.userPaused,
    )

    private fun openMenu() {
        pageHost().open(ServerLibraryPages.menu({ menuState() }, object : LibMenuActions {
            override fun get() = onGet()
            override fun ignore() = onIgnore()
            override fun fetchMissing() = onFetchMissing()
            override fun sync() = onSync()
            override fun chooseSystem(nav: PageNav) = nav.open(systemsPage())
            override fun selectAll() = selectAllShown()
            override fun search() = openSearch()
            override fun toggleHidden() = this@ServerLibraryActivity.toggleHidden()
            override fun refresh() = loadAll(true)
            override fun togglePause() = this@ServerLibraryActivity.togglePause()
            override fun cancelFile() = this@ServerLibraryActivity.cancelFile()
            override fun cancelAll() = this@ServerLibraryActivity.cancelEverything()
        }))
    }

    /** The keys that differ on a compact screen; false leaves [key] to the shared handling. */
    private fun compactKey(key: Int, event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        val first = down && event.repeatCount == 0
        when (key) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (down) {
                val next = rowCursor + if (key == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                if (next in shown.indices) {
                    rowCursor = next
                    rowAdapter.notifyDataSetChanged()
                    rowList.smoothScrollToPosition(rowCursor)
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_BUTTON_L1 -> if (first) stepSystem(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_BUTTON_R1 -> if (first) stepSystem(1)
            KeyEvent.KEYCODE_BUTTON_START -> if (first) openMenu()
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> if (first) {
                if (query.isEmpty()) finish() else {
                    search.setText("")
                    leaveSearch()
                }
            }
            else -> return false
        }
        return true
    }

    private fun stepSystem(delta: Int) = chooseSystem(ServerLibraryLayout.step(systems.map { it.name }, selectedSystem, delta))

    private fun move(key: Int) {
        when (pane) {
            PANE_SYSTEMS -> when (key) {
                KeyEvent.KEYCODE_DPAD_UP -> if (systemCursor > 0) { chooseSystem(systemCursor - 1); systemList.smoothScrollToPosition(systemCursor) }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (systemCursor < systems.size) { chooseSystem(systemCursor + 1); systemList.smoothScrollToPosition(systemCursor) }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { pane = PANE_UNITS; refreshAll() }
            }
            PANE_UNITS -> when (key) {
                KeyEvent.KEYCODE_DPAD_UP -> if (rowCursor > 0) { rowCursor--; rowAdapter.notifyDataSetChanged(); rowList.smoothScrollToPosition(rowCursor) }
                KeyEvent.KEYCODE_DPAD_DOWN ->
                    if (rowCursor < shown.size - 1) { rowCursor++; rowAdapter.notifyDataSetChanged(); rowList.smoothScrollToPosition(rowCursor) }
                    else if (navButtons().isNotEmpty()) { pane = PANE_BUTTONS; refreshAll() }
                KeyEvent.KEYCODE_DPAD_LEFT -> { pane = PANE_SYSTEMS; refreshAll() }
            }
            else -> {
                val n = navButtons().size
                when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (buttonCursor > 0) buttonCursor--
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (buttonCursor < n - 1) buttonCursor++
                    KeyEvent.KEYCODE_DPAD_UP -> pane = PANE_UNITS
                }
                refreshAll()
            }
        }
    }

    private fun activate() {
        when (pane) {
            PANE_SYSTEMS -> { pane = PANE_UNITS; refreshAll() }
            PANE_UNITS -> toggleRow(rowCursor)
            else -> navButtons().getOrNull(buttonCursor)?.run?.invoke()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (search.hasFocus()) {
            val code = event.keyCode
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.action == KeyEvent.ACTION_DOWN) leaveSearch()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        val mapped = SlotKeys.menuCode(event)
        if (mapped == SlotKeys.NONE) return true
        val down = event.action == KeyEvent.ACTION_DOWN
        if (compact && compactKey(mapped, event)) return true
        when (mapped) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down) move(mapped)
                return true
            }
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (down && event.repeatCount == 0) activate()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> {
                if (down && event.repeatCount == 0) finish()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_X -> {
                if (down && event.repeatCount == 0) selectAllShown()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_Y -> {
                if (down && event.repeatCount == 0) openSearch()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // --- Get / Fetch Missing / Sync -----------------------------------------------------------------------------------

    private fun confirm(title: String, message: String, positive: String, canDo: Boolean, cancelFirst: Boolean, onYes: () -> Unit) {
        val d = SlotModalDialog(this, title, message, messageLines = if (compact) 60 else 14, scrollButtons = true)
        fun yes() {
            val b = d.addButton(positive) { d.dismiss(); onYes() }
            if (!canDo) { b.isEnabled = false; b.isFocusable = false; b.alpha = 0.4f }
        }
        if (cancelFirst || !canDo) {
            d.addButton(if (canDo) "Cancel" else "Close") { d.dismiss() }
            yes()
        } else {
            yes()
            d.addButton("Cancel") { d.dismiss() }
        }
        d.show()
    }

    /** Asks before downloading on mobile data when Wi-Fi-only is on (40-app.md 3 item 4). */
    private fun meteredGate(then: () -> Unit) {
        val ctx = applicationContext
        if (RomRuntime.wifiOnly(ctx) && !RomRuntime.onUnmetered(ctx)) {
            confirm("MOBILE DATA", "You're on mobile data; download anyway?", "Download", true, true) { then() }
        } else then()
    }

    private fun onGet() {
        if (selected.isEmpty()) return
        prepareGet(HashSet(selected), false, "GET")
    }

    /**
     * Ignore (test4): one exact device rule per server path of every selected game (all discs and sheets of a
     * multi-file game), after a confirmation. The games stop syncing on this device and show as HIDDEN.
     */
    private fun onIgnore() {
        if (selected.isEmpty()) return
        val sel = HashSet(selected)
        val all = rows
        val add = ServerLibraryModel.ignoreRules(all, sel, deviceRules())
        if (add.isEmpty()) { toast(RomUiText.alreadyIgnored()); return }
        val games = all.count { it.id in sel }
        val msg = "$games game(s), ${add.size} rule(s):\n" + add.take(10).joinToString("\n") +
            (if (add.size > 10) "\n... and ${add.size - 10} more" else "") +
            "\n\nThey stop syncing on this device and are hidden here (Show Hidden lists them). " +
            "Remove a rule in Library > ROM Sync > Sync Settings > Ignore Rules."
        confirm("IGNORE ON THIS DEVICE", msg, "Ignore", true, true) {
            val now = ServerLibraryModel.ignoreRules(all, sel, deviceRules())
            if (now.isNotEmpty()) setDeviceRules(ServerLibraryModel.withRules(deviceRules(), now))
            selected.clear()
            rowAdapter.notifyDataSetChanged()
            refreshFooter()
            refreshButtons()
            toast(RomUiText.ignoredCount(games))
            loadAll(false)
        }
    }

    private fun onFetchMissing() {
        val sys = selectedSystem ?: return
        if (modeOf(sys) == RomMode.OFF) return
        val ids = ServerLibraryModel.fetchMissingIds(rows, sys)
        if (ids.isEmpty()) { toast(RomUiText.nothingMissing(sys.uppercase(Locale.ROOT))); return }
        prepareGet(ids, true, "FETCH MISSING")
    }

    private fun prepareGet(ids: Set<String>, batch: Boolean, title: String) {
        val idx = index ?: return
        val all = rows
        val listOk = listRefreshed
        toast(RomUiText.planning())
        loader.execute {
            try {
                val sel = all.filter { it.id in ids }
                val sysIn = sel.map { it.system.lowercase(Locale.ROOT) }.distinct()
                val lost = sysIn.firstOrNull { device.unreadable(it) }
                if (lost != null) {
                    toast(RomUiText.folderUnreadable(lost.uppercase(Locale.ROOT)))
                    return@execute
                }
                val noFolder = sysIn.firstOrNull { !device.hasFolder(it) }
                if (noFolder != null) {
                    toast(RomUiText.noRomFolder(noFolder.uppercase(Locale.ROOT)))
                    return@execute
                }
                val got = device.gather(sysIn)
                val local = got.local
                val free = sel.map { device.freeBytesFor(it.unit.primary) }.filter { it >= 0 }.minOrNull() ?: -1L
                val plan = RomSyncPlan.planGet(makeInput(RomRun.SYNC, sysIn, idx, got, free, answeredSystems(), emptyMap(), true, listOk), ids)
                var decision = ServerLibraryModel.decideGet(plan, ids.size)
                if (batch && decision == GetDecision.START) decision = GetDecision.CONFIRM
                val chosen = decision
                ui.post {
                    if (!alive()) return@post
                    when (chosen) {
                        // an old list can't say whether a game that differs changed here or there
                        GetDecision.NOTHING -> toast(if (!listOk && plan.classes.any { it.cls == RomClass.DEFERRED }) RomUiText.automaticNothing(false)
                            else RomUiText.getNothing(plan.notes.firstOrNull()))
                        GetDecision.START -> meteredGate { runPlan(plan, idx, local, false) }
                        GetDecision.CONFIRM -> confirm(title, ServerLibraryModel.summary(plan), "Get", true,
                            plan.actions.any { it.op == RomOp.UPDATE || it.op == RomOp.CONFLICT }) { meteredGate { runPlan(plan, idx, local, false) } }
                        GetDecision.BLOCKED -> confirm(title, ServerLibraryModel.summary(plan) + "\nDeselect some games and try again.", "Get", false, true) {}
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Get planning failed: " + e.javaClass.simpleName, e)
                toast(RomUiText.planFailed())
            } finally {
                ui.post { SlotNotice.clear(RomUiText.PLANNING_TOPIC) }
            }
        }
    }

    private fun onSync() {
        val sys = selectedSystem ?: return
        if (modeOf(sys) == RomMode.OFF) return
        syncWithNewList(sys.lowercase(Locale.ROOT))
    }

    /** Sync may rename and upload, so it never plans with an old list: that one is read again first, or Sync stops. */
    private fun syncWithNewList(sys: String) {
        fun newEnough() = ServerLibraryModel.listForSync(listRefreshed, listFetched, System.currentTimeMillis())
        if (newEnough()) { prepareSync(sys); return }
        if (checking) return
        loadAll(true) { if (newEnough()) prepareSync(sys) else toast(RomUiText.listTooOld()) }
    }

    private fun prepareSync(sys: String) {
        val idx = index ?: return
        toast(RomUiText.planning())
        loader.execute {
            try {
                if (device.unreadable(sys)) {
                    toast(RomUiText.folderUnreadable(sys.uppercase(Locale.ROOT)))
                    return@execute
                }
                if (!device.hasFolder(sys)) {
                    toast(RomUiText.noRomFolder(sys.uppercase(Locale.ROOT)))
                    return@execute
                }
                val got = device.gather(listOf(sys))
                val local = got.local
                val free = device.freeBytesFor("$sys/x")
                val plan = RomSyncPlan.plan(makeInput(RomRun.SYNC, listOf(sys), idx, got, free, answeredSystems(), mapOf(sys to modeOf(sys)), true, true))
                val ask = plan.askFirstPush.firstOrNull()
                ui.post {
                    if (!alive()) return@post
                    if (ask != null) { askFirstPush(ask, sys); return@post }
                    if (plan.actions.none { it.op != RomOp.SKIP }) { toast(RomUiText.matchesServer(sys.uppercase(Locale.ROOT))); return@post }
                    confirm("SYNC " + sys.uppercase(Locale.ROOT), ServerLibraryModel.summary(plan), "Sync", plan.blocked == null,
                        plan.actions.any { it.op == RomOp.UPDATE || it.op == RomOp.CONFLICT }) { meteredGate { runPlan(plan, idx, local, true) } }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Sync planning failed: " + e.javaClass.simpleName, e)
                toast(RomUiText.planFailed())
            } finally {
                ui.post { SlotNotice.clear(RomUiText.PLANNING_TOPIC) }
            }
        }
    }

    /** 30-operations.md 7.3: the first time a device would upload for a system, show the files and ask. */
    private fun askFirstPush(ask: fyi.slot.konkr.roms.RomFirstPush, sys: String) {
        val msg = "${ask.files.size} file(s), ${RomSyncPlan.fmt(ask.bytes)}, on this device are not on the server:\n" +
            ask.files.take(8).joinToString("\n") { it.substringAfterLast('/') } +
            (if (ask.files.size > 8) "\n... and ${ask.files.size - 8} more" else "")
        val d = SlotModalDialog(this, "UPLOAD " + sys.uppercase(Locale.ROOT) + "?", msg, messageLines = if (compact) 60 else 12, scrollButtons = true)
        fun answer(a: RomSyncPlan.FirstPushAnswer) {
            d.dismiss()
            loader.execute {
                val answered = HashSet(answeredSystems())
                var pushNow = false
                store.editLocalOnly { localOnly ->
                    pushNow = RomSyncPlan.applyFirstPush(ask, a, localOnly, answered)
                    a == RomSyncPlan.FirstPushAnswer.KEEP_LOCAL
                }
                if (a != RomSyncPlan.FirstPushAnswer.NOT_NOW) setAnswered(answered)
                else RomRuntime.core(applicationContext).prefs.snoozePush(ask, System.currentTimeMillis())
                ui.post { if (alive()) { if (pushNow || a == RomSyncPlan.FirstPushAnswer.KEEP_LOCAL) syncWithNewList(sys) } }
            }
        }
        d.addButton("Not now") { answer(RomSyncPlan.FirstPushAnswer.NOT_NOW) }
        d.addButton("Upload them") { answer(RomSyncPlan.FirstPushAnswer.UPLOAD) }
        d.addButton("Keep on this device only") { answer(RomSyncPlan.FirstPushAnswer.KEEP_LOCAL) }
        d.show()
    }

    /**
     * Does what a confirmed plan says: local renames first (conflicts keep both), then queue items in plan order, then
     * the transfer service. A rename that fails drops that file's download and upload (nothing is overwritten).
     * [bookkeeping] (Sync only) also records removed-here detections and matched bases.
     */
    private fun runPlan(plan: RomPlan, idx: RomIndexData, local: List<RomLocalFile>, bookkeeping: Boolean) {
        loader.execute {
            try {
                val failedFrom = HashSet<String>()
                val failedTo = HashSet<String>()
                val moved = ArrayList<Pair<String, String>>()
                for (a in plan.actions) {
                    if (a.op != RomOp.CONFLICT) continue
                    for ((from, to) in a.moves) {
                        if (device.rename(from, to)) moved.add(from to to) else { failedFrom.add(romKey(from)); failedTo.add(romKey(to)) }
                    }
                }
                // The moved path holds nothing until the server copy lands (test5): forget its entry now, or a later pass
                // (download failed or still queued) would read the game as removed on this device.
                if (moved.isNotEmpty()) {
                    try { store.editIndex(serverKey) { RomSyncPlan.forgetMoved(it, moved) } } catch (e: Exception) { Log.w(TAG, "index not updated after a conflict rename") }
                    if (plan.keepLocal.isNotEmpty()) store.editLocalOnly { RomSyncPlan.keepMoved(it, plan, moved) }
                    RomRuntime.core(applicationContext).prefs.decided(moved.map { it.first })
                }
                if (failedFrom.isNotEmpty()) toast(RomUiText.renameFailed(failedFrom.size))
                val actions = plan.actions.filter { a ->
                    when (a.op) {
                        RomOp.GET, RomOp.UPDATE -> romKey(a.path) !in failedFrom
                        RomOp.PUSH -> romKey(a.path) !in failedTo
                        else -> true
                    }
                }
                val items = ServerLibraryModel.queueItems(actions, idx) { device.targetFor(it) ?: "" }.filter { it.target.isNotEmpty() }
                val queue = RomRuntime.queue(applicationContext)
                for (item in items) {
                    queue.add(item)
                    RomRuntime.own.add(item.op, item.path)
                }
                // the person chose to fetch these; a pass lists a game again when its download did not work
                val updated = actions.filter { it.op == RomOp.UPDATE }.mapTo(HashSet()) { romKey(it.path) }
                if (updated.isNotEmpty()) {
                    val games = idx.units.filter { u -> u.files.any { romKey(it) in updated } }.flatMap { it.files }
                    RomRuntime.core(applicationContext).prefs.decided(games)
                }
                if (bookkeeping) {
                    // Only the plan's own findings go into the current state files, under the store's lock (test4, 7a).
                    if (plan.newlyRemoved.isNotEmpty()) store.editRemoved { removed ->
                        for (e in plan.newlyRemoved) removed.record(e)
                        true
                    }
                    if (plan.newBases.isNotEmpty() || plan.newEtags.isNotEmpty()) {
                        val byKey = HashMap<String, RomLocalFile>()
                        for (f in local) byKey[romKey(f.path)] = f
                        val stamp = RomTime.iso(System.currentTimeMillis())
                        store.editIndex(serverKey) { st -> RomSyncPlan.applyMatches(st, plan, { byKey[romKey(it)] }, stamp) }
                    }
                }
                if (items.isEmpty()) { toast(RomUiText.nothingToTransfer()); return@execute }
                RomTransferService.start(applicationContext)
                toast(RomUiText.filesQueued(items.size))
                ui.post {
                    if (alive()) {
                        selected.clear()
                        rowAdapter.notifyDataSetChanged()
                        refreshFooter()
                        refreshButtons()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Starting the transfers failed: " + e.javaClass.simpleName, e)
                toast(RomUiText.startFailed())
            }
        }
    }

    // --- progress strip -----------------------------------------------------------------------------------------------

    private fun tick() {
        if (!alive()) return
        val live = RomRuntime.live.get()
        val pending = RomRuntime.queue(applicationContext).pending()
        val active = live.state != RomRunState.IDLE || pending > 0
        if (live.path != lastPath) { lastPath = live.path; lastDone = live.done; lastDoneAt = System.currentTimeMillis(); speed = 0L }
        val now = System.currentTimeMillis()
        if (live.state == RomRunState.RUNNING && now > lastDoneAt) {
            val dt = now - lastDoneAt
            if (dt >= 900L) { speed = ((live.done - lastDone).coerceAtLeast(0L)) * 1000L / dt; lastDone = live.done; lastDoneAt = now }
        }
        if (active) {
            val sb = StringBuilder(RomLiveText.notification(live))
            if (live.total > 0) sb.append(" · ").append(RomSyncPlan.fmt(live.done)).append(" of ").append(RomSyncPlan.fmt(live.total))
            if (speed > 0) sb.append(" · ").append(RomSyncPlan.fmt(speed)).append("/s")
            sb.append(" · ").append(pending).append(" left")
            stripText.text = sb.toString()
        }
        refreshButtons()
        if (wasActive && !active) loadAll(false) // a batch finished: look at the device again
        wasActive = active
        ticks++
        if (ticks % REQUEST_CHECK_EVERY == 0) {
            val hook = ServerLibraryHooks.onOpened
            if (hook != null) loader.execute { try { hook(applicationContext) } catch (e: Exception) { Log.w(TAG, "request check failed: " + e.javaClass.simpleName) } }
        }
    }
}

/**
 * Settings the Server Library reads from the ROM Sync page (WP-12 `RomUi`). Each hook, when set, wins; otherwise the screen
 * reads the `slot-roms` SharedPreferences file: `mode_<system>` ("auto", "on-demand", "off"; default on-demand),
 * `device_rules` (text) and `push_answered` (string set of system folders, lower case).
 */
internal object ServerLibraryHooks {
    @Volatile var modeOf: ((String) -> RomMode)? = null
    @Volatile var deviceRules: (() -> String)? = null
    @Volatile var setDeviceRules: ((String) -> Unit)? = null
    @Volatile var pushAnswered: (() -> Set<String>)? = null
    @Volatile var setPushAnswered: ((Set<String>) -> Unit)? = null

    /** Runs on a background thread when the screen opens and every 30 s while it is open (request check, 40-app.md 7). */
    @Volatile var onOpened: ((Context) -> Unit)? = null
}
