package fyi.slot.konkr.roms

import java.util.Locale

/** The one short tag a Server Library row shows (40-app.md 4.1). [label] is null for a unit with no tag. */
internal enum class RomMarker(val label: String?) {
    NONE(null), ON_DEVICE("ON DEVICE"), PARTIAL("PARTIAL"), UPDATE("UPDATE"), CONFLICT("CONFLICT"),
    REMOVED_HERE("REMOVED HERE"), HIDDEN("HIDDEN"), INCOMPLETE("INCOMPLETE")
}

/** One unit row: [bytes] is the sum of the unit's server files, [roll] the 30-operations.md 2.3 roll-up (null without a plan). */
internal data class LibRow(
    val unit: RomUnit,
    val bytes: Long,
    val marker: RomMarker,
    /** For HIDDEN: the ignore rule that hides it (shown on the row's detail line). */
    val detail: String?,
    val roll: RomUnitRoll?,
    val discs: Int,
    val sortKey: String,
) {
    val id: String get() = unit.id
    val system: String get() = unit.system

    /** `Title · 584 MiB · 2 discs`. */
    fun line(): String {
        val sb = StringBuilder(RomNames.moveArticle(unit.title)).append(" · ").append(RomSyncPlan.fmt(bytes))
        if (discs >= 2) sb.append(" · ").append(discs).append(" discs")
        return sb.toString()
    }
}

/** A system folder of the left column with its unit count. */
internal data class LibSystem(val name: String, val count: Int)

internal data class SelectionTotals(val count: Int, val bytes: Long)

/** Which footer buttons work, and the text that explains a disabled one. */
internal data class LibButtons(
    val get: Boolean,
    val fetchMissing: Boolean,
    val sync: Boolean,
    /** Why Fetch Missing / Sync are disabled, or null. */
    val note: String?,
) {
    /** Ignore (test4) needs a selection, like Get. */
    val ignore: Boolean get() = get
}

/** What Get does with its plan (40-app.md 4.2). */
internal enum class GetDecision { NOTHING, START, CONFIRM, BLOCKED }

/**
 * Pure logic of the Server Library screen (40-app.md 4): markers, search, selection totals, button states and the
 * Get decision. No I/O; the Activity feeds it the server index, the planner's output and the device's modes.
 */
internal object ServerLibraryModel {
    const val OFFLINE_PREFIX = "Offline, list from "

    /**
     * True when Sync may plan with the shown list: its last refresh worked ([refreshed]) and it was fetched less than
     * five minutes ago. Otherwise the screen reads the list again first, and refuses when that fails.
     */
    fun listForSync(refreshed: Boolean, fetched: String?, nowMs: Long): Boolean =
        refreshed && fetched != null && RomCleanUp.isRecent(fetched, nowMs)

    /** What a confirmation says first when it renames ROMs of this device ([RomOp.CONFLICT]); "" when it does not. */
    fun conflictWarning(plan: RomPlan): String {
        val n = plan.count(RomOp.CONFLICT)
        if (n == 0) return ""
        return (if (n == 1) "1 game differs" else "$n games differ") + " here and on the server. This device's copy gets a new " +
            "name (from this device) and starts without a save; the server's copy takes the name and its save.\n\n"
    }

    /** Sort key: the title with its article moved to the front, folded (`Legend of Zelda, The` sorts as `The Legend of Zelda`). */
    fun sortKeyOf(title: String): String = RomNames.fold(RomNames.moveArticle(title))

    /** The message for a system in Off mode (40-app.md 4.2). */
    fun offText(system: String): String =
        "ROM Sync is off for ${system.uppercase(Locale.ROOT)} on this device. Turn it on in Library > ROM Sync > Sync Settings."

    /** The marker of one unit from its members' classes. A null class (unknown, no plan yet) counts as not on the device. */
    fun markerOf(unit: RomUnit, classOf: (String) -> RomClass?): RomMarker {
        val classes = unit.files.map { classOf(it) }
        val live = classes.filter { it != RomClass.IGNORED }
        if (classes.isNotEmpty() && live.isEmpty()) return RomMarker.HIDDEN
        if (live.any { it == RomClass.CONFLICT || it == RomClass.CHANGED_HERE }) return RomMarker.CONFLICT
        if (live.any { it == RomClass.UPDATED_ON_SERVER }) return RomMarker.UPDATE
        if (live.isNotEmpty() && live.all { it == RomClass.REMOVED_HERE }) return RomMarker.REMOVED_HERE
        val absent = live.count { it == null || it == RomClass.MISSING || it == RomClass.REMOVED_HERE || it == RomClass.DEFERRED }
        val present = live.size - absent
        if (present > 0 && absent > 0) return RomMarker.PARTIAL
        if (unit.missing.isNotEmpty()) return RomMarker.INCOMPLETE
        return if (present > 0) RomMarker.ON_DEVICE else RomMarker.NONE
    }

