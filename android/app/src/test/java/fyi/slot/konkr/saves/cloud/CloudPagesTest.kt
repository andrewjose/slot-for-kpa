package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import fyi.slot.konkr.saves.cloud.android.MissingAnswer
import fyi.slot.konkr.saves.testutil.testGame
import fyi.slot.konkr.ui.PageCursor
import fyi.slot.konkr.ui.PageInput
import fyi.slot.konkr.ui.PageSurface
import fyi.slot.konkr.ui.PageContent
import fyi.slot.konkr.ui.RowKind
import fyi.slot.konkr.ui.SlotPage
import fyi.slot.konkr.ui.SlotPageMemory
import fyi.slot.konkr.ui.SlotPageSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * The Cloud Saves pages. The literals of the conflict and launch pages are copied from the dialogs of a819772b
 * (CloudUi.kt, CloudStatesUi.kt): a change there is a change to what the player is asked about a save.
 */
class CloudPagesTest {
    private val done = ArrayList<String>()
    private var time = 0L

    private val session = SlotPageSession(object : PageSurface {
        override fun render(content: PageContent, cursor: PageCursor, busy: Boolean, newPage: Boolean) {}
        override fun dismiss() { done.add("closed") }
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {
            done.add("prompt $title [$initial] $hint")
            typed?.let { onDone(it) }
        }
        override fun failed(error: Exception) = throw error
        override fun now() = time
    })
    private var typed: String? = null

    @Before fun forget() = SlotPageMemory.clear()

    private val t: (Long) -> String = { "T$it" }
    private val game = testGame("Zelda.gba", "mGBA")

    private fun conflict(missing: Boolean = false) = CloudConflict(game, game.primaryKey, "l", 8192, 1L, "\"e\"", "r", 32768, 2L,
        ConflictReason.CHANGED_BOTH, remoteMissing = missing)

    private fun labels(p: SlotPage) = p.content().rows.map { it.label }
    private fun startsOn(p: SlotPage) = p.content().let { PageCursor.first(it).row(it)?.label }
    private fun sound(p: SlotPage) = assertEquals(emptyList<String>(), p.content().faults())

    /** Presses row [label] of [p], shown alone. */
    private fun press(p: SlotPage, label: String) {
        session.close()
        session.open(p)
        done.clear()
        session.tap(p.content().rows.indexOfFirst { it.label == label })
    }

    private val conflictActs = object : CloudPages.ConflictActions {
        override fun card(cloud: Boolean) { done.add("card $cloud") }
        override fun resolve(resolution: Resolution) { done.add(name(resolution)) }
        override fun keepBoth() { done.add("both?") }
        override fun restorePrevious() { done.add("previous?") }
    }

    private fun name(r: Resolution) = when (r) {
        Resolution.KeepCloud -> "cloud"
        Resolution.KeepDevice -> "device"
        is Resolution.KeepBoth -> "both ${r.winner}"
    }

    // --- conflict pages: byte-equal to the dialogs they replace ------------------------------------------

    @Test fun chooseASave() {
        val cards = CloudPages.Cards()
        val p = CloudPages.conflict(conflict(), "Odin", cards, t, conflictActs)
        val c = p.content()
        assertEquals("CHOOSE A SAVE", c.title)
        assertEquals("Zelda: Both changed since the last sync.", c.body)
        assertEquals(listOf("THIS DEVICE (Odin)", "Saved T1 · 8 KiB"), c.rows[0].lines)
        assertEquals(listOf("CLOUD", "Saved T2 · 32 KiB"), c.rows[1].lines)
        assertEquals(listOf("KEEP CLOUD", "KEEP THIS DEVICE", "KEEP BOTH", "RESTORE PREVIOUS", "LATER"), labels(p).drop(2))
        assertEquals("THIS DEVICE (Odin)", startsOn(p)) // a card, which asks once more
        assertTrue(c.question)
        assertFalse(c.rows.any { it.kind == RowKind.DANGER })
        sound(p)
        for ((label, does) in listOf("THIS DEVICE (Odin)" to "card false", "CLOUD" to "card true", "KEEP CLOUD" to "cloud",
            "KEEP THIS DEVICE" to "device", "KEEP BOTH" to "both?", "RESTORE PREVIOUS" to "previous?", "LATER" to "closed")) {
            press(p, label)
            assertEquals(listOf(does), done)
        }
    }

    @Test fun withNoCloudCopyItStartsOnLaterAndTheCloudCardIsDead() {
        val p = CloudPages.conflict(conflict(missing = true), "", CloudPages.Cards(), t, conflictActs)
        assertEquals(listOf("THIS DEVICE", "CLOUD", "KEEP THIS DEVICE", "RESTORE PREVIOUS", "LATER"), labels(p))
        assertEquals(listOf("CLOUD", "No copy in the cloud"), p.content().rows[1].lines)
        assertEquals("LATER", startsOn(p))
        press(p, "CLOUD")
        assertEquals(emptyList<String>(), done)
        sound(p)
    }

    @Test fun lateCardPicturesDontMoveTheCursor() {
        val cards = CloudPages.Cards()
        val p = CloudPages.conflict(conflict(), "Odin", cards, t, conflictActs)
        session.open(p)
        session.key(PageInput.DOWN) // onto the cloud card
        assertEquals("CLOUD", session.cursor!!.row(session.content!!)!!.label)
        cards.cloud = "picture"
        cards.cloudDevice = "KPA"
        session.update()
        assertEquals("CLOUD (from KPA)", session.cursor!!.row(session.content!!)!!.label)
    }

