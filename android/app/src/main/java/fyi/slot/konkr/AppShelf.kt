package fyi.slot.konkr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import fyi.slot.konkr.saves.AtomicText
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * The apps marked in the Apps drawer (X), shown on the shelf's APPS rack.
 *
 * The marks live in private preferences and are kept when an app is
 * uninstalled. What the renderer reads is [FILE] in filesDir (apps.rs): only
 * the marked apps that can be launched now, sorted by name, each with its icon
 * as an opaque square PNG under [ICONS]. MainActivity rewrites it on a worker.
 */
object AppShelf {
    /** The renderer's hand-off "system" for an app: "APP\n<component>". */
    const val HANDOFF = "APP"
    const val FILE = "konkr-apps-shelf.json"
    private const val ICONS = "AppIcons"
    private const val PREFS = "slot-app-shelf"
    private const val KEY = "components"
    private const val TAG = "SlotAppShelf"
    private const val SIDE = 576
    private const val INSET = 60

    data class Launchable(val component: String, val label: String)
    data class Row(val component: String, val label: String, val icon: String)

    /** The marked apps among those installed, A-Z. */
    fun choose(marked: Set<String>, launchable: List<Launchable>): List<Launchable> =
        launchable.filter { it.component in marked }
            .distinctBy { it.component }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })

    /** A file name for a component, which holds '/' and may be very long. */
    fun iconName(component: String): String =
        MessageDigest.getInstance("SHA-1").digest(component.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) } + ".png"

    fun json(rows: List<Row>): String {
        val list = JSONArray()
        for (row in rows) {
            list.put(JSONObject().put("component", row.component).put("label", row.label).put("icon", row.icon))
        }
        return list.toString()
    }

    /** Replaces [file] only when its bytes differ; true when it did. */
    fun writeIfChanged(file: File, bytes: ByteArray): Boolean {
        if (file.isFile && file.readBytes().contentEquals(bytes)) return false
        AtomicText.write(file, bytes)
        return true
    }

    /** How a footer of hints fits its width. */
    data class LegendFit(val dropFirst: Boolean, val spacing: Int, val scale: Float)

    /**
     * Fits hints of [widths] into [available]: closer together first, then
     * without the first one (the d-pad's arrows), then all shrunk.
     */
    fun fitLegend(widths: List<Int>, spacing: Int, minSpacing: Int, available: Int): LegendFit {
        fun total(list: List<Int>, gap: Int) = list.sum() + gap * (list.size - 1).coerceAtLeast(0)
        if (total(widths, spacing) <= available) return LegendFit(false, spacing, 1f)
        if (total(widths, minSpacing) <= available) return LegendFit(false, minSpacing, 1f)
        val rest = widths.drop(1)
        if (total(rest, spacing) <= available) return LegendFit(true, spacing, 1f)
        if (total(rest, minSpacing) <= available) return LegendFit(true, minSpacing, 1f)
        val gaps = minSpacing * (rest.size - 1).coerceAtLeast(0)
        val scale = (available - gaps).coerceAtLeast(1).toFloat() / rest.sum().coerceAtLeast(1)
        return LegendFit(true, minSpacing, scale.coerceAtMost(1f))
    }

    fun marks(context: Context): Set<String> =
        try {
            // getStringSet's result must not be modified: copy it.
            HashSet(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY, emptySet()) ?: emptySet())
        } catch (_: RuntimeException) {
            emptySet()
        }

    fun saveMarks(context: Context, marked: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY, HashSet(marked)).apply()
    }

    /** Starts the app as the drawer does; false when it can't be. */
    fun launch(context: Context, component: String): Boolean {
        val name = ComponentName.unflattenFromString(component) ?: return false
        return try {
            context.startActivity(Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            true
        } catch (error: Exception) {
            Log.w(TAG, "Unable to open $component", error)
            false
        }
    }

    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "slot-apps-shelf").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    /** Rewrites the renderer's list off the main thread; [changed] when it differs. */
    fun refresh(context: Context, changed: () -> Unit) {
        val app = context.applicationContext
        worker.execute {
            try {
                if (write(app)) changed()
            } catch (error: Throwable) {
                Log.w(TAG, "Unable to update the Apps shelf", error)
            }
        }
    }

    private fun write(context: Context): Boolean {
        val marked = marks(context)
        val file = File(context.filesDir, FILE)
        // Nothing marked, ever: don't ask Android for anything.
        if (marked.isEmpty() && !file.exists()) return false
        val packages = context.packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = LinkedHashMap<String, ResolveInfo>()
        for (info in packages.queryIntentActivities(query, 0)) {
            val activity = info.activityInfo ?: continue
            if (activity.packageName == context.packageName) continue
            val component = ComponentName(activity.packageName, activity.name).flattenToString()
            if (component in marked) found.putIfAbsent(component, info)
        }
        val chosen = choose(marked, found.map { (component, info) ->
            Launchable(component, info.loadLabel(packages).toString())
        })
        val icons = File(context.filesDir, ICONS)
        icons.mkdirs()
        var changed = false
        val rows = chosen.map { app ->
            val icon = File(icons, iconName(app.component))
            try {
                if (writeIfChanged(icon, square(context, found.getValue(app.component)))) changed = true
            } catch (error: Throwable) {
                // The cart then wears a printed label with the app's name.
                Log.w(TAG, "No icon for ${app.component}", error)
            }
            Row(app.component, app.label, if (icon.isFile) icon.absolutePath else "")
        }
        val kept = chosen.mapTo(HashSet()) { iconName(it.component) }
        icons.listFiles()?.filter { it.name !in kept }?.forEach { it.delete() }
        if (writeIfChanged(file, json(rows).toByteArray(Charsets.UTF_8))) changed = true
        return changed
    }

    /** The app's icon on an opaque square, as the case's label. */
    private fun square(context: Context, info: ResolveInfo): ByteArray {
        val bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.rgb(37, 36, 43))
            val icon = info.loadIcon(context.packageManager).mutate()
            icon.setBounds(INSET, INSET, SIDE - INSET, SIDE - INSET)
            icon.draw(canvas)
            val out = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG encode failed" }
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
