package fyi.slot.konkr.setup

import fyi.slot.konkr.roms.RomMode
import fyi.slot.konkr.saves.cloud.CloudPreset
import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.PageNav
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupPagesTest {
    private val url = "https://name.example.ts.net"
    private val secret = "hunter2-not-a-real-one"
    private val gib = 1024L * 1024 * 1024
    private val offer = SetupOffer(
        SetupSet((1..37).map { "u$it" }.toSet(), gib + gib / 5),
        SetupSet((1..1204).map { "u$it" }.toSet(), 96 * gib),
        listOf(SetupSystem("gba", 900, 6 * gib), SetupSystem("psx", 304, 90 * gib)), 4)

    private val said = ArrayList<String>()
    private val modes = HashMap<String, RomMode>()
    private val act = object : SetupActions {
        override fun start() { said.add("start") }
        override fun folderOnly() { said.add("folderOnly") }
        override fun notNow() { said.add("notNow") }
        override fun back(from: SetupStep) { said.add("back $from") }
        override fun retry() { said.add("retry") }
        override fun editServer() { said.add("edit") }
        override fun openTailscale() { said.add("tailscale") }
        override fun sameDevice() { said.add("same") }
        override fun useName(name: String) { said.add("use $name") }
        override fun chooseFolder() { said.add("folder") }
        override fun choose(choice: SetupChoice) { said.add("choose $choice") }
        override fun letMeChoose(nav: PageNav) { said.add("letMe") }
        override fun mode(dir: String) = modes[dir] ?: RomMode.ON_DEMAND
        override fun setMode(dir: String, mode: RomMode) { modes[dir] = mode }
        override fun leave() { said.add("leave") }
    }

    private val base = SetupFacts(url = url, user = "me", hasPassword = true, deviceName = "odin3", probe = SetupProbe.Passed,
        folderChosen = true, folderReadable = true, listing = SetupListing.Ready(offer), freeBytes = 41 * gib)

    private fun page(step: SetupStep, f: SetupFacts = base): PageContent =
        SetupPages.step(step, { f }, act).content().also {
            assertEquals(emptyList<String>(), it.faults())
            assertFalse(it.toJson().contains(secret))
        }

    private fun labels(c: PageContent) = c.rows.filter { it.selectable }.map { it.label }

    @Test fun welcome() {
        val c = SetupPages.welcome(act).content()
        assertEquals("SET UP THIS DEVICE", c.title)
        assertEquals(listOf("SET UP FROM MY SERVER", "CHOOSE A ROM FOLDER ONLY", "NOT NOW"), labels(c))
        assertEquals(emptyList<String>(), c.faults())
    }

    @Test fun theFormNeverHoldsThePassword() {
        val preset = CloudPreset(url, "me", "odin3", secret)
        val form = SetupPages.form("", "", "", true, preset)
        assertEquals(url, form.url)
        assertEquals("me", form.user)
        assertEquals("", form.password)
        val c = SetupPages.server(form, "Device") {}.content()
        assertEquals(emptyList<String>(), c.faults())
        assertFalse(c.toJson().contains(secret))
        assertFalse(preset.toString().contains(secret))
    }

    @Test fun storedValuesWinOverThePresetAndNoPresetIsEmpty() {
        val form = SetupPages.form("https://other.example.ts.net", "you", "", false, CloudPreset(url, "me", "odin3"))
        assertEquals("https://other.example.ts.net", form.url)
        assertEquals("you", form.user)
        assertEquals("odin3", form.device)
        assertEquals("", SetupPages.form("", "", "", false, null).url)
    }

    @Test fun checkRowsPerCause() {
        val want = mapOf(
            SetupCheckFail.NO_NETWORK to listOf("RETRY"),
            SetupCheckFail.TAILSCALE to listOf("OPEN TAILSCALE", "RETRY"),
            SetupCheckFail.SERVER_SILENT to listOf("RETRY"),
            SetupCheckFail.WRONG_LOGIN to listOf("EDIT"),
            SetupCheckFail.CERTIFICATE to listOf("EDIT"),
            SetupCheckFail.PLAIN_HTTP to listOf("EDIT"),
            SetupCheckFail.OTHER to listOf("RETRY", "EDIT"),
        )
        assertEquals(SetupCheckFail.values().toSet(), want.keys)
        for ((cause, rows) in want) {
            assertEquals(cause.name, rows, labels(page(SetupStep.CHECK, base.copy(probe = SetupProbe.Failed(cause, "Why.")))))
        }
        assertTrue(labels(page(SetupStep.CHECK, base.copy(probe = SetupProbe.Running))).isEmpty())
        val c = page(SetupStep.CHECK, base.copy(hasPassword = false, probe = SetupProbe.Failed(SetupCheckFail.WRONG_LOGIN, "Why.")))
        assertEquals("Enter the password for this server.", c.body)
    }

    @Test fun nameClash() {
        val c = page(SetupStep.DEVICE_NAME, base.copy(suggestedName = "odin3-2"))
        assertEquals("A device called odin3 already syncs here.", c.body)
        assertEquals(listOf("THIS IS THAT DEVICE", "USE odin3-2"), labels(c))
        assertEquals("use-new", c.start)
        val long = page(SetupStep.DEVICE_NAME, base.copy(suggestedName = "x".repeat(38) + "-2"))
        assertEquals("USE A NEW NAME", long.rows.last().label)
    }

    @Test fun folder() {
        val c = page(SetupStep.ROM_FOLDER, base.copy(folderChosen = false, folderReadable = false))
        assertEquals(listOf("CHOOSE A FOLDER"), labels(c))
        assertEquals(null, c.problem)
        assertEquals(SetupText.FOLDER_LOST, page(SetupStep.ROM_FOLDER, base.copy(folderReadable = false)).problem)
    }

    @Test fun whatToGet() {
        val c = page(SetupStep.WHAT_TO_GET, base.copy(metered = true))
        assertEquals("GAMES I HAVE SAVES FOR", c.start)
        assertEquals("37 games, 1.2 GiB", c.rows[0].value)
        assertEquals("96.0 GiB, not enough room", c.rows[1].value)
        assertFalse(c.rows[1].selectable)
        assertEquals(listOf("GAMES I HAVE SAVES FOR", "LET ME CHOOSE", "NOTHING NOW"), labels(c))
        assertTrue(c.note!!.contains("Downloads wait for Wi-Fi."))
        assertTrue(c.note!!.contains("4 saves have no game on the server."))
        val big = page(SetupStep.WHAT_TO_GET, base.copy(metered = true, freeBytes = 1023 * gib,
            listing = SetupListing.Ready(offer.copy(savesWithoutGame = 1234))))
        assertEquals("1,204 games, 96.0 GiB", big.rows[1].value)
    }

    @Test fun listingLoadingAndFailed() {
        assertTrue(labels(page(SetupStep.WHAT_TO_GET, base.copy(listing = SetupListing.Loading))).isEmpty())
        val c = page(SetupStep.WHAT_TO_GET, base.copy(listing = SetupListing.Failed("The server isn't answering.", true)))
        assertEquals(listOf("OPEN TAILSCALE", "RETRY", "NOTHING NOW"), labels(c))
    }

    @Test fun letMeChooseOffersAutoSyncOnlyWhereItFits() {
        fun build() = SetupPages.choose(offer, { 41 * gib }, act).content().also { assertEquals(emptyList<String>(), it.faults()) }
        var c = build()
        assertEquals(listOf("GBA", "PSX", "DONE"), labels(c))
        val psx = c.rows[1]
        assertTrue(psx.note!!.contains(SetupText.NO_ROOM))
        repeat(4) { psx.step(1) }
        assertFalse(modes["psx"] == RomMode.AUTO)
        c.rows[0].step(1)
        assertEquals(RomMode.AUTO, modes["gba"])
        // Set elsewhere and too big: shown as it is, and DONE waits.
        modes["psx"] = RomMode.AUTO
        c = build()
        assertEquals("Auto-sync", c.rows[1].value)
        assertFalse(c.rows.last().selectable)
    }

    @Test fun goAndDone() {
        val f = base.copy(romTotal = 37, romDone = 3, romNow = "Downloading A", savesRestored = 12, waiting = 1)
        val go = page(SetupStep.GO, f)
        assertTrue(labels(go).isEmpty())
        assertEquals(SetupText.LEAVE, go.note)
        assertEquals("3 of 37", go.rows.first { it.label == "Games" }.value)
        assertEquals("12 restored", go.rows.first { it.label == "Saves" }.value)
        val done = page(SetupStep.DONE, f.copy(romDone = 37, savesRestored = 31, waiting = 0))
        assertEquals("Set up from your server\n37 games, 31 saves", done.body)
        assertEquals(listOf("OK"), labels(done))
    }

    @Test fun bGoesBack() {
        for (step in SetupStep.values().filter { it != SetupStep.SERVER }) page(step).onBack!!.invoke(nav)
        assertEquals(SetupStep.values().size - 1, said.count { it.startsWith("back ") })
    }

    private val nav = object : PageNav {
        override fun isCurrent(page: fyi.slot.konkr.ui.SlotPage) = true
        override fun open(page: fyi.slot.konkr.ui.SlotPage) {}
        override fun replace(page: fyi.slot.konkr.ui.SlotPage) {}
        override fun back() {}
        override fun close() {}
        override fun update() {}
        override var busy = false
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {}
    }
}
