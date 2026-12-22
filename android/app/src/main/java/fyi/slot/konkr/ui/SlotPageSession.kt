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
        if (delta < 0 && selected == choices.first() && offset > 0) return copy(offset = offset - 1)
        if (delta > 0 && selected == choices.last() && offset < max) return copy(offset = offset + 1)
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

    fun prompt(title: String, initial: String, secret: Boolean, onDone: (String) -> Unit)

    fun failed(error: Exception) {}
}

/**
 * The pages of one window. [onBackedOut] runs once when the player leaves by B (or back()) from the first page,
 * or the window goes away by anything but close(): what an old dialog's "dismissed without a choice" did.
 */
internal class SlotPageSession(
    private val surface: PageSurface,
    private val onBackedOut: () -> Unit = {},
) : PageNav {
    private class Level(var page: SlotPage, var content: PageContent, var cursor: PageCursor)

    private val levels = ArrayList<Level>()
    /** Counts pages shown and updated, to tell whether a row action already did. */
    private var drawn = 0

    val isShowing: Boolean get() = levels.isNotEmpty()
    val currentId: String? get() = levels.lastOrNull()?.content?.id
    val content: PageContent? get() = levels.lastOrNull()?.content
    val cursor: PageCursor? get() = levels.lastOrNull()?.cursor

    override var busy: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            levels.lastOrNull()?.let { surface.render(it.content, it.cursor, value, false) }
        }

    override fun open(page: SlotPage) {
        val content = build(page) ?: return
        remember()
        val at = levels.indexOfFirst { it.content.id == content.id }
        if (at >= 0) {
            val level = levels[at]
            val same = at == levels.size - 1
            while (levels.size > at + 1) levels.removeAt(levels.size - 1)
            level.cursor = if (content.question) PageCursor.first(content) else keep(level, content)
            level.page = page
            level.content = content
            show(newPage = !same || content.question)
        } else {
            levels.add(Level(page, content, SlotPageMemory.cursorFor(content)))
            show(newPage = true)
        }
    }

    override fun replace(page: SlotPage) {
        remember()
        if (levels.isNotEmpty() && levels.last().content.id != page.id) levels.removeAt(levels.size - 1)
        open(page)
    }

    override fun back() {
        if (levels.isEmpty()) return
        remember()
        levels.removeAt(levels.size - 1)
        val below = levels.lastOrNull()
        if (below == null) {
            busy = false
            surface.dismiss()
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

    override fun close() {
        if (levels.isEmpty()) return
        remember()
        levels.clear()
        busy = false
        surface.dismiss()
    }

    /** The surface's window went away. Nothing if close() or back() did it. */
    fun dismissed() {
        if (levels.isEmpty()) return
        remember()
        levels.clear()
        busy = false
        onBackedOut()
    }

    override fun update() {
        val level = levels.lastOrNull() ?: return
        val content = build(level.page) ?: return
        level.cursor = keep(level, content)
        level.content = content
        show(newPage = false)
    }

    override fun prompt(title: String, initial: String, secret: Boolean, onDone: (String) -> Unit) {
        surface.prompt(title, initial, secret) {
            onDone(it)
            update()
        }
    }

    /** One key press. */
    fun key(input: PageInput) {
        if (busy) return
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

    /** A tap on row `index`. */
    fun tap(index: Int) {
        if (busy) return
        val level = levels.lastOrNull() ?: return
        val row = level.content.rows.getOrNull(index)?.takeIf { it.selectable } ?: return
        level.cursor = PageCursor(index, level.cursor.offset)
        show(newPage = false)
        act { row.press(this) }
    }

    private fun act(action: () -> Unit) {
        val before = drawn
        action()
        // The action changed state: show it, unless it already drew something itself.
        if (drawn == before) update()
    }

    private fun show(newPage: Boolean) {
        val level = levels.lastOrNull() ?: return
        drawn++
        surface.render(level.content, level.cursor, busy, newPage)
    }

    private fun remember() {
        levels.lastOrNull()?.let { SlotPageMemory.remember(it.content, it.cursor) }
    }

    private fun keep(level: Level, content: PageContent): PageCursor {
        val key = level.content.rows.getOrNull(level.cursor.selected)?.key
        if (key == null) return PageCursor.first(content)
        val next = PageCursor.restore(content, key, level.cursor.selected)
        // Lines that were scrolled to stay in view.
        return if (next.selected == level.cursor.selected && content.rows.size == level.content.rows.size)
            next.copy(offset = level.cursor.offset) else next
    }

    private fun build(page: SlotPage): PageContent? = try {
        page.content()
    } catch (e: Exception) {
        surface.failed(e)
        if (levels.isEmpty()) onBackedOut()
        null
    }
}