    private fun discCount(unit: RomUnit): Int {
        if (unit.kind == "discs") return unit.files.size
        val nums = HashSet<Int>()
        for (f in unit.files) RomUnits.discNumber(f.substringAfterLast('/'))?.let { nums.add(it) }
        return nums.size
    }

    /**
     * All rows of [index], with markers from [plan] (the planner's classes; null before the device scan finished: no
     * device markers, only HIDDEN from the server's own ignored flag). Not sorted; see [visible].
     */
    fun rows(index: RomIndexData, plan: RomPlan?): List<LibRow> {
        val byKey = HashMap<String, RomServerFile>()
        for (f in index.files) byKey[romKey(f.path)] = f
        val planned = HashMap<String, RomFileClass>()
        if (plan != null) for (c in plan.classes) planned[romKey(c.path)] = c
        val classOf: (String) -> RomClass? = { p ->
            val k = romKey(p)
            val c = planned[k]
            when {
                c != null -> c.cls
                byKey[k]?.ignored != null -> RomClass.IGNORED
                else -> null
            }
        }
        val rolls = RomSyncPlan.rollUp(index.units, classOf)
        val out = ArrayList<LibRow>(index.units.size)
        for (u in index.units) {
            val marker = markerOf(u, classOf)
            var detail: String? = null
            if (marker == RomMarker.HIDDEN) {
                val first = u.files.firstOrNull()
                detail = first?.let { planned[romKey(it)]?.reason ?: byKey[romKey(it)]?.ignored?.let { r -> "ignored by server:$r" } }
            }
            val bytes = u.files.sumOf { byKey[romKey(it)]?.size ?: 0L }
            out.add(LibRow(u, bytes, marker, detail, if (plan == null) null else rolls[u.id], discCount(u), sortKeyOf(u.title)))
        }
        return out
    }

    /** Rows to show: hidden ones only with [showHidden], sorted by title. */
    fun visible(rows: List<LibRow>, showHidden: Boolean): List<LibRow> =
        rows.filter { showHidden || it.marker != RomMarker.HIDDEN }
            .sortedWith(Comparator { a, b -> RomNames.CP_ORDER.compare(a.sortKey, b.sortKey).let { if (it != 0) it else RomNames.CP_ORDER.compare(a.id, b.id) } })

    /**
     * The left column: systems with their counts, by name. [deviceSystems] are system folders that hold files on this
     * device; one the server does not have yet is listed with 0 games, so Sync This System can upload it (test4).
     */
    fun systems(rows: List<LibRow>, deviceSystems: Collection<String> = emptyList()): List<LibSystem> {
        val counts = java.util.TreeMap<String, Int>(String.CASE_INSENSITIVE_ORDER)
        for (r in rows) counts[r.system] = (counts[r.system] ?: 0) + 1
        for (d in deviceSystems) if (d.isNotBlank() && !counts.containsKey(d)) counts[d.lowercase(Locale.ROOT)] = 0
        return counts.map { LibSystem(it.key, it.value) }
    }

    /**
     * Live search (40-app.md 4.2): every row that matches [query] at any tier of 30-operations.md 3, best tier first,
     * then by title. A blank query lists every row of the system. [system] limits to one system folder (null: all).
     * Each row is matched on its own, so a row's tier does not depend on the others.
     */
    fun filter(rows: List<LibRow>, system: String?, query: String, systemNames: Collection<String>): List<LibRow> {
        val base = if (system == null) rows else rows.filter { it.system.equals(system, ignoreCase = true) }
        val q = query.trim()
        if (q.isEmpty()) return base
        val scored = ArrayList<Pair<Int, LibRow>>()
        for (r in base) {
            val t = RomNames.match(listOf(r.unit.toCandidate()), q, systemNames).tier
            if (t > 0) scored.add(t to r)
        }
        return scored.sortedWith(Comparator { a, b ->
            if (a.first != b.first) a.first.compareTo(b.first)
            else RomNames.CP_ORDER.compare(a.second.sortKey, b.second.sortKey)
        }).map { it.second }
    }

    fun totals(rows: List<LibRow>, selected: Set<String>): SelectionTotals {
        var n = 0
        var bytes = 0L
        for (r in rows) if (r.id in selected) { n++; bytes += r.bytes }
        return SelectionTotals(n, bytes)
    }

    /** `3 selected · 1.7 GiB · 22.4 GiB free on this device` (negative [freeBytes]: unknown). */
    fun footer(t: SelectionTotals, freeBytes: Long): String {
        val sb = StringBuilder("${t.count} selected")
        if (t.count > 0) sb.append(" · ").append(RomSyncPlan.fmt(t.bytes))
        sb.append(" · ")
        if (freeBytes >= 0) sb.append(RomSyncPlan.fmt(freeBytes)).append(" free on this device") else sb.append("free space unknown")
        return sb.toString()
    }

