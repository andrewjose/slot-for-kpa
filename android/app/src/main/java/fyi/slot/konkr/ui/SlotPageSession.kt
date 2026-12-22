package fyi.slot.konkr.ui

/*
 * How a slot page window is moved about: the cursor, the six-row scroll, the levels B goes back through and what
 * each key does. Pure Kotlin; SlotPageHost is its Android surface and a test can be another.
 */

internal object SlotPageRules {
    /** Rows on screen, as `controls::VISIBLE_ROWS`. */
    const val VISIBLE = 6

    /** The first row shown, exactly `controls::scroll_offset`. */
    fun scrollOffset(selected: Int, rows: Int): Int =
        minOf((selected - 2).coerceAtLeast(0), (rows - VISIBLE).coerceAtLeast(0))

    /** Where the first row's top is (canvas pixels): centred as `settings_row_top`, under the note if there is one. */
    fun rowsTop(rows: Int, hasNote: Boolean): Int =
        maxOf((480 - SlotSkin.ROW_PITCH * rows.coerceAtMost(VISIBLE)) / 2, if (hasNote) NOTE_BOTTOM else 0)

    /** The note's two lines end here. */
    const val NOTE_BOTTOM = 112
}

/** Where the cursor is: a row index (-1: none) and the first row shown. */
internal data class PageCursor(val selected: Int, val offset: Int) {
    fun row(content: PageContent): PageRow? = content.rows.getOrNull(selected)?.takeIf { it.selectable }

    /**
     * Up (-1) or down (1), round the ends, past rows that can't be chosen. Lines above the first row that can, or
     * below the last, are scrolled into view before the cursor goes round.
     */
    fun moved(content: PageContent, delta: Int): PageCursor {
        val rows = content.rows
        val max = (rows.size - SlotPageRules.VISIBLE).coerceAtLeast(0)
        val choices = rows.indices.filter { rows[it].selectable }
        if (choices.isEmpty()) return PageCursor(-1, (offset + delta).coerceIn(0, max))
        // A flowing page is scrolled by its view (SlotPageView.nudge): its rows have no fixed height.
        if (!content.flowing && delta < 0 && selected == choices.first() && offset > 0) return copy(offset = offset - 1)
        if (!content.flowing && delta > 0 && selected == choices.last() && offset < max) return copy(offset = offset + 1)
        val at = choices.indexOf(selected)
        val next = when {
            at >= 0 -> choices[(at + delta + choices.size) % choices.size]
            delta > 0 -> choices.first()
            else -> choices.last()
        }
        return at(content, next)
    }

    companion object {
        fun at(content: PageContent, selected: Int): PageCursor {
            val first = content.rows.indexOfFirst { it.selectable }
            val top = selected <= first && selected < SlotPageRules.VISIBLE
            return PageCursor(selected, if (top) 0 else SlotPageRules.scrollOffset(selected, content.rows.size))
        }

        /** A fresh page: its start() row, else the first; never a danger row. */
        fun first(content: PageContent): PageCursor {
            fun safe(row: PageRow) = row.selectable && row.kind != RowKind.DANGER
            var at = content.rows.indexOfFirst { it.key == content.start && safe(it) }
            if (at < 0) at = content.rows.indexOfFirst { safe(it) }
            return at(content, at)
        }

        /** The row with `key` (at `index` if it is still there), else whatever is at `index`, else a fresh start. */
        fun restore(content: PageContent, key: String?, index: Int): PageCursor {
            val rows = content.rows
            var at = if (rows.getOrNull(index)?.key == key) index else rows.indexOfFirst { it.key == key }
            val same = at >= 0
            if (!same) at = index.coerceAtMost(rows.size - 1)
            val row = rows.getOrNull(at)
            // A row that was not chosen by the player is never a danger one.
            if (row == null || !row.selectable || (!same && row.kind == RowKind.DANGER)) return first(content)
            return at(content, at)
        }
    }
}

/** The row last used on each menu, for as long as the app runs. */
internal object SlotPageMemory {
    private val rows = HashMap<String, Pair<String, Int>>()

    fun remember(content: PageContent, cursor: PageCursor) {
        if (content.question) return
        val row = cursor.row(content) ?: return
        if (row.kind != RowKind.DANGER) rows[content.id] = row.key to cursor.selected
    }

    fun cursorFor(content: PageContent): PageCursor {
        val kept = if (content.question) null else rows[content.id]
        val cursor = kept?.let { PageCursor.restore(content, it.first, it.second) } ?: return PageCursor.first(content)
        return if (cursor.row(content)?.kind == RowKind.DANGER) PageCursor.first(content) else cursor
    }

    fun clear() = rows.clear()
}

/** The keys a page window understands, after Swap Menu A/B. */
internal enum class PageInput { UP, DOWN, LEFT, RIGHT, A, B, X, Y, L1, R1, START }