    @Test fun aSecondPressAnswersNothingOnTheNextQuestion() {
        val next = CloudPages.conflict(conflict().copy(key = game.primaryKey.withExt("rtc")), "", CloudPages.Cards(), t, conflictActs)
        time = 1_000L
        session.open(CloudPages.progress("CHOOSE A SAVE", "APPLYING"))
        session.replace(next)
        session.key(PageInput.A, 1_100L)
        assertEquals(emptyList<String>(), done)
        session.key(PageInput.A, 1_300L)
        assertEquals(listOf("card false"), done) // this device's card, which only asks
    }

    @Test fun cardConfirmations() {
        val cloud = CloudPages.confirmCard(conflict(), cloud = true) { done.add(name(it)) }
        assertEquals("CHOOSE A SAVE", cloud.title)
        assertEquals("Use the cloud copy of Zelda? This device's copy is backed up first (Save Backups > Backups).", cloud.content().body)
        assertEquals(listOf("USE THE CLOUD COPY", "BACK"), labels(cloud))
        press(cloud, "USE THE CLOUD COPY")
        assertEquals(listOf("cloud"), done)
        val device = CloudPages.confirmCard(conflict(), cloud = false) { done.add(name(it)) }
        assertEquals("Keep this device's copy of Zelda? The cloud's copy is kept in the server's _versions folder.", device.content().body)
        assertEquals(listOf("KEEP THIS DEVICE'S COPY", "BACK"), labels(device))
        press(device, "KEEP THIS DEVICE'S COPY")
        assertEquals(listOf("device"), done)
        for (p in listOf(cloud, device)) { assertEquals(labels(p)[0], startsOn(p)); sound(p) }
    }

    @Test fun keepBoth() {
        val p = CloudPages.keepBoth(conflict()) { done.add(name(it)) }
        assertEquals("KEEP BOTH", p.title)
        assertEquals("Which copy should Zelda use now? The other one is kept in the cloud's _versions folder and in " +
            "_replaced on this device.", p.content().body)
        assertEquals(listOf("USE THE CLOUD COPY", "USE THIS DEVICE'S COPY", "BACK"), labels(p))
        assertEquals("USE THE CLOUD COPY", startsOn(p))
        press(p, "USE THE CLOUD COPY"); assertEquals(listOf("both CLOUD"), done)
        press(p, "USE THIS DEVICE'S COPY"); assertEquals(listOf("both DEVICE"), done)
        sound(p)
    }

    private val question = StateIndex.Question("mGBA", "Zelda", "l", 2048, 5L, "r", "\"e\"", 4096, 7L, "Odin")

    @Test fun chooseASaveState() {
        val p = CloudPages.stateQuestion("Zelda", question, "KPA", CloudPages.Cards(), t,
            { done.add("card $it") }, { done.add("resolve $it") }, { done.add("later") })
        val c = p.content()
        assertEquals("CHOOSE A SAVE STATE", c.title)
        assertEquals("Zelda: both this device's resume state and the cloud's changed. Which moment should both devices resume from?", c.body)
        assertEquals(listOf("THIS DEVICE'S STATE (KPA)", "CLOUD STATE (from Odin)", "KEEP CLOUD", "KEEP THIS DEVICE", "LATER"), labels(p))
        assertEquals("THIS DEVICE'S STATE (KPA)", startsOn(p))
        sound(p)
        for ((label, does) in listOf("THIS DEVICE'S STATE (KPA)" to "card false", "CLOUD STATE (from Odin)" to "card true",
            "KEEP CLOUD" to "resolve true", "KEEP THIS DEVICE" to "resolve false", "LATER" to "later")) {
            press(p, label)
            assertEquals(listOf(does), done)
        }
        val yes = CloudPages.confirmState("Zelda", true) { done.add("yes") }
        assertEquals(listOf("USE THE CLOUD STATE", "BACK"), labels(yes))
        assertEquals("Use the cloud's save state of Zelda on this device? This device's state is kept in the autosave backups (RESTORE AUTOSAVE).", yes.content().body)
        assertEquals(listOf("KEEP THIS DEVICE'S STATE", "BACK"), labels(CloudPages.confirmState("Zelda", false) {}))
        assertTrue("and upload it" in CloudPages.confirmState("Zelda", false) {}.content().body.orEmpty())
        // A state that is not known to go with a save stays here, and the page says so.
        val stays = CloudPages.confirmState("Zelda", false, sent = false) {}
        assertEquals(listOf("KEEP THIS DEVICE'S STATE", "BACK"), labels(stays))
        assertTrue("isn't uploaded" in stays.content().body.orEmpty())
        sound(stays)
    }

    @Test fun launchQuestions() {
        fun <T> check(title: String, text: String, yes: String, no: String, ifYes: T, ifNo: T, page: ((T) -> Unit) -> SlotPage) {
            val p = page { done.add("$it") }
            assertEquals(title, p.title)
            assertEquals(text, p.content().body)
            assertEquals(listOf(yes, no), labels(p))
            assertEquals(yes, startsOn(p))
            assertTrue(p.question)
            sound(p)
            press(p, yes); assertEquals(listOf("$ifYes"), done)
            press(p, no); assertEquals(listOf("$ifNo"), done)
        }
        check("YOUR SYNCED SAVE", "No save for Zelda on this device. The cloud has the save you synced (cloud copy, 8 KiB): " +
            "use it? (slot.'s own older copy is offered next if you say no.)", "USE CLOUD SAVE", "NOT THIS ONE", MissingAnswer.USE, MissingAnswer.WITHOUT) {
            CloudPages.yourSyncedSave("Zelda", "cloud copy, 8 KiB", it) }
        check("NO SAVE FOUND", "No save for Zelda on this device. Use the cloud copy, 8 KiB?", "USE IT", "START WITHOUT",
            MissingAnswer.USE, MissingAnswer.WITHOUT) { CloudPages.noSaveFound("Zelda", "cloud copy, 8 KiB", answer = it) }
        assertTrue(CloudPages.noSaveFound("Zelda", "copy", playedOn = true) {}.content().body!!.endsWith(" Your place here is kept in the autosave backups."))
        check("CLOUD SAVE CHANGED", "The cloud save for Zelda changed on another device (cloud copy); this device's did not. " +
            "Use the cloud one? This device's save is backed up first.", "USE CLOUD SAVE", "KEEP THIS DEVICE'S", true, false) {
            CloudPages.cloudSaveChanged("Zelda", "cloud copy", it) }
    }

