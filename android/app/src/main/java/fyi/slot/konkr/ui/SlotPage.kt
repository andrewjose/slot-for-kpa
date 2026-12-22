package fyi.slot.konkr.ui

/*
 * One description of a slot page (docs/menu-unify/SPEC.md 4.3): heading, note line, rows with a value column,
 * legend. Pure Kotlin, no Android imports: a page can be built and driven in a JVM test. SlotPageSession.kt has
 * the rules of moving about; SlotPageView.kt draws; SlotPageHost.kt is what an Activity uses.
 *
 * A page is a *function*, not an object to mutate: the block given to SlotPage.menu / SlotPage.question runs again
 * on every update(), so it reads the current state and the page follows. Keep it cheap (UI thread, no file or
 * network reads): load data first, then show the page.
 *
 *     SlotPage.menu("cloud-options", "CLOUD SAVE OPTIONS") {
 *         toggle("Sync Save States", { prefs.states }, note = "Eject states are copied too") { prefs.states = it }
 *         choice("Sync Timeout", listOf("1 min", "2 min"), { prefs.timeoutIndex }) { prefs.timeoutIndex = it }
 *         nav("Choose Saves", count = waiting) { open(chooser()) }
 *         help("The long explanation.")
 *     }
 */

/** What a row is: it decides what A and left / right do, what the value column shows and the legend. */
internal enum class RowKind(val code: String) {
    ACTION("action"), NAV("nav"), TOGGLE("toggle"), CHOICE("choice"), DANGER("danger"), INFO("info"),
    CARD("card"), TICK("tick"), TEXT("text"), BUSY("busy")
}

/** An extra key a page may name in its legend. A, B and the D-pad are the page's own; Y is taken by help(). */
internal enum class PageKey { X, Y, L1, R1, START }

/**
 * What a row's action may do with the window it is in. On the UI thread; called from another one, it is done there a
 * little later.
 */
internal interface PageNav {
    /**
     * Whether this very [page] is the one showing. What a worker asks (on the UI thread) before it uses its result:
     * the player may have gone back, or opened another page of the same id, while it ran.
     *
     *     val page = copiesPage(state); open(page)
     *     worker { val found = list(); ui { if (isCurrent(page)) { state.copies = found; update() } } }
     */
    fun isCurrent(page: SlotPage): Boolean

    /**
     * Shows `page` in the same window, one level down; B comes back. If a page with its id is already on the way
     * back (or showing), returns to that level and shows `page` there instead, so nothing is stacked twice.
     */
    fun open(page: SlotPage)

    /** Shows `page` in place of this one: B goes where it would have gone from this one. */
    fun replace(page: SlotPage)

    /** One level up, as B. At the first page this closes the window and counts as backing out. */
    fun back()

    /** Closes the window without counting as backing out (before a picker, another surface, or a finished answer). */
    fun close()

    /** Builds the page again: call after state changed behind its back (a worker's result, a timer, a picture). */
    fun update()

    /**
     * While true every key is ignored (B too) and the rows are dimmed. Set it around work that must not be left or
     * started twice, and clear it in a `finally`. It belongs to the page showing: another page starts with it off.
     */
    var busy: Boolean

    /** Text entry over the page. [onDone] gets the text as typed; B gives nothing. The page is updated after it. */
    fun prompt(title: String, initial: String, secret: Boolean, hint: String = "", onDone: (String) -> Unit)
}

/** One row, as built: a snapshot. Make them with [SlotPageBuilder]. */
internal class PageRow(
    val kind: RowKind,
    /** Which row this is across rebuilds (the cursor follows it). Defaults to the label. */
    val key: String,
    val label: String,
    /** The right-hand column; null shows none. */
    val value: String?,
    /** A card's text lines; the first is the bright one. */
    val lines: List<String>,
    /** A card's picture, an android.graphics.Bitmap; null shows none. */
    val picture: Any?,
    /** Shown under the heading while this row is selected, in place of the page's note. */
    val note: String?,
    val enabled: Boolean,
    private val onPress: (PageNav.() -> Unit)?,
    private val onStep: ((Int) -> Unit)?,
) {
    /** The cursor can rest on it. */
    val selectable: Boolean get() = enabled && (onPress != null || onStep != null)

    /** Left / right change its value. */
    val changes: Boolean get() = onStep != null

    /** A (or a tap). */
    fun press(nav: PageNav) {
        if (selectable) onPress?.invoke(nav)
    }

    /** Left (-1) or right (1). */
    fun step(delta: Int) {
        if (selectable) onStep?.invoke(delta)
    }
}

