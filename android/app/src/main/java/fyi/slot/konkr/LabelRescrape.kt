package fyi.slot.konkr

import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The file and queue half of a per-game label rescrape (3.0.21, select
 * screen "rescrape this game's label"). Pure Kotlin + java.io: JVM-testable.
 *
 * Rules (Andrew, 3.0.21 queue):
 *  - a label he picked himself (Cart Studio, Import Label: the `.picked`
 *    marker, CartLabelReset.pickedMarker) is protected unless `force`;
 *  - only THIS game's label and its sidecars (`.title`, `.kind`, `.picked`)
 *    are touched; Redo All Labels (CartLabelReset) stays as it is;
 *  - the old label is not lost when the new scrape finds nothing: it is set
 *    aside in `filesDir/label-rescrape/<key>/` and put back by [settle].
 *
 * The state that says "already tried" lives in the three label passes
 * (AutoCartLabels / HomeCartLabels / DiscLabels `forgetOne`) and is cleared
 * by AutoCartLabels.runRescrapes on the single label worker.
 */
internal object LabelRescrape {
    enum class Refusal { USER_PICK, UNSUPPORTED }

    /** Which of the three label passes labels a platform. */
    enum class Pass { HANDHELD, HOME, DISC }

    data class Request(val uri: String, val platform: String, val force: Boolean = false)

    private const val STASH = "label-rescrape"
    private val SIDECARS = listOf("title", "kind", CartLabelReset.PICKED)
    private val queue = ConcurrentLinkedQueue<Request>()

    fun passFor(platform: String): Pass? = when {
        platform == Systems.GB || platform == Systems.GBC || platform == Systems.GBA -> Pass.HANDHELD
        platform in Systems.HOME_PLATFORMS -> Pass.HOME
        platform in ArtCatalogs.thumbRepos.keys -> Pass.DISC
        else -> null
    }

    /** Why this game can't be rescraped now, or null when it can. */
    fun refusal(filesDir: File, uri: String, platform: String, force: Boolean): Refusal? {
        if (uri.isBlank() || passFor(platform) == null) return Refusal.UNSUPPORTED
        if (!force && isUserPick(filesDir, uri)) return Refusal.USER_PICK
        return null
    }

    /** A label he picked himself (the marker exists since fork.36). */
    fun isUserPick(filesDir: File, uri: String): Boolean =
        CartLabelReset.pickedMarker(CartLabelPaths.file(filesDir, uri)).exists()

    private fun stashDir(filesDir: File, uri: String): File =
        File(File(filesDir, STASH), CartLabelPaths.file(filesDir, uri).nameWithoutExtension)

    private fun sidecar(label: File, ext: String) =
        File(label.parentFile, label.nameWithoutExtension + ".$ext")

    /**
     * Sets this game's label and sidecars aside so the passes see it as
     * unlabelled. A leftover stash from an interrupted rescrape is restored
     * first (never overwritten). False if the label could not be moved.
     */
    fun stash(filesDir: File, uri: String, force: Boolean = false): Boolean {
        val label = CartLabelPaths.file(filesDir, uri)
        val dir = stashDir(filesDir, uri)
        restore(filesDir, uri)
        // A pick made after the request was queued is still protected.
        if (!force && isUserPick(filesDir, uri)) return false
        if (!label.exists()) return true // nothing to protect
        dir.mkdirs()
        if (!label.renameTo(File(dir, label.name))) return false
        for (ext in SIDECARS) {
            val side = sidecar(label, ext)
            if (side.exists()) side.renameTo(File(dir, side.name))
        }
        return true
    }

    /** Puts the set-aside label back (only when no new label has appeared). */
    private fun restore(filesDir: File, uri: String) {
        val label = CartLabelPaths.file(filesDir, uri)
        val dir = stashDir(filesDir, uri)
        if (!dir.isDirectory) return
        if (!label.exists()) {
            dir.listFiles()?.forEach { f -> f.renameTo(File(label.parentFile, f.name)) }
        }
        dir.deleteRecursively()
    }

    /**
     * Crash recovery (review M1, 3.0.21): a rescrape that was cut off (app killed or
     * force-stopped between [stash] and [settle]) leaves its old label set aside. Put
     * every such label back unless a new one was already saved for that game, then drop
     * the stash. Call it before the worker takes its first request, so nothing is in flight.
     */
    fun recoverAll(filesDir: File): Int {
        val dirs = File(filesDir, STASH).listFiles()?.filter { it.isDirectory } ?: return 0
        val labels = File(filesDir, "Labels")
        var back = 0
        for (dir in dirs) {
            val target = File(labels, dir.name + ".png")
            if (!target.exists()) {
                labels.mkdirs()
                dir.listFiles()?.forEach { f -> f.renameTo(File(labels, f.name)) }
                if (target.exists()) back++
            }
            dir.deleteRecursively()
        }
        return back
    }

    /** Where [stash] put this game's label. */
    fun stashedLabel(filesDir: File, uri: String): File =
        File(stashDir(filesDir, uri), CartLabelPaths.file(filesDir, uri).name)

    /**
     * After the targeted pass: true when a NEW label was saved (the set-aside
     * one is dropped), false when nothing was found and the old one is back.
     * A new label's sidecars are the new ones: the old sidecars are dropped
     * with the stash, never mixed in.
     *
     * `dropOld` (a pocket cart with no scan, whose old label was an automatic box art): the
     * set-aside label is not put back. A label he picked is restored whatever `dropOld` says.
     */
    fun settle(filesDir: File, uri: String, dropOld: Boolean = false): Boolean {
        val label = CartLabelPaths.file(filesDir, uri)
        val saved = label.exists()
        if (dropOld && !saved && !CartLabelReset.pickedMarker(stashedLabel(filesDir, uri)).exists()) {
            stashDir(filesDir, uri).deleteRecursively()
        }
        restore(filesDir, uri)
        return saved
    }

    /** Queues a request once per game; the label worker takes it with [poll]. */
    @Synchronized fun enqueue(request: Request): Boolean {
        if (queue.any { it.uri == request.uri }) return false
        return queue.add(request)
    }

    fun poll(): Request? = queue.poll()

    /** An interrupted request goes back to the front of the line (kept simple: the end). */
    @Synchronized fun requeue(request: Request) { enqueue(request) }

    fun pending(): Boolean = queue.isNotEmpty()

    internal fun clearForTest() = queue.clear()
}
