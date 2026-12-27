package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.sha256Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Work package 11: light runs, announcements, what waits for the player, the new sidecar and index lines. */
class CloudStatesRunTest {
    @get:Rule val tmp = TemporaryFolder()

    private val core = "mGBA"
    private val dir = "slot-saves/_states/mGBA"

    private fun game(name: String) = LibraryGame("content://roms/$name.gba", "$name.gba", "gba", "GBA", core, name)
    private fun sha(text: String) = sha256Hex(text.toByteArray())

    private inner class Device(val dav: StateFakeDav, val name: String, val withManual: Boolean = false) {
        val home: File = tmp.newFolder()
        val local = FakeLocal(home)
        val manual = FakeManual()
        var playing = false
        var hold: () -> String? = { null }
        var skewMs: Long? = 0L
        var enabled = true
        var now = 50_000L
        var lateNanos = 0L
        val lines = ArrayList<String>()

        /** The look at the state folders; null: none, as before test25. */
        var surveyor: ((List<LibraryGame>) -> StatesSurvey?)? = null
        var surveys = 0

        /** What a listing made now would show. */
        fun look(games: List<LibraryGame>): StatesSurvey {
            val stats = games.associateWith { local.statNow(it) }
            val none = manual.slots.isEmpty() && !manual.unmounted
            val place = manual.place
            return object : StatesSurvey {
                override fun eject(game: LibraryGame) = stats[game]?.let { Surveyed.File(it) } ?: Surveyed.Absent
                override fun noSlotsAt(game: LibraryGame) = place.takeIf { none }
            }
        }

        /** Counted from here on. */
        fun recount() {
            local.statCalls = 0
            local.saveShaCalls = 0
            manual.slotsCalls = 0
            surveys = 0
        }

        /** Jobs for the game loader, and those asked for while a launch waits. */
        var jobs = 0
        var jobsBehindALaunch = 0
        private val io = object : LocalIo {
            override fun <T> call(block: () -> T): T {
                jobs++
                if (playing) jobsBehindALaunch++
                return block()
            }
        }
        lateinit var index: StateIndex
        lateinit var states: CloudStates

        init {
            restart()
        }

        fun restart() {
            index = StateIndex(File(home, "index.tsv"), "acct")
            states = CloudStates(
                dav, index, local, io, File(home, "work"), { name }, "v", isPlaying = { playing }, enabled = { enabled }, clock = { now },
                nanoClock = { System.nanoTime() + lateNanos }, clockSkewMs = { skewMs }, manualLocal = if (withManual) manual else null, saveHold = { hold() },
                timing = { lines.add(it) }, survey = { games -> surveyor?.let { surveys++; it(games) } },
            )
        }

        fun write(g: LibraryGame, state: String, save: String = "SAVE", at: Long = now) {
            local.saves["$core/${g.saveStem}"] = save.toByteArray()
            local.states["$core/${g.saveStem}"] = state.toByteArray()
            local.mtimes["$core/${g.saveStem}"] = at
        }

        fun eject(g: LibraryGame, state: String): StateReport {
            now += 1_000
            write(g, state)
            states.noteEject(g, true)
            return states.pushAfterExit(g, true)
        }

        fun light(vararg g: LibraryGame, touched: Set<LibraryGame> = emptySet()) = states.syncChanged(LibraryIndex(g.toList()), touched)
        fun full(vararg g: LibraryGame) = states.syncAll(LibraryIndex(g.toList()), automatic = true)
        fun check(g: LibraryGame) = states.checkLaunch(g, true, 0L)
    }

    // -- the timing line (test25) ------------------------------------------------------------------

    @Test fun oneTimingLinePerPassWithNothingButNumbersInIt() {
        val dav = StateFakeDav()
        val a = Device(dav, "A", withManual = true)
        val games = listOf("Zelda", "Metroid", "Advance Wars").map { game(it) }.toTypedArray()
        for (g in games) a.eject(g, "T-${g.saveStem}")
        a.lines.clear()
        a.full(*games)
        val line = a.lines.single()
        assertTrue(line, line.startsWith("STATES_PASS full=1 games=3 "))
        assertTrue(line, line.endsWith(" done=1 left=0"))
        assertTrue(line, Regex("STATES_PASS( [a-z_]+=[0-9]+(/[0-9]+)?)+").matches(line))
        dav.afterList = { a.playing = true }
        a.lines.clear()
        a.full(*games)
        val cut = a.lines.single()
        assertTrue(cut, " done=0 " in cut)
        assertFalse(cut, cut.endsWith(" left=0"))
    }

    // -- the save is read only when it matters (test25) --------------------------------------------

    @Test fun gamesWithNoStateAnywhereNeverHaveTheirSaveRead() {
        val dav = StateFakeDav()
        val a = Device(dav, "A", withManual = true)
        val games = (1..10).map { game("G$it") }.toTypedArray()
        for (g in games) a.local.saves["$core/${g.saveStem}"] = "SAVE".toByteArray()
        assertEquals(AutoSyncPolicy.Result.OK, a.full(*games).result())
        assertEquals(0, a.local.saveShaCalls)
    }

    @Test fun theSameStateOnBothSidesNeverHasItsSaveRead() {
        val dav = StateFakeDav()
        val a = Device(dav, "A", withManual = true)
        val g = game("Zelda")
        a.eject(g, "T1")
        a.local.saveShaCalls = 0
        a.full(g)
        assertEquals(0, a.local.saveShaCalls)
    }

    @Test fun anUploadReadsTheSaveAndReadsItAgainBeforeSending() {
        val dav = StateFakeDav()
        val a = Device(dav, "A")
        val g = game("Zelda")
        a.write(g, "T1")
        a.states.noteEject(g, true)
        a.local.saveShaCalls = 0
        assertEquals(listOf("Zelda"), a.full(g).pushed)
        assertEquals(2, a.local.saveShaCalls)
    }