/** An extra key of one page and what it does. */
internal class PageExtra(val key: PageKey, val word: String, val press: PageNav.() -> Unit)

/** One entry of the legend; [key] is "A", "B", a [PageKey] name or [ARROWS]. */
internal data class LegendEntry(val key: String, val word: String) {
    companion object {
        /** The left / right keys. */
        const val ARROWS = "<>"
    }
}

/** A page as built once. */
internal class PageContent(
    val id: String,
    val title: String,
    /** A question, confirmation or result: it never remembers its row. */
    val question: Boolean,
    val note: String?,
    /** What is wrong with what was entered: takes the note's place, on every row, in the error colour. */
    val problem: String?,
    /** Whole paragraphs that scroll with the rows, for wording that must be shown complete. */
    val body: String?,
    val help: String?,
    val rows: List<PageRow>,
    val extras: List<PageExtra>,
    /** The key of the row a fresh showing starts on; null is the first. */
    val start: String?,
    /** B runs this instead of going back. */
    val onBack: (PageNav.() -> Unit)?,
) {
    /** The legend while `row` is selected (null: nothing is). */
    fun legend(row: PageRow?): List<LegendEntry> {
        val out = ArrayList<LegendEntry>()
        val back = LegendEntry("B", "Back")
        when {
            row == null -> out.add(back)
            row.changes -> { out.add(back); out.add(LegendEntry(LegendEntry.ARROWS, "Change")) }
            else -> { out.add(LegendEntry("A", "Select")); out.add(back) }
        }
        extras.forEach { out.add(LegendEntry(it.key.name, it.word)) }
        if (help != null) out.add(LegendEntry(PageKey.Y.name, "Help"))
        return out
    }

    /** The line under the heading while `row` is selected. */
    fun noteFor(row: PageRow?): String? = problem ?: row?.note ?: note

    /** Paragraphs or cards: one scrolling column of uneven heights, not six rows of 52 at a time. */
    val flowing: Boolean get() = body != null || rows.any { it.kind == RowKind.CARD }

    /** Room is kept for the note on every row, so the rows don't move as the cursor does. */
    val hasNote: Boolean get() = note != null || problem != null || rows.any { it.note != null }

    /**
     * What breaks the house rules: the first row a danger one, a row label over [LABEL_CHARS], a note that needs
     * more than two lines of [NOTE_CHARS], two rows the cursor can't tell apart. Tests assert it is empty; debug
     * builds log it.
     */
    fun faults(): List<String> {
        val out = ArrayList<String>()
        if (rows.firstOrNull { it.selectable }?.kind == RowKind.DANGER) out.add("$id: the first row is a danger row")
        rows.filter { it.kind != RowKind.CARD && it.label.length > LABEL_CHARS }
            .forEach { out.add("$id: label over $LABEL_CHARS characters: ${it.label}") }
        rows.filter { it.selectable }.groupBy { it.key }.filter { it.value.size > 1 }.keys
            .forEach { out.add("$id: two rows with the key $it") }
        (listOfNotNull(note, problem) + rows.mapNotNull { it.note }).filter { wrappedLines(it, NOTE_CHARS) > 2 }
            .forEach { out.add("$id: note over two lines: $it") }
        return out
    }

    /**
     * The page as JSON with a fixed key order: what tests compare, and what a renderer outside Kotlin would read.
     * Nothing absent is written; a secret's value is already dots.
     */
    fun toJson(): String {
        val out = StringBuilder()
        val rowsJson = rows.map { row ->
            obj(
                "kind" to str(row.kind.code), "key" to str(row.key), "label" to str(row.label),
                "value" to row.value?.let { str(it) },
                "lines" to row.lines.takeIf { it.isNotEmpty() }?.let { list -> arr(list.map { str(it) }) },
                "picture" to row.picture?.let { "true" },
                "note" to row.note?.let { str(it) },
                "enabled" to if (row.enabled) null else "false",
            )
        }
        val extrasJson = extras.map { obj("key" to str(it.key.name), "word" to str(it.word)) }
        out.append(
            obj(
                "id" to str(id), "title" to str(title), "question" to if (question) "true" else null,
                "note" to note?.let { str(it) }, "problem" to problem?.let { str(it) }, "body" to body?.let { str(it) }, "help" to help?.let { str(it) },
                "start" to start?.let { str(it) }, "rows" to arr(rowsJson),
                "keys" to extrasJson.takeIf { it.isNotEmpty() }?.let { arr(it) },
            ),
        )
        return out.toString()
    }

    companion object {
        const val LABEL_CHARS = 28
        const val NOTE_CHARS = 48

        /** Lines `text` needs at `width` characters, broken at spaces. */
        fun wrappedLines(text: String, width: Int): Int = text.split('\n').sumOf { paragraph ->
            var lines = 1
            var used = 0
            for (word in paragraph.split(' ')) {
                if (used == 0) used = word.length
                else if (used + 1 + word.length <= width) used += 1 + word.length
                else { lines++; used = word.length }
                while (used > width) { lines++; used -= width }
            }
            lines
        }

        private fun obj(vararg fields: Pair<String, String?>): String =
            fields.filter { it.second != null }.joinToString(",", "{", "}") { str(it.first) + ":" + it.second }

        private fun arr(items: List<String>): String = items.joinToString(",", "[", "]")

        private fun str(text: String): String = buildString {
            append('"')
            for (c in text) when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c == '\n' -> append("\\n")
                c < ' ' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> append(c)
            }
            append('"')
        }
    }
}