    // --- other confirmations: nothing is changed by the row they start on ---------------------------------------

    @Test fun confirmationsStartOnTheRowThatChangesNothing() {
        val copy = SaveCopy("slot-saves/mGBA/Zelda.srm", true, 8192, 5L, null, null)
        val state = StateCopy("s", true, 100, null, null)
        val slot = SlotTarget(2, ".state2", empty = true, madeMs = 0L, why = null)
        val pages = listOf(
            CloudPages.firstSync("plan") { done.add("ran") } to "NOT NOW",
            CloudPages.restorePrevious("q") { done.add("ran") } to "CANCEL",
            CloudPages.confirmAutosave("q") { done.add("ran") } to "CANCEL",
            CloudPages.syncPaused("Zelda") { done.add("ran") } to "CANCEL",
            CloudPages.pullSave("Zelda", copy, emptyList(), t) { done.add("ran") } to "BACK",
            CloudPages.pullSave("Zelda", copy, listOf(ConflictReason.BLANK), t) { done.add("ran") } to "BACK",
            CloudPages.pullState("Zelda", state, slot, unknownRom = false) { done.add("ran") } to "BACK",
            CloudPages.pullState("Zelda", state, slot, unknownRom = true) { done.add("ran") } to "BACK",
            CloudPages.putBackState("Zelda") { done.add("ran") } to "NOT NOW",
        )
        for ((p, safe) in pages) {
            assertEquals(safe, startsOn(p))
            assertTrue(p.question)
            sound(p)
            session.close()
            session.open(p)
            done.clear()
            session.key(PageInput.A)
            assertEquals("${p.id}: $done", listOf("closed"), done)
        }
        assertTrue(CloudPages.pullSave("Zelda", copy, listOf(ConflictReason.BLANK), t) {}.content().body!!
            .startsWith("Careful: The new copy looks blank. Put this cloud copy of Zelda"))
        assertEquals(listOf("PULL ANYWAY", "BACK"), labels(CloudPages.pullSave("Zelda", copy, listOf(ConflictReason.BLANK), t) {}))
    }

    // --- Cloud Saves -----------------------------------------------------------------------------------------

    private fun view(loading: Boolean = false, syncing: Boolean = false, choices: Int = 0, applying: Boolean = false,
                     warnings: List<String> = emptyList()) =
        CloudPages.MainView(loading, "note", "pc as user", "2026-12-21 12:30", warnings, "details", syncing, choices, applying)

    private val mainActs = object : CloudPages.MainActions {
        override fun sync() { done.add("sync") }
        override fun cancel() { done.add("cancel") }
        override fun test() { done.add("test") }
        override fun account() { done.add("account") }
        override fun options() { done.add("options") }
        override fun choose() { done.add("choose") }
        override fun waiting() { done.add("waiting") }
        override fun retry() { done.add("retry") }
        override fun openTailscale() { done.add("tailscale") }
    }

    @Test fun cloudSavesPage() {
        var v = view(loading = true)
        val p = CloudPages.main({ v }, mainActs)
        session.open(p)
        assertNull(session.cursor!!.row(session.content!!))
        v = view(choices = 3)
        session.update()
        assertEquals("SYNC NOW", session.cursor!!.row(session.content!!)!!.label)
        assertEquals(listOf("SERVER", "LAST SYNC", "SYNC NOW", "TEST CONNECTION", "SERVER AND LOGIN", "OPTIONS", "CHOOSE SAVES"), labels(p))
        assertEquals("3", p.content().rows.last().value)
        sound(p)
        v = view(syncing = true)
        session.update()
        val row = session.cursor!!.row(session.content!!)!!
        assertEquals("SYNC NOW" to "Running", row.label to row.value)
        // Review finding 10: a second A never stops the sync the first one started; X does.
        done.clear()
        session.key(PageInput.A)
        assertEquals(emptyList<String>(), done)
        assertTrue(session.content!!.legend(row).any { it.key == "X" && it.word == "Cancel Sync" })
        session.key(PageInput.X)
        assertEquals(listOf("cancel"), done)
        assertFalse(view().let { CloudPages.main({ it }, mainActs).content().extras.any { e -> e.word == "Cancel Sync" } })
        assertTrue(p.content().rows.any { it.kind == RowKind.BUSY })
        sound(p)
        // Review finding 11: nothing offers to cancel an answer that is being applied, whatever else runs.
        for (syncing in listOf(true, false)) {
            v = view(choices = 1, applying = true, syncing = syncing)
            session.update()
            assertEquals(emptyList<String>(), session.content!!.extras.map { it.word })
            done.clear()
            session.key(PageInput.A)
            session.key(PageInput.X)
            assertEquals(emptyList<String>(), done)
            sound(p)
        }
        v = view(choices = 1, applying = true, warnings = listOf("a", "b"))
        assertFalse(p.content().rows.last().enabled)
        assertEquals("2, see Help", p.content().rows[2].value)
        v = view(warnings = listOf("a"))
        assertEquals("a", p.content().rows[2].value)
        for ((label, does) in listOf("SYNC NOW" to "sync", "TEST CONNECTION" to "test", "SERVER AND LOGIN" to "account", "OPTIONS" to "options")) {
            press(p, label); assertEquals(listOf(does), done)
        }
    }

