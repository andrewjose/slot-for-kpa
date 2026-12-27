package fyi.slot.konkr.sync

import fyi.slot.konkr.roms.RemoteScrub
import fyi.slot.konkr.roms.RomLive
import fyi.slot.konkr.roms.RomLiveText
import fyi.slot.konkr.roms.RomQState
import fyi.slot.konkr.roms.RomQueue
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.roms.RomRunState
import fyi.slot.konkr.roms.RomWait
import fyi.slot.konkr.saves.cloud.Reach
import fyi.slot.konkr.saves.cloud.Redact
import fyi.slot.konkr.ui.SlotPage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * Sync Now > DETAILS: what runs now, what is queued and the last sync lines of the log. Read-only and pure: the
 * Android side (sync/android/SyncNowUi.kt) collects the facts from memory, never from a file.
 */

/** A save or save state that is still to be sent ([item]). */
internal data class PendingUpload(val game: String, val item: SyncItem)

/** One line of the log. */
internal data class LogLine(val ms: Long, val text: String)

/** The last [MAX] log lines of cloud and ROM sync, in memory. Thread-safe. Feed it redacted text only. */
internal class LogRing(private val max: Int = MAX) {
    private val lines = ArrayDeque<LogLine>()

    fun add(tag: String?, ms: Long, text: String) {
        if (tag !in TAGS) return
        synchronized(lines) {
            lines.addLast(LogLine(ms, text))
            while (lines.size > max) lines.removeFirst()
        }
    }

    fun newestFirst(): List<LogLine> = synchronized(lines) { lines.toList().asReversed() }

    companion object {
        const val MAX = 15
        val TAGS = setOf("SlotCloud", "SyncKeepAlive", "RomSync", "RomSyncCore", "RomQueueRunner",
            "RomTransferService", "RomSyncJobService", "RomUi", "SlotServerLibrary", "RemoteReport")
    }
}

/** What the page is built from. */
internal data class SyncDetails(
    /** The line of the save or state that moves now ([SyncText.line]), null when none does. */
    val cloudWork: String? = null,
    val checkingRoms: Boolean = false,
    val live: RomLive = RomLive(),
    /** What holds ROM transfers back now. */
    val wait: RomWait? = null,
    val playing: Boolean = false,
    /** Sync Now's own run is going on. */
    val running: Boolean = false,
    /** The transfer queue as it is. */
    val queue: List<RomQueueItem> = emptyList(),
    val uploads: List<PendingUpload> = emptyList(),
    val log: List<LogLine> = emptyList(),
    /** What no line may show: the server, the user, the password. */
    val secrets: List<String> = emptyList(),
    /** The user and the server's name as whole words, however short ("nas"), and its first part ([SyncDetailsText.names]). */
    val names: RemoteScrub? = null,
)

internal object SyncDetailsText {
    const val MAX_QUEUED = 20
    const val MAX_LINE = 100
    const val NOTHING_RUNNING = "Nothing running"
    const val NOTHING_QUEUED = "Nothing queued"
    const val NOTHING_LOGGED = "Nothing logged yet"

    private val ADDRESS = Regex("(?i)\\b(https?|webdavs?|davs?)://\\S*")

    /** A text from the log or from an error, fit to be shown: one line, no secret, no address. */
    fun clean(text: String, secrets: Collection<String>, names: RemoteScrub? = null): String {
        val one = ADDRESS.replace(text.replace('\n', ' ').replace('\r', ' '), Redact.MASK)
        // A name of one or two letters would blank out half of the line.
        val out = Redact.logLine(one, secrets.filter { it.length > 2 })
        return names?.line(out) ?: out
    }

    /** What [SyncDetails.names] is made of. java.net.URI knows no host with an underscore, so that one is cut out by hand. */
    fun names(url: String, user: String): RemoteScrub = RemoteScrub(emptyList(), user, Reach.hostOf(url).ifEmpty {
        url.trim().substringAfter("://").substringBefore('/').substringAfterLast('@').substringBefore(':')
    })