    @Test fun aCloudStateAloneHasTheSaveReadOnce() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        Device(dav, "A").eject(g, "T1")
        for ((save, taken) in listOf("SAVE" to true, "OTHER" to false)) {
            val b = Device(dav, "B")
            b.local.saves["$core/Zelda"] = save.toByteArray()
            val r = b.full(g)
            assertEquals(if (taken) listOf("Zelda") else emptyList<String>(), r.pulled)
            assertEquals(if (taken) 0 else 1, r.skipped.size)
            // A download checks the save once more just before it is put in place.
            assertEquals(if (taken) 2 else 1, b.local.saveShaCalls)
        }
    }

    // -- one look at the state folders (test25) ----------------------------------------------------

    private val idle = (1..20).map { game("I$it") }

    /** Ten games with the same recorded state on both sides and ten with none, after a run that read every sidecar. */
    private fun idleDevice(dav: StateFakeDav): Device {
        val a = Device(dav, "A", withManual = true)
        for (g in idle.take(10)) a.eject(g, "T-${g.saveStem}")
        a.full(*idle.toTypedArray())
        a.recount()
        return a
    }

    private fun outcome(r: StateReport) =
        listOf(r.pushed, r.pulled, r.recorded, r.skipped, r.needs, r.errors, r.seenGames, r.asked, r.waiting)

    @Test fun idleGamesAreSettledFromOneLookWithNothingElseRead() {
        val without = idleDevice(StateFakeDav())
        val before = without.full(*idle.toTypedArray())
        assertTrue(without.local.statCalls > 0)

        val a = idleDevice(StateFakeDav())
        a.surveyor = a::look
        a.lines.clear()
        val r = a.full(*idle.toTypedArray())
        assertEquals(0, a.local.statCalls)
        assertEquals(0, a.local.saveShaCalls)
        assertEquals(0, a.manual.slotsCalls)
        assertEquals(1, a.surveys)
        assertEquals(outcome(before), outcome(r))
        assertEquals(File(without.home, "index.tsv").readText(), File(a.home, "index.tsv").readText())
        assertTrue(a.lines.single(), " quick_eject=20 quick_manual=20 " in a.lines.single())
    }

    /** One game of each kind, beside idle ones: what device B does must not depend on the survey. */
    private fun mixed(survey: Boolean): List<Any> {
        val dav = StateFakeDav()
        val a = Device(dav, "A", withManual = true)
        val b = Device(dav, "B", withManual = true)
        val kinds = listOf("New", "Push", "Pull", "Ask", "Pairing", "Tiny", "TooBig", "Nameless", "Same1", "Same2", "None1", "None2").map { game(it) }
        val (new, push, pull, ask, pairing) = kinds
        val tiny = kinds[5]
        val tooBig = kinds[6]
        val nameless = kinds[7]
        val big = "B".repeat(200_000)
        a.eject(push, "T0")
        a.eject(pull, "T0")
        a.eject(ask, "T0")
        a.eject(pairing, "T0")
        a.eject(tiny, big)
        for (g in kinds.subList(8, 10)) a.eject(g, "T-${g.saveStem}")
        for (g in kinds) b.local.saves["$core/${g.saveStem}"] = (if (g == pairing) "OTHER" else "SAVE").toByteArray()
        b.full(*kinds.toTypedArray())
        b.write(new, "NEW")
        b.states.noteEject(new, true)
        b.write(push, "T1")
        b.states.noteEject(push, true)
        a.eject(pull, "T1")
        b.write(ask, "TB")
        b.states.noteEject(ask, true)
        a.eject(ask, "TA")
        a.eject(tiny, "x")
        dav.seed("$dir/TooBig.state.auto", "huge".toByteArray())
        dav.seed("$dir/TooBig.state.auto.meta", StateMeta(sha("huge"), StateLimits.MAX_STATE_BYTES + 1, dav.files["$dir/TooBig.state.auto"]!!.etag,
            1L, "A", "v", core, sha("SAVE")).format().toByteArray())
        dav.seed("$dir/Nameless.state.auto", "who".toByteArray())
        b.recount()
        if (survey) b.surveyor = b::look
        dav.requests.clear()
        val results = ArrayList<Any>()
        repeat(2) { results.add(outcome(b.full(*kinds.toTypedArray()))) }
        if (survey) assertTrue(b.surveys >= 2)
        return results + listOf(
            dav.requests.toList(),
            dav.files.mapValues { String(it.value.bytes) },
            b.local.states.mapValues { String(it.value) },
            File(b.home, "index.tsv").readText(),
        )
    }

    @Test fun withAndWithoutTheSurveyTheSameIsDone() {
        val without = mixed(false)
        val with = mixed(true)
        for ((i, part) in without.withIndex()) assertEquals("part $i", part, with[i])
    }

    @Test fun aSurveyThatMissesAStateDoesNotHaveItReplaced() {
        val dav = StateFakeDav()
        val a = idleDevice(dav)
        val g = idle[0]
        a.local.states["$core/I1"] = "MINE".toByteArray()
        a.surveyor = { games ->
            val real = a.look(games)
            object : StatesSurvey by real {
                override fun eject(game: LibraryGame) = if (game == g) Surveyed.Absent else real.eject(game)
            }
        }
        val r = a.full(*idle.toTypedArray())
        assertEquals(1, a.local.statCalls)
        assertEquals("MINE", String(a.local.states["$core/I1"]!!))
        assertEquals("T-I1", dav.text("$dir/I1.state.auto"))
        assertTrue(r.pulled.isEmpty() && r.pushed.isEmpty())
    }

    @Test fun aSurveyNeverNotesADeletion() {
        val a = Device(StateFakeDav(), "A", withManual = true)
        a.manual.put(".state", bytes("1"), 1_000)
        val games = idle.take(8).toTypedArray()
        a.full(*games)
        assertTrue(games.all { a.index.slotBases(core, it.saveStem).isNotEmpty() })
        a.recount()
        val place = a.manual.place
        a.surveyor = { games2 ->
            val real = a.look(games2)
            object : StatesSurvey by real {
                override fun noSlotsAt(game: LibraryGame) = place
            }
        }
        a.manual.unmounted = true
        val r = a.full(*games)
        assertEquals(8, a.manual.slotsCalls)
        assertEquals(8, r.errors.size)
        assertTrue(games.all { a.index.deletedManual(core, it.saveStem).isEmpty() })
    }

    /** A state that changed here and goes with the save, with nothing saying so. */
    private fun Device.changeQuietly(g: LibraryGame, state: String) {
        write(g, state, at = now + 10)
        index.setPair(core, g.saveStem, StateIndex.Pair(sha(state), StatePairing.saveSha(core) { if (it == "srm") "SAVE".toByteArray() else null }!!, now))
    }

    @Test fun anOldViewSendsNothingAndTheNextRunSeesTheChange() {
        val dav = StateFakeDav()
        val a = idleDevice(dav)
        val old = a.look(idle)
        a.changeQuietly(idle[0], "T2")
        a.surveyor = { old }
        assertTrue(a.full(*idle.toTypedArray()).pushed.isEmpty())
        a.surveyor = a::look
        assertEquals(listOf("I1"), a.full(*idle.toTypedArray()).pushed)

        // With an eject in between, the old view is not used.
        a.recount()
        var view: StatesSurvey? = a.look(idle)
        a.surveyor = { games ->
            view?.also {
                view = null
                a.write(idle[1], "T3", at = a.now + 20)
                a.states.noteEject(idle[1], true)
            } ?: a.look(games)
        }
        assertEquals(listOf("I2"), a.full(*idle.toTypedArray()).pushed)
        assertEquals(2, a.surveys) // the eject alone made the first look stale

        // The same size, another time: the look shows a file that is not the one that was hashed.
        a.changeQuietly(idle[2], "T-IX")
        a.surveyor = a::look
        assertEquals(listOf("I3"), a.full(*idle.toTypedArray()).pushed)
    }

    @Test fun aGameWhoseStateIsOwedIsNeverSettledFromALook() {
        val dav = StateFakeDav()
        val a = idleDevice(dav)
        val g = idle[0]
        // Another state of the same size and time: only its eject says that it changed.
        val at = a.local.mtimes.getValue("$core/I1")
        a.write(g, "T-IX", at = at)
        a.states.noteEject(g, true)
        // The remembered hash is the old state's all the same (same size, same time).
        a.index.setHash(core, "I1", StateIndex.Hash(4L, at, sha("T-I1")))
        a.surveyor = a::look
        a.recount()
        assertEquals(listOf("I1"), a.full(*idle.toTypedArray()).pushed)
        assertEquals("T-IX", dav.text("$dir/I1.state.auto"))
        assertEquals(1, a.local.statCalls)
    }

    @Test fun aLookThatMissesARecordedStateIsNotBelieved() {
        val dav = StateFakeDav()
        val without = idleDevice(dav)
        val before = outcome(without.full(*idle.toTypedArray()))
        val a = idleDevice(StateFakeDav())
        a.surveyor = { games ->
            val real = a.look(games)
            object : StatesSurvey by real {
                override fun eject(game: LibraryGame) = if (game == idle[0]) Surveyed.Absent else real.eject(game)
            }
        }
        assertEquals(before, outcome(a.full(*idle.toTypedArray())))
        assertEquals(1, a.local.statCalls)
        assertEquals(File(without.home, "index.tsv").readText(), File(a.home, "index.tsv").readText())
    }

    @Test fun aLookThatMissesAStateIsNotBelievedForACloudStateThatWasTurnedDown() {
        val a = idleDevice(StateFakeDav())
        a.index.setDeclined(core, "I1", sha("T-I1"))
        a.surveyor = { games ->
            val real = a.look(games)
            object : StatesSurvey by real {
                override fun eject(game: LibraryGame) = if (game == idle[0]) Surveyed.Absent else real.eject(game)
            }
        }
        a.full(*idle.toTypedArray())
        assertEquals(1, a.local.statCalls)
    }

    @Test fun aLookWithNoSlotsIsOnlyBelievedForAGameWithNothingToDo() {
        val games = idle.take(8).toTypedArray()
        fun device(dav: StateFakeDav): Device {
            val b = Device(dav, "B", withManual = true)
            b.full(*games) // nothing anywhere: the folder of each game is known from here on
            b.surveyor = { b.look(it) }
            b.recount()
            return b
        }
        // Nothing to do: no folder is read.
        val calm = device(StateFakeDav())
        calm.full(*games)
        assertEquals(0, calm.manual.slotsCalls)

        // The server has states of these games: they are taken on a fresh look at the folder.
        val dav = StateFakeDav()
        val b = device(dav)
        val a = Device(dav, "A", withManual = true)
        a.manual.put(".state", bytes("1"), 1_000)
        a.full(*games)
        b.full(*games)
        assertEquals(8, b.manual.slotsCalls)

        // Another folder than last time: read.
        val moved = device(StateFakeDav())
        moved.manual.place = "another"
        moved.full(*games)
        assertEquals(8, moved.manual.slotsCalls)

        // A game whose eject says its slots changed: read, whatever the look shows.
        val owed = device(StateFakeDav())
        val old = owed.look(games.toList())
        owed.surveyor = { old }
        owed.states.noteEject(games[0], false)
        assertTrue(owed.index.isManualUnsent(core, games[0].saveStem))
        owed.full(*games)
        assertEquals(1, owed.manual.slotsCalls)
    }

    @Test fun aLookNeverNotesADeletionOfStatesTheServerLost() {
        val dav = StateFakeDav()
        val a = Device(dav, "A", withManual = true)
        a.manual.put(".state", bytes("1"), 1_000)
        val games = idle.take(8).toTypedArray()
        a.full(*games)
        assertTrue(games.all { a.index.slotBases(core, it.saveStem).isNotEmpty() })
        dav.files.clear() // nothing of these games on the server any more
        a.recount()
        val place = a.manual.place
        a.surveyor = { games2 ->
            val real = a.look(games2)
            object : StatesSurvey by real {
                override fun noSlotsAt(game: LibraryGame) = place
            }
        }
        a.full(*games)
        assertEquals(8, a.manual.slotsCalls)
        assertTrue(games.all { a.index.deletedManual(core, it.saveStem).isEmpty() })
    }

    @Test fun afterFourLooksThatWentStaleEveryFileIsRead() {
        val a = idleDevice(StateFakeDav())
        a.surveyor = { games ->
            val view = a.look(games)
            a.states.forget("no", "one") // something here changed while it was taken
            view
        }
        a.full(*idle.toTypedArray())
        assertEquals(StateLimits.SURVEY_TAKES, a.surveys)
        assertEquals(20 - StateLimits.SURVEY_TAKES, a.local.statCalls)
    }

    @Test fun aLookOlderThanHalfAMinuteIsTakenAgain() {
        val a = idleDevice(StateFakeDav())
        a.surveyor = { games ->
            if (a.surveys == 1) a.lateNanos += 31_000_000_000L
            a.look(games)
        }
        a.full(*idle.toTypedArray())
        assertEquals(2, a.surveys)
        assertEquals(0, a.local.statCalls)
    }

    @Test fun aLaunchAfterTheLookQueuesNothing() {
        val a = idleDevice(StateFakeDav())
        a.surveyor = { games -> a.look(games).also { a.playing = true } }
        a.jobsBehindALaunch = 0
        val r = a.full(*idle.toTypedArray())
        assertTrue(r.gameStarted)
        assertEquals(0, a.jobsBehindALaunch)
    }

    @Test fun afterADownloadTheOtherGamesAreSettledFromANewLook() {
        val dav = StateFakeDav()
        val a = idleDevice(dav)
        val b = Device(dav, "B")
        b.local.saves["$core/I1"] = "SAVE".toByteArray()
        b.full(idle[0])
        dav.now = 90_000
        assertEquals(listOf("I1"), b.eject(idle[0], "T-NEW").pushed)
        a.surveyor = a::look
        a.lines.clear()
        assertEquals(listOf("I1"), a.full(*idle.toTypedArray()).pulled)
        assertEquals(2, a.surveys)
        assertTrue(a.lines.single(), " quick_eject=19 " in a.lines.single())
    }

    @Test fun fewGamesGetNoLook() {
        val a = idleDevice(StateFakeDav())
        a.surveyor = a::look
        a.full(*idle.take(7).toTypedArray())
        assertEquals(0, a.surveys)
    }

    // -- ST3 -------------------------------------------------------------------------------------

    @Test fun aLightRunOfUnchangedGamesIsOneRequestPerCoreAndReadsNothingHere() {
        val dav = StateFakeDav()
        val a = Device(dav, "A", withManual = true)
        val games = (1..300).map { game("G$it") }.toTypedArray()
        for (g in games.take(100)) a.write(g, "T-${g.saveStem}")
        a.full(*games)
        for (restart in listOf(false, true)) {
            if (restart) a.restart()
            dav.requests.clear()
            a.jobs = 0
            val r = a.light(*games)
            assertEquals(AutoSyncPolicy.Result.OK, r.result())
            assertEquals(listOf("PROPFIND $dir"), dav.requests)
            assertEquals(0, a.jobs)
        }
    }

    @Test fun aLightRunFindsWhatIsNewAndLeavesARefusedOneAlone() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val h = game("Metroid")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        a.eject(g, "T0")
        a.eject(h, "T0")
        b.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        b.local.saves["$core/Metroid"] = "ANOTHER".toByteArray() // that state is not for this device
        assertEquals(listOf("Zelda"), b.light(g, h).pulled)
        dav.requests.clear()
        b.light(g, h)
        assertEquals(1, dav.requests.size)
        // Its save arrived in this run: looked at again although nothing changed on the server.
        b.local.saves["$core/Metroid"] = "SAVE".toByteArray()
        assertEquals(listOf("Metroid"), b.light(g, h, touched = setOf(h)).pulled)
        // Only the state changed.
        a.eject(g, "T1")
        assertEquals(listOf("Zelda"), b.light(g, h).pulled)
    }

    @Test fun ejectStatesComeFirstTheNewestOnTheServerFirst() {
        val dav = StateFakeDav()
        val a = Device(dav, "A", withManual = true)
        val b = Device(dav, "B", withManual = true)
        val games = listOf(game("Old"), game("New"), game("Mid"))
        a.manual.put(".state", bytes("1"), 1_000)
        for ((g, at) in listOf(games[0] to 1_000L, games[2] to 2_000L, games[1] to 3_000L)) {
            dav.now = at
            a.eject(g, "T-${g.saveStem}")
        }
        for (g in games) b.local.saves["$core/${g.saveStem}"] = "SAVE".toByteArray()
        dav.requests.clear()
        val r = b.light(*games.toTypedArray())
        assertEquals(listOf("New", "Mid", "Old"), r.pulled)
        val lastEject = dav.requests.indexOfLast { it.startsWith("GET") && it.endsWith(".state.auto") }
        val firstManual = dav.requests.indexOfFirst { ".m-" in it }
        assertTrue("${dav.requests}", firstManual > lastEject)
        // One listing for all of them; a game whose slots change is listed again just before that.
        assertEquals(1, dav.requests.take(firstManual).count { it.startsWith("PROPFIND") })
        assertEquals(2, dav.requests.count { it.startsWith("PROPFIND") })
    }

    @Test fun aLaunchBetweenTwoGamesEndsTheRunAndKeepsTheMarks() {
        val dav = StateFakeDav()
        val a = Device(dav, "A")
        val games = listOf(game("One"), game("Two"))
        for (g in games) {
            a.write(g, "T-${g.saveStem}")
            a.states.noteEject(g, true)
        }
        dav.beforePut = { if (it.endsWith(".state.auto.meta")) a.playing = true }
        a.jobsBehindALaunch = 0
        val r = a.light(*games.toTypedArray())
        assertEquals(1, r.pushed.size)
        assertTrue(r.gameStarted)
        assertEquals(AutoSyncPolicy.Result.BUSY, r.result())
        assertEquals(0, a.jobsBehindALaunch) // nothing queued behind (or before) the launch
        assertEquals(1, a.index.unsentGames().size)
        // At the start of a run it is the same answer, not "nothing to do".
        assertEquals(AutoSyncPolicy.Result.BUSY, a.light(*games.toTypedArray()).result())
        dav.beforePut = null
        a.playing = false
        assertEquals(1, a.light(*games.toTypedArray()).pushed.size)
        assertTrue(a.index.unsentGames().isEmpty())
    }

    @Test fun aNewEjectDuringTheUploadOfTheLastStaysOwed() {
        val dav = StateFakeDav()
        val a = Device(dav, "A")
        val g = game("Zelda")
        a.write(g, "T1")
        a.states.noteEject(g, true)
        dav.beforePut = {
            if (it.endsWith(".state.auto.meta")) {
                dav.beforePut = null
                a.write(g, "T2", at = a.now + 1)
                a.states.noteEject(g, true)
            }
        }
        assertEquals(1, a.light(g).pushed.size)
        assertTrue(a.index.isUnsent(core, "Zelda"))
        a.light(g)
        assertEquals("T2", dav.text("$dir/Zelda.state.auto"))
        assertFalse(a.index.isUnsent(core, "Zelda"))
    }

    @Test fun resultsOfARunThatDidNotFinish() {
        val dav = StateFakeDav()
        val a = Device(dav, "A")
        val g = game("Zelda")
        a.eject(g, "T1")
        dav.down = true
        dav.requests.clear()
        val r = a.full(*(1..50).map { game("G$it") }.toTypedArray())
        assertEquals(1, dav.requests.size) // nobody there: not one time limit per game
        assertEquals(AutoSyncPolicy.Result.UNREACHABLE, r.result())
        assertEquals(AutoSyncPolicy.Result.UNREACHABLE_NO_NET, r.result(hasNetwork = false))
        assertTrue(r.failure is DavFailure.Network)
        dav.down = false
        assertEquals(AutoSyncPolicy.Result.PARTIAL, RunControl().run(1) { Thread.sleep(5); a.full(g) }.result())
        a.enabled = false
        assertEquals(AutoSyncPolicy.Result.OK, a.full(g).result())
        dav.requests.clear()
        a.states.noteEject(g, true)
        assertFalse(a.states.announce(g))
        assertEquals(StateSides.NEITHER, a.states.sides(g, askServer = true))
        assertEquals(StateLaunch.UpToDate(), a.check(g))
        assertTrue(dav.requests.isEmpty())
        assertFalse(a.index.isUnsent(core, "Zelda")) // off: no mark
    }

    // -- the listing answers for games with nothing to do -------------------------------------------

    private val listing = listOf("PROPFIND $dir")
    private fun bothHave(dav: StateFakeDav, a: Device, b: Device, vararg games: LibraryGame) {
        for (g in games) {
            a.eject(g, "T0-${g.saveStem}")
            b.local.saves["$core/${g.saveStem}"] = "SAVE".toByteArray()
        }
        assertEquals(games.size, b.full(*games).pulled.size)
        assertTrue(dav.requests.none { it.startsWith("DELETE") || it.startsWith("MOVE") })
    }

    @Test fun aFullRunOverGamesWithoutACloudStateOnlyLists() {
        val dav = StateFakeDav()
        val a = Device(dav, "A")
        a.eject(game("Zelda"), "T0") // the folder is there
        val games = (1..40).map { game("G$it") }.toTypedArray()
        for (g in games.take(20)) a.write(g, "S-${g.saveStem}") // of an unknown save: never sent
        dav.requests.clear()
        val r = a.full(*games)
        assertEquals(listing, dav.requests)
        assertEquals(AutoSyncPolicy.Result.OK, r.result())
        assertEquals(20, r.skipped.size)
    }

    @Test fun aFullRunOverGamesThatAreTheSameOnBothSidesOnlyLists() {
        val dav = StateFakeDav()
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        val games = arrayOf(game("One"), game("Two"), game("Three"))
        bothHave(dav, a, b, *games)
        b.restart() // what was read is kept in the index
        dav.requests.clear()
        assertEquals(3, b.full(*games).recorded.size)
        assertEquals(listing, dav.requests)
        // The uploader reads each sidecar once.
        dav.requests.clear()
        a.full(*games)
        assertEquals(3, dav.requests.count { it.startsWith("GET") })
        dav.requests.clear()
        a.full(*games)
        assertEquals(listing, dav.requests)
        // One state is for another save: left alone, on the listing's word too.
        a.now += 1_000
        a.write(games[0], "T2", save = "OTHER")
        a.states.noteEject(games[0], true)
        a.states.pushAfterExit(games[0], true)
        b.full(*games)
        dav.requests.clear()
        val r = b.full(*games)
        assertEquals(listing, dav.requests)
        assertEquals(listOf("One: the cloud state goes with another save"), r.skipped)
        assertEquals("T0-One", String(b.local.states["$core/One"]!!))
    }

    @Test fun aChangedSidecarIsReadOnce() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val b = Device(dav, "B")
        bothHave(dav, Device(dav, "A"), b, g)
        dav.seed("$dir/Zelda.state.auto.meta", dav.files["$dir/Zelda.state.auto.meta"]!!.bytes) // the same words, a new ETag
        dav.requests.clear()
        b.full(g)
        assertEquals(listOf("GET $dir/Zelda.state.auto.meta"), dav.requests.filter { it.startsWith("GET") })
        dav.requests.clear()
        b.full(g)
        assertEquals(listing, dav.requests)
    }

    @Test fun whatIsSentTakenOrAskedIsLookedAtAgainFirst() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        bothHave(dav, a, b, g)
        a.full(g)
        val stat = "STAT $dir/Zelda.state.auto"
        fun ownEject(d: Device, state: String) {
            d.now += 1_000
            d.write(g, state)
            d.states.noteEject(g, true)
            dav.requests.clear()
        }
        ownEject(a, "T1") // PUSH
        assertEquals(1, a.full(g).pushed.size)
        assertTrue("${dav.requests}", dav.requests.indexOf(stat) in 0 until dav.requests.indexOfFirst { it.startsWith("COPY") })
        b.full(g) // PULL: its sidecar is read now
        assertEquals("T1", String(b.local.states["$core/Zelda"]!!))
        assertTrue(dav.requests.lastIndexOf(stat) < dav.requests.indexOf("GET $dir/Zelda.state.auto"))
        ownEject(b, "TB")
        b.full(g)
        ownEject(a, "TA") // ASK, also when its sidecar is known
        repeat(2) {
            dav.requests.clear()
            a.full(g)
            assertTrue("${dav.requests}", stat in dav.requests)
            assertEquals(1, a.states.questions().size)
        }
        assertTrue(dav.requests.none { it.startsWith("PUT") || it.startsWith("COPY") })
    }

    @Test fun aKnownStateThatIsTakenIsStillLookedAtAgain() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        a.eject(g, "T0")
        b.local.saves["$core/Zelda"] = "OTHER".toByteArray()
        b.full(g) // not for this device: its sidecar is kept
        b.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        dav.requests.clear()
        assertEquals(1, b.full(g).pulled.size)
        assertEquals("STAT $dir/Zelda.state.auto", dav.requests[1])
    }

    @Test fun aListingOlderThanAMinuteIsNotUsed() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val b = Device(dav, "B")
        bothHave(dav, Device(dav, "A"), b, g)
        for ((seconds, stats) in listOf(59L to 0, 61L to 1)) {
            dav.requests.clear()
            dav.afterList = { b.lateNanos += seconds * 1_000_000_000L }
            b.full(g)
            assertEquals(stats, dav.requests.count { it == "STAT $dir/Zelda.state.auto" })
        }
    }

    @Test fun aStateThatAppearsAfterTheListingIsNotOverwritten() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        a.eject(game("Other"), "x")
        b.write(g, "TB")
        b.states.noteEject(g, true)
        dav.requests.clear()
        dav.afterList = { dav.afterList = null; a.eject(g, "TA") }
        val r = b.full(g)
        assertTrue(r.pushed.isEmpty())
        val puts = dav.requests.filter { it.startsWith("PUT $dir/Zelda.state.auto ") }
        assertEquals(2, puts.size) // A's, and B's that was refused
        assertTrue(puts.all { it.endsWith("CreateOnly)") || it.contains("CreateOnly") })
        assertEquals("TA", dav.text("$dir/Zelda.state.auto"))
        assertEquals(sha("TA"), StateMeta.parse(dav.files["$dir/Zelda.state.auto.meta"]!!.bytes)!!.sha256)
        assertTrue(b.index.isUnsent(core, "Zelda"))
        assertEquals(listOf("Zelda"), b.full(g).asked) // the next run sees both
        assertEquals("TB", String(b.local.states["$core/Zelda"]!!))
    }

    @Test fun aStateThatChangedAfterTheListingIsAskedAboutOrKept() {
        for (otherSave in listOf(false, true)) {
            val dav = StateFakeDav()
            val g = game("Zelda")
            val a = Device(dav, "A")
            val b = Device(dav, "B")
            bothHave(dav, a, b, g)
            b.write(g, "TB")
            b.states.noteEject(g, true)
            val old = dav.files["$dir/Zelda.state.auto"]!!.etag
            dav.afterList = {
                dav.afterList = null
                a.now += 1_000
                a.write(g, "TY", save = if (otherSave) "SAVE Y" else "SAVE")
                a.states.noteEject(g, true)
                assertEquals(1, a.states.pushAfterExit(g, true).pushed.size)
                dav.requests.clear()
            }
            val r = b.full(g)
            assertTrue(dav.requests.none { it.contains(old) }) // never with what the listing showed
            val kept = StateLayout.kept(core, "Zelda", sha("TY"))
            if (otherSave) {
                assertEquals(listOf("Zelda"), r.pushed)
                assertEquals("TY", dav.text(kept))
                assertEquals("TB", dav.text("$dir/Zelda.state.auto"))
            } else {
                assertEquals(listOf("Zelda"), r.asked)
                assertEquals("TY", dav.text("$dir/Zelda.state.auto"))
                assertTrue(dav.requests.none { it.startsWith("PUT") })
            }
        }
    }

    @Test fun anUploadThatIsNotSettledIsNeverJudgedByTheListing() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        bothHave(dav, a, b, g)
        a.full(g)
        a.index.setPending(core, "Zelda", StateIndex.Pending(sha("T9"), 2, 1, sha("SAVE"), "\"gone\""))
        dav.requests.clear()
        a.full(g)
        assertTrue("STAT $dir/Zelda.state.auto" in dav.requests)
    }

    @Test fun theSameStateThatIsNotRecordedIsRecordedFromAFreshLook() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val b = Device(dav, "B")
        bothHave(dav, Device(dav, "A"), b, g)
        b.index.setBase(core, "Zelda", StateIndex.Base(sha("older"), "\"old\""))
        dav.requests.clear()
        b.full(g)
        assertTrue("STAT $dir/Zelda.state.auto" in dav.requests)
        assertEquals(sha("T0-Zelda"), b.index.base(core, "Zelda")!!.sha)
    }

    // -- ST7 -------------------------------------------------------------------------------------

    @Test fun anAnnouncementIsSettledByItsContentOrByAServerTime() {
        val dav = StateFakeDav(now = 1_000_000L)
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        a.eject(g, "T0")
        b.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        b.light(g)
        a.now = 9_999_999_999_999L // A's clock is far off: it decides nothing
        a.write(g, "T1")
        a.states.noteEject(g, true)
        assertTrue(a.states.announce(g))
        assertEquals(StateLaunch.Missing.ANNOUNCED, (b.check(g) as StateLaunch.NotHere).why)
        b.light(g)
        assertEquals(dav.now, b.states.owed().announced.single().serverMs)
        a.light(g)
        assertTrue(a.states.owed().announced.isEmpty()) // never its own
        // Sent within the same second: settled by the content.
        assertTrue(b.check(g) is StateLaunch.Newer)
        b.light(g)
        assertEquals("T1", String(b.local.states["$core/Zelda"]!!))
        assertEquals(StateLaunch.UpToDate(), b.check(g))
        // Another state that is newer by the server's clock answers it as well.
        a.write(g, "T2", at = 7)
        a.states.noteEject(g, true)
        a.states.announce(g)
        dav.now += 5_000
        b.eject(g, "TB")
        assertEquals(StateLaunch.UpToDate(), b.check(g))
        b.light(g)
        assertTrue(b.states.owed().announced.isEmpty())
    }

    @Test fun anAnnouncementIsCreatedOnceAndThenReplacedUnderItsEtag() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val path = "$dir/Zelda.state.auto.next"
        a.write(g, "T1")
        a.states.noteEject(g, true)
        assertTrue(a.states.announce(g)) // no core folder yet: it is made
        a.write(g, "T2", at = 7)
        a.states.noteEject(g, true)
        dav.requests.clear()
        assertTrue(a.states.announce(g))
        assertEquals(listOf("STAT", "PUT"), dav.requests.map { it.substringBefore(' ') })
        assertEquals(sha("T2"), StateMeta.parse(dav.files[path]!!.bytes)!!.sha256)
        // Another device writes in between, once: looked at again. Every time: given up after the second try.
        var others = 1
        dav.beforePut = { if (it == path && others-- > 0) dav.seed(path, "theirs".toByteArray()) }
        a.write(g, "T3", at = 9)
        a.states.noteEject(g, true)
        assertTrue(a.states.announce(g))
        var n = 0
        dav.beforePut = { if (it == path) dav.seed(path, "theirs ${n++}".toByteArray()) }
        a.write(g, "T4", at = 11)
        a.states.noteEject(g, true)
        dav.requests.clear()
        assertFalse(a.states.announce(g))
        assertEquals(2, dav.requests.count { it.startsWith("PUT") })
    }

    @Test fun anAnnouncementIsForgottenAfterFourteenDaysOfTheServersTime() {
        val dav = StateFakeDav(now = 1_000_000L)
        val g = game("Zelda")
        val a = Device(dav, "A")
        a.write(g, "T1")
        a.states.noteEject(g, true)
        a.states.announce(g)
        val b = Device(dav, "B")
        b.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        val day = 24 * 3_600_000L
        b.now = 0L // years behind; the measured skew puts it right
        b.skewMs = dav.now + 13 * day
        assertTrue(b.check(g) is StateLaunch.NotHere)
        b.skewMs = dav.now + 15 * day
        assertEquals(StateLaunch.UpToDate(), b.check(g))
        b.skewMs = null // not measured: it counts
        b.now = Long.MAX_VALUE / 2
        assertTrue(b.check(g) is StateLaunch.NotHere)
    }

    @Test fun anAnnouncementIsNoStateAndTakesNoSpace() {
        val next = "Zelda.state.auto.next"
        assertEquals("slot-saves/_states/mGBA/$next", StateLayout.next(core, "Zelda"))
        assertNull(StateLayout.stemOf(next))
        assertNull(ManualLayout.stemOf(next))
        assertFalse(ManualLayout.belongsTo("Zelda", next))
        assertTrue(CloudCopies.states("Zelda", core, listOf(DavEntry("$dir/$next", false, 300, "\"e\"", 1))).isEmpty())
        assertNull(StateMeta.parse(StateMeta.WITHDRAWN))
        val dav = StateFakeDav()
        dav.seed("$dir/$next", ByteArray(StateLimits.MAX_META_BYTES + 1))
        val b = Device(dav, "B")
        b.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        assertEquals(StateLaunch.UpToDate(), b.check(game("Zelda")))
    }

    @Test fun aDroppedStateIsNotAnnouncedAnyLonger() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        a.eject(g, "T0")
        b.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        b.light(g)
        b.eject(g, "TB")
        a.now += 5_000
        a.write(g, "TA")
        a.states.noteEject(g, true)
        a.states.announce(g)
        assertEquals(listOf("Zelda"), a.light(g).asked)
        assertTrue(b.check(g) is StateLaunch.NotHere) // TA may still come
        assertEquals(CloudStates.StateResolve.Done, a.states.resolveQuestion(g, a.states.questions().single(), keepCloud = true))
        assertEquals(sha("TB"), StateMeta.parse(dav.files["$dir/Zelda.state.auto.next"]!!.bytes)!!.sha256)
        assertEquals(StateLaunch.UpToDate(), b.check(g))
        assertNull(a.index.announced(core, "Zelda"))
        // Stale here, and nothing on the server: taken back. Another device's own announcement stays.
        for (foreign in listOf(false, true)) {
            val h = game("H$foreign")
            a.write(h, "TH")
            a.states.noteEject(h, true)
            a.states.announce(h)
            a.local.saves["$core/${h.saveStem}"] = "OTHER SAVE".toByteArray()
            val theirs = StateMeta("c".repeat(64), 5, "-", 1, "C", "v", core, sha("SAVE")).format()
            if (foreign) dav.seed("$dir/${h.saveStem}.state.auto.next", theirs.toByteArray())
            a.light(h)
            val text = dav.text("$dir/${h.saveStem}.state.auto.next")!!
            assertEquals(if (foreign) theirs else String(StateMeta.WITHDRAWN), text)
            assertNull(a.index.announced(core, h.saveStem))
            assertFalse(a.index.isUnsent(core, h.saveStem))
        }
    }

    // -- ST4 -------------------------------------------------------------------------------------

    @Test fun sidesAnswersForEachDevice() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        dav.seed("slot-saves/$core/Zelda.srm", "SAVE".toByteArray())
        assertEquals(StateSides(false, false), a.states.sides(g, true)) // nothing anywhere
        a.write(g, "T0")
        dav.requests.clear()
        assertEquals(StateSides(true, null), a.states.sides(g, false))
        assertTrue(dav.requests.isEmpty())
        a.eject(g, "T0")
        dav.requests.clear()
        assertEquals(StateSides(false, false), a.states.sides(g, true))
        assertEquals(1, dav.requests.size) // the usual case: one stat
        b.write(g, "T0")
        b.full(g)
        b.eject(g, "T1")
        assertEquals(StateSides(false, true), a.states.sides(g, true))
        // Turned down here: not ahead, or every later upload would ask.
        a.index.setDeclined(core, "Zelda", sha("T1"))
        assertEquals(StateSides(false, false), a.states.sides(g, true))
        a.index.setDeclined(core, "Zelda", null)
        // The save on the server moved on without its state.
        dav.seed("slot-saves/$core/Zelda.srm", "SAVE 2".toByteArray())
        assertEquals(StateSides(false, false), a.states.sides(g, true))
        dav.down = true // not known
        assertEquals(StateSides(false, null), a.states.sides(g, true))
        a.local.unreadable.add("$core/Zelda.srm")
        assertNull(a.states.sides(g, false).localAhead)
    }

    /** The sidecar arrived but its answer did not: the state there is this device's own, also after another eject. */
    @Test fun anUploadWhoseAnswerWasLostIsNotAnotherDevices() {
        val inner = StateFakeDav()
        val g = game("Zelda")
        val a = Device(inner, "A")
        inner.seed("slot-saves/$core/Zelda.srm", "SAVE".toByteArray())
        a.eject(g, "T0")
        var gone = false // from then on: the device is offline
        val lossy = object : WebDavApi by inner {
            override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
            override fun get(path: String, maxBytes: Int) = if (gone) DavFailure.Network("offline") else inner.get(path, maxBytes)
            override fun put(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> {
                val r = inner.put(path, bytes, condition)
                if (path.endsWith(".state.auto.meta")) gone = true
                return if (gone) DavFailure.Network("answer lost") else r
            }
        }
        val states = CloudStates(lossy, a.index, a.local, LocalIo.DIRECT, tmp.newFolder(), { "A" }, "v", { false }, { true })
        a.write(g, "T1", at = 100)
        states.noteEject(g, true)
        assertEquals(1, states.pushAfterExit(g, true).errors.size)
        assertEquals(sha("T1"), a.index.pending(core, "Zelda")!!.sha)
        a.write(g, "T2", at = 200)
        a.states.noteEject(g, true)
        assertEquals(StateSides(true, false), a.states.sides(g, askServer = true))
        assertEquals(StateLaunch.UpToDate(), a.check(g))
        val r = a.light(g)
        assertTrue(r.asked.isEmpty())
        assertEquals(1, r.pushed.size)
        assertEquals("T2", inner.text("$dir/Zelda.state.auto"))
    }

    @Test fun aLaunchDoesNotCloseAnOpenQuestion() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        a.eject(g, "TA")
        b.write(g, "TB")
        assertEquals(listOf("Zelda"), b.full(g).asked)
        b.hold = { b.playing = true; "a game is running" }
        assertTrue(b.full(g).gameStarted)
        assertEquals(1, b.states.questions().size)
        // The save itself is not clean: the question waits for it, as before.
        b.playing = false
        b.hold = { "the save needs your choice first (CHOOSE SAVES)" }
        b.full(g)
        assertTrue(b.states.questions().isEmpty())
        assertEquals(StateNeedKind.HELD, b.states.needs().single().kind)
    }

    // -- ST12 and T6 -----------------------------------------------------------------------------

    private fun bytes(tag: String) = "state-$tag-".repeat(40).toByteArray()

    @Test fun manualStatesAreFoundByALightRunAndTheirSidecarsReadOnce() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A", withManual = true)
        val b = Device(dav, "B", withManual = true)
        a.manual.put(".state", bytes("1"), 1_000)
        a.states.noteEject(g, stateWritten = false)
        assertEquals(1, a.light(g).manualPushed.size) // the eject wrote no eject state, but may have left Polaroids
        assertEquals(1, b.light(g).manualPulled.size)
        a.manual.put(".state1", bytes("2"), 2_000)
        a.states.noteEject(g, stateWritten = false)
        a.light(g)
        dav.requests.clear()
        b.restart()
        assertEquals(1, b.light(g).manualPulled.size)
        val old = "$dir/${ManualLayout.objectName("Zelda", sha256Hex(bytes("1")))}.meta"
        assertTrue(dav.requests.none { it == "GET $old" })
        b.restart()
        assertNotNull(b.index.slotHash(core, "Zelda", ".state")) // kept: no slot is read again after a restart
    }

    @Test fun aRefusedManualStateWaitsForThePlayerUntilItIsLeft() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A", withManual = true)
        val b = Device(dav, "B", withManual = true)
        a.manual.put(".state", bytes("1"), 1_000)
        a.full(g)
        b.manual.rom = null // a .cue game: cannot be compared
        b.light(g)
        val need = b.states.needs().single()
        assertEquals(StateNeedKind.MANUAL_ROM, need.kind)
        assertEquals(sha256Hex(bytes("1")), need.sha)
        dav.requests.clear()
        b.light(g)
        assertEquals(1, dav.requests.size)
        assertEquals(1, b.states.needs().size)
        b.states.leave(need)
        assertTrue(b.states.needs().isEmpty())
        // It survives a restart, and new content counts again.
        b.restart()
        b.full(g)
        assertTrue(b.states.needs().isEmpty())
        a.manual.put(".state1", bytes("2"), 2_000)
        a.full(g)
        b.light(g)
        assertEquals(sha256Hex(bytes("2")), b.states.needs().single().sha)
    }

    @Test fun pullForUploadsNothing() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A", withManual = true)
        val b = Device(dav, "B", withManual = true)
        a.manual.put(".state", bytes("1"), 1_000)
        a.eject(g, "T1")
        b.manual.put(".state1", bytes("own"), 900)
        b.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        dav.requests.clear()
        val r = b.states.pullFor(listOf(g))
        assertEquals(1, r.manualPulled.size)
        assertEquals(1, r.pulled.size)
        assertEquals(setOf(g), r.settled.toSet())
        assertTrue(dav.requests.none { it.startsWith("PUT") || it.startsWith("COPY") })
        // A state that is here already is not touched, and stays owed.
        b.write(g, "TB", at = 5)
        b.states.noteEject(g, true)
        assertEquals(setOf(g), b.states.pullFor(listOf(g)).settled.toSet())
        assertTrue(b.index.isUnsent(core, "Zelda"))
        dav.down = true
        assertTrue(b.states.pullFor(listOf(game("X"))).settled.isEmpty())
    }

    @Test fun aTinyStateIsShownAtTheLaunchAndNeverTakenByItself() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        a.eject(g, "x".repeat(4_000))
        b.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        b.light(g)
        dav.seed("$dir/Zelda.state.auto", "tiny".toByteArray()) // another tool put it there
        val etag = dav.files["$dir/Zelda.state.auto"]!!.etag
        dav.seed("$dir/Zelda.state.auto.meta", StateMeta(sha("tiny"), 4, etag, 1, "C", "v", core, sha("SAVE")).format().toByteArray())
        assertTrue(b.light(g).pulled.isEmpty())
        assertEquals(StateNeedKind.TINY, b.states.needs().single().kind)
        assertTrue((b.check(g) as StateLaunch.Both).tiny)
    }

    // -- formats ---------------------------------------------------------------------------------

    @Test fun theDiscAndRomLinesRoundTripAndOldSidecarsStillRead() {
        val m = StateMeta("a".repeat(64), 5, "\"e\"", 7, "dev", "v", core, StateMeta.NO_SAVE, "b".repeat(64), 1)
        assertEquals(m, StateMeta.parse(m.format().toByteArray()))
        assertFalse(m.copy(disc = null).format().contains("disc="))
        val old = m.format().lines().filter { !it.startsWith("disc=") && !it.startsWith("rom=") }.joinToString("\n")
        assertEquals(m.copy(rom = RomIdentity.NONE, disc = null), StateMeta.parse(old.toByteArray()))
        assertNull(StateMeta.parse(m.format().replace("disc=1", "disc=-3").toByteArray())!!.disc)
        assertTrue(m.otherRom("c".repeat(64)))
        assertFalse(m.otherRom("b".repeat(64)))
        assertFalse(m.otherRom(null))
        assertFalse(m.copy(rom = RomIdentity.NONE).otherRom("c".repeat(64)))
    }

    @Test fun anOldIndexLoadsAndTheNewLinesSurviveARestart() {
        val f = File(tmp.newFolder(), "i.tsv")
        f.writeText(
            "#slot-cloud-states 1\tacct\nB\tmGBA\tZelda\tsss\t\"e\"\nP\tmGBA\tZelda\tsss\tvvv\t5\n" +
                "XX\tfrom\ta\tlater\tbuild\nM\tmGBA\tZelda\tkk\t9\n",
        )
        val i = StateIndex(f, "acct")
        assertEquals("sss", i.base(core, "Zelda")!!.sha)
        assertEquals("vvv", i.pair(core, "Zelda")!!.save)
        assertFalse(i.isUnsent(core, "Zelda"))
        val meta = StateMeta("a".repeat(64), 5, "\"s\"", 7, "dev", "v", core, "none", RomIdentity.NONE, 2)
        i.noteEject(core, "Zelda", true, StateIndex.Pair("t1", "v1", 3), 1)
        i.setNewer(core, "Zelda", StateIndex.Newer("\"n\"", meta.copy(device = "de\tv"))) // cannot break the line
        i.setNewer(core, "Other", StateIndex.Newer("\"o\"", null))
        i.setAnnounced(core, "Zelda", "t1")
        i.setWithout(core, "Zelda", "etag:\"x\"")
        i.setSnapshot(core, "Zelda", "t0")
        i.leave(core, "Zelda", "rom", "q")
        i.setSidecar(core, "Zelda", "Zelda.m-1.state", "\"m\"", meta.copy(disc = null))
        i.setSlotHash(core, "Zelda", ".state3", StateIndex.SlotHash(1, 2, "h"))
        i.flush()
        val j = StateIndex(f, "acct")
        assertTrue(j.isUnsent(core, "Zelda") && j.isManualUnsent(core, "Zelda"))
        assertEquals(StateIndex.Pair("t1", "v1", 3), j.pair(core, "Zelda"))
        assertEquals(1, j.disc(core, "Zelda", "t1"))
        assertNull(j.disc(core, "Zelda", "t2"))
        assertEquals(StateIndex.Newer("\"n\"", meta), j.newer(core, "Zelda"))
        assertEquals(StateIndex.Newer("\"o\"", null), j.newer(core, "Other"))
        assertEquals("t1", j.announced(core, "Zelda"))
        assertEquals("etag:\"x\"", j.without(core, "Zelda"))
        assertEquals("t0", j.snapshot(core, "Zelda"))
        assertTrue(j.isLeft(core, "Zelda", "rom", "q"))
        assertFalse(j.isLeft(core, "Zelda", "rom", "r"))
        assertEquals(meta.copy(disc = null), j.sidecar(core, "Zelda", "Zelda.m-1.state", "\"m\""))
        assertNull(j.sidecar(core, "Zelda", "Zelda.m-1.state", "\"m2\""))
        assertEquals("h", j.slotHash(core, "Zelda", ".state3")!!.sha)
        assertEquals("sss", j.base(core, "Zelda")!!.sha)
        assertEquals(setOf("kk"), j.knownManual(core, "Zelda"))
        j.forget(core, "Zelda")
        val k = StateIndex(f, "acct")
        assertFalse(k.isUnsent(core, "Zelda"))
        assertNull(k.newer(core, "Zelda"))
        assertEquals(setOf("kk"), k.knownManual(core, "Zelda"))
        k.retire() // the file belongs to the next account
        k.setAnnounced(core, "Zelda", "zz")
        assertFalse(f.readText().contains("zz"))
    }

    // -- a state that is left alone is said once ---------------------------------------------------

    @Test fun aStateOfAnotherSaveIsSaidOnceAlsoAfterARestartAndAgainForANewState() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        a.eject(g, "T1")
        b.local.saves["$core/Zelda"] = "OTHER".toByteArray()
        b.full(g)
        val first = b.states.leftToSay(g)!!
        assertEquals(StateLeftKind.OTHER_SAVE, first.kind)
        assertEquals(sha("T1"), first.sha)
        b.states.said(first)
        assertNull(b.states.leftToSay(g))
        assertEquals(listOf(g), b.states.leftAlone().map { it.game })
        b.restart()
        b.full(g)
        assertNull(b.states.leftToSay(g))
        b.local.saves["$core/Zelda"] = "OTHER2".toByteArray()
        b.full(g)
        assertNull(b.states.leftToSay(g))
        a.eject(g, "T2")
        b.full(g)
        assertEquals(sha("T2"), b.states.leftToSay(g)!!.sha)
    }

    @Test fun theLaunchNotesWhatItLeftAloneAndWritesNothing() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        val c = Device(dav, "C")
        a.eject(g, "T1")
        c.local.saves["$core/Zelda"] = "OTHER".toByteArray()
        dav.requests.clear()
        c.check(g)
        assertEquals(StateLeftKind.OTHER_SAVE, c.states.leftToSay(g)!!.kind)
        assertTrue(dav.requests.none { it.startsWith("PUT") || it.startsWith("COPY") })
        // Its save is the state's again: offered, and nothing is left alone.
        c.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        val found = c.check(g)
        assertTrue(found is StateLaunch.Newer)
        assertNull(c.states.leftToSay(g))
        assertEquals(StateTake.Taken, c.states.takeNewer((found as StateLaunch.Newer).offer))
        assertNull(c.states.leftToSay(g))
    }

    @Test fun aStateOfAnUnknownSaveIsNotedUntilAnEjectPairsIt() {
        val dav = StateFakeDav()
        val g = game("Zelda")
        val a = Device(dav, "A")
        a.write(g, "T1")
        a.check(g)
        val left = a.states.leftToSay(g)!!
        assertEquals(StateLeftKind.NOT_KNOWN, left.kind)
        assertEquals(sha("T1"), left.sha)
        a.full(g)
        assertEquals(StateLeftKind.NOT_KNOWN, a.states.leftToSay(g)!!.kind)
        a.eject(g, "T2")
        assertNull(a.states.leftToSay(g))
        assertTrue(a.states.leftAlone().isEmpty())
    }

    @Test fun onlyWhatThePlayerCanActOnIsSaid() {
        val mine = StateSide("L", 100, 1, "S")
        val theirs = StateSide("R", 100, 1, "T")
        assertNull(StateDecide.leftKind(StateAction.SKIP_UNPAIRED_LOCAL, "S2", mine, theirs))
        assertNull(StateDecide.leftKind(StateAction.PUSH, "S", mine, theirs))
        assertNull(StateDecide.leftKind(StateAction.SKIP_PAIRING, null, null, theirs))
        assertEquals(StateLeftKind.OTHER_SAVE to "R", StateDecide.leftKind(StateAction.UNDECIDED, "S2", mine, theirs))
        assertEquals(StateLeftKind.NOT_KNOWN to "L", StateDecide.leftKind(StateAction.UNDECIDED, "S2", StateSide("L", 100, 1, null), theirs))
    }
}