    @Test fun nowComesFirstAndTroubleHasItsRows() {
        fun main(cause: ReachCause?, waiting: Int = 0, choices: Int = 0, syncing: Boolean = false) = CloudPages.main({
            CloudPages.MainView(false, "note", "pc", "x", emptyList(), "details", syncing, choices, false, now = "Checking for newer saves",
                waiting = waiting, unreachable = cause)
        }, mainActs)
        val rest = listOf("SYNC NOW", "TEST CONNECTION", "SERVER AND LOGIN", "OPTIONS")
        val head = listOf("NOW", "SERVER", "LAST SYNC")
        assertEquals(head + rest, labels(main(null)))
        assertEquals("Checking for newer saves", main(null).content().rows[0].value)
        assertEquals(head + "TRY AGAIN" + rest, labels(main(ReachCause.SERVER_SILENT)))
        val ts = main(ReachCause.TAILSCALE_DOWN, waiting = 3, choices = 1)
        assertEquals(head + "TRY AGAIN" + "OPEN TAILSCALE" + rest + "CHOOSE SAVES" + "WAITING FOR YOU", labels(ts))
        sound(ts)
        press(ts, "TRY AGAIN"); assertEquals(listOf("retry"), done)
        press(ts, "OPEN TAILSCALE"); assertEquals(listOf("tailscale"), done)
        press(ts, "WAITING FOR YOU"); assertEquals(listOf("waiting"), done)
        assertFalse("TRY AGAIN" in labels(main(ReachCause.NO_NETWORK, syncing = true))) // it is trying
    }

    // --- T3 and ST5 at a launch ------------------------------------------------------------------------------

    private fun launchRows(p: SlotPage, vararg rows: Pair<String, CloudPages.LaunchAnswer>) {
        sound(p)
        assertTrue(p.question) // it always starts on its first row
        assertEquals(rows.map { it.first }, labels(p))
        assertEquals(rows[0].first, startsOn(p))
        for ((label, answer) in rows) { press(p, label); assertEquals(listOf("$answer"), done) }
    }

    private val say: (CloudPages.LaunchAnswer) -> Unit = { done.add("$it") }

    @Test fun theLaunchPagesOfAServerThatIsAway() {
        val away = Reach.sentence(ReachCause.SERVER_SILENT)
        val missing = CloudPages.saveNotReached("Zelda", away, false, say)
        assertEquals("CLOUD SAVE NOT REACHED", missing.title)
        assertEquals("The server isn't answering. The PC may be off, asleep or restarting. Zelda has a save in the cloud and none on this " +
            "device. Starting now begins a new game. Your cloud save stays, and slot asks before anything replaces it.", missing.content().body)
        launchRows(missing, "TRY AGAIN" to CloudPages.LaunchAnswer.RETRY, "BACK" to CloudPages.LaunchAnswer.BACK,
            "START NEW ANYWAY" to CloudPages.LaunchAnswer.START)
        val unchecked = CloudPages.notChecked("Zelda", Reach.sentence(ReachCause.TAILSCALE_DOWN), true, say)
        assertEquals("CLOUD NOT CHECKED", unchecked.title)
        assertEquals("Tailscale isn't connected on this device. slot can't tell whether another device has a newer save or save state for " +
            "Zelda. If both changed, slot asks which to keep.", unchecked.content().body)
        launchRows(unchecked, "TRY AGAIN" to CloudPages.LaunchAnswer.RETRY, "START ANYWAY" to CloudPages.LaunchAnswer.START,
            "BACK" to CloudPages.LaunchAnswer.BACK, "OPEN TAILSCALE" to CloudPages.LaunchAnswer.TAILSCALE)
    }

    @Test fun thePageOfAGameThatWasPlayedOnElsewhere() {
        fun page(device: String?, time: String) = CloudPages.movedOn("Zelda", device, time) { done.add("$it") }
        val p = page("Odin", "2026-12-23 10:10")
        assertEquals("PLAYED ON ANOTHER DEVICE", p.title)
        assertEquals("Odin played Zelda on since you left it here (2026-12-23 10:10). The game that is loaded is the older one. " +
            "If you eject, start it again to go on from the other one; this device's save goes to Save Backups. " +
            "If you keep playing, nothing is replaced, and slot. asks which one to keep after you eject.", p.content().body)
        assertTrue(page(null, "").content().body!!.startsWith("Another device played Zelda on since you left it here. The game"))
        for ((label, answer) in listOf("EJECT AND USE THAT ONE" to "EJECT", "KEEP PLAYING HERE" to "KEEP")) {
            done.clear()
            press(p, label)
            assertEquals(listOf(answer), done)
        }
    }