/** What draws a session's pages. All calls on the UI thread. */
internal interface PageSurface {
    /** Draws `content`, opening the window if it is not up. [newPage]: a different page, not the same one updated. */
    fun render(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean)

    fun dismiss()

    fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit)

    fun failed(error: Exception) {}

    /** Runs `block` on the UI thread: now if this is it. */
    fun onUi(block: () -> Unit) = block()

    /** Now, on the clock of key events (SystemClock.uptimeMillis). */
    fun now(): Long = 0L
}

/**
 * The pages of one window. [onBackedOut] runs once when the player leaves by B (or back()) from the first page,
 * or the window goes away by anything but close(): what an old dialog's "dismissed without a choice" did.
 * [onClosed] runs once every time the window is gone, close() included, before [onBackedOut].
 */
internal class SlotPageSession(
    private val surface: PageSurface,
    /** How long a new page ignores presses on its rows: longer for a page that comes up unasked ([ASK_QUIET_MS]). */
    private val quietMs: Long = QUIET_MS,
    private val onClosed: () -> Unit = {},
    private val onBackedOut: () -> Unit = {},
) : PageNav {
    private class Level(var page: SlotPage, var content: PageContent, var cursor: PageCursor)

    private val levels = ArrayList<Level>()
    /** Counts pages shown and updated, to tell whether a row action already did. */
    private var drawn = 0
    /** Presses made before this are not for what is showing now. */
    private var quietUntil = Long.MIN_VALUE

    val isShowing: Boolean get() = levels.isNotEmpty()
    val currentId: String? get() = levels.lastOrNull()?.content?.id
    val content: PageContent? get() = levels.lastOrNull()?.content
    val cursor: PageCursor? get() = levels.lastOrNull()?.cursor

    private var working = false

    override var busy: Boolean
        get() = working
        set(value) = surface.onUi {
            if (working != value && levels.isNotEmpty()) {
                working = value
                levels.last().let { surface.render(it.content, it.cursor, value, false) }
            }
        }

    override fun isCurrent(page: SlotPage): Boolean = levels.lastOrNull()?.page === page

    override fun open(page: SlotPage) = surface.onUi { build(page)?.let { put(page, it) } }

    private fun put(page: SlotPage, content: PageContent) {
        working = false
        remember()
        val at = levels.indexOfFirst { it.content.id == content.id }
        if (at >= 0) {
            val level = levels[at]
            val before = faceOf(level)
            val same = at == levels.size - 1
            while (levels.size > at + 1) levels.removeAt(levels.size - 1)
            level.cursor = if (content.question) PageCursor.first(content) else keep(level, content)
            level.page = page
            level.content = content
            show(newPage = !same || content.question, changed = faceOf(level) != before)
        } else {
            levels.add(Level(page, content, SlotPageMemory.cursorFor(content)))
            show(newPage = true)
        }
    }

    override fun replace(page: SlotPage) = surface.onUi {
        // Built first: a page that can't be leaves the one showing.
        val content = build(page)
        if (content != null) {
            remember()
            if (levels.isNotEmpty() && levels.last().content.id != page.id) levels.removeAt(levels.size - 1)
            put(page, content)
        } else if (working) {
            // The one showing waited for this one and ignores every key, B too: nothing else would end it.
            clear()
            surface.dismiss()
            onClosed()
            onBackedOut()
        }
    }

    override fun back() = surface.onUi { up() }

    private fun up() {
        if (levels.isEmpty()) return
        working = false
        remember()
        levels.removeAt(levels.size - 1)
        val below = levels.lastOrNull()
        if (below == null) {
            surface.dismiss()
            onClosed()
            onBackedOut()
            return
        }
        // The page below is built again: what happened above it may have changed it.
        build(below.page)?.let { now ->
            below.cursor = keep(below, now)
            below.content = now
        }
        show(newPage = true)
    }

    override fun close() = surface.onUi {
        if (levels.isNotEmpty()) {
            clear()
            surface.dismiss()
            onClosed()
        }
    }

    /** The surface's window went away. Nothing if close() or back() did it. */
    fun dismissed() {
        if (levels.isEmpty()) return
        clear()
        onClosed()
        onBackedOut()
    }

    private fun clear() {
        remember()
        levels.clear()
        working = false
    }

    override fun update() = surface.onUi { refresh() }

    private fun refresh() {
        val level = levels.lastOrNull() ?: return
        val content = build(level.page) ?: return
        val before = faceOf(level)
        level.cursor = keep(level, content)
        level.content = content
        show(newPage = false, changed = faceOf(level) != before)
    }

    override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) =
        surface.onUi {
            val from = levels.lastOrNull()
            if (from != null) surface.prompt(title, initial, secret, hint) {
                // Not for a page that went away under the prompt.
                if (levels.lastOrNull() === from) {
                    onDone(it)
                    update()
                }
            }
        }

    /**
     * One key press, made at `at` ([PageSurface.now]'s clock). A press on a row within [quietMs] of the page (or
     * the row under the cursor) being drawn was meant for what was there before, and does nothing: a double press
     * never answers the question the first one opened. B and the D-pad always count.
     */
    fun key(input: PageInput, at: Long = Long.MAX_VALUE) {
        if (busy) return
        if (at < quietUntil && input in PRESSES) return
        val level = levels.lastOrNull() ?: return
        val content = level.content
        val row = level.cursor.row(content)
        when (input) {
            PageInput.UP, PageInput.DOWN -> {
                level.cursor = level.cursor.moved(content, if (input == PageInput.DOWN) 1 else -1)
                show(newPage = false)
            }
            PageInput.LEFT, PageInput.RIGHT ->
                if (row != null && row.changes) act { row.step(if (input == PageInput.RIGHT) 1 else -1) }
            PageInput.A -> if (row != null) act { row.press(this) }
            PageInput.B -> content.onBack?.let { act { it(this) } } ?: back()
            else -> {
                val extra = content.extras.firstOrNull { it.key.name == input.name }
                val help = content.help
                if (extra != null) act { extra.press(this) }
                else if (input == PageInput.Y && help != null) {
                    open(SlotPage.question(content.id + ".help", content.title) { body(help) })
                }
            }
        }
    }

    /** A tap on row `index`; `top` is the first row then in view (a finger may have scrolled the list). */
    fun tap(index: Int, top: Int = cursor?.offset ?: 0, at: Long = Long.MAX_VALUE) {
        if (busy || at < quietUntil) return
        val level = levels.lastOrNull() ?: return
        val row = level.content.rows.getOrNull(index)?.takeIf { it.selectable } ?: return
        val max = (level.content.rows.size - SlotPageRules.VISIBLE).coerceAtLeast(0)
        level.cursor = PageCursor(index, top.coerceIn(index - SlotPageRules.VISIBLE + 1, index).coerceIn(0, max))
        show(newPage = false)
        act { row.press(this) }
    }

    private fun act(action: () -> Unit) {
        val before = drawn
        action()
        // The action changed state: show it, unless it already drew something itself.
        if (drawn == before) update()
    }

    /** [changed]: another row than before is under the cursor, and not because the player moved it. */
    private fun show(newPage: Boolean, changed: Boolean = false) {
        val level = levels.lastOrNull() ?: return
        drawn++
        surface.render(level.content, level.cursor, busy, newPage)
        if (newPage) quietUntil = surface.now() + quietMs
        else if (changed) quietUntil = maxOf(quietUntil, surface.now() + QUIET_MS)
    }

    /** What a press on the selected row would seem to do. */
    private fun faceOf(level: Level): Pair<String, String>? =
        level.cursor.row(level.content)?.let { it.key to it.label }

    private fun remember() {
        levels.lastOrNull()?.let { SlotPageMemory.remember(it.content, it.cursor) }
    }

    private fun keep(level: Level, content: PageContent): PageCursor {
        val key = level.content.rows.getOrNull(level.cursor.selected)?.key
        // Nothing could be chosen until now (a page that was loading): as if it opened with these rows.
        if (key == null) return SlotPageMemory.cursorFor(content)
        val next = PageCursor.restore(content, key, level.cursor.selected)
        // Lines that were scrolled to stay in view.
        return if (next.selected == level.cursor.selected && content.rows.size == level.content.rows.size)
            next.copy(offset = level.cursor.offset) else next
    }

    private fun build(page: SlotPage): PageContent? = try {
        page.content()
    } catch (e: Exception) {
        surface.failed(e)
        if (levels.isEmpty()) {
            onClosed()
            onBackedOut()
        }
        null
    }

    companion object {
        /** Shorter than anyone presses twice on purpose, longer than a bounce or a double press. */
        const val QUIET_MS = 200L

        /**
         * For a question that comes up by itself a second or two after the A that started a game: an impatient second
         * A must not answer it before it can be read (Andrew, 2026-12-22; the row it starts on stays as it was).
         */
        const val ASK_QUIET_MS = 600L

        private val PRESSES = setOf(PageInput.A, PageInput.X, PageInput.Y, PageInput.L1, PageInput.R1, PageInput.START)
    }
}

/**
 * The answer a worker waits for: the first [give] counts, and once [await] has returned nothing does. [none] is no
 * answer: given up, timed out, interrupted, or the question could not be shown.
 */
internal class OneAnswer<T>(private val none: T) {
    /** Boxed: null may be an answer. */
    private class Given<T>(val answer: T)

    private val done = java.util.concurrent.CountDownLatch(1)
    private val given = java.util.concurrent.atomic.AtomicReference<Given<T>?>(null)

    fun give(answer: T) {
        given.compareAndSet(null, Given(answer))
        done.countDown()
    }

    fun await(timeoutMs: Long): T {
        try {
            done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        give(none)
        return given.get()!!.answer
    }
}