    /**
     * Button states. Get needs a selection and works in every mode, Off included (an explicit request). Fetch Missing
     * and Sync This System need a system picked on the left and are disabled while that system is Off ([mode]).
     */
    fun buttons(selectedCount: Int, system: String?, mode: RomMode?): LibButtons {
        val get = selectedCount > 0
        if (system == null) return LibButtons(get, false, false, "Pick a system on the left to fetch missing games or sync it.")
        if (mode == RomMode.OFF) return LibButtons(get, false, false, offText(system))
        return LibButtons(get, true, true, null)
    }

    /**
     * What Get does with its plan: nothing to do, start at once (one selected unit with nothing unusual: only
     * downloads or updates, enough known free space, no removed-here to clear, no notes), confirm, or show the plan with
     * Get disabled because it does not fit.
     */
    fun decideGet(plan: RomPlan, selectedCount: Int): GetDecision {
        if (plan.blocked != null) return GetDecision.BLOCKED
        val active = plan.actions.filter { it.op != RomOp.SKIP }
        if (active.isEmpty()) return GetDecision.NOTHING
        val plain = selectedCount == 1 &&
            active.all { it.op == RomOp.GET || it.op == RomOp.UPDATE } &&
            plan.clearsRemoved.isEmpty() && plan.notes.isEmpty() && plan.freeBytes >= 0
        return if (plain) GetDecision.START else GetDecision.CONFIRM
    }

    /**
     * The device rules Ignore adds for the selected rows (test4): one exact rule per server path, every member of a
     * multi-file game (discs, sheets) included, so the whole game stops syncing here. Rules already in [existing] (the
     * device rules text) are not added again. In the order of [rows], then the unit's files.
     */
    fun ignoreRules(rows: List<LibRow>, selected: Set<String>, existing: String): List<String> {
        val have = existing.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        val out = LinkedHashSet<String>()
        for (r in rows) {
            if (r.id !in selected) continue
            for (f in r.unit.files) {
                val rule = IgnoreRules.exactRule(f)
                if (rule !in have) out.add(rule)
            }
        }
        return out.toList()
    }

    /** The device rules text with [add] appended (one per line). */
    fun withRules(existing: String, add: List<String>): String {
        val lines = existing.split('\n').map { it.trimEnd('\r') }.filter { it.isNotBlank() }
        return (lines + add).joinToString("\n")
    }

    /** Units Fetch Missing asks for in [system]: rolled up MISSING or INCOMPLETE (removed here, hidden and complete ones are not). */
    fun fetchMissingIds(rows: List<LibRow>, system: String): Set<String> =
        rows.filter { it.system.equals(system, ignoreCase = true) && it.marker != RomMarker.HIDDEN &&
            (it.roll == RomUnitRoll.MISSING || it.roll == RomUnitRoll.INCOMPLETE) }.map { it.id }.toSet()

    /** The confirmation text: the non-skip action lines (at most [maxLines]), then the totals line of 30-operations.md 2.4. */
    fun summary(plan: RomPlan, maxLines: Int = 14): String {
        val lines = ArrayList<String>()
        for (a in plan.actions) {
            if (a.op == RomOp.SKIP) continue
            val verb = a.op.name
            val size = if (a.size > 0) "  " + RomSyncPlan.fmt(a.size) else ""
            lines.add(verb + " " + a.path.substringAfterLast('/') + size + (if (a.reason.isNotEmpty()) "  (" + a.reason + ")" else ""))
        }
        val sb = StringBuilder(conflictWarning(plan))
        for ((i, l) in lines.withIndex()) {
            if (i >= maxLines) { sb.append("... and ${lines.size - maxLines} more\n"); break }
            sb.append(l).append('\n')
        }
        sb.append(plan.toText().substringAfterLast("--\n"))
        for (n in plan.notes) sb.append('\n').append(n)
        return sb.toString().trimEnd()
    }

    /**
     * The queue items for [actions] in plan order: downloads (`get`, `update`, and `conflict` for the server copy of a
     * conflict) with the server file's etag and hash, and uploads (`push`). Local renames (CONFLICT), SKIP and
     * NEEDS_YOU are not transfers and are left out. [targetOf] gives the target string (RomTargets) of a path.
     */
    fun queueItems(actions: List<RomAction>, index: RomIndexData, targetOf: (String) -> String): List<RomQueueItem> {
        val byKey = HashMap<String, RomServerFile>()
        for (f in index.files) byKey[romKey(f.path)] = f
        val out = ArrayList<RomQueueItem>()
        for (a in actions) {
            val f = byKey[romKey(a.path)]
            when (a.op) {
                RomOp.GET -> out.add(RomQueueItem("", if (a.reason.startsWith("conflict")) "conflict" else "get",
                    a.path, a.unit, a.size, f?.etag, f?.hash, targetOf(a.path)))
                RomOp.UPDATE -> out.add(RomQueueItem("", "update", a.path, a.unit, a.size, f?.etag, f?.hash, targetOf(a.path)))
                RomOp.PUSH -> out.add(RomQueueItem("", "push", a.path, null, a.size, null, null, targetOf(a.path)))
                else -> {}
            }
        }
        return out
    }
}