    @Test fun theLaunchPagesOfASaveState() {
        fun missing(why: StateLaunch.Missing, device: String? = "Odin", made: Long = 5L, cause: String = "") =
            CloudPages.stateNotHere(StateLaunch.NotHere(game, why, device, made, "k"), cause, t, say)
        val p = missing(StateLaunch.Missing.ANNOUNCED)
        assertEquals("SAVE STATE NOT HERE YET", p.title)
        assertEquals("Odin has a newer moment of ${game.title} (${t(5L)}). It hasn't arrived on the server yet.", p.content().body)
        launchRows(p, "TRY AGAIN" to CloudPages.LaunchAnswer.RETRY, "START WITHOUT IT" to CloudPages.LaunchAnswer.START,
            "BACK" to CloudPages.LaunchAnswer.BACK)
        assertEquals("Another device has a newer moment of ${game.title}. It couldn't be downloaded. The server isn't answering.",
            missing(StateLaunch.Missing.NOT_DOWNLOADED, null, 0L, "The server isn't answering.").content().body)
        assertTrue(missing(StateLaunch.Missing.UPLOADING).content().body!!.endsWith("It hasn't arrived on the server yet."))

        val offer = StateOffer(game, StateMeta("s", 9L, "\"e\"", 5L, "A device with a very long name", "v", "mGBA", "none"), downloaded = false)
        val two = CloudPages.twoStates(StateLaunch.Both(offer, 7L), t, say)
        assertEquals("TWO SAVE STATES", two.title)
        sound(two)
        assertEquals(listOf(t(5L), t(7L), null), two.content().rows.map { it.value })
        assertTrue(labels(two)[0].startsWith("USE A device") && labels(two)[0].endsWith("'S"))
        launchRows(two, labels(two)[0] to CloudPages.LaunchAnswer.USE, "RESUME THIS ONE" to CloudPages.LaunchAnswer.START,
            "BACK" to CloudPages.LaunchAnswer.BACK)
        val warned = CloudPages.twoStates(StateLaunch.Both(offer, 0L, otherRom = true, tiny = true), t, say).content()
        assertTrue(warned.body!!.contains("another version of this ROM") && warned.body!!.endsWith("One of the two is unusually small."))
        assertEquals("time unknown", warned.rows[1].value)

        val rom = CloudPages.stateOfOtherRom(offer, t, say)
        assertEquals("SAVE STATE FROM ANOTHER ROM VERSION", rom.title)
        launchRows(rom, "START FROM THE SAVE" to CloudPages.LaunchAnswer.START, "TRY THE STATE" to CloudPages.LaunchAnswer.USE,
            "BACK" to CloudPages.LaunchAnswer.BACK)
    }

    @Test fun keepSavesInSync() {
        val p = CloudPages.keepInSync { done.add("$it") }
        assertEquals("KEEP SAVES IN SYNC?", p.title)
        assertEquals("slot can get your newest saves whenever it starts or comes back, and upload them when you eject. A save that changed on " +
            "two devices still asks you first. Now it syncs only when you press Sync Now.", p.content().body)
        assertEquals(listOf("SYNC AUTOMATICALLY", "KEEP MANUAL"), labels(p))
        assertEquals("SYNC AUTOMATICALLY", startsOn(p))
        sound(p)
        press(p, "SYNC AUTOMATICALLY"); assertEquals(listOf("true"), done)
        press(p, "KEEP MANUAL"); assertEquals(listOf("false"), done)
    }

    // --- WAITING FOR YOU -------------------------------------------------------------------------------------

    @Test fun everythingThatWaitsHasAReasonAndOneAction() {
        val items = listOf(WaitItem.SaveQuestion(game), WaitItem.StateQuestion(game), WaitItem.Held(game), WaitItem.Uncopied(game),
            WaitItem.Stuck(game, state = false), WaitItem.Stuck(game, state = true),
            WaitItem.Gone(StateId("Genesis Plus GX", "Zelda"), state = false), WaitItem.Gone(StateId("mGBA", "Zelda"), state = true)) +
            StateNeedKind.values().map { WaitItem.Need(StateNeed(game, it, "sha", "why")) }
        val list = CloudPages.waiting({ items }) { done.add(CloudPages.waitKey(it)) }
        sound(list)
        assertEquals(items.size, list.content().rows.size)
        for (item in items) {
            val left = ArrayList<StateNeed>()
            val gone = ArrayList<WaitItem.Gone>()
            val p = CloudPages.waitItem(item, { done.add("$it") }, { left.add(it) }, { gone.add(it) })
            sound(p)
            val action = CloudPages.waitText(item).action
            assertEquals(listOfNotNull(action?.row, if (item is WaitItem.Need || item is WaitItem.Gone) "LEAVE IT" else null, "BACK"), labels(p))
            if (action != null) { press(p, action.row); assertEquals(listOf("$action"), done) }
            if (item is WaitItem.Need) { press(p, "LEAVE IT"); assertEquals(listOf(item.need), left) }
            if (item is WaitItem.Gone) { press(p, "LEAVE IT"); assertEquals(listOf(item), gone) }
        }
        assertEquals("Nothing is waiting any more.", CloudPages.waiting({ emptyList() }) {}.content().note)
    }

    @Test fun onlyWorkThatMayStopOffersCancel() {
        fun words(p: SlotPage) = p.content().also { sound(p) }.extras.map { it.word }
        assertEquals(emptyList<String>(), words(CloudPages.applying("CHOOSE A SAVE", "q")))
        assertEquals("APPLYING YOUR CHOICE", CloudPages.applying("CHOOSE A SAVE", "q").content().rows.single().label)
        assertEquals(listOf("Cancel Sync"), words(CloudPages.progress("CLOUD SAVES", "SYNCING", cancel = {})))
        assertEquals(listOf("Cancel"), words(CloudPages.progress("PULL THIS SAVE", "W", cancel = {}, cancelWord = "Cancel")))
        assertEquals(listOf("Cancel"), words(CloudPages.copies(CloudPages.Copies(game), "", t, { false }, {}, {}, { _, _ -> })))
    }

