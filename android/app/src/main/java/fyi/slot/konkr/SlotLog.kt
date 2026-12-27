package fyi.slot.konkr

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import fyi.slot.konkr.saves.cloud.Redact
import fyi.slot.konkr.sync.LogRing
import java.io.File

/**
 * Debug Log (Settings > Interface): slot.'s diagnostics in a file, readable
 * without adb. The native side (crates/slot-android/src/debug_log.rs) owns
 * the file: `slot-log.txt` plus one rotated `slot-log.1.txt`, about 1 MiB in
 * all, lines `YYYY-MM-DD HH:MM:SS.mmm LEVEL tag message`.
 *
 * Where: the app's external files folder, `Android/data/<package>/files/logs/`
 * (no permission needed, visible over USB and in most file managers; some
 * Android 11+ managers hide Android/data), else the private files folder.
 * Save Log (and every pause) copies the two files into `logs/` of the chosen
 * save folder, so they show on the PC through Syncthing or USB like saves.
 *
 * Kotlin code logs through this object as it did through android.util.Log
 * (files import it as `Log`): the line goes to logcat as before, and to the
 * file once the native library is loaded. Nothing here may throw.
 */
internal object SlotLog {
    @JvmStatic private external fun nativeLog(priority: Int, tag: String, message: String)
    @JvmStatic private external fun nativeLogStart(dir: String, version: String, model: String, api: Int)
    @JvmStatic private external fun nativeLogFlush()
    @JvmStatic private external fun nativeLogEnabled(): Boolean

    const val FILE = "slot-log.txt"
    const val OLD = "slot-log.1.txt"
    /** The subfolder of the chosen save folder the copies go to. */
    const val FOLDER = "logs"

    /** The last lines of cloud and ROM sync, redacted, for Sync Now > DETAILS: no file is read for them. */
    val recent = LogRing()

    private fun remember(priority: Int, tag: String?, message: String?, error: Throwable?) {
        if (priority < android.util.Log.INFO || tag !in LogRing.TAGS) return
        try {
            val text = listOfNotNull(message, error?.let { Redact.throwable(it, secrets) }).joinToString(": ")
            recent.add(tag, System.currentTimeMillis(), scrub(text))
        } catch (_: Throwable) {}
    }

    /** Set once MainActivity has loaded the native library. */
    @Volatile private var native = false

    /** Secrets (the cloud password, the server's name) that must never reach
     *  the log file or logcat. Patterns (Authorization headers, user:pass@
     *  URLs, IP addresses) are always redacted; these strings, in any case,
     *  come on top. */
    @Volatile private var secrets: List<String> = emptyList()

    fun setSecrets(values: Collection<String?>) {
        secrets = values.filter { !it.isNullOrBlank() }.map { it!! }
    }

    private fun scrub(text: String?): String = Redact.logLine(text, secrets)

    /** The message for logcat: redacted. A throwable is always folded into the
     *  text as its redacted cause chain (a cause's message can hold the
     *  password too), so the raw throwable never reaches logcat. */
    private fun logcatText(message: String?, error: Throwable?): Pair<String, Throwable?> {
        val msg = scrub(message)
        if (error == null) return msg to null
        val folded = scrub(Redact.throwable(error, secrets))
        return (if (msg.isEmpty()) folded else "$msg: $folded") to null
    }

    private fun toFile(priority: Int, tag: String?, message: String?, error: Throwable?) {
        remember(priority, tag, message, error)
        if (!native) return
        try {
            val text = buildString {
                append(message.orEmpty())
                if (error != null) {
                    if (isNotEmpty()) append(": ")
                    append(Redact.throwable(error, secrets))
                    error.stackTrace.firstOrNull()?.let { append(" at ").append(it.toString()) }
                }
            }
            nativeLog(priority, tag.orEmpty(), scrub(text))
        } catch (_: Throwable) {}
    }

