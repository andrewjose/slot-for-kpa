package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.BackupReason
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

class CloudSyncTest {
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
        var onMarker: () -> Unit = {}
        val restore = SaveRestore(backups, locator, NoSaveEvents) { g, l, _ ->
            onMarker()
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
        val timingLines = ArrayList<String>()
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
            isPaused = { core, stem -> "$core/$stem" in pausedSet },
            initialClockSkewMs = initialSkew,
            onClockCheck = { clockChecks.add(it) },
            launchBudgetMs = { budgetMs },
            firstSyncDone = { firstSyncFlag },
            onFirstSync = { firstSyncFlag = it; firstSyncStored.add(it) },
            known = known,
            localIo = io,
            stateSides = { _, askServer -> sidesAsked.add(askServer); sides ?: throw IllegalStateException("state index") },
            timing = { timingLines.add(it) },
        )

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

    // ---------------------------------------------------------------------------------------
    // The timing line (test25)
    // ---------------------------------------------------------------------------------------

    @Test
    fun aFullRunWritesOneTimingLineAndCountsTheSaveFilesItRead() {
        val dev = Device()
        dev.local("A")
        for (name in listOf("Two", "Three")) {
            val g = dev.addGame("$name.gba", "mGBA")
            dev.local(name, g = g)
        }
        dev.addGame("Empty.gba", "mGBA")
        dev.done(dev.syncAll(confirmed = true))
        dev.timingLines.clear()
        dev.done(dev.syncAll())
        val line = dev.timingLines.single()
        assertTrue(line, line.startsWith("SAVES_PASS full=1 games=4 cores=1 "))
        assertTrue(line, " read=3/" in line)
        assertTrue(line, " list=2/" in line)
        assertTrue(line, line.endsWith(" done=1 left=0"))
    }

    // ---------------------------------------------------------------------------------------
    // The decision table
    // ---------------------------------------------------------------------------------------

    @Test fun decisionTable() {
        fun d(l: String?, r: String?, b: String?, lm: Long = 0, rm: Long = 0, stale: Boolean = false) =
            CloudDecide.decide(l, r != null, r, b, lm, rm, stale)
        assertEquals(FileAction.NOTHING, d(null, null, null))
        assertEquals(FileAction.NOTHING, d(null, null, "b"))
        assertEquals(FileAction.PUSH_NEW, d("l", null, null))
        assertEquals(FileAction.PUSH_NEW, d("l", null, "l")) // deleted in the cloud: copied back, never deleted here
        assertEquals(FileAction.PULL_NEW, d(null, "r", null))
        assertEquals(FileAction.PULL_NEW, d(null, "r", "r")) // deleted here: copied back
        assertEquals(FileAction.RECORD_BASE, d("x", "x", null))
        assertEquals(FileAction.RECORD_BASE, d("x", "x", "old"))
        assertEquals(FileAction.ASK, d("l", "r", null, 10, 20))
        assertEquals(FileAction.ASK, d("l", "r", null, 20, 10))
        assertEquals(FileAction.PULL, d("b", "r", "b"))
        assertEquals(FileAction.PUSH, d("l", "b", "b"))
        // 3.0.20 (D): both changed always asks, whatever the times say.
        assertEquals(FileAction.ASK, d("l", "r", "b", 20, 10))
        assertEquals(FileAction.ASK, d("l", "r", "b", 10, 20))
        assertEquals(FileAction.ASK, d("l", "r", "b", 10, 10)) // a tie is never guessed
        assertEquals(FileAction.ASK, d("l", "r", "b", 0, 10)) // unknown time
        assertEquals(FileAction.ASK, d("l", "r", "b", 20, 10, stale = true))
        // A launch that was not checked does not stop the one-sided cases.
        assertEquals(FileAction.PULL, d("b", "r", "b", stale = true))
        assertEquals(FileAction.PUSH, d("l", "b", "b", stale = true))
        // Unknown remote content with both present: do nothing rather than guess.
        assertEquals(FileAction.NOTHING, CloudDecide.decide("l", true, null, "b", 1, 2, false))
    }

    @Test fun layoutPaths() {
        val key = SaveKey("Beetle NeoPop", "Game [1a2b3c4d]", "flash")
        assertEquals("slot-saves/Beetle NeoPop/Game [1a2b3c4d].flash", CloudLayout.file(key))
        assertEquals(
            "slot-saves/_versions/Beetle NeoPop/Game [1a2b3c4d]/20270115-080000-Pocket_A.flash",
            CloudLayout.version(key, 1_800_000_000_000L, CloudLayout.safeDevice("Pocket A")),
        )
        assertEquals("_replaced/Beetle NeoPop/Game [1a2b3c4d].20270115-080000.flash", CloudLayout.replaced(key, t0))
        assertEquals("slot-saves/_devices/KONKR_Pocket.json", CloudLayout.deviceFile(CloudLayout.safeDevice(" KONKR Pocket/../")))
        assertEquals("device", CloudLayout.safeDevice("  "))
        val hex = "ab".repeat(32)
        assertEquals(hex, CloudLayout.shaFromEtag("\"sha256-$hex\""))
        assertEquals(hex, CloudLayout.shaFromEtag("W/\"sha256-${hex.uppercase()}\""))
        assertNull(CloudLayout.shaFromEtag("\"e12\""))
        assertNull(CloudLayout.shaFromEtag(null))
        assertFalse(CloudLayout.syncable(SaveKey("", "Game", "srm")))
        assertFalse(CloudLayout.syncable(SaveKey("_versions", "Game", "srm")))
    }

    // ---------------------------------------------------------------------------------------
    // 3.3.0: the save of a "Game (folder)" of 3.2.0 takes the plain name (save_names/takeover.rs)
    // ---------------------------------------------------------------------------------------

    /** What the takeover leaves: slot.'s own copy has the latest save, and the base is forgotten (AndroidSaves). */
    private fun takenOver(kind: SaveLocationKind, text: String, before: String?): Device {
        val dev = Device(kind = kind)
        val loc = dev.locator.map.getValue(dev.game.uri)
        if (before != null) { // the older plain save, synced; then a second device went on from it, or not
            loc.store.write("mGBA/Game.srm", before.toByteArray())
            dev.done(dev.syncAll(confirmed = true))
            dev.index.update(dev.game.primaryKey) { it.copy(cloudBaseSha = null, cloudEtag = null, cloudSyncedAt = 0L) }
        }
        // With a save folder the older one stays there until the launch.
        File(loc.privateDir, "Game.srm").writeText(text)
        if (kind == SaveLocationKind.PRIVATE_ONLY) loc.store.write("mGBA/Game.srm", text.toByteArray())
        return dev
    }

    @Test fun aSaveThatTookThePlainNameIsAskedAboutNeverOverwrittenNorUploadedOverAnother() {
        for (kind in listOf(SaveLocationKind.PRIVATE_ONLY, SaveLocationKind.FOLDER)) {
            val dev = takenOver(kind, real(5), null)
            dev.remote(real(9))
            val outcome = dev.syncAll(confirmed = true)
            assertEquals("$kind", 1, dev.done(outcome).conflicts.size)
            assertEquals(ConflictReason.NEVER_SYNCED, dev.sync.pendingConflicts().single().reason)
            assertEquals(real(9), dev.remoteText())
            assertEquals(real(5), File(dev.locator.map.getValue(dev.game.uri).privateDir, "Game.srm").readText())
            assertNull(dev.localText())
        }
    }

    @Test fun aSyncedPlainSaveIsAskedAboutBeforeTheOneThatTookItsNameGoesUp() {
        val dev = takenOver(SaveLocationKind.PRIVATE_ONLY, real(5), real(1))
        assertEquals(1, dev.done(dev.syncAll()).conflicts.size)
        assertEquals(real(1), dev.remoteText())
    }

    @Test fun withNothingOnTheServerItGoesUp() {
        for (kind in listOf(SaveLocationKind.PRIVATE_ONLY, SaveLocationKind.FOLDER)) {
            val dev = takenOver(kind, real(5), null)
            dev.done(dev.syncAll(confirmed = true))
            assertEquals("$kind", real(5), dev.remoteText())
        }
    }

    // ---------------------------------------------------------------------------------------
    // One-sided changes
    // ---------------------------------------------------------------------------------------

    @Test fun firstSyncWithOnlyUploadsStillShowsThePlanFirst() {
        val dev = Device()
        dev.local("A")
        val outcome = dev.syncAll()
        assertTrue(outcome.toString(), outcome is SyncOutcome.NeedsFirstSyncConfirmation)
        val plan = (outcome as SyncOutcome.NeedsFirstSyncConfirmation).plan
        assertEquals(listOf(PlannedFile(dev.game, dev.game.primaryKey)), plan.upload)
        assertTrue(plan.restore.isEmpty() && plan.conflicts.isEmpty())
        assertTrue(plan.needsConfirmation)
        assertTrue(plan.message(), plan.message().contains("Upload 1 file(s)"))
        assertTrue(plan.message(), plan.message().startsWith("The server has no saves for the games in your library yet."))
        assertTrue(dev.dav.methods().none { it == "COPY" })
        assertNull(dev.remoteText())
        assertTrue(dev.sync.isFirstSync())
    }

    @Test fun firstSyncWithNothingAnywhereJustRuns() {
        val dev = Device()
        assertTrue(dev.syncAll() is SyncOutcome.Done)
    }

    @Test fun firstSyncWithAnEmptyServerShowsTheUploadPlanThenUploads() {
        val dev = Device()
        dev.local("A")
        val report = dev.done(dev.syncAll(confirmed = true))
        assertEquals(listOf(dev.game.primaryKey), report.pushed)
        assertEquals("A", dev.remoteText())
        assertTrue(dev.dav.requests.any { it.startsWith("PUT slot-saves/mGBA/Game.srm create-only") })
        assertEquals(sha256Hex("A".toByteArray()), dev.base())
        assertEquals(dev.dav.etag(dev.remotePath()), dev.index.get(dev.game.primaryKey)?.cloudEtag)
        assertFalse(dev.sync.isFirstSync())
        // the device file is informational and written after a sync
        assertTrue(dev.dav.text("slot-saves/_devices/Pocket_A.json")!!.contains("\"device\":\"Pocket_A\""))
        dev.dav.assertSafe()
    }

    @Test fun anUnchangedSecondSyncTransfersNothing() {
        val dev = Device()
        dev.establish("A")
        val report = dev.done(dev.syncAll())
        assertTrue(report.pushed.isEmpty() && report.pulled.isEmpty() && report.recorded.isEmpty())
        assertFalse(dev.dav.methods().contains("GET"))
        assertEquals(listOf("PUT"), dev.dav.methods().filter { it == "PUT" || it == "COPY" }) // device file only
        dev.dav.assertSafe()
    }

    @Test fun changedInTheCloudOnlyPullsWithACloudBackupFirstAndTheAdoptMarkerAfter() {
        val dev = Device()
        dev.establish("A")
        dev.now += 60_000
        dev.remote("B", dev.now)
        val report = dev.done(dev.syncAll())
        assertEquals(listOf(dev.game.primaryKey), report.pulled)
        assertEquals("B", dev.localText())
        // the adopt marker was written after the new file was in place
        assertEquals(listOf("B"), dev.markers)
        // the replaced save was backed up with reason "cloud" (the restore's own backup was identical, so skipped)
        val list = dev.backups.list(dev.game)
        assertEquals(listOf(BackupReason.CLOUD), list.map { it.reason })
        assertEquals("A", String(dev.backups.read(list[0].id)!!.getValue("srm")))
        assertEquals(sha256Hex("B".toByteArray()), dev.base())
        assertEquals(dev.dav.etag(dev.remotePath()), dev.index.get(dev.game.primaryKey)?.cloudEtag)
        assertEquals("B", dev.remoteText()) // nothing uploaded
        dev.dav.assertSafe()
    }

    @Test fun changedOnThisDeviceOnlyPushesAfterKeepingTheOldCloudCopyInVersions() {
        val dev = Device()
        dev.establish("A")
        val oldEtag = dev.dav.etag(dev.remotePath())
        dev.now += 60_000
        dev.local("B", dev.now)
        val report = dev.done(dev.syncAll(confirmed = true))
        assertEquals(listOf(dev.game.primaryKey), report.pushed)
        assertEquals("B", dev.remoteText())
        assertEquals(listOf("A"), dev.versions())
        val copy = dev.dav.requests.indexOfFirst { it.startsWith("COPY slot-saves/mGBA/Game.srm -> slot-saves/_versions/mGBA/Game/") }
        val put = dev.dav.requests.indexOfFirst { it == "PUT slot-saves/mGBA/Game.srm if-match $oldEtag" }
        assertTrue(dev.dav.requests.toString(), copy in 0 until put)
        assertTrue(dev.dav.paths("slot-saves/_versions/").single().endsWith("-Pocket_A.srm"))
        assertTrue(dev.markers.isEmpty())
        dev.dav.assertSafe()
    }

    @Test fun onlyInTheCloudIsCopiedHereAndOnlyHereIsCopiedUpNeverDeleted() {
        val dev = Device()
        val other = dev.addGame("Other.gba", "mGBA")
        // Game was synced before, then its cloud file vanished (removed by hand on the server).
        dev.index.update(dev.game.primaryKey) { it.copy(cloudBaseSha = sha256Hex("A".toByteArray()), cloudEtag = "\"gone\"") }
        dev.local("A")
        // Other was synced before too, and this device lost its save.
        dev.index.update(other.primaryKey) { it.copy(cloudBaseSha = sha256Hex("O".toByteArray()), cloudEtag = "\"o\"") }
        dev.remote("O", g = other)
        val report = dev.done(dev.syncAll())
        assertEquals("A", dev.remoteText()) // copied back up; the local file is not deleted
        assertEquals("A", dev.localText())
        assertEquals("O", dev.localText(other)) // copied back down; the cloud file is not deleted
        assertEquals("O", dev.remoteText(other))
        assertEquals(listOf(dev.game.primaryKey), report.pushed)
        assertEquals(listOf(other.primaryKey), report.pulled)
        dev.dav.assertSafe()
    }

    @Test fun equalContentWithoutABaseOnlyRecordsTheBase() {
        val dev = Device(FakeWebDav.EtagStyle.SHA256)
        dev.local("same")
        dev.remote("same")
        val report = dev.done(dev.syncAll(confirmed = true))
        assertEquals(listOf(dev.game.primaryKey), report.recorded)
        assertTrue(report.pushed.isEmpty() && report.pulled.isEmpty())
        assertFalse(dev.dav.methods().contains("GET")) // the sha came from the ETag
        assertTrue(dev.dav.requests.none { it.startsWith("PUT slot-saves/mGBA/") || it.startsWith("COPY") })
        assertEquals(sha256Hex("same".toByteArray()), dev.base())
        dev.dav.assertSafe()
    }

    @Test fun equalContentWithOpaqueEtagsIsCheckedByContent() {
        val dev = Device(FakeWebDav.EtagStyle.OPAQUE)
        dev.local("same")
        dev.remote("same")
        val report = dev.done(dev.syncAll(confirmed = true))
        assertEquals(listOf(dev.game.primaryKey), report.recorded)
        assertTrue(dev.dav.methods().contains("GET"))
        assertTrue(dev.dav.requests.none { it.startsWith("PUT slot-saves/mGBA/") })
        dev.dav.assertSafe()
    }

    // ---------------------------------------------------------------------------------------
    // Both changed
    // ---------------------------------------------------------------------------------------

    @Test fun bothChangedAlwaysAsksEvenWhenThisDevicesCopyIsNewer() {
        // 3.0.20 (D): the newer mtime no longer wins; KEEP THIS DEVICE then keeps the cloud's in _versions.
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        dev.local("C", t0 + 20_000)
        val report = dev.done(dev.syncAll())
        assertEquals(ConflictReason.CHANGED_BOTH, report.conflicts.single().reason)
        assertEquals("B", dev.remoteText())
        assertEquals("C", dev.localText())
        assertTrue(dev.versions().isEmpty())
        assertEquals(ResolveResult.Done, dev.sync.resolve(dev.sync.pendingConflicts().single(), Resolution.KeepDevice))
        assertEquals("C", dev.remoteText())
        assertEquals(listOf("B"), dev.versions())
        dev.dav.assertSafe()
    }

    @Test fun manualModeAlwaysAsksWhenBothChangedEvenIfOneSideIsClearlyNewer() {
        // MANUAL: no launch check ever ran, so the newer time must not overwrite a save never seen.
        val dev = Device()
        dev.establish("A")
        dev.manual = true
        dev.remote("B", t0 + 10_000)
        dev.local("C", t0 + 20_000)
        val report = dev.done(dev.syncAll())
        assertEquals(1, report.conflicts.size)
        assertEquals(ConflictReason.MANUAL_MODE, report.conflicts.single().reason)
        assertEquals("B", dev.remoteText())
        assertEquals("C", dev.localText())
        assertTrue(dev.versions().isEmpty())
        // a change on one side only still syncs by itself in MANUAL
        dev.dav.assertSafe()
    }

    @Test fun manualModeStillPushesAndPullsOneSidedChanges() {
        val dev = Device()
        dev.establish("A")
        dev.manual = true
        dev.local("B", t0 + 10_000)
        dev.done(dev.syncAll())
        assertEquals("B", dev.remoteText())
        dev.remote("C", t0 + 20_000)
        dev.done(dev.syncAll())
        assertEquals("C", dev.localText())
        dev.dav.assertSafe()
    }

