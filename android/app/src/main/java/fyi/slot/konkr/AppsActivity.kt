package fyi.slot.konkr

import android.app.Activity
import android.content.Context
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import fyi.slot.konkr.ui.SlotNoticeBanner
import fyi.slot.konkr.ui.ShellNotices
import fyi.slot.konkr.ui.toast

/**
 * Optional HOME launcher with a manually managed D-pad selection.
 *
 * GridView's own focus manager swallowed the KONKR gamepad arrows, and A
 * could not reach "Set as Home". Consume controller keys in dispatchKeyEvent
 * before child views and draw a visible selected tile on every interaction.
 * Touch taps and Android's standard B/Back behavior still work.
 */
class AppsActivity : Activity() {
    // dp/sp follow the screen height so Android screens keep the KONKR's look.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        SlotUi.panelDensityOverride(newBase)?.let(::applyOverrideConfiguration)
    }

    companion object {
        private const val TAG = "SlotApps"
        /** Five columns on the KONKR's 3:2 screen, as many per width
         *  elsewhere: by the window as it stands, so a portrait screen gets
         *  fewer (three) rather than a landscape count. */
        private fun columnsFor(context: Context): Int {
            val bounds = context.getSystemService(android.view.WindowManager::class.java)
                .currentWindowMetrics.bounds
            val ratio = bounds.width().toFloat() / bounds.height().coerceAtLeast(1)
            return Math.round(5f * ratio / 1.5f).coerceIn(3, 7)
        }
        // A reopened Apps activity in the same slot. process can show the
        // previous list immediately. Every opening refreshes it in the worker
        // so installation/uninstallation changes are still picked up.
        @Volatile private var lastEntries: List<Entry> = emptyList()
        // Drawable constant states carry no Activity views. Reopening Apps
        // keeps decoded launcher artwork rather than flashing placeholders.
        private val lastIconStates = LinkedHashMap<String, Drawable.ConstantState>()
    }

    private var columns = 5

    /** A square app card: the icon and a two-line title share its side. */
    private inner class SquareTile : LinearLayout(this@AppsActivity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val side = View.MeasureSpec.getSize(widthMeasureSpec)
            val inner = side - paddingTop - paddingBottom
            getChildAt(0)?.layoutParams?.let {
                it.width = inner * 46 / 100
                it.height = it.width
            }
            getChildAt(1)?.layoutParams?.let { it.height = inner * 44 / 100 }
            val exact = View.MeasureSpec.makeMeasureSpec(side, View.MeasureSpec.EXACTLY)
            super.onMeasure(exact, exact)
        }
    }

    private data class Entry(val label: String, val packageName: String, val launch: Intent) {
        /** The launcher component: what the drawer de-duplicates by and stars by. */
        val key: String get() = launch.component?.flattenToString() ?: packageName
    }
    private var entries: List<Entry> = lastEntries
    // Starred apps (Y), keyed by Entry.key; loaded in onCreate.
    private var favorites: Set<String> = emptySet()
    // Apps marked for the shelf's APPS rack (X), keyed the same way.
    private var shelved: Set<String> = emptySet()

    private fun ordered(list: List<Entry>): List<Entry> =
        AppFavorites.order(list, favorites, { it.key }, { it.label })
    private val appLoader = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-app-list-and-icons").apply {
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    private val iconRequests = HashSet<String>()
    private lateinit var grid: GridView
    private lateinit var homeButton: TextView
    private lateinit var appsAdapter: BaseAdapter
    private var selectedIndex = 0
    private var homeSelected = false
    // Cache icon decodes and reuse tile views rather than rebuilding the grid
    // on every D-pad event (which caused sluggish movement on the KONKR).
    private val iconCache = HashMap<String, Drawable>()
    private data class Tile(val icon: ImageView, val title: TextView)

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    // TextView SP depends on Android's font scale and screen density. Slot's
    // artwork is based on a 720px-wide logical viewport instead: use that
    // identical pixel scale on KONKR and the Mac AVD.
    private fun slotSize(label: TextView, logicalPx: Int): TextView = label.apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, SlotUi.menuPixel(this@AppsActivity, logicalPx).toFloat())
    }
    private fun text(label: String, size: Float, bright: Boolean = true) =
        slotSize(SlotUi.label(this, label, size,
            if (bright) SlotUi.ink else SlotUi.muted, upper = false), size.toInt())

    private fun plate(color: Int, selected: Boolean = false) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(4).toFloat()
        if (selected) setStroke(dp(2), SlotUi.ink)
    }

    private fun loadApps(): List<Entry> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { info ->
                val component = info.activityInfo ?: return@mapNotNull null
                if (component.packageName == packageName) return@mapNotNull null
                val launch = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(component.packageName, component.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                Entry(info.loadLabel(packageManager).toString(), component.packageName, launch)
            }
            .distinctBy { it.launch.component?.flattenToString() }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        favorites = AppFavorites.load(this)
        shelved = AppShelf.marks(this)
        entries = ordered(entries)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
        // Never synchronously enumerate all package metadata on the Android
        // main thread before the first Apps frame can be presented.
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SlotUi.menuBackground)
            setPadding(SlotUi.menuPixel(this@AppsActivity, 32),
                SlotUi.menuPixel(this@AppsActivity, 33),
                SlotUi.menuPixel(this@AppsActivity, 32), dp(4))
            isFocusableInTouchMode = true
        }
        setContentView(root)
        SlotNoticeBanner.attach(this)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(SlotUi.menuHeading(this, "APPS"),
            LinearLayout.LayoutParams(0, SlotUi.menuPixel(this, 32), 1f))
        homeButton = slotSize(SlotUi.label(this, "Set as Home", 13f), 13).apply {
            gravity = Gravity.CENTER
            isSingleLine = true
            // Pixel units from the same 720x480 Slot canvas as the button's
            // fixed-height slot frame. Insets remain symmetric at any density.
            setPadding(SlotUi.menuPixel(this@AppsActivity, 12),
                SlotUi.menuPixel(this@AppsActivity, 5),
                SlotUi.menuPixel(this@AppsActivity, 12),
                SlotUi.menuPixel(this@AppsActivity, 5))
            isFocusable = true
            isClickable = true
            contentDescription = "Choose the default home launcher"
            setOnClickListener { chooseHome() }
        }
        header.addView(homeButton, LinearLayout.LayoutParams(-2,
            SlotUi.menuPixel(this, 32)))
        root.addView(header)
        // Match Slot's breathing room below the subdued Settings heading.
        root.addView(View(this), LinearLayout.LayoutParams(-1,
            SlotUi.menuPixel(this, 18)))

        columns = columnsFor(this)
        grid = GridView(this).apply {
            numColumns = columns
            horizontalSpacing = dp(12)
            verticalSpacing = dp(12)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            selector = plate(Color.TRANSPARENT)
            // Hide Android's scrollbar, never the controller-scrolled content.
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isSmoothScrollbarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(0, dp(3), 0, dp(8))
        }
        appsAdapter = object : BaseAdapter() {
            override fun getCount() = entries.size
            override fun getItem(position: Int) = entries[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val entry = entries[position]
                val root: LinearLayout
                val tile: Tile
                if (convertView is LinearLayout && convertView.tag is Tile) {
                    root = convertView
                    tile = root.tag as Tile
                } else {
                    root = SquareTile().apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        setPadding(dp(5), dp(9), dp(5), dp(5))
                    }
                    val icon = ImageView(this@AppsActivity).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    root.addView(icon, LinearLayout.LayoutParams(dp(46), dp(46)))
                    val title = text("", 12f).apply {
                        gravity = Gravity.CENTER
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        // Long names shrink to fit their two lines.
                        setAutoSizeTextTypeUniformWithConfiguration(
                            SlotUi.menuPixel(this@AppsActivity, 8),
                            SlotUi.menuPixel(this@AppsActivity, 12), 1,
                            TypedValue.COMPLEX_UNIT_PX)
                    }
                    root.addView(title, LinearLayout.LayoutParams(-1, dp(42)).apply {
                        topMargin = dp(4)
                    })
                    tile = Tile(icon, title)
                    root.tag = tile
                }
                val cached = iconCache[entry.packageName]
                    ?: lastIconStates[entry.packageName]?.newDrawable(resources)
                tile.icon.setImageDrawable(
                    cached?.constantState?.newDrawable(resources)
                        ?: cached ?: packageManager.defaultActivityIcon
                )
                if (cached == null) requestIcon(entry.packageName)
                tile.title.text = entry.label
                tile.title.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    if (entry.key in favorites) StarDrawable(Color.rgb(240, 200, 80), dp(11)) else null,
                    null,
                    if (entry.key in shelved) ShelfDrawable(SlotUi.ink, dp(11)) else null,
                    null)
                tile.title.compoundDrawablePadding = dp(3)
                root.contentDescription = entry.label +
                    (if (entry.key in favorites) ", starred" else "") +
                    (if (entry.key in shelved) ", on the shelf" else "")
                val selected = !homeSelected && position == selectedIndex
                root.background = plate(
                    if (selected) Color.rgb(68, 66, 77) else Color.rgb(37, 36, 43),
                    selected
                )
                return root
            }
        }
        grid.adapter = appsAdapter
        grid.setOnItemClickListener { _, _, position, _ ->
            val oldIndex = selectedIndex
            val wasHome = homeSelected
            selectedIndex = position
            homeSelected = false
            updateSelection(oldIndex, wasHome)
            launchSelected()
        }
        root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(controllerLegend(), LinearLayout.LayoutParams(-1, dp(35)))
        updateSelection(null, false)
        root.requestFocus()
        refreshAppsAsync()
    }

    private fun refreshAppsAsync() {
        appLoader.execute {
            val fresh = runCatching { loadApps() }.getOrElse { error ->
                Log.w(TAG, "Unable to refresh installed app list", error)
                return@execute
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                lastEntries = fresh
                val current = entries.getOrNull(selectedIndex)?.launch?.component
                entries = ordered(fresh)
                val retained = entries.indexOfFirst { it.launch.component == current }
                selectedIndex = if (retained >= 0) retained
                    else selectedIndex.coerceIn(0, (entries.size - 1).coerceAtLeast(0))
                appsAdapter.notifyDataSetChanged()
                updateSelection(null, !homeSelected)
            }
        }
    }

    /** Decode launcher icons in the background, applying only to matching tiles. */
    private fun requestIcon(appPackage: String) {
        if (!iconRequests.add(appPackage)) return
        appLoader.execute {
            val icon = runCatching { packageManager.getApplicationIcon(appPackage) }
                .getOrElse { packageManager.defaultActivityIcon }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                iconCache[appPackage] = icon
                icon.constantState?.let { state ->
                    lastIconStates[appPackage] = state
                    // Keep a bounded icon cache, not the entire system icon DB.
                    if (lastIconStates.size > 200) {
                        val oldest = lastIconStates.keys.firstOrNull()
                        if (oldest != null) lastIconStates.remove(oldest)
                    }
                }
                iconRequests.remove(appPackage)
                val first = grid.firstVisiblePosition
                for (i in 0 until grid.childCount) {
                    if (entries.getOrNull(first + i)?.packageName != appPackage) continue
                    val tile = grid.getChildAt(i)?.tag as? Tile ?: continue
                    tile.icon.setImageDrawable(
                        icon.constantState?.newDrawable(resources) ?: icon
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        appLoader.shutdownNow()
        super.onDestroy()
    }

    /**
     * Pixel-for-pixel genuine Slot controller hints, rendered during the build
     * by slot_ui::plate::{arrows_hint_face,hint_face} from the same fonts and
     * actual Nerd Font arrow glyphs as the native core-selection screen.
     *
     * Slot's logical canvas is 720×480; scale each 24px face by the same
     * factor as that renderer on the KONKR display. Do not recreate keycaps
     * with Android TextView / Unicode substitutes.
     */
    private fun controllerLegend(): View {
        // Decode each original Slot face once. 35dp is a fixed footer height,
        // so constrain only oversized glyphs instead of allowing the row to grow.
        val faces = listOf("move", "open", "back").associateWith { asset ->
            assets.open("apps_controls/$asset.png").use { stream ->
                requireNotNull(BitmapFactory.decodeStream(stream)) {
                    "Missing original Slot legend asset: $asset"
                }
            }
        }
        val maxFaceHeight = faces.values.maxOf { it.height }.coerceAtLeast(1)
        val availableHeight = (dp(35) - dp(4)).coerceAtLeast(1)
        val scale = minOf(
            SlotUi.canvasScale(this) / SlotUi.LEGEND_DENSITY,
            availableHeight.toFloat() / maxFaceHeight.toFloat()
        )
        fun hint(asset: String): ImageView {
            val bitmap = faces.getValue(asset)
            return ImageView(this).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.FIT_XY
                contentDescription = when (asset) {
                    "move" -> "Left and right arrows: Move"
                    "open" -> "A: Open"
                    else -> "B: Back"
                }
                layoutParams = LinearLayout.LayoutParams(
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1)
                )
            }
        }
        val spacing = (36f * scale * SlotUi.LEGEND_DENSITY).toInt().coerceAtLeast(dp(16))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            // Fixed 35dp footer. Original Slot art is scaled only if necessary;
            // Gravity.CENTER centres every control in both directions.
            minimumHeight = dp(35)
            setPadding(0, 0, 0, 0)
            addView(hint("move"))
            // Swap Menu A/B: the keycaps trade places (no raster of B Open / A Back).
            val swapped = SlotKeys.menuSwap()
            val open: View = if (swapped) SlotUi.hint(this@AppsActivity, "B", "OPEN") else hint("open")
            val back: View = if (swapped) SlotUi.hint(this@AppsActivity, "A", "BACK") else hint("back")
            for (view in listOf(open, back)) {
                // Keep the scaled params hint() set (swap off); only fallback keycaps lack them.
                val lp = view.layoutParams as? LinearLayout.LayoutParams
                    ?: LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                lp.leftMargin = spacing
                view.layoutParams = lp
                addView(view)
            }
            // Y stars the selected app (it floats to the top), as on the shelf.
            addView(SlotUi.hint(this@AppsActivity, "Y", "STAR").apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = spacing }
            })
            // X puts the selected app on the shelf's APPS rack, or takes it off.
            addView(SlotUi.hint(this@AppsActivity, "X", "SHELF").apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = spacing }
            })
        }
        fitLegend(row, spacing)
        return row
    }

    /** Five hints are wider than a portrait or 4:3 screen: see [AppShelf.fitLegend]. */
    private fun fitLegend(row: LinearLayout, spacing: Int) {
        val hints = (0 until row.childCount).map { row.getChildAt(it) }
        val unbounded = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        hints.forEach { it.measure(unbounded, unbounded) }
        val available = windowManager.currentWindowMetrics.bounds.width() -
            2 * SlotUi.menuPixel(this, 32)
        // An image hint is sized by its params; measure() alone gives the bitmap's.
        val widths = hints.map { hint -> hint.layoutParams.width.takeIf { it > 0 } ?: hint.measuredWidth }
        val fit = AppShelf.fitLegend(widths, spacing,
            SlotUi.menuPixel(this, 10), available)
        if (fit.dropFirst) row.removeViewAt(0)
        for (i in 0 until row.childCount) {
            val hint = row.getChildAt(i)
            (hint.layoutParams as LinearLayout.LayoutParams).leftMargin = if (i == 0) 0 else fit.spacing
            if (fit.scale < 1f) shrink(hint, fit.scale)
        }
    }

    private fun shrink(view: View, scale: Float) {
        view.layoutParams?.let {
            if (it.width > 0) it.width = (it.width * scale).toInt().coerceAtLeast(1)
            if (it.height > 0) it.height = (it.height * scale).toInt().coerceAtLeast(1)
        }
        if (view is TextView) view.setTextSize(TypedValue.COMPLEX_UNIT_PX, view.textSize * scale)
        if (view is ViewGroup) for (i in 0 until view.childCount) shrink(view.getChildAt(i), scale)
    }

    private fun redrawTile(position: Int) {
        if (position !in entries.indices) return
        val tile = grid.getChildAt(position - grid.firstVisiblePosition) ?: return
        val selected = !homeSelected && position == selectedIndex
        tile.background = plate(
            if (selected) Color.rgb(68, 66, 77) else Color.rgb(37, 36, 43),
            selected
        )
    }

    private fun updateSelection(oldIndex: Int?, oldHome: Boolean) {
        if (homeSelected != oldHome || oldIndex == null) {
            homeButton.background = plate(
                if (homeSelected) Color.rgb(89, 87, 102) else Color.rgb(56, 55, 64),
                homeSelected
            )
        }
        // Two lightweight drawables only; never notifyDataSetChanged()
        // or re-fetch launcher icons on controller navigation.
        oldIndex?.let(::redrawTile)
        redrawTile(selectedIndex)
        if (!homeSelected && entries.isNotEmpty()) {
            keepSelectedRowVisible()
        }
    }

    /**
     * A selected tile can be partially onscreen at the end of a GridView
     * page. Android treats that as visible so setSelection() alone doesn't
     * scroll; the highlighted third row ended up behind the footer.
     * Scroll only the minimum missing distance, not a whole page.
     */
    private fun keepSelectedRowVisible() {
        val requested = selectedIndex
        grid.post {
            if (homeSelected || requested != selectedIndex || requested !in entries.indices)
                return@post
            val item = grid.getChildAt(requested - grid.firstVisiblePosition)
            if (item == null) {
                val firstOfRow = requested / columns * columns
                grid.smoothScrollToPositionFromTop(firstOfRow, dp(9), 165)
                return@post
            }
            val top = grid.paddingTop + dp(8)
            val bottom = grid.height - grid.paddingBottom - dp(8)
            when {
                item.bottom > bottom -> grid.smoothScrollBy(item.bottom - bottom, 165)
                item.top < top -> grid.smoothScrollBy(item.top - top, 165)
            }
        }
    }

    private fun navigate(key: Int) {
        val oldIndex = selectedIndex
        val wasHome = homeSelected
        if (homeSelected) {
            if (key == KeyEvent.KEYCODE_DPAD_DOWN && entries.isNotEmpty()) {
                homeSelected = false
                selectedIndex = selectedIndex.coerceIn(0, entries.lastIndex)
            }
        } else if (entries.isNotEmpty()) {
            selectedIndex = when (key) {
                KeyEvent.KEYCODE_DPAD_LEFT -> (selectedIndex - 1).coerceAtLeast(0)
                KeyEvent.KEYCODE_DPAD_RIGHT -> (selectedIndex + 1).coerceAtMost(entries.lastIndex)
                KeyEvent.KEYCODE_DPAD_DOWN ->
                    (selectedIndex + columns).coerceAtMost(entries.lastIndex)
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (selectedIndex < columns) {
                        homeSelected = true
                        selectedIndex
                    } else selectedIndex - columns
                }
                else -> selectedIndex
            }
        }
        if (oldIndex != selectedIndex || wasHome != homeSelected) {
            updateSelection(oldIndex, wasHome)
        }
    }

    /** Y: star or un-star the selected app, re-sort, and keep the cursor on it. */
    private fun toggleStar() {
        val entry = entries.getOrNull(selectedIndex) ?: return
        favorites = AppFavorites.toggled(favorites, entry.key)
        try {
            AppFavorites.save(this, favorites)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Unable to save the starred apps", error)
            toast(ShellNotices.starNotSaved())
        }
        entries = ordered(entries)
        selectedIndex = entries.indexOfFirst { it.key == entry.key }.coerceAtLeast(0)
        appsAdapter.notifyDataSetChanged()
        updateSelection(null, homeSelected)
    }

    /** X: put the selected app on the shelf, or take it off. MainActivity
     *  updates the shelf when it comes back to the front. */
    private fun toggleShelf() {
        val entry = entries.getOrNull(selectedIndex) ?: return
        shelved = AppFavorites.toggled(shelved, entry.key)
        try {
            AppShelf.saveMarks(this, shelved)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Unable to save the shelf's apps", error)
        }
        appsAdapter.notifyDataSetChanged()
        updateSelection(null, homeSelected)
    }

    private fun launchSelected() {
        if (selectedIndex !in entries.indices) return
        try {
            startActivity(entries[selectedIndex].launch)
        } catch (error: Exception) {
            Log.w(TAG, "Unable to open " + entries[selectedIndex].packageName, error)
            toast(ShellNotices.appNotOpened())
        }
    }

    private fun chooseHome() {
        // Prefer Android's actual Home selection settings on the KONKR.
        // The RoleManager dialog is the fallback, not a silent replacement.
        try {
            startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
            Log.i(TAG, "Opened Android Home app settings")
            return
        } catch (error: Exception) {
            Log.w(TAG, "Android Home settings unavailable; trying role chooser", error)
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val manager = getSystemService(RoleManager::class.java)
                if (manager?.isRoleAvailable(RoleManager.ROLE_HOME) == true) {
                    if (manager.isRoleHeld(RoleManager.ROLE_HOME)) {
                        toast(ShellNotices.alreadyHome())
                    } else {
                        startActivity(manager.createRequestRoleIntent(RoleManager.ROLE_HOME))
                    }
                    return
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Android Home role chooser unavailable", error)
        }
        toast(ShellNotices.noHomeChooser())
    }

    override fun finish() {
        super.finish()
        SlotTransitions.close(this)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Controller keys as the shelf reads them (Settings > Controls): with
        // A and B swapped, B launched the selected app (upstream #123).
        val mapped = SlotKeys.menuCode(event)
        if (mapped == SlotKeys.NONE) return true
        when (mapped) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN) navigate(mapped)
                return true
            }
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (homeSelected) chooseHome() else launchSelected()
                }
                return true
            }
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) finish()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_Y -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !homeSelected) toggleStar()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_X -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !homeSelected) toggleShelf()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

/** A small square case with a picture in it: the app is on the shelf. */
private class ShelfDrawable(tint: Int, private val size: Int) : Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
    }

    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val line = minOf(b.width(), b.height()) / 8f
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = line
        canvas.drawRect(b.left + line, b.top + line, b.right - line, b.bottom - line, paint)
        paint.style = android.graphics.Paint.Style.FILL
        canvas.drawRect(b.left + line * 2.5f, b.top + line * 2.5f,
            b.right - line * 2.5f, b.bottom - line * 2.5f, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** A small five-point star, drawn from a path so no font has to carry one. */
private class StarDrawable(tint: Int, private val size: Int) : Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        style = android.graphics.Paint.Style.FILL
    }
    private val path = android.graphics.Path()

    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val outer = minOf(b.width(), b.height()) / 2f
        val inner = outer * 0.4f
        path.reset()
        for (i in 0 until 10) {
            val radius = if (i % 2 == 0) outer else inner
            val angle = Math.PI / 5 * i - Math.PI / 2
            val x = cx + (radius * Math.cos(angle)).toFloat()
            val y = cy + (radius * Math.sin(angle)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: android.graphics.ColorFilter?) { paint.colorFilter = filter }
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
