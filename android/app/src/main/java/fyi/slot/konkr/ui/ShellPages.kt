package fyi.slot.konkr.ui

/*
 * MainActivity's pages (docs/menu-unify/SPEC.md package K3d). Pure Kotlin, so ShellPagesTest reads and drives
 * them; MainActivity supplies the state and what each row does. A row that finishes its flow closes the window
 * itself; one that goes on (a sub-page, a picker, a check that may refuse) leaves it to its callback. The words
 * are in ShellText (ShellNotices.kt).
 *
 * Callbacks of the launch questions and of the folder transfer question do not close: SlotAsk's answer does.
 */

internal typealias Row = PageNav.() -> Unit

/** What the RetroAchievements sign-in form holds. The password is what was just typed, never a stored one. */
internal class RaSignInForm {
    var username = ""
    var password = ""
    var problem: String? = null
    var signing = false
}

/** Library > ROM Folder as it is now: folder names, and the systems with a folder of their own. */
internal data class RomFolderState(val folders: List<String>, val hasAll: Boolean, val more: Boolean,
                                   val own: List<String>)

/** A release the Previous Versions page offers. */
internal data class VersionRow(val key: String, val label: String, val date: String)

/** A save of a game with copies in several folders: where it is and when it was written. */
internal data class SaveSide(val folder: String, val time: String)

/** What a folder copy did (RetroArchStorage's counts). */
internal data class CopyCounts(val moved: Int, val replaced: Int, val kept: Int, val failed: Int)

/** An app a shelf hands its games to; [store] is where to get it. */
internal enum class Emulator(val label: String, val games: String, val store: String?) {
    YABASANSHIRO("YabaSanshiro 2", "Saturn",
        "https://play.google.com/store/apps/details?id=org.devmiyax.yabasanshioro2"),
    FLYCAST("Flycast", "Dreamcast", "https://play.google.com/store/apps/details?id=com.flycast.emulator"),
    JOEY64("Joey64", "N64", "https://github.com/JoeysRetroHandhelds/Joey64/releases"),
    ARMSX2("ARMSX2", "PS2", "https://play.google.com/store/apps/details?id=come.nanodata.armsx2"),
    PPSSPP("PPSSPP", "PSP", "https://play.google.com/store/apps/details?id=org.ppsspp.ppsspp"),
}

internal object ShellPages {
    // Launch questions and the folder transfer question (a worker waits: SlotAsk). Words and order as before.

    fun sharedSaveConflict(cancel: () -> Unit, keepMgba: () -> Unit, keepGpsp: () -> Unit) =
        SlotPage.question("shared-save-conflict", "SAVE CONFLICT") {
            body(ShellText.SHARED_SAVE_CONFLICT)
            action("CANCEL") { cancel() }
            action("KEEP mGBA SAVE") { keepMgba() }
            action("KEEP gpSP SAVE") { keepGpsp() }
        }

    fun coreSaveConflict(core: String, other: String, cancel: () -> Unit, keepThis: () -> Unit,
                         keepOther: () -> Unit) =
        SlotPage.question("core-save-conflict", "SAVE CONFLICT") {
            body(ShellText.coreSaveConflict(core, other))
            action("CANCEL") { cancel() }
            action("KEEP ${upper(core)} SAVE") { keepThis() }
            action("KEEP ${upper(other)} SAVE") { keepOther() }
        }

    fun folderSaveChanged(useFolder: () -> Unit, resume: () -> Unit) =
        SlotPage.question("folder-save", "SAVE FOLDER") {
            body(ShellText.FOLDER_SAVE_CHANGED)
            action("USE THE FOLDER'S SAVE") { useFolder() }
            action("RESUME WHERE YOU LEFT OFF") { resume() }
        }

    /** Two copies of a game, each with a save in its own folder: one is used for both. B starts nothing. */
    fun saveHome(sides: List<SaveSide>, use: (Int) -> Unit) =
        SlotPage.question("save-home", "ONE GAME, TWO SAVES") {
            body(ShellText.SAVE_HOME)
            sides.forEachIndexed { i, side -> action(side.folder, value = side.time, key = "$i") { use(i) } }
        }

    fun coreState(core: String, cancel: () -> Unit, inGameSave: () -> Unit, state: () -> Unit) =
        SlotPage.question("core-state", "SAVE STATE") {
            body(ShellText.coreState(core))
            action("CANCEL") { cancel() }
            action("IN-GAME SAVE") { inGameSave() }
            action("$core SAVE STATE") { state() }
        }

    fun transferConflict(states: Boolean, games: Int, keepSlot: () -> Unit, keepFolder: () -> Unit): SlotPage {
        val noun = if (states) "states" else "saves"
        return SlotPage.question("transfer-conflict", "${upper(noun)} ALREADY IN THIS FOLDER") {
            body(ShellText.transferConflict(noun, games))
            action("KEEP SLOT. ${upper(noun)}") { keepSlot() }
            action("KEEP FOLDER ${upper(noun)}") { keepFolder() }
        }
    }

