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
    fun storeNotOpened() = problem("Couldn't open the store page")

    // Saves
    fun otherCoreCopyLater() = notice("Game saved", "The other core's copy is made later")
    fun saveCopyFailed() = problem("Game saved in slot", "Some copies to your save folder failed")
    fun saveFolderUnreadable() = problem("Save folder can't be read", "This game uses slot's own save for now")
    fun romFolderReadOnly() = problem("ROM folder is read-only", "Saves stay in slot until you choose it again")
    fun otherSaveKept(folder: String) = notice("Kept another save", line("The one in ", folder, " is in Save Backups"))
    fun olderSavesKept(n: Int) = notice(if (n == 1) "Kept another save" else "Kept ${count(n, "other save", "other saves")}",
        "The latest one goes on; see Save Backups")
    fun oldSaveNames(n: Int) = problem(count(n, "old save name", "old save names"), "Library > Saves > Clean Up Save Names")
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

/** The words of MainActivity's pages (ShellPages). Those of the questions are those of the dialogs they replace. */
internal object ShellText {
    const val SHARED_SAVE_CONFLICT =
        "mGBA and gpSP have different saves for this game. Choose which one to keep. Both are backed up."
    fun coreSaveConflict(core: String, other: String) =
        "$core and $other both have newer saves for this game. Choose which one to keep. " +
            "The other is backed up."
    const val FOLDER_SAVE_CHANGED =
        "Your save folder has a different game save from where you left off in slot."
    fun coreState(core: String) =
        "The $core save state may be older than your in-game save. Choose which one to load."
    fun transferConflict(noun: String, games: Int) =
        "$games game${if (games == 1) " has" else "s have"} different $noun in this folder " +
            "than in slot. Which should the folder keep? The other copy is kept beside it."

    fun linkShare(peer: String) =
        "Share this cartridge with $peer over Wi-Fi? Only allow a console you trust."
    const val RA_SIGN_IN = "Sign in to earn achievements (Casual mode)."
    const val RA_SIGNING_IN = "Signing in…"
    const val RA_NEEDS_BOTH = "Enter both your RetroAchievements username and password."
    const val RA_UNSAVED = "Unlocks are still being saved. Try again in a moment."
    const val ALLOW_DISCS =
        "PlayStation and TurboGrafx-CD games need All files access, so their emulators can open the disc " +
            "files. slot. still reads and writes only the folders you chose."

    fun romFolderSummary(folders: List<String>, own: List<String>) =
        "All systems: " + folders.joinToString(", ").ifEmpty { "not set" } +
            "\nOwn folder: " + own.joinToString(", ").ifEmpty { "none" }
    const val REMOVE_FOLDER = "Its games leave the shelves. Saves and states stay where they are."
    const val ONE_SYSTEM = "Its folder replaces the All Systems folder for its games."
    fun now(folder: String?) = "Now: " + (folder ?: "unavailable")
    fun saveFolderSummary(states: Boolean, all: String?, own: List<String>) =
        "All systems: " + (all ?: "not set") + "\nOwn folder: " + own.joinToString(", ").ifEmpty { "none" } +
            (if (states) "" else "\nNext to my games: one extra tap, USE THIS FOLDER, in the picker.")

    fun files(n: Int) = if (n == 1) "1 file" else "$n files"
    const val OLD_COPIES_KEPT = "The folder's old copies were kept as .before-transfer files."
    fun folderKept(noun: String) = "The folder's ${noun}s were kept; slot.'s are beside them as .slot files."
    const val NOT_COPIED = "What couldn't be copied stays in slot."

    const val ALLOW_UPDATES = "Allow updates from slot. in Android settings."
    const val PERSONAL_BUILD =
        "This build carries your own BIOS files and wallpaper. The update is the public build, which has " +
            "neither. Your BIOS files and wallpaper may be lost; keep your personal APK to reinstall."
    const val LOADING_VERSIONS = "Loading versions"

    const val RESET =
        "RESETS: every setting, back to how a fresh install starts. That is the wallpaper, shaders, bezels, " +
            "Run-Ahead, the status bar, and each system's default core and Screen Size.\n\n" +
            "KEEPS: your games, saves, save states, labels, folders, per-game choices, orientation and a " +
            "wallpaper you imported.\n\n" +
            "A backup of each game's save is made first. slot. then restarts."
    const val BACKING_UP = "Backing up saves"
    const val RESET_DONE = "Settings reset. Restart slot. to apply them."

    fun redoLabels(picks: Int) =
        (if (picks > 0) "You picked $picks label${if (picks == 1) "" else "s"} yourself."
        else "No labels you picked are on record yet.") +
            " Every other label is fetched again." +
            "\n\nLabels picked before this update can't be told apart, so they are redone too."

    fun opensIn(emulator: Emulator) = "${emulator.games} games open in ${emulator.label}. Install it to play them."

    fun gameFailed(step: String) = when (step) {
        "rom" -> "Couldn't read this game file. Refresh the library, or choose your ROM folder again."
        "saves" -> "Couldn't read your save folder. Choose it again."
        else -> "Couldn't open this game. Check the ROM and core."
    }
    const val CHECK_BIOS = "Check its files in Library > BIOS Folder."
    const val SEE_LOG = "The Debug Log has the cause: Settings > Interface > Save Log."
    fun repaired(what: String) = "$what couldn't be read in full. A copy was kept."
}
