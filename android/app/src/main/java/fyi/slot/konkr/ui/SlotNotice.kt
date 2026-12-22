package fyi.slot.konkr.ui

/*
 * slot's notices (docs/menu-unify/TOASTS.md 4): the kinds, the wire format, the queue and which window shows it.
 * Pure Kotlin, no Android imports, so the rules are tested on the JVM. SlotNoticeBanner draws what this says.
 */

/** TOASTS.md 4.2. The other kinds there (PAGE, ROW, DROP) are not notices. [code] is the wire name. */
internal enum class NoticeKind(val code: String) { FLASH("F"), NOTICE("N"), PROBLEM("E"), PROGRESS("P") }

internal data class Notice(
    val kind: NoticeKind,
    /** Line 1: what happened. */
    val title: String,
    /** Line 2, dimmer: what to do, or what it concerns. */
    val hint: String = "",
    /** A new notice of the same topic replaces this one; "" is no topic. */
    val topic: String = "",
    /**
     * The sender named no kind, so this may be bad news in words [guess] does not know. It waits its turn like a
     * PROBLEM: never dropped as stale, and logged if it is not shown.
     */
    val unsorted: Boolean = false,
    /** News about the player's saves: it waits its turn like [unsorted], however long the notices before it take. */
    val kept: Boolean = false,
) {
    /** Must not be lost to a rule meant for confirmations. */
    val mustShow: Boolean get() = kind == NoticeKind.PROBLEM || unsorted || kept

    /** How long it stays. PROGRESS: the safety limit, its result replaces it first. */
    val durationMs: Long
        get() {
            val read = (1500L + 55L * (title.length + hint.length)).coerceIn(2500L, 6000L)
            return when (kind) {
                NoticeKind.FLASH -> 1600L
                NoticeKind.NOTICE -> read
                NoticeKind.PROBLEM -> maxOf(read, 5000L)
                NoticeKind.PROGRESS -> 60_000L
            }
        }

    fun sameText(other: Notice): Boolean = title == other.title && hint == other.hint

    companion object {
        /** Between the wire fields: kind, topic, title, hint (TOASTS.md 4.5, sent by the Rust side). */
        const val SEPARATOR = '\u001f'
        /** The wire kind of a NOTICE that is [kept]. */
        const val KEPT = "K"
        /** The wire kind of a PROBLEM that is [kept]: when too much waits, the other problems give way first. */
        const val KEPT_PROBLEM = "EK"

        private val NEEDS_ACTION = listOf(
            "can't", "cannot", "couldn't", "failed", "unavailable",
            "paused", "mismatch", "needs", "check", "retry",
            // Losses the old list let pass as plain news.
            "went wrong", "didn't", "could not", "not synced", "may not have", "need your choice", "last error",
        )
        /** Bad news even when it ends in dots (a cut-short reason, or "trying again..."). */
        private val FAILED = listOf("can't", "cannot", "couldn't", "could not", "failed", "went wrong", "didn't")

        /** [wire] is `kind␟topic␟title␟hint`; anything else is a plain text, read by [guess]. */
        fun parse(wire: String, rewrite: (String) -> String = { it }): Notice {
            val parts = wire.split(SEPARATOR)
            if (parts.size == 4 && parts[2].isNotBlank()) {
                val kept = parts[0] == KEPT || parts[0] == KEPT_PROBLEM
                val code = when (parts[0]) {
                    KEPT -> NoticeKind.NOTICE.code
                    KEPT_PROBLEM -> NoticeKind.PROBLEM.code
                    else -> parts[0]
                }
                val kind = NoticeKind.values().firstOrNull { it.code == code }
                if (kind != null) {
                    return Notice(kind, rewrite(parts[2]), if (parts[3].isBlank()) "" else rewrite(parts[3]), parts[1],
                        kept = kept)
                }
            }
            return guess(rewrite(if (parts.size == 1) wire else parts.filter { it.isNotBlank() }.joinToString(" ")))
        }

        /**
         * A text whose sender names no kind: the words decide, as the message poll did. "Checking the server..."
         * is work starting, not a problem. A second line (a cause under a sentence) becomes the hint.
         */
        fun guess(text: String): Notice {
            val whole = text.trim()
            val started = (whole.endsWith("...") || whole.endsWith("…")) &&
                FAILED.none { whole.contains(it, ignoreCase = true) }
            val problem = !started && NEEDS_ACTION.any { whole.contains(it, ignoreCase = true) }
            return Notice(
                if (problem) NoticeKind.PROBLEM else NoticeKind.NOTICE,
                whole.substringBefore('\n').trim(),
                whole.substringAfter('\n', "").trim(),
                unsorted = !problem && !started,
            )
        }
    }
}