    // Multiplayer, RetroAchievements, discs.

    fun linkShare(peer: String, answer: (Int) -> Unit) =
        SlotPage.question("link-share", "LINK — SHARE CARTRIDGE") {
            body(ShellText.linkShare(peer))
            action("CANCEL") { answer(0); close() }
            action("ALLOW ONCE") { answer(1); close() }
            action("ALWAYS ALLOW") { answer(2); close() }
        }

    fun raSignOut(message: String, problem: () -> String?, signOut: Row) =
        SlotPage.question("ra-sign-out", "SIGN OUT") {
            problem(problem())
            body(message)
            action("STAY SIGNED IN") { close() }
            danger("SIGN OUT") { signOut() }
        }

    fun raSignIn(form: RaSignInForm, signIn: Row) = SlotPage.question("ra-sign-in", "RETROACHIEVEMENTS") {
        note(ShellText.RA_SIGN_IN)
        problem(form.problem)
        if (form.signing) busy(ShellText.RA_SIGNING_IN)
        text("USERNAME", { form.username }, hint = "RetroAchievements username") {
            form.username = it
            form.problem = null
        }
        text("PASSWORD", { form.password }, secret = true, hint = "Password (not saved)") {
            form.password = it
            form.problem = null
        }
        action("SIGN IN") { signIn() }
        action("CANCEL") { close() }
    }

    fun allowDiscs(allow: () -> Unit) = SlotPage.question("allow-discs", "ALLOW DISCS") {
        body(ShellText.ALLOW_DISCS)
        action("ALLOW") { close(); allow() }
        action("NOT NOW") { close() }
    }

    // Folders. A row that opens a system picker leaves the page up: the player comes back to it.

    fun romFolders(state: () -> RomFolderState, pickAll: () -> Unit, addFolder: () -> Unit, remove: Row,
                   oneSystem: Row) = SlotPage.menu("rom-folder", "ROM FOLDER") {
        val now = state()
        body(ShellText.romFolderSummary(now.folders, now.own))
        action(if (now.more) "CHANGE FIRST FOLDER" else "ALL SYSTEMS", key = "all") { pickAll() }
        if (now.hasAll) action("ADD ANOTHER FOLDER") { addFolder() }
        if (now.more) nav("REMOVE A FOLDER") { remove() }
        nav("ONE SYSTEM") { oneSystem() }
    }

    /** [folders]: each one's URI and short name. */
    fun removeRomFolder(folders: List<Pair<String, String>>, remove: (String) -> Unit) =
        SlotPage.question("rom-folder-remove", "REMOVE A FOLDER") {
            note(ShellText.REMOVE_FOLDER)
            action("CANCEL") { back() }
            folders.forEach { (uri, name) -> danger(upper(name), key = uri) { close(); remove(uri) } }
        }

    /** [systems]: each one's key and name. */
    fun chooseSystem(id: String, systems: List<Pair<String, String>>, choose: PageNav.(String) -> Unit) =
        SlotPage.menu(id, "CHOOSE A SYSTEM") {
            note(ShellText.ONE_SYSTEM)
            systems.forEach { (key, label) -> nav(label, key = key) { choose(key) } }
        }

    /** A system that already has a folder of its own. */
    fun systemFolder(id: String, title: String, current: () -> String?, another: () -> Unit, useAll: () -> Unit) =
        SlotPage.menu(id, title) {
            body(ShellText.now(current()))
            action("CHOOSE ANOTHER FOLDER") { another() }
            action("USE ALL SYSTEMS FOLDER") { close(); useAll() }
        }

    fun saveFolder(states: Boolean, summary: () -> String, allSystems: () -> Unit, oneSystem: Row,
                   withRoms: () -> Unit, nextToGames: () -> Unit) =
        SlotPage.menu(if (states) "state-folder" else "save-folder",
            if (states) "SAVE STATE FOLDER" else "SAVE FOLDER") {
            body(summary())
            action("ALL SYSTEMS") { allSystems() }
            nav("ONE SYSTEM") { oneSystem() }
            action("WITH THE ROMS") { close(); withRoms() }
            if (!states) action("NEXT TO MY GAMES") { close(); nextToGames() }
        }

    fun copied(states: Boolean, counts: CopyCounts) =
        SlotPage.question("folder-copied", if (states) "STATES COPIED" else "SAVES COPIED") {
            val noun = if (states) "state" else "save"
            val why = listOfNotNull(
                ShellText.OLD_COPIES_KEPT.takeIf { counts.replaced > 0 },
                ShellText.folderKept(noun).takeIf { counts.kept > 0 },
                ShellText.NOT_COPIED.takeIf { counts.failed > 0 },
            )
            if (why.isNotEmpty()) body(why.joinToString("\n"))
            info("Copied", ShellText.files(counts.moved))
            if (counts.replaced > 0) info("Old copies kept", ShellText.files(counts.replaced))
            if (counts.kept > 0) info("Folder's ${noun}s kept", ShellText.files(counts.kept))
            if (counts.failed > 0) info("Couldn't copy", ShellText.files(counts.failed))
            action("OK") { back() }
        }