/** A page: an id, a title and how to build it. See the file comment. */
internal class SlotPage private constructor(
    /** Names the page: cursor memory, and [PageNav.open] finding a level to return to. */
    val id: String,
    val title: String,
    val question: Boolean,
    private val build: SlotPageBuilder.() -> Unit,
) {
    fun content(): PageContent = SlotPageBuilder().apply(build).content(this)

    fun toJson(): String = content().toJson()

    companion object {
        /** A menu: shown again under the same id, it starts on the row last used (never a danger row). */
        fun menu(id: String, title: String, build: SlotPageBuilder.() -> Unit) = SlotPage(id, title, false, build)

        /**
         * A question, confirmation, conflict or result: every showing starts on the first row (or start()), so an
         * earlier answer never preselects the next one. Put the safe answer first.
         */
        fun question(id: String, title: String, build: SlotPageBuilder.() -> Unit) = SlotPage(id, title, true, build)
    }
}

/**
 * The rows and texts of a page, in the order shown. `key` defaults to the label: give one when the label changes
 * with the state (Pause / Resume) so the cursor stays on it. After any row action the page is built again.
 */
internal class SlotPageBuilder {
    private var note: String? = null
    private var problem: String? = null
    private var body: String? = null
    private var help: String? = null
    private var start: String? = null
    private var onBack: (PageNav.() -> Unit)? = null
    private val rows = ArrayList<PageRow>()
    private val extras = ArrayList<PageExtra>()

    /** One line under the heading, at most two of [PageContent.NOTE_CHARS] characters. */
    fun note(text: String) { note = text.ifBlank { null } }

    /**
     * What is wrong with what was entered ("Enter the user."), in place of the note while there is one. Keep it in
     * your state and clear it when the player changes something.
     */
    fun problem(text: String?) { problem = text?.ifBlank { null } }

    /** A paragraph of any length above the rows, scrolling with them. For wording that may not be shortened. */
    fun body(text: String) { body = text.ifBlank { null } }

    /** Adds "Y Help": a page of this text. */
    fun help(text: String) { help = text.ifBlank { null } }

    /** The row (by key) a fresh showing starts on, when the first is not the right one. */
    fun start(key: String) { start = key }

    /** B runs this instead of going back; call back() in it to go back after all. */
    fun onBack(action: PageNav.() -> Unit) { onBack = action }

    /**
     * A runs [press]; [value] shows on the right. The page stays, so a second A runs it again: leave the page
     * (close, open, replace) or set busy before handing work to a thread.
     */
    fun action(label: String, value: String? = null, key: String = label, note: String? = null,
               enabled: Boolean = true, press: PageNav.() -> Unit) =
        add(RowKind.ACTION, key, label, value = value, note = note, enabled = enabled, press = press)

    /** A opens a sub-page (call open() in [press]); [count], or a [value] in words, shows on the right. */
    fun nav(label: String, count: Int? = null, value: String? = count?.toString(), key: String = label,
            note: String? = null, enabled: Boolean = true, press: PageNav.() -> Unit) =
        add(RowKind.NAV, key, label, value = value, note = note, enabled = enabled, press = press)

