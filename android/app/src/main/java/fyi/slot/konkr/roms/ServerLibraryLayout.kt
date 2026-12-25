package fyi.slot.konkr.roms

import java.util.Locale

/**
 * The Server Library on a square (or taller) panel, where two panes and six buttons do not fit
 * (docs/test21-spec/SPEC.md 3). Pure; ServerLibraryActivity draws.
 */
internal object ServerLibraryLayout {
    /** True for a width under 1.1 times the height: 720x720 and portrait, not 1240x1080 or wider. */
    fun compact(widthPx: Int, heightPx: Int): Boolean = widthPx * 10L < heightPx * 11L

    /** The place of [system] among All (0) and then [names]; All also for a system that is gone. */
    fun position(names: List<String>, system: String?): Int =
        if (system == null) 0 else names.indexOfFirst { it.equals(system, ignoreCase = true) } + 1

    /** The place [delta] systems away from [system], round both ends, All included. */
    fun step(names: List<String>, system: String?, delta: Int): Int =
        Math.floorMod(position(names, system) + delta, names.size + 1)

    /** `< GBA (123) >`; a null [system] is All. */
    fun systemBar(system: String?, count: Int): String =
        "< " + (system?.uppercase(Locale.ROOT) ?: "ALL") + " (" + count + ") >"

    /** `3 selected, 1.2 GiB, 40 GiB free` (negative [freeBytes]: unknown). */
    fun footer(t: SelectionTotals, freeBytes: Long): String {
        val sb = StringBuilder("${t.count} selected")
        if (t.count > 0) sb.append(", ").append(RomSyncPlan.fmt(t.bytes))
        if (freeBytes >= 0) sb.append(", ").append(RomSyncPlan.fmt(freeBytes)).append(" free") else sb.append(", free space unknown")
        return sb.toString()
    }
}
