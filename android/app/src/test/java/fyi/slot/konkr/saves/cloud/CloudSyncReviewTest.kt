package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.FolderCopies
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.BackupSource
import fyi.slot.konkr.saves.Candidate
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.NoSaveEvents
import fyi.slot.konkr.saves.SaveBackups
import fyi.slot.konkr.saves.SaveIndex
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.SaveLocation
import fyi.slot.konkr.saves.SaveLocationKind
import fyi.slot.konkr.saves.SaveRestore
import fyi.slot.konkr.saves.StartedFile
import fyi.slot.konkr.saves.cloud.android.CloudMissingSave
import fyi.slot.konkr.saves.cloud.android.MissingAnswer
import fyi.slot.konkr.saves.sha256Hex
import fyi.slot.konkr.saves.testutil.FakeLocator
import fyi.slot.konkr.saves.testutil.FakeWebDav
import fyi.slot.konkr.saves.testutil.MemorySaveStore
import fyi.slot.konkr.saves.testutil.testGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The findings of the review of the save sync before 3.3.0 (docs/round-b-spec/REVIEW-sync.md), played through. */
class CloudSyncReviewTest {
    @get:Rule val tmp = TemporaryFolder()

    private val t0 = 1_800_000_000_000L

    /** One device: a save folder per game, backups, index, marks, the fake server. */
    private inner class Device(
        etagStyle: FakeWebDav.EtagStyle = FakeWebDav.EtagStyle.OPAQUE,
        val kind: SaveLocationKind = SaveLocationKind.FOLDER,
        val dav: FakeWebDav = FakeWebDav(t0, etagStyle),
        private val name: String = "Pocket A",
        private val initialSkew: Long? = null,
        val budgetMs: Long = 2_000L,
    ) {
        var now = t0
        val clock: () -> Long = { now }
        val folder = MemorySaveStore(t0)
        val locator = FakeLocator()
        val games = ArrayList<LibraryGame>()
        val backupStore = MemorySaveStore(t0)
        val backups = SaveBackups(backupStore, locator, clock)
        val indexFile = File(tmp.newFolder(), "index.tsv")
        var index: SaveIndex = SaveIndex.open(indexFile)
        val markers = ArrayList<String>()
        var onMarked: (List<SaveKey>) -> Unit = {}
        val restore = SaveRestore(backups, locator, NoSaveEvents) { g, l, keys ->
            onMarked(keys)
            // what the folder holds when the adopt marker is written
            markers.add(l.store.read(l.path(g.primaryKey))?.let { String(it) } ?: "<none>")
        }
        val replacedFallback = MemorySaveStore(t0)
        var playing = false
        var manual = false
        var nano = 0L
        val marksFile = File(tmp.newFolder(), "cloud-marks.tsv")
        val pausedSet = HashSet<String>()
        /** The stored first-sync flag (null: never stored) and every value stored. */
        var firstSyncFlag: Boolean? = null
        val firstSyncStored = ArrayList<Boolean>()
        val known = CloudKnown(null)
        val clockChecks = ArrayList<Long?>()
        /** Local work asked for while a game runs or launches (it would queue behind the launch). */
        var ioWhilePlaying = 0
        /** What the state engine would answer (null: it throws), and each question it got (askServer). */
        var sides: StateSides? = StateSides.NEITHER
        val sidesAsked = ArrayList<Boolean>()
        private val io = object : LocalIo {
            override fun <T> call(block: () -> T): T {
                if (playing) ioWhilePlaying++
                return block()
            }
        }
        var sync = newSync()

        private fun newSync() = CloudSync(
            dav, index, locator, backups, restore, replacedFallback,
            deviceName = { name }, isPlaying = { playing }, clock = clock,
            marks = CloudMarks(marksFile), nanoClock = { nano }, manualMode = { manual },
            // As CloudUi has it: paused by hand, or slot.'s own save never reached the folder.
            isPaused = { core, stem -> "$core/$stem" in pausedSet || games.any { it.core == core && it.saveStem == stem && uncopied(it) } },
            initialClockSkewMs = initialSkew,
            onClockCheck = { clockChecks.add(it) },
            launchBudgetMs = { budgetMs },
            firstSyncDone = { firstSyncFlag },
            onFirstSync = { firstSyncFlag = it; firstSyncStored.add(it) },
            known = known,
            localIo = io,
            stateSides = { _, askServer -> sidesAsked.add(askServer); sides ?: throw IllegalStateException("state index") },
        )

        private val prints = tmp.newFolder()
        private fun own(g: LibraryGame) = File(locator.map.getValue(g.uri).privateDir, "${g.saveStem}.srm")
        private fun print(g: LibraryGame) = File(prints, "${g.core} ${g.saveStem}.srm.seen")

        /** slot.'s own copy of the save: what the core wrote. */
        fun play(text: String, g: LibraryGame = game) = own(g).writeText(text)

        /** The copy to the save folder at an eject, or the import at a launch that uses the folder's: both are the same now. */
        fun copied(g: LibraryGame = game) {
            local(own(g).readText(), g = g)
            print(g).writeText(FolderCopies.print("tree", sha256Hex(own(g).readBytes()), FolderCopies.mark(own(g))))
        }

        /** The launch after a crash: RetroArchStorage.copyOwnBack, then CloudUi.saveCopiedBack. */
        fun copiedBack(g: LibraryGame = game, written: Boolean = true) {
            val kept = if (!FolderCopies.kept(print(g))) emptyList()
                else listOf(StartedFile("srm", null, localText(g)!!.toByteArray(), own(g).readBytes()))
            sync.noteCopyBack(g, kept)
            if (written) copied(g)
        }

        /** The import of a launch that was answered "Resume where you left off", and nothing after it. */
        fun resumed(g: LibraryGame = game) =
            print(g).writeText(FolderCopies.print("tree", sha256Hex(localText(g)!!.toByteArray()), FolderCopies.KEPT))

        /** The mirror is the synced save, as it is after every eject and download. */
        fun mirrorIsBase(g: LibraryGame = game) = index.update(g.primaryKey) { it.copy(mirrorSha = it.cloudBaseSha) }

        /** As importBeforeLaunch tells it: nothing for a file that was kept over the folder's. */
        fun seen(g: LibraryGame = game): String? = print(g).takeIf { it.isFile && !FolderCopies.kept(it) }?.readLines()?.get(1)

        fun uncopied(g: LibraryGame) = FolderCopies.ownNewer(own(g), print(g), "tree") && localText(g) != own(g).readText()

        /** The launch goes on from slot.'s own save, whatever the folder has. */
        fun startsFromOwn(g: LibraryGame = game, sharedWith: String? = null, mirror: String? = null) = sync.noteStartedFrom(g,
            listOf(StartedFile("srm", seen(g), localText(g)?.toByteArray(), own(g).readBytes())), sharedWith) { mirror?.toByteArray() }

        /** slot was killed and starts again: only what is on disk (and the server) is left. */
        fun restart() {
            index = SaveIndex.open(indexFile)
            sync = newSync()
        }

        val game = addGame("Game.gba", "mGBA")

        fun addGame(file: String, core: String): LibraryGame {
            val g = testGame(file, core)
            games.add(g)
            val store = if (kind == SaveLocationKind.PRIVATE_ONLY) MemorySaveStore(t0) else folder
            locator.map[g.uri] = SaveLocation(store, core, tmp.newFolder(), kind)
            return g
        }

        fun library() = LibraryIndex(games.toList())

        fun localPath(g: LibraryGame = game, ext: String = "srm") = "${g.core}/${g.saveStem}.$ext"
        fun remotePath(g: LibraryGame = game, ext: String = "srm") = "slot-saves/${g.core}/${g.saveStem}.$ext"

        fun local(text: String, mtime: Long = now, g: LibraryGame = game, ext: String = "srm") =
            folder.put(localPath(g, ext), text.toByteArray(), mtime)

        fun localText(g: LibraryGame = game, ext: String = "srm"): String? =
            folder.bytes(localPath(g, ext))?.let { String(it) }

        fun remote(text: String, mtime: Long = now, g: LibraryGame = game, ext: String = "srm") =
            dav.seed(remotePath(g, ext), text.toByteArray(), mtime)

        fun remoteText(g: LibraryGame = game, ext: String = "srm"): String? = dav.text(remotePath(g, ext))

        fun versions(g: LibraryGame = game): List<String> =
            dav.paths("slot-saves/_versions/${g.core}/${g.saveStem}/").map { dav.text(it)!! }

        fun replaced(store: MemorySaveStore = folder): List<String> =
            store.paths().filter { it.startsWith("_replaced/") }.map { String(store.bytes(it)!!) }

        fun base(key: SaveKey = game.primaryKey): String? = index.get(key)?.cloudBaseSha

        fun syncAll(confirmed: Boolean = false): SyncOutcome = sync.syncAll(library(), confirmed)

        fun done(outcome: SyncOutcome): SyncReport {
            assertTrue("expected Done, got $outcome", outcome is SyncOutcome.Done)
            return (outcome as SyncOutcome.Done).report
        }

        /** Local [text], first sync (nothing on the server): uploaded, base recorded. */
        fun establish(text: String = "A"): SyncReport {
            local(text, t0)
            val report = done(syncAll(confirmed = true))
            assertEquals(text, remoteText())
            assertEquals(sha256Hex(text.toByteArray()), base())
            dav.clearLog()
            sidesAsked.clear()
            return report
        }
    }