    /** ON / OFF; A, left and right flip it. */
    fun toggle(label: String, get: () -> Boolean, key: String = label, note: String? = null, enabled: Boolean = true,
               set: (Boolean) -> Unit) {
        val on = get()
        add(RowKind.TOGGLE, key, label, value = if (on) "On" else "Off", note = note, enabled = enabled,
            press = { set(!on) }, step = { set(!on) })
    }

    /**
     * One of [values]; [get] and [set] are its index. Left and right step (round the ends), A takes the next.
     * What [set] starts, it starts for every value stepped over.
     * A [note] that explains the current value is just a string built from it.
     */
    fun choice(label: String, values: List<String>, get: () -> Int, key: String = label, note: String? = null,
               enabled: Boolean = true, set: (Int) -> Unit) {
        require(values.isNotEmpty()) { "choice $label has no values" }
        val at = get().coerceIn(0, values.size - 1)
        val step = { delta: Int -> set((at + delta + values.size) % values.size) }
        add(RowKind.CHOICE, key, label, value = values[at], note = note, enabled = enabled,
            press = { step(1) }, step = step)
    }

    /** An action that destroys something. Never the first row. */
    fun danger(label: String, key: String = label, note: String? = null, enabled: Boolean = true,
               press: PageNav.() -> Unit) =
        add(RowKind.DANGER, key, label, note = note, enabled = enabled, press = press)

    /** A line the cursor skips. It is one line, shrunk to fit: use body() for sentences. */
    fun info(label: String, value: String? = null, key: String = label) =
        add(RowKind.INFO, key, label, value = value)

    /**
     * A conflict or list card: [lines] (the first bright) and an optional [picture] (a Bitmap). Without [press] the
     * cursor skips it. A picture that arrives late: keep it in your state and call update().
     */
    fun card(lines: List<String>, picture: Any? = null, key: String = lines.firstOrNull().orEmpty(),
             note: String? = null, enabled: Boolean = true, press: (PageNav.() -> Unit)? = null) =
        add(RowKind.CARD, key, lines.firstOrNull().orEmpty(), lines = lines, picture = picture, note = note,
            enabled = enabled, press = press)

    /** A tick list's line: a dot on the right when ticked; A flips it. */
    fun tick(label: String, get: () -> Boolean, key: String = label, note: String? = null, enabled: Boolean = true,
             set: (Boolean) -> Unit) {
        val on = get()
        add(RowKind.TICK, key, label, value = if (on) "\u2022" else "", note = note, enabled = enabled,
            press = { set(!on) })
    }

    /**
     * A text field: the value shows the text (dots for a [secret]); A opens the prompt, titled [title], with [hint]
     * in the empty field. Never give a stored password to [get]: start from "" and say in the hint that empty keeps it.
     */
    fun text(label: String, get: () -> String, secret: Boolean = false, key: String = label, note: String? = null,
             enabled: Boolean = true, title: String = label, hint: String = "", set: (String) -> Unit) {
        val now = get()
        val shown = if (!secret) now else if (now.isEmpty()) "" else DOTS
        add(RowKind.TEXT, key, label, value = shown, note = note, enabled = enabled,
            press = { prompt(title, now, secret, hint, set) })
    }

    /** Work in progress: a pulsing line the cursor skips. */
    fun busy(label: String, key: String = "busy") = add(RowKind.BUSY, key, label)

    /** An extra key and its word in the legend. */
    fun legend(key: PageKey, word: String, press: PageNav.() -> Unit) {
        extras.add(PageExtra(key, word, press))
    }

    fun content(page: SlotPage) = PageContent(page.id, page.title, page.question, note, problem, body, help,
        rows.toList(), extras.toList(), start, onBack)

    private fun add(kind: RowKind, key: String, label: String, value: String? = null, lines: List<String> = emptyList(),
                    picture: Any? = null, note: String? = null, enabled: Boolean = true,
                    press: (PageNav.() -> Unit)? = null, step: ((Int) -> Unit)? = null) {
        rows.add(PageRow(kind, key, label, value, lines, picture, note, enabled, press, step))
    }

    private companion object {
        const val DOTS = "\u2022\u2022\u2022\u2022\u2022\u2022"
    }
}