    @Test fun bothChangedAsksEvenWhenTheCloudsIsNewerAndKeepBothKeepsThisDevicesInReplaced() {
        val dev = Device()
        dev.establish("A")
        dev.local("C", t0 + 10_000)
        dev.remote("B", t0 + 20_000)
        val report = dev.done(dev.syncAll())
        assertEquals(1, report.conflicts.size)
        assertEquals("C", dev.localText())
        val c = dev.sync.pendingConflicts().single()
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepBoth(Side.CLOUD)))
        assertEquals("B", dev.localText())
        assertEquals("B", dev.remoteText())
        assertEquals(listOf("C"), dev.replaced())
        assertTrue(dev.folder.paths().any { it.matches(Regex("_replaced/mGBA/Game\\.\\d{8}-\\d{6}\\.srm")) })
        // and it was also backed up as usual
        assertEquals("C", String(dev.backups.read(dev.backups.list(dev.game).first().id)!!.getValue("srm")))
        assertEquals(listOf("B"), dev.markers)
        dev.dav.assertSafe()
    }

    @Test fun withoutASaveFolderReplacedGoesToTheAppFilesFallback() {
        val dev = Device(kind = SaveLocationKind.PRIVATE_ONLY)
        val store = dev.locator.map[dev.game.uri]!!.store as MemorySaveStore
        store.put("mGBA/Game.srm", "A".toByteArray(), t0)
        dev.done(dev.syncAll(confirmed = true))
        store.put("mGBA/Game.srm", "C".toByteArray(), t0 + 10_000)
        dev.remote("B", t0 + 20_000)
        dev.done(dev.syncAll())
        assertEquals(ResolveResult.Done, dev.sync.resolve(dev.sync.pendingConflicts().single(), Resolution.KeepBoth(Side.CLOUD)))
        assertEquals("B", String(store.bytes("mGBA/Game.srm")!!))
        assertEquals(listOf("C"), dev.replaced(dev.replacedFallback))
        assertTrue(store.paths().none { it.startsWith("_replaced/") })
        dev.dav.assertSafe()
    }

    @Test fun neverSyncedAndDifferentAsksAndNeverPicks() {
        val dev = Device()
        dev.local("mine", t0 + 50_000)
        dev.remote("theirs", t0 + 10_000)
        val first = dev.syncAll()
        assertTrue(first is SyncOutcome.NeedsFirstSyncConfirmation)
        val report = dev.done(dev.syncAll(confirmed = true))
        assertEquals(1, report.conflicts.size)
        assertEquals(ConflictReason.NEVER_SYNCED, report.conflicts.single().reason)
        assertTrue(report.pushed.isEmpty() && report.pulled.isEmpty())
        assertEquals("mine", dev.localText())
        assertEquals("theirs", dev.remoteText())
        assertTrue(dev.dav.requests.none { it.startsWith("PUT slot-saves/mGBA/") || it.startsWith("COPY") })
        assertEquals(1, dev.sync.pendingConflicts().size)
        // asked again on the next sync, still not picked
        val again = dev.done(dev.syncAll(confirmed = true))
        assertEquals(1, again.conflicts.size)
        assertEquals("theirs", dev.remoteText())
        dev.dav.assertSafe()
    }

    private fun conflicted(): Device {
        val dev = Device()
        dev.local("mine", t0 + 50_000)
        dev.remote("theirs", t0 + 10_000)
        dev.done(dev.syncAll(confirmed = true))
        assertEquals(1, dev.sync.pendingConflicts().size)
        dev.dav.clearLog()
        return dev
    }

    /** Two copies of a game in two ROM folders: one save, in the home folder, whichever copy was played. */
    @Test fun theSecondCopysProgressIsSentAndNoOlderSaveComesBack() {
        val d = Device()
        d.local("s1", t0 - 10_000)
        d.done(d.syncAll(confirmed = true))
        val copy = d.game.copy(uri = "content://roms2/Game.gba")
        d.games.add(copy)
        d.locator.map[copy.uri] = d.locator.map.getValue(d.game.uri)
        // The other folder still has an old save of that name: nothing reads it.
        d.folder.put("other/mGBA/Game.srm", "s0".toByteArray(), t0 + 90_000)
        d.now = t0 + 60_000
        d.local("s2")
        assertEquals(copy, d.library().byUri(copy.uri))
        assertTrue(d.done(d.sync.syncGame(d.library().byUri(copy.uri)!!)).conflicts.isEmpty())
        assertEquals("s2", d.remoteText())
        repeat(2) {
            d.now += 60_000
            assertTrue(d.done(d.syncAll()).conflicts.isEmpty())
            assertEquals("s2" to "s2", d.localText() to d.remoteText())
        }
    }

    /** Clean Up renamed a coded save to a name the cloud has: asked, and the coded file on the server stays. */
    @Test fun aCleanedUpNameIsAskedAboutAndTheCodedCloudFileStays() {
        val d = Device()
        val coded = d.game.copy(uri = "content://roms2/Game.gba", saveStem = "Game [1a2b3c4d]")
        d.games[0] = coded
        d.locator.map[coded.uri] = d.locator.map.getValue(d.game.uri)
        d.local("mine", t0 - 10_000, coded)
        d.done(d.syncAll(confirmed = true))
        d.remote("theirs", t0 - 5_000)
        // The name is switched: the file is copied, the plain name has no base (SaveBackupsCloud.nameCleaned).
        d.games[0] = coded.copy(saveStem = "Game")
        for (mtime in listOf(t0 - 10_000, t0 + 90_000)) {
            d.local("mine", mtime)
            val report = d.done(d.syncAll())
            assertEquals(1, report.conflicts.size)
            assertEquals("mine" to "theirs", d.localText() to d.remoteText())
        }
        assertEquals("mine", d.remoteText(coded))
    }

    @Test fun keepCloud() {
        val dev = conflicted()
        assertEquals(ResolveResult.Done, dev.sync.resolve(dev.sync.pendingConflicts()[0], Resolution.KeepCloud))
        assertEquals("theirs", dev.localText())
        assertEquals("theirs", dev.remoteText())
        assertEquals(listOf("theirs"), dev.markers)
        assertEquals(BackupReason.CLOUD, dev.backups.list(dev.game).first().reason)
        assertTrue(dev.sync.pendingConflicts().isEmpty())
        assertEquals(sha256Hex("theirs".toByteArray()), dev.base())
        dev.dav.assertSafe()
    }

    @Test fun keepThisDevice() {
        val dev = conflicted()
        assertEquals(ResolveResult.Done, dev.sync.resolve(dev.sync.pendingConflicts()[0], Resolution.KeepDevice))
        assertEquals("mine", dev.remoteText())
        assertEquals(listOf("theirs"), dev.versions())
        assertTrue(dev.sync.pendingConflicts().isEmpty())
        assertEquals(sha256Hex("mine".toByteArray()), dev.base())
        dev.dav.assertSafe()
    }

    @Test fun keepBothWithThisDeviceWinning() {
        val dev = conflicted()
        assertEquals(ResolveResult.Done, dev.sync.resolve(dev.sync.pendingConflicts()[0], Resolution.KeepBoth(Side.DEVICE)))
        assertEquals("mine", dev.remoteText())
        assertEquals("mine", dev.localText())
        assertEquals(listOf("theirs"), dev.versions()) // one copy, not two
        assertEquals(listOf("theirs"), dev.replaced())
        dev.dav.assertSafe()
    }

    @Test fun keepBothWithTheCloudWinning() {
        val dev = conflicted()
        assertEquals(ResolveResult.Done, dev.sync.resolve(dev.sync.pendingConflicts()[0], Resolution.KeepBoth(Side.CLOUD)))
        assertEquals("theirs", dev.localText())
        assertEquals("theirs", dev.remoteText())
        assertEquals(listOf("mine"), dev.versions())
        assertEquals(listOf("mine"), dev.replaced())
        dev.dav.assertSafe()
    }

    @Test fun aConflictThatChangedSinceItWasAskedIsStale() {
        val dev = conflicted()
        val conflict = dev.sync.pendingConflicts()[0]
        dev.remote("theirs, newer", t0 + 70_000)
        assertEquals(ResolveResult.Stale, dev.sync.resolve(conflict, Resolution.KeepDevice))
        assertEquals("theirs, newer", dev.remoteText())
        assertEquals("mine", dev.localText())
        assertTrue(dev.sync.pendingConflicts().isEmpty())
        dev.dav.assertSafe()
    }

    // ---------------------------------------------------------------------------------------
    // 412 races
    // ---------------------------------------------------------------------------------------

    @Test fun aRaceOnUploadIsReplannedOnce() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 30_000)
        var raced = false
        dev.dav.beforePut = { path ->
            if (path == dev.remotePath() && !raced) {
                raced = true
                dev.remote("C", t0 + 20_000) // another device uploads between our look and our PUT
            }
        }
        val report = dev.done(dev.syncAll())
        assertTrue(raced)
        assertEquals(1, dev.dav.requests.count { it.startsWith("PUT slot-saves/mGBA/Game.srm if-match") })
        // re-planned: both changed now -> asked (3.0.20 D), the other device's C stays
        assertEquals("C", dev.remoteText())
        assertEquals("B", dev.localText())
        assertTrue(report.pushed.isEmpty())
        assertEquals(1, report.conflicts.size)
        dev.dav.assertSafe()
    }

    @Test fun aSecondRaceGivesUpQuietly() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 30_000)
        var n = 0
        dev.dav.beforePut = { path ->
            // rewritten with the base's content each time (a new ETag): still a plain PUSH on the re-plan
            if (path == dev.remotePath()) { ++n; dev.remote("A", t0 + 20_000) }
        }
        val report = dev.done(dev.syncAll())
        assertEquals(2, n)
        assertTrue(report.pushed.isEmpty())
        assertTrue(report.skipped.single().contains("changed on the server during the sync"))
        assertTrue(report.errors.isEmpty())
        assertEquals("A", dev.remoteText())
        assertEquals("B", dev.localText())
        dev.dav.assertSafe()
    }

    // ---------------------------------------------------------------------------------------
    // Launch
    // ---------------------------------------------------------------------------------------

    @Test fun networkDownAtLaunchThenANewLocalSaveAsksInsteadOfOverwriting() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B from the other device", t0 + 10_000)
        dev.dav.networkDown = true
        assertTrue(dev.sync.launchCheck(dev.game, waitForCloud = true) is LaunchCheck.NotChecked)
        dev.dav.networkDown = false
        // played on top of the old save, saved later: newer by mtime, but must not overwrite
        dev.local("C", t0 + 20_000)
        val report = dev.done(dev.sync.syncGame(dev.game))
        assertEquals(1, report.conflicts.size)
        assertEquals("B from the other device", dev.remoteText())
        assertEquals("C", dev.localText())
        assertTrue(dev.versions().isEmpty())
        dev.dav.assertSafe()
    }

    @Test fun aLaunchWithNoBudgetLeftProceedsUncheckedAndTheNextSyncAsks() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B from the other device", t0 + 10_000)
        assertTrue(dev.sync.launchCheck(dev.game, waitForCloud = true, budgetLeftMs = 0L) is LaunchCheck.NotChecked)
        assertEquals("A", dev.localText())
        dev.local("C", t0 + 20_000)
        val report = dev.done(dev.sync.syncGame(dev.game))
        assertEquals(1, report.conflicts.size)
        assertEquals("B from the other device", dev.remoteText())
        dev.dav.assertSafe()
    }

    @Test fun theUncheckedMarkSurvivesARestart() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        dev.dav.networkDown = true
        dev.sync.backgroundCheck(dev.game) // "wait" OFF: the async check fails
        dev.dav.networkDown = false
        dev.local("C", t0 + 20_000)
        // a new engine over the same marks file (app restarted)
        val again = CloudSync(
            dev.dav, dev.index, dev.locator, dev.backups, dev.restore, dev.replacedFallback,
            deviceName = { "Pocket A" }, isPlaying = { false }, clock = dev.clock, marks = CloudMarks(dev.marksFile),
        )
        val outcome = again.syncGame(dev.game)
        assertEquals(1, (outcome as SyncOutcome.Done).report.conflicts.size)
        assertEquals(ConflictReason.UNCHECKED, outcome.report.conflicts.single().reason)
        assertEquals("B", dev.remoteText())
        dev.dav.assertSafe()
    }

    @Test fun waitOnPullsANewerCloudSaveBeforeLaunchWithinTheLaunchBudget() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        val check = dev.sync.launchCheck(dev.game, waitForCloud = true)
        assertEquals(LaunchCheck.Pulled(listOf(dev.game.primaryKey)), check)
        assertEquals("B", dev.localText())
        assertEquals(listOf("B"), dev.markers)
        assertTrue(dev.dav.requests.toString(), dev.dav.requests.all { it.endsWith("[launch]") })
        assertTrue(dev.dav.timeoutsSeen.toString(), dev.dav.timeoutsSeen.all { it.totalMillis in 1..2_000L })
        dev.dav.assertSafe()
    }

    @Test fun waitOnWithAnUpToDateSaveJustLaunches() {
        val dev = Device()
        dev.establish("A")
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = true))
        assertEquals(1, dev.dav.requests.size)
        assertTrue(dev.dav.requests[0].startsWith("STAT slot-saves/mGBA/Game.srm"))
    }

    @Test fun waitOnNeverUploadsBeforeLaunch() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 10_000)
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = true))
        assertTrue(dev.dav.methods().none { it == "PUT" || it == "COPY" })
        assertEquals("A", dev.remoteText())
    }

    @Test fun waitOffChecksInTheBackgroundAndOffersOnTheNextLaunch() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        // this launch: no network on the launch path at all
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = false))
        assertTrue(dev.dav.requests.isEmpty())
        dev.sync.backgroundCheck(dev.game) // while the game runs: writes nothing local
        assertEquals("A", dev.localText())
        // next launch: offered (local unchanged), still without network
        dev.dav.clearLog()
        val offer = dev.sync.launchCheck(dev.game, waitForCloud = false)
        assertTrue(offer is LaunchCheck.Offer)
        assertEquals(CloudSource.NAME, (offer as LaunchCheck.Offer).candidate.source)
        assertTrue(dev.dav.requests.isEmpty())
        val accepted = dev.sync.acceptOffer(dev.game)
        assertEquals(listOf(dev.game.primaryKey), (accepted as SyncOutcome.Done).report.pulled)
        assertEquals("B", dev.localText())
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = false))
        dev.dav.assertSafe()
    }

    @Test fun waitOffOffersNothingWhenThisDevicesSaveChangedMeanwhile() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        dev.sync.backgroundCheck(dev.game)
        dev.local("C", t0 + 20_000) // saved during that session
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = false))
        // and the later sync asks (the session started from an older save than the cloud's)
        val report = dev.done(dev.sync.syncGame(dev.game))
        assertEquals(1, report.conflicts.size)
        assertEquals("B", dev.remoteText())
        dev.dav.assertSafe()
    }

    @Test fun declinedOfferIsForgotten() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        dev.sync.backgroundCheck(dev.game)
        assertTrue(dev.sync.launchCheck(dev.game, waitForCloud = false) is LaunchCheck.Offer)
        dev.sync.declineOffer(dev.game)
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = false))
        assertEquals("A", dev.localText())
    }

    // ---------------------------------------------------------------------------------------
    // First sync plan
    // ---------------------------------------------------------------------------------------

    @Test fun firstSyncBuildsAPlanAndChangesNothingUntilConfirmed() {
        val dev = Device()
        val onlyRemote = dev.game
        val onlyLocal = dev.addGame("Local.gba", "mGBA")
        val same = dev.addGame("Same.sfc", "Snes9x")
        val clash = dev.addGame("Clash.sfc", "Snes9x")
        dev.remote("R", g = onlyRemote)
        dev.local("L", g = onlyLocal)
        dev.local("S", g = same)
        dev.remote("S", g = same)
        dev.local("mine", g = clash)
        dev.remote("theirs", g = clash)
        dev.dav.seed("slot-saves/mGBA/Not In Library.srm", "x".toByteArray())
        dev.dav.seed("slot-saves/Genesis Plus GX/Sonic.srm", "y".toByteArray())

        val outcome = dev.syncAll()
        assertTrue(outcome.toString(), outcome is SyncOutcome.NeedsFirstSyncConfirmation)
        val plan = (outcome as SyncOutcome.NeedsFirstSyncConfirmation).plan
        assertEquals(listOf(PlannedFile(onlyRemote, onlyRemote.primaryKey)), plan.restore)
        assertEquals(listOf(PlannedFile(onlyLocal, onlyLocal.primaryKey)), plan.upload)
        assertEquals(listOf(PlannedFile(same, same.primaryKey)), plan.same)
        assertEquals(listOf(clash.primaryKey), plan.conflicts.map { it.key })
        assertEquals(setOf("mGBA/Not In Library.srm", "Genesis Plus GX/Sonic.srm"), plan.remoteWithoutGame.toSet())
        assertEquals(3, plan.matchedGames)
        assertTrue(plan.message(), plan.message().startsWith("3 saves on the server match games in your library."))
        // nothing was written anywhere (except the precondition probe in _devices/)
        assertTrue(dev.dav.requests.toString(), dev.dav.requests.none {
            it.startsWith("COPY") || (it.startsWith("PUT") && !it.startsWith("PUT slot-saves/_devices/.probe")) ||
                (it.startsWith("MKCOL") && it != "MKCOL slot-saves" && it != "MKCOL slot-saves/_devices")
        })
        assertEquals(PreconditionProbe.HONOURED, dev.sync.preconditionProbe())
        assertNull(dev.localText(onlyRemote))
        assertTrue(dev.sync.isFirstSync())

        val report = dev.done(dev.syncAll(confirmed = true))
        assertEquals("R", dev.localText(onlyRemote))
        assertEquals("L", dev.remoteText(onlyLocal))
        assertEquals(listOf(same.primaryKey), report.recorded)
        assertEquals(listOf(clash.primaryKey), report.conflicts.map { it.key })
        assertEquals("mine", dev.localText(clash))
        assertEquals("theirs", dev.remoteText(clash))
        assertEquals(1, report.remoteWithoutGame)
        assertEquals("x", dev.dav.text("slot-saves/mGBA/Not In Library.srm"))
        assertEquals("y", dev.dav.text("slot-saves/Genesis Plus GX/Sonic.srm"))
        assertFalse(dev.sync.isFirstSync())
        dev.dav.assertSafe()
    }

    @Test fun exitPushWaitsForTheFirstSync() {
        val dev = Device()
        dev.local("A")
        dev.remote("R", g = dev.addGame("Other.gba", "mGBA"))
        assertEquals(SyncOutcome.NotStarted, dev.sync.syncGame(dev.game))
        assertTrue(dev.dav.requests.isEmpty())
    }

    // ---------------------------------------------------------------------------------------
    // Limits and safety
    // ---------------------------------------------------------------------------------------

    @Test fun savesOver2MiBAreNeverTransferredAndEmptyFilesAreIgnored() {
        val dev = Device()
        val big = dev.addGame("Big.gba", "mGBA")
        val bigRemote = dev.addGame("BigRemote.gba", "mGBA")
        val empty = dev.addGame("Empty.gba", "mGBA")
        val emptyRemote = dev.addGame("EmptyRemote.gba", "mGBA")
        dev.folder.put(dev.localPath(big), ByteArray(SaveKinds.MAX_SAVE + 1))
        dev.dav.seed(dev.remotePath(bigRemote), ByteArray(SaveKinds.MAX_SAVE + 1))
        dev.folder.put(dev.localPath(empty), ByteArray(0))
        dev.dav.seed(dev.remotePath(emptyRemote), ByteArray(0))
        val report = dev.done(dev.syncAll(confirmed = true))
        assertFalse(dev.dav.exists(dev.remotePath(big)))
        assertNull(dev.folder.bytes(dev.localPath(bigRemote)))
        assertFalse(dev.dav.exists(dev.remotePath(empty)))
        assertNull(dev.folder.bytes(dev.localPath(emptyRemote)))
        assertEquals(2, report.skipped.count { it.contains("larger than 2 MiB") })
        assertTrue(report.pushed.isEmpty() && report.pulled.isEmpty())
        dev.dav.assertSafe()
    }

    @Test fun anEmptyCloudFileIsReplacedByTheLocalSave() {
        val dev = Device()
        dev.local("A")
        dev.dav.seed(dev.remotePath(), ByteArray(0))
        dev.done(dev.syncAll(confirmed = true))
        assertEquals("A", dev.remoteText())
        dev.dav.assertSafe()
    }

    @Test fun nothingHappensWhileAGameRuns() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 10_000)
        dev.playing = true
        assertEquals(SyncOutcome.GameRunning, dev.syncAll())
        assertEquals(SyncOutcome.GameRunning, dev.sync.syncGame(dev.game))
        assertTrue(dev.dav.requests.isEmpty())
        assertEquals("A", dev.remoteText())
    }

    @Test fun aGameThatStartsDuringTheSyncStopsTheDownload() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        dev.dav.fail = { method, _ ->
            if (method == "GET") dev.playing = true
            null
        }
        val report = dev.done(dev.syncAll())
        assertTrue(report.pulled.isEmpty())
        assertTrue(report.errors.toString(), report.errors.any { it.contains("a game is running") })
        assertEquals("A", dev.localText())
        assertTrue(dev.markers.isEmpty())
    }

    @Test fun theRealOutcomesGiveTheRightIcon() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 10_000)
        var t = 10_000L
        val status = CloudStatusMachine { t }

        // no answer at all: the sync and the launch check both end UNREACHABLE
        dev.dav.networkDown = true
        val unreachable = dev.syncAll()
        assertTrue(unreachable is SyncOutcome.Unreachable)
        status.begin(); status.finish(unreachable, 0); t += 2_000
        assertEquals(CloudIndicator.UNREACHABLE, status.indicator(true))
        val down = dev.sync.launchCheck(dev.game, waitForCloud = true) as LaunchCheck.NotChecked
        assertEquals(NotCheckedWhy.UNREACHABLE, down.why)
        status.checkFailed(down.why)
        assertEquals(CloudIndicator.UNREACHABLE, status.indicator(true))
        dev.dav.networkDown = false

        // the server answers but refuses the login: ERROR, not UNREACHABLE
        dev.dav.fail = { _, _ -> DavFailure.Unauthorized("refused") }
        val refused = dev.syncAll()
        assertTrue(refused is SyncOutcome.Unreachable)
        status.begin(); status.finish(refused, 0); t += 2_000
        assertEquals(CloudIndicator.ERROR, status.indicator(true))
        dev.dav.fail = { _, _ -> null }

        status.begin(); status.finish(SyncOutcome.Done(SyncReport()), 0); t += 2_000
        assertEquals(CloudIndicator.DONE, status.indicator(true))
    }

    @Test fun aServerThatCannotBeReachedChangesNothing() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 10_000)
        dev.dav.networkDown = true
        assertTrue(dev.syncAll() is SyncOutcome.Unreachable)
        val exit = dev.done(dev.sync.syncGame(dev.game))
        assertTrue(exit.errors.isNotEmpty())
        dev.dav.networkDown = false
        assertEquals("A", dev.remoteText())
        assertEquals("B", dev.localText())
        // the base is still A, so the next sync is a plain upload
        assertEquals(sha256Hex("A".toByteArray()), dev.base())
        assertEquals(listOf(dev.game.primaryKey), dev.done(dev.syncAll()).pushed)
        dev.dav.assertSafe()
    }

    @Test fun theExtraFilesSyncPerFile() {
        val dev = Device()
        val neo = dev.addGame("Neo.ngp", "Beetle NeoPop")
        dev.local("srm", g = neo)
        dev.local("flash 1", g = neo, ext = "flash")
        dev.done(dev.syncAll(confirmed = true))
        assertEquals("flash 1", dev.remoteText(neo, "flash"))
        dev.remote("flash 2", t0 + 10_000, g = neo, ext = "flash")
        val report = dev.done(dev.syncAll())
        assertEquals(listOf(neo.key("flash")), report.pulled)
        assertEquals("flash 2", dev.localText(neo, "flash"))
        assertEquals("srm", dev.localText(neo)) // written back unchanged with it
        dev.dav.assertSafe()
    }

    // ---------------------------------------------------------------------------------------
    // Events, source, flags
    // ---------------------------------------------------------------------------------------

    @Test fun cloudEventsPushOnExitAsynchronouslyAndSwallowErrors() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 10_000)
        val queued = ArrayList<() -> Unit>()
        var enabled = false
        val events = CloudEvents(dev.sync, { enabled }, { queued.add(it) })
        events.gameExited(dev.game)
        assertTrue(queued.isEmpty()) // sync off
        enabled = true
        events.gameExited(dev.game)
        assertEquals("A", dev.remoteText()) // nothing ran on the caller's thread
        queued.single()()
        assertEquals("B", dev.remoteText())
        // an executor that refuses, and a sync that throws, never reach the caller
        CloudEvents(dev.sync, { true }, { throw IllegalStateException("shut down") }).gameExited(dev.game)
        CloudEvents(dev.sync, { throw IllegalStateException("prefs") }, { it() }).gameExited(dev.game)
        dev.dav.assertSafe()
    }

    @Test fun aQueuedPushIsCancelledByAModeChangeOrAPauseMadeWhileItWaited() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 10_000)
        val queued = ArrayList<() -> Unit>()
        var automatic = true
        var paused = false
        val events = CloudEvents(dev.sync, { automatic }, { queued.add(it) }, paused = { paused })
        // queued while AUTOMATIC, then the player switched to MANUAL before it ran
        events.gameExited(dev.game)
        automatic = false
        queued.removeAt(0)()
        assertEquals("A", dev.remoteText())
        // queued, then the game was paused
        automatic = true
        events.gameExited(dev.game)
        paused = true
        queued.removeAt(0)()
        assertEquals("A", dev.remoteText())
        // still wanted when it runs: it pushes
        paused = false
        events.gameExited(dev.game)
        queued.removeAt(0)()
        assertEquals("B", dev.remoteText())
        // SYNC NOW (not through CloudEvents) is unaffected by MANUAL
        dev.manual = true
        dev.local("C", t0 + 20_000)
        dev.done(dev.syncAll())
        assertEquals("C", dev.remoteText())
    }

    @Test fun cloudSourceUsesTheLaunchBudget() {
        val dav = FakeWebDav(t0, FakeWebDav.EtagStyle.SHA256)
        dav.seed("slot-saves/mGBA/Game.srm", "B".toByteArray(), t0)
        dav.seed("slot-saves/mGBA/Game.rtc", "clock".toByteArray(), t0)
        var on = false
        val source = CloudSource(dav) { on }
        val key = SaveKey("mGBA", "Game", "rtc")
        assertNull(source.latest(key))
        assertTrue(dav.requests.isEmpty())
        on = true
        val c = source.latest(key)!!
        assertEquals(SaveKey("mGBA", "Game", "srm"), c.key)
        assertEquals(sha256Hex("B".toByteArray()), c.sha256)
        assertEquals(1L, c.size)
        assertEquals(listOf("STAT slot-saves/mGBA/Game.srm [launch]"), dav.requests)
        assertEquals(listOf(DavTimeouts.LAUNCH_CHECK), dav.timeoutsSeen)
        val files = source.fetch(c)
        assertEquals("B", String(files.getValue("srm")))
        assertEquals("clock", String(files.getValue("rtc")))
        assertNull(source.latest(SaveKey("mGBA", "Missing", "srm")))
        dav.seed("slot-saves/mGBA/Huge.srm", ByteArray(SaveKinds.MAX_SAVE + 1))
        assertNull(source.latest(SaveKey("mGBA", "Huge", "srm")))
        dav.networkDown = true
        assertTrue(source.check(SaveKey("mGBA", "Game", "srm")) is RemoteCheck.Unreachable)
        assertNull(source.latest(SaveKey("mGBA", "Game", "srm")))
        dav.assertSafe()
    }

    @Test fun cloudFlagsTakeOnePropfindPerCoreFolder() {
        val dev = Device()
        val snes = dev.addGame("Mario.sfc", "Snes9x")
        dev.addGame("Zelda.sfc", "Snes9x")
        dev.remote("R")
        dev.dav.clearLog()
        assertEquals(2, dev.sync.refreshCloudFlags(dev.library()))
        assertEquals(
            listOf("PROPFIND slot-saves/mGBA depth=1", "PROPFIND slot-saves/Snes9x depth=1"),
            dev.dav.requests,
        )
        assertTrue(dev.sync.hasCloudSave(dev.game))
        assertFalse(dev.sync.hasCloudSave(snes))
    }

    // ---------------------------------------------------------------------------------------
    // Review fixes: M1 (versions before every PUT, re-stat, precondition probe)
    // ---------------------------------------------------------------------------------------

    @Test fun aFileThatAppearedAfterTheListingIsNotOverwrittenEvenByAServerThatIgnoresPreconditions() {
        val dev = Device()
        dev.dav.honourPreconditions = false
        dev.local("mine", t0 + 50_000)
        // after the listing, before the upload: someone else creates the file (seen by the re-stat)
        dev.dav.fail = { method, path ->
            if (method == "STAT" && path == dev.remotePath() && !dev.dav.exists(dev.remotePath())) dev.remote("theirs", t0 + 10_000)
            null
        }
        val report = dev.done(dev.syncAll(confirmed = true))
        assertTrue(report.pushed.isEmpty())
        assertEquals("theirs", dev.remoteText())
        assertEquals(1, report.conflicts.size) // looked again once: different content, never synced: asks
        assertTrue(dev.dav.requests.none { it.startsWith("PUT slot-saves/mGBA/") })
        dev.dav.assertSafe()
    }

    @Test fun aNewFileIsCopiedToVersionsFirstSoALateArrivalSurvivesAServerThatIgnoresIfNoneMatch() {
        val dev = Device()
        dev.dav.honourPreconditions = false
        dev.local("mine", t0 + 50_000)
        var seeded = false
        // appears between the re-stat and the PUT: only the COPY-first rule can keep it
        dev.dav.fail = { method, path ->
            if (method == "COPY" && path == dev.remotePath() && !seeded) {
                seeded = true
                dev.remote("late", t0 + 10_000)
            }
            null
        }
        val report = dev.done(dev.syncAll(confirmed = true))
        assertEquals(listOf(dev.game.primaryKey), report.pushed)
        assertEquals("mine", dev.remoteText())
        assertEquals(listOf("late"), dev.versions())
        dev.dav.assertSafe() // no PUT replaced a save without a copy in _versions
    }

    @Test fun aNewFileAlwaysTriesTheVersionsCopyBeforeTheCreateOnlyPut() {
        val dev = Device()
        dev.local("A", t0)
        dev.done(dev.syncAll(confirmed = true))
        val log = dev.dav.requests
        val copy = log.indexOfFirst { it.startsWith("COPY slot-saves/mGBA/Game.srm") }
        val put = log.indexOfFirst { it.startsWith("PUT slot-saves/mGBA/Game.srm create-only") }
        assertTrue(log.toString(), copy in 0 until put)
        assertTrue(dev.versions().isEmpty()) // nothing was there to keep
    }

    @Test fun theFirstSyncProbesPreconditionsAndWarnsInThePlanWhenIgnored() {
        val ok = Device()
        ok.local("A")
        val plan = (ok.syncAll() as SyncOutcome.NeedsFirstSyncConfirmation).plan
        assertFalse(plan.preconditionsIgnored)
        assertFalse(plan.message().contains("Warning"))
        // two create-only PUTs (the first one again after making the folder, as the server had none)
        assertTrue(ok.dav.requests.count { it.startsWith("PUT slot-saves/_devices/.probe create-only") } >= 2)

        val bad = Device()
        bad.dav.honourPreconditions = false
        bad.local("A")
        val badPlan = (bad.syncAll() as SyncOutcome.NeedsFirstSyncConfirmation).plan
        assertTrue(badPlan.preconditionsIgnored)
        assertTrue(badPlan.message(), badPlan.message().contains("Warning: this server ignores conditional uploads"))
        assertTrue(bad.sync.preconditionsIgnored())
    }

    @Test fun aServerThatIgnoresPreconditionsOnlyGetsNewFilesAndNeverReplacements() {
        val dev = Device()
        dev.dav.honourPreconditions = false
        dev.establish("A") // new file: fine
        dev.local("B", t0 + 10_000)
        val report = dev.done(dev.syncAll())
        assertTrue(report.pushed.isEmpty())
        assertTrue(report.errors.single(), report.errors.single().contains("ignores conditional uploads"))
        assertEquals("A", dev.remoteText())
        assertEquals(sha256Hex("A".toByteArray()), dev.base())
        assertTrue(dev.dav.requests.none { it.startsWith("PUT slot-saves/mGBA/Game.srm if-match") })
        dev.dav.assertSafe()
    }

    @Test fun theProbeResultIsReportedAndAKnownIgnoredResultSkipsTheProbe() {
        val dev = Device()
        val seen = ArrayList<PreconditionProbe>()
        val engine = CloudSync(
            dev.dav, dev.index, dev.locator, dev.backups, dev.restore, dev.replacedFallback,
            deviceName = { "Pocket A" }, isPlaying = { false }, clock = dev.clock,
            initialProbe = PreconditionProbe.IGNORED, onProbe = { seen.add(it) },
        )
        assertTrue(engine.preconditionsIgnored())
        dev.local("A")
        engine.syncAll(dev.library(), confirmedFirstSync = true)
        assertTrue(dev.dav.requests.none { it.contains(".probe") })
        assertTrue(seen.isEmpty())
        val fresh = CloudSync(
            dev.dav, dev.index, dev.locator, dev.backups, dev.restore, dev.replacedFallback,
            deviceName = { "Pocket A" }, isPlaying = { false }, clock = dev.clock, onProbe = { seen.add(it) },
        )
        dev.index.clearCloudBases()
        fresh.syncAll(dev.library(), confirmedFirstSync = true)
        assertEquals(listOf(PreconditionProbe.HONOURED), seen)
    }

    // ---------------------------------------------------------------------------------------
    // M2: one 2 s deadline for the whole launch check
    // ---------------------------------------------------------------------------------------

    @Test fun launchCheckSharesOneBudgetAndReusesTheFirstStat() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        dev.dav.fail = { method, _ ->
            if (method == "STAT") dev.nano += 1_900_000_000L // the first request used 1.9 s of the 2 s
            null
        }
        assertEquals(LaunchCheck.Pulled(listOf(dev.game.primaryKey)), dev.sync.launchCheck(dev.game, waitForCloud = true))
        assertEquals(1, dev.dav.requests.count { it.startsWith("STAT slot-saves/mGBA/Game.srm") })
        // (3.0.20: CloudSync.source is built on use with the current budget, so no client is made up front)
        val seen = dev.dav.timeoutsSeen
        assertEquals(DavTimeouts(2_000, 2_000, 2_000), seen.first())
        assertTrue(seen.toString(), seen.drop(1).isNotEmpty() && seen.drop(1).all { it.totalMillis in 1..100L && it.connectMillis <= 100 })
    }

    @Test fun launchCheckSendsNothingOnceTheBudgetIsSpent() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        dev.dav.fail = { method, _ ->
            if (method == "STAT") dev.nano += 2_500_000_000L // slow first answer: past the deadline
            null
        }
        assertTrue(dev.sync.launchCheck(dev.game, waitForCloud = true) is LaunchCheck.NotChecked)
        assertEquals(listOf("STAT slot-saves/mGBA/Game.srm [launch]"), dev.dav.requests)
        assertEquals("A", dev.localText())
        assertTrue(dev.sync.isFirstSync().not())
        // the unchecked mark is set: a new local save is asked about, not overwritten
        dev.dav.fail = { _, _ -> null }
        dev.local("C", t0 + 20_000)
        val outcome = dev.sync.syncGame(dev.game) as SyncOutcome.Done
        assertEquals(1, outcome.report.conflicts.size)
    }

    // ---------------------------------------------------------------------------------------
    // M5: a retired engine writes nothing more
    // ---------------------------------------------------------------------------------------

    @Test fun aRetiredEngineDoesNothing() {
        val dev = Device()
        dev.establish("A")
        dev.sync.retire()
        dev.local("B", t0 + 10_000)
        assertEquals(SyncOutcome.NotStarted, dev.syncAll())
        assertEquals(SyncOutcome.NotStarted, dev.sync.syncGame(dev.game))
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = true))
        assertTrue(dev.sync.resolve(
            CloudConflict(dev.game, dev.game.primaryKey, "x", 1, 1, null, null, 1, 1), Resolution.KeepCloud,
        ) is ResolveResult.Failed)
        assertTrue(dev.dav.requests.isEmpty())
    }

    @Test fun retiringInTheMiddleOfAnUploadRecordsNoBaseAndStopsTheNextFile() {
        val dev = Device()
        val neo = dev.addGame("Neo.ngp", "Beetle NeoPop")
        dev.local("srm 1", g = neo)
        dev.local("flash 1", g = neo, ext = "flash")
        dev.done(dev.syncAll(confirmed = true))
        // both changed locally; the account is switched while the first upload is in flight
        dev.local("srm 2", t0 + 10_000, g = neo)
        dev.local("flash 2", t0 + 10_000, g = neo, ext = "flash")
        dev.dav.beforePut = { path -> if (path.endsWith(".srm")) dev.sync.retire() }
        val report = dev.done(dev.syncAll())
        assertEquals("srm 2", dev.remoteText(neo)) // the PUT already under way finished
        // the in-flight PUT finished on the server, but no base was recorded after retire()
        assertEquals(sha256Hex("srm 1".toByteArray()), dev.index.get(neo.key("srm"))?.cloudBaseSha)
        assertEquals("flash 1", dev.remoteText(neo, "flash")) // the next file never went up
        assertTrue(report.skipped.single().contains("account changed"))
        dev.dav.assertSafe()
    }

    @Test fun retiredEnginesSetNoMarks() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        dev.sync.retire()
        dev.dav.networkDown = true
        dev.sync.backgroundCheck(dev.game)
        assertFalse(dev.sync.launchCheck(dev.game, true) != LaunchCheck.Proceed)
        val marks = CloudMarks(dev.marksFile)
        assertFalse(marks.isStale("mGBA", "Game"))
    }

    @Test fun clearAllForgetsMarksAndOffersAndPersists() {
        val f = File(tmp.newFolder(), "m.tsv")
        val m = CloudMarks(f)
        m.markStale("mGBA", "Game")
        m.setOffer("mGBA", "Game", CloudMarks.Offer("\"e\"", 5, 6))
        m.clearAll()
        assertFalse(m.isStale("mGBA", "Game"))
        assertNull(m.offer("mGBA", "Game"))
        val again = CloudMarks(f)
        assertFalse(again.isStale("mGBA", "Game"))
        assertNull(again.offer("mGBA", "Game"))
    }

    @Test fun conflictReasonIsChangedBothForATie() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 5_000)
        dev.remote("C", t0 + 5_000)
        val report = dev.done(dev.syncAll())
        assertEquals(ConflictReason.CHANGED_BOTH, report.conflicts.single().reason)
    }

    // ---------------------------------------------------------------------------------------
    // 3.0.18 safeguards (G1-G5)
    // ---------------------------------------------------------------------------------------

    private val big = "S".repeat(4096)

    @Test fun g1PullOfAMuchSmallerCloudCopyAsksWithBothSizes() {
        val dev = Device()
        dev.establish(big)
        dev.remote("x".repeat(100), t0 + 10_000) // only the cloud changed: would be a PULL
        val report = dev.done(dev.syncAll())
        val c = report.conflicts.single()
        assertEquals(ConflictReason.SHRINKS, c.reason)
        assertEquals(4096L, c.localSize)
        assertEquals(100L, c.remoteSize)
        assertEquals(big, dev.localText()) // nothing replaced
        assertTrue(report.pulled.isEmpty())
        assertTrue(dev.backups.list(dev.game).isEmpty())
        val text = fyi.slot.konkr.saves.cloud.android.CloudUiText.conflict(c) { "T" }
        assertTrue(text, text.contains("much smaller") && text.contains("4 KiB") && text.contains("100 B"))
        dev.dav.assertSafe()
    }

    @Test fun g1PushOfAMuchSmallerLocalCopyAsks() {
        val dev = Device()
        dev.establish(big)
        dev.local("tiny", t0 + 10_000) // only this device changed: would be a PUSH
        val report = dev.done(dev.syncAll())
        assertEquals(ConflictReason.SHRINKS, report.conflicts.single().reason)
        assertEquals(big, dev.remoteText())
        assertTrue(dev.dav.requests.none { it.startsWith("PUT slot-saves/mGBA/") || it.startsWith("COPY") })
        dev.dav.assertSafe()
    }

    @Test fun g1AMuchSmallerCopyIsNamedInTheQuestionEitherWay() {
        // 3.0.20: both changed always asks; the shrink is a note (CHANGED_BOTH leads), never a silent replace.
        val dev = Device()
        dev.establish(big)
        dev.local(big + "L", t0 + 10_000)
        dev.remote("r".repeat(200), t0 + 20_000)
        assertEquals(ConflictReason.CHANGED_BOTH, dev.done(dev.syncAll()).conflicts.single().reason)
        assertEquals(big + "L", dev.localText())
        val other = Device()
        other.establish(big)
        other.remote(big + "R", t0 + 10_000)
        other.local("l".repeat(200), t0 + 20_000)
        assertEquals(ConflictReason.CHANGED_BOTH, other.done(other.syncAll()).conflicts.single().reason)
        assertEquals(big + "R", other.remoteText())
        dev.dav.assertSafe()
        other.dav.assertSafe()
    }

    @Test fun g1TheChoiceStillWorksAndAModestShrinkSyncsByItself() {
        val dev = Device()
        dev.establish(big)
        dev.remote("x".repeat(100), t0 + 10_000)
        dev.done(dev.syncAll())
        val c = dev.sync.pendingConflicts().single()
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepCloud))
        assertEquals("x".repeat(100), dev.localText())
        // 3000 of 4096 bytes (73%) is not "much smaller", but since 3.0.20 (C) any size change of the .srm asks
        val dev2 = Device()
        dev2.establish(big)
        dev2.remote("y".repeat(3000), t0 + 10_000)
        val r2 = dev2.done(dev2.syncAll())
        assertEquals(ConflictReason.SIZE_CHANGED, r2.conflicts.single().reason)
        assertEquals(big, dev2.localText())
        // same size: a plain PULL
        dev2.remote("y".repeat(4096), t0 + 20_000)
        val r3 = dev2.done(dev2.syncAll())
        assertTrue(r3.conflicts.isEmpty())
        assertEquals("y".repeat(4096), dev2.localText())
        dev.dav.assertSafe()
        dev2.dav.assertSafe()
    }

    @Test fun g3AnUploadIsReadBackBeforeTheBaseIsRecordedOnOpaqueEtags() {
        val dev = Device()
        dev.establish("A")
        dev.local("B", t0 + 10_000)
        dev.done(dev.syncAll())
        val put = dev.dav.requests.indexOfFirst { it.startsWith("PUT slot-saves/mGBA/Game.srm") }
        val get = dev.dav.requests.indexOfLast { it.startsWith("GET slot-saves/mGBA/Game.srm") }
        assertTrue(dev.dav.requests.toString(), put in 0 until get)
        assertEquals(sha256Hex("B".toByteArray()), dev.base())
        dev.dav.assertSafe()
    }

    @Test fun g3ShaEtagsVerifyWithoutAnotherRequest() {
        val dev = Device(FakeWebDav.EtagStyle.SHA256)
        dev.establish("A")
        dev.local("B", t0 + 10_000)
        dev.done(dev.syncAll())
        assertFalse(dev.dav.methods().contains("GET"))
        assertEquals(sha256Hex("B".toByteArray()), dev.base())
    }

    @Test fun g3AMismatchIsAnErrorRecordsNoBaseAndKeepsTheLoserCopies() {
        for (style in listOf(FakeWebDav.EtagStyle.OPAQUE, FakeWebDav.EtagStyle.SHA256)) {
            val dev = Device(style)
            dev.establish("A")
            dev.dav.mangle = { path, bytes -> if (path == "slot-saves/mGBA/Game.srm") "BROKEN".toByteArray() else bytes }
            dev.local("B", t0 + 10_000)
            val report = dev.done(dev.syncAll())
            assertTrue("$style ${report.errors}", report.errors.single().contains("not recorded as synced"))
            assertTrue(report.pushed.isEmpty())
            assertEquals(sha256Hex("A".toByteArray()), dev.base()) // the old base stays
            assertEquals(listOf("A"), dev.versions()) // the replaced cloud copy is kept
            assertEquals("B", dev.localText())
            dev.dav.assertSafe()
        }
    }

    @Test fun g3AMismatchMarksTheGameSoTheNextSyncAsksInsteadOfPullingTheBadCopy() {
        for (style in listOf(FakeWebDav.EtagStyle.OPAQUE, FakeWebDav.EtagStyle.SHA256)) {
            val dev = Device(style)
            dev.establish("A")
            dev.dav.mangle = { path, bytes -> if (path == "slot-saves/mGBA/Game.srm") "BROKEN".toByteArray() else bytes }
            dev.local("B", t0 + 10_000)
            dev.done(dev.syncAll())
            assertTrue(style.toString(), CloudMarks(dev.marksFile).isStale("mGBA", "Game"))
            dev.dav.mangle = { _, b -> b }
            // The server copy that failed the check is newer than this device's by time: without
            // the mark newest-wins would pull it over "B". With it, the sync asks.
            dev.remote("BROKEN", t0 + 60_000)
            val report = dev.done(dev.syncAll())
            assertEquals(style.toString(), ConflictReason.UNCHECKED, report.conflicts.single().reason)
            assertEquals("B", dev.localText())
            dev.dav.assertSafe()
        }
    }

    @Test fun g4AFarOffClockMakesBothChangedAskAndIsReported() {
        val dev = Device()
        dev.dav.serverDate = t0 + 10 * 60_000L // the server is 10 minutes ahead of this device
        dev.establish("A")
        assertTrue(dev.sync.clockSkewed())
        dev.remote("B", t0 + 10_000)
        dev.local("C", t0 + 20_000) // would be LOCAL_WINS
        val report = dev.done(dev.syncAll())
        assertEquals(ConflictReason.CLOCK_SKEW, report.conflicts.single().reason)
        assertEquals(600_000L, report.clockSkewMs)
        assertTrue(report.summary(), report.summary().contains("device clock off by 10 min"))
        assertEquals("B", dev.remoteText())
        assertEquals("C", dev.localText())
        // one-sided changes still sync
        val one = Device()
        one.dav.serverDate = t0 - 3_600_000L
        one.establish("A")
        one.local("B", t0 + 10_000)
        assertEquals(listOf(one.game.primaryKey), one.done(one.syncAll()).pushed)
        dev.dav.assertSafe()
    }

    @Test fun g4AKeptSkewRefusesNewestWinsBeforeAnyCheckAndACleanCheckLiftsIt() {
        // The engine is seeded with the skew the glue kept (CloudPrefs.clockSkewMs).
        val dev = Device(initialSkew = 600_000L)
        assertTrue(dev.sync.clockSkewed()) // before any request: the launch checks refuse newest-wins
        assertTrue(dev.dav.requests.isEmpty())
        // A check that cannot reach the server keeps what was known.
        dev.dav.networkDown = true
        dev.sync.checkClock()
        assertTrue(dev.sync.clockSkewed())
        assertTrue(dev.clockChecks.isEmpty())
        dev.dav.networkDown = false
        // A clean check clears it and is handed to the glue to keep.
        dev.dav.serverDate = t0
        dev.establish("A")
        assertFalse(dev.sync.clockSkewed())
        assertEquals(0L, dev.clockChecks.last())
        dev.remote("B", t0 + 10_000)
        dev.local("C", t0 + 20_000)
        // 3.0.20 (D): no newest-wins any more, but the reason is no longer the clock
        assertEquals(ConflictReason.CHANGED_BOTH, dev.done(dev.syncAll()).conflicts.single().reason)
        assertEquals("B", dev.remoteText())
    }

    @Test fun g4ClocksWithinTwoMinutesOrNoDateKeepNewestWins() {
        for (date in listOf(t0 + 90_000L, 0L)) {
            val dev = Device()
            dev.dav.serverDate = date
            dev.establish("A")
            assertFalse(dev.sync.clockSkewed())
            dev.remote("B", t0 + 10_000)
            dev.local("C", t0 + 20_000)
            val report = dev.done(dev.syncAll())
            assertEquals(ConflictReason.CHANGED_BOTH, report.conflicts.single().reason) // asks, not CLOCK_SKEW
            assertEquals("B", dev.remoteText())
        }
    }

    @Test fun g4TheSyncStartsWithOneOptionsRequest() {
        val dev = Device()
        dev.establish("A")
        dev.done(dev.syncAll())
        assertEquals("OPTIONS", dev.dav.methods().first())
    }

    @Test fun g5APausedGameIsSkippedEverywhereAndNothingIsLost() {
        val dev = Device()
        dev.establish("A")
        dev.pausedSet.add("mGBA/Game")
        dev.local("B", t0 + 10_000)
        dev.remote("C", t0 + 20_000)
        val report = dev.done(dev.syncAll())
        assertEquals(listOf("Game"), report.paused)
        assertTrue(report.summary().contains("1 paused"))
        assertEquals("B", dev.localText())
        assertEquals("C", dev.remoteText())
        assertTrue(dev.dav.requests.none { it.startsWith("PUT slot-saves/mGBA/") || it.startsWith("COPY") })
        dev.dav.clearLog()
        val exit = dev.done(dev.sync.syncGame(dev.game))
        assertEquals(listOf("Game"), exit.paused)
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = true))
        dev.sync.backgroundCheck(dev.game)
        assertTrue(dev.dav.requests.toString(), dev.dav.requests.isEmpty())
        assertTrue(dev.sync.pendingConflicts().isEmpty())
        // resumed: compared as usual (both changed: asked, nothing replaced)
        dev.pausedSet.clear()
        assertEquals(1, dev.done(dev.syncAll()).conflicts.size)
        assertEquals("B", dev.localText())
        assertEquals("C", dev.remoteText())
        dev.dav.assertSafe()
    }

    @Test fun g5TheFirstSyncPlanLeavesPausedGamesOut() {
        val dev = Device()
        dev.local("A")
        dev.pausedSet.add("mGBA/Game")
        val outcome = dev.syncAll()
        // nothing else to do: the plan is empty, so it runs and only reports the pause
        val report = dev.done(outcome)
        assertEquals(listOf("Game"), report.paused)
        assertNull(dev.remoteText())
        val other = dev.addGame("Other.gba", "mGBA")
        dev.local("O", g = other)
        val plan = (dev.syncAll() as SyncOutcome.NeedsFirstSyncConfirmation).plan
        assertEquals(listOf("Game"), plan.paused)
        assertEquals(1, plan.upload.size)
        assertTrue(plan.message().contains("1 game(s) with cloud sync paused"))
    }

    @Test fun g2RestorePreviousPutsBackTheSaveFromBeforeTheDownload() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        val report = dev.done(dev.syncAll())
        assertEquals("B", dev.localText())
        assertEquals(listOf(dev.game), report.replaced)
        val previous = PreviousSave.find(dev.game, dev.backups, dev.locator)
        assertNotNull(previous)
        assertEquals(BackupReason.CLOUD, previous!!.reason)
        val source = fyi.slot.konkr.saves.BackupSource(dev.backups)
        val result = PreviousSave.restore(dev.game, previous, dev.backups, dev.locator, dev.restore, source)
        assertTrue(result.toString(), result is PreviousSave.Result.Done)
        assertEquals("A", dev.localText())
        // the save it had (B) was backed up first; nothing was deleted
        val all = dev.backups.list(dev.game)
        assertTrue(all.any { b -> String(dev.backups.read(b.id)!!.getValue("srm")) == "B" })
        assertTrue(all.any { b -> String(dev.backups.read(b.id)!!.getValue("srm")) == "A" })
        // now A is current again: the A backup is not "previous" any more
        assertNull(PreviousSave.find(dev.game, dev.backups, dev.locator))
        // a PULL_NEW (nothing here before) is not "replaced"
        val fresh = Device()
        fresh.establish("A")
        val g = fresh.addGame("New.gba", "mGBA")
        fresh.remote("N", g = g)
        assertTrue(fresh.done(fresh.syncAll()).replaced.isEmpty())
    }

    @Test fun g2RestorePreviousRefusesWhenTheBackupsChangedMeanwhile() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", t0 + 10_000)
        dev.done(dev.syncAll())
        val first = PreviousSave.find(dev.game, dev.backups, dev.locator)!!
        dev.now += 60_000
        dev.remote("C", t0 + 20_000)
        dev.done(dev.syncAll()) // another download: a newer "cloud" backup (of B)
        val r = PreviousSave.restore(dev.game, first, dev.backups, dev.locator, dev.restore,
            fyi.slot.konkr.saves.BackupSource(dev.backups))
        assertTrue(r.toString(), r is PreviousSave.Result.Failed)
        assertEquals("C", dev.localText())
    }

    @Test fun g1TheLaunchCheckDoesNotPullAMuchSmallerCloudSaveAndSaysItAsks() {
        val dev = Device()
        dev.establish(big)
        dev.remote("x", t0 + 10_000)
        val check = dev.sync.launchCheck(dev.game, waitForCloud = true)
        assertTrue(check.toString(), check is LaunchCheck.Asks)
        assertEquals(ConflictReason.SHRINKS, (check as LaunchCheck.Asks).conflicts.single().reason)
        assertEquals(big, dev.localText())
        assertEquals(1, dev.sync.pendingConflicts().size)
        dev.dav.assertSafe()
    }

    // ---------------------------------------------------------------------------------------
    // Sync timeout and CANCEL SYNC (3.0.19): one token, clean stop between games, resume next run
    // ---------------------------------------------------------------------------------------

    private fun fourGames(d: Device): List<LibraryGame> {
        val gs = listOf(d.game) + (2..4).map { d.addGame("Game$it.gba", "mGBA") }
        for (g in gs) d.local("save-${g.saveStem}", t0, g)
        return gs
    }

    @Test fun timeoutStopsBetweenGamesReportsWhatIsLeftAndTheNextRunResumes() {
        val d = Device()
        val gs = fourGames(d)
        var fakeNs = 0L
        val control = RunControl { fakeNs }
        d.dav.fail = { _, _ -> fakeNs += 2_000_000_000L; null } // every request takes 2 s
        val first = control.run(40_000) { d.done(d.syncAll(confirmed = true)) }
        assertEquals(CancelToken.Reason.TIMED_OUT, first.stopped)
        assertTrue("some games left: ${first.left} pushed=${first.pushed.size}", first.left in 1..3)
        assertTrue(first.pushed.isNotEmpty())
        assertEquals(40_000L, first.timeoutMs)
        // finished games have a base and a remote copy; unfinished ones have neither (no base for a half-done file)
        val done = gs.filter { d.remoteText(it) != null }
        val notDone = gs - done.toSet()
        assertTrue(done.isNotEmpty() && notDone.isNotEmpty())
        for (g in done) assertEquals(sha256Hex("save-${g.saveStem}".toByteArray()), d.base(g.primaryKey))
        for (g in notDone) { assertNull(d.base(g.primaryKey)); assertNull(d.remoteText(g)) }
        assertEquals(first.left, notDone.size)
        assertTrue(first.errors.isEmpty())
        assertTrue(SyncTimeouts.stoppedText(first.stopped!!, first.timeoutMs, first.pushed.size, first.left).startsWith("Timed out after"))
        // the next run (no cap here) carries on with what is left
        d.dav.fail = { _, _ -> null }
        val second = control.run(0) { d.done(d.syncAll(confirmed = true)) }
        assertNull(second.stopped)
        for (g in gs) assertEquals("save-${g.saveStem}", d.remoteText(g))
    }

    @Test fun noneDisablesTheTimeout() {
        val d = Device()
        val gs = fourGames(d)
        var fakeNs = 0L
        val control = RunControl { fakeNs }
        d.dav.fail = { _, _ -> fakeNs += 3_600_000_000_000L; null } // an hour per request
        val report = control.run(0) { d.done(d.syncAll(confirmed = true)) }
        assertNull(report.stopped)
        for (g in gs) assertNotNull(d.remoteText(g))
    }

    @Test fun cancelMidRunLeavesNoPartialFileAndNoBaseAndResumes() {
        val d = Device()
        // the server has four saves, this device none: the run downloads them
        val gs = listOf(d.game) + (2..4).map { d.addGame("Game$it.gba", "mGBA") }
        for (g in gs) d.remote("cloud-${g.saveStem}", t0, g)
        val control = RunControl()
        var gets = 0
        d.dav.fail = { method, _ -> if (method == "GET" && ++gets == 2) control.cancelAll(); null }
        val first = control.run(0) { d.done(d.syncAll(confirmed = true)) }
        assertEquals(CancelToken.Reason.CANCELLED, first.stopped)
        val got = gs.filter { d.localText(it) != null }
        val missing = gs - got.toSet()
        assertTrue(got.isNotEmpty() && missing.isNotEmpty())
        for (g in got) assertEquals("cloud-${g.saveStem}", d.localText(g)) // whole files only
        for (g in missing) { assertNull(d.base(g.primaryKey)); assertNull(d.localText(g)) }
        assertEquals(missing.size, first.left)
        d.dav.fail = { _, _ -> null }
        val second = control.run(0) { d.done(d.syncAll(confirmed = true)) }
        assertNull(second.stopped)
        for (g in gs) assertEquals("cloud-${g.saveStem}", d.localText(g))
    }

    /** An answer cut off at any request (the Sync Timeout): both copies are still somewhere, and it can be given again. */
    @Test fun anAnswerCutOffHalfWayLosesNoCopyAndCanBeGivenAgain() {
        for (choice in listOf(Resolution.KeepCloud, Resolution.KeepDevice, Resolution.KeepBoth(Side.CLOUD), Resolution.KeepBoth(Side.DEVICE))) {
            var cutAt = 1
            while (true) {
                val d = Device()
                d.establish("A")
                d.local("mine", t0 + 10_000)
                d.remote("theirs", t0 + 20_000)
                d.done(d.syncAll())
                val control = RunControl()
                var n = 0
                d.dav.fail = { _, _ -> if (++n >= cutAt) { control.cancelAll(); DavFailure.Network("Socket closed") } else null }
                val r = control.run(0) { d.sync.resolve(d.sync.pendingConflicts().single(), choice) }
                d.dav.fail = { _, _ -> null }
                val at = "$choice cut at request $cutAt: $r"
                if (n < cutAt) { assertEquals(at, ResolveResult.Done, r); break }
                if (r != ResolveResult.Done) {
                    assertTrue(at, r is ResolveResult.Failed) // never "it changed meanwhile"
                    assertEquals(at, "mine", d.localText())
                    // Cut between the upload and its check, the cloud holds the new copy and keeps the old one.
                    val uploaded = d.remoteText() == "mine"
                    assertTrue(at, d.remoteText() == "theirs" || uploaded && "theirs" in d.versions())
                    assertEquals(at, 1, d.sync.pendingConflicts().size)
                    val again = d.sync.resolve(d.sync.pendingConflicts().single(), choice)
                    assertEquals(at, if (uploaded) ResolveResult.Stale else ResolveResult.Done, again)
                    d.done(d.syncAll())
                    assertTrue(at, d.sync.pendingConflicts().isEmpty())
                }
                val want = if (choice == Resolution.KeepCloud || choice == Resolution.KeepBoth(Side.CLOUD)) "theirs" else "mine"
                assertEquals(at, want, d.localText())
                assertEquals(at, want, d.remoteText())
                d.dav.assertSafe()
                cutAt++
            }
            assertTrue("$choice made no request", cutAt > 1)
        }
    }

    /** The question's page was open while a sync asked again about a newer cloud copy: the old answer must not close that. */
    @Test fun anAnswerToAnOldQuestionLeavesTheNewerOneOpen() {
        val d = Device()
        d.establish("A")
        d.local("mine", t0 + 10_000)
        d.remote("theirs", t0 + 20_000)
        d.done(d.syncAll())
        val old = d.sync.pendingConflicts().single()
        d.remote("newer", t0 + 30_000)
        d.done(d.syncAll())
        val newer = d.sync.pendingConflicts().single()
        assertEquals(ResolveResult.Stale, d.sync.resolve(old, Resolution.KeepDevice))
        assertEquals(listOf(newer), d.sync.pendingConflicts())
        assertEquals("newer", d.remoteText())
        assertEquals("mine", d.localText())
        assertEquals(ResolveResult.Done, d.sync.resolve(newer, Resolution.KeepCloud))
        assertTrue(d.sync.pendingConflicts().isEmpty())
        // One nobody asked again about is closed as before; the next sync asks.
        d.local("mine2", t0 + 40_000)
        d.remote("theirs2", t0 + 50_000)
        d.done(d.syncAll())
        val last = d.sync.pendingConflicts().single()
        d.remote("theirs3", t0 + 60_000)
        assertEquals(ResolveResult.Stale, d.sync.resolve(last, Resolution.KeepDevice))
        assertTrue(d.sync.pendingConflicts().isEmpty())
        d.dav.assertSafe()
    }

    /** slot being killed: no catch of the engine may see it as a failed request. */
    private class Killed : Error()

    private enum class Cut { REQUEST_FAILS, REPLY_LOST, KILLED }

    /**
     * An answer cut at every step, on the server and on this device: the request never arrives, its reply is lost
     * after the server did the work, or slot is killed. Both copies stay somewhere all the time, the question is still
     * open (or, after a restart, asked again) unless both sides already hold the same save, and answering again ends
     * where the player wanted.
     */
    @Test fun anAnswerCutAtAnyStepKeepsBothCopiesAndTheQuestion() {
        val answers = listOf(Resolution.KeepCloud, Resolution.KeepDevice, Resolution.KeepBoth(Side.CLOUD), Resolution.KeepBoth(Side.DEVICE))
        val met = HashSet<String>()
        for (etags in listOf(FakeWebDav.EtagStyle.OPAQUE, FakeWebDav.EtagStyle.SHA256)) for (missing in listOf(false, true))
            for (choice in answers) for (cut in Cut.values()) {
                if (missing && (choice == Resolution.KeepCloud || choice == Resolution.KeepBoth(Side.CLOUD))) continue // no such answer
                val wantsCloud = choice == Resolution.KeepCloud || choice == Resolution.KeepBoth(Side.CLOUD)
                val want = if (wantsCloud) "theirs" else "mine"
                var cutAt = 1
                while (true) {
                    val d = Device(etags)
                    if (missing) {
                        // A fresh start on a device that synced another game: nothing in the cloud for this one.
                        val other = d.addGame("Other.gba", "mGBA")
                        d.local("O", t0, other)
                        d.done(d.syncAll(confirmed = true))
                        d.index.update(d.game.primaryKey) { it.copy(cloudBaseSha = sha256Hex("A".toByteArray()), cloudEtag = "\"gone\"") }
                        d.sync.noteLaunchStart(d.game, false, false)
                        d.local("mine", t0 + 10_000)
                    } else {
                        d.establish("A")
                        d.local("mine", t0 + 10_000)
                        d.remote("theirs", t0 + 20_000)
                    }
                    d.done(d.syncAll())
                    val asked = d.sync.pendingConflicts().single()
                    assertEquals(missing, asked.remoteMissing)
                    val control = RunControl()
                    var n = 0
                    var where = ""
                    fun step(what: String): DavFailure? {
                        if (++n < cutAt) return null
                        if (where.isEmpty()) where = what
                        if (cut == Cut.KILLED) throw Killed()
                        control.cancelAll()
                        return DavFailure.Network("Socket closed")
                    }
                    if (cut != Cut.REPLY_LOST) d.dav.fail = { m, _ -> step("before $m") } else {
                        // Nothing gets through after the lost reply either.
                        d.dav.fail = { _, _ -> if (n >= cutAt) DavFailure.Network("Socket closed") else null }
                    }
                    if (cut != Cut.REQUEST_FAILS) d.dav.lost = { m, _ -> step("after $m") }
                    if (cut == Cut.KILLED) {
                        d.folder.failWrites = { step("before the write of " + it.substringBefore('/')); false }
                        d.backupStore.failWrites = { step("before a backup write"); false }
                        d.onMarker = { step("before the marker") }
                    }
                    val r = try {
                        control.run(0) { d.sync.resolve(asked, choice) }
                    } catch (e: Killed) {
                        null
                    }
                    d.dav.fail = { _, _ -> null }
                    d.dav.lost = { _, _ -> null }
                    d.folder.failWrites = { false }
                    d.backupStore.failWrites = { false }
                    d.onMarker = {}
                    val at = "$etags missing=$missing $choice $cut at $cutAt ($where): $r"
                    fun bothKept(whenIs: String) {
                        val all = listOf(d.localText(), d.remoteText()) + d.versions() + d.replaced() +
                            d.backups.list(d.game).map { b -> d.backups.read(b.id)?.get("srm")?.let { String(it) } }
                        assertTrue("$at, $whenIs: only $all", "mine" in all && (missing || "theirs" in all))
                    }
                    bothKept("cut")
                    val same = d.localText() == d.remoteText()
                    if (where.isEmpty()) {
                        assertEquals(at, ResolveResult.Done, r)
                    } else {
                        met.add(where)
                        if (cut == Cut.KILLED) {
                            assertNull(at, r)
                            d.restart()
                            d.done(d.syncAll())
                        } else {
                            assertTrue(at, r is ResolveResult.Failed || r == ResolveResult.Done && same)
                        }
                        val open = d.sync.pendingConflicts()
                        if (!same) assertEquals(at, 1, open.size)
                        for (q in open) {
                            val again = d.sync.resolve(q, choice)
                            assertTrue("$at, again $again", again == ResolveResult.Done || again == ResolveResult.Stale && same)
                        }
                    }
                    d.done(d.syncAll())
                    assertTrue(at, d.sync.pendingConflicts().isEmpty())
                    assertEquals(at, want, d.localText())
                    assertEquals(at, want, d.remoteText())
                    bothKept("in the end")
                    d.dav.assertSafe()
                    if (where.isEmpty()) break
                    cutAt++
                }
            }
        for (step in listOf("before STAT", "before GET", "before COPY", "after COPY", "before PUT", "after PUT", "before a backup write",
            "before the write of mGBA", "before the write of _replaced", "before the marker")) assertTrue("$step not in $met", step in met)
    }

    @Test fun aStopBetweenTheSrmAndItsRtcInstallsNeitherOfThePair() {
        val d = Device()
        d.remote("cloud-srm", t0)
        d.remote("cloud-rtc", t0, ext = "rtc")
        val control = RunControl()
        var gets = 0
        // the stop lands while the second file of the pair is downloading
        d.dav.fail = { method, _ -> if (method == "GET" && ++gets == 2) { control.cancelAll(); DavFailure.Network("Socket closed") } else null }
        val first = control.run(0) { d.done(d.syncAll(confirmed = true)) }
        assertTrue(first.problems > 0) // the game is not counted as synced
        assertNull(d.localText())          // no .srm without its .rtc
        assertNull(d.localText(ext = "rtc"))
        assertNull(d.base(d.game.primaryKey))
        d.dav.fail = { _, _ -> null }
        val second = control.run(0) { d.done(d.syncAll(confirmed = true)) }
        assertNull(second.stopped)
        assertEquals("cloud-srm", d.localText())
        assertEquals("cloud-rtc", d.localText(ext = "rtc"))
    }

    @Test fun aRequestCutOffByTheStopCountsAsAProblemButIsNotListedAsAnError() {
        val d = Device()
        fourGames(d)
        val control = RunControl()
        var puts = 0
        // the stop arrives while a request fails: the failure must not mark the game synced
        d.dav.fail = { method, _ ->
            if (method == "PUT" && ++puts == 1) { control.cancelAll(); DavFailure.Network("Socket closed") } else null
        }
        val report = control.run(0) { d.done(d.syncAll(confirmed = true)) }
        assertEquals(CancelToken.Reason.CANCELLED, report.stopped)
        assertTrue(report.errors.isEmpty())
        assertNull(d.base(d.game.primaryKey))
    }

    @Test fun noTokenOutsideARunAndCancelAllNeverBlocks() {
        // Outside a run (the launch check, an eject) there is no token: nothing is stopped.
        assertNull(CancelScope.stopped())
        val control = RunControl()
        assertEquals(0, control.cancelAll())
        assertFalse(control.running)
        control.run(0) { assertTrue(control.running); assertEquals(1, control.cancelAll()); assertEquals(CancelToken.Reason.CANCELLED, CancelScope.stopped()) }
        assertFalse(control.running)
        assertNull(CancelScope.stopped())
    }

    // ---------------------------------------------------------------------------------------
    // 3.0.20 stage 1 safety (A-G)
    // ---------------------------------------------------------------------------------------

    /** A save that does not look blank: 256 distinct-ish bytes from [seed]. */
    private fun real(seed: Int, size: Int = 256): String = String(CharArray(size) { 'a' + ((it * 7 + seed) % 26) })

    @Test fun a1NoLocalSaveAtLaunchMarksFreshStartAndTheExitUploadAsks() {
        // Reported scenario 1: the game starts without the synced save; the exit upload must not become "newest".
        val dev = Device()
        dev.establish(real(1))
        dev.folder.remove(dev.localPath())
        assertTrue(dev.sync.noteLaunchStart(dev.game, restoredLocalCopy = false, declinedCloud = false))
        assertTrue(dev.sync.isFresh(dev.game))
        // the launch check (cloud == base) must not clear it
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = true))
        assertTrue(dev.sync.isFresh(dev.game))
        dev.local(real(2), t0 + 50_000) // played a fresh game and saved
        val report = dev.done(dev.sync.syncGame(dev.game))
        assertTrue(report.pushed.isEmpty())
        val c = report.conflicts.single()
        assertEquals(ConflictReason.FRESH_START, c.reason)
        assertEquals(real(1), dev.remoteText())
        // survives a restart (marks file)
        assertTrue(CloudMarks(dev.marksFile).isFresh(dev.game.core, dev.game.saveStem))
        // the player keeps this device's copy: pushed, mark cleared
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepDevice))
        assertEquals(real(2), dev.remoteText())
        assertFalse(dev.sync.isFresh(dev.game))
        assertEquals(listOf(real(1)), dev.versions())
        dev.dav.assertSafe()
    }

    @Test fun a2RestoredMirrorCopyIsFreshOnlyWhenItIsNotTheSyncedSave() {
        val dev = Device()
        dev.establish(real(1))
        dev.local(real(1)) // the mirror held exactly the synced save
        assertFalse(dev.sync.noteLaunchStart(dev.game, restoredLocalCopy = true, declinedCloud = false))
        dev.local(real(3)) // an older mirror copy
        assertTrue(dev.sync.noteLaunchStart(dev.game, restoredLocalCopy = true, declinedCloud = false))
        // a normal launch with a changed local save is not a fresh start
        val other = Device()
        other.establish(real(1))
        other.local(real(4))
        assertFalse(other.sync.noteLaunchStart(other.game, restoredLocalCopy = false, declinedCloud = false))
        // never synced: nothing to protect
        val fresh = Device()
        fresh.local(real(5))
        assertFalse(fresh.sync.noteLaunchStart(fresh.game, restoredLocalCopy = false, declinedCloud = true))
    }

    @Test fun a3DecliningTheCloudRestoreMarksFreshAndStale() {
        val dev = Device()
        dev.establish(real(1))
        dev.folder.remove(dev.localPath())
        assertTrue(dev.sync.noteLaunchStart(dev.game, restoredLocalCopy = false, declinedCloud = true))
        val marks = CloudMarks(dev.marksFile)
        assertTrue(marks.isStale(dev.game.core, dev.game.saveStem))
        assertTrue(marks.isFresh(dev.game.core, dev.game.saveStem))
    }

    @Test fun a4FreshStartIsClearedByAPullOrWhenTheSidesMatch() {
        val dev = Device()
        dev.establish(real(1))
        dev.folder.remove(dev.localPath())
        dev.sync.noteLaunchStart(dev.game, false, false)
        // nothing saved in that session: the cloud copy comes back (PULL_NEW) and the mark goes
        dev.done(dev.sync.syncGame(dev.game))
        assertEquals(real(1), dev.localText())
        assertFalse(dev.sync.isFresh(dev.game))
        // marked again, but this device holds exactly the synced save: cleared without a transfer
        dev.local(real(3))
        dev.sync.noteLaunchStart(dev.game, true, false)
        dev.local(real(1))
        dev.done(dev.sync.syncGame(dev.game))
        assertFalse(dev.sync.isFresh(dev.game))
        assertTrue(dev.sync.pendingConflicts().isEmpty())
    }

    @Test fun a5FreshStartAlsoHoldsAnUploadOfAFileTheCloudLost() {
        val dev = Device()
        dev.establish(real(1))
        dev.folder.remove(dev.localPath())
        dev.sync.noteLaunchStart(dev.game, false, false)
        dev.dav.seed(dev.remotePath(), ByteArray(0)) // emptied on the server
        dev.local(real(2))
        val c = dev.done(dev.sync.syncGame(dev.game)).conflicts.single()
        assertEquals(ConflictReason.FRESH_START, c.reason)
        assertTrue(c.remoteMissing)
        assertTrue(dev.sync.resolve(c, Resolution.KeepCloud) is ResolveResult.Failed)
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepDevice))
        assertEquals(real(2), dev.remoteText())
    }

    @Test fun b1ABlankCopyNeverReplacesARealOneEitherWay() {
        val zeros = String(CharArray(256) { '\u0000' })
        val dev = Device()
        dev.establish(real(1))
        dev.local(zeros, t0 + 10_000)
        val r = dev.done(dev.syncAll())
        assertEquals(ConflictReason.BLANK, r.conflicts.single().reason)
        assertTrue(r.conflicts.single().localBlank)
        assertEquals(real(1), dev.remoteText())
        val pull = Device()
        pull.establish(real(1))
        pull.remote(zeros, t0 + 10_000) // checked after the download
        val r2 = pull.done(pull.syncAll())
        assertEquals(ConflictReason.BLANK, r2.conflicts.single().reason)
        assertEquals(true, r2.conflicts.single().remoteBlank)
        assertEquals(real(1), pull.localText())
        // blank over blank is not news: synced as usual
        val both = Device()
        both.establish(zeros)
        both.local("S".repeat(256), t0 + 10_000)
        assertTrue(both.done(both.syncAll()).conflicts.isEmpty())
        dev.dav.assertSafe()
        pull.dav.assertSafe()
    }

    @Test fun c1AnySizeChangeOfTheMainSaveAsksButNotOfOtherFiles() {
        val dev = Device()
        dev.establish(real(1, 256))
        dev.local(real(2, 512), t0 + 10_000)
        assertEquals(ConflictReason.SIZE_CHANGED, dev.done(dev.syncAll()).conflicts.single().reason)
        assertEquals(real(1, 256), dev.remoteText())
        // the player keeps it anyway: uploaded, and the uploading device is told the cloud copy changed size
        val res = dev.sync.resolve(dev.sync.pendingConflicts().single(), Resolution.KeepDevice)
        assertEquals(ResolveResult.Done, res)
        // an .rtc of another size is not the save: synced by itself
        dev.local(real(1, 20), ext = "rtc")
        dev.done(dev.syncAll())
        dev.local(real(2, 24), ext = "rtc")
        val r = dev.done(dev.syncAll())
        assertTrue(r.conflicts.isEmpty())
        assertEquals(real(2, 24), dev.remoteText(ext = "rtc"))
    }

    @Test fun d1TwoDevicesBothPlayAfterAPassingCheckTheLaterExitAsksConcurrent() {
        // Reported scenario 2: Odin and KPA launch with a passing check; Odin exits and pushes; KPA exits later.
        val odin = Device(name = "Odin")
        odin.establish(real(1))
        val kpa = Device(dav = odin.dav, name = "KPA")
        kpa.local(real(1), t0)
        kpa.done(kpa.syncAll(confirmed = true)) // same content: base recorded
        assertEquals(LaunchCheck.Proceed, odin.sync.launchCheck(odin.game, waitForCloud = true))
        assertEquals(LaunchCheck.Proceed, kpa.sync.launchCheck(kpa.game, waitForCloud = true))
        odin.local(real(2), t0 + 10_000)
        assertEquals(listOf(odin.game.primaryKey), odin.done(odin.sync.syncGame(odin.game)).pushed)
        kpa.local(real(3), t0 + 20_000) // newer by time, but must not overwrite Odin's progress
        val r = kpa.done(kpa.sync.syncGame(kpa.game))
        assertTrue(r.pushed.isEmpty())
        assertEquals(ConflictReason.CONCURRENT, r.conflicts.single().reason)
        assertEquals(real(2), kpa.remoteText())
        odin.dav.assertSafe()
    }

    @Test fun f1ADownloadThatDoesNotMatchItsSha256EtagIsNotApplied() {
        val dev = Device(FakeWebDav.EtagStyle.SHA256)
        dev.establish(real(1))
        dev.remote(real(2), t0 + 10_000)
        dev.dav.corruptGet = { path, b -> if (path.endsWith("Game.srm")) b.copyOf().also { it[0] = 'Z'.code.toByte() } else b }
        val r = dev.done(dev.syncAll())
        assertTrue(r.pulled.isEmpty())
        assertTrue(r.errors.toString(), r.errors.any { it.contains("checksum") })
        assertEquals(real(1), dev.localText())
    }

    @Test fun e1StateHoldWaitsForTheExitPushAndHoldsOnQuestionsMarksAndBlankSaves() {
        val dev = Device()
        dev.establish(real(1))
        assertNull(dev.sync.stateHold(dev.game))
        dev.sync.exitPushQueued(dev.game)
        assertNotNull(dev.sync.stateHold(dev.game, waitMs = 150))
        dev.sync.exitPushFinished(dev.game)
        assertTrue(dev.sync.stateHold(dev.game, waitMs = 150)!!.contains("not been sent")) // ST2: it never ran
        dev.done(dev.sync.syncGame(dev.game))
        assertNull(dev.sync.stateHold(dev.game, waitMs = 150))
        // a question waits
        dev.remote(real(2), t0 + 10_000)
        dev.local(real(3), t0 + 10_000)
        dev.done(dev.syncAll())
        assertTrue(dev.sync.stateHold(dev.game)!!.contains("choice"))
        // fresh start
        val f = Device()
        f.establish(real(1))
        f.folder.remove(f.localPath())
        f.sync.noteLaunchStart(f.game, false, false)
        assertTrue(f.sync.stateHold(f.game)!!.contains("without its synced save"))
        // a blank save
        val b = Device()
        b.establish(real(1))
        b.local("S".repeat(256), t0 + 10_000) // blank-looking and not the synced save
        assertTrue(b.sync.stateHold(b.game)!!.contains("blank"))
    }

    @Test fun e2TheExitEventReleasesItsQueueMarkEvenWhenItDoesNothing() {
        val dev = Device()
        dev.establish(real(1))
        val tasks = ArrayList<() -> Unit>()
        var enabled = true
        val events = CloudEvents(dev.sync, enabled = { enabled }, runAsync = { tasks.add(it) })
        events.gameExited(dev.game)
        assertNotNull(dev.sync.stateHold(dev.game, waitMs = 50))
        enabled = false // switched off while queued: the push is skipped, the queue mark still goes
        tasks.single()()
        assertTrue(dev.sync.stateHold(dev.game, waitMs = 50)!!.contains("not been sent")) // not "has not finished"
    }

    @Test fun g1LaunchCheckSaysWhyItWasNotChecked() {
        val dev = Device()
        dev.establish(real(1))
        dev.dav.networkDown = true
        assertEquals(NotCheckedWhy.UNREACHABLE, (dev.sync.launchCheck(dev.game, waitForCloud = true) as LaunchCheck.NotChecked).why)
    }

    @Test fun g2TheLaunchCheckUsesTheChosenBudget() {
        val dev = Device(budgetMs = 10_000L)
        dev.establish(real(1))
        dev.dav.clearLog()
        dev.sync.launchCheck(dev.game, waitForCloud = true)
        assertEquals(10_000L, dev.dav.timeoutsSeen.last().totalMillis)
        assertEquals(10_000, dev.dav.timeoutsSeen.last().readMillis)
    }

    @Test fun f2AnUnreadableSaveFolderIsAnErrorNotThePrivateCopy() {
        val dev = Device()
        dev.establish(real(1))
        val loc = dev.locator.map[dev.game.uri]!!
        // slot.'s private working copy holds an old save; the folder itself cannot be listed
        File(loc.privateDir, "Game.srm").writeText(real(9))
        val broken = object : fyi.slot.konkr.saves.SaveStore by dev.folder {
            override fun list(dir: String): List<fyi.slot.konkr.saves.SaveStore.Entry> = throw java.io.IOException("cannot list $dir")
        }
        dev.locator.map[dev.game.uri] = SaveLocation(broken, loc.coreDir, loc.privateDir, loc.kind)
        val r = dev.done(dev.syncAll())
        assertTrue(r.pushed.isEmpty())
        assertTrue(r.errors.toString(), r.errors.any { it.contains("cannot list") })
        assertEquals(real(1), dev.remoteText())
    }

    // ---------------------------------------------------------------------------------------
    // 3.0.20 SYNC THIS GAME and CLOUD COPIES
    // ---------------------------------------------------------------------------------------

    @Test fun s1SyncThisGameMayOverrideAPauseForOneRun() {
        val dev = Device()
        dev.establish(real(1))
        dev.pausedSet.add("mGBA/Game")
        dev.local(real(2), t0 + 10_000)
        assertEquals(listOf("Game"), dev.done(dev.sync.syncGame(dev.game)).paused)
        assertEquals(real(1), dev.remoteText())
        assertEquals(listOf(dev.game.primaryKey), dev.done(dev.sync.syncGame(dev.game, ignorePause = true)).pushed)
        assertEquals(real(2), dev.remoteText())
    }

    @Test fun v1VersionNamesAreParsedAndSortedNewestFirst() {
        val key = SaveKey("mGBA", "Game", "srm")
        assertEquals(java.time.Instant.parse("2025-12-17T19:33:20Z").toEpochMilli(), CloudCopies.parseVersionName("20251217-193320-Odin.srm", "srm")!!.first)
        assertEquals("Odin_3", CloudCopies.parseVersionName("20261213-101010-Odin_3.srm", "srm")!!.second)
        assertNull(CloudCopies.parseVersionName("20261213-101010-Odin.rtc", "srm"))
        assertNull(CloudCopies.parseVersionName("notes.txt", "srm"))
        val dir = CloudLayout.versionsDir(key)
        val list = CloudCopies.versions(key, listOf(
            DavEntry(dir, true, -1, null, 0),
            DavEntry("$dir/20261201-000000-A.srm", false, 10, "\"a\"", 0),
            DavEntry("$dir/20261213-000000-B.srm", false, 12, "\"b\"", 0),
            DavEntry("$dir/20261210-000000-C.rtc", false, 5, "\"c\"", 0),
            DavEntry("$dir/20261211-000000-D.srm", false, 0, "\"d\"", 0),
        ))
        assertEquals(listOf("B", "A"), list.map { it.device })
        assertFalse(list.any { it.current })
    }

    @Test fun v2CloudCopiesListsReadOnlyAndAPullBacksUpFirstWithoutWritingTheServer() {
        val dev = Device()
        dev.establish(real(1))
        dev.local(real(2), t0 + 10_000)
        dev.done(dev.syncAll()) // real(1) goes to _versions, real(2) is current
        dev.local(real(3), t0 + 20_000) // this device moved on (not synced)
        dev.dav.clearLog()
        val copies = (dev.sync.listCopies(dev.game) as DavOk).value
        assertEquals(real(2).length.toLong(), copies.current.single().size)
        assertEquals(1, copies.versions.size)
        assertTrue(dev.dav.requests.toString(), dev.dav.methods().all { it == "STAT" || it == "PROPFIND" })
        val baseBefore = dev.base()
        val marksBefore = dev.marksFile.takeIf { it.isFile }?.readText()
        // pull the OLDER copy: backed up first, no base change, nothing written on the server
        val r = dev.sync.pullCopy(dev.game, copies.versions.single(), confirmed = false)
        assertEquals(CloudSync.PullCopyResult.Done, r)
        assertEquals(real(1), dev.localText())
        assertTrue(dev.dav.methods().none { it == "PUT" || it == "COPY" || it == "MKCOL" })
        assertEquals(baseBefore, dev.base())
        assertEquals(marksBefore, dev.marksFile.takeIf { it.isFile }?.readText())
        val backup = dev.backups.list(dev.game).first()
        assertEquals(fyi.slot.konkr.saves.BackupReason.CLOUD, backup.reason)
        assertEquals(real(3), String(dev.backups.read(backup.id)!!.getValue("srm")))
        // the current one records the base (as a sync pull would)
        assertEquals(CloudSync.PullCopyResult.Done, dev.sync.pullCopy(dev.game, copies.current.single(), confirmed = false))
        assertEquals(sha256Hex(real(2).toByteArray()), dev.base())
        dev.dav.assertSafe()
    }

    @Test fun v3APulledCopyThatLooksBlankOrResizedAsksFirst() {
        val dev = Device()
        dev.establish(real(1))
        val zeros = String(CharArray(512) { '\u0000' })
        dev.dav.seed("slot-saves/_versions/mGBA/Game/20261201-000000-Odin.srm", zeros.toByteArray(), t0)
        val v = (dev.sync.listCopies(dev.game) as DavOk).value.versions.single()
        val r = dev.sync.pullCopy(dev.game, v, confirmed = false) as CloudSync.PullCopyResult.NeedsConfirm
        assertTrue(r.reasons.containsAll(listOf(ConflictReason.BLANK, ConflictReason.SIZE_CHANGED)))
        assertTrue(r.blank)
        assertEquals(real(1), dev.localText())
        assertEquals(CloudSync.PullCopyResult.Done, dev.sync.pullCopy(dev.game, v, confirmed = true))
        assertEquals(zeros, dev.localText())
        dev.playing = true
        assertTrue(dev.sync.pullCopy(dev.game, v, confirmed = true) is CloudSync.PullCopyResult.Failed)
    }

    // ---------------------------------------------------------------------------------------
    // 3.0.20 review fixes, group 1
    // ---------------------------------------------------------------------------------------

    @Test fun s1WithSha256EtagsABlankPullAsksAndBothAnswersResolve() {
        for (keepCloud in listOf(true, false)) {
            val dev = Device(FakeWebDav.EtagStyle.SHA256)
            dev.establish(real(1))
            val zeros = String(CharArray(256) { '\u0000' })
            dev.remote(zeros, t0 + 10_000)
            val r = dev.done(dev.syncAll())
            val c = r.conflicts.single()
            assertEquals(ConflictReason.BLANK, c.reason)
            assertEquals(true, c.remoteBlank)
            assertEquals(real(1), dev.localText())
            val res = dev.sync.resolve(c, if (keepCloud) Resolution.KeepCloud else Resolution.KeepDevice)
            assertEquals(ResolveResult.Done, res)
            assertEquals(if (keepCloud) zeros else real(1), dev.localText())
            assertEquals(if (keepCloud) zeros else real(1), dev.remoteText())
            assertTrue(dev.sync.pendingConflicts().isEmpty())
            dev.dav.assertSafe()
        }
    }

    @Test fun s3AMostlyEmptySaveThatIsTheSyncedOneDoesNotHoldTheState() {
        val dev = Device()
        val card = "S".repeat(300) + "abcde" // a memory card with one small save: >= 98% one byte
        assertTrue(BlankGuard.looksBlank(card.toByteArray()))
        dev.establish(card)
        assertNull(dev.sync.stateHold(dev.game))
        dev.local("T".repeat(305), t0 + 10_000) // a different blank-looking save, not synced yet
        assertTrue(dev.sync.stateHold(dev.game)!!.contains("blank"))
    }

    // review fixes, group 2

    @Test fun u8APullOfTheCurrentCopyThatChangedMeanwhileIsRefusedAndAPullClearsTheQuestion() {
        val dev = Device()
        dev.establish(real(1))
        dev.remote(real(2), t0 + 10_000)
        dev.local(real(3), t0 + 10_000)
        dev.done(dev.syncAll()) // both changed: a question
        assertEquals(1, dev.sync.pendingConflicts().size)
        val cur = (dev.sync.listCopies(dev.game) as DavOk).value.current.single()
        dev.remote(real(4), t0 + 20_000) // another device uploads after the list was shown
        val r = dev.sync.pullCopy(dev.game, cur, confirmed = true)
        assertTrue(r is CloudSync.PullCopyResult.Failed)
        assertEquals(real(3), dev.localText())
        val now = (dev.sync.listCopies(dev.game) as DavOk).value.current.single()
        assertEquals(CloudSync.PullCopyResult.Done, dev.sync.pullCopy(dev.game, now, confirmed = true))
        assertEquals(real(4), dev.localText())
        assertTrue(dev.sync.pendingConflicts().isEmpty())
        assertNull(dev.sync.stateHold(dev.game))
    }

    // delta review fixes

    @Test fun d1ABlankExtraSaveFilePullAsksAndBothAnswersResolve() {
        for (keepCloud in listOf(true, false)) {
            val dev = Device(FakeWebDav.EtagStyle.SHA256)
            val ngp = dev.addGame("Sonic.ngp", "Beetle NeoPop")
            dev.local(real(1), t0, g = ngp)
            dev.local(real(5), t0, g = ngp, ext = "flash")
            dev.done(dev.syncAll(confirmed = true))
            val zeros = String(CharArray(256) { '\u0000' })
            dev.remote(zeros, t0 + 10_000, g = ngp, ext = "flash")
            val c = dev.done(dev.syncAll()).conflicts.single { it.game == ngp }
            assertEquals("flash", c.key.ext)
            assertEquals(ConflictReason.BLANK, c.reason)
            assertEquals(ResolveResult.Done, dev.sync.resolve(c, if (keepCloud) Resolution.KeepCloud else Resolution.KeepDevice))
            assertEquals(if (keepCloud) zeros else real(5), dev.localText(ngp, "flash"))
            assertEquals(if (keepCloud) zeros else real(5), dev.remoteText(ngp, "flash"))
            assertTrue(dev.sync.pendingConflicts().isEmpty())
        }
    }

    @Test fun e4EtagsAreComparedByTheirContentNotTheirSpelling() {
        val sha = "a".repeat(64)
        assertTrue(CloudLayout.sameEtag("\"sha256-$sha\"", "W/\"sha256-$sha\""))
        assertTrue(CloudLayout.sameEtag("\"abc\"", "W/\"abc-gzip\""))
        assertTrue(CloudLayout.sameEtag("\"abc-br\"", "abc"))
        assertFalse(CloudLayout.sameEtag("\"abc\"", "\"abd\""))
        assertFalse(CloudLayout.sameEtag("\"sha256-$sha\"", "\"sha256-${"b".repeat(64)}\""))
    }

    @Test fun e1ACancelAfterTheSavesPartKeepsTheStatesFromStarting() {
        val rc = RunControl()
        val follows = rc.run(0L) { token ->
            token.cancel() // CANCEL SYNC right after the saves part reported "not stopped"
            fyi.slot.konkr.saves.cloud.android.CloudUiText.statesFollow(null ?: CancelScope.stopped(), CancelScope.current()?.remainingMs())
        }
        assertFalse(follows)
        val runs = rc.run(0L) { fyi.slot.konkr.saves.cloud.android.CloudUiText.statesFollow(null ?: CancelScope.stopped(), null) }
        assertTrue(runs)
    }

    // ---------------------------------------------------------------------------------------
    // A1: the first-sync flag
    // ---------------------------------------------------------------------------------------

    @Test fun a1AnUpgradedInstallWithBasesStoresThatTheFirstSyncIsOver() {
        val dev = Device()
        dev.index.update(dev.game.primaryKey) { it.copy(cloudBaseSha = "x") }
        assertTrue(dev.firstSyncStored.isEmpty()) // the engine was made before the base
        dev.restart()
        assertEquals(listOf(true), dev.firstSyncStored)
        assertFalse(dev.sync.isFirstSync())
    }

    @Test fun a1WithoutBasesNothingIsStoredAndAHeldFlagSurvivesABase() {
        val dev = Device()
        dev.restart()
        assertTrue(dev.firstSyncStored.isEmpty())
        dev.sync.holdFirstSyncOpen()
        assertEquals(false, dev.firstSyncFlag)
        dev.index.update(dev.game.primaryKey) { it.copy(cloudBaseSha = "x") }
        dev.restart()
        assertTrue(dev.sync.isFirstSync()) // MANUAL still shows its plan
    }

    @Test fun a1AnEmptyPlanAfterAPulledSaveEndsTheFirstSync() {
        val dev = Device()
        dev.remote("B")
        dev.pullMissing()
        assertTrue(dev.sync.isFirstSync())
        dev.done(dev.syncAll()) // nothing to decide, so no plan page and nobody to confirm it
        assertFalse(dev.sync.isFirstSync())
        dev.local("B2", dev.now + 1)
        assertEquals(listOf(dev.game.primaryKey), dev.done(dev.sync.syncGame(dev.game)).pushed) // the exit push works
        dev.dav.assertSafe()
    }

    @Test fun a1AnEmptyPlanWithNothingAnywhereKeepsItOpen() {
        val dev = Device()
        dev.done(dev.syncAll())
        assertTrue(dev.sync.isFirstSync())
    }

    @Test fun a1AnEmptyPlanOfAnUnreadableSaveKeepsItOpen() {
        val dev = Device()
        dev.remote("B")
        dev.pullMissing()
        dev.folder.failReads = { true }
        dev.done(dev.syncAll())
        assertTrue(dev.sync.isFirstSync())
    }

    @Test fun a1AGameStartingDuringThePlanGivesNoPartialPlan() {
        val dev = Device()
        dev.local("A")
        dev.remote("B")
        dev.dav.fail = { method, _ -> if (method == "GET") dev.playing = true; null }
        val two = dev.addGame("Two.gba", "mGBA")
        dev.local("C", g = two)
        assertEquals(SyncOutcome.GameRunning, dev.syncAll())
        assertTrue(dev.sync.isFirstSync())
    }

    @Test fun a1AGameStartingDuringTheLastGameKeepsItOpen() {
        val dev = Device()
        dev.remote("B")
        dev.dav.fail = { method, _ -> if (method == "GET") dev.playing = true; null }
        dev.done(dev.syncAll(confirmed = true))
        assertNull(dev.localText())
        assertTrue(dev.sync.isFirstSync())
    }

    @Test fun aSyncQueuesNoLocalWorkBehindALaunch() {
        for (light in listOf(false, true)) {
            val dev = Device() // opaque ETags: planning reads the cloud copy, and the launch comes right then
            dev.establish("A")
            dev.remote("B", dev.now + 1)
            dev.dav.fail = { method, _ -> if (method == "GET") dev.playing = true; null }
            val report = dev.done(if (light) dev.sync.syncChanged(dev.library()) else dev.syncAll())
            assertEquals(0, dev.ioWhilePlaying)
            assertTrue(report.problems > 0)
            assertEquals("A", dev.localText())
        }
    }

    @Test fun a1HoldingAfterTheFirstSyncChangesNothing() {
        val dev = Device()
        dev.establish("A")
        assertEquals(true, dev.firstSyncFlag)
        dev.sync.holdFirstSyncOpen()
        assertEquals(true, dev.firstSyncFlag)
    }

    @Test fun a1AConfirmedRunEndsTheFirstSync() {
        val dev = Device()
        dev.local("A")
        dev.done(dev.syncAll(confirmed = true))
        assertEquals(listOf(false, true), dev.firstSyncStored)
    }

    @Test fun a1AConfirmedRunWithEveryFileInQuestionStillEndsIt() {
        val dev = Device()
        dev.local("here")
        dev.remote("there")
        val report = dev.done(dev.syncAll(confirmed = true))
        assertEquals(1, report.conflicts.size)
        assertTrue(report.pushed.isEmpty() && report.pulled.isEmpty())
        assertEquals("here", dev.localText())
        assertEquals("there", dev.remoteText())
        assertFalse(dev.sync.isFirstSync())
    }

    @Test fun a1ARunStoppedBeforeTheFirstCoreKeepsItOpen() {
        val dev = Device()
        dev.local("A")
        dev.dav.fail = { method, _ -> if (method == "PUT") { dev.playing = true; null } else null }
        dev.addGame("Two.gba", "mGBA")
        dev.local("B", g = dev.games[1])
        dev.done(dev.syncAll(confirmed = true)) // a game starts after the first upload
        assertEquals(listOf(false), dev.firstSyncStored)
        assertTrue(dev.sync.isFirstSync())
    }

    @Test fun a1ARunWhoseListingsAllFailKeepsItOpen() {
        val dev = Device()
        dev.local("A")
        dev.remote("A")
        dev.dav.fail = { method, path -> if (method == "PROPFIND" && path == "slot-saves/mGBA") DavFailure.Network("x") else null }
        dev.done(dev.syncAll(confirmed = true))
        assertTrue(dev.sync.isFirstSync())
    }

    @Test fun a1ARetiredEngineStoresNoFlag() {
        val dev = Device()
        dev.sync.retire()
        dev.sync.holdFirstSyncOpen()
        assertTrue(dev.firstSyncStored.isEmpty())
    }

    // ---------------------------------------------------------------------------------------
    // B2: never over a save slot has not seen
    // ---------------------------------------------------------------------------------------

    /** Another writer (a short play session, another app) changes the save while the download is on its way. */
    private fun Device.changeDuringDownload(text: String, ext: String = "srm") {
        dav.fail = { method, path ->
            if (method == "GET" && path.endsWith(".srm")) local(text, ext = ext)
            null
        }
    }

    private fun assertNotOverwritten(dev: Device, report: SyncReport, text: String, base: String?) {
        assertTrue(report.pulled.isEmpty())
        assertEquals(text, dev.localText())
        assertEquals(base, dev.base())
        assertTrue(report.errors.toString(), report.errors.single().contains("changed meanwhile"))
    }

    @Test fun b2ASaveChangedBeforeTheDownloadIsWrittenStays() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", dev.now + 1)
        dev.changeDuringDownload("C")
        assertNotOverwritten(dev, dev.done(dev.syncAll()), "C", sha256Hex("A".toByteArray()))
        dev.dav.assertSafe()
    }

    @Test fun b2ASaveAppearingBeforeANewDownloadIsWrittenStays() {
        val dev = Device()
        dev.remote("B")
        dev.changeDuringDownload("C")
        assertNotOverwritten(dev, dev.done(dev.syncAll(confirmed = true)), "C", null)
    }

    @Test fun b2AnExtraFileAppearingStopsTheWholeDownload() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", dev.now + 1)
        dev.changeDuringDownload("clock", ext = "rtc")
        val report = dev.done(dev.syncAll())
        assertNotOverwritten(dev, report, "A", sha256Hex("A".toByteArray()))
        assertEquals("clock", dev.localText(ext = "rtc"))
    }

    @Test fun b2TheAnswerKeepCloudDoesNotOverwriteASaveChangedDuringIt() {
        val dev = Device()
        dev.local("here")
        dev.remote("there")
        val conflict = dev.done(dev.syncAll(confirmed = true)).conflicts.single()
        dev.changeDuringDownload("newer here")
        val result = dev.sync.resolve(conflict, Resolution.KeepCloud)
        assertTrue(result.toString(), result is ResolveResult.Failed)
        assertEquals("newer here", dev.localText())
        assertNull(dev.base())
        assertEquals(1, dev.sync.pendingConflicts().size)
    }

    @Test fun b2MirrorHoldsADownloadOnlyWhenItDiffersFromTheBaseAndTheCloud() {
        for ((mirror, pulls) in listOf("never uploaded" to false, "A" to true, "B" to true)) {
            val dev = Device()
            dev.establish("A")
            dev.remote("B", dev.now + 1)
            dev.folder.remove(dev.localPath())
            dev.index.update(dev.game.primaryKey) { it.copy(mirrorSha = sha256Hex(mirror.toByteArray())) }
            val report = dev.done(dev.syncAll())
            assertEquals(mirror, if (pulls) "B" else null, dev.localText())
            assertEquals(mirror, if (pulls) emptyList() else listOf(dev.game), report.held)
            assertEquals(mirror, sha256Hex((if (pulls) "B" else "A").toByteArray()), dev.base())
        }
    }

    @Test fun b2AHeldMainSaveHoldsItsOtherFilesToo() {
        val dev = Device()
        dev.remote("B")
        dev.remote("clock", ext = "rtc")
        dev.index.update(dev.game.primaryKey) { it.copy(mirrorSha = sha256Hex("never uploaded".toByteArray())) }
        val report = dev.done(dev.syncAll(confirmed = true))
        assertNull(dev.localText())
        assertNull(dev.localText(ext = "rtc"))
        assertEquals(listOf(dev.game), report.held)
        assertTrue(report.errors.isEmpty())
    }

    // ---------------------------------------------------------------------------------------
    // T1: the light run
    // ---------------------------------------------------------------------------------------

    /** Two games in one core and one in another, all synced. */
    private fun syncedThree(dev: Device): List<LibraryGame> {
        val two = dev.addGame("Two.gba", "mGBA")
        val three = dev.addGame("Three.sfc", "Snes9x")
        dev.local("A")
        dev.local("B", g = two)
        dev.local("C", g = three)
        dev.done(dev.syncAll(confirmed = true))
        dev.dav.clearLog()
        return listOf(dev.game, two, three)
    }

    private fun Device.light(): SyncReport = done(sync.syncChanged(library()))

    @Test fun t1ALightRunWithNothingNewIsOneListingPerCoreAndReadsNothing() {
        val dev = Device()
        syncedThree(dev)
        dev.folder.failReads = { throw AssertionError("read $it") }
        val report = dev.light()
        assertTrue(report.errors.toString(), report.errors.isEmpty())
        assertEquals(listOf("PROPFIND", "PROPFIND"), dev.dav.methods())
    }

    @Test fun t1ALightRunLooksAtAChangedAndANewRemoteOnly() {
        val dev = Device()
        val (one, two, _) = syncedThree(dev)
        val four = dev.addGame("Four.gba", "mGBA")
        dev.remote("B2", dev.now + 1, g = two)
        dev.remote("D", dev.now + 1, g = four)
        dev.folder.failReads = { if ("/Game." in it || "/Three." in it) throw AssertionError("read $it") else false }
        val report = dev.light()
        assertEquals(setOf(two.primaryKey, four.primaryKey), report.pulled.toSet())
        assertEquals("B2", dev.localText(two))
        assertEquals("D", dev.localText(four))
        assertEquals("A", dev.localText(one))
        dev.dav.assertSafe()
    }

    @Test fun t1AnUnsentGameIsLookedAtAfterARestartAndUnmarkedWhenItWentUp() {
        val dev = Device()
        val (one, _, _) = syncedThree(dev)
        dev.local("A2", dev.now + 1)
        dev.sync.exitPushQueued(one) // and slot is killed before the push runs
        dev.restart()
        assertTrue(CloudMarks(dev.marksFile).isUnsent(one.core, one.saveStem))
        assertEquals(listOf(one.primaryKey), dev.light().pushed)
        assertEquals("A2", dev.remoteText())
        assertFalse(CloudMarks(dev.marksFile).isUnsent(one.core, one.saveStem))
        dev.dav.assertSafe()
    }

    @Test fun t1AFailedUploadStaysUnsent() {
        val dev = Device()
        val (one, _, _) = syncedThree(dev)
        dev.local("A2", dev.now + 1)
        dev.sync.exitPushQueued(one)
        dev.dav.fail = { method, _ -> if (method == "PUT") DavFailure.Network("x") else null }
        dev.done(dev.sync.syncGame(one))
        assertTrue(CloudMarks(dev.marksFile).isUnsent(one.core, one.saveStem))
    }

    @Test fun t1AnExitQueuedWhileTheGameSyncsKeepsTheMark() {
        val dev = Device()
        val (one, _, _) = syncedThree(dev)
        dev.sync.exitPushQueued(one)
        dev.local("A2", dev.now + 1)
        dev.dav.beforePut = { if (it.endsWith("Game.srm")) dev.sync.exitPushQueued(one) }
        dev.done(dev.sync.syncGame(one))
        assertTrue(CloudMarks(dev.marksFile).isUnsent(one.core, one.saveStem))
    }

    @Test fun t1AChangedBothSidesStillAsksInALightRun() {
        val dev = Device()
        syncedThree(dev)
        dev.local("mine", dev.now + 1)
        dev.remote("theirs", dev.now + 2)
        val report = dev.light()
        assertEquals(1, report.conflicts.size)
        assertEquals("mine", dev.localText())
        assertEquals("theirs", dev.remoteText())
    }

    @Test fun t1ALightRunWaitsForTheFirstSyncAndAGame() {
        val dev = Device()
        dev.local("A")
        assertEquals(SyncOutcome.NotStarted, dev.sync.syncChanged(dev.library()))
        assertTrue(dev.dav.requests.isEmpty())
        dev.playing = true
        assertEquals(SyncOutcome.GameRunning, dev.sync.syncChanged(dev.library()))
    }

    @Test fun t1ALightRunSaysWhenTheServerIsNotThere() {
        val dev = Device()
        syncedThree(dev)
        dev.dav.networkDown = true
        assertTrue(dev.sync.syncChanged(dev.library()) is SyncOutcome.Unreachable)
        assertEquals(1, dev.dav.requests.size)
    }

    @Test fun t1ClearAllForgetsUnsentToo() {
        val f = File(tmp.newFolder(), "marks.tsv")
        CloudMarks(f).markUnsent("mGBA", "Game")
        CloudMarks(f).clearAll()
        assertFalse(CloudMarks(f).isUnsent("mGBA", "Game"))
    }

    // ---------------------------------------------------------------------------------------
    // G1: pullMissing
    // ---------------------------------------------------------------------------------------

    private fun Device.pullMissing(vararg which: LibraryGame = arrayOf(game)) = sync.pullMissing(which.toList())

    @Test fun g1PullsAnAbsentSaveAndKeepsTheFirstSyncOpen() {
        val dev = Device()
        dev.remote("B")
        dev.remote("clock", ext = "rtc")
        val report = dev.pullMissing()
        assertEquals(listOf(dev.game), report.restored)
        assertEquals(listOf(dev.game), report.settled)
        assertEquals("B", dev.localText())
        assertEquals("clock", dev.localText(ext = "rtc"))
        assertEquals(sha256Hex("B".toByteArray()), dev.base())
        assertEquals(false, dev.firstSyncFlag)
        assertTrue(dev.sync.isFirstSync())
        assertEquals("B", dev.remoteText())
        dev.restart()
        assertTrue(dev.sync.isFirstSync())
        dev.dav.assertSafe()
    }

    @Test fun g1AGameWithOnlyAnRtcHereIsLeftAlone() {
        val dev = Device()
        dev.remote("B")
        dev.local("clock", ext = "rtc")
        val report = dev.pullMissing()
        assertTrue(report.restored.isEmpty())
        assertEquals(listOf(dev.game), report.settled)
        assertNull(dev.localText())
        assertNull(dev.base())
    }

    @Test fun g1AGameWithItsSaveIsSettledAndUntouched() {
        val dev = Device()
        dev.local("mine")
        dev.remote("B")
        assertEquals(listOf(dev.game), dev.pullMissing().settled)
        assertEquals("mine", dev.localText())
        assertEquals("B", dev.remoteText())
    }

    @Test fun g1NoneOnTheServerIsSettledPausedAndSharedGbaAreNot() {
        val dev = Device()
        assertEquals(listOf(dev.game), dev.pullMissing().settled)
        dev.remote("B")
        dev.pausedSet.add("mGBA/Game")
        assertTrue(dev.pullMissing().settled.isEmpty())
        dev.pausedSet.clear()
        val shared = dev.sync.pullMissing(listOf(dev.game), shareGbaSaves = true)
        assertTrue(shared.settled.isEmpty())
        assertNull(dev.localText())
    }

    @Test fun g1AGameThatCanNotBeSyncedIsSettled() {
        val dev = Device()
        val odd = testGame("...gba", "mGBA") // the stem is "..", which no key may be
        assertEquals(listOf(odd), dev.pullMissing(odd).settled)
    }

    @Test fun g1AGameThatStaysOpenSaysWhy() {
        val dev = Device()
        dev.remote("B")
        val id = StateId("mGBA", "Game")
        dev.pausedSet.add("mGBA/Game")
        assertFalse(dev.pullMissing().open.getValue(id).soon)
        dev.pausedSet.clear()
        assertFalse(dev.sync.pullMissing(listOf(dev.game), shareGbaSaves = true).open.getValue(id).soon)
        dev.dav.fail = { method, _ -> if (method == "GET") DavFailure.Network("cut") else null }
        assertTrue(dev.pullMissing().open.getValue(id).soon)
    }

    @Test fun g1ANetworkFailureKeepsTheGame() {
        val dev = Device()
        dev.remote("B")
        dev.dav.networkDown = true
        val down = dev.pullMissing()
        assertNotNull(down.unreachable)
        assertTrue(down.settled.isEmpty())
        dev.dav.networkDown = false
        dev.dav.fail = { method, _ -> if (method == "GET") DavFailure.Network("cut") else null }
        val cut = dev.pullMissing()
        assertTrue(cut.settled.isEmpty())
        assertEquals(1, cut.errors.size)
        assertNull(dev.localText())
    }

    @Test fun g1AnUnreadableSaveFolderAndAHeldMirrorKeepTheGame() {
        val dev = Device()
        dev.remote("B")
        dev.index.update(dev.game.primaryKey) { it.copy(mirrorSha = sha256Hex("never uploaded".toByteArray())) }
        val held = dev.pullMissing()
        assertEquals(listOf(dev.game), held.held)
        assertTrue(held.settled.isEmpty())
        assertNull(dev.localText())
        dev.folder.failReads = { true }
        dev.folder.put(dev.localPath(), "x".toByteArray())
        val bad = dev.pullMissing()
        assertTrue(bad.settled.isEmpty())
        assertEquals(1, bad.errors.size)
    }

    @Test fun g1RefusesWhileAGameRunsAndOnARetiredEngine() {
        val dev = Device()
        dev.remote("B")
        dev.playing = true
        assertEquals(PullMissingReport.Blocked.PLAYING, dev.pullMissing().blocked)
        dev.playing = false
        dev.sync.retire()
        assertEquals(PullMissingReport.Blocked.ACCOUNT_CHANGED, dev.pullMissing().blocked)
        assertTrue(dev.dav.requests.isEmpty())
    }

    @Test fun g1TheOldServersAnswerSettlesNothingAfterAnAccountChange() {
        val dev = Device()
        val two = dev.addGame("Two.sfc", "Snes9x")
        dev.dav.fail = { method, path -> if (method == "PROPFIND" && path == "slot-saves/Snes9x") dev.sync.retire(); null }
        val report = dev.pullMissing(dev.game, two)
        assertEquals(PullMissingReport.Blocked.ACCOUNT_CHANGED, report.blocked)
        assertTrue(report.settled.isEmpty())
    }

    @Test fun g1ATooLargeCloudSaveIsNotAskedForForEver() {
        val dev = Device()
        dev.dav.seed(dev.remotePath(), ByteArray(SaveKinds.MAX_SAVE + 1), dev.now)
        assertEquals(listOf(dev.game), dev.pullMissing().settled)
        assertNull(dev.localText())
    }

    @Test fun b2AHandPullNeverReplacesASaveItCouldNotRead() {
        val dev = Device()
        dev.establish("A")
        dev.remote("B", dev.now + 1)
        val current = (dev.sync.listCopies(dev.game) as DavOk).value.current.single()
        dev.folder.failReads = { true }
        assertTrue(dev.sync.pullCopy(dev.game, current, confirmed = true) is CloudSync.PullCopyResult.Failed)
        dev.folder.failReads = { false }
        assertEquals("A", dev.localText())
        dev.folder.put(dev.localPath(), ByteArray(SaveKinds.MAX_SAVE + 1), dev.now)
        assertTrue(dev.sync.pullCopy(dev.game, current, confirmed = true) is CloudSync.PullCopyResult.Failed)
        assertEquals(SaveKinds.MAX_SAVE + 1, dev.folder.bytes(dev.localPath())!!.size)
    }

    @Test fun g1TakesOneListingPerCore() {
        val dev = Device()
        val two = dev.addGame("Two.gba", "mGBA")
        dev.remote("A")
        dev.remote("B", g = two)
        dev.dav.clearLog()
        assertEquals(2, dev.pullMissing(dev.game, two).restored.size)
        assertEquals(1, dev.dav.methods().count { it == "PROPFIND" })
    }

    // ---------------------------------------------------------------------------------------
    // G2: what slot knows about the cloud
    // ---------------------------------------------------------------------------------------

    @Test fun knownIsFilledByListingPushAndStatAndEmptiedBy404() {
        val dev = Device()
        dev.local("A")
        assertFalse(dev.sync.knowsCloudSave(dev.game))
        dev.done(dev.syncAll(confirmed = true))
        assertTrue(dev.known.contains("mGBA", "Game"))
        val two = dev.addGame("Two.gba", "mGBA")
        dev.remote("B", g = two)
        dev.sync.listCopies(two)
        assertTrue(dev.sync.hasCloudSave(two))
        dev.sync.noteCloudSave(two, present = false)
        assertFalse(dev.sync.knowsCloudSave(two))
    }

    @Test fun knownKeepsWhatItHadWhenAListingFailsAndRetiredEnginesWriteNothing() {
        val dev = Device()
        dev.remote("A")
        dev.sync.refreshCloudFlags(dev.library())
        dev.dav.networkDown = true
        dev.sync.refreshCloudFlags(dev.library())
        assertTrue(dev.sync.hasCloudSave(dev.game))
        dev.dav.networkDown = false
        val two = dev.addGame("Two.sfc", "Snes9x")
        dev.remote("B", g = two)
        dev.sync.retire()
        dev.sync.refreshCloudFlags(dev.library())
        assertFalse(dev.sync.hasCloudSave(two))
    }

    // ---------------------------------------------------------------------------------------
    // WP1b: the save engine for states (ST2, ST4, ST9)
    // ---------------------------------------------------------------------------------------

    private val localAhead = StateSides(localAhead = true, cloudAhead = false)
    private val cloudAhead = StateSides(localAhead = false, cloudAhead = true)

    /** A Neo Geo game (.srm, .nv, .mcr), synced. */
    private fun geolith(dev: Device): LibraryGame {
        val g = dev.addGame("Slug.neo", "Geolith")
        for (ext in listOf("srm", "nv", "mcr")) dev.local(real(1), g = g, ext = ext)
        dev.done(dev.syncAll(confirmed = true))
        dev.dav.clearLog()
        return g
    }

    @Test fun st2AStateWaitsForASaveThatIsNotSent() {
        val dev = Device()
        dev.establish(real(1))
        dev.sync.noteUnsent(dev.game)
        assertTrue(dev.sync.isUnsent(dev.game))
        assertTrue(dev.sync.stateHold(dev.game)!!.contains("not been sent"))
        dev.restart()
        assertTrue(dev.sync.stateHold(dev.game)!!.contains("not been sent"))
        dev.done(dev.syncAll())
        assertFalse(dev.sync.isUnsent(dev.game))
        assertNull(dev.sync.stateHold(dev.game))
    }

    @Test fun st2AStateWaitsUntilTheSaveIsExactlyItsBase() {
        val dev = Device()
        dev.establish(real(1))
        dev.local(real(2)) // E15: its upload failed
        dev.dav.fail = { method, _ -> if (method == "PUT") DavFailure.ServerError(500) else null }
        dev.done(dev.sync.syncGame(dev.game))
        assertTrue(dev.sync.stateHold(dev.game)!!.contains("not the one in the cloud"))
        dev.dav.fail = { _, _ -> null }
        dev.done(dev.sync.syncGame(dev.game))
        assertNull(dev.sync.stateHold(dev.game))
        // an .rtc is not progress: it holds nothing
        dev.local("clock", ext = "rtc")
        assertNull(dev.sync.stateHold(dev.game))
    }

    @Test fun st2AnExtraFileNotAtItsBaseHoldsToo() {
        val dev = Device()
        val g = geolith(dev)
        assertNull(dev.sync.stateHold(g))
        dev.local(real(2), g = g, ext = "nv")
        assertTrue(dev.sync.stateHold(g)!!.contains("(nv)"))
        dev.local(real(1), g = g, ext = "nv")
        dev.folder.remove(dev.localPath(g, "mcr"))
        assertTrue(dev.sync.stateHold(g)!!.contains("(mcr)"))
    }

    @Test fun st2NoSaveHereAndOneInTheCloudHoldsNoneAnywhereDoesNot() {
        val dev = Device()
        assertNull(dev.sync.stateHold(dev.game)) // a game played by states only
        dev.known.add(dev.game.core, dev.game.saveStem) // E14: START WITHOUT, then an eject before any in-game save
        assertTrue(dev.sync.stateHold(dev.game)!!.contains("not on this device"))
    }

    @Test fun st2AStartingGameEndsTheWaitAndQueuesNothing() {
        val dev = Device()
        dev.establish(real(1))
        dev.sync.exitPushQueued(dev.game)
        dev.playing = true
        val began = System.nanoTime()
        assertEquals("a game is running", dev.sync.stateHold(dev.game))
        assertTrue(System.nanoTime() - began < 5_000_000_000L)
        dev.sync.exitPushFinished(dev.game)
        assertEquals("a game is running", dev.sync.stateHold(dev.game))
        assertEquals(0, dev.ioWhilePlaying)
        // the snapshot of a sleeping game asks about the save itself
        assertTrue(dev.sync.stateHold(dev.game, gameLoaded = true)!!.contains("not been sent"))
    }

    @Test fun st4ASaveIsNotPulledOverStatePlayInARunAnExitPushAndALaunch() {
        val ways = mapOf<String, (Device) -> List<CloudConflict>>(
            "run" to { it.done(it.syncAll()).conflicts },
            "light run" to { it.done(it.sync.syncChanged(it.library())).conflicts },
            "exit" to { it.done(it.sync.syncGame(it.game)).conflicts },
            "launch" to { (it.sync.launchCheck(it.game, waitForCloud = true) as LaunchCheck.Asks).conflicts },
        )
        for ((way, ask) in ways) {
            val dev = Device()
            dev.establish(real(1))
            dev.remote(real(2), t0 + 10_000)
            dev.sides = localAhead
            val c = ask(dev).single()
            assertEquals(way, ConflictReason.STATE_AHEAD, c.reason)
            assertEquals(way, Side.DEVICE, c.stateAhead)
            assertEquals(way, real(1), dev.localText())
            assertEquals(way, real(2), dev.remoteText())
            assertEquals(way, listOf(false), dev.sidesAsked) // no request for the server's state
            assertTrue(way, dev.sync.stateHold(dev.game)!!.contains("choice"))
            dev.dav.assertSafe()
        }
    }

    @Test fun st4ASaveDoesNotReplaceTheClouds() {
        for (exit in listOf(false, true)) {
            val dev = Device()
            dev.establish(real(1))
            dev.local(real(2), t0 + 10_000)
            dev.sides = cloudAhead
            val c = dev.done(if (exit) dev.sync.syncGame(dev.game) else dev.syncAll()).conflicts.single()
            assertEquals(ConflictReason.STATE_AHEAD, c.reason)
            assertEquals(Side.CLOUD, c.stateAhead)
            assertEquals(real(1), dev.remoteText())
            assertEquals(listOf(true), dev.sidesAsked)
        }
    }

    @Test fun st4AFirstSaveAsksWhenTheCloudHasOnlyANewerState() {
        val dev = Device()
        dev.addGame("Other.gba", "mGBA").let { dev.local(real(9), g = it) }
        dev.done(dev.syncAll(confirmed = true))
        dev.local(real(2))
        dev.sides = cloudAhead
        val c = dev.done(dev.sync.syncGame(dev.game)).conflicts.single()
        assertEquals(ConflictReason.STATE_AHEAD, c.reason)
        assertTrue(c.remoteMissing)
        assertNull(dev.remoteText())
        assertTrue(dev.sync.resolve(c, Resolution.KeepCloud) is ResolveResult.Failed)
        assertEquals(1, dev.sync.pendingConflicts().size)
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepDevice))
        assertEquals(real(2), dev.remoteText())
    }

    @Test fun st4TheOtherSideAheadOrAnUnknownCloudChangesNothing() {
        for (s in listOf(StateSides.NEITHER, cloudAhead, StateSides(false, null))) {
            val dev = Device()
            dev.establish(real(1))
            dev.remote(real(2), t0 + 10_000)
            dev.sides = s
            assertEquals(s.toString(), listOf(dev.game.primaryKey), dev.done(dev.syncAll()).pulled)
        }
        for (s in listOf(StateSides.NEITHER, localAhead, StateSides(true, null), StateSides(null, null), null)) {
            val dev = Device()
            dev.establish(real(1))
            dev.local(real(2), t0 + 10_000)
            dev.sides = s
            assertEquals(s.toString(), listOf(dev.game.primaryKey), dev.done(dev.syncAll()).pushed)
        }
    }

    @Test fun st4AStateHereThatCannotBeReadKeepsTheSaveHere() {
        for (s in listOf(StateSides(null, false), null)) {
            val dev = Device()
            dev.establish(real(1))
            dev.remote(real(2), t0 + 10_000)
            dev.sides = s
            val report = dev.done(dev.syncAll())
            assertEquals(real(1), dev.localText())
            assertTrue(report.conflicts.isEmpty())
            assertEquals(1, report.errors.size)
            assertEquals(sha256Hex(real(1).toByteArray()), dev.base())
        }
    }

    @Test fun st4NothingToMoveAsksNothing() {
        val dev = Device()
        dev.establish(real(1))
        dev.sides = StateSides(true, true)
        dev.done(dev.syncAll())
        dev.remote("clock", ext = "rtc") // not paired with a state
        assertEquals(1, dev.done(dev.syncAll()).pulled.size)
        dev.remote(real(2)); dev.local(real(3)) // asks anyway
        assertEquals(ConflictReason.CHANGED_BOTH, dev.done(dev.syncAll()).conflicts.single().reason)
        assertTrue(dev.sidesAsked.isEmpty())
    }

    @Test fun st4NoSaveHereIsHeldForTheLaunch() {
        val dev = Device()
        dev.remote(real(1))
        dev.remote("clock", ext = "rtc")
        dev.sides = localAhead
        val missing = dev.sync.pullMissing(listOf(dev.game))
        assertEquals(listOf(dev.game), missing.held)
        assertTrue(missing.settled.isEmpty() && missing.errors.isEmpty())
        val report = dev.done(dev.syncAll(confirmed = true))
        assertEquals(listOf(dev.game), report.held)
        assertTrue(report.conflicts.isEmpty() && report.errors.isEmpty() && report.pulled.isEmpty())
        assertNull(dev.localText())
        assertNull(dev.localText(ext = "rtc"))
        assertNull(dev.base())
        assertNotNull(dev.sync.stateHold(dev.game))
    }

    @Test fun st4BothAnswersSettleIt() {
        for (keepCloud in listOf(true, false)) for (pull in listOf(true, false)) {
            val name = "keepCloud=$keepCloud pull=$pull"
            val dev = Device()
            dev.establish(real(1))
            if (pull) dev.remote(real(2), t0 + 10_000) else dev.local(real(2), t0 + 10_000)
            dev.sides = if (pull) localAhead else cloudAhead
            dev.sync.noteUnsent(dev.game)
            val c = dev.done(dev.syncAll()).conflicts.single()
            val (here, there) = dev.localText()!! to dev.remoteText()!!
            assertEquals(name, ResolveResult.Done, dev.sync.resolve(c, if (keepCloud) Resolution.KeepCloud else Resolution.KeepDevice))
            val won = if (keepCloud) there else here
            assertEquals(name, won, dev.localText())
            assertEquals(name, won, dev.remoteText())
            if (keepCloud) assertEquals(name, here, String(dev.backups.read(dev.backups.list(dev.game).first().id)!!.getValue("srm")))
            else assertEquals(name, listOf(there), dev.versions())
            assertNull(name, dev.sync.stateHold(dev.game)) // the state may follow at once
            assertTrue(name, dev.done(dev.syncAll()).conflicts.isEmpty())
            dev.dav.assertSafe()
        }
    }

    @Test fun st4OneQuestionForAGameWithSeveralFiles() {
        for (answer in listOf(Resolution.KeepCloud, Resolution.KeepDevice, Resolution.KeepBoth(Side.CLOUD), Resolution.KeepBoth(Side.DEVICE))) {
            val dev = Device()
            val g = geolith(dev)
            dev.remote(real(2), t0 + 10_000, g, "nv")
            dev.remote(real(3), t0 + 10_000, g, "mcr")
            dev.sides = localAhead
            val c = dev.done(dev.sync.syncGame(g)).conflicts.single()
            assertEquals("nv", c.key.ext)
            assertEquals(ResolveResult.Done, dev.sync.resolve(c, answer))
            val cloud = answer == Resolution.KeepCloud || (answer as? Resolution.KeepBoth)?.winner == Side.CLOUD
            for ((ext, seed) in listOf("nv" to 2, "mcr" to 3)) {
                assertEquals(if (cloud) real(seed) else real(1), dev.localText(g, ext))
                assertEquals(dev.localText(g, ext), dev.remoteText(g, ext))
            }
            assertTrue(dev.sync.pendingConflicts().isEmpty())
            assertNull(dev.sync.stateHold(g))
            dev.dav.assertSafe()
        }
    }

    @Test fun st4AFailedAnswerKeepsTheQuestionAndCanBeRepeated() {
        for (answer in listOf(Resolution.KeepCloud, Resolution.KeepDevice)) for (failing in listOf("nv", "mcr")) {
            val dev = Device()
            val g = geolith(dev)
            dev.remote(real(2), t0 + 10_000, g, "nv")
            dev.remote(real(3), t0 + 10_000, g, "mcr")
            dev.sides = localAhead
            val c = dev.done(dev.sync.syncGame(g)).conflicts.single()
            val method = if (answer == Resolution.KeepCloud) "GET" else "PUT"
            dev.dav.fail = { m, p -> if (m == method && p.endsWith("Slug.$failing")) DavFailure.ServerError(500) else null }
            assertTrue(dev.sync.resolve(c, answer) is ResolveResult.Failed)
            for (ext in listOf("nv", "mcr")) assertEquals(real(1), dev.localText(g, ext)) // never half of each here
            assertEquals(listOf(c), dev.sync.pendingConflicts())
            dev.dav.fail = { _, _ -> null }
            assertEquals(ResolveResult.Done, dev.sync.resolve(c, answer))
            for (ext in listOf("nv", "mcr")) assertEquals(dev.localText(g, ext), dev.remoteText(g, ext))
            dev.dav.assertSafe()
        }
    }

    @Test fun st4AQuestionThatNoLongerAppliesCloses() {
        val dev = Device()
        dev.establish(real(1))
        dev.remote(real(2), t0 + 10_000)
        dev.sides = localAhead
        dev.done(dev.syncAll())
        assertEquals(1, dev.sync.pendingConflicts().size)
        dev.sides = StateSides.NEITHER // the state here was undone
        assertEquals(1, dev.done(dev.syncAll()).pulled.size)
        assertTrue(dev.sync.pendingConflicts().isEmpty())
        assertNull(dev.sync.stateHold(dev.game))
    }

    @Test fun st4AnAnswerToCopiesThatChangedIsStale() {
        val dev = Device()
        dev.establish(real(1))
        dev.remote(real(2), t0 + 10_000)
        dev.sides = localAhead
        val c = dev.done(dev.syncAll()).conflicts.single()
        dev.remote(real(3), t0 + 20_000)
        assertEquals(ResolveResult.Stale, dev.sync.resolve(c, Resolution.KeepDevice))
        assertEquals(real(3), dev.remoteText())
        assertEquals(real(1), dev.localText())
    }

    @Test fun st4TheFirstSyncPlanAsksNoStateRequests() {
        val dev = Device()
        dev.local(real(1))
        assertTrue(dev.syncAll() is SyncOutcome.NeedsFirstSyncConfirmation)
        assertTrue(dev.sidesAsked.isEmpty())
    }

    @Test fun st9ASnapshotSendsAOneSidedChangeWithTheGameLoaded() {
        val dev = Device()
        dev.establish(real(1))
        dev.sync.launchCheck(dev.game, waitForCloud = true)
        dev.local(real(2), t0 + 10_000)
        dev.playing = true
        val before = dev.folder.paths().toList()
        assertEquals(listOf(dev.game.primaryKey), dev.done(dev.sync.pushSnapshot(dev.game)).pushed)
        assertEquals(real(2), dev.remoteText())
        assertEquals(listOf(real(1)), dev.versions())
        assertEquals(before, dev.folder.paths().toList())
        assertTrue(dev.markers.isEmpty())
        assertFalse(dev.sync.isUnsent(dev.game))
        assertNull(dev.sync.stateHold(dev.game, gameLoaded = true))
        // it goes on and is ejected: one-sided again
        dev.local(real(3), t0 + 20_000)
        dev.playing = false
        assertEquals(1, dev.done(dev.sync.syncGame(dev.game)).pushed.size)
        dev.dav.assertSafe()
    }

    @Test fun st9ASnapshotNeverPullsNeverAsksAndWritesNothingHere() {
        val cases = mapOf<String, (Device) -> Unit>(
            "cloud only" to { it.remote(real(2), t0 + 10_000) },
            "both" to { it.remote(real(2), t0 + 10_000); it.local(real(3), t0 + 10_000) },
            "no save here" to { it.folder.remove(it.localPath()) },
            "another device's state" to { it.local(real(3), t0 + 10_000); it.sides = cloudAhead },
            "blank" to { it.local("S".repeat(256), t0 + 10_000) },
            "a clock to get" to { it.remote("clock", ext = "rtc") },
        )
        for ((name, change) in cases) {
            val dev = Device()
            dev.establish(real(1))
            change(dev)
            dev.playing = true
            dev.dav.clearLog()
            val (here, there) = dev.localText() to dev.remoteText()
            val report = dev.done(dev.sync.pushSnapshot(dev.game))
            assertTrue(name, report.pushed.isEmpty() && report.pulled.isEmpty() && report.conflicts.isEmpty())
            assertEquals(name, here, dev.localText())
            assertEquals(name, there, dev.remoteText())
            assertNull(name, dev.localText(ext = "rtc"))
            assertTrue(name, dev.sync.pendingConflicts().isEmpty())
            assertTrue(name, dev.dav.methods().none { it == "PUT" || it == "COPY" })
            assertTrue(name, dev.sync.isUnsent(dev.game))
            assertNotNull(name, dev.sync.stateHold(dev.game, gameLoaded = true))
        }
    }

    @Test fun st9ASnapshotRacedByAnotherDeviceIsLeftForTheEject() {
        val dev = Device()
        dev.establish(real(1))
        dev.local(real(2), t0 + 10_000)
        dev.playing = true
        var once = true
        dev.dav.beforePut = { if (once && it.endsWith("Game.srm")) { once = false; dev.remote(real(7), t0 + 11_000) } }
        val report = dev.done(dev.sync.pushSnapshot(dev.game))
        assertTrue(report.pushed.isEmpty() && report.conflicts.isEmpty())
        assertEquals(real(7), dev.remoteText())
        assertEquals(real(2), dev.localText())
        dev.playing = false
        assertEquals(1, dev.done(dev.sync.syncGame(dev.game)).conflicts.size)
    }

    @Test fun st9ASnapshotNeverSendsAWorkingCopy() {
        val dev = Device()
        dev.establish(real(1))
        dev.folder.remove(dev.localPath())
        File(dev.locator.map.getValue(dev.game.uri).privateDir, "Game.srm").writeText(real(5))
        dev.playing = true
        val report = dev.done(dev.sync.pushSnapshot(dev.game))
        assertTrue(report.pushed.isEmpty())
        assertEquals(1, report.errors.size)
        assertEquals(real(1), dev.remoteText())
        assertTrue(dev.sync.isUnsent(dev.game))
    }

    @Test fun st9ASnapshotRespectsTheFirstSyncAPauseAndAnAccountChange() {
        val dev = Device()
        dev.local(real(1))
        assertEquals(SyncOutcome.NotStarted, dev.sync.pushSnapshot(dev.game))
        assertNull(dev.remoteText())
        dev.done(dev.syncAll(confirmed = true))
        dev.local(real(2))
        dev.pausedSet.add("${dev.game.core}/${dev.game.saveStem}")
        assertEquals(1, dev.done(dev.sync.pushSnapshot(dev.game)).paused.size)
        dev.pausedSet.clear()
        dev.sync.retire()
        assertEquals(SyncOutcome.NotStarted, dev.sync.pushSnapshot(dev.game))
        assertEquals(real(1), dev.remoteText())
    }

    @Test fun reportNamesTouchedGamesAndTheTypedFailure() {
        val dev = Device()
        val (one, two, three) = syncedThree(dev)
        dev.local("A2", dev.now + 1)
        dev.remote("B2", dev.now + 1, g = two)
        val report = dev.done(dev.syncAll())
        assertEquals(setOf(one, two), report.touched)
        assertNull(report.failure)
        assertFalse(report.gameStarted)
        dev.local("C2", dev.now + 1, g = three)
        for ((method, failure) in listOf("COPY" to DavFailure.Forbidden("x"), "PUT" to DavFailure.Network("x"), "PROPFIND" to DavFailure.ServerError(503))) {
            dev.dav.fail = { m, p -> if (m == method && "Snes9x" in p) failure else null }
            val failed = dev.done(dev.syncAll())
            assertEquals(method, failure, failed.failure)
            assertTrue(method, failed.touched.isEmpty())
        }
        dev.dav.fail = { m, _ -> if (m == "PROPFIND") { dev.playing = true }; null }
        val stopped = dev.done(dev.syncAll().let { if (it == SyncOutcome.GameRunning) error("too early") else it })
        assertTrue(stopped.gameStarted)
        assertNull(stopped.failure)
    }

    @Test fun eventsReportHowEachPushEndedOnce() {
        val dev = Device()
        dev.establish(real(1))
        val ended = ArrayList<Pair<LibraryGame, SyncOutcome?>>()
        val queued = ArrayList<() -> Unit>()
        var mode = SyncMode.AUTOMATIC
        fun events(run: (() -> Unit) -> Unit, now: (LibraryGame) -> LibraryGame? = { it }) = CloudEvents(
            dev.sync, { mode == SyncMode.AUTOMATIC }, run, resolve = now, manual = { mode == SyncMode.MANUAL },
            onPushEnded = { g, o -> ended.add(g to o); throw IllegalStateException("glue") },
        )
        events({ queued.add(it) }).gameExited(dev.game)
        assertTrue(ended.isEmpty())
        queued.removeAt(0)()
        assertTrue(ended.single().second is SyncOutcome.Done)
        events({ throw IllegalStateException("shut down") }).gameExited(dev.game)
        assertEquals(dev.game to null, ended.last())
        events({ it() }, now = { null }).gameExited(dev.game)
        assertEquals(3, ended.size)
        assertNull(ended.last().second)
        // renamed while it waited: the mark is on the name a later run looks for
        val renamed = dev.game.copy(saveStem = "Game (new)")
        dev.dav.networkDown = true
        events({ it() }, now = { renamed }).gameExited(dev.game)
        assertEquals(renamed, ended.last().first)
        assertTrue(dev.sync.isUnsent(renamed))
        // MANUAL: remembered, nothing queued. OFF: nothing.
        dev.dav.networkDown = false
        dev.done(dev.syncAll())
        assertFalse(dev.sync.isUnsent(dev.game))
        mode = SyncMode.OFF
        events({ queued.add(it) }).gameExited(dev.game)
        assertFalse(dev.sync.isUnsent(dev.game))
        mode = SyncMode.MANUAL
        events({ queued.add(it) }).gameExited(dev.game)
        assertTrue(dev.sync.isUnsent(dev.game))
        assertTrue(queued.isEmpty())
        assertEquals(4, ended.size)
    }

    // -- WP1b review ----------------------------------------------------------------------------

    @Test fun st4AnOpenQuestionIsNotAnsweredByAFailedLookAtTheCloudsState() {
        for (unknown in listOf(StateSides(false, null), null)) {
            val dev = Device()
            dev.establish(real(1))
            dev.local(real(2), t0 + 10_000)
            dev.sides = cloudAhead
            val c = dev.done(dev.syncAll()).conflicts.single()
            dev.sides = unknown
            val report = dev.done(dev.sync.syncGame(dev.game))
            assertTrue(report.pushed.isEmpty())
            assertEquals(real(1), dev.remoteText())
            assertEquals(Side.CLOUD, dev.sync.pendingConflicts().single().stateAhead)
            assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepDevice))
            assertEquals(real(2), dev.remoteText())
        }
    }

    @Test fun st2ASaveDeletedOnBothSidesDoesNotHoldTheStateForGood() {
        val dev = Device()
        dev.establish(real(1))
        dev.folder.remove(dev.localPath())
        assertNotNull(dev.sync.stateHold(dev.game)) // the cloud has it as far as this device knows
        dev.remote("") // an empty file is no copy
        dev.done(dev.syncAll())
        assertNull(dev.sync.stateHold(dev.game))
        dev.remote(real(3), g = dev.game) // and it counts again as soon as it is seen again
        dev.sides = localAhead
        dev.done(dev.syncAll())
        assertNotNull(dev.sync.stateHold(dev.game))
    }

    @Test fun st2AnExtraFileSeenInTheCloudButNotHereHolds() {
        val dev = Device()
        val g = dev.addGame("Slug.neo", "Geolith")
        dev.local(real(1), g = g)
        dev.done(dev.syncAll(confirmed = true))
        assertNull(dev.sync.stateHold(g))
        dev.remote(real(2), t0 + 10_000, g, "nv")
        dev.dav.fail = { m, p -> if (m == "GET" && p.endsWith(".nv")) DavFailure.ServerError(500) else null }
        dev.done(dev.syncAll())
        assertTrue(dev.sync.stateHold(g)!!.contains("(nv)"))
        dev.dav.fail = { _, _ -> null }
        dev.done(dev.syncAll())
        assertNull(dev.sync.stateHold(g))
    }

    @Test fun aRenamedGameLeavesNoUnsentMarkBehind() {
        val dev = Device()
        dev.establish(real(1))
        val renamed = dev.game.copy(saveStem = "Game (new)")
        CloudEvents(dev.sync, { true }, { it() }, resolve = { renamed }).gameExited(dev.game)
        assertFalse(dev.sync.isUnsent(dev.game))
        // a second eject under the old name is still waiting: its mark stays until that push has run
        dev.sync.exitPushQueued(dev.game)
        CloudEvents(dev.sync, { true }, { it() }, resolve = { renamed }).gameExited(dev.game)
        assertTrue(dev.sync.isUnsent(dev.game))
    }

    // ---------------------------------------------------------------------------------------
    // Turnkey review: H1, an old private copy never goes up by itself
    // ---------------------------------------------------------------------------------------

    private fun Device.private(text: String, g: LibraryGame = game, ext: String = "srm") =
        File(locator.map.getValue(g.uri).privateDir, "${g.saveStem}.$ext").writeText(text)

    private fun Device.mirror(text: String, g: LibraryGame = game) =
        index.update(g.primaryKey) { it.copy(mirrorSha = sha256Hex(text.toByteArray())) }

    /** Save 1 was played here; save 2 came from the other device and is what both sides have now. */
    private fun pulledButNotPlayed(): Device = Device().also { dev ->
        dev.establish(real(1))
        dev.private(real(1))
        dev.remote(real(2), t0 + 10_000)
        assertEquals(listOf(dev.game.primaryKey), dev.done(dev.syncAll()).pulled)
        dev.mirror(real(2))
        dev.dav.clearLog()
    }

    @Test fun h1AMissingOrEmptyFolderSaveNeverSendsTheOldPrivateCopy() {
        for (empty in listOf(false, true)) {
            val dev = pulledButNotPlayed()
            if (empty) dev.local("", t0 + 20_000) else dev.folder.remove(dev.localPath())
            val report = dev.done(dev.syncAll())
            assertTrue(report.pushed.isEmpty())
            assertEquals(ConflictReason.OLD_COPY, report.conflicts.single().reason)
            assertEquals(real(2), dev.remoteText())
            // the answer still works: the cloud's comes back
            assertEquals(ResolveResult.Done, dev.sync.resolve(report.conflicts.single(), Resolution.KeepCloud))
            assertEquals(real(2), dev.localText())
            assertTrue(dev.done(dev.syncAll()).conflicts.isEmpty())
            dev.dav.assertSafe()
        }
    }

    @Test fun h1TheOldCopyCanStillBeChosen() {
        val dev = pulledButNotPlayed()
        dev.folder.remove(dev.localPath())
        val c = dev.done(dev.syncAll()).conflicts.single()
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepDevice))
        assertEquals(real(1), dev.remoteText())
        assertTrue(real(2) in dev.versions())
    }

    @Test fun h1AnOldCopyMovedIntoANewFolderAsksToo() {
        val dev = pulledButNotPlayed()
        dev.local(real(1), t0 + 20_000) // the new folder was filled from slot.'s own storage
        val report = dev.done(dev.syncAll())
        assertTrue(report.pushed.isEmpty())
        assertEquals(ConflictReason.OLD_COPY, report.conflicts.single().reason)
        assertEquals(real(2), dev.remoteText())
    }

    @Test fun h1WhatWasPlayedOrChangedHereStillGoesUp() {
        val played = pulledButNotPlayed()
        played.private(real(3))
        played.local(real(3), t0 + 20_000)
        played.sync.noteUnsent(played.game) // asleep, then slot was ended: no eject, so no mirror
        assertEquals(1, played.done(played.syncAll()).pushed.size)
        val lost = pulledButNotPlayed()
        lost.private(real(3))
        lost.mirror(real(3))
        lost.sync.noteUnsent(lost.game)
        lost.folder.remove(lost.localPath()) // slot knows that its own copy is the latest
        assertEquals(1, lost.done(lost.syncAll()).pushed.size)
        val other = pulledButNotPlayed()
        other.local(real(4), t0 + 20_000) // another emulator, or Syncthing
        assertEquals(1, other.done(other.syncAll()).pushed.size)
    }

    /** [game] saves in another folder now: that of its ROM's other copy, or of a ROM folder that comes first. */
    private fun Device.moveHome(kind: SaveLocationKind = SaveLocationKind.WITH_ROMS): MemorySaveStore {
        val was = locator.map.getValue(game.uri)
        return MemorySaveStore(t0).also { locator.map[game.uri] = SaveLocation(it, was.coreDir, was.privateDir, kind) }
    }

    /** Save 2 is on both sides; [played]: it was made here, else it came from the other device. */
    private fun withSave2(played: Boolean): Device = if (!played) pulledButNotPlayed() else Device(kind = SaveLocationKind.WITH_ROMS).also {
        it.establish(real(2))
        it.private(real(2))
        it.mirror(real(2))
    }

    @Test fun m1AnOlderSaveInTheNextFolderNeverGoesUpByItself() {
        for (played in listOf(true, false)) for (full in listOf(true, false)) for (unsent in listOf(true, false)) {
            val dev = withSave2(played)
            dev.moveHome().put(dev.localPath(), real(1).toByteArray(), t0 - 50_000)
            if (unsent) dev.sync.noteUnsent(dev.game)
            dev.restart()
            val report = dev.done(if (full) dev.syncAll() else dev.sync.syncGame(dev.game))
            assertTrue("$played $full $unsent", report.pushed.isEmpty())
            assertEquals(ConflictReason.OLD_COPY, report.conflicts.single().reason)
            assertEquals(real(2), dev.remoteText())
            assertTrue(dev.done(dev.syncAll()).pushed.isEmpty()) // nor at the next one
            // The cloud's is taken: from then on this folder is the synced one.
            assertEquals(ResolveResult.Done, dev.sync.resolve(dev.sync.pendingConflicts().single(), Resolution.KeepCloud))
            val here = dev.locator.map.getValue(dev.game.uri).store as MemorySaveStore
            assertEquals(real(2), String(here.bytes(dev.localPath())!!))
            here.put(dev.localPath(), real(4).toByteArray(), t0 + 60_000)
            assertEquals(1, dev.done(dev.syncAll()).pushed.size)
            dev.dav.assertSafe()
        }
    }

    @Test fun m1TheOlderSaveOfTheNextFolderCanBeChosen() {
        val dev = withSave2(played = true)
        dev.moveHome().put(dev.localPath(), real(1).toByteArray(), t0 - 50_000)
        val c = dev.done(dev.syncAll()).conflicts.single()
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepDevice))
        assertEquals(real(1), dev.remoteText())
        assertTrue(real(2) in dev.versions())
        assertTrue(dev.done(dev.syncAll()).conflicts.isEmpty())
    }

    @Test fun m1ALaunchFromTheNextFoldersOlderSaveAsksAndSoDoesItsEject() {
        val dev = withSave2(played = true)
        val here = dev.moveHome()
        here.put(dev.localPath(), real(1).toByteArray(), t0 - 50_000)
        assertTrue(dev.sync.launchCheck(dev.game, waitForCloud = true) is LaunchCheck.Asks)
        assertTrue(dev.sync.noteLaunchStart(dev.game, restoredLocalCopy = false, declinedCloud = false))
        dev.private(real(5))
        here.put(dev.localPath(), real(5).toByteArray(), t0 + 50_000)
        dev.mirror(real(5))
        dev.sync.noteUnsent(dev.game)
        assertTrue(dev.done(dev.sync.syncGame(dev.game)).pushed.isEmpty())
        assertEquals(real(2), dev.remoteText())
    }

    @Test fun m1WhatWasPlayedInTheNewFolderGoesUp() {
        val dev = withSave2(played = true)
        val here = dev.moveHome()
        dev.private(real(3))
        here.put(dev.localPath(), real(3).toByteArray(), t0 + 20_000)
        dev.mirror(real(3))
        dev.sync.noteUnsent(dev.game)
        assertEquals(1, dev.done(dev.syncAll()).pushed.size)
        assertEquals(real(3), dev.remoteText())
    }

    @Test fun m1TheSameSaveInTheNewFolderIsNoQuestionAndMakesItTheSyncedOne() {
        val dev = withSave2(played = true)
        val here = dev.moveHome()
        here.put(dev.localPath(), real(2).toByteArray(), t0)
        val report = dev.done(dev.syncAll())
        assertTrue(report.conflicts.isEmpty() && report.pushed.isEmpty() && report.recorded.isEmpty())
        dev.restart()
        here.put(dev.localPath(), real(4).toByteArray(), t0 + 20_000) // another emulator
        assertEquals(1, dev.done(dev.syncAll()).pushed.size)
    }

    @Test fun m1ABaseFrom320WithNoKnownFolderAsksOnlyWhenTheHomeCanHaveMoved() {
        for ((kind, asks) in listOf(SaveLocationKind.WITH_ROMS to true, SaveLocationKind.FOLDER to false)) {
            val dev = Device(kind = kind)
            dev.establish(real(2))
            dev.indexFile.writeText(dev.indexFile.readLines().filter { !it.startsWith("#root") }.joinToString("\n", postfix = "\n"))
            dev.index = SaveIndex.open(dev.indexFile) { null } // slot. never saw the game in a folder
            dev.restart()
            dev.local(real(1), t0 + 20_000)
            val report = dev.done(dev.syncAll())
            assertEquals("$kind", asks, report.conflicts.isNotEmpty())
            assertEquals("$kind", if (asks) real(2) else real(1), dev.remoteText())
        }
    }

    @Test fun m1TheExtraFilesOfTheNextFolderAskToo() {
        for ((core, file, ext) in listOf(Triple("Geolith", "Fight.neo", "nv"),
            Triple("Geolith", "Fight.neo", "mcr"), Triple("Beetle NeoPop", "Pocket.ngp", "flash"), Triple("RACE", "Pocket.ngp", "ngf"))) {
            val dev = Device(kind = SaveLocationKind.WITH_ROMS)
            val g = dev.addGame(file, core)
            dev.local("new $ext", t0, g, ext)
            dev.done(dev.syncAll(confirmed = true))
            val here = MemorySaveStore(t0)
            dev.locator.map[g.uri] = SaveLocation(here, core, tmp.newFolder(), SaveLocationKind.WITH_ROMS)
            here.put(dev.localPath(g, ext), "old $ext".toByteArray(), t0 - 50_000)
            val report = dev.done(dev.syncAll())
            assertTrue(ext, report.pushed.isEmpty())
            assertEquals(ext, ConflictReason.OLD_COPY, report.conflicts.single().reason)
            // Started from it all the same: what comes of it asks as well.
            dev.sync.noteLaunchStart(g, restoredLocalCopy = false, declinedCloud = false)
            here.put(dev.localPath(g, ext), "old $ext, played".toByteArray(), t0 + 50_000)
            dev.index.update(g.key(ext)) { it.copy(mirrorSha = sha256Hex("old $ext, played".toByteArray())) }
            dev.sync.noteUnsent(g)
            repeat(2) { assertTrue(ext, dev.done(dev.sync.syncGame(g)).pushed.isEmpty()) }
            assertEquals("new $ext", dev.remoteText(g, ext))
        }
    }

    /** What an eject leaves: the save in slot.'s own storage, in the folder [here] and in the mirror, not sent yet. */
    private fun Device.eject(here: MemorySaveStore, text: String, ext: String = "srm") {
        private(text, ext = ext)
        here.put(localPath(ext = ext), text.toByteArray(), t0 + 50_000)
        index.update(game.key(ext)) { it.copy(mirrorSha = sha256Hex(text.toByteArray())) }
        sync.noteUnsent(game)
    }

    /** Share Core Saves, a paused game or a failed copy: the launch is not looked at, only noted. */
    @Test fun m1ALaunchThatIsNotLookedAtFromTheNextFoldersOlderSaveAsksAtItsEject() {
        for (unsent in listOf(false, true)) for (paused in listOf(false, true)) {
            val dev = withSave2(played = true)
            val here = dev.moveHome()
            here.put(dev.localPath(), real(1).toByteArray(), t0 - 50_000)
            if (unsent) dev.sync.noteUnsent(dev.game)
            if (paused) dev.pausedSet.add("mGBA/Game")
            dev.dav.clearLog()
            assertTrue(dev.sync.noteOtherFolder(dev.game))
            assertTrue(dev.dav.methods().isEmpty() && dev.sync.pendingConflicts().isEmpty())
            dev.pausedSet.clear()
            dev.eject(here, real(5))
            dev.restart()
            repeat(2) {
                val report = dev.done(dev.sync.syncGame(dev.game))
                assertTrue(report.pushed.isEmpty())
                assertEquals(ConflictReason.FRESH_START, report.conflicts.single().reason)
            }
            assertEquals(real(2), dev.remoteText())
            assertEquals(ResolveResult.Done, dev.sync.resolve(dev.sync.pendingConflicts().single(), Resolution.KeepDevice))
            assertEquals(real(5), dev.remoteText())
            // Answered: this folder is the synced one, and the next launch and eject ask nothing.
            assertFalse(dev.sync.noteOtherFolder(dev.game))
            dev.eject(here, real(6))
            assertEquals(1, dev.done(dev.sync.syncGame(dev.game)).pushed.size)
        }
    }

    @Test fun m1ALaunchThatIsNotLookedAtIsNotNotedWithoutAnOlderSaveOfAnotherFolder() {
        val same = withSave2(played = true) // the same folder, changed by another emulator
        same.local(real(4), t0 + 20_000)
        assertFalse(same.sync.noteOtherFolder(same.game))
        val gone = withSave2(played = true) // no save under this core's name: the other core can have it
        gone.moveHome()
        assertFalse(gone.sync.noteOtherFolder(gone.game))
        val synced = withSave2(played = true)
        synced.moveHome().put(synced.localPath(), real(2).toByteArray(), t0)
        assertFalse(synced.sync.noteOtherFolder(synced.game))
        val played = withSave2(played = true) // played there already and not sent yet
        played.eject(played.moveHome(), real(3))
        assertFalse(played.sync.noteOtherFolder(played.game))
        val never = Device(kind = SaveLocationKind.WITH_ROMS)
        never.moveHome().put(never.localPath(), real(1).toByteArray(), t0)
        assertFalse(never.sync.noteOtherFolder(never.game))
        for (d in listOf(same, gone, synced, played, never)) assertFalse(d.sync.isFresh(d.game))
    }

    @Test fun m1APausedGamesExtraFileOfTheNextFolderAsksAfterItsEject() {
        val dev = Device(kind = SaveLocationKind.WITH_ROMS)
        val g = dev.addGame("Fight.neo", "Geolith")
        dev.local("new nv", t0, g, "nv")
        dev.done(dev.syncAll(confirmed = true))
        val here = MemorySaveStore(t0)
        dev.locator.map[g.uri] = SaveLocation(here, "Geolith", tmp.newFolder(), SaveLocationKind.WITH_ROMS)
        here.put(dev.localPath(g, "nv"), "old nv".toByteArray(), t0 - 50_000)
        dev.sync.noteOtherFolder(g)
        here.put(dev.localPath(g, "nv"), "old nv, played".toByteArray(), t0 + 50_000)
        dev.index.update(g.key("nv")) { it.copy(mirrorSha = sha256Hex("old nv, played".toByteArray())) }
        dev.sync.noteUnsent(g)
        assertTrue(dev.done(dev.sync.syncGame(g)).pushed.isEmpty())
        assertEquals("new nv", dev.remoteText(g, "nv"))
    }

    /** Save 2 and clock 2 are synced; the next folder has save 1 and clock 1. */
    private fun withClocks(): Pair<Device, MemorySaveStore> {
        val dev = Device(kind = SaveLocationKind.WITH_ROMS)
        dev.local("clock 2", t0, ext = "rtc")
        dev.establish(real(2))
        dev.private(real(2))
        dev.private("clock 2", ext = "rtc")
        dev.mirror(real(2))
        val here = dev.moveHome()
        here.put(dev.localPath(), real(1).toByteArray(), t0 - 50_000)
        here.put(dev.localPath(ext = "rtc"), "clock 1".toByteArray(), t0 - 50_000)
        return dev to here
    }

    private fun Device.question(ext: String) = sync.pendingConflicts().single { it.key.ext == ext }

    @Test fun m1TheCloudsSaveBringsItsClock() {
        for (looked in listOf(true, false)) for (both in listOf(false, true)) {
            val (dev, here) = withClocks()
            if (looked) dev.sync.noteLaunchStart(dev.game, false, false) else dev.sync.noteOtherFolder(dev.game)
            dev.eject(here, real(5))
            dev.eject(here, "clock 5", "rtc")
            assertEquals(listOf("srm"), dev.done(dev.sync.syncGame(dev.game)).conflicts.map { it.key.ext })
            val answer = if (both) Resolution.KeepBoth(Side.CLOUD) else Resolution.KeepCloud
            assertEquals(ResolveResult.Done, dev.sync.resolve(dev.question("srm"), answer))
            assertEquals(real(2), String(here.bytes(dev.localPath())!!))
            assertEquals("clock 2", String(here.bytes(dev.localPath(ext = "rtc"))!!))
            assertTrue(dev.sync.pendingConflicts().isEmpty())
            assertFalse(dev.sync.isFresh(dev.game) || dev.sync.isUnsent(dev.game))
            assertTrue(dev.done(dev.syncAll()).pushed.isEmpty())
            assertEquals("clock 2", dev.remoteText(ext = "rtc"))
            assertEquals(both, "clock 5" in dev.versions())
            // Nothing is lost: the clock of the session is in Save Backups with its save.
            assertTrue(dev.backups.list(dev.game).any { b -> dev.backups.read(b.id)!!["rtc"]?.let { String(it) } == "clock 5" })
            dev.dav.assertSafe()
        }
    }

    @Test fun m1TheClockComesAlongAlsoWhenOnlyTheSaveWasAskedAboutBeforeTheStart() {
        val (dev, here) = withClocks()
        val c = (dev.sync.launchCheck(dev.game, waitForCloud = true) as LaunchCheck.Asks).conflicts.single()
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepCloud))
        assertEquals("clock 2", String(here.bytes(dev.localPath(ext = "rtc"))!!))
    }

    @Test fun m1AClockThatCantBeLookedAtLeavesTheQuestionOpen() {
        val (dev, here) = withClocks()
        dev.done(dev.syncAll())
        dev.dav.fail = { _, p -> if (p.endsWith("Game.rtc")) DavFailure.ServerError(500) else null }
        assertTrue(dev.sync.resolve(dev.question("srm"), Resolution.KeepCloud) is ResolveResult.Failed)
        assertEquals(real(1), String(here.bytes(dev.localPath())!!))
        assertEquals(1, dev.sync.pendingConflicts().size)
        dev.dav.fail = { _, _ -> null }
        assertEquals(ResolveResult.Done, dev.sync.resolve(dev.question("srm"), Resolution.KeepCloud))
    }

    @Test fun h1ALaunchFromTheOldCopyIsMarkedSoItsUploadAsks() {
        val dev = pulledButNotPlayed()
        dev.folder.remove(dev.localPath())
        assertTrue(dev.sync.noteLaunchStart(dev.game, restoredLocalCopy = false, declinedCloud = false))
        dev.private(real(5))
        dev.local(real(5), t0 + 50_000)
        dev.mirror(real(5))
        dev.sync.noteUnsent(dev.game)
        assertEquals(ConflictReason.FRESH_START, dev.done(dev.sync.syncGame(dev.game)).conflicts.single().reason)
        assertEquals(real(2), dev.remoteText())
    }

    @Test fun h1ADownloadOfAnExtraDoesNotPutTheOldCopyInTheFolder() {
        val dev = Device()
        dev.local(real(1), t0)
        dev.local("clock 1", t0, ext = "rtc")
        dev.done(dev.syncAll(confirmed = true))
        dev.private(real(9))
        dev.folder.remove(dev.localPath())
        dev.remote("clock 2", t0 + 10_000, ext = "rtc")
        val report = dev.done(dev.syncAll())
        assertTrue(report.pushed.isEmpty() && report.pulled.isEmpty())
        assertNull(dev.localText())
        assertEquals(real(1), dev.remoteText())
    }

    @Test fun h1ASaveFolderThatCantBeOpenedIsAnErrorNotNothingToDo() {
        val dev = Device()
        dev.establish(real(1))
        dev.locator.map.remove(dev.game.uri)
        val report = dev.done(dev.syncAll())
        assertEquals(1, report.errors.size)
        assertTrue(report.pushed.isEmpty())
    }

    // ---------------------------------------------------------------------------------------
    // Turnkey review: H6, no launch on one of two saves without a word
    // ---------------------------------------------------------------------------------------

    @Test fun h6ALaunchWithBothSidesChangedAsksFirstAndTheQuestionIsThere() {
        val dev = Device()
        dev.establish(real(1))
        dev.local(real(2), t0 + 10_000)
        dev.remote(real(3), t0 + 20_000)
        val check = dev.sync.launchCheck(dev.game, waitForCloud = true)
        val c = (check as LaunchCheck.Asks).conflicts.single()
        assertEquals(listOf(c), dev.sync.questionsOf(dev.game))
        assertEquals(real(2), dev.localText())
        assertEquals(real(3), dev.remoteText())
        assertTrue(dev.dav.methods().none { it == "PUT" || it == "COPY" })
        // back on the shelf the answer works at once
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepCloud))
        assertEquals(real(3), dev.localText())
        assertTrue(dev.sync.questionsOf(dev.game).isEmpty())
        dev.dav.assertSafe()
    }

    @Test fun h6BothChangedToTheSameSaveJustLaunches() {
        val dev = Device()
        dev.establish(real(1))
        dev.local(real(2), t0 + 10_000)
        dev.remote(real(2), t0 + 20_000)
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = true))
        assertTrue(dev.sync.questionsOf(dev.game).isEmpty())
    }

    /** The game is started again while the upload of its own eject is just ending: that is no second version. */
    @Test fun h6AQuickRelaunchDuringTheOwnUploadDoesNotAsk() {
        for (style in listOf(FakeWebDav.EtagStyle.SHA256, FakeWebDav.EtagStyle.OPAQUE)) {
            val dev = Device(dav = FakeWebDav(t0, style))
            dev.establish(real(1))
            dev.local(real(2), t0 + 10_000)
            val stored = java.util.concurrent.CountDownLatch(1)
            val go = java.util.concurrent.CountDownLatch(1)
            dev.dav.lost = { method, path ->
                if (method == "PUT" && path == dev.remotePath()) {
                    stored.countDown()
                    go.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
                null
            }
            val upload = kotlin.concurrent.thread { dev.sync.syncGame(dev.game) }
            assertTrue(stored.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val check = dev.sync.launchCheck(dev.game, waitForCloud = true)
            go.countDown()
            upload.join()
            // Without a sha in the ETag it can't be told apart in time: "not checked", never "two versions".
            assertEquals(if (style == FakeWebDav.EtagStyle.SHA256) LaunchCheck.Proceed else LaunchCheck.NotChecked(NotCheckedWhy.BUSY), check)
            assertTrue(dev.sync.questionsOf(dev.game).isEmpty())
            assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(dev.game, waitForCloud = true))
        }
    }

    // -- M4 and H1: the save folder has only the beginning of slot.'s own save ---------------------------------

    @Test fun m4HalfASaveInTheFolderIsNeverSent() {
        val dev = Device()
        dev.establish(real(1))
        dev.private(real(2))
        dev.local(real(2).dropLast(3), t0 + 20_000) // the power went during the copy
        val report = dev.done(dev.syncAll())
        assertTrue(report.pushed.isEmpty())
        val c = report.conflicts.single()
        assertEquals(ConflictReason.OLD_COPY, c.reason)
        assertEquals(real(1), dev.remoteText())
        // KEEP THIS DEVICE sends the whole one
        assertEquals(ResolveResult.Done, dev.sync.resolve(c, Resolution.KeepDevice))
        assertEquals(real(2), dev.remoteText())
        assertTrue(dev.done(dev.syncAll()).conflicts.isEmpty())
        dev.dav.assertSafe()
    }

    @Test fun m4AShorterSaveThatASyncOrARestorePutThereIsWhole() {
        val short = real(2).dropLast(3)
        for (restored in listOf(false, true)) {
            val dev = Device()
            dev.establish(if (restored) real(1) else short)
            dev.private(real(2))
            dev.local(short, t0 + 20_000)
            if (restored) dev.mirror(short)
            val report = dev.done(dev.syncAll())
            assertTrue(report.conflicts.none { ConflictReason.OLD_COPY == it.reason || ConflictReason.OLD_COPY in it.notes })
            assertEquals(short, dev.localText())
            if (!restored) assertEquals(short, dev.remoteText())
        }
    }

    @Test fun h6TwoSavesThatWereNeverSyncedAskToo() {
        val dev = Device()
        dev.establish(real(1))
        val other = dev.addGame("Other.gba", "mGBA")
        dev.local(real(4), g = other)
        assertEquals(LaunchCheck.Proceed, dev.sync.launchCheck(other, waitForCloud = true))
        dev.remote(real(5), g = other)
        val check = dev.sync.launchCheck(other, waitForCloud = true)
        assertEquals(ConflictReason.NEVER_SYNCED, (check as LaunchCheck.Asks).conflicts.single().reason)
    }

    @Test fun h6ALaunchFromAnOldCopySaysSo() {
        val dev = pulledButNotPlayed()
        dev.folder.remove(dev.localPath())
        val check = dev.sync.launchCheck(dev.game, waitForCloud = true)
        assertEquals(ConflictReason.OLD_COPY, (check as LaunchCheck.Asks).conflicts.single().reason)
        assertEquals(real(2), dev.remoteText())
    }

    @Test fun h6AServerThatDropsOutMeanwhileStillAsks() {
        val dev = Device()
        dev.establish(real(1))
        dev.local(real(2), t0 + 10_000)
        dev.remote(real(3), t0 + 20_000)
        dev.dav.fail = { m, _ -> if (m == "GET") DavFailure.Network("gone") else null }
        assertEquals(LaunchCheck.Asks(emptyList()), dev.sync.launchCheck(dev.game, waitForCloud = true))
    }

    // ---------------------------------------------------------------------------------------
    // Turnkey review: H4, a run cut off in its last request is not a good run
    // ---------------------------------------------------------------------------------------

    private fun cutAt(d: Device, control: RunControl, method: String) {
        d.dav.fail = { m, p -> if (m == method && p.endsWith(".srm")) { control.cancelAll(); DavFailure.Network("cut") } else null }
    }

    @Test fun h4TheLastDownloadCutOffIsAStoppedRun() {
        val d = Device()
        d.establish(real(1))
        d.remote(real(2), t0 + 10_000)
        val control = RunControl()
        cutAt(d, control, "GET")
        for (light in listOf(false, true)) {
            val machine = CloudStatusMachine { 10_000L }
            val outcome = control.run(0) {
                machine.tracked({ null }) { if (light) d.sync.syncChanged(d.library()) else d.syncAll() }
            }
            val report = d.done(outcome)
            assertEquals(CancelToken.Reason.CANCELLED, report.stopped)
            assertEquals(1, report.left)
            assertTrue(report.errors.isEmpty())
            assertFalse(AutoResults.of(outcome, true) == AutoSyncPolicy.Result.OK)
            assertEquals(real(1), d.localText())
        }
    }

    @Test fun h4TheTimeLimitInTheLastRequestIsPartial() {
        val d = Device()
        d.establish(real(1))
        d.remote(real(2), t0 + 10_000)
        var ns = 0L
        val control = RunControl { ns }
        d.dav.fail = { m, _ -> if (m == "GET") { ns += 60_000_000_000L; DavFailure.Network("cut") } else null }
        val outcome = control.run(30_000) { d.syncAll() }
        assertEquals(CancelToken.Reason.TIMED_OUT, d.done(outcome).stopped)
        assertEquals(AutoSyncPolicy.Result.PARTIAL, AutoResults.of(outcome, true))
    }

    @Test fun h4AnEjectUploadCutOffIsNotSentAndNotDone() {
        val d = Device()
        d.establish(real(1))
        d.local(real(2), t0 + 10_000)
        d.sync.noteUnsent(d.game)
        val control = RunControl()
        cutAt(d, control, "PUT")
        val outcome = control.run(0) { d.sync.syncGame(d.game) }
        assertEquals(CancelToken.Reason.CANCELLED, d.done(outcome).stopped)
        assertTrue(d.sync.isUnsent(d.game))
    }

    /** Turnkey review: M8, a launch check says which failure it was. */
    @Test fun m8AnUncheckedLaunchKeepsItsFailure() {
        for (f in listOf(DavFailure.Tls("expired"), DavFailure.Network("dns", unresolved = true), DavFailure.Unauthorized())) {
            val dev = Device()
            dev.establish(real(1))
            dev.dav.fail = { _, _ -> f }
            assertEquals(f, (dev.sync.launchCheck(dev.game, waitForCloud = true) as LaunchCheck.NotChecked).failure)
        }
        val tls = CloudPages.uncheckedSentence(null, DavFailure.Tls("expired"))
        assertFalse(tls, tls.contains("Tailscale isn't") || tls.contains("PC may be off") || tls == CloudPages.BUSY_SENTENCE)
        assertEquals(Reach.sentence(ReachCause.TAILSCALE_DOWN), CloudPages.uncheckedSentence(ReachCause.TAILSCALE_DOWN, DavFailure.Network("x")))
    }

    /** Turnkey review: M3, an eject upload that throws is a failure that is tried again, not "nothing to do". */
    @Test fun m3AnEjectUploadThatThrowsIsAFailure() {
        val dev = Device()
        dev.establish(real(1))
        dev.local(real(2), t0 + 10_000)
        val ended = ArrayList<SyncOutcome?>()
        for (inPause in listOf(true, false)) {
            CloudEvents(dev.sync, { true }, { it() },
                paused = { if (inPause) throw IllegalStateException("prefs") else false },
                resolve = { if (inPause) it else throw IllegalStateException("library") },
                onPushEnded = { _, o -> ended.add(o) }).gameExited(dev.game)
        }
        assertEquals(2, ended.size)
        for (o in ended) assertEquals(AutoSyncPolicy.Result.FAILED, AutoResults.of(o, true))
        assertTrue(dev.sync.isUnsent(dev.game))
        assertEquals(real(1), dev.remoteText())
    }
}