    // android.util.Log's calls, same arguments and results.
    @JvmStatic fun d(tag: String?, msg: String?): Int {
        toFile(android.util.Log.DEBUG, tag, msg, null)
        val (text, err) = logcatText(msg, null)
        return if (err != null) android.util.Log.d(tag, text, err) else android.util.Log.d(tag, text)
    }
    @JvmStatic fun d(tag: String?, msg: String?, tr: Throwable?): Int {
        toFile(android.util.Log.DEBUG, tag, msg, tr)
        val (text, err) = logcatText(msg, tr)
        return if (err != null) android.util.Log.d(tag, text, err) else android.util.Log.d(tag, text)
    }
    @JvmStatic fun i(tag: String?, msg: String?): Int {
        toFile(android.util.Log.INFO, tag, msg, null)
        val (text, err) = logcatText(msg, null)
        return if (err != null) android.util.Log.i(tag, text, err) else android.util.Log.i(tag, text)
    }
    @JvmStatic fun i(tag: String?, msg: String?, tr: Throwable?): Int {
        toFile(android.util.Log.INFO, tag, msg, tr)
        val (text, err) = logcatText(msg, tr)
        return if (err != null) android.util.Log.i(tag, text, err) else android.util.Log.i(tag, text)
    }
    @JvmStatic fun w(tag: String?, msg: String?): Int {
        toFile(android.util.Log.WARN, tag, msg, null)
        val (text, err) = logcatText(msg, null)
        return if (err != null) android.util.Log.w(tag, text, err) else android.util.Log.w(tag, text)
    }
    @JvmStatic fun w(tag: String?, msg: String?, tr: Throwable?): Int {
        toFile(android.util.Log.WARN, tag, msg, tr)
        val (text, err) = logcatText(msg, tr)
        return if (err != null) android.util.Log.w(tag, text, err) else android.util.Log.w(tag, text)
    }
    @JvmStatic fun w(tag: String?, tr: Throwable?): Int {
        toFile(android.util.Log.WARN, tag, null, tr)
        val (text, err) = logcatText(null, tr)
        return if (err != null) android.util.Log.w(tag, text, err) else android.util.Log.w(tag, text)
    }
    @JvmStatic fun e(tag: String?, msg: String?): Int {
        toFile(android.util.Log.ERROR, tag, msg, null)
        val (text, err) = logcatText(msg, null)
        return if (err != null) android.util.Log.e(tag, text, err) else android.util.Log.e(tag, text)
    }
    @JvmStatic fun e(tag: String?, msg: String?, tr: Throwable?): Int {
        toFile(android.util.Log.ERROR, tag, msg, tr)
        val (text, err) = logcatText(msg, tr)
        return if (err != null) android.util.Log.e(tag, text, err) else android.util.Log.e(tag, text)
    }

    /** The folder the native side writes to. */
    fun dir(context: Context): File =
        context.getExternalFilesDir(null)?.let { File(it, FOLDER) }
            ?.takeIf { it.isDirectory || it.mkdirs() }
            ?: File(context.filesDir, FOLDER)

    /** After System.loadLibrary and nativeConfigure: the folder and the
     *  session header (version, device, Android API, BIOS names). */
    fun start(context: Context) {
        try {
            val version = try {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
            } catch (_: Exception) { "?" }
            nativeLogStart(dir(context).absolutePath, version,
                "${Build.MANUFACTURER} ${Build.MODEL}", Build.VERSION.SDK_INT)
            native = true
        } catch (_: Throwable) {}
    }

    fun flush() {
        if (!native) return
        try { nativeLogFlush() } catch (_: Throwable) {}
    }

    private fun enabled(): Boolean = native && try { nativeLogEnabled() } catch (_: Throwable) { false }

    /** The log files that exist now, current first. */
    fun files(context: Context): List<File> =
        listOf(FILE, OLD).map { File(dir(context), it) }.filter { it.isFile }

    /**
     * Copy the log into `logs/` of a chosen folder (a SAF tree URI): the
     * folder's copies are replaced. Called off the UI thread. True when the
     * current file was copied.
     */
    fun copyTo(context: Context, tree: Uri): Boolean = try {
        val resolver = context.contentResolver
        // The folder itself, also when it is a folder inside a tree (the
        // saves/ folder next to the games), not the top of that tree.
        val root = DocumentsContract.buildDocumentUriUsingTree(tree,
            RetroArchStorage.rootId(tree))
        val logs = child(context, tree, root, FOLDER)
            ?: DocumentsContract.createDocument(resolver, root,
                DocumentsContract.Document.MIME_TYPE_DIR, FOLDER)
            ?: error("No logs folder")
        var copied = false
        for (file in files(context)) {
            val target = child(context, tree, logs, file.name)
                ?: DocumentsContract.createDocument(resolver, logs, "text/plain", file.name)
                ?: continue
            resolver.openOutputStream(target, "wt")?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: continue
            if (file.name == FILE) copied = true
        }
        copied
    } catch (error: Exception) {
        android.util.Log.w("SlotLog", "Couldn't copy the log to the folder", error)
        false
    }

    /** A document named `name` directly inside `parent`, or null. */
    private fun child(context: Context, tree: Uri, parent: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,
            DocumentsContract.getDocumentId(parent))
        context.contentResolver.query(children, arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == name) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                }
            }
        }
        return null
    }

    /** Android's share sheet with the log files (FileProvider, read grant). */
    fun share(activity: Activity): Boolean = try {
        val uris = ArrayList(files(activity).map {
            FileProvider.getUriForFile(activity, "${activity.packageName}.updates", it)
        })
        if (uris.isEmpty()) false else {
            val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "text/plain"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_SUBJECT, "slot. Debug Log")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(send, "Share slot. Debug Log"))
            true
        }
    } catch (error: Exception) {
        android.util.Log.w("SlotLog", "Couldn't share the log", error)
        false
    }

    /** On pause: write out the buffer, then mirror the files to the save
     *  folder's logs/ when there is one and the log is on. */
    fun mirror(context: Context, saveFolder: String?) {
        flush()
        if (saveFolder == null || !saveFolder.startsWith("content://") || !enabled()) return
        // Give the writer thread a moment to flush before copying.
        try { Thread.sleep(150) } catch (_: InterruptedException) {}
        copyTo(context, Uri.parse(saveFolder))
    }
}