/**
 * One notice on screen, at most [MAX_WAITING] waiting (TOASTS.md 4.3). Progress is a state, not an entry of
 * that line: it shows while nothing else does, and ends when a notice of its topic arrives, when [clear]ed,
 * or after its safety limit. The caller gives the time (milliseconds, any monotonic clock).
 */
internal class NoticeQueue(var log: (String) -> Unit = {}) {
    private class Entry(val notice: Notice, val arrived: Long) {
        var until = 0L
    }

    private var current: Entry? = null
    private val waiting = ArrayList<Entry>()
    private val progress = ArrayList<Entry>()
    private var front = false
    private var hiddenSince = 0L
    /** When the last one showing went: the ones behind it could not have been shown sooner. */
    private var freeSince = 0L

    @Synchronized
    fun post(notice: Notice, now: Long) {
        if (!front && notice.kind == NoticeKind.PROBLEM) {
            log("Notice while slot is not in front: ${notice.title} ${notice.hint}".trim())
        }
        expire(now)
        val entry = Entry(notice, now)
        if (notice.kind == NoticeKind.PROGRESS) postProgress(entry, now) else postMessage(entry, now)
        promote(now)
    }

    private fun postProgress(entry: Entry, now: Long) {
        val topic = entry.notice.topic.ifEmpty { "progress" }
        progress.removeAll { it.notice.topic.ifEmpty { "progress" } == topic }
        entry.until = now + entry.notice.durationMs
        progress.add(entry)
        if (progress.size > MAX_WAITING) progress.removeAt(0)
        // The job started again: its last result is out of date.
        if (current?.notice?.topic == topic) end(now)
        waiting.removeAll { it.notice.topic == topic }
    }

    private fun postMessage(entry: Entry, now: Long) {
        val notice = entry.notice
        if (notice.topic.isNotEmpty()) {
            progress.removeAll { it.notice.topic == notice.topic }
            if (current?.notice?.topic == notice.topic) {
                waiting.removeAll { it.notice.topic == notice.topic }
                replaceCurrent(entry, now)
                return
            }
            val at = waiting.indexOfFirst { it.notice.topic == notice.topic }
            if (at >= 0) {
                waiting[at] = entry
                return
            }
        }
        if (current?.notice?.sameText(notice) == true) {
            replaceCurrent(entry, now)
            return
        }
        val same = waiting.indexOfFirst { it.notice.sameText(notice) }
        if (same >= 0) {
            waiting[same] = entry
            return
        }
        waiting.add(entry)
        if (waiting.size > MAX_WAITING) {
            var at = waiting.indexOfFirst { !it.notice.mustShow }
            if (at < 0) at = waiting.indexOfFirst { it.notice.kind != NoticeKind.PROBLEM }
            if (at < 0) at = waiting.indexOfFirst { !it.notice.kept }
            val dropped = waiting.removeAt(if (at >= 0) at else 0)
            if (dropped.notice.mustShow) logDropped(dropped)
        }
    }

    /** At once; out of sight it goes to the head of the line, so its time starts when it can be read. */
    private fun replaceCurrent(entry: Entry, now: Long) {
        if (front) {
            entry.until = now + entry.notice.durationMs
            current = entry
        } else {
            end(now)
            waiting.add(0, entry)
        }
    }

    private fun end(at: Long) {
        current = null
        freeSince = at
    }

    /** The work of [topic] ended with nothing to say (its result is a page). */
    @Synchronized
    fun clear(topic: String) {
        progress.removeAll { it.notice.topic.ifEmpty { "progress" } == topic }
    }