    // Updates.

    fun allowUpdates(openSettings: () -> Unit) = SlotPage.question("allow-updates", "ALLOW UPDATES") {
        body(ShellText.ALLOW_UPDATES)
        action("OPEN ANDROID SETTINGS") { close(); openSettings() }
        action("BACK") { close() }
    }

    fun personalBuild(install: () -> Unit) = SlotPage.question("personal-build", "PERSONAL BUILD") {
        body(ShellText.PERSONAL_BUILD)
        action("CANCEL") { close() }
        action("INSTALL THE PUBLIC BUILD") { close(); install() }
    }

    fun versionsLoading() = SlotPage.question("previous-versions", "PREVIOUS VERSIONS") {
        busy(ShellText.LOADING_VERSIONS)
    }

    fun versions(message: String, entries: List<VersionRow>, pick: PageNav.(String) -> Unit, refresh: Row) =
        SlotPage.question("previous-versions", "PREVIOUS VERSIONS") {
            body(message)
            entries.forEach { nav(it.label, value = it.date.ifEmpty { null }, key = it.key) { pick(it.key) } }
            action("REFRESH LIST") { refresh() }
            action("BACK") { back() }
        }

    fun switchVersion(version: String, message: String, install: Row) =
        SlotPage.question("switch-version", "SWITCH TO $version") {
            body(message)
            action("CANCEL") { back() }
            action("BACK UP SETTINGS, THEN INSTALL") { install() }
        }

    /** In place of [switchVersion] while the settings are copied and the APK downloads; B leaves it. */
    fun downloading(version: String) = SlotPage.question("switch-version", "SWITCH TO $version") {
        busy("Downloading $version")
    }

    // Reset and labels.

    /** CANCEL first and selected (Andrew, 2026-12-21: "It can open on cancel"; from 2026-12-15 until then, RESET). */
    fun reset(reset: Row, exportFirst: () -> Unit) =
        SlotPage.question("reset", "RESET TO FRESH INSTALL") {
            body(ShellText.RESET)
            action("CANCEL") { close() }
            danger("RESET") { reset() }
            action("EXPORT SAVES FIRST") { close(); exportFirst() }
        }

    fun resetting() = SlotPage.question("reset", "RESET TO FRESH INSTALL") { busy(ShellText.BACKING_UP) }

    fun resetDone(restart: () -> Unit) = SlotPage.question("reset", "RESET TO FRESH INSTALL") {
        body(ShellText.RESET_DONE)
        action("RESTART NOW") { close(); restart() }
    }

    fun redoLabels(picks: Int, redo: (Boolean) -> Unit) = SlotPage.question("redo-labels", "REDO ALL LABELS") {
        body(ShellText.redoLabels(picks))
        action("CANCEL") { close() }
        action("KEEP MY PICKS") { close(); redo(true) }
        danger("REDO EVERYTHING") { close(); redo(false) }
    }

    // New pages: what was a toast over the shelf. Each starts on Back, so a second A changes nothing.

    fun missingEmulator(emulator: Emulator, openStore: (String) -> Unit) =
        SlotPage.question("emulator-missing", "${upper(emulator.label)} NEEDED") {
            body(ShellText.opensIn(emulator))
            emulator.store?.let { url -> action("OPEN STORE PAGE") { close(); openStore(url) } }
            action("BACK", key = "back") { close() }
            start("back")
        }

    /** [step] is the launch step that failed: "rom", "saves" or "core" (runtime.rs). */
    fun gameFailed(step: String, refresh: () -> Unit, romFolder: () -> Unit, saveFolder: () -> Unit) =
        SlotPage.question("game-failed", "COULDN'T OPEN THIS GAME") {
            body(ShellText.gameFailed(step))
            if (step == "saves") {
                action("CHOOSE SAVE FOLDER") { close(); saveFolder() }
            } else {
                action("REFRESH LIBRARY") { close(); refresh() }
                action("CHOOSE ROM FOLDER") { close(); romFolder() }
            }
            action("BACK", key = "back") { close() }
            start("back")
        }

    fun coreFailed(core: String, bios: Boolean, biosFolder: () -> Unit) =
        SlotPage.question("core-failed", "COULDN'T START ${upper(core)}") {
            body(if (bios) ShellText.CHECK_BIOS else ShellText.SEE_LOG)
            if (bios) action("BIOS FOLDER") { close(); biosFolder() }
            action("BACK", key = "back") { close() }
            start("back")
        }

    fun settingsRepaired(what: String) = SlotPage.question("settings-repaired", "SETTINGS REPAIRED") {
        body(ShellText.repaired(what))
        action("OK") { close() }
    }

    private fun upper(text: String) = text.uppercase(java.util.Locale.ROOT)
}
