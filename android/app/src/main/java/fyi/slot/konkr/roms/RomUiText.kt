package fyi.slot.konkr.roms

import java.util.Locale

/** One system card of the ROM Sync page (40-app.md 3 item 2). [known]: slot has a shelf for the folder. */
internal data class RomSystemRow(
    val dir: String,
    val mode: RomMode,
    val onServer: Int,
    val here: Int,
    val newHere: Int,
    val known: Boolean = true,
)

/**
 * Every sentence of the ROM Sync page and its system cards, pure so a JVM test can pin the wording
 * (40-app.md 3). No Android classes.
 */
internal object RomUiText {
    const val TITLE = "ROM SYNC"
    const val NOT_CONFIGURED = "Set up Cloud Saves and turn it on first; ROM Sync uses the same server."
    const val NO_SHELF = "slot has no shelf for this folder"
    private const val DOT = " \u00b7 "

    /** The label on a card: Auto-sync, On demand, Off. */
    fun modeLabel(m: RomMode): String = when (m) {
        RomMode.AUTO -> "Auto-sync"
        RomMode.ON_DEMAND -> "On demand"
        RomMode.OFF -> "Off"
    }

    /** What the prefs store and `roms-status.json` shows (`auto-sync`, `on-demand`, `off`). */
    fun modeWire(m: RomMode): String = when (m) {
        RomMode.AUTO -> "auto-sync"
        RomMode.ON_DEMAND -> "on-demand"
        RomMode.OFF -> "off"
    }

    fun parseMode(s: String?): RomMode? = when (s) {
        "auto-sync" -> RomMode.AUTO
        "on-demand" -> RomMode.ON_DEMAND
        "off" -> RomMode.OFF
        else -> null
    }

    /** Tapping a card: Auto-sync -> On demand -> Off -> Auto-sync. */
    fun nextMode(m: RomMode): RomMode = when (m) {
        RomMode.AUTO -> RomMode.ON_DEMAND
        RomMode.ON_DEMAND -> RomMode.OFF
        RomMode.OFF -> RomMode.AUTO
    }

    /** The toast after a tap on a system card (test4): what changed, and where UNDO is. */
    fun modeChanged(dir: String, from: RomMode, to: RomMode): String {
        val name = dir.uppercase(Locale.ROOT)
        val off = if (to == RomMode.OFF) " Automatic passes skip it." else ""
        return name + ": " + modeLabel(from) + " -> " + modeLabel(to) + "." + off + " Tap UNDO below the systems to change it back."
    }

    /** The UNDO button after a mode change. */
    fun undoLabel(dir: String, from: RomMode): String =
        "UNDO: " + dir.uppercase(Locale.ROOT) + " BACK TO " + modeLabel(from).uppercase(Locale.ROOT)

    /** The toast after UNDO. */
    fun modeRestored(dir: String, mode: RomMode): String = dir.uppercase(Locale.ROOT) + " is " + modeLabel(mode) + " again."

    /** D3 / P4: on demand for a folder slot has a shelf for, off for an unknown server folder. */
    fun defaultMode(dir: String): RomMode =
        if (dir.lowercase(Locale.ROOT) in ROM_SLOT_SYSTEMS) RomMode.ON_DEMAND else RomMode.OFF

    fun mib(bytes: Long): String = (bytes.coerceAtLeast(0L) / 1_048_576L).toString()

    /** `just now`, `5 min ago`, `2 h ago`, `1 day ago`, `3 days ago`. */
    fun ago(nowMs: Long, thenMs: Long): String {
        val s = ((nowMs - thenMs) / 1000L).coerceAtLeast(0L)
        val min = s / 60L
        if (min < 1L) return "just now"
        if (min < 60L) return "$min min ago"
        val h = min / 60L
        if (h < 24L) return "$h h ago"
        val d = h / 24L
        return if (d == 1L) "1 day ago" else "$d days ago"
    }

    private fun title(path: String): String = path.substringAfterLast('/').substringBeforeLast('.')

    /**
     * The status line (40-app.md 3 item 1): "Idle. Last check 5 min ago." / "Downloading Fear Effect (Disc 2),
     * 312 of 584 MiB" / "Waiting for Wi-Fi" / "Paused while you play". [lastCheckMs] is null before the first pass.
     */
    fun statusLine(live: RomLive, lastCheckMs: Long?, nowMs: Long): String = when (live.state) {
        RomRunState.RUNNING -> {
            val verb = if (live.op == "push") "Uploading" else "Downloading"
            val p = live.path
            if (p == null) verb else verb + " " + title(p) + ", " + mib(live.done) + " of " + mib(live.total) + " MiB"
        }
        RomRunState.PLAYING -> "Paused while you play"
        RomRunState.PAUSED -> "Paused"
        RomRunState.WAITING_WIFI -> "Waiting for Wi-Fi"
        RomRunState.WAITING_CHARGE -> "Waiting for the charger"
        RomRunState.OFFLINE -> "Server unreachable, trying again"
        RomRunState.WAITING_SERVER -> "Waiting for the server (busy with an earlier upload), trying again"
        RomRunState.ERROR -> live.reason ?: "Stopped"
        RomRunState.IDLE ->
            if (lastCheckMs == null) "Idle. Not checked yet." else "Idle. Last check " + ago(nowMs, lastCheckMs) + "."
    }

    /** `PSX: On demand · 212 on server · 180 here · 3 new here` (the last part only when there are new files). */
    fun systemCard(r: RomSystemRow): String {
        val name = r.dir.uppercase(Locale.ROOT)
        if (!r.known) return name + ": " + NO_SHELF + DOT + r.onServer + " on server"
        val sb = StringBuilder()
        sb.append(name).append(": ").append(modeLabel(r.mode))
        sb.append(DOT).append(r.onServer).append(" on server")
        sb.append(DOT).append(r.here).append(" here")
        if (r.newHere > 0) sb.append(DOT).append(r.newHere).append(" new here")
        return sb.toString()
    }

    /** What the Pause button shows: Pause while transfers may run, Resume once Andrew paused them. */
    fun pauseLabel(userPaused: Boolean): String = if (userPaused) "RESUME" else "PAUSE"

    /** The Wi-Fi and charging switch rows. */
    fun onOff(label: String, on: Boolean): String = label + ": " + (if (on) "ON" else "OFF")
}
