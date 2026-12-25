package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.NoSaveEvents
import fyi.slot.konkr.saves.SaveBackups
import fyi.slot.konkr.saves.SaveIndex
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
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The trace of the eject state (SPEC T7, E1 to E21): two devices, each with its real saves engine and its real states
 * engine, on one server. In every row B ends at A's moment, or gets a result that is shown.
 */
class CloudStatesTraceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val t0 = 1_800_000_000_000L

    /** Time of the server and of every device. */
    private var now = t0

    private fun tick(ms: Long = 60_000L) {
        now += ms
        dav.now = now
    }

    private lateinit var dav: FakeWebDav

    private val game = testGame("Zelda.gba", "mGBA")
    private val other = testGame("Metroid.gba", "mGBA")

    /** Each row runs on the owner's kind of server (the ETag is the content's sha) and on one with opaque ETags. */
    private fun rows(block: () -> Unit) {
        for (style in listOf(FakeWebDav.EtagStyle.SHA256, FakeWebDav.EtagStyle.OPAQUE)) {
            now = t0
            dav = FakeWebDav(t0, style)
            try {
                block()
            } catch (e: Throwable) {
                throw AssertionError("$style: ${e.message}\n${dav.requests.takeLast(30).joinToString("\n")}", e)
            }
            assertTrue(dav.requests.none { it.startsWith("DELETE") || it.startsWith("MOVE") })
            // Nothing is written without a condition; _states has no _versions copies.
            assertEquals(emptyList<String>(), dav.violations.filter { "_states/" !in it || "unconditional" in it })
        }
    }

    private inner class Device(val name: String, val games: List<LibraryGame> = listOf(game), val tag: String? = null) : LocalStates {
        val folder = MemorySaveStore(t0)
        val locator = FakeLocator()
        val states = HashMap<String, Pair<ByteArray, Long>>()
        val backups = ArrayList<String>()
        var discNow: Int? = null
        var rom: String? = null
        var playing = false
        var manual = false
        /** Sync Save States. */
        var statesOn = true
        var firstDone: Boolean? = true
        private val dir = tmp.newFolder()
        private val indexFile = File(dir, "index.tsv")
        private val marks = File(dir, "marks.tsv")
        var account = "acct"
        var cores: List<String> = emptyList()
        /** This device's own network. */
        var online = true
        lateinit var sync: CloudSync
        lateinit var engine: CloudStates
        lateinit var stateIndex: StateIndex

        init {
            for (g in games) locator.map[g.uri] = SaveLocation(folder, g.core, tmp.newFolder(), SaveLocationKind.FOLDER)
            restart()
        }

        /** slot was killed and starts again. */
        fun restart() {
            val mine = object : WebDavApi by dav {
                private fun <T> up(r: () -> DavResult<T>): DavResult<T> = if (online) r() else DavFailure.Network("offline")
                override fun options() = up { dav.options() }
                override fun propfind(path: String, depth: Int) = up { dav.propfind(path, depth) }
                override fun stat(path: String) = up { dav.stat(path) }
                override fun head(path: String) = up { dav.head(path) }
                override fun get(path: String, maxBytes: Int) = up { dav.get(path, maxBytes) }
                override fun put(path: String, bytes: ByteArray, condition: PutCondition) = up { dav.put(path, bytes, condition) }
                override fun copy(from: String, to: String, overwrite: Boolean) = up { dav.copy(from, to, overwrite) }
                override fun mkcol(path: String) = up { dav.mkcol(path) }
                override fun mkdirs(path: String) = up { dav.mkdirs(path) }
                override fun getToFile(path: String, dest: File, maxBytes: Long) = up { dav.getToFile(path, dest, maxBytes) }
                override fun putFile(path: String, src: File, condition: PutCondition) = up { dav.putFile(path, src, condition) }
                override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
            }
            val saveBackups = SaveBackups(MemorySaveStore(t0), locator) { now }
            sync = CloudSync(
                mine, SaveIndex.open(indexFile), locator, saveBackups, SaveRestore(saveBackups, locator, NoSaveEvents) { _, _, _ -> },
                MemorySaveStore(t0), deviceName = { name }, isPlaying = { playing }, clock = { now }, marks = CloudMarks(marks),
                manualMode = { manual }, firstSyncDone = { firstDone }, onFirstSync = { firstDone = it },
                stateSides = { g, askServer -> engine.sides(g, askServer) },
            )
            stateIndex = StateIndex(File(dir, "states.tsv"), account)
            engine = CloudStates(
                mine, stateIndex, this, LocalIo.DIRECT, File(dir, "work"), { name }, "3.0.24", isPlaying = { playing },
                enabled = { statesOn }, manualMode = { manual }, savesFirstSync = { sync.isFirstSync() }, clock = { now },
                clockSkewMs = { 0L }, saveHold = { sync.stateHold(it, waitMs = 200) },
                snapshotHold = { sync.stateHold(it, waitMs = 200, gameLoaded = true) }, otherCores = { cores }, deviceTag = { tag }, saveSynced = { sync.saveSynced(it) },
                awake = { now },
            )
        }

        // LocalStates
        private fun k(g: LibraryGame) = "${g.core}/${g.saveStem}"
        override fun stat(game: LibraryGame) = states[k(game)]?.let { LocalStateStat(it.first.size.toLong(), it.second) }
        override fun copyTo(game: LibraryGame, dest: File): Boolean {
            dest.writeBytes((states[k(game)] ?: return false).first)
            return true
        }
        /** This many reads of the save fail (the card is busy). */
        var failReads = 0
        override fun saveSha(game: LibraryGame) = if (failReads > 0) null.also { failReads-- } else StatePairing.saveSha(game.core) { folder.bytes("${game.core}/${game.saveStem}.$it") }
        override fun stateMatchesSave(game: LibraryGame, state: LocalStateStat) =
            state.mtime + 5_000 >= (folder.mtime("${game.core}/${game.saveStem}.srm") ?: 0L)
        override fun install(game: LibraryGame, src: File, sha: String, save: String) {
            states[k(game)]?.let { backups.add(String(it.first)) }
            states[k(game)] = src.readBytes() to now
        }
        override fun disc(game: LibraryGame): Int? = discNow
        override fun setDisc(game: LibraryGame, disc: Int) { discNow = disc }
        override fun knownRomIdentity(game: LibraryGame): String? = rom

        fun state(g: LibraryGame = game) = states[k(g)]?.let { String(it.first) }
        fun save(g: LibraryGame = game) = folder.bytes("${g.core}/${g.saveStem}.srm")?.let { String(it) }

        /** The files an eject or a sleep writes: a save only when the game saved, and the exact moment. */
        fun write(save: String?, state: String, g: LibraryGame = game) {
            if (save != null) folder.put("${g.core}/${g.saveStem}.srm", save.toByteArray(), now)
            states[k(g)] = state.toByteArray() to now
        }

        /** Until slot is stopped by Android: what runs at once at an eject. */
        fun ejectOnly(save: String?, state: String, g: LibraryGame = game, announce: Boolean = true) {
            write(save, state, g)
            playing = false
            engine.noteEject(g, stateWritten = true)
            if (!manual) sync.exitPushQueued(g) else sync.noteUnsent(g)
            if (announce) engine.announce(g)
        }

        fun eject(save: String?, state: String, g: LibraryGame = game): StateReport {
            ejectOnly(save, state, g)
            sync.syncGame(g)
            sync.exitPushFinished(g)
            return engine.pushAfterExit(g, stateWritten = true)
        }

        fun sleep(save: String?, state: String): StateReport {
            write(save, state)
            engine.noteEject(game, stateWritten = true, asleep = true)
            engine.announce(game)
            sync.pushSnapshot(game)
            return engine.pushSnapshot(game)
        }

        /** The light run of a start or a return. */
        fun comeBack(): StateReport {
            val r = sync.syncChanged(LibraryIndex(games))
            assertTrue("$r", r is SyncOutcome.Done)
            return engine.syncChanged(LibraryIndex(games), (r as SyncOutcome.Done).report.touched)
        }

        /** A launch as the glue does it: the save check, the state check, and a newer moment is taken. */
        fun launch(network: Boolean = true, wait: Boolean = true, anyMode: Boolean = false, lockMs: Long = 50L): StateLaunch {
            playing = true
            if (!anyMode) sync.launchCheck(game, wait)
            val r = engine.checkLaunch(game, network, System.nanoTime() + 2_000_000_000L, check = wait, anyMode = anyMode, lockWaitMs = lockMs)
            engine.noteLaunch(game)
            if (r !is StateLaunch.Newer) return r
            return when (val t = engine.takeNewer(r.offer)) {
                is StateTake.NotHere -> t.page
                StateTake.Taken -> r
                is StateTake.Failed -> throw AssertionError(t.message)
            }
        }
    }

    private val statePath = "slot-saves/_states/mGBA/Zelda.state.auto"

    /** Both devices at save S0 and moment T0, everything in sync. */
    private fun pair(): Pair<Device, Device> {
        val a = Device("A")
        val b = Device("B")
        a.eject("S0", "T0")
        assertEquals("T0", dav.text(statePath))
        tick()
        b.comeBack()
        assertEquals("S0", b.save())
        assertEquals("T0", b.state())
        tick()
        return a to b
    }

    // -- Sync Save States off ----------------------------------------------------------------------------------------

    private fun savesOnly(): Pair<Device, Device> {
        val a = Device("A").apply { statesOn = false }
        val b = Device("B").apply { statesOn = false }
        a.eject("S0", "A0")
        tick()
        b.comeBack()
        assertEquals("S0", b.save())
        tick()
        return a to b
    }

    private fun Device.asked() = sync.pendingConflicts().map { it.reason to it.stateAhead }

    private val stateAhead = listOf(ConflictReason.STATE_AHEAD to Side.DEVICE)

    @Test fun withStatesOffPlayFromAStateAloneIsNotSetAsideWithoutAsking() {
        for (relaunch in listOf(false, true)) for (keepCloud in listOf(true, false)) rows {
            val (a, b) = savesOnly()
            a.eject(null, "A1") // played on without saving in the game
            if (relaunch) a.restart()
            tick()
            b.eject("S1", "B1")
            tick()
            if (relaunch) a.launch() else a.comeBack()
            a.playing = false
            assertEquals(stateAhead, a.asked())
            assertEquals("S0", a.save())
            assertEquals("A1", a.state())
            assertEquals(ResolveResult.Done, a.sync.resolve(a.sync.pendingConflicts().single(), if (keepCloud) Resolution.KeepCloud else Resolution.KeepDevice))
            assertEquals(if (keepCloud) "S1" else "S0", a.save())
            // Answered: not again.
            tick()
            a.comeBack()
            assertEquals(emptyList<Any>(), a.asked())
            assertTrue("${dav.requests}", dav.requests.none { "_states" in it })
        }
    }

    @Test fun withStatesOffAnOrdinaryHandOverDoesNotAsk() = rows {
        val (a, b) = savesOnly()
        for (i in 1..3) {
            for ((from, to) in listOf(b to a, a to b)) {
                from.launch()
                if (i == 2) { from.sleep("S$i${from.name}", "asleep $i"); tick() } // saved, slept, played on, ejected
                from.eject(if (i == 2) null else "S$i${from.name}", "T$i${from.name}")
                if (i == 3) from.restart()
                tick()
                if (i == 1) to.comeBack() else { to.launch(); to.playing = false }
                assertEquals("$i ${to.name}", emptyList<Any>(), to.asked())
                assertEquals("S$i${from.name}", to.save())
                tick()
            }
        }
        assertTrue("${dav.requests}", dav.requests.none { "_states" in it })
        assertTrue(a.stateIndex.unsentGames().isEmpty())
    }

    @Test fun withStatesOffPlayOnADownloadedSaveAloneAsksToo() = rows {
        val (a, b) = savesOnly()
        b.launch()
        tick() // played for a while
        b.eject(null, "B1") // never saved here: the save is the cloud's
        tick()
        a.eject("S1", "A1")
        tick()
        b.comeBack()
        assertEquals(stateAhead, b.asked())
        assertEquals("S0", b.save())
    }

    @Test fun withStatesOffTheSleepOfAnEarlierSaveDoesNotHideWhatFollows() = rows {
        val (a, b) = savesOnly()
        a.launch()
        a.sleep(null, "A1") // no new save in this sitting
        tick()
        a.eject(null, "A2")
        tick()
        b.eject("S1", "B1")
        tick()
        a.comeBack()
        assertEquals(stateAhead, a.asked())
    }

    @Test fun withStatesOffAGameThatWasOnlyOpenedAndEjectedDoesNotAsk() {
        for (download in listOf(false, true)) for (slept in listOf(false, true)) rows {
            val (a, b) = savesOnly()
            val (looks, plays) = if (download) b to a else a to b // B's save is the one it downloaded, A's its own
            looks.launch()
            tick(20_000)
            if (slept) { looks.sleep(null, "asleep"); tick(15_000) }
            looks.eject(null, "looked")
            tick()
            plays.eject("S1", "P1")
            tick()
            looks.comeBack()
            assertEquals("$download $slept", emptyList<Any>(), looks.asked())
            assertEquals("S1", looks.save())
        }
    }

    @Test fun withStatesOffALookDoesNotHidePlayFromAStateBeforeIt() = rows {
        val (a, b) = savesOnly()
        a.launch()
        tick(600_000)
        a.eject(null, "A1") // played on without saving
        tick()
        a.launch()
        tick(10_000)
        a.eject(null, "A2") // only looked at: A1's play is still in it
        tick()
        b.eject("S1", "B1")
        tick()
        a.comeBack()
        assertEquals(stateAhead, a.asked())
        assertEquals("A2", a.state())
    }

    @Test fun withStatesOffASittingOfAMinuteOrWithALongPartAfterASleepIsPlay() {
        for (slept in listOf(false, true)) rows {
            val (a, b) = savesOnly()
            a.launch()
            if (slept) { tick(20_000); a.sleep(null, "asleep"); tick(StateLimits.BRIEF_SITTING_MS) } else tick(StateLimits.BRIEF_SITTING_MS)
            a.eject(null, "A1")
            tick()
            b.eject("S1", "B1")
            tick()
            a.comeBack()
            assertEquals("$slept", stateAhead, a.asked())
        }
    }

    @Test fun withStatesOffAnEjectWithoutALaunchOfThisEngineIsNeverALook() = rows {
        val (a, b) = savesOnly()
        a.launch()
        a.restart() // slot was ended and started again with the game's files as they were: nothing is known of the sitting
        a.eject(null, "A1")
        tick()
        b.eject("S1", "B1")
        tick()
        a.comeBack()
        assertEquals(stateAhead, a.asked())
    }

    @Test fun turningTheStatesSyncOffKeepsWhatWasSynced() = rows {
        val (a, b) = pair()
        a.statesOn = false
        b.eject("S1", "T1")
        tick()
        a.comeBack() // its state is the synced one
        assertEquals(emptyList<Any>(), a.asked())
        assertEquals("S1", a.save())
    }

    // -- an announcement of this very device, from before slot was installed again ----------------------------------

    private val tagA = DeviceTag.of("0123456789abcdef", "slot")

    @Test fun anAnnouncementFromBeforeAReinstallIsNotAnotherDevices() = rows {
        val old = Device("Handheld", tag = tagA)
        old.eject("S0", "T0")
        tick()
        old.ejectOnly("S0", "T1") // announced, never sent; then slot is removed
        assertTrue(dav.text("$statePath.next")!!.contains("install=$tagA\n"))
        assertFalse(dav.text("$statePath.meta")!!.contains("install="))
        assertFalse(dav.text("$statePath.next")!!.contains("0123456789abcdef"))
        tick()
        val again = Device("Handheld", tag = tagA) // the same device, everything of slot is gone
        again.comeBack()
        assertTrue(again.engine.owed().announced.isEmpty())
        assertTrue("${again.launch()}", again.launch() is StateLaunch.UpToDate)
        assertEquals("S0", again.save())
        assertEquals("T0", again.state())
        // The others still hear of it, also one with the very same name, and one whose id is not known.
        for (tag in listOf(DeviceTag.of("fedcba9876543210", "slot"), null)) {
            val b = Device("Handheld", tag = tag)
            b.comeBack()
            assertEquals(1, b.engine.owed().announced.size)
            assertEquals(StateLaunch.Missing.ANNOUNCED, (b.launch() as StateLaunch.NotHere).why)
        }
    }

    @Test fun afterAReinstallAnotherDevicesAnnouncementStillCounts() = rows {
        val old = Device("Handheld", tag = tagA)
        old.eject("S0", "T0")
        tick()
        val b = Device("Handheld", tag = DeviceTag.of("fedcba9876543210", "slot"))
        b.comeBack()
        b.ejectOnly("S0", "T5")
        tick()
        val again = Device("Handheld", tag = tagA)
        again.comeBack()
        assertEquals(StateLaunch.Missing.ANNOUNCED, (again.launch() as StateLaunch.NotHere).why)
    }

    @Test fun theDeviceTagIsAHashOfTheIdAndTheApp() {
        assertNull(DeviceTag.of(null, "slot"))
        assertNull(DeviceTag.of(" ", "slot"))
        val t = DeviceTag.of("0123456789abcdef", "slot")!!
        assertEquals(24, t.length)
        assertFalse(t == DeviceTag.of("0123456789abcdef", "slot.diag"))
        assertEquals(t, DeviceTag.read("x=1\n${DeviceTag.line(t)}".toByteArray()))
        assertNull(DeviceTag.read("install=not a tag\n".toByteArray()))
        assertEquals("", DeviceTag.line(null))
    }

    // -- review H2: a state that no eject of this device noted is never tied to a save by its file time ----------

    @Test fun h2ARestoredAutosaveIsNeverSentWithTheSaveOfNow() = rows {
        val (a, b) = pair()
        a.states["mGBA/Zelda"] = "R0".toByteArray() to now // RESTORE AUTOSAVE: an old moment with a fresh file time
        assertTrue(a.engine.syncAll(LibraryIndex(listOf(game)), automatic = true).pushed.isEmpty())
        a.comeBack()
        assertEquals("T0", dav.text(statePath))
        assertEquals("R0", a.state()) // and it stays here
        assertTrue(b.launch() is StateLaunch.UpToDate)
        assertEquals("T0", b.state())
    }

    @Test fun h2ARestoredAutosaveIsNotReplacedByANewerCloudStateWithoutAsking() = rows {
        val (a, b) = pair()
        a.states["mGBA/Zelda"] = "R0".toByteArray() to now
        tick()
        b.eject(null, "T1") // the same save: nothing for the save check to ask
        val r = a.engine.syncAll(LibraryIndex(listOf(game)), automatic = true)
        assertTrue(r.pulled.isEmpty())
        assertEquals(listOf("Zelda"), r.asked)
        assertEquals("R0", a.state())
        assertTrue(a.launch() is StateLaunch.Both)
        a.playing = false
        assertFalse(a.engine.sendable(a.engine.questions().single())) // the page says that it stays here
        // KEEP THIS DEVICE'S: it stays here, but it is still not sent as a moment of this save.
        assertEquals(CloudStates.StateResolve.Done, a.engine.resolveQuestion(game, a.engine.questions().single(), keepCloud = false))
        assertEquals("T1", dav.text(statePath))
        assertTrue(a.engine.syncAll(LibraryIndex(listOf(game)), automatic = true).let { it.pushed.isEmpty() && it.pulled.isEmpty() && it.asked.isEmpty() })
        assertTrue(a.launch() is StateLaunch.UpToDate)
        assertEquals("R0", a.state())
        // Played on from it: that moment goes with the save, and goes up.
        tick()
        a.eject("S9", "T9")
        assertEquals("T9", dav.text(statePath))
    }

    @Test fun h2AStateFromBeforeTheSyncIsNotSentUntilTheNextEject() = rows {
        val a = Device("A")
        a.write("S0", "OLD")
        a.sync.syncAll(LibraryIndex(listOf(game)))
        a.engine.syncAll(LibraryIndex(listOf(game)), automatic = true)
        assertEquals("S0", dav.text("slot-saves/mGBA/Zelda.srm"))
        assertEquals(null, dav.text(statePath))
        assertEquals("OLD", a.state())
        tick()
        a.eject(null, "T1")
        assertEquals("T1", dav.text(statePath))
    }

    @Test fun h2ANewerCloudSaveStillAsksWhenTheStateHereMayBeAhead() = rows {
        val (a, b) = pair()
        a.states["mGBA/Zelda"] = "R0".toByteArray() to now - 60_000 // older than the save, but put back on purpose
        a.engine.noteRestored(game, sha256Hex("R0".toByteArray()))
        tick()
        b.eject("S1", "T1")
        a.comeBack()
        assertEquals("S0", a.save())
        assertEquals("R0", a.state())
        assertTrue(a.sync.pendingConflicts().isNotEmpty())
    }

    // -- review M2: an undo is noted for the state it put back, not for whatever is there later -------------------

    @Test fun m2AnUndoNotedLateDoesNotTouchTheNextEjectsState() = rows {
        val (a, b) = pair()
        b.eject(null, "T1")
        a.comeBack()
        assertEquals("T1", a.state())
        a.states["mGBA/Zelda"] = "T0".toByteArray() to now // UNDO CLOUD STATE
        tick()
        a.ejectOnly(null, "T2")
        a.engine.noteUndone(game, sha256Hex("T0".toByteArray()))
        a.sync.syncGame(game)
        a.sync.exitPushFinished(game)
        a.engine.pushAfterExit(game, stateWritten = true)
        assertEquals("T2", dav.text(statePath))
        assertTrue(b.launch() is StateLaunch.Newer)
        assertEquals("T2", b.state())
    }

    // -- review M11: only the eject itself ties its state to a save ----------------------------------------------

    @Test fun m11AnEjectStateIsNeverTiedToTheSaveThatCameAfterIt() = rows {
        val (a, b) = pair()
        a.failReads = 99
        a.ejectOnly(null, "TA")
        a.failReads = 0
        // B played on and sent its save, not its state yet; it is A's save too by the time A's state has its turn.
        b.write("SB", "TB")
        b.sync.syncGame(game)
        a.folder.put("mGBA/Zelda.srm", "SB".toByteArray(), now)
        a.sync.syncGame(game)
        a.sync.exitPushFinished(game)
        val r = a.engine.pushAfterExit(game, stateWritten = true)
        assertTrue(r.pushed.isEmpty())
        a.engine.syncAll(LibraryIndex(listOf(game)), automatic = true)
        assertEquals("T0", dav.text(statePath))
        assertEquals("TA", a.state())
        // It is not on the server and says so, instead of counting as done.
        assertTrue(StateId("mGBA", "Zelda") in a.engine.owed().unsent)
        assertTrue(b.launch() is StateLaunch.UpToDate)
        assertEquals("TB", b.state())
        b.playing = false
        // The next eject settles it.
        tick()
        a.eject("S2", "T2")
        assertTrue(a.engine.owed().unsent.isEmpty())
        assertEquals("T2", dav.text(statePath))
    }

    @Test fun m11OneFailedReadAtTheEjectIsTriedAgain() = rows {
        val (a, _) = pair()
        a.failReads = 1
        a.eject(null, "TA")
        assertEquals("TA", dav.text(statePath))
    }

    @Test fun e1SleepWithoutAnEjectSendsTheMoment() = rows {
        val (a, b) = pair()
        a.playing = true
        val r = a.sleep("S1", "T1")
        assertEquals("$r ${r.skipped} ${r.errors}", 1, r.pushed.size)
        tick()
        assertTrue(b.launch() is StateLaunch.Newer)
        assertEquals("S1", b.save())
        assertEquals("T1", b.state())
        // B plays on. A comes back with the game still loaded: told at once, and its eject replaces nothing.
        assertNull(a.engine.movedOn(game))
        tick()
        b.eject(null, "T2")
        assertEquals("B", a.engine.movedOn(game)!!.device)
        tick()
        a.eject("S2", "T3")
        assertEquals("T2", dav.text(statePath))
        assertEquals("S1", dav.text("slot-saves/mGBA/Zelda.srm"))
        assertEquals(ConflictReason.STATE_AHEAD, a.sync.pendingConflicts().single().reason)
    }

    /** S1: A comes back with the game loaded, B played on (and saved in the game, or only made a state): EJECT AND USE THAT ONE. */
    @Test fun s1EjectAndUseThatOneTakesTheOthersSaveAndState() = rows {
        for (bSaves in listOf(true, false)) for (aSaves in listOf(true, false)) for (sent in listOf(true, false)) for (byHand in listOf(true, false)) {
            val what = "B saves $bSaves, A saves $aSaves, A's sleep sent $sent, manual $byHand"
            val g = testGame("Zelda $bSaves $aSaves $sent $byHand.gba", "mGBA")
            val a = Device("A", listOf(g))
            val b = Device("B", listOf(g))
            a.eject("S0", "T0", g); tick()
            b.comeBack(); b.playing = true; tick()
            a.manual = byHand
            a.playing = true
            // A goes to sleep in the game; B plays on.
            a.write(if (aSaves) "S1" else null, "T1", g)
            a.engine.noteEject(g, stateWritten = true, asleep = true)
            a.sync.noteUnsent(g)
            if (sent && !byHand) { a.sync.pushSnapshot(g); a.engine.pushSnapshot(g); tick(); b.playing = false; b.comeBack(); b.playing = true }
            tick()
            b.eject(if (bSaves) "S2" else null, "T2", g)
            if (b.sync.pendingConflicts().isNotEmpty()) throw AssertionError("$what: ${b.sync.pendingConflicts()}")
            assertEquals(what, "T2", dav.text("slot-saves/_states/mGBA/${g.saveStem}.state.auto"))
            tick()
            // A is back: both looks need no lock and write nothing.
            val before = dav.requests.size
            val moved = (a.sync.movedOn(g) as DavOk).value
            assertEquals(what, bSaves, moved != null)
            assertEquals(what, "B", a.engine.movedOn(g)!!.device)
            assertTrue(dav.requests.drop(before).none { it.startsWith("PUT") || it.startsWith("COPY") })
            // The eject by itself replaces nothing of B's.
            val cloudSave = dav.text("slot-saves/mGBA/${g.saveStem}.srm")
            a.eject(null, "T1b", g)
            assertEquals(what, cloudSave, dav.text("slot-saves/mGBA/${g.saveStem}.srm"))
            assertEquals(what, "T2", dav.text("slot-saves/_states/mGBA/${g.saveStem}.state.auto"))
            // Then the other one is put in place.
            assertEquals(what, ResolveResult.Done, a.sync.takeCloud(g))
            val (r, answer) = a.engine.takeCloud(g)
            assertEquals("$what $r ${r.errors} ${r.skipped}", CloudStates.StateResolve.Done, answer)
            assertEquals(what, cloudSave, a.save(g))
            assertEquals(what, "T2", a.state(g))
            assertTrue(what, "T1b" in a.backups)
            assertTrue(what, a.sync.pendingConflicts().isEmpty() && a.engine.questions().isEmpty())
            assertFalse(what, a.sync.isUnsent(g))
            // And nothing of A's goes over it later.
            a.sync.syncAll(LibraryIndex(listOf(g)))
            a.engine.syncAll(LibraryIndex(listOf(g)), automatic = false)
            assertEquals(what, cloudSave, dav.text("slot-saves/mGBA/${g.saveStem}.srm"))
            assertEquals(what, "T2", dav.text("slot-saves/_states/mGBA/${g.saveStem}.state.auto"))
        }
    }

    @Test fun e1ASnapshotLeavesNoKeptCopyAndAnythingElseDoes() = rows {
        val (a, _) = pair()
        fun kept() = dav.paths("slot-saves/_states/").filter { ".a-" in it && it.endsWith(".state") }.map { dav.text(it) }.toSet()
        a.playing = true
        a.sleep(null, "T1")
        assertEquals(setOf<String?>("T0"), kept()) // T0 was not a snapshot
        tick()
        a.sleep(null, "T2")
        tick()
        a.eject(null, "T3")
        assertEquals("T3", dav.text(statePath))
        assertEquals(setOf<String?>("T0"), kept())
        tick()
        a.eject(null, "T4")
        assertEquals(setOf<String?>("T0", "T3"), kept())
    }

    @Test fun e1ASnapshotIsUploadOnly() = rows {
        val (a, b) = pair()
        a.playing = true
        b.eject(null, "TB")
        tick()
        val r = a.sleep(null, "T1")
        assertTrue(r.pushed.isEmpty())
        assertEquals("TB", dav.text(statePath))
        assertEquals("T1", a.state())
        assertTrue(a.stateIndex.isUnsent("mGBA", "Zelda")) // the eject asks
        a.engine.pushAfterExit(game, true).let { assertTrue(it.gameStarted) } // still loaded
        a.playing = false
        assertEquals(listOf("Zelda"), a.comeBack().asked)
    }

    @Test fun e2SleepRightAfterTheEjectIsSaidOnTheOtherDevice() = rows {
        val (a, b) = pair()
        a.ejectOnly("S1", "T1") // Android stops slot here
        tick()
        val page = b.launch() as StateLaunch.NotHere
        assertEquals(StateLaunch.Missing.ANNOUNCED, page.why)
        assertEquals("A", page.device)
        assertEquals(now - 60_000, page.madeMs)
        assertEquals(StateLaunch.UpToDate(), page.otherwise)
        assertTrue(b.launch() is StateLaunch.NotHere) // BACK declined nothing
        b.engine.startWithout(page)
        assertEquals(StateLaunch.UpToDate(), b.launch())
        b.playing = false
        assertEquals(1, b.engine.owed().announced.size)
        // A starts again and sends both; B takes the moment after all.
        a.restart()
        tick()
        a.comeBack()
        assertEquals("T1", dav.text(statePath))
        tick()
        assertTrue(b.launch() is StateLaunch.Newer)
        assertEquals("T1", b.state())
        b.playing = false
        b.comeBack()
        assertTrue(b.engine.owed().announced.isEmpty())
    }

    @Test fun e3StartingAnotherGameAtOnceForgetsNothing() = rows {
        val a = Device("A", listOf(game, other))
        val b = Device("B", listOf(game, other))
        a.ejectOnly("S1", "T1")
        a.playing = true // the other game
        a.sync.syncGame(game)
        a.sync.exitPushFinished(game)
        val r = a.engine.pushAfterExit(game, true)
        assertEquals(AutoSyncPolicy.Result.BUSY, r.result())
        assertNull(dav.text(statePath))
        tick()
        a.playing = false
        a.restart()
        a.comeBack()
        b.comeBack()
        assertEquals("T1", b.state())
    }

    @Test fun e4ALockThatStaysHeldIsNotNothingNew() = rows {
        val (a, b) = pair()
        a.eject(null, "T1")
        tick()
        val inside = CountDownLatch(1)
        val go = CountDownLatch(1)
        dav.fail = { m, p ->
            if (Thread.currentThread().name == "run" && m == "PROPFIND" && "_states" in p) {
                inside.countDown()
                go.await(5, TimeUnit.SECONDS)
            }
            null
        }
        val run = thread(name = "run") { b.engine.syncChanged(LibraryIndex(listOf(game)), emptySet()) }
        assertTrue(inside.await(5, TimeUnit.SECONDS))
        assertEquals(NotCheckedWhy.BUSY, (b.launch() as StateLaunch.NotChecked).why)
        // Normally the run stops for the launch, well within the wait.
        val soon = thread { Thread.sleep(100); go.countDown() }
        assertTrue(b.launch(lockMs = 5_000) is StateLaunch.Newer)
        run.join()
        soon.join()
        dav.fail = { _, _ -> null }
        assertEquals("T1", b.state())
    }

    @Test fun e5NoTimeLeftOrAFailureIsNeverUpToDate() = rows {
        val (a, b) = pair()
        dav.fail = { _, p -> if (p.endsWith(".next")) DavFailure.Network("cut") else null }
        assertEquals(NotCheckedWhy.UNREACHABLE, (b.launch() as StateLaunch.NotChecked).why) // an announcement was not seen
        dav.fail = { _, _ -> null }
        assertEquals(StateLaunch.UpToDate(), b.launch())
        b.playing = false
        a.eject("S1", "T1")
        tick()
        b.sync.syncAll(LibraryIndex(listOf(game))) // the new save is here, its state is not
        val none = b.engine.checkLaunch(game, true, System.nanoTime() - 1) // the save check used everything up
        assertTrue("$none", none is StateLaunch.Newer)
        dav.fail = { _, p -> if ("_states" in p) DavFailure.ServerError(503) else null }
        assertEquals(NotCheckedWhy.ERROR, (b.launch() as StateLaunch.NotChecked).why)
        dav.fail = { _, p -> if (p.endsWith(".next")) DavFailure.Network("cut") else null }
        assertTrue(b.engine.checkLaunch(game, true, 0L) is StateLaunch.Newer)
        dav.fail = { _, _ -> null }
        b.online = false
        assertEquals(NotCheckedWhy.UNREACHABLE, (b.launch() as StateLaunch.NotChecked).why)
        assertEquals("T0", b.state())
    }

    @Test fun e5KnownNewerButNotDownloaded() = rows {
        val (a, b) = pair()
        a.eject(null, "T1")
        tick()
        dav.fail = { m, p -> if (m == "GET" && p == statePath) DavFailure.Network("cut") else null }
        val r = b.comeBack()
        assertEquals(AutoSyncPolicy.Result.UNREACHABLE, r.result())
        for (online in listOf(true, false)) {
            b.online = online
            val page = b.launch(network = online) as StateLaunch.NotHere
            assertEquals(StateLaunch.Missing.NOT_DOWNLOADED, page.why)
            assertEquals("A", page.device)
            if (online) assertNotNull(page.failure)
        }
        assertEquals("T0", b.state())
        assertEquals(setOf(StateId("mGBA", "Zelda")), b.engine.owed().newer)
        // It survives a restart, and Wait for Cloud Check off changes nothing about what is known.
        b.restart()
        assertTrue(b.launch(network = false, wait = false) is StateLaunch.NotHere)
        b.online = true
        dav.fail = { _, _ -> null }
        assertTrue(b.launch(wait = false) is StateLaunch.Newer)
        assertEquals("T1", b.state())
        assertTrue(b.engine.owed().newer.isEmpty())
    }

    @Test fun e6AStateStillBeingUploaded() = rows {
        val (a, b) = pair()
        dav.fail = { m, p -> if (m == "PUT" && p == "$statePath.meta") DavFailure.Network("cut") else null }
        a.eject(null, "T1")
        dav.fail = { _, _ -> null }
        assertEquals("T1", dav.text(statePath))
        tick()
        if (dav.etag(statePath)!!.startsWith("\"sha256-")) {
            // All of it is there: the announcement says what it is, and A may sleep for weeks.
            assertTrue(b.launch() is StateLaunch.Newer)
            assertEquals("T1", b.state())
            tick()
            // B goes on from it, although its own announcement took the place of A's.
            assertEquals(listOf("Zelda"), b.eject(null, "T2").pushed)
            assertEquals("T2", dav.text(statePath))
            assertTrue(dav.paths("slot-saves/_states/").any { ".a-" in it && dav.text(it) == "T1" })
            tick()
            a.comeBack()
            assertEquals("T2", a.state())
            assertTrue(a.engine.owed().unsent.isEmpty())
            return@rows
        }
        val page = b.launch() as StateLaunch.NotHere
        assertTrue("${page.why}", page.why == StateLaunch.Missing.UPLOADING || page.why == StateLaunch.Missing.ANNOUNCED)
        b.engine.startWithout(page)
        val next = b.launch()
        if (next is StateLaunch.NotHere) b.engine.startWithout(next)
        assertEquals("T0", b.state())
        a.comeBack() // finishes its upload
        tick()
        assertTrue(b.launch() is StateLaunch.Newer)
        assertEquals("T1", b.state())
    }

    @Test fun e7WithoutTheWaitPlayTellsAndTheEjectAsks() = rows {
        val (a, b) = pair()
        a.eject(null, "T1")
        tick()
        dav.clearLog()
        assertEquals(StateLaunch.UpToDate(), b.launch(wait = false))
        assertTrue(dav.requests.none { "_states" in it }) // nothing known: no request
        assertEquals("A", b.engine.prefetch(game)!!.device)
        assertEquals("T0", b.state())
        assertEquals(setOf(StateId("mGBA", "Zelda")), b.engine.owed().downloaded)
        tick()
        assertEquals(listOf("Zelda"), b.eject(null, "T2").asked)
        assertEquals("T1", dav.text(statePath))
        val both = b.launch() as StateLaunch.Both
        assertEquals(StateTake.Taken, b.engine.takeNewer(both.offer))
        assertEquals("T1", b.state())
        assertTrue("T2" in b.backups)
        assertTrue(b.engine.questions().isEmpty())
        assertFalse(b.stateIndex.isUnsent("mGBA", "Zelda"))
    }

    @Test fun e8ANewerMomentIsTakenWithoutAQuestionAndTheOldOneKept() = rows {
        val (a, b) = pair()
        a.eject(null, "T1")
        tick()
        dav.fail = { m, p -> if (m == "GET" && p == statePath) DavFailure.Network("cut") else null }
        assertTrue(b.launch() is StateLaunch.NotHere)
        assertNull(b.stateIndex.declined("mGBA", "Zelda"))
        dav.fail = { _, _ -> null }
        val r = b.launch() as StateLaunch.Newer
        assertEquals("A", r.offer.meta.device)
        assertEquals("T1", b.state())
        assertEquals(listOf("T0"), b.backups)
    }

    @Test fun e9OnlyTheStateChanged() = rows {
        val (a, b) = pair()
        a.eject(null, "T1")
        tick()
        assertEquals(listOf("Zelda"), b.comeBack().pulled)
        assertEquals("T1", b.state())
    }

    @Test fun e10BothMomentsChanged() = rows {
        val (a, b) = pair()
        b.online = false
        b.eject(null, "TB")
        a.eject(null, "TA")
        b.online = true
        tick()
        val both = b.launch() as StateLaunch.Both
        assertEquals("A", both.offer.meta.device)
        assertEquals("TB", b.state())
        assertEquals(1, b.engine.questions().size) // RESUME THIS ONE leaves it open
        assertTrue(b.launch() is StateLaunch.Both)
        // Without a connection the open question is still known.
        assertEquals(StateLaunch.Missing.NOT_DOWNLOADED, (b.launch(network = false) as StateLaunch.NotHere).why)
        b.playing = false
        b.comeBack()
        assertEquals("TA", dav.text(statePath))
        // Resumed and played on: the cloud's is still not replaced.
        b.eject(null, "TB2")
        assertEquals("TA", dav.text(statePath))
        assertEquals("TB2", b.state())
    }

    @Test fun e11DaysPlayedByStatesOnlyAreNotReplaced() = rows {
        for (keepCloud in listOf(true, false)) {
            dav = FakeWebDav(now, FakeWebDav.EtagStyle.SHA256)
            val (a, b) = pair()
            b.online = false
            b.eject(null, "TB1")
            tick()
            b.eject(null, "TB2")
            a.eject("S1", "TA")
            b.online = true
            tick()
            b.comeBack()
            assertEquals("S0", b.save())
            assertEquals("TB2", b.state())
            val c = b.sync.pendingConflicts().single()
            assertEquals(ConflictReason.STATE_AHEAD, c.reason)
            assertEquals(Side.DEVICE, c.stateAhead)
            assertTrue(b.sync.resolve(c, if (keepCloud) Resolution.KeepCloud else Resolution.KeepDevice) == ResolveResult.Done)
            b.comeBack()
            // One answer for the save and its moment.
            assertEquals(if (keepCloud) "S1" else "S0", b.save())
            assertEquals(if (keepCloud) "TA" else "TB2", b.state())
            assertEquals(if (keepCloud) "TA" else "TB2", dav.text(statePath))
            if (keepCloud) assertTrue("TB2" in b.backups)
            else assertTrue(dav.paths("slot-saves/_states/").any { ".a-" in it && dav.text(it) == "TA" })
            assertTrue(b.engine.questions().isEmpty())
            assertTrue(b.engine.owed().unsent.isEmpty())
            assertNull(b.stateIndex.announced("mGBA", "Zelda"))
        }
    }

    @Test fun e11TheOtherWayAroundTheCloudWasPlayedOn() = rows {
        val (a, b) = pair()
        b.online = false
        b.eject("SB", "TB")
        a.eject(null, "TA") // states only
        b.online = true
        tick()
        b.comeBack()
        assertEquals("S0", dav.text("slot-saves/mGBA/Zelda.srm"))
        assertEquals("TA", dav.text(statePath))
        val c = b.sync.pendingConflicts().single()
        assertEquals(ConflictReason.STATE_AHEAD, c.reason)
        assertEquals(Side.CLOUD, c.stateAhead)
        assertTrue(b.engine.needs().any { it.kind == StateNeedKind.HELD })
    }

    @Test fun e12AndE13AFreshDeviceInManualGetsTheMomentWithTheSave() = rows {
        val a = Device("A")
        a.eject("S1", "T1")
        tick()
        // G1
        val b = Device("B")
        b.manual = true
        b.firstDone = null
        b.sync.pullMissing(listOf(game))
        assertEquals("S1", b.save())
        val r = b.engine.pullFor(listOf(game))
        assertEquals("T1", b.state())
        assertEquals(setOf(game), r.settled.toSet())
        assertTrue(b.sync.isFirstSync())
        // G2, USE IT
        val c = Device("C")
        c.manual = true
        c.firstDone = null
        c.sync.pullMissing(listOf(game))
        assertTrue(c.launch(anyMode = true) is StateLaunch.Newer)
        assertEquals("T1", c.state())
        // An ordinary launch in Manual asks nothing.
        dav.clearLog()
        assertEquals(StateLaunch.UpToDate(), c.engine.checkLaunch(game, true, 0L))
        assertTrue(dav.requests.isEmpty())
    }

    @Test fun e12AStateThatIsStillComingIsNotSettled() = rows {
        val a = Device("A")
        a.ejectOnly("S1", "T1")
        a.sync.syncGame(game) // the save arrives, the state does not
        val b = Device("B")
        b.sync.pullMissing(listOf(game))
        assertTrue(b.engine.pullFor(listOf(game)).settled.isEmpty())
        a.sync.exitPushFinished(game)
        a.engine.pushAfterExit(game, true)
        assertEquals(setOf(game), b.engine.pullFor(listOf(game)).settled.toSet())
        assertEquals("T1", b.state())
    }

    @Test fun e13ADownloadedGameWithNoStateIsSettledAndOneThatIsStillComingSaysWhy() = rows {
        val b = Device("B")
        assertEquals(setOf(game), b.engine.pullFor(listOf(game)).settled.toSet())
        val a = Device("A")
        a.ejectOnly("S1", "T1")
        a.sync.syncGame(game)
        b.sync.pullMissing(listOf(game))
        val open = b.engine.pullFor(listOf(game)).openWhy.values.single()
        assertFalse(open.why, open.soon)
    }

    @Test fun e14StartWithoutNeverReplacesTheCloudsMoment() = rows {
        val a = Device("A")
        a.eject("S1", "T1")
        tick()
        val b = Device("B")
        b.sync.noteCloudSave(game, present = true)
        b.sync.noteLaunchStart(game, restoredLocalCopy = false, declinedCloud = true)
        b.eject(null, "TNEW") // no in-game save yet
        assertEquals("T1", dav.text(statePath))
        assertEquals("TNEW", b.state())
        tick()
        b.comeBack()
        assertEquals("T1", dav.text(statePath))
        assertEquals("TNEW", b.state())
        assertNull(b.save())
    }

    @Test fun e15AStateNeverGoesUpWithoutItsSave() = rows {
        val (a, b) = pair()
        dav.fail = { m, p -> if (m == "PUT" && p.endsWith(".srm")) DavFailure.ServerError(500) else null }
        val r = a.eject("S1", "T1")
        assertTrue(r.pushed.isEmpty())
        assertEquals("T0", dav.text(statePath))
        assertEquals(StateNeedKind.HELD, r.needs.single().kind)
        tick()
        assertEquals("A", (b.launch() as StateLaunch.NotHere).device)
        b.playing = false
        dav.fail = { _, _ -> null }
        a.comeBack()
        assertEquals("T1", dav.text(statePath))
        assertTrue(a.engine.needs().isEmpty())
        assertTrue(b.launch() is StateLaunch.Newer)
        assertEquals("T1", b.state())
    }

    @Test fun e15AnOldStateLeftBesideANewSaveIsNoReasonToAsk() = rows {
        val (a, b) = pair()
        // A's save goes up, its state does not, and it could not be announced either.
        a.ejectOnly("S1", "T1", announce = false)
        a.sync.syncGame(game)
        tick()
        // C is new and takes the save; the state there belongs to the save before.
        val c = Device("C")
        c.comeBack()
        assertEquals("S1", c.save())
        assertNull(c.state())
        assertEquals(StateSides(false, false), c.engine.sides(game, askServer = true))
        c.eject("S2", "TC")
        assertTrue(c.sync.pendingConflicts().isEmpty())
        assertEquals("S2", dav.text("slot-saves/mGBA/Zelda.srm"))
        assertEquals("TC", dav.text(statePath))
        b.comeBack()
        assertEquals("TC", b.state())
    }

    @Test fun e16KilledWithEverythingPending() = rows {
        val (a, b) = pair()
        a.ejectOnly("S1", "T1", announce = false)
        a.restart()
        assertEquals(setOf(StateId("mGBA", "Zelda")), a.engine.owed().unsent)
        a.comeBack()
        assertTrue(a.engine.owed().unsent.isEmpty())
        b.comeBack()
        assertEquals("T1", b.state())
    }

    @Test fun e17AStateThatWasNotExportedIsNotPaired() = rows {
        val (a, b) = pair()
        tick()
        a.folder.put("mGBA/Zelda.srm", "S1".toByteArray(), now + 60_000) // the state copy failed: T0 is still there
        a.playing = false
        a.engine.noteEject(game, stateWritten = false)
        a.sync.syncGame(game)
        a.engine.pushAfterExit(game, stateWritten = false)
        assertFalse(a.stateIndex.isUnsent("mGBA", "Zelda"))
        a.engine.syncAll(LibraryIndex(listOf(game)), automatic = true)
        assertEquals(sha256Hex("S0".toByteArray()), StateMeta.parse(dav.bytes("$statePath.meta")!!)!!.save)
        b.comeBack()
        assertEquals("S1", b.save())
        assertEquals("T0", b.state()) // set aside at the launch: it goes with S0
    }

    @Test fun e18TheDiscComesWithTheState() = rows {
        val a = Device("A")
        val b = Device("B")
        a.discNow = 1
        b.discNow = 0
        a.eject("S1", "T1")
        a.discNow = 0 // changed later: the state is still one of disc 2
        assertEquals(1, StateMeta.parse(dav.bytes("$statePath.meta")!!)!!.disc)
        tick()
        b.comeBack()
        assertEquals("T1", b.state())
        assertEquals(1, b.discNow)
        // It is still known when B announces or sends it again.
        assertEquals(1, b.stateIndex.disc("mGBA", "Zelda", sha256Hex("T1".toByteArray())))
    }

    @Test fun e18AStateFromAnotherRomVersionAsks() = rows {
        val (a, b) = pair()
        a.rom = "a".repeat(64)
        b.rom = "b".repeat(64)
        a.eject(null, "T1")
        tick()
        assertTrue(b.comeBack().pulled.isEmpty())
        assertEquals(StateNeedKind.OTHER_ROM, b.engine.needs().single().kind)
        val r = b.launch() as StateLaunch.OtherRom
        assertEquals("T0", b.state())
        // It is asked about before a save goes over it, until the player started from the save.
        assertEquals(true, b.engine.sides(game, askServer = true).cloudAhead)
        b.engine.startWithout(r)
        assertEquals(false, b.engine.sides(game, askServer = true).cloudAhead)
        assertEquals(StateLaunch.UpToDate(), b.launch())
        assertEquals(StateTake.Taken, b.engine.takeNewer(r.offer)) // TRY THE STATE
        assertEquals("T1", b.state())
        assertTrue(b.engine.needs().isEmpty())
        // Unknown on one side: taken as today.
        tick()
        a.rom = null
        a.eject(null, "T2")
        assertTrue(b.launch() is StateLaunch.Newer)
    }

    @Test fun e20AStateOfTheOtherCoreIsNamed() = rows {
        val a = Device("A")
        a.eject("S1", "T1")
        val b = Device("B", listOf(game.copy(core = "gpSP")))
        b.cores = listOf("mGBA", "gpSP")
        val r = b.engine.checkLaunch(b.games.single(), true, 0L)
        assertEquals(StateLaunch.UpToDate("mGBA"), r)
    }

    @Test fun e21AnAccountChangeDuringADownloadWritesNothing() = rows {
        val (a, b) = pair()
        a.eject(null, "T1")
        tick()
        val old = b.engine
        dav.fail = { m, p ->
            if (m == "GET" && p == statePath) old.retire()
            null
        }
        val r = b.comeBack()
        assertTrue(r.pulled.isEmpty())
        assertEquals("T0", b.state())
        dav.fail = { _, _ -> null }
        assertTrue(old.owed().newer.isEmpty())
        assertTrue(old.announce(game).not())
        old.noteEject(game, true)
        b.account = "other"
        b.restart()
        assertNull(b.stateIndex.base("mGBA", "Zelda"))
        assertTrue(b.engine.owed().unsent.isEmpty())
    }

    @Test fun e21ADownloadOfAnotherAccountIsNotUsed() = rows {
        val (a, b) = pair()
        a.eject(null, "T1")
        tick()
        b.playing = true
        b.engine.prefetch(game)
        b.playing = false
        assertEquals(1, b.engine.owed().downloaded.size)
        b.account = "other"
        b.restart() // the old engine was never retired: the file is still there
        assertEquals(StateLaunch.UpToDate(), b.launch(network = false, wait = false))
        assertEquals("T0", b.state())
    }

    // -- review of work package 11 ----------------------------------------------------------------

    @Test fun aRunDescribesAStateWhoseDeviceFellAsleep() = rows {
        val (a, b) = pair()
        dav.fail = { m, p -> if (m == "PUT" && p == "$statePath.meta") DavFailure.Network("cut") else null }
        a.eject(null, "T1")
        dav.fail = { _, _ -> null }
        if (!dav.etag(statePath)!!.startsWith("\"sha256-")) return@rows
        tick()
        assertEquals(listOf("Zelda"), b.comeBack().pulled)
        assertEquals(sha256Hex("T1".toByteArray()), StateMeta.parse(dav.bytes("$statePath.meta")!!)!!.sha256)
        assertEquals("A", StateMeta.parse(dav.bytes("$statePath.meta")!!)!!.device)
        // A finds its upload finished.
        assertEquals(AutoSyncPolicy.Result.OK, a.comeBack().result())
        assertNull(a.stateIndex.pending("mGBA", "Zelda"))
        assertTrue(a.engine.owed().unsent.isEmpty())
        assertEquals("T1", a.state())
    }

    @Test fun aStateIsNeverPairedAgainWithALaterSave() = rows {
        val (a, _) = pair()
        a.ejectOnly("S1", "T1")
        a.sync.syncGame(game)
        a.sync.exitPushFinished(game)
        a.engine.syncChanged(LibraryIndex(listOf(game)), emptySet()) // a run was faster than the eject's own upload
        assertFalse(a.stateIndex.isUnsent("mGBA", "Zelda"))
        a.folder.put("mGBA/Zelda.srm", "S2".toByteArray(), now) // another device's save came meanwhile
        a.engine.pushAfterExit(game, stateWritten = true)
        assertEquals(sha256Hex("S1".toByteArray()), a.stateIndex.pair("mGBA", "Zelda")!!.save)
        assertFalse(a.stateIndex.isUnsent("mGBA", "Zelda"))
    }

    @Test fun aSaveThatCameInARunThatStoppedIsNotForgotten() = rows {
        val (a, b) = pair()
        a.ejectOnly("S1", "T1")
        a.sync.syncGame(game)
        a.sync.exitPushFinished(game)
        a.engine.pushAfterExit(game, true)
        b.engine.syncChanged(LibraryIndex(listOf(game)), emptySet()) // the state is seen before its save is here
        assertEquals("T0", b.state())
        val r = b.sync.syncChanged(LibraryIndex(listOf(game))) as SyncOutcome.Done
        assertEquals("S1", b.save())
        b.playing = true // a launch
        assertTrue(b.engine.syncChanged(LibraryIndex(listOf(game)), r.report.touched).gameStarted)
        b.playing = false
        assertEquals(listOf("Zelda"), b.comeBack().pulled)
        assertEquals("T1", b.state())
    }

    @Test fun anAnnouncementThereWasNoTimeForIsNotNothingNew() = rows {
        val (a, b) = pair()
        a.ejectOnly("S1", "T1")
        tick()
        var nanos = 0L
        val slow = CloudStates(dav, b.stateIndex, b, LocalIo.DIRECT, tmp.newFolder(), { "B" }, "v", { true }, { true }, clock = { now }, nanoClock = { nanos })
        dav.fail = { m, p -> if (m == "GET" && p == "$statePath.meta") nanos += 1_990_000_000L; null }
        assertTrue(slow.checkLaunch(game, true, 0L) is StateLaunch.NotChecked)
    }

    @Test fun anAnnouncementWhoseAnswerWasLostIsStillThisDevices() = rows {
        val (a, b) = pair()
        dav.lost = { m, p -> if (m == "PUT" && p.endsWith(".next")) DavFailure.Network("asleep") else null }
        a.ejectOnly(null, "TA")
        dav.lost = { _, _ -> null }
        b.eject(null, "TB")
        dav.seed("$statePath.next", StateMeta(sha256Hex("TA".toByteArray()), 2, StateMeta.NO_ETAG, now, "A", "v", "mGBA", sha256Hex("S0".toByteArray())).format().toByteArray(), now + 1)
        a.sync.syncGame(game)
        a.sync.exitPushFinished(game)
        a.comeBack()
        val q = a.engine.questions().single()
        assertEquals(CloudStates.StateResolve.Done, a.engine.resolveQuestion(game, q, keepCloud = true))
        // TA was dropped: nobody waits for it.
        assertEquals(sha256Hex("TB".toByteArray()), StateMeta.parse(dav.bytes("$statePath.next")!!)!!.sha256)
        assertEquals(StateLaunch.UpToDate(), b.launch())
        assertEquals(StateLaunch.UpToDate(), a.launch())
    }

    @Test fun aDownloadedStateIsKeptUntilItIsInPlaceAndNoLonger() = rows {
        val (a, b) = pair()
        a.eject(null, "T1")
        tick()
        b.playing = true
        b.engine.prefetch(game)
        val offer = b.engine.checkLaunch(game, false, 0L) as StateLaunch.Newer
        // It could not be put in place this time (the state here changed): the download is still there without a network.
        assertTrue(b.engine.takeNewer(offer.offer.copy(localSha = "x")) is StateTake.Failed)
        b.online = false
        assertTrue(b.launch(network = false) is StateLaunch.Newer)
        assertEquals("T1", b.state())
        assertTrue(b.engine.owed().downloaded.isEmpty())
        // One that is of no use any more does not stay owed.
        b.online = true
        b.playing = false
        tick()
        a.eject(null, "T2")
        b.playing = true
        b.engine.prefetch(game)
        assertEquals(1, b.engine.owed().downloaded.size)
        tick()
        b.eject("S9", "T9")
        val c = b.sync.pendingConflicts().single()
        assertEquals(ResolveResult.Done, b.sync.resolve(c, Resolution.KeepDevice))
        b.comeBack()
        assertEquals("T9", dav.text(statePath))
        assertTrue(b.engine.owed().downloaded.isEmpty())
    }

    @Test fun leaveItAlsoEndsThePageOfTheLaunch() = rows {
        val (a, b) = pair()
        a.rom = "a".repeat(64)
        b.rom = "b".repeat(64)
        a.eject(null, "T1")
        tick()
        b.comeBack()
        assertTrue(b.launch() is StateLaunch.OtherRom)
        b.engine.leave(b.engine.needs().single())
        assertEquals(StateLaunch.UpToDate(), b.launch())
    }

    @Test fun anEmptyFileOnTheServerIsNoObstacle() = rows {
        val a = Device("A")
        dav.seed(statePath, ByteArray(0))
        assertEquals(listOf("Zelda"), a.eject("S1", "T1").pushed)
        assertEquals("T1", dav.text(statePath))
        assertTrue(a.engine.owed().unsent.isEmpty())
    }

    @Test fun aWrongRememberedHashDoesNotKeepAStateOwed() = rows {
        val (a, _) = pair()
        a.write(null, "T1")
        a.stateIndex.setHash("mGBA", "Zelda", StateIndex.Hash(2, now, sha256Hex("T0".toByteArray() + 1)))
        a.stateIndex.setPair("mGBA", "Zelda", StateIndex.Pair(sha256Hex("T1".toByteArray()), sha256Hex("S0".toByteArray()), now))
        a.stateIndex.markUnsent("mGBA", "Zelda")
        a.comeBack()
        a.comeBack()
        assertEquals("T1", dav.text(statePath))
    }

    @Test fun aStateWrittenDuringTheDownloadIsNotReplaced() = rows {
        val (a, b) = pair()
        a.eject(null, "T1")
        tick()
        dav.fail = { m, p ->
            if (m == "GET" && p == statePath) { // a short session of the same game meanwhile
                b.write(null, "TB")
                b.engine.noteEject(game, true)
            }
            null
        }
        assertTrue(b.comeBack().pulled.isEmpty())
        assertEquals("TB", b.state())
        assertTrue(b.stateIndex.isUnsent("mGBA", "Zelda"))
        dav.fail = { _, _ -> null }
        assertEquals(listOf("Zelda"), b.comeBack().asked)
    }

    @Test fun anInstallThatFailsPutsTheDiscBack() = rows {
        val a = Device("A")
        a.discNow = 1
        a.eject("S1", "T1")
        val b = Device("B")
        b.discNow = 0
        b.sync.pullMissing(listOf(game))
        val failing = object : LocalStates by b {
            override fun install(game: LibraryGame, src: File, sha: String, save: String) = throw IOException("disk full")
            override fun disc(game: LibraryGame) = b.disc(game)
            override fun setDisc(game: LibraryGame, disc: Int) = b.setDisc(game, disc)
        }
        val e = CloudStates(dav, StateIndex(null, "x"), failing, LocalIo.DIRECT, tmp.newFolder(), { "B" }, "v", { false }, { true })
        assertEquals(1, e.syncAll(LibraryIndex(listOf(game)), true).errors.size)
        assertEquals(0, b.discNow)
        assertNull(b.state())
    }
}