    @Test fun notesOfTheCloudSavesPageFit() {
        fun note(url: String, user: String = "u", mode: SyncMode = SyncMode.MANUAL, first: Boolean? = false, n: Int = 0) =
            CloudUiText.pageNote(url, user, mode, first, n)
        val ok = "https://pc.ts.net"
        assertEquals("No server set: choose Server and Login.", note(""))
        assertEquals("No user set: choose Server and Login.", note(ok, user = ""))
        assertEquals("1 save needs your choice: Choose Saves.", note(ok, n = 1, first = true))
        assertEquals("First sync pending: Sync Now shows its plan.", note(ok, first = true))
        assertEquals(CloudUiText.modeNote(SyncMode.AUTOMATIC), note(ok, mode = SyncMode.AUTOMATIC, first = true)) // it runs by itself
        val all = SyncMode.values().map { note(ok, mode = it) } + listOf(note("http://pc.ts.net"), note("ftp://pc"), note("https://a:b@pc/")) +
            listOf(true, false).flatMap { listOf(CloudUiText.waitNote(it), CloudUiText.statesNote(it), CloudUiText.pauseNote(it), CloudUiText.tailscaleNote(it)) } +
            SyncTimeouts.CHOICES.map { CloudUiText.timeoutNote(it) } + CloudUiText.BUDGET_NOTE + CloudUiText.UNDO_NOTE +
            CloudUiText.RUNNING_NOTE + CloudUiText.APPLYING_NOTE
        for (n in all) assertTrue("$n", PageContent.wrappedLines(n, PageContent.NOTE_CHARS) <= 2)
    }

    @Test fun lastSyncAsAValue() {
        assertEquals("Not synced yet", CloudUiText.lastSync(""))
        assertEquals("2026-12-21 12:30", CloudUiText.lastSync("Synced 2026-12-21 12:30: uploaded 1, downloaded 0."))
        assertEquals("2026-12-21 12:30, errors", CloudUiText.lastSync("Synced 2026-12-21 12:30: uploaded 1, downloaded 0, 1 failed. Last error: x."))
        assertEquals("2026-12-21 12:30, errors",
            CloudUiText.lastSync("Synced 2026-12-21 12:30: uploaded 1, downloaded 0. | save states: uploaded 0, downloaded 0, 2 failed"))
        assertEquals("Failed 2026-12-21 12:30", CloudUiText.lastSync("Last try 2026-12-21 12:30: the server could not be reached."))
        assertEquals("Timed out", CloudUiText.lastSync("Timed out after 2 min: 5 saves synced, 12 left, press SYNC NOW to continue."))
        assertEquals("Cancelled", CloudUiText.lastSync("Cancelled: press SYNC NOW to continue."))
        assertEquals("Waiting for your OK", CloudUiText.lastSync("First sync waiting for your OK (SYNC NOW)."))
    }

    // --- Server and Login ----------------------------------------------------------------------------------------

    @Test fun theFormNeverShowsTheStoredPasswordAndSavesOnlyOnSave() {
        val form = CloudPages.AccountForm("https://pc.ts.net", "user", "Odin", hadPassword = true)
        val p = CloudPages.account(form, "Model") { done.add("save ${form.password}") }
        assertEquals(listOf("SERVER ADDRESS", "USER", "PASSWORD", "DEVICE NAME", "SAVE", "CANCEL"), labels(p))
        assertEquals("", p.content().rows[2].value)
        sound(p)
        assertEquals("SERVER ADDRESS", startsOn(p))
        press(p, "PASSWORD")
        assertEquals(listOf("prompt PASSWORD [] Leave empty to keep the saved one"), done)
        typed = " pw "
        press(p, "PASSWORD")
        assertEquals(" pw ", form.password) // as typed
        assertFalse(p.toJson().contains("pw"))
        assertNull(form.check("https://pc.ts.net", "user"))
        press(p, "SAVE")
        assertEquals(listOf("save  pw "), done)
        press(p, "CANCEL")
        assertEquals(listOf("closed"), done)
    }

    @Test fun whatAFormMustHave() {
        fun check(url: String, user: String, password: String = "") =
            CloudPages.AccountForm(url, user, "", true).also { it.password = password }.check("https://pc.ts.net", "user")
        assertNull(check("https://pc.ts.net/", "user"))
        assertEquals("Enter the server address.", check("", "user"))
        assertTrue(check("http://pc.ts.net", "user")!!.startsWith("Plain http:// is refused"))
        assertEquals("Enter the user.", check("https://pc.ts.net", " "))
        assertEquals("Enter the password for the new server.", check("https://other.ts.net", "user"))
        assertEquals("Enter the password for the new server.", check("https://pc.ts.net", "guest"))
        assertNull(check("https://other.ts.net", "user", "pw"))
        val form = CloudPages.AccountForm("", "", "", false)
        form.problem = "Enter the server address."
        val p = CloudPages.account(form, "") {}
        assertEquals("Enter the server address.", p.content().problem)
        typed = "https://pc.ts.net"
        press(p, "SERVER ADDRESS")
        assertNull(form.problem)
    }

    // --- Options -------------------------------------------------------------------------------------------------

