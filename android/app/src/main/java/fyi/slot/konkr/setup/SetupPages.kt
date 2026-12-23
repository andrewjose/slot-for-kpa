package fyi.slot.konkr.setup

import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.roms.RomSyncPlan
import fyi.slot.konkr.roms.RomUiText
import fyi.slot.konkr.saves.cloud.CloudPages
import fyi.slot.konkr.saves.cloud.CloudPreset
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageBuilder
import java.util.Locale

/** What the pages' rows ask the glue to do. */
internal interface SetupActions {
    /** SET UP FROM MY SERVER. */
    fun start()
    /** CHOOSE A ROM FOLDER ONLY. */
    fun folderOnly()
    /** NOT NOW, and B on the first page. */
    fun notNow()
    /** B on a step page: to [SetupFlow.back], or out. */
    fun back(from: SetupStep)
    fun retry()
    fun editServer()
    fun openTailscale()
    fun sameDevice()
    fun useName(name: String)
    fun chooseFolder()
    fun choose(choice: SetupChoice)
    /** LET ME CHOOSE: open [SetupPages.choose]. */
    fun letMeChoose(nav: PageNav)
    fun mode(dir: String): RomMode
    fun setMode(dir: String, mode: RomMode)
    fun leave()
}

/** The words of the setup. */
internal object SetupText {
    const val TITLE = "SET UP THIS DEVICE"
    const val INTRO = "Get your games and saves from your server."
    const val FOLDER_HELP = "Choose or make a folder for your games, for example ROMs."
    const val FOLDER_LOST = "That folder can't be read any more."
    const val LEAVE = "You can leave this page. slot carries on."
    const val DONE_TITLE = "Set up from your server"
    const val CHECK_MARK = "\u2713"
    const val NO_ROOM = "not enough room"

    fun count(n: Int, one: String): String = String.format(Locale.US, "%,d", n) + " " + one + if (n == 1) "" else "s"

    fun games(set: SetupSet): String = count(set.games, "game") + ", " + RomSyncPlan.fmt(set.bytes)

    fun doneLine(games: Int, saves: Int): String = count(games, "game") + ", " + count(saves, "save")

    fun nameTaken(name: String): String = "A device called $name already syncs here."

    fun noGame(saves: Int): String = count(saves, "save") + if (saves == 1) " has no game on the server." else " have no game on the server."
}

internal object SetupPages {
    /**
     * The form of step 1, prefilled from what is stored and else from the build's [preset]. The password is never put
     * in: a stored one is kept by leaving the field empty.
     */
    fun form(url: String, user: String, device: String, hasPassword: Boolean, preset: CloudPreset?) = CloudPages.AccountForm(
        url.ifBlank { preset?.url.orEmpty() },
        user.ifBlank { preset?.user.orEmpty() },
        device.ifBlank { preset?.deviceName.orEmpty() },
        hasPassword,
    )

    /** Step 1 is the Cloud Saves account page. */
    fun server(form: CloudPages.AccountForm, defaultDevice: String, save: () -> Unit) = CloudPages.account(form, defaultDevice, save)

    fun welcome(act: SetupActions) = SlotPage.question("setup-welcome", SetupText.TITLE) {
        body(SetupText.INTRO)
        action("SET UP FROM MY SERVER") { act.start() }
        action("CHOOSE A ROM FOLDER ONLY") { act.folderOnly() }
        action("NOT NOW") { act.notNow() }
        onBack { act.notNow() }
    }

    /** The page of every step but SERVER ([server]). [facts] is read again at each update(). */
    fun step(step: SetupStep, facts: () -> SetupFacts, act: SetupActions): SlotPage {
        require(step != SetupStep.SERVER) { "step 1 is SetupPages.server" }
        val title = when (step) {
            SetupStep.CHECK -> "CHECK THE SERVER"
            SetupStep.DEVICE_NAME -> "DEVICE NAME"
            SetupStep.ROM_FOLDER -> "ROM FOLDER"
            SetupStep.WHAT_TO_GET -> "WHAT TO GET"
            SetupStep.GO -> "SETTING UP"
            else -> "SET UP"
        }
        return SlotPage.question("setup-" + step.name.lowercase(Locale.ROOT), title) {
            val f = facts()
            onBack { act.back(step) }
            when (step) {
                SetupStep.CHECK -> check(f, act)
                SetupStep.DEVICE_NAME -> deviceName(f, act)
                SetupStep.ROM_FOLDER -> folder(f, act)
                SetupStep.WHAT_TO_GET -> what(f, act)
                SetupStep.GO -> go(f)
                else -> done(f, act)
            }
        }
    }

    private fun SlotPageBuilder.finished(vararg what: String) {
        for (label in what) info(label, SetupText.CHECK_MARK)
    }

    private fun SlotPageBuilder.check(f: SetupFacts, act: SetupActions) {
        note(CloudUiText.hostOf(f.url).take(96))
        val failed = f.probe as? SetupProbe.Failed
        if (failed == null) {
            busy("CHECKING THE SERVER")
            return
        }
        val noPassword = failed.cause == SetupCheckFail.WRONG_LOGIN && !f.hasPassword
        body(if (noPassword) "Enter the password for this server." else failed.sentence)
        fun retry() = action("RETRY") { act.retry() }
        fun edit() = action("EDIT") { act.editServer() }
        when (failed.cause) {
            SetupCheckFail.NO_NETWORK, SetupCheckFail.SERVER_SILENT -> retry()
            SetupCheckFail.TAILSCALE -> {
                action("OPEN TAILSCALE") { act.openTailscale() }
                retry()
            }
            SetupCheckFail.WRONG_LOGIN, SetupCheckFail.CERTIFICATE, SetupCheckFail.PLAIN_HTTP -> edit()
            SetupCheckFail.OTHER -> { retry(); edit() }
        }
    }

