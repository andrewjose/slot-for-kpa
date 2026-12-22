package fyi.slot.konkr.sync

import fyi.slot.konkr.roms.RomLive
import fyi.slot.konkr.roms.RomLiveText
import fyi.slot.konkr.roms.RomRunState

/**
 * What slot is syncing right now, and the one line that says it (spec T6 "Words", T8). Pure: the Cloud Saves page,
 * the ROM Sync page and the notification all read it, so they cannot disagree. Whoever does a piece of work calls
 * [SyncBoard.begin], keeps the token and calls [SyncBoard.Token.end] in a `finally`.
 */
internal enum class SyncSource { CLOUD, ROM }

internal enum class SyncItem(val word: String) { SAVE("save"), STATE("save state") }

/** One piece of work. [rank] is the notification's order when several run: the lowest wins (T8). */
internal sealed class SyncWork(val source: SyncSource, val rank: Int) {
    data class Upload(val game: String, val item: SyncItem) : SyncWork(SyncSource.CLOUD, 0)
    data class Download(val game: String, val item: SyncItem) :
        SyncWork(SyncSource.CLOUD, if (item == SyncItem.SAVE) 1 else 2)
    /** The server is being listed for newer saves or states. */
    object Listing : SyncWork(SyncSource.CLOUD, 3)
    /** A ROM transfer, running or held back; make it with [SyncWork.rom]. [permille] is null without a bar. */
    data class RomTransfer(val head: String, val game: String?, val permille: Int?, val upload: Boolean) :
        SyncWork(SyncSource.ROM, 4)
    object RomCheck : SyncWork(SyncSource.ROM, 5)
    object WaitingForConnection : SyncWork(SyncSource.CLOUD, 6)
    object WaitingForEject : SyncWork(SyncSource.CLOUD, 7)

    companion object {
        /** `Downloading 3 of 12 · <Game>`, in [RomLiveText]'s words. */
        fun rom(live: RomLive): RomTransfer = RomTransfer(
            head = RomLiveText.notification(live.copy(path = null)),
            game = live.path?.substringAfterLast('/')?.substringBeforeLast('.'),
            permille = if (live.state == RomRunState.RUNNING && live.total > 0) {
                (live.done * 1000L / live.total).toInt().coerceIn(0, 1000)
            } else {
                null
            },
            upload = live.op == "push",
        )
    }
}

/** The words. Every line is at most [MAX] characters; a long one loses the end of the game name first. */
internal object SyncText {
    const val MAX = 48
    const val UP_TO_DATE = "Everything is up to date"
    const val NOT_SENT = "Not sent yet: press Sync Now"
    /** The notification while it is held and nothing has said what it does (between two tries). */
    const val HELD = "Syncing saves"

    fun line(work: SyncWork): String = when (work) {
        is SyncWork.Upload -> named("Sending ", work.game, " (" + work.item.word + ")", "Sending a " + work.item.word)
        is SyncWork.Download -> named("Getting ", work.game, " (" + work.item.word + ")", "Getting a " + work.item.word)
        is SyncWork.RomTransfer -> {
            val game = work.game
            if (game.isNullOrEmpty()) cut(work.head, MAX) else named(work.head + " · ", game, "", work.head)
        }
        SyncWork.Listing -> "Checking for newer saves"
        SyncWork.RomCheck -> "Checking ROMs"
        SyncWork.WaitingForConnection -> "Waiting for a connection"
        SyncWork.WaitingForEject -> "Waiting until you eject"
    }

    /** The line when nothing is registered. [manualUnsent]: Manual, and something changed here since Sync Now. */
    fun idle(manualUnsent: Boolean): String = if (manualUnsent) NOT_SENT else UP_TO_DATE

    private fun named(before: String, game: String, after: String, unnamed: String): String {
        if (game.isBlank()) return cut(unnamed, MAX)
        val room = MAX - before.length - after.length
        // A head so long that no name fits (a long ROM error): the head alone.
        return if (room < 2) cut(unnamed, MAX) else before + cut(game, room) + after
    }

    /** [text] in at most [max] characters, ending in `…` when cut, never between the halves of a surrogate pair. */
    private fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        var end = max - 1
        if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end).trimEnd() + "…"
    }
}

/** The work that runs now. Thread-safe. */
internal open class SyncBoard {
    inner class Token internal constructor() {
        /** Replaces the work (ROM progress, the next game of a run). Nothing after [end]. */
        fun update(work: SyncWork) {
            synchronized(active) { if (active.containsKey(this)) active[this] = work else return }
            changed()
        }

        fun end() {
            synchronized(active) { if (active.remove(this) == null) return }
            changed()
        }
    }

    private val active = LinkedHashMap<Token, SyncWork>()

    /** Called after every change, on the thread that made it. The notifier sets it. */
    @Volatile var onChange: (() -> Unit)? = null

    fun begin(work: SyncWork): Token {
        val token = Token()
        synchronized(active) { active[token] = work }
        changed()
        return token
    }

    /** The work that counts, of one [source] or of all: lowest rank, then the one begun last. */
    fun current(source: SyncSource? = null): SyncWork? = synchronized(active) {
        var best: SyncWork? = null
        for (work in active.values) {
            if (source != null && work.source != source) continue
            val b = best
            if (b == null || work.rank <= b.rank) best = work
        }
        best
    }

    /** The `NOW` row of a page: its own source's work, else the idle words. */
    fun line(source: SyncSource, manualUnsent: Boolean = false): String =
        current(source)?.let { SyncText.line(it) } ?: SyncText.idle(manualUnsent)

    private fun changed() {
        onChange?.invoke()
    }
}

/** The one board of the process. */
internal object SyncActivity : SyncBoard()