    @Test fun options() {
        val prefs = CloudPrefs(MemoryKeyValueStore(), "dev")
        var states = true
        var undo: String? = null
        val p = CloudPages.options(prefs, { states }, { states = it }, { undo }, { done.add("mode") }) { done.add("undo") }
        fun rows() = p.content().rows.map { "${it.label}=${it.value}" }
        assertEquals(listOf("SYNC MODE=MANUAL", "WAIT FOR CLOUD CHECK=On", "LAUNCH CHECK WAIT=10 s", "SYNC TIMEOUT=2 min",
            "SYNC SAVE STATES=On", "START TAILSCALE=On"), rows())
        session.open(p)
        session.key(PageInput.RIGHT)
        assertEquals(SyncMode.AUTOMATIC, prefs.mode)
        assertTrue(session.content!!.noteFor(session.cursor!!.row(session.content!!))!!.startsWith("Automatic: "))
        session.key(PageInput.LEFT); session.key(PageInput.LEFT)
        assertEquals(SyncMode.OFF, prefs.mode)
        session.key(PageInput.DOWN); session.key(PageInput.A)
        assertFalse(prefs.waitBeforeLaunch)
        assertEquals(listOf("mode", "mode", "mode"), done)
        assertTrue(prefs.autoAsked) // chosen by hand: no question later
        session.key(PageInput.DOWN); session.key(PageInput.RIGHT)
        assertEquals(20_000L, prefs.launchBudgetMs)
        session.key(PageInput.DOWN); session.key(PageInput.LEFT)
        assertEquals(60_000L, prefs.syncTimeoutMs)
        session.key(PageInput.DOWN); session.key(PageInput.RIGHT)
        assertFalse(states)
        session.key(PageInput.DOWN); session.key(PageInput.A)
        assertFalse(prefs.startTailscale)
        undo = "Zelda"
        assertEquals("UNDO CLOUD STATE=Zelda", rows().last())
        sound(p)
    }

    // --- report, copies, autosaves ------------------------------------------------------------------------------------

    @Test fun report() {
        val r = SyncReport()
        r.pushed.add(game.primaryKey)
        r.errors.add("Game.srm: server error 500")
        r.notices.add("Zelda: something")
        val states = StateReport().apply { manualPushed.add("Zelda"); skipped.add("x: why") }
        assertEquals(listOf("SAVES" to "1 up, 0 down", "SAVE STATES" to "1 up, 0 down", "TO CHOOSE" to "2", "FAILED" to "1", "LEFT ALONE" to "1"),
            CloudPages.reportRows(r, states, 2))
        assertEquals("Downloaded over the save on this device: Zelda and 1 more. Each one's previous save is in its Save Backups; " +
            "RESTORE PREVIOUS puts it back.\nZelda: something\nFailed: Game.srm: server error 500\n" +
            "Left alone, nothing was changed:\nx: why\nclock",
            CloudPages.reportText(r, states, listOf(game, game), 1, "clock"))
        assertEquals("", CloudPages.reportText(SyncReport(), null, emptyList(), 0, ""))
        val cut = SyncReport().apply { stopped = CancelToken.Reason.CANCELLED; left = 3 }
        assertEquals("Cancelled: 0 saves synced, 3 left, press SYNC NOW to continue.", CloudPages.reportText(cut, null, emptyList(), 0, ""))

        val p = CloudPages.report(CloudPages.reportRows(r, null, 0), "", listOf(game), { done.add("restore ${it.title}") }) { done.add("next") }
        assertEquals("OK", startsOn(p))
        sound(p)
        press(p, "RESTORE PREVIOUS"); assertEquals(listOf("restore Zelda"), done)
        press(p, "OK"); assertEquals(listOf("next"), done)
        done.clear(); session.key(PageInput.B); assertEquals(listOf("next"), done) // B goes on to the choices too
    }

    @Test fun everyReasonForLeavingSomethingAlone() {
        val big = "too big to sync (over 2 MB)"
        val rom = "a cloud state is from another version of this ROM"
        val other = "the save state belongs to another save"
        val again = "it changed during the sync; the next one takes it"
        for ((source, shown) in listOf(
            "larger than 2 MiB on this device" to "$big here",
            "larger than 2 MiB on the server" to "$big on the server",
            "is a folder on the server" to "the server has a folder with this name",
            "changed on the server during the sync; left for the next sync" to "another device changed it just now; the next sync takes it",
            "the cloud's save is not the one this game started from; left for the eject" to "you are playing it; slot. asks when you eject",
            "kept for the launch question (this device was played on from a save state)" to "slot. asks when you start the game",
            "kept for the launch question (slot.'s own copy differs from the cloud's)" to "slot. asks when you start the game",
            "the server account changed; sync stopped" to "the server account changed, so the sync stopped",
            "state over 32 MiB" to "its save state is too big to sync",
            "manual save state .state2 over 32 MiB" to "a Polaroid is too big to sync",
            "the cloud state was made with another version of this ROM (asked at the launch)" to rom,
            "2 cloud manual save state(s) not taken: taken with another ROM or an older slot. version (no ROM recorded)" to rom,
            "the cloud state goes with another save" to other,
            "neither state goes with this device's save" to other,
            "the state changed during the sync" to again,
            "the cloud state changed during the download" to again,
            "a cloud manual save state changed during the download" to again,
            "the save changed; the cloud state was not used" to again,
            "state not uploaded: the save changed during this sync (the next one decides again)" to again,
            "1 cloud manual save state(s) of an older slot. version: no free slot (Cloud Copies has them)" to
                "no free Polaroid slot here; see Cloud Copies",
            "3 manual save state(s) not uploaded: the server already holds 256 MiB for this game (limit 256 MiB); remove old ones" to
                "this game's space on the server is full",
            "2 cloud manual save state(s) not taken: this device's clock is off" to "this device's clock is off",
            "something nobody has a row for: at all" to "something nobody has a row for: at all",
        )) assertEquals(source, "Zelda: $shown", CloudPages.leftAlone("Zelda: $source"))
    }

    @Test fun theReasonsForAStateLeftAloneAreInPlainWords() {
        for ((source, shown) in listOf(
            "it is not known which save this device's state goes with; the next eject sends a new one" to
                "this device's state isn't sent; the next eject sends a new one",
            "this device's state may be older than its save" to "this device's state is older than its save",
            "state not uploaded: its save needs your choice first" to "choose its save first (Choose Saves)",
            "the cloud state is being written or has no description" to "another device hasn't finished sending its state",
            "its save here can't be compared (too big or unreadable)" to "its save here is too big or can't be read",
        )) assertEquals(source, "Zelda: $shown", CloudPages.leftAlone("Zelda: $source"))
    }

