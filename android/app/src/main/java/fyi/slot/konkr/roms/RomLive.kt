package fyi.slot.konkr.roms

/** A copy of what the transfer thread is doing right now; the status icon, the page and the notification read it. */
internal data class RomLive(
    val state: RomRunState = RomRunState.IDLE,
    val reason: String? = null,
    val path: String? = null,
    val op: String? = null,
    val done: Long = 0L,
    val total: Long = 0L,
    /** 1-based position of the current file among the files of this run, and how many there are. */
    val index: Int = 0,
    val count: Int = 0,
    /** A failure happened since the Transfers page was last opened (the status icon's cross). */
    val failedSinceOpened: Boolean = false,
)

/** Thread-safe holder: the transfer thread writes, the UI thread reads. */
internal class RomLiveState {
    @Volatile private var live = RomLive()
    fun get(): RomLive = live
    fun update(change: (RomLive) -> RomLive) { synchronized(this) { live = change(live) } }
}

/** Text for the notification and the status line (40-app.md 6.2, 3). */
internal object RomLiveText {
    private fun name(path: String): String = path.substringAfterLast('/').substringBeforeLast('.')

    /** `Downloading 3 of 12 · Fear Effect (Disc 2) · 54%`. */
    fun notification(l: RomLive): String {
        val pct = if (l.total > 0) (l.done * 100 / l.total).toInt().coerceIn(0, 100) else 0
        val head = when (l.state) {
            RomRunState.PAUSED -> "Paused"
            RomRunState.PLAYING -> "Paused while you play"
            RomRunState.WAITING_WIFI -> "Waiting for Wi-Fi"
            RomRunState.WAITING_CHARGE -> "Waiting for the charger"
            RomRunState.OFFLINE -> "Server unreachable, trying again"
            RomRunState.WAITING_SERVER -> "Server busy, trying again"
            RomRunState.ERROR -> l.reason ?: "Stopped"
            RomRunState.IDLE -> "Done"
            RomRunState.RUNNING -> (if (l.op == "push") "Uploading" else "Downloading") + (if (l.count > 0) " ${l.index} of ${l.count}" else "")
        }
        val p = l.path ?: return head
        return if (l.state == RomRunState.RUNNING) head + " · " + name(p) + " · " + pct + "%" else head + " · " + name(p)
    }
}

/**
 * Keeps the local sync index (30-operations.md 5) and removed-here (8.1) in step with finished transfers: a finished
 * download or upload records its hash as the base, so the next plan sees the file as SAME and never as a conflict. An
 * explicit get of a removed path forgets the removal ("Explicit get wins"). Only items the engine finished are
 * recorded (an upload is finished only after the server confirmed it); a push without a hash is never recorded,
 * since a base that is not the server's content would make the file look "no longer on the server" later.
 */
internal class RomIndexRecorder(private val store: RomSyncStore, private val server: String, private val now: () -> Long) {
    fun record(item: RomQueueItem, mtime: Long) {
        if (item.state != RomQState.DONE) return
        if (item.isPush && item.hash == null) return
        val origin = if (item.isPush) "uploaded" else "downloaded"
        val entry = RomIndexEntry(item.path, item.target, item.size, mtime, item.hash, item.hash, origin, RomTime.iso(now()), item.etag)
        // Only this one entry changes, on the current file under the state folder's lock (test4, 7a).
        store.editIndex(server) { it.put(entry); true }
        if (item.isDownload) store.editRemoved { it.forget(item.path) }
    }
}