    private fun priv(dev: Device, text: String, g: LibraryGame = dev.game, ext: String = "srm") =
        File(dev.locator.map.getValue(g.uri).privateDir, "${g.saveStem}.$ext").writeText(text)

    // --- A1: slot. ended in the middle of a game ------------------------------------------------------------

    /** Both devices have S0. This one plays on, its battery dies: S1 is slot.'s own copy only. Another one uploads S2. */
    private fun crashed(): Device {
        val dev = Device()
        dev.play("S0")
        dev.copied()
        dev.done(dev.syncAll(confirmed = true))
        dev.mirrorIsBase()
        dev.play("S1!")
        dev.now += 60_000
        dev.remote("S2")
        return dev
    }

    @Test fun a1NothingIsPulledOverASaveThatNeverReachedTheFolder() {
        val dev = crashed()
        assertEquals(emptyList<SaveKey>(), dev.done(dev.syncAll()).pulled)
        assertEquals("S0", dev.localText())
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = true))
        assertEquals("S0", dev.localText())
    }

    @Test fun a1TheNextLaunchTellsOfBothAndNeitherIsReplaced() {
        val dev = crashed()
        dev.syncAll()
        dev.copiedBack() // before the cloud is looked at
        val asks = dev.sync.launchCheck(dev.game, waitForCloud = true) as LaunchCheck.Asks
        assertEquals(dev.game.primaryKey, asks.conflicts.single().key)
        assertEquals("not \"may be older\"", ConflictReason.CHANGED_BOTH, asks.conflicts.single().reason)
        assertFalse(dev.startsFromOwn())
        dev.play("S1b"); dev.copied()
        val r = dev.done(dev.sync.syncGame(dev.game))
        assertEquals(1, r.conflicts.size)
        assertEquals("S2", dev.remoteText())
        assertEquals("S1b", dev.localText())
    }

    @Test fun a1WithNothingNewInTheCloudItGoesUpUnasked() {
        val dev = Device()
        dev.play("S0"); dev.copied()
        dev.done(dev.syncAll(confirmed = true))
        dev.mirrorIsBase()
        dev.play("S1!")
        dev.copiedBack()
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = true))
        assertTrue(dev.sync.pendingConflicts().isEmpty())
        assertFalse(dev.startsFromOwn())
        dev.play("S1b"); dev.copied()
        assertEquals(listOf(dev.game.primaryKey), dev.done(dev.sync.syncGame(dev.game)).pushed)
        assertEquals("S1b", dev.remoteText())
    }

    /** The launch copied the save back and was then cancelled: the next sync sends it, or asks when the cloud has a new one. */
    @Test fun a1ALaunchThatWasCancelledLeavesNoWrongQuestion() {
        val alone = Device()
        alone.play("S0"); alone.copied()
        alone.done(alone.syncAll(confirmed = true))
        alone.mirrorIsBase()
        alone.play("S1!")
        alone.copiedBack()
        alone.restart()
        val r = alone.done(alone.syncAll())
        assertEquals(listOf(alone.game.primaryKey), r.pushed)
        assertEquals(emptyList<CloudConflict>(), r.conflicts)
        assertEquals("S1!", alone.remoteText())

        val both = crashed()
        both.copiedBack()
        assertEquals(ConflictReason.CHANGED_BOTH, both.done(both.syncAll()).conflicts.single().reason)
        assertEquals("S2", both.remoteText())
        assertEquals("S1!", both.localText())
    }

    /** The folder has the cloud's save already (a state that never reached its folder, an older slot.): RESUME goes on from slot.'s. */
    @Test fun a1ResumeWhereYouLeftOffIsNeverUploadedOverTheCloudUnasked() {
        val dev = Device()
        dev.play("S0"); dev.copied()
        dev.done(dev.syncAll(confirmed = true))
        dev.now += 60_000
        dev.remote("S2")
        assertEquals(LaunchCheck.Pulled(listOf(dev.game.primaryKey)), dev.sync.launchCheck(dev.game, waitForCloud = true))
        assertTrue(dev.startsFromOwn()) // still S0
        dev.restart()
        dev.play("S0b"); dev.copied()
        val c = dev.done(dev.sync.syncGame(dev.game)).conflicts.single()
        assertEquals(ConflictReason.FRESH_START, c.reason)
        assertEquals("S2", dev.remoteText())
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepCloud))
        assertEquals("S2", dev.localText())
        assertFalse(dev.sync.isFresh(dev.game))
    }

    /**
     * The same, but slot. ended (or the launch was stopped) before the sync heard what the game starts from. The next launch
     * copies slot.'s own back over the downloaded save: that is no change of it.
     */
    @Test fun r1ResumeInALaunchThatWasInterruptedIsNeverUploadedOverTheCloudUnasked() {
        for (played in listOf(false, true)) for (launched in listOf(false, true)) for (ended in listOf(false, true)) {
            val dev = Device()
            dev.play("S0"); dev.copied()
            dev.done(dev.syncAll(confirmed = true))
            dev.now += 60_000
            dev.remote("S2")
            assertEquals(LaunchCheck.Pulled(listOf(dev.game.primaryKey)), dev.sync.launchCheck(dev.game, waitForCloud = true))
            dev.mirrorIsBase()
            dev.resumed()
            if (played) dev.play("S0b") // and the battery died
            dev.restart()
            assertEquals("not looked at before the next launch", emptyList<SaveKey>(), dev.done(dev.syncAll()).pushed)
            if (ended) { dev.copiedBack(written = false); dev.restart() } // ended again, before the first byte was written
            dev.copiedBack()
            dev.restart()
            if (launched) {
                dev.sync.launchCheck(dev.game, waitForCloud = true)
                assertEquals("S2", dev.remoteText())
                dev.play("S0c"); dev.copied(); dev.sync.noteUnsent(dev.game)
            }
            val mine = dev.localText()
            val r = dev.done(if (launched) dev.sync.syncGame(dev.game) else dev.syncAll())
            val what = "played=$played launched=$launched ended=$ended"
            assertEquals(what, emptyList<SaveKey>(), r.pushed)
            assertEquals(what, ConflictReason.FRESH_START, r.conflicts.single().reason)
            assertEquals(what, "S2", dev.remoteText())
            assertEquals(what, mine, dev.localText())
        }
    }

    /**
     * The same where nothing is copied back before the cloud is looked at (Share Core Saves for a GBA game, a folder that
     * could not be read for a moment): the import sends slot.'s own back to the folder and tells what the game starts from.
     */
    @Test fun r1AnInterruptedResumeIsToldByTheNextImportToo() {
        for (shared in listOf(null, "gpSP")) for (played in listOf(false, true)) {
            val dev = Device()
            dev.play("S0"); dev.copied()
            dev.done(dev.syncAll(confirmed = true))
            dev.now += 60_000
            dev.remote("S2")
            assertEquals(LaunchCheck.Pulled(listOf(dev.game.primaryKey)), dev.sync.launchCheck(dev.game, waitForCloud = true))
            dev.mirrorIsBase()
            dev.resumed()
            if (played) dev.play("S0b")
            dev.restart()
            val what = "shared=$shared played=$played"
            assertTrue(what, dev.startsFromOwn(sharedWith = shared, mirror = "S2"))
            dev.copied()
            dev.restart()
            dev.play("S0c"); dev.copied(); dev.sync.noteUnsent(dev.game)
            val r = dev.done(dev.sync.syncGame(dev.game))
            assertEquals(what, emptyList<SaveKey>(), r.pushed)
            assertEquals(what, ConflictReason.FRESH_START, r.conflicts.single().reason)
            assertEquals(what, "S2" to "S0c", dev.remoteText() to dev.localText())
        }
    }

    /** Kept over a file that another program put into the folder: the cloud has what slot.'s own was made from. */
    @Test fun r1ResumeOverAFileFromOutsideStillGoesUpUnasked() {
        val dev = Device()
        dev.play("S0"); dev.copied()
        dev.done(dev.syncAll(confirmed = true))
        dev.mirrorIsBase()
        dev.play("S1"); dev.local("other")
        dev.resumed()
        dev.copiedBack()
        assertFalse(dev.sync.isFresh(dev.game))
        assertEquals(listOf(dev.game.primaryKey), dev.done(dev.syncAll()).pushed)
        assertEquals("S1", dev.remoteText())
    }

    /** The copy failed after the marks were set: nothing is sent and nothing is pulled over it; the next try is as the first. */
    @Test fun r2ACopyBackThatFailsLeavesTheMarks() {
        val dev = crashed()
        dev.copiedBack(written = false)
        dev.restart()
        assertTrue(dev.sync.isUnsent(dev.game))
        val r = dev.done(dev.syncAll())
        assertEquals(emptyList<SaveKey>(), r.pushed + r.pulled)
        assertTrue(dev.sync.isUnsent(dev.game))
        assertEquals("S0" to "S2", dev.localText() to dev.remoteText())
        dev.copiedBack()
        assertEquals(ConflictReason.CHANGED_BOTH, dev.done(dev.syncAll()).conflicts.single().reason)
        assertEquals("S1!" to "S2", dev.localText() to dev.remoteText())
    }

    @Test fun a1TheUsualLaunchesAreNotMarked() {
        val dev = Device()
        dev.play("S0"); dev.copied()
        dev.done(dev.syncAll(confirmed = true))
        assertFalse(dev.startsFromOwn())
        // Played offline twice, nothing sent yet.
        dev.play("S1"); dev.copied()
        assertFalse(dev.startsFromOwn())
        dev.play("S2"); dev.copied()
        assertFalse(dev.startsFromOwn())
        // A download that the launch took.
        dev.done(dev.sync.syncGame(dev.game))
        dev.now += 60_000
        dev.remote("S3"); dev.syncAll()
        dev.play("S3")
        assertFalse(dev.startsFromOwn())
    }

    // --- known issue 2: an answer about one file says nothing about the others -------------------------------

    @Test fun anAnswerAboutOneFileLeavesTheOthersMarked() {
        val dev = Device()
        val g = dev.addGame("Fight.neo", "Geolith")
        for (ext in listOf("nv", "mcr")) dev.local("$ext 1", g = g, ext = ext)
        dev.done(dev.syncAll(confirmed = true))
        for (ext in listOf("nv", "mcr")) dev.folder.remove(dev.localPath(g, ext))
        assertTrue(dev.sync.noteLaunchStart(g, restoredLocalCopy = false, declinedCloud = true))
        for (ext in listOf("nv", "mcr")) dev.local("$ext new", g = g, ext = ext)
        val asked = dev.done(dev.sync.syncGame(g)).conflicts
        assertEquals(listOf("nv", "mcr"), asked.map { it.key.ext })
        dev.restart() // the open questions are gone from memory
        assertEquals(ResolveResult.Done, dev.sync.resolve(asked[0], Resolution.KeepDevice))
        assertTrue(dev.sync.isFresh(g))
        val left = dev.done(dev.sync.syncGame(g))
        assertEquals(emptyList<SaveKey>(), left.pushed)
        assertEquals("mcr 1", dev.remoteText(g, "mcr"))
        assertEquals(ResolveResult.Done, dev.sync.resolve(left.conflicts.single(), Resolution.KeepDevice))
        assertFalse(dev.sync.isFresh(g))
        assertFalse(dev.sync.isUnsent(g))
    }

    // --- C1: the clock goes with its save --------------------------------------------------------------------

    /** Save 0 and clock 0 on both sides; then the changes of the other device and of this one ("" = none). */
    private fun clocks(cloudSave: String = "", cloudClock: String = "", save: String = "", clock: String = ""): Device {
        val dev = Device()
        dev.local("SAVE-0"); dev.local("clock 0", ext = "rtc")
        dev.done(dev.syncAll(confirmed = true))
        dev.now += 60_000
        if (cloudSave != "") dev.remote(cloudSave)
        if (cloudClock != "") dev.remote(cloudClock, ext = "rtc")
        if (save != "") dev.local(save)
        if (clock != "") dev.local(clock, ext = "rtc")
        dev.sync.noteUnsent(dev.game)
        return dev
    }

    private fun Device.sides() = listOf(localText(), localText(ext = "rtc"), remoteText(), remoteText(ext = "rtc"))

    /** One sync asks nothing and leaves [save] and [clock] on both sides, with nothing owed. */
    private fun settles(dev: Device, save: String, clock: String) {
        val r = dev.done(dev.sync.syncGame(dev.game))
        assertEquals(emptyList<CloudConflict>(), r.conflicts)
        assertEquals(emptyList<String>(), r.errors)
        assertEquals(listOf(save, clock, save, clock), dev.sides())
        assertFalse(dev.sync.isUnsent(dev.game))
        assertNull(dev.sync.stateHold(dev.game, waitMs = 0))
        dev.dav.assertSafe()
    }

    @Test fun c1TheClockGoesWithASaveThatChangedOnOneSide() {
        settles(clocks(cloudClock = "clock B", save = "SAVE-A", clock = "clock A"), "SAVE-A", "clock A")
        settles(clocks(cloudSave = "SAVE-B", cloudClock = "clock B", clock = "clock A"), "SAVE-B", "clock B")
        settles(clocks(cloudClock = "clock B", save = "SAVE-A"), "SAVE-A", "clock 0")
        settles(clocks(cloudSave = "SAVE-B", clock = "clock A"), "SAVE-B", "clock 0")
    }

    @Test fun c1ClocksThatOnlyRanAreNotAskedAbout() {
        val both = clocks(cloudClock = "clock B", clock = "clock A")
        settles(both, "SAVE-0", "clock A")
        assertEquals(listOf("clock B"), both.versions())
        settles(clocks(cloudClock = "clock B"), "SAVE-0", "clock B")
        settles(clocks(clock = "clock A"), "SAVE-0", "clock A")
    }

    @Test fun c1OneQuestionAndTheClockFollowsTheAnswer() {
        for (cloud in listOf(true, false)) {
            val dev = clocks("SAVE-B", "clock B", "SAVE-A", "clock A")
            val c = dev.done(dev.sync.syncGame(dev.game)).conflicts.single()
            assertEquals(dev.game.primaryKey, c.key)
            assertEquals(listOf("SAVE-A", "clock A", "SAVE-B", "clock B"), dev.sides())
            assertEquals(ResolveResult.Done, dev.sync.resolve(c, if (cloud) Resolution.KeepCloud else Resolution.KeepDevice))
            settles(dev, if (cloud) "SAVE-B" else "SAVE-A", if (cloud) "clock B" else "clock A")
            if (!cloud) assertEquals(setOf("SAVE-B", "clock B"), dev.versions().toSet())
        }
    }

    @Test fun c1AClockWithoutASaveStaysWhereItIs() {
        val dev = Device()
        dev.remote("clock B", ext = "rtc")
        val r = dev.done(dev.syncAll(confirmed = true))
        assertTrue(r.errors.isEmpty() && r.conflicts.isEmpty() && r.pulled.isEmpty())
        dev.remote("SAVE-B")
        settles(dev, "SAVE-B", "clock B")
    }

    // --- known issue 1: Share Core Saves takes the other core's save -----------------------------------------

    private fun shared(started: String, seen: String?, moved: Boolean, unsentOther: Boolean = false, latestOther: String = "S1"): Boolean {
        val dev = Device()
        val other = dev.game.copy(core = "gpSP")
        dev.play("S1"); dev.copied()
        dev.done(dev.syncAll(confirmed = true))
        fun sha(s: String) = sha256Hex(s.toByteArray())
        for (g in listOf(dev.game, other)) dev.index.update(g.primaryKey) { it.copy(mirrorSha = sha("S1")) }
        dev.index.update(other.primaryKey) { it.copy(mirrorSha = sha(latestOther), cloudBaseSha = sha("S1")) }
        if (unsentOther) dev.sync.noteUnsent(other)
        if (moved) dev.index.update(dev.game.primaryKey) { it.copy(cloudRoot = "another folder") }
        val mirror = mapOf(dev.game.primaryKey to "S1", other.primaryKey to latestOther)
        val marked = dev.sync.noteStartedFrom(
            dev.game, listOf(StartedFile("srm", seen, "S1".toByteArray(), started.toByteArray(Charsets.ISO_8859_1))), "gpSP",
        ) { mirror[it]?.toByteArray() }
        assertEquals(marked, dev.sync.isFresh(dev.game))
        return marked
    }

    @Test fun sharedCoreSavesAreComparedByWhatTheGameReallyStartsFrom() {
        val s1 = sha256Hex("S1".toByteArray())
        assertFalse(shared("S1", s1, moved = true))
        assertFalse("gpSP's size", shared("S1\u00ff\u00ff\u00ff", s1, moved = true))
        assertTrue("an old one from the folder the saves moved to", shared("S0", s1, moved = true))
        assertFalse("the other core's, played offline", shared("S2", s1, moved = true, unsentOther = true, latestOther = "S2"))
        assertFalse("not moved: changed outside slot., the player's own", shared("S9", s1, moved = false))
    }

    // --- A2: Nestopia's Disk System saves --------------------------------------------------------------------

    @Test fun a2ADiskSystemSaveOfNestopiaIsSyncedAndACartridgesStaysAsItWas() {
        val dev = Device()
        val disk = dev.addGame("Disk.fds", "Nestopia")
        val cart = dev.addGame("Cart.nes", "Nestopia")
        dev.local("DISK-1", g = disk, ext = "sav")
        dev.local("CART-1", g = cart)
        dev.done(dev.syncAll(confirmed = true))
        assertEquals("DISK-1", dev.remoteText(disk, "sav"))
        dev.now += 60_000
        dev.remote("DISK-2", g = disk, ext = "sav")
        dev.remote("CART-2", g = cart)
        for (g in listOf(disk, cart)) assertTrue(dev.sync.launchCheck(g, waitForCloud = true) is LaunchCheck.Pulled)
        assertEquals("DISK-2", dev.localText(disk, "sav"))
        assertEquals("CART-2", dev.localText(cart))
        // The states a cartridge already has in the cloud still go with its save.
        val cartSha = sha256Hex("CART-2".toByteArray())
        assertEquals(cartSha, StatePairing.combine("Nestopia", mapOf("srm" to "CART-2".toByteArray())))
        assertFalse(cartSha == StatePairing.combine("Nestopia", mapOf("srm" to "CART-2".toByteArray(), "sav" to byteArrayOf(1))))
    }

    @Test fun a2AnotherEmulatorsSavBesideARomIsNotASave() {
        val index = LibraryIndex(listOf(testGame("Game.gba", "mGBA"), testGame("Disk.fds", "Nestopia")))
        assertNull(index.matchLoose("Game.sav"))
        assertEquals("Disk", index.matchLoose("Disk.sav")!!.games.single().saveStem)
    }

    // --- S1: a game that stayed loaded while another device played on ----------------------------------------

    private fun Device.movedOn(g: LibraryGame = game) = (sync.movedOn(g) as DavOk).value

    @Test fun s1ANewerSaveInTheCloudIsSeenWithoutAStateAndInEveryMode() {
        for ((core, file, ext) in extrasOnly + Triple("mGBA", "Zelda.gba", "srm")) for (byHand in listOf(false, true)) {
            val (dev, g) = synced(core, file, ext)
            dev.manual = byHand
            if (!byHand) dev.sync.launchCheck(g, waitForCloud = true)
            dev.playing = true
            assertNull(dev.movedOn(g))
            dev.remote("SAVE-2", g = g, ext = ext)
            dev.dav.seed("slot-saves/_versions/$core/${g.saveStem}/20270115-080100-Odin.$ext", "SAVE-1".toByteArray(), dev.now)
            dev.dav.clearLog()
            val moved = dev.movedOn(g)!!
            assertEquals("Odin", moved.device)
            assertEquals(dev.now, moved.savedMs)
            assertTrue("${dev.dav.methods()}", dev.dav.methods().none { it == "PUT" || it == "COPY" || it == "GET" })
            assertEquals("the same answer names the same save", moved.id, dev.movedOn(g)!!.id)
            // KEEP PLAYING HERE: the eject asks as before, and nothing is replaced.
            dev.local("SAVE-3", g = g, ext = ext)
            dev.playing = false
            assertEquals(1, dev.done(dev.sync.syncGame(g)).conflicts.size)
            assertEquals("SAVE-2", dev.remoteText(g, ext))
            // EJECT AND USE THAT ONE.
            assertEquals(ResolveResult.Done, dev.sync.takeCloud(g))
            assertEquals("SAVE-2", dev.localText(g, ext))
            assertTrue(dev.backups.list(g).any { String(dev.backups.read(it.id)!!.getValue(ext)) == "SAVE-3" })
            assertTrue(dev.sync.pendingConflicts().isEmpty())
            assertNull(dev.sync.stateHold(g, waitMs = 0))
            assertNull(dev.movedOn(g))
        }
    }

    @Test fun s1WhatTheLaunchAlreadySaidIsNotSaidAgain() {
        val dev = Device()
        dev.establish("SAVE-1")
        dev.now += 60_000
        dev.local("SAVE-A"); dev.remote("SAVE-B")
        assertTrue(dev.sync.launchCheck(dev.game, waitForCloud = true) is LaunchCheck.Asks) // started with this device's
        dev.playing = true
        assertNull(dev.movedOn())
        dev.remote("SAVE-C") // and played on once more
        assertNotNull(dev.movedOn())
    }

    @Test fun s1WithoutAnAnswerFromTheServerNothingIsClaimed() {
        val dev = Device()
        dev.establish("SAVE-1")
        dev.playing = true
        dev.remote("SAVE-2")
        dev.dav.networkDown = true
        assertTrue(dev.sync.movedOn(dev.game) is DavFailure)
        dev.dav.networkDown = false
        assertNotNull(dev.movedOn())
        dev.pausedSet.add("mGBA/Game")
        assertNull(dev.movedOn())
        // A clock alone is no progress.
        val d2 = Device()
        d2.local("clock 0", ext = "rtc")
        d2.establish("SAVE-1")
        d2.remote("clock B", ext = "rtc")
        assertNull(d2.movedOn())
    }

    @Test fun s1AFailedDownloadAfterTheEjectLosesNothing() {
        val dev = Device()
        dev.establish("SAVE-1")
        dev.now += 60_000
        dev.remote("SAVE-2"); dev.local("SAVE-3")
        dev.dav.fail = { method, _ -> if (method == "GET") DavFailure.Network("cut") else null }
        assertTrue(dev.sync.takeCloud(dev.game) is ResolveResult.Failed)
        assertEquals("SAVE-3", dev.localText())
        assertEquals("SAVE-2", dev.remoteText())
        dev.dav.fail = { _, _ -> null }
        assertEquals(1, dev.done(dev.sync.syncGame(dev.game)).conflicts.size) // asked as after any eject
    }

    // --- D1: a new clock is no new save ----------------------------------------------------------------------

    @Test fun d1ADownloadOfTheClockAloneDoesNotTouchTheSave() {
        for (kind in listOf(SaveLocationKind.PRIVATE_ONLY, SaveLocationKind.FOLDER)) {
            val dev = Device(kind = kind)
            val store = dev.locator.map.getValue(dev.game.uri).store as MemorySaveStore
            store.put(dev.localPath(), "SAVE".toByteArray(), t0)
            store.put(dev.localPath(ext = "rtc"), "clock 0".toByteArray(), t0)
            dev.done(dev.syncAll(confirmed = true))
            dev.now += 60_000
            store.now = dev.now
            dev.remote("clock B", ext = "rtc")
            val marked = ArrayList<List<SaveKey>>()
            dev.onMarked = { marked.add(it) }
            assertEquals(listOf(dev.game.key("rtc")), dev.done(dev.syncAll()).pulled)
            assertEquals("clock B", String(store.bytes(dev.localPath(ext = "rtc"))!!))
            assertEquals("not written again", t0, store.mtime(dev.localPath()))
            // Without a save folder the marker sets the resume point aside: only for another save.
            assertEquals("$kind", if (kind == SaveLocationKind.PRIVATE_ONLY) listOf("rtc") else listOf("srm", "rtc"), marked.single().map { it.ext })
        }
    }

    // --- E1: no part of a save at a launch ---------------------------------------------------------------------

    @Test fun e1AFileThatCantBeDownloadedFailsTheRestore() {
        for ((core, file, exts) in listOf(Triple("Gambatte", "Clock.gbc", listOf("srm", "rtc")), Triple("Geolith", "Fight.neo", listOf("nv", "mcr")))) {
            val dev = Device()
            val g = dev.addGame(file, core)
            for (ext in exts) dev.remote("cloud $ext", g = g, ext = ext)
            fun run() = CloudMissingSave(dev.dav, dev.index).run(g, dev.locator, emptyList(), dev.restore, askNetwork = true, recordBase = true) { MissingAnswer.USE }
            dev.dav.fail = { method, path -> if (method == "GET" && path.endsWith(exts[1])) DavFailure.ServerError(500) else null }
            assertTrue(run() is CloudMissingSave.Result.Failed)
            for (ext in exts) assertNull(dev.localText(g, ext))
            assertNull(dev.base(g.key(exts[0])))
            dev.dav.fail = { _, _ -> null }
            assertEquals(exts, (run() as CloudMissingSave.Result.Restored).keys.map { it.ext })
        }
        // No clock in the cloud is no failure.
        val dev = Device()
        dev.remote("SAVE")
        val r = CloudMissingSave(dev.dav, dev.index).run(dev.game, dev.locator, emptyList(), dev.restore, askNetwork = true, recordBase = true) { MissingAnswer.USE }
        assertEquals(listOf("srm"), (r as CloudMissingSave.Result.Restored).keys.map { it.ext })
    }

    // --- B1: games whose save is not an .srm ------------------------------------------------------------------

    private val extrasOnly = listOf(
        Triple("Geolith", "Fight.neo", "nv"), Triple("Geolith", "Fight.neo", "mcr"),
        Triple("Beetle NeoPop", "Pocket.ngp", "flash"), Triple("RACE", "Pocket.ngp", "ngf"),
    )

    @Test fun b1AFreshDeviceGetsTheSave() {
        for ((core, file, ext) in extrasOnly) {
            val dev = Device()
            val g = dev.addGame(file, core)
            dev.remote("CLOUD-1", g = g, ext = ext)
            val r = dev.done(dev.syncAll(confirmed = true))
            assertEquals("$core", emptyList<String>(), r.errors)
            assertEquals(listOf(g.key(ext)), r.pulled)
            assertEquals("CLOUD-1", dev.localText(g, ext))
            assertTrue(dev.sync.hasCloudSave(g))
            // and what is played on goes up with no question
            dev.now += 60_000
            dev.local("HERE-2", g = g, ext = ext)
            assertEquals(listOf(g.key(ext)), dev.done(dev.sync.syncGame(g)).pushed)
            assertEquals(listOf("CLOUD-1"), dev.versions(g))
        }
    }

    @Test fun b1ADownloadedGameGetsItsSave() {
        for ((core, file, ext) in extrasOnly) {
            val dev = Device()
            val g = dev.addGame(file, core)
            dev.remote("CLOUD-1", g = g, ext = ext)
            val r = dev.sync.pullMissing(listOf(g))
            assertEquals("$core $r", listOf(g), r.restored)
            assertEquals(listOf(g), r.settled.toList())
            assertEquals("CLOUD-1", dev.localText(g, ext))
        }
    }

    private fun synced(core: String, file: String, ext: String): Pair<Device, LibraryGame> {
        val dev = Device()
        val g = dev.addGame(file, core)
        dev.local("SAVE-1", g = g, ext = ext)
        dev.done(dev.syncAll(confirmed = true))
        assertEquals("SAVE-1", dev.remoteText(g, ext))
        dev.now += 60_000
        return dev to g
    }

    @Test fun b1ANewerCloudSaveComesDownByASyncAndAtTheLaunch() {
        for ((core, file, ext) in extrasOnly) {
            for (launch in listOf(false, true)) {
                val (dev, g) = synced(core, file, ext)
                assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(g, waitForCloud = true))
                dev.remote("SAVE-2", g = g, ext = ext)
                if (launch) assertEquals(LaunchCheck.Pulled(listOf(g.key(ext))), dev.sync.launchCheck(g, waitForCloud = true))
                else assertEquals(listOf(g.key(ext)), dev.done(dev.syncAll()).pulled)
                assertEquals("SAVE-2", dev.localText(g, ext))
                assertEquals("SAVE-1", dev.backups.list(g).first().let { String(dev.backups.read(it.id)!!.getValue(ext)) })
                assertNull(dev.sync.stateHold(g, waitMs = 0))
            }
        }
    }

    @Test fun b1BothChangedAsksAtTheLaunchAndEveryAnswerWorks() {
        for ((core, file, ext) in extrasOnly) for (cloud in listOf(true, false)) {
            val (dev, g) = synced(core, file, ext)
            dev.remote("SAVE-2", g = g, ext = ext)
            dev.local("SAVE-3", g = g, ext = ext)
            val check = dev.sync.launchCheck(g, waitForCloud = true)
            val c = (check as LaunchCheck.Asks).conflicts.single()
            assertEquals(g.key(ext), c.key)
            assertEquals(ResolveResult.Done, dev.sync.resolve(c, if (cloud) Resolution.KeepCloud else Resolution.KeepDevice))
            val won = if (cloud) "SAVE-2" else "SAVE-3"
            assertEquals(won, dev.localText(g, ext))
            assertEquals(won, dev.remoteText(g, ext))
            assertEquals(emptyList<CloudConflict>(), dev.done(dev.syncAll()).conflicts)
            if (cloud) assertTrue(dev.backups.list(g).any { String(dev.backups.read(it.id)!!.getValue(ext)) == "SAVE-3" })
            else assertEquals(listOf("SAVE-2"), dev.versions(g))
        }
    }

    @Test fun b1TheOldSaveCanBePutBack() {
        for ((core, file, ext) in extrasOnly) {
            val (dev, g) = synced(core, file, ext)
            dev.remote("SAVE-2", g = g, ext = ext)
            dev.syncAll()
            val info = PreviousSave.find(g, dev.backups, dev.locator)!!
            val r = PreviousSave.restore(g, info, dev.backups, dev.locator, dev.restore, BackupSource(dev.backups))
            assertTrue("$r", r is PreviousSave.Result.Done)
            assertEquals("SAVE-1", dev.localText(g, ext))
            // The launch offer takes it from Save Backups too.
            assertEquals(g.key(ext), BackupSource(dev.backups).latest(g.primaryKey)!!.key)
        }
    }

    @Test fun b1TheSaveIsOfferedAtALaunchWithoutOne() {
        for ((core, file, ext) in extrasOnly) {
            val dev = Device()
            val g = dev.addGame(file, core)
            dev.remote("CLOUD-1", g = g, ext = ext)
            fun run() = CloudMissingSave(dev.dav, dev.index).run(g, dev.locator, emptyList(), dev.restore, askNetwork = true, recordBase = true) { MissingAnswer.USE }
            assertEquals(listOf(g.key(ext)), (run() as CloudMissingSave.Result.Restored).keys)
            assertEquals("CLOUD-1", dev.localText(g, ext))
            assertEquals(sha256Hex("CLOUD-1".toByteArray()), dev.base(g.key(ext)))
            assertEquals(CloudMissingSave.Result.NotNeeded, run())
        }
    }

    @Test fun b1CloudCopiesHasEverySaveFile() {
        val (dev, g) = synced("Geolith", "Fight.neo", "nv")
        dev.local("CARD-1", g = g, ext = "mcr")
        dev.done(dev.sync.syncGame(g))
        dev.now += 60_000
        dev.local("CARD-2", g = g, ext = "mcr")
        dev.done(dev.sync.syncGame(g))
        val copies = (dev.sync.listCopies(g) as DavOk).value
        assertEquals(listOf("nv", "mcr"), copies.current.map { it.ext })
        val old = copies.versions.single()
        assertEquals("mcr", old.ext)
        assertEquals(CloudSync.PullCopyResult.Done, dev.sync.pullCopy(g, old, confirmed = true))
        assertEquals("CARD-1", dev.localText(g, "mcr"))
        assertEquals("SAVE-1", dev.localText(g, "nv"))
    }

    @Test fun b1StartingWithoutTheSyncedSaveAsksBeforeItsUpload() {
        val (dev, g) = synced("Beetle NeoPop", "Pocket.ngp", "flash")
        dev.folder.remove(dev.localPath(g, "flash"))
        assertTrue(dev.sync.noteLaunchStart(g, restoredLocalCopy = false, declinedCloud = true))
        dev.local("NEW", g = g, ext = "flash")
        val c = dev.done(dev.sync.syncGame(g)).conflicts.single()
        assertEquals(ConflictReason.FRESH_START, c.reason)
        assertEquals("SAVE-1", dev.remoteText(g, "flash"))
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepDevice))
        assertFalse(dev.sync.isFresh(g))
        assertNull(dev.sync.stateHold(g, waitMs = 0))
    }

    @Test fun aClockAloneIsStillNoSave() {
        val dev = Device()
        val backup = Candidate("backup", dev.game.primaryKey, "", 0L, 1L, "", "")
        val source = object : fyi.slot.konkr.saves.SaveSource {
            override val name = "backup"
            override fun latest(key: SaveKey): Candidate? = null
            override fun fetch(candidate: Candidate) = mapOf("rtc" to byteArrayOf(1))
        }
        assertTrue(dev.restore.restore(dev.game, backup, source) is fyi.slot.konkr.saves.RestoreResult.Failed)
    }

    @Test fun aFailedDownloadOfOneFileInstallsNoneOfTheGame() {
        val dev = Device()
        val g = dev.addGame("Fight.neo", "Geolith")
        dev.remote("NV", g = g, ext = "nv")
        dev.remote("CARD", g = g, ext = "mcr")
        dev.dav.fail = { method, path -> if (method == "GET" && path.endsWith(".mcr")) DavFailure.Network("cut") else null }
        dev.syncAll(confirmed = true)
        dev.dav.fail = { _, _ -> null }
        assertNull(dev.localText(g, "nv"))
        val r = dev.done(dev.syncAll())
        assertEquals(emptyList<String>(), r.errors)
        assertEquals("NV", dev.localText(g, "nv"))
        assertEquals("CARD", dev.localText(g, "mcr"))
    }
}
