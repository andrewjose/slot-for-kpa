package fyi.slot.konkr.ui

/*
 * The notices of the shell's own screens: MainActivity, Apps and the lower screen (docs/menu-unify/TOASTS.md 6).
 * Pure Kotlin, so the line limits are tested on the JVM. A name is cut, never the sentence around it.
 * The sites TOASTS.md marks P, PAGE or U keep their text and pass it as a plain string.
 */

internal fun toast(notice: Notice) = SlotNotice.post(notice)

/** A text with no kind of its own yet: [Notice.guess] reads it, as before. */
internal fun toast(text: String) = SlotNotice.show(text)

internal object ShellNotices {
    const val LINE = 48

    private fun flash(title: String) = Notice(NoticeKind.FLASH, title)
    private fun notice(title: String, hint: String = "", topic: String = "") =
        Notice(NoticeKind.NOTICE, title, hint, topic)
    private fun problem(title: String, hint: String = "", topic: String = "") =
        Notice(NoticeKind.PROBLEM, title, hint, topic)

    /** [before] + [name] + [after] in one line, the name cut to what is left. */
    fun line(before: String, name: String, after: String = ""): String {
        val room = LINE - before.length - after.length
        val short = if (name.length <= room) name else name.take(room - 1).trimEnd() + "…"
        return before + short + after
    }

    private fun count(n: Int, one: String, many: String) = if (n == 1) "1 $one" else "$n $many"

    // Apps
    fun starNotSaved() = problem("Couldn't save the star", "Storage may be full")
    fun appNotOpened() = problem("Couldn't open this app")
    fun alreadyHome() = flash("slot is already the Home app")
    fun noHomeChooser() = problem("No Home app chooser on this device", "Set it in Android Settings > Apps")

    // Lower screen
    fun noLightGun() = flash("This game has no light gun")
    fun noMouse() = flash("This game has no mouse")

    // Multiplayer, main menu
    fun codeCopied() = notice("Code copied", "Paste it in a message to your friend")
    fun raNotOpened() = problem("Couldn't open RetroAchievements")
    fun appsNotOpened() = problem("Couldn't open Apps")

    // Saves
    fun otherCoreCopyLater() = notice("Game saved", "The other core's copy is made later")
    fun saveCopyFailed() = problem("Game saved in slot", "Some copies to your save folder failed")
    fun saveFolderUnreadable() = problem("Save folder can't be read", "This game uses slot's own save for now")
    fun romFolderReadOnly() = problem("ROM folder can't be read", "Saves stay in slot until you choose it again")
    fun savesWithRoms(states: Boolean) =
        notice((if (states) "States" else "Saves") + " go with the ROMs", "Each system's folder, by core")
    fun usesAllSystems(system: String) = notice(line("", system, " uses the All Systems folder"))
    fun savesAlreadyCopied(noun: String) = notice("${noun.replaceFirstChar { it.uppercase() }}s were already in the folder")

    // Settings
    fun ejectFirst() = problem("Eject the game first")
    fun settingNotSaved() = problem("Couldn't save this setting")
    fun shareCoreSaves(on: Boolean) = if (on) {
        notice("Share Core Saves: On", "Cores that run the same game share its save", "share-saves")
    } else {
        notice("Share Core Saves: Off", "Each core keeps its own save", "share-saves")
    }
    fun resetBackups(made: Int) = notice(
        if (made == 0) "No saves needed a backup" else "Backed up " + count(made, "save", "saves"))
    fun settingsBackupFailed() = problem("Couldn't back up settings", "Nothing was changed")
    fun downloadFailed(version: String) =
        problem(line("Couldn't download ", version), "Nothing was changed", "rollback")

    // Folders and library
    fun folderRemoved(folder: String) = notice(line("", folder, " removed"), "Its saves and states stay")
    fun folderGivesSystem(system: String) = notice(line("", system, " games come from this folder"))
    fun folderAlreadyInLibrary() = problem("That folder is already in the library")
    fun folderAdded(folder: String) = notice(line("", folder, " added"), "Its games join the shelves")
    fun noFolderAccess() = problem("Couldn't use this folder", "Choose it again")
    fun noFolderPicker() = problem("Couldn't open the folder picker")
    fun noFilePicker() = problem("Couldn't open the file picker")
    fun noRomFolder() = problem("No ROM folder yet", "Library > ROM Folder")
    /** [which] already ends in "ROM folder". */
    fun folderAccessExpired(which: String) =
        problem(line("", which, " access expired"), "Choose it again in Library")
    fun libraryTooBig(ready: Int) =
        problem("ROM folder too big", count(ready, "game", "games") + " ready, the rest were skipped")
    fun someGamesSkipped() = problem("ROM folder too big", "Some games were skipped")
    fun gamesReady(n: Int) = flash(count(n, "game", "games") + " ready")
    fun libraryUpToDate() = flash("Library is up to date")

    // BIOS, log, screenshot, wallpaper
    fun biosReady() = notice("BIOS ready", "Used from the next game you start")
    fun biosFailed() = problem("Couldn't import BIOS files", "Check the folder and try again")
    fun logSaved(folder: String) = notice("Log saved", line("", folder, "/logs"))
    fun noDebugLog() = problem("No Debug Log yet", "Turn it on in Settings > Interface")
    fun screenshot(saved: Boolean) =
        if (saved) flash("Screenshot saved") else problem("Couldn't save the screenshot")
    fun wallpaperNotRemoved() = problem("Couldn't remove the wallpaper")
    fun wallpaperUpdated() = flash("Wallpaper updated")
    /** [reason] is the "Wallpaper must ..." the check itself wrote. */
    fun fileNotImported(reason: String?) = problem("Couldn't import this file", reason.orEmpty())

    // Labels and Cart Studio
    fun labelsNotRedone() = problem("Couldn't redo the labels")
    fun redoingLabels(redone: Int, kept: Int) = notice(
        "Redoing " + count(redone, "label", "labels"),
        if (kept > 0) "Keeping your " + count(kept, "pick", "picks") else "")
    fun labelKept() = notice("Label kept: you picked it", topic = "label-rescrape")
    fun labelNotRescrapable() = notice("This label can't be rescraped", topic = "label-rescrape")
    fun labelNeedsInternet() = problem("No internet", "The label can't be rescraped now", "label-rescrape")
    fun labelRescrapeFailed() = problem("Couldn't rescrape this label", topic = "label-rescrape")
    fun labelRescraped(saved: Boolean, removed: Boolean) = when {
        saved -> notice("Label updated", topic = "label-rescrape")
        removed -> notice("No label found", "The old box art was removed", "label-rescrape")
        else -> notice("No new label found", "The label was not changed", "label-rescrape")
    }
    fun noPictures() = problem("Couldn't open your pictures")
    fun selectGameFirst() = problem("Select a game first")
    fun labelNotRemoved() = problem("Couldn't remove this label")
    fun labelRemoved() = flash("Label removed")
    fun labelUpdated() = flash("Label updated")
    /** [reason] is the "Labels must ..." the check itself wrote. */
    fun labelNotImported(reason: String?) = problem("Couldn't import this label", reason.orEmpty())
}
