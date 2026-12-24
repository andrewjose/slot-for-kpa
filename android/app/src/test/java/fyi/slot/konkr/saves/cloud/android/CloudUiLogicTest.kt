package fyi.slot.konkr.saves.cloud.android

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.MirrorSource
import fyi.slot.konkr.saves.NoSaveEvents
import fyi.slot.konkr.saves.FileSaveStore
import fyi.slot.konkr.saves.SaveBackups
import fyi.slot.konkr.saves.SaveIndex
import fyi.slot.konkr.saves.SaveLocation
import fyi.slot.konkr.saves.SaveLocationKind
import fyi.slot.konkr.saves.SaveMirror
import fyi.slot.konkr.saves.SaveRestore
import fyi.slot.konkr.saves.sha256Hex
import fyi.slot.konkr.saves.cloud.CancelToken
import fyi.slot.konkr.saves.cloud.CloudMarks
import fyi.slot.konkr.saves.cloud.CloudConflict
import fyi.slot.konkr.saves.cloud.CloudPages
import fyi.slot.konkr.saves.cloud.CloudPrefs
import fyi.slot.konkr.saves.cloud.KeyValueStore
import fyi.slot.konkr.saves.cloud.ConflictReason
import fyi.slot.konkr.saves.cloud.PreconditionProbe
import fyi.slot.konkr.saves.cloud.CloudSync
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.FileAction
import fyi.slot.konkr.saves.cloud.SyncOutcome
import fyi.slot.konkr.saves.cloud.Side
import fyi.slot.konkr.saves.cloud.SyncMode
import fyi.slot.konkr.saves.cloud.SyncReport
import fyi.slot.konkr.saves.testutil.FakeLocator
import fyi.slot.konkr.saves.testutil.FakeWebDav
import fyi.slot.konkr.saves.testutil.MemorySaveStore
import fyi.slot.konkr.saves.testutil.testGame
import fyi.slot.konkr.ui.Notice
import fyi.slot.konkr.ui.NoticeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CloudUiLogicTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun saveStatesFollowOnlyAUnstoppedSavesRunWithTimeLeft() {
        assertTrue(CloudUiText.statesFollow(null, null))
        assertTrue(CloudUiText.statesFollow(null, 90_000L))
        assertFalse(CloudUiText.statesFollow(CancelToken.Reason.CANCELLED, null))
        assertFalse(CloudUiText.statesFollow(CancelToken.Reason.TIMED_OUT, 0L))
        assertFalse(CloudUiText.statesFollow(null, 500L)) // the cap is used up: no second full cap
    }

    private val t0 = 1_800_000_000_000L

    // ---------------------------------------------------------------------------------------
    // Texts
    // ---------------------------------------------------------------------------------------

    @Test fun plainHttpToATailnetAddressIsRefusedWithTheHttpsHint() {
        for (url in listOf("http://100.101.102.103:8080/", "http://pc.tail1234.ts.net/", "HTTP://pc/")) {
            val problem = CloudUiText.urlProblem(url)
            assertEquals(url, CloudUiText.HTTP_REFUSED, problem)
            assertTrue(problem!!.contains("tailscale serve"))
        }
        assertNull(CloudUiText.urlProblem("https://pc.tail1234.ts.net/"))
        assertNull(CloudUiText.urlProblem("http://127.0.0.1:8080/"))
        assertNotNull(CloudUiText.urlProblem(""))
        assertNotNull(CloudUiText.urlProblem("ftp://pc/"))
        assertNotNull(CloudUiText.urlProblem("https://user:pw@pc/"))
    }

    @Test fun pageTextShowsTheHttpProblemAndEveryLine() {
        val page = CloudUiText.page(
            "http://pc.tail1234.ts.net", "user", "KONKR Pocket", mode = SyncMode.MANUAL, wait = false,
            status = "Synced 2026-12-13 12:30: uploaded 1, downloaded 0.", firstSyncPending = true, conflicts = 2,
        )
        assertTrue(page.contains(CloudUiText.HTTP_SHORT))
        assertEquals(5, page.lines().size)
        assertTrue(page.contains("First sync pending"))
        assertTrue(page.contains("2 saves need your choice"))
        assertTrue(page.lines().first().contains("pc.tail1234.ts.net as user"))
        val empty = CloudUiText.page("", "", "Pixel", mode = SyncMode.OFF, wait = false, status = "", firstSyncPending = null, conflicts = 0)
        assertTrue(empty.startsWith("No server set"))
    }

    @Test fun syncModeTexts() {
        fun page(m: SyncMode) = CloudUiText.page("https://pc.ts.net", "a", "P", m, true, "", false, 0)
        assertTrue(page(SyncMode.OFF).contains("Sync OFF."))
        assertTrue(page(SyncMode.MANUAL).contains("Sync MANUAL (only SYNC NOW)."))
        assertFalse(page(SyncMode.MANUAL).contains("wait for cloud check"))
        assertTrue(page(SyncMode.AUTOMATIC).contains("Sync AUTOMATIC, wait for cloud check ON."))
        // Automatic runs its first sync by itself: nothing for the player to do about it.
        fun first(m: SyncMode) = CloudUiText.page("https://pc.ts.net", "a", "P", m, true, "", true, 0).contains("First sync pending")
        assertTrue(first(SyncMode.MANUAL)); assertFalse(first(SyncMode.AUTOMATIC))
        for (m in SyncMode.values()) assertTrue(CloudUiText.modeNote(m).startsWith(m.name.take(1) + m.name.drop(1).lowercase()))
    }

    @Test fun conflictWordingFollowsTheReason() {
        val g = testGame("Game.gba", "mGBA")
        fun text(r: ConflictReason) = CloudUiText.conflict(
            CloudConflict(g, g.primaryKey, "a", 100, t0, "\"e\"", "b", 200, t0 + 1000, r),
        ) { "T$it" }
        val never = text(ConflictReason.NEVER_SYNCED)
        assertTrue(never, never.contains("were never synced"))
        val both = text(ConflictReason.CHANGED_BOTH)
        assertTrue(both, both.contains("both changed since the last sync") && !both.contains("never synced"))
        val unchecked = text(ConflictReason.UNCHECKED)
        assertTrue(unchecked, unchecked.contains("without the cloud being checked") && !unchecked.contains("never synced"))
        for (t in listOf(never, both, unchecked)) assertTrue(t.endsWith("Which one should be kept?"))
        // MANUAL: its own reason, never the "times cannot say" wording
        val manual = text(ConflictReason.MANUAL_MODE)
        assertTrue(manual, manual.endsWith("Sync mode is Manual: choose which to keep."))
        assertFalse(manual, manual.contains("times cannot say"))
        assertTrue(both, both.contains("times cannot say"))
        // every reason has wording (the when stays exhaustive)
        for (r in ConflictReason.values()) assertTrue(r.name, text(r).startsWith("Game (srm): this device's copy"))
    }

    @Test fun aChoiceNeededAtLaunchOrAfterUseCloudSaveHasOneToast() {
        val n = Notice.parse(CloudUiText.needsChoiceToast())
        assertEquals(NoticeKind.PROBLEM, n.kind)
        assertEquals("Cloud save not used: needs your choice", n.title)
        assertEquals("Library > Saves > Cloud Saves", n.hint)
    }

    @Test fun aNewServerOrUserNeedsTheTypedPassword() {
        val rule = CloudUiText::mustRetypePassword
        // first setup: nothing stored to protect
        assertFalse(rule("", "", "https://pc.ts.net", "user"))
        // same server and user (case and trailing slash do not matter): the stored password stays
        assertFalse(rule("https://pc.ts.net", "user", "https://PC.ts.net/", "user"))
        assertFalse(rule("https://pc.ts.net/dav", "user", "https://pc.ts.net/other", "user"))
        // another host, port or user: retype
        assertTrue(rule("https://pc.ts.net", "user", "https://evil.example", "user"))
        assertTrue(rule("https://pc.ts.net", "user", "https://pc.ts.net:8443", "user"))
        assertTrue(rule("https://pc.ts.net", "user", "https://pc.ts.net", "guest"))
        assertEquals("Enter the password for the new server.", CloudUiText.RETYPE_PASSWORD)
    }

    @Test fun theIgnoredPreconditionsWarningHasItsOwnLineOnThePageAndInTestConnection() {
        val page = CloudUiText.page(
            "https://pc.ts.net", "user", "Pocket", mode = SyncMode.AUTOMATIC, wait = false, status = "Synced.",
            firstSyncPending = false, conflicts = 1, preconditionsIgnored = true,
        )
        assertEquals(5, page.lines().size)
        assertTrue(page, page.lines()[1] == CloudUiText.PRECONDITIONS_WARNING)
        val plain = CloudUiText.page("https://pc.ts.net", "a", "P", SyncMode.AUTOMATIC, false, "", false, 0)
        assertFalse(plain.contains("WARNING"))
        assertTrue(CloudUiText.probeText(PreconditionProbe.IGNORED).contains("save_server.py"))
        assertTrue(CloudUiText.probeText(PreconditionProbe.HONOURED).contains("supported"))
    }

    @Test fun statusAndToastTexts() {
        val report = SyncReport()
        assertEquals("Synced T: uploaded 0, downloaded 0.", CloudUiText.statusAfter(report, "T"))
        report.errors.add("Game.srm: server error 500")
        assertTrue(CloudUiText.statusAfter(report, "T").endsWith("Last error: Game.srm: server error 500."))
        assertEquals("Last try T: the server refused the user or password.",
            CloudUiText.statusAfter(SyncOutcome.Unreachable(DavFailure.Unauthorized()), "T"))
        assertNull(CloudUiText.statusAfter(SyncOutcome.GameRunning, "T"))
        // background: quiet unless something needs the player
        assertTrue(CloudNotices.backgroundSync(SyncReport(), choices = 0).isEmpty())
        assertEquals("2 saves need your choice", Notice.parse(CloudNotices.backgroundSync(SyncReport(), choices = 2).single()).title)
        val done = Notice.parse(CloudNotices.syncDone(SyncReport(), null, choices = 0).single())
        assertEquals("Cloud saves: 0 up, 0 down", done.title)
        assertEquals("", done.hint)
        val trouble = Notice.parse(CloudNotices.syncDone(report, null, choices = 1).single())
        assertEquals(NoticeKind.PROBLEM, trouble.kind)
        assertEquals("1 to choose, 1 failed", trouble.hint)
        val cut = SyncReport().apply { stopped = CancelToken.Reason.TIMED_OUT; timeoutMs = 120_000L; left = 4 }
        assertEquals("Sync timed out after 2 min", Notice.parse(CloudNotices.backgroundSync(cut, choices = 3).single()).title)
        assertTrue(CloudUiText.describe(DavFailure.Tls("x")).contains("tailscale serve"))
    }

    // ---------------------------------------------------------------------------------------
    // ExecutorLocalIo
    // ---------------------------------------------------------------------------------------

    @Test fun localIoRunsOnTheLoaderAndIsReentrantThere() {
        val loader = Executors.newSingleThreadExecutor()
        try {
            val io = ExecutorLocalIo(loader)
            val loaderThread = loader.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
            // from another thread: queued on the loader
            assertTrue(io.call { Thread.currentThread() } === loaderThread)
            // from the loader itself (the launch check): runs at once, no deadlock
            val nested = loader.submit<Thread> {
                io.markCurrentThread()
                io.call { io.call { Thread.currentThread() } }
            }.get(5, TimeUnit.SECONDS)
            assertTrue(nested === loaderThread)
            // exceptions come through unchanged
            val thrown = try {
                io.call { throw IllegalStateException("boom") }
                null
            } catch (e: IllegalStateException) {
                e
            }
            assertEquals("boom", thrown?.message)
        } finally {
            loader.shutdownNow()
        }
    }

    // ---------------------------------------------------------------------------------------
    // CloudMissingSave
    // ---------------------------------------------------------------------------------------

    private inner class Env {
        val dav = FakeWebDav(t0, FakeWebDav.EtagStyle.OPAQUE)
        val folder = MemorySaveStore(t0)
        val locator = FakeLocator()
        val backups = SaveBackups(MemorySaveStore(t0), locator, { t0 })
        val index: SaveIndex = SaveIndex.open(File(tmp.newFolder(), "index.tsv"))
        val mirror = SaveMirror(FileSaveStore(tmp.newFolder()), index)
        val restore = SaveRestore(backups, locator, NoSaveEvents) { _, _, _ -> }
        val games = ArrayList<LibraryGame>()
        val sync = CloudSync(
            dav, index, locator, backups, restore, MemorySaveStore(t0),
            deviceName = { "Pocket" }, isPlaying = { false }, clock = { t0 },
            marks = CloudMarks(null),
        )

        fun game(file: String): LibraryGame {
            val g = testGame(file, "mGBA")
            locator.map[g.uri] = SaveLocation(folder, "mGBA", tmp.newFolder(), SaveLocationKind.FOLDER)
            games.add(g)
            return g
        }

        fun local(g: LibraryGame, text: String) = folder.put("mGBA/${g.saveStem}.srm", text.toByteArray())
        fun localText(g: LibraryGame) = folder.bytes("mGBA/${g.saveStem}.srm")?.let { String(it) }
        fun remote(g: LibraryGame, text: String) = dav.seed("slot-saves/mGBA/${g.saveStem}.srm", text.toByteArray())
        fun remoteText(g: LibraryGame) = dav.text("slot-saves/mGBA/${g.saveStem}.srm")
        fun library() = LibraryIndex(games.toList())

        val seen = ArrayList<Boolean>()

        fun missing(g: LibraryGame, answer: MissingAnswer = MissingAnswer.USE, network: Boolean = true, record: Boolean = true,
                    meanwhile: () -> Unit = {}) =
            CloudMissingSave(dav, index) { t0 }.run(
                g, locator, listOf(MirrorSource(mirror)), restore,
                askNetwork = network, recordBase = record, seen = { seen.add(it) },
            ) { meanwhile(); answer }
    }

    @Test fun aRestoredCloudSaveIsTheBaseSoTheNextSaveIsUploadedNotAsked() {
        val env = Env()
        val other = env.game("Other.gba")
        env.local(other, "O")
        assertTrue(env.sync.syncAll(env.library(), confirmedFirstSync = true) is SyncOutcome.Done) // first sync, confirmed
        val g = env.game("Game.gba")
        env.remote(g, "CLOUD")

        val r = env.missing(g)
        assertTrue("$r", r is CloudMissingSave.Result.Restored)
        assertTrue((r as CloudMissingSave.Result.Restored).baseRecorded)
        assertEquals("CLOUD", env.localText(g))
        assertEquals(sha256Hex("CLOUD".toByteArray()), env.index.get(g.primaryKey)?.cloudBaseSha)

        // played on top of it: the sync uploads, nothing to choose
        env.local(g, "PLAYED")
        val out = env.sync.syncAll(env.library()) as SyncOutcome.Done
        assertTrue(out.report.conflicts.isEmpty())
        assertEquals("PLAYED", env.remoteText(g))
        env.dav.assertSafe()
    }

    @Test fun withoutTheBaseTheSameSituationWouldAsk() {
        // documents why recordBase matters (and that it is off before the first sync is confirmed)
        val env = Env()
        val other = env.game("Other.gba")
        env.local(other, "O")
        env.sync.syncAll(env.library(), confirmedFirstSync = true)
        val g = env.game("Game.gba")
        env.remote(g, "CLOUD")
        val r = env.missing(g, record = false) as CloudMissingSave.Result.Restored
        assertFalse(r.baseRecorded)
        assertNull(env.index.get(g.primaryKey)?.cloudBaseSha)
        env.local(g, "PLAYED")
        val out = env.sync.syncAll(env.library()) as SyncOutcome.Done
        assertEquals(1, out.report.conflicts.size)
        assertEquals("CLOUD", env.remoteText(g))
        assertEquals(FileAction.ASK, fyi.slot.konkr.saves.cloud.CloudDecide.decide(
            sha256Hex("PLAYED".toByteArray()), true, sha256Hex("CLOUD".toByteArray()), null, 1, 2, false))
    }

    @Test fun aLocalSaveOrALocalCopyMeansTheCloudIsNotAsked() {
        val env = Env()
        val g = env.game("Game.gba")
        env.local(g, "HERE")
        env.remote(g, "CLOUD")
        assertEquals(CloudMissingSave.Result.NotNeeded, env.missing(g))
        assertEquals("HERE", env.localText(g))
        assertTrue(env.dav.requests.isEmpty())

        val h = env.game("Mirrored.gba")
        env.mirror.update(h, mapOf("srm" to "MIRROR".toByteArray()))
        env.remote(h, "CLOUD")
        env.dav.clearLog()
        assertEquals(CloudMissingSave.Result.NotNeeded, env.missing(h))
        assertTrue(env.dav.requests.isEmpty())
    }

    @Test fun declinedNotAskedUnreachable() {
        val env = Env()
        val g = env.game("Game.gba")
        env.remote(g, "CLOUD")
        assertEquals(CloudMissingSave.Result.Declined, env.missing(g, MissingAnswer.WITHOUT))
        assertEquals(CloudMissingSave.Result.Cancelled, env.missing(g, MissingAnswer.BACK))
        assertNull(env.localText(g))
        assertEquals(listOf(true, true), env.seen)
        env.dav.clearLog()
        assertEquals(CloudMissingSave.Result.NotAsked, env.missing(g, network = false))
        assertTrue(env.dav.requests.isEmpty())
        env.dav.networkDown = true
        assertTrue(env.missing(g) is CloudMissingSave.Result.Unreachable)
        assertNull(env.localText(g))
        assertEquals(listOf(true, true), env.seen) // a server that did not answer says nothing about the save
        env.dav.networkDown = false
        assertEquals(CloudMissingSave.Result.NotNeeded, env.missing(env.game("Unknown.gba")))
        assertEquals(listOf(true, true, false), env.seen)
    }

    @Test fun aSaveThatCameDuringTheQuestionIsNotReplaced() {
        val env = Env()
        val g = env.game("Game.gba")
        env.remote(g, "CLOUD")
        assertEquals(CloudMissingSave.Result.NotNeeded, env.missing(g) { env.local(g, "HERE") })
        assertEquals("HERE", env.localText(g))
        assertNull(env.index.get(g.primaryKey)?.cloudBaseSha)
    }

    @Test fun withoutTheNetworkASaveOrACopyHereNeedsNothing() {
        val env = Env()
        val g = env.game("Game.gba")
        env.local(g, "HERE")
        assertEquals(CloudMissingSave.Result.NotNeeded, env.missing(g, network = false))
        val h = env.game("Mirrored.gba")
        env.mirror.update(h, mapOf("srm" to "MIRROR".toByteArray()))
        assertEquals(CloudMissingSave.Result.NotNeeded, env.missing(h, network = false))
    }

    @Test fun hashedSaveNameNote() {
        assertTrue(CloudUiText.hasHashedSaveName("Game [1a2b3c4d]"))
        assertFalse(CloudUiText.hasHashedSaveName("Game [1a2b3c4]"))
        assertFalse(CloudUiText.hasHashedSaveName("Game (USA)"))
        assertEquals("", CloudUiText.hashedNamesNote(0))
        assertTrue(CloudUiText.hashedNamesNote(1).contains("Clean Up Save Names"))
        assertTrue(CloudUiText.hashedNamesNote(3).startsWith(" 3 games have"))
    }

    @Test fun texts320ReasonsNotesAndTheSkippedCheck() {
        val g = testGame("Zelda.gba", "mGBA")
        val key = g.primaryKey
        val fresh = CloudConflict(g, key, "l", 8192, 1L, "\"e1\"", "r", 8192, 2L, ConflictReason.FRESH_START,
            notes = setOf(ConflictReason.CONCURRENT, ConflictReason.FRESH_START), localBlank = true)
        val t = CloudUiText.conflict(fresh) { "T$it" }
        assertTrue(t, t.contains("started without its synced save"))
        assertTrue(t, t.contains("looks blank"))
        assertTrue(t, t.contains("Also: Another device changed the cloud copy"))
        assertEquals(1, Regex("started without").findAll(t).count()) // the reason is never repeated as a note
        val missing = fresh.copy(remoteMissing = true, remoteEtag = null, remoteSha = null, notes = emptySet())
        assertTrue(CloudUiText.conflict(missing) { "" }.contains("the cloud has no copy"))
        for (r in ConflictReason.values()) {
            assertTrue(CloudUiText.reasonText(r).isNotEmpty())
            CloudUiText.conflict(fresh.copy(reason = r, notes = emptySet())) { "" } // every reason has wording
        }
        val skipped = Notice.parse(CloudUiText.notCheckedToast(fyi.slot.konkr.saves.cloud.NotCheckedWhy.UNREACHABLE, 5_000L))
        assertEquals(NoticeKind.PROBLEM, skipped.kind)
        assertEquals("Cloud check skipped: no answer in 5 s", skipped.title)
        assertEquals("Your save is compared when you exit", skipped.hint)
        assertTrue(CloudUiText.launchResult(fyi.slot.konkr.saves.cloud.NotCheckedWhy.MANUAL, 2_000L).contains("MANUAL"))
        assertTrue(CloudUiText.launchResult(fyi.slot.konkr.saves.cloud.NotCheckedWhy.WAIT_OFF, 2_000L).contains("wait off"))
        assertTrue(CloudUiText.launchResult(fyi.slot.konkr.saves.cloud.NotCheckedWhy.BUSY, 2_000L).contains("busy"))
        val page = CloudUiText.page("https://pc.ts.net/", "a", "Odin", SyncMode.AUTOMATIC, true, "", false, 0,
            launchCheck = CloudUiText.launchCheckLine("12:00", "Zelda", "checked"))
        assertTrue(page, page.contains("Last launch check 12:00, Zelda: checked"))
    }

    @Test fun prefs320LaunchBudgetIsPrivateAndValidated() {
        val prefs = fyi.slot.konkr.saves.cloud.CloudPrefs(fyi.slot.konkr.saves.cloud.MemoryKeyValueStore(), "dev")
        assertEquals(10_000L, prefs.launchBudgetMs) // 3.0.21 default
        prefs.launchBudgetMs = 20_000L
        assertEquals(20_000L, prefs.launchBudgetMs)
        prefs.launchBudgetMs = 2_000L
        assertEquals(2_000L, prefs.launchBudgetMs) // a chosen 2 s is kept
        prefs.launchBudgetMs = 7L
        assertEquals(10_000L, prefs.launchBudgetMs)
        assertFalse(fyi.slot.konkr.saves.cloud.CloudPrefs.K_LAUNCH_BUDGET in prefs.exportableSettings().keys)
        assertFalse(fyi.slot.konkr.saves.cloud.CloudPrefs.K_LAUNCH_CHECK in prefs.exportableSettings().keys)
    }

    @Test fun h0CardsShowBothCopiesWithTheirNotes() {
        val g = testGame("Zelda.gba", "mGBA")
        val c = CloudConflict(g, g.primaryKey, "l", 8192, 1L, "\"e1\"", "r", 32768, 2L, ConflictReason.CONCURRENT,
            notes = setOf(ConflictReason.FRESH_START), localBlank = true, remoteBlank = false)
        val (device, cloud) = CloudUiText.conflictCards(c, "Odin", "KPA") { "T$it" }
        assertEquals("THIS DEVICE (Odin)", device[0])
        assertEquals("Saved T1 · 8 KiB", device[1])
        assertEquals("Looks blank, started without the synced save", device[2])
        assertEquals("CLOUD (from KPA)", cloud[0])
        assertEquals("Saved T2 · 32 KiB", cloud[1])
        assertEquals("Changed by another device while you played", cloud[2])
        val missing = c.copy(remoteMissing = true, reason = ConflictReason.FRESH_START, notes = emptySet())
        assertEquals("No copy in the cloud", CloudUiText.conflictCards(missing, "", null) { "" }.second[1])
        assertTrue(CloudUiText.cardConfirm(missing, cloud = false).contains("uploaded"))
        assertTrue(CloudUiText.conflictHeadline(c).contains("Another device changed the cloud copy"))
    }

    @Test fun st4TheQuestionSaysWhoPlayedOn() {
        val g = testGame("Zelda.gba", "mGBA")
        val here = CloudConflict(g, g.primaryKey, "l", 8192, 1L, "\"e1\"", "r", 8192, 2L, ConflictReason.STATE_AHEAD, stateAhead = Side.DEVICE)
        val there = here.copy(stateAhead = Side.CLOUD)
        val own = "You played on here from a save state since the last sync."
        val other = "Another device played on from a save state since."
        assertEquals("Zelda: $own", CloudUiText.conflictHeadline(here))
        assertEquals("Zelda: $other", CloudUiText.conflictHeadline(there))
        for ((c, text) in listOf(here to own, there to other, there.copy(remoteMissing = true) to other)) {
            assertTrue(CloudUiText.conflict(c) { "" }.contains(text))
        }
        val (device, cloud) = CloudUiText.conflictCards(here, "Odin", "KPA") { "T" }
        assertEquals("Played on from a save state", device[2])
        assertEquals(2, cloud.size)
        assertEquals("Played on from a save state", CloudUiText.conflictCards(there, "Odin", "KPA") { "T" }.second[2])
    }

    @Test fun copies320Texts() {
        val cur = fyi.slot.konkr.saves.cloud.SaveCopy("slot-saves/mGBA/Zelda.srm", true, 8192, 5L, null, null)
        val old = cur.copy(path = "v", current = false, device = "Odin")
        assertEquals(listOf("CLOUD (current)", "Saved T5 · 8 KiB"), CloudUiText.copyCard(cur) { "T$it" })
        assertEquals("OLDER CLOUD COPY (from Odin)", CloudUiText.copyCard(old) { "" }[0])
        assertTrue(CloudUiText.pullCopyQuestion("Zelda", old) { "" }.contains("_versions"))
        assertFalse(CloudUiText.pullCopyQuestion("Zelda", cur) { "" }.contains("_versions"))
        assertEquals("No save here", CloudUiText.copyCardHere("Odin", null) { "" }[1])
        assertEquals("0", CloudUiText.slotName(".state"))
        assertEquals("7", CloudUiText.slotName(".state7"))
        assertTrue(CloudUiText.pullGuardText(listOf(ConflictReason.BLANK)).contains("looks blank"))
        assertTrue(CloudUiText.syncPausedQuestion("Zelda").contains("PAUSED"))
    }

    @Test fun stateQuestionTexts() {
        val q = fyi.slot.konkr.saves.cloud.StateIndex.Question("mGBA", "Zelda", "l", 2048, 5L, "r", "\"e\"", 4096, 7L, "Odin")
        val (d, c) = CloudUiText.stateQuestionCards(q, "KPA") { "T$it" }
        assertEquals(listOf("THIS DEVICE'S STATE (KPA)", "Made T5 · 2 KiB"), d)
        assertEquals(listOf("CLOUD STATE (from Odin)", "Made T7 · 4 KiB"), c)
        val stale = Notice.parse(CloudUiText.stateResolved(fyi.slot.konkr.saves.cloud.CloudStates.StateResolve.Stale, "Zelda", true))
        assertEquals(NoticeKind.PROBLEM, stale.kind)
        assertEquals("Zelda changed meanwhile", stale.title)
        assertTrue(stale.hint.contains("next sync"))
        assertEquals("1 game needs your choice", Notice.parse(CloudNotices.stateChoices(1)).title)
    }

    // --- another account ---------------------------------------------------------------------------------

    private class MemoryStore : KeyValueStore {
        val map = HashMap<String, Any>()
        override fun getString(key: String) = map[key] as? String
        override fun getBoolean(key: String, default: Boolean) = map[key] as? Boolean ?: default
        override fun putString(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
    }

    @Test fun anAccountIsFreeOnlyAfterItsOwnClearing() {
        val prefs = CloudPrefs(MemoryStore())
        val reset = AccountReset(prefs)
        assertFalse(reset.pending)
        assertFalse(reset.finish { fail("nothing is owed") })
        reset.begin(); reset.retired()
        assertTrue(reset.pending)
        assertEquals(false, prefs.firstSyncDone)
        assertFalse(reset.finish { fail("the new address is not stored yet") })
        reset.stored()
        // Changed again while the records are being cleared.
        assertFalse(reset.finish { reset.begin(); reset.retired(); reset.stored() })
        assertTrue(reset.pending && prefs.resetPending)
        var cleared = 0
        assertTrue(reset.finish { cleared++ })
        assertEquals(1, cleared)
        assertFalse(reset.pending || prefs.resetPending)
    }

    @Test fun aClearingThatFailedIsStillOwedAlsoAfterARestart() {
        val store = MemoryStore()
        val reset = AccountReset(CloudPrefs(store))
        reset.begin(); reset.retired(); reset.stored()
        try {
            reset.finish { throw java.io.IOException("full") }
            fail("it must be told")
        } catch (e: java.io.IOException) {
        }
        assertTrue(reset.pending)
        val next = AccountReset(CloudPrefs(store))
        assertTrue(next.pending)
        assertTrue(next.finish {})
    }

    @Test fun aLookAtALoadedGameThatReachedNobodyComesAgainWithTheNetwork() {
        var now = 1_000L
        val look = ResumeLook { now }
        assertNull(look.again())
        assertTrue(look.begin())
        assertFalse("one at a time", look.begin())
        assertNull(look.again())
        look.ended(reached = false)
        assertEquals(ResumeLook.AGAIN_MS, look.again())
        now += 60_000
        assertEquals(0L, look.again())
        assertTrue(look.begin())
        look.ended(reached = true)
        assertNull(look.again())
        look.keep("a")
        assertTrue(look.isKept("a"))
        assertFalse(look.isKept("b"))
        look.begin(); look.ended(reached = false); look.over()
        assertNull("the game is gone", look.again())
    }

    @Test fun aLaunchThatIsNotLookedAtIsNotedFirst() {
        for (shared in listOf(false, true)) for (paused in listOf(false, true)) for (uncopied in listOf(false, true)) {
            var noted = 0
            val skips = LaunchLook.noteOnly(shared, paused, uncopied) { noted++ }
            assertEquals(shared || paused || uncopied, skips)
            assertEquals(if (skips && !shared) 1 else 0, noted)
        }
    }

    @Test fun aQuestionThatWasClosedWithAnotherIsNotShownAgain() {
        val g = testGame("Game.gb", "Gambatte")
        fun q(ext: String) = CloudConflict(g, g.key(ext), "a", 1, 0, "e", "b", 1, 0, ConflictReason.FRESH_START)
        val list = listOf(q("srm"), q("rtc"), q("nv"))
        assertEquals(listOf(list[0], list[2]), CloudPages.stillOpen(list, 0, listOf(list[2])))
        assertEquals(list, CloudPages.stillOpen(list, 0, list.drop(1))) // LATER keeps them
        assertEquals(list.take(2), CloudPages.stillOpen(list, 1, emptyList())) // the index still fits
    }
}