    fun now(d: SyncDetails): List<String> {
        val out = ArrayList<String>()
        d.cloudWork?.let { out.add(it) }
        val live = d.live
        val open = d.queue.any { it.state != RomQState.DONE && it.state != RomQState.FAILED }
        val path = live.path
        when {
            live.state == RomRunState.RUNNING && path != null -> {
                val pct = if (live.total > 0) " \u00b7 " + (live.done * 100 / live.total).coerceIn(0, 100) + "%" else ""
                val of = if (live.count > 0) " (" + live.index + " of " + live.count + ")" else ""
                out.add((if (live.op == "push") "Uploading " else "Downloading ") + name(path) + pct + of)
            }
            open && d.wait != null -> out.add("ROM transfers: " + when (d.wait) {
                RomWait.PAUSED -> "paused"
                RomWait.PLAYING -> "waiting until you eject"
                RomWait.WIFI -> "waiting for Wi-Fi"
                RomWait.CHARGING -> "waiting for the charger"
            })
            // Only the states that no switch explains: a kept "waiting for Wi-Fi" may be over by now.
            live.state == RomRunState.ERROR || (open && (live.state == RomRunState.OFFLINE || live.state == RomRunState.WAITING_SERVER)) ->
                out.add(clean(RomLiveText.notification(live.copy(path = null)), d.secrets, d.names))
            d.checkingRoms -> out.add("Checking ROMs")
            open -> out.add("ROM transfers: waiting")
        }
        if (d.playing && d.cloudWork == null && d.uploads.isNotEmpty()) out.add("Saves: waiting until you eject")
        if (out.isEmpty()) out.add(if (d.running) "Sync Now is running" else NOTHING_RUNNING)
        return out
    }

    /** Everything queued, one line each: saves and states first, then ROM transfers, the failed ones last. */
    fun queued(d: SyncDetails): List<String> {
        val saves = d.uploads.map { "Upload \u00b7 " + it.game + " (" + it.item.word + ") \u00b7 not sent yet" }
        val moving = if (d.live.state == RomRunState.RUNNING) d.live.path else null
        val roms = d.queue
            // the file that moves is under NOW
            .filter { it.state != RomQState.DONE && !(it.state == RomQState.RUNNING && it.path == moving) }
            .sortedBy { if (it.state == RomQState.FAILED) 1 else 0 }
            .map { (if (it.isPush) "Upload" else "Download") + " \u00b7 " + name(it.path) + " \u00b7 " + cut(state(it, d)) }
        return saves + roms
    }

    private fun state(i: RomQueueItem, d: SyncDetails): String {
        val error = i.error?.let { clean(it, d.secrets, d.names) }
        return when (i.state) {
            RomQState.QUEUED -> if (i.error == RomQueue.SHEET_WAIT_TEXT) "waiting for its data files" else "waiting"
            RomQState.RUNNING -> "in progress"
            RomQState.PAUSED -> if (error == null) "paused" else "paused: $error"
            RomQState.FAILED -> if (error == null) "failed" else "failed: $error"
            RomQState.DONE -> "done"
        }
    }

    fun recent(d: SyncDetails, time: (Long) -> String = ::clock): List<String> =
        d.log.map { time(it.ms) + " " + cut(clean(it.text, d.secrets, d.names)) }

    fun body(d: SyncDetails, time: (Long) -> String = ::clock): String {
        val queued = queued(d)
        val more = queued.size - MAX_QUEUED
        val out = ArrayList<String>()
        out.add("NOW")
        out.addAll(now(d))
        out.add("")
        out.add(if (queued.isEmpty()) "QUEUED" else "QUEUED (" + queued.size + ")")
        if (queued.isEmpty()) out.add(NOTHING_QUEUED) else out.addAll(queued.take(MAX_QUEUED))
        if (more > 0) out.add("and $more more")
        out.add("")
        out.add("RECENT")
        val recent = recent(d, time)
        if (recent.isEmpty()) out.add(NOTHING_LOGGED) else out.addAll(recent)
        return out.joinToString("\n")
    }

    private fun clock(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(ms))

    private fun name(path: String): String = path.substringAfterLast('/')

    private fun cut(text: String): String = if (text.length <= MAX_LINE) text else text.take(MAX_LINE - 1).trimEnd() + "\u2026"
}

/** No rows: up and down scroll the text, B goes back. */
internal object SyncDetailsPage {
    const val ID = "sync-details"

    fun page(facts: () -> SyncDetails) = SlotPage.question(ID, "SYNC DETAILS") {
        body(SyncDetailsText.body(facts()))
    }
}