    @Test fun statesLeftAloneAreNamedInHelpFiveAtMost() {
        assertEquals("", CloudPages.statesLeftHelp(emptyList()))
        val left = (1..7).map {
            StateLeft(LibraryGame("content://roms/$it.gba", "Game $it.gba", "gba", "GBA", "mGBA", "Game $it"), StateLeftKind.OTHER_SAVE, "x")
        }
        val help = CloudPages.statesLeftHelp(left)
        assertTrue(help.contains("Game 1: the save state belongs to another save"))
        assertFalse(help.contains("Game 6:"))
        assertTrue(help.endsWith("... and 2 more."))
    }

    @Test fun leftAloneNamesTheFileOrTheWholeTitle() {
        assertEquals("Zelda.srm: the server has a folder with this name", CloudPages.leftAlone("GBA/Zelda.srm: is a folder on the server"))
        assertEquals("Castlevania: Aria of Sorrow: the save state belongs to another save",
            CloudPages.leftAlone("Castlevania: Aria of Sorrow: the cloud state goes with another save"))
        assertEquals("Fate/stay night: why", CloudPages.leftAlone("Fate/stay night: why"))
        assertEquals("no colon", CloudPages.leftAlone("no colon"))
    }

    @Test fun theReportNamesWhatWasLeftAlone() {
        fun text(saves: Int, states: Int): String {
            val r = SyncReport().apply { repeat(saves) { skipped.add("GBA/a.srm: why") } }
            val s = StateReport().apply { repeat(states) { skipped.add("b: why") } }
            return CloudPages.reportText(r, s, emptyList(), 0, "")
        }
        val head = "Left alone, nothing was changed:"
        assertEquals("", text(0, 0))
        assertEquals("$head\na.srm: why", text(1, 0))
        assertEquals("$head\nb: why", text(0, 1))
        // Equal lines stay apart, so the number matches the LEFT ALONE row.
        assertEquals((listOf(head) + List(7) { "a.srm: why" } + List(3) { "b: why" } + "... and 2 more.").joinToString("\n"), text(7, 5))
    }

    @Test fun cloudCopies() {
        val state = CloudPages.Copies(game)
        var pulling = false
        val p = CloudPages.copies(state, "Odin", t, { pulling }, { done.add("cancel") }, { done.add("pull ${it.path}") }, { c, slot -> done.add("state ${c.path} $slot") })
        session.open(p)
        session.key(PageInput.X)
        assertEquals(listOf("cancel"), done)
        val cur = SaveCopy("cur", true, 8192, 5L, null, null)
        state.lists = CloudPages.Copies.Lists(listOf(cur), listOf(cur.copy(path = "old", current = false)), 9, listOf(StateCopy("st", true, 100, null, null)), 8192L to 3L)
        state.pictures["st"] = "picture"
        assertTrue(p.content().body!!.contains("9 older cloud copies and 1 save state."))
        assertEquals(listOf("here", "cur", "old", "st"), p.content().rows.map { it.key })
        assertFalse(p.content().rows[0].selectable)
        assertEquals("picture", p.content().rows[3].picture)
        sound(p)
        for ((row, does) in listOf(1 to "pull cur", 2 to "pull old", 3 to "state st null")) {
            session.close(); session.open(p); done.clear(); session.tap(row)
            assertEquals(listOf(does), done)
        }
        pulling = true
        assertFalse(p.content().rows.any { it.selectable })
    }

    @Test fun autosaves() {
        val state = CloudPages.Autosaves(game, playing = false)
        val p = CloudPages.autosaves(state, { "2026-12-21 12:30" }) { done.add(it.why) }
        assertTrue(p.content().rows.none { it.selectable })
        fun entry(slot: Int, why: String) = AutosaveBackups.Entry(slot, File("a$slot"), null, 1L, "cloud", why, "s", 2048, 0, 0)
        state.list = listOf(entry(1, "launch"), entry(2, "before-cloud")) // the same minute
        sound(p)
        assertEquals("CLOUD · 2 KiB", p.content().rows[0].value)
        assertEquals("Kept: launch", p.content().rows[0].note)
        session.open(p); session.tap(1)
        assertEquals(listOf("before-cloud"), done)
        val q = CloudUiText.restoreAutosaveQuestion("Careful: x. ", "cloud", "T", "Zelda")
        assertEquals("Careful: x. Put back the cloud autosave of T as Zelda's resume state? The current one is kept as a backup first.", q)
        val c = CloudPages.confirmAutosave(q) {}.content()
        assertEquals(listOf(RowKind.ACTION, RowKind.DANGER), c.rows.map { it.kind })
    }

    /** Review H6: B and the first row go back; starting is never what silence or a stray A does. */
    @Test fun twoSavesAtALaunchStartsOnBack() {
        val both = CloudPages.twoSaves("Zelda", oldCopy = false, answer = say)
        assertEquals("TWO VERSIONS OF THIS SAVE", both.title)
        assertEquals("The save of Zelda on this device and the one in the cloud are different. Starting now plays this device's. " +
            "Both are kept until you choose. To choose first, go back: Library > Saves > Cloud Saves.", both.content().body)
        launchRows(both, "BACK" to CloudPages.LaunchAnswer.BACK, "START WITH THIS DEVICE'S" to CloudPages.LaunchAnswer.START)
        assertTrue(CloudPages.twoSaves("Zelda", oldCopy = true, answer = say).content().body.orEmpty().contains("which may be older"))
    }
}