    private fun SlotPageBuilder.deviceName(f: SetupFacts, act: SetupActions) {
        body(SetupText.nameTaken(f.deviceName))
        action("THIS IS THAT DEVICE") { act.sameDevice() }
        val long = "USE ${f.suggestedName}"
        if (long.length <= 28) action(long, key = "use-new") { act.useName(f.suggestedName) }
        else action("USE A NEW NAME", value = f.suggestedName, key = "use-new") { act.useName(f.suggestedName) }
        // The safe answer: two devices under one name share a request queue and a status file.
        start("use-new")
    }

    private fun SlotPageBuilder.folder(f: SetupFacts, act: SetupActions) {
        finished("SERVER")
        body(SetupText.FOLDER_HELP)
        if (f.folderChosen && !f.folderReadable) problem(SetupText.FOLDER_LOST)
        action("CHOOSE A FOLDER") { act.chooseFolder() }
    }

    private fun SlotPageBuilder.what(f: SetupFacts, act: SetupActions) {
        when (val listing = f.listing) {
            SetupListing.NotAsked, SetupListing.Loading -> busy("READING THE SERVER'S LIST")
            is SetupListing.Failed -> {
                body(listing.sentence)
                if (listing.tailscale) action("OPEN TAILSCALE") { act.openTailscale() }
                action("RETRY") { act.retry() }
                action("NOTHING NOW") { act.choose(SetupChoice.NOTHING) }
            }
            is SetupListing.Ready -> {
                val offer = listing.offer
                val words = ArrayList<String>()
                if (f.freeBytes >= 0) words.add(RomSyncPlan.fmt(f.freeBytes) + " free.")
                if (f.metered) words.add("Downloads wait for Wi-Fi.")
                if (offer.savesWithoutGame > 0) words.add(SetupText.noGame(offer.savesWithoutGame))
                note(words.joinToString(" "))
                fun row(label: String, set: SetupSet, choice: SetupChoice) {
                    val fits = SetupFlow.fits(set.bytes, f.freeBytes)
                    val value = if (fits) SetupText.games(set) else RomSyncPlan.fmt(set.bytes) + ", " + SetupText.NO_ROOM
                    action(label, value = value, enabled = fits) { act.choose(choice) }
                }
                row("GAMES I HAVE SAVES FOR", offer.withSaves, SetupChoice.WITH_SAVES)
                row("EVERYTHING", offer.everything, SetupChoice.EVERYTHING)
                nav("LET ME CHOOSE") { act.letMeChoose(this) }
                action("NOTHING NOW") { act.choose(SetupChoice.NOTHING) }
                start("GAMES I HAVE SAVES FOR")
            }
        }
    }

    /**
     * LET ME CHOOSE: one row per system. Auto-sync is offered only where it fits together with the other systems set to
     * it; a system already on Auto-sync keeps the value shown, and DONE waits until the whole fits.
     */
    fun choose(offer: SetupOffer, freeBytes: () -> Long, act: SetupActions) = SlotPage.menu("setup-choose", "LET ME CHOOSE") {
        val free = freeBytes()
        fun total() = offer.systems.filter { act.mode(it.dir) == RomMode.AUTO }.sumOf { it.bytes }
        if (free >= 0) note(RomSyncPlan.fmt(free) + " free.")
        for (system in offer.systems) {
            val now = act.mode(system.dir)
            val others = total() - if (now == RomMode.AUTO) system.bytes else 0L
            val fits = SetupFlow.fits(others + system.bytes, free)
            val modes = if (fits || now == RomMode.AUTO) listOf(RomMode.OFF, RomMode.ON_DEMAND, RomMode.AUTO)
            else listOf(RomMode.OFF, RomMode.ON_DEMAND)
            val size = sizeOf(system)
            choice(system.dir.uppercase(Locale.ROOT), modes.map { RomUiText.modeLabel(it) }, { modes.indexOf(now).coerceAtLeast(0) },
                key = "system:" + system.dir, note = if (fits) size else "$size. Auto-sync: ${SetupText.NO_ROOM}.") {
                act.setMode(system.dir, modes[it])
            }
        }
        val all = SetupFlow.fits(total(), free)
        if (!all) problem("Auto-sync is set for more than fits.")
        action("DONE", value = RomSyncPlan.fmt(total()), enabled = all) { act.choose(SetupChoice.CHOOSE) }
    }

    private fun sizeOf(system: SetupSystem): String = SetupText.count(system.games, "game") + ", " + RomSyncPlan.fmt(system.bytes)

    private fun SlotPageBuilder.go(f: SetupFacts) {
        note(SetupText.LEAVE)
        finished("SERVER", "ROM FOLDER")
        if (f.romTotal > 0) info("Games", "${f.romDone} of ${f.romTotal}")
        if (f.romNow.isNotEmpty()) info("NOW", f.romNow)
        info("Saves", "${f.savesRestored} restored")
        if (f.waiting > 0) info("Waiting for you", f.waiting.toString())
        if (f.romFailed > 0) info("Failed downloads", f.romFailed.toString())
        busy("WORKING")
    }

    private fun SlotPageBuilder.done(f: SetupFacts, act: SetupActions) {
        val lines = ArrayList<String>()
        lines.add(SetupText.DONE_TITLE)
        lines.add(SetupText.doneLine(f.romDone, f.savesRestored))
        if (f.romFailed > 0) lines.add(SetupText.count(f.romFailed, "download") + " failed: see ROM Sync.")
        if (f.waiting > 0) lines.add(SetupText.count(f.waiting, "question") + " waiting in Cloud Saves.")
        body(lines.joinToString("\n"))
        finished("SERVER", "ROM FOLDER")
        action("OK") { act.leave() }
    }
}
