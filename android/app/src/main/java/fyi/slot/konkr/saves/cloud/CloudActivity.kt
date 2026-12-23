package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.sync.SyncBoard
import fyi.slot.konkr.sync.SyncItem
import fyi.slot.konkr.sync.SyncText
import fyi.slot.konkr.sync.SyncWork
import java.io.File

/**
 * Says on [board] what each transfer of the cloud sync moves, for the NOW row and the notification (T6, T8). It sits
 * under both engines, so nothing they send or get can be left out. Descriptions, pictures, old copies and
 * announcements are part of the save or state they belong to and are not named.
 */
internal class TrackedDav(private val base: WebDavApi, private val board: SyncBoard) : WebDavApi by base {
    override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = TrackedDav(base.withTimeouts(timeouts), board)

    override fun get(path: String, maxBytes: Int): DavResult<DavFile> = during(path, upload = false) { base.get(path, maxBytes) }

    override fun getToFile(path: String, dest: File, maxBytes: Long): DavResult<DavEntry> =
        during(path, upload = false) { base.getToFile(path, dest, maxBytes) }

    override fun put(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> =
        during(path, upload = true) { base.put(path, bytes, condition) }

    override fun putFile(path: String, src: File, condition: PutCondition): DavResult<DavPutResult> =
        during(path, upload = true) { base.putFile(path, src, condition) }

    private inline fun <T> during(path: String, upload: Boolean, request: () -> T): T {
        val (game, item) = named(path) ?: return request()
        val token = board.begin(if (upload) SyncWork.Upload(game, item) else SyncWork.Download(game, item))
        try {
            return request()
        } finally {
            token.end()
        }
    }

    companion object {
        /** The game (save name) and kind of the file at [path], or null for a file that is not a save or a state itself. */
        fun named(path: String): Pair<String, SyncItem>? {
            val parts = path.trim('/').split('/')
            if (parts.firstOrNull() != CloudLayout.ROOT) return null
            val name = parts.last()
            return when {
                parts.size == 4 && parts[1] == StateLayout.DIR ->
                    (StateLayout.stemOf(name) ?: ManualLayout.stemOf(name))?.let { it to SyncItem.STATE }
                parts.size == 3 && !parts[1].startsWith("_") ->
                    fyi.slot.konkr.saves.SaveKinds.parseName(name)?.let { it.stem to SyncItem.SAVE }
                else -> null
            }
        }
    }
}

/** The NOW row of the Cloud Saves page. It never says that everything is up to date while the icon says otherwise. */
internal object CloudNow {
    /**
     * [work]: the line of what runs now ([SyncText.line]), null when nothing does. [cause]: of an UNREACHABLE icon,
     * when it is known. [playing]: a game is loaded, so nothing moves. [trouble]: [CloudStatusMachine.trouble], which an
     * ATTENTION icon does not show (M7); what waits has a row of its own on the same page.
     */
    fun line(work: String?, icon: CloudIndicator, owed: Owed, cause: ReachCause?, playing: Boolean, trouble: CloudIndicator? = null): String = when {
        work != null -> work
        icon == CloudIndicator.ATTENTION && trouble != null -> line(null, trouble, owed, cause, playing)
        icon == CloudIndicator.HIDDEN -> "Not synced yet"
        icon == CloudIndicator.UNREACHABLE -> when (cause) {
            ReachCause.NO_NETWORK -> SyncText.line(SyncWork.WaitingForConnection)
            ReachCause.TAILSCALE_DOWN -> "Tailscale isn't connected"
            ReachCause.SERVER_SILENT -> "The server isn't answering"
            null -> "The server can't be reached"
        }
        icon == CloudIndicator.ERROR -> "The last sync had errors: see Help"
        playing && owed.byItself > 0 -> SyncText.line(SyncWork.WaitingForEject)
        icon == CloudIndicator.ATTENTION -> "${owed.waiting.size.coerceAtLeast(1)} waiting for you"
        icon == CloudIndicator.SYNCING -> if (owed.expected) "Waiting for another device to send" else "Syncing again soon"
        icon == CloudIndicator.NOT_SENT -> if (owed.notSent) SyncText.idle(manualUnsent = true) else "The last sync did not finish"
        else -> SyncText.idle(manualUnsent = false)
    }
}