    /** Whether a slot window can show a notice now. */
    @Synchronized
    fun setFront(value: Boolean, now: Long) {
        if (value == front) return
        front = value
        if (!value) {
            hiddenSince = now
            expire(now)
            // Its time would run out unseen: it starts again when a window is back.
            current?.takeIf { it.notice.mustShow }?.let {
                end(now)
                waiting.add(0, it)
            }
            return
        }
        // A PROBLEM waits however long slot was away, until it has been seen. A text with no kind and kept news get old.
        val old = waiting.filter {
            it.notice.kind != NoticeKind.PROBLEM && it.notice.mustShow &&
                now - maxOf(it.arrived, hiddenSince) > HIDDEN_KEEP_MS
        }
        old.forEach(::logDropped)
        waiting.removeAll(old.toSet())
    }

    /** What the front window shows at [now], or null. */
    @Synchronized
    fun advance(now: Long): Notice? {
        expire(now)
        promote(now)
        return if (front) (current ?: progress.lastOrNull())?.notice else null
    }

    /** When what [advance] returned ends by itself, or null. */
    @Synchronized
    fun nextChangeAt(): Long? = if (front) (current ?: progress.lastOrNull())?.until else null

    private fun expire(now: Long) {
        current?.let { if (now >= it.until) end(it.until) }
        progress.removeAll { now >= it.until }
        // Not while another one is showing: a notice takes up to 6 s, and the one behind it is not to blame for that.
        if (current == null) waiting.removeAll { !it.notice.mustShow && now - maxOf(it.arrived, freeSince) > STALE_MS }
    }

    private fun promote(now: Long) {
        if (!front || current != null || waiting.isEmpty()) return
        current = waiting.removeAt(0).also { it.until = now + it.notice.durationMs }
    }

    private fun logDropped(entry: Entry) = log("Notice not shown: ${entry.notice.title} ${entry.notice.hint}".trim())

    companion object {
        const val MAX_WAITING = 3
        /** Out of sight, with nothing showing before it, a confirmation is old news after this. */
        const val STALE_MS = 4000L
        /** A text with no kind, or kept news, that arrived while a picker (say) was in front still shows this soon after. */
        const val HIDDEN_KEEP_MS = 10_000L
    }
}

/**
 * The windows a notice can be drawn in. The front one belongs to the activity resumed last: its newest
 * dialog, else the activity's own window.
 */
internal class NoticeHosts<W : Any, O : Any> {
    private class Host<W, O>(val window: W, val owner: O, val dialog: Boolean)

    private val hosts = ArrayList<Host<W, O>>()
    private val resumed = ArrayList<O>()

    fun add(window: W, owner: O, dialog: Boolean) {
        remove(window)
        hosts.add(Host(window, owner, dialog))
    }

    fun remove(window: W) {
        hosts.removeAll { it.window == window }
    }

    fun resumed(owner: O) {
        resumed.remove(owner)
        resumed.add(owner)
    }

    fun paused(owner: O) {
        resumed.remove(owner)
    }

    fun destroyed(owner: O) {
        resumed.remove(owner)
        hosts.removeAll { it.owner == owner }
    }

    /** Whether [owner] has a dialog other than [window]: under it, or opened as it closed. */
    fun hasOtherDialog(owner: O, window: W): Boolean =
        hosts.any { it.dialog && it.owner == owner && it.window != window }

    fun front(): W? {
        for (owner in resumed.asReversed()) {
            val own = hosts.filter { it.owner == owner }
            val host = own.lastOrNull { it.dialog } ?: own.lastOrNull()
            if (host != null) return host.window
        }
        return null
    }
}

/** The app's one queue. Any thread may post; the banner follows on the main thread. */
internal object SlotNotice {
    val queue = NoticeQueue()

    /** The wording policy every message passes (SlotToast.userMessage). */
    @Volatile var rewrite: (String) -> String = { it }
    @Volatile var clock: () -> Long = { System.nanoTime() / 1_000_000L }
    @Volatile var onChange: (() -> Unit)? = null

    /** A plain text, or the wire form ([Notice.parse]). */
    fun show(text: String) = post(Notice.parse(text, rewrite))

    fun post(notice: Notice) {
        queue.post(notice, clock())
        onChange?.invoke()
    }

    fun clear(topic: String) {
        queue.clear(topic)
        onChange?.invoke()
    }
}
