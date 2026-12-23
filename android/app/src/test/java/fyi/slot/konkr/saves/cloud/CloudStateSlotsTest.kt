package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random

/** Round B, B1: the slot table, the three-way rule per slot and the plan. Pure logic, no engine. */
class CloudStateSlotsTest {
    private fun sha(name: String): String = MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun k(name: String) = SlotDecide.key(sha(name))

    private fun entry(slot: Int, name: String, setAt: Long = 5) = SlotEntry(slot, k(name), 1, "Dev", setAt)
    private fun table(vararg heads: Pair<Int, String>): SlotTable = heads.fold(SlotTable.EMPTY) { t, (s, n) -> t.withHead(entry(s, n)) }
    private fun read(vararg heads: Pair<Int, String>): SlotTableRead = SlotTableRead.Ok(table(*heads))
    private fun local(vararg s: Pair<Int, String>, unchanged: Boolean = true) =
        s.associate { (slot, n) -> slot to SlotLocal(sha(n), 100, 10L + slot, unchanged) }
    private fun bases(vararg s: Pair<Int, String>) = s.associate { (slot, n) -> slot to sha(n) }
    private fun remote(vararg n: String, rom: SlotRom = SlotRom.SAME, aware: Boolean = true) =
        n.mapIndexed { i, x -> SlotRemote(sha(x), 100, 50L + i, rom, aware) }
    private fun input(
        local: Map<Int, SlotLocal> = emptyMap(), bases: Map<Int, String> = emptyMap(), table: SlotTableRead = SlotTableRead.Absent,
        remote: List<SlotRemote> = emptyList(), known: Set<String> = emptySet(), first: Boolean = bases.isEmpty(),
        answers: Map<Int, SlotAnswer> = emptyMap(), pullBlocked: SlotWait? = null, canPush: Boolean = true, serverBytes: Long = 0,
    ) = SlotInput(local, bases, table, remote, known, serverBytes, "Here", 1000, canPush, pullBlocked, answers, first)

    private fun SlotPlan.idle() = uploads.isEmpty() && table == null && bases.isEmpty() && moves.isEmpty() && pulls.isEmpty()
    private fun SlotPlan.heads() = SlotTable.SLOTS.mapNotNull { s -> table?.head(s)?.let { s to it.sha24 } }.toMap()
    private fun SlotPlan.why(slot: Int?) = waiting.single { it.slot == slot }.why
    private val ten = (0..9).map { it to "s$it" }.toTypedArray()
    private val tenNames = ten.map { it.second }.toTypedArray()

    // -- table

    @Test fun tableRoundTripAndLayout() {
        val t = table(3 to "a", 0 to "b", 3 to "c")
        assertEquals("slot-state-slots 1\n0\t${k("b")}\t1\tDev\t5\n3\t${k("c")}\t1\tDev\t5\n3\t${k("a")}\t1\tDev\t5\n", t.format())
        assertEquals(SlotTableRead.Ok(t), SlotTable.parse(t.format().toByteArray()))
        assertEquals(k("c"), t.head(3)!!.sha24)
        assertEquals(setOf(k("a"), k("b"), k("c")), t.named())
        assertEquals(SlotTableRead.Ok(SlotTable.EMPTY), SlotTable.parse(SlotTable.EMPTY.format().toByteArray()))
        assertEquals("slot-saves/_states/mGBA/Game.slots", ManualLayout.tablePath("mGBA", "Game"))
    }

    @Test fun threeTwoZeroDoesNotTakeTheTableForAState() {
        assertNull(ManualLayout.stemOf("Game.slots"))
        assertFalse(ManualLayout.belongsTo("Game", "Game.slots"))
        assertNull(StateLayout.stemOf("Game.slots"))
    }

    @Test fun historyIsCappedAndARestoredStateMovesToTheTop() {
        var t = SlotTable.EMPTY
        for (n in 0..11) t = t.withHead(entry(2, "h$n"))
        assertEquals((11 downTo 2).map { k("h$it") }, t.entries(2).map { it.sha24 })
        t = t.withHead(entry(2, "h5"))
        assertEquals(10, t.entries(2).size)
        assertEquals(k("h5"), t.head(2)!!.sha24)
        assertEquals(1, t.entries(2).count { it.sha24 == k("h5") })
    }

    @Test fun aFullTableFitsTheCapAndADeviceNameCannotBreakALine() {
        var t = SlotTable.EMPTY
        for (s in 0..9) for (n in 0..9) t = t.withHead(SlotEntry(s, sha("$s-$n"), Long.MAX_VALUE, "x\t\n" + "y".repeat(300), Long.MAX_VALUE))
        val bytes = t.format().toByteArray()
        assertTrue("${bytes.size}", bytes.size <= SlotTable.MAX_BYTES)
        assertEquals(SlotTableRead.Ok(t), SlotTable.parse(bytes))
    }

    @Test fun aTornDamagedOrOversizedTableIsUnreadable() {
        fun bad(s: String) = assertTrue(s, SlotTable.parse(s.toByteArray()) is SlotTableRead.Unreadable)
        val good = table(0 to "a", 1 to "b").format()
        val firstEnd = good.indexOf('\n', good.indexOf('\n') + 1)
        // A cut exactly at the end of a line cannot be seen (the server replaces files whole).
        for (cut in 0 until good.length) if (cut != good.indexOf('\n') + 1 && cut != firstEnd + 1) bad(good.take(cut))
        bad(good.replace("slots 1", "slots 2"))
        bad(good + "\n")
        bad(good + good.lines()[1] + "\n") // one state twice in a slot
        val h = SlotTable.HEADER
        for (l in listOf("10\t${k("a")}\t1\td\t1", "+1\t${k("a")}\t1\td\t1", "x\t${k("a")}\t1\td\t1", "1\t${k("a").uppercase()}\t1\td\t1",
            "1\tabc\t1\td\t1", "1\t${k("a")}\t-1\td\t1", "1\t${k("a")}\t1\td", "1\t${k("a")}\t1\td\t1\tmore")) bad("$h\n$l\n")
        bad("$h\n" + (0..10).joinToString("") { "4\t${k("n$it")}\t1\td\t1\n" })
        bad(good + " ".repeat(SlotTable.MAX_BYTES) + "\n")
    }

    // -- the index line

    @Test fun baseLineRoundTrip() {
        val b = SlotBaseLine("mGBA", "Some Game (USA)", 7, sha("a"))
        assertEquals("X\tmGBA\tSome Game (USA)\t7\t${sha("a")}", b.format())
        assertEquals(b, SlotBaseLine.parse(b.format()!!.split('\t')))
        assertNull(SlotBaseLine("mGBA", "a\tb", 7, sha("a")).format())
        assertNull(SlotBaseLine("mGBA", "a\nb", 7, sha("a")).format())
        assertNull(SlotBaseLine("mGBA", "a", 10, sha("a")).format())
        assertNull(SlotBaseLine.parse(listOf("S", "mGBA", "a", "1", "x")))
        assertNull(SlotBaseLine.parse(listOf("X", "mGBA", "a", "+1", "x")))
    }

    /** The index parser of this branch is still 3.2.0's: X lines disturb nothing in it. */
    @Test fun anIndexWithBaseLinesIsReadByTheParserThatDoesNotKnowThem() {
        val f = Files.createTempFile("idx", ".tsv").toFile()
        try {
            StateIndex(f, "acc").apply {
                setBase("mGBA", "G", StateIndex.Base(sha("e"), "\"e1\""))
                noteEject("mGBA", "G", true, null, null)
                addKnownManual("mGBA", "G", sha("m"), 3)
            }
            val plain = f.readText()
            assertFalse(plain.lines().any { it.startsWith("X\t") })
            f.writeText(plain + (0..9).joinToString("") { SlotBaseLine("mGBA", "G", it, sha("x$it")).format() + "\n" })
            val back = StateIndex(f, "acc")
            assertEquals(StateIndex.Base(sha("e"), "\"e1\""), back.base("mGBA", "G"))
            assertEquals(setOf(sha("m")), back.knownManual("mGBA", "G"))
            assertTrue(back.isManualUnsent("mGBA", "G"))
        } finally {
            f.delete()
        }
    }

    // -- the rule for one slot

    @Test fun decideTable() {
        val a = sha("a"); val b = sha("b"); val c = sha("c")
        val rows = listOf(
            Triple(null, null, null) to SlotStep.NONE,
            Triple(a, a, a) to SlotStep.NONE,
            Triple(a, null, a) to SlotStep.RECORD,
            Triple(a, b, a) to SlotStep.RECORD,
            Triple(a, a, b) to SlotStep.PULL,
            Triple(null, null, a) to SlotStep.PULL,
            Triple(a, b, b) to SlotStep.PUSH,
            Triple(a, null, null) to SlotStep.PUSH,
            Triple(a, a, null) to SlotStep.PUSH,
            Triple(a, b, null) to SlotStep.PUSH,
            Triple(a, b, c) to SlotStep.ASK,
            Triple(a, null, b) to SlotStep.ASK,
            Triple(null, a, a) to SlotStep.FORGOTTEN,
            Triple(null, a, b) to SlotStep.PULL,
            Triple(null, a, null) to SlotStep.NONE,
        )
        for ((t, want) in rows) {
            assertEquals("$t", want, SlotDecide.decide(t.first, t.second, t.third))
            assertEquals("$t, head as the table has it", want, SlotDecide.decide(t.first, t.second, t.third?.let(SlotDecide::key)))
        }
    }

    // -- the plan, slot by slot

    @Test fun nothingToDo() {
        assertEquals(SlotPlan(), SlotSync.plan(input()))
        assertEquals(SlotPlan(), SlotSync.plan(input(local(0 to "a"), bases(0 to "a"), read(0 to "a"), remote("a"))))
    }

    @Test fun aNewStateIsUploadedFirstAndNamedOnlyWhenItIsOnTheServer() {
        val p = SlotSync.plan(input(local(4 to "n"), bases(0 to "a"), read(0 to "a"), remote("a")))
        assertEquals(listOf(sha("n")), p.uploads.map { it.sha })
        assertNull(p.table)
        assertEquals(SlotWait.NOT_SENT, p.why(4))
        val q = SlotSync.plan(input(local(4 to "n"), bases(0 to "a"), read(0 to "a"), remote("a", "n")))
        assertEquals(mapOf(0 to k("a"), 4 to k("n")), q.heads())
        assertEquals(bases(4 to "n"), q.bases)
        assertEquals(SlotEntry(4, k("n"), 51, "Here", 1000), q.table!!.head(4))
        assertTrue(q.uploads.isEmpty() && q.waiting.isEmpty())
    }

    @Test fun sameSlotPullReplacesOnlyAnUnchangedSlotThatIsOnTheServerNow() {
        val b = bases(2 to "old")
        val p = SlotSync.plan(input(local(2 to "old"), b, read(2 to "new"), remote("old", "new")))
        assertEquals(listOf(SlotPull(2, sha("new"), 100, 51, sha("old"))), p.pulls)
        assertNull(p.table)
        // The old one was removed from the server: it is sent again, and the slot is not touched.
        val gone = SlotSync.plan(input(local(2 to "old"), b, read(2 to "new"), remote("new")))
        assertTrue(gone.pulls.isEmpty())
        assertEquals(SlotWait.NOT_SENT, gone.why(2))
        assertEquals(listOf(sha("old")), gone.uploads.map { it.sha })
        // Not what its Polaroid link says.
        val changed = SlotSync.plan(input(local(2 to "old", unchanged = false), b, read(2 to "new"), remote("old", "new")))
        assertTrue(changed.pulls.isEmpty())
        assertEquals(SlotWait.NOT_IMPORTED, changed.why(2))
    }

    @Test fun theEleventhPolaroidBecomesTheHeadOfTheSlotItReplaced() {
        val now = local(*ten) + local(0 to "eleven")
        val p = SlotSync.plan(input(now, bases(*ten), read(*ten), remote(*tenNames, "eleven")))
        assertEquals(k("eleven"), p.table!!.head(0)!!.sha24)
        assertEquals(listOf(k("eleven"), k("s0")), p.table!!.entries(0).map { it.sha24 })
        assertEquals(bases(0 to "eleven"), p.bases)
        assertTrue(p.asks.isEmpty() && p.pulls.isEmpty() && p.moves.isEmpty())
    }

    @Test fun aDeleteHereIsNotPropagatedAndDoesNotComeBack() {
        val i = input(local(0 to "a"), bases(0 to "a", 1 to "b"), read(0 to "a", 1 to "b"), remote("a", "b"), known = setOf(sha("a"), sha("b")))
        val p = SlotSync.plan(i)
        assertTrue(p.idle())
        assertEquals(setOf(1), p.forgotten)
        // Another state in that slot is a new one, not the deleted one.
        val other = SlotSync.plan(i.copy(table = read(0 to "a", 1 to "c"), remote = remote("a", "b", "c")))
        assertEquals(listOf(1 to sha("c")), other.pulls.map { it.slot to it.sha })
        // ... but not when that one was deleted here too.
        val both = SlotSync.plan(i.copy(table = read(0 to "a", 1 to "c"), remote = remote("a", "b", "c"), known = setOf(sha("a"), sha("c"))))
        assertTrue(both.pulls.isEmpty())
        assertEquals(bases(1 to "c"), both.bases)
        assertEquals(setOf(1), both.forgotten)
    }

    /** "a" was overwritten in slot 1 by "b", and then somebody restored it into slot 5, which is empty here. */
    @Test fun aRestoredStateReachesADeviceThatHadItOnceButADeletedOneStaysDeleted() {
        val t = SlotTableRead.Ok(SlotTable.EMPTY.withHead(entry(1, "a")).withHead(entry(1, "b")).withHead(entry(5, "a")))
        val i = input(local(1 to "b"), bases(1 to "b"), t, remote("a", "b"), known = setOf(sha("a"), sha("b")))
        assertEquals(listOf(5 to sha("a")), SlotSync.plan(i).pulls.map { it.slot to it.sha })
        fun stays(why: String, x: SlotInput) {
            val p = SlotSync.plan(x)
            assertTrue(why, p.pulls.isEmpty())
            assertEquals(why, sha("a"), p.bases[5])
            assertTrue(why, 5 in p.forgotten)
        }
        stays("deleted here before slot 2 was used again", i.copy(deleted = setOf(sha("a"))))
        stays("the same, and too long ago for the known list", i.copy(deleted = setOf(sha("a")), known = setOf(sha("b"))))
        stays("deleted from another slot here", i.copy(bases = bases(1 to "b", 7 to "a")))
        stays("a first sync cannot tell", i.copy(bases = emptyMap(), first = true))
        // Another states folder: a first sync again, with a state of its own in that slot. It gets a free one, and "a" stays away.
        val clash = SlotSync.plan(input(local(5 to "own"), table = read(5 to "a"), remote = remote("a", "own"), known = setOf(sha("a"))).copy(deleted = setOf(sha("a"))))
        assertEquals(listOf(SlotMove(5, 0, sha("own"))), clash.moves)
        assertTrue(clash.pulls.isEmpty() && clash.asks.isEmpty())
    }

    @Test fun aStateDeletedUnderAnOldVersionStaysDeletedAndItsSlotCanBeUsedAgain() {
        val p = SlotSync.plan(input(table = read(3 to "gone"), remote = remote("gone"), known = setOf(sha("gone"))))
        assertTrue(p.pulls.isEmpty() && p.table == null)
        assertEquals(bases(3 to "gone"), p.bases)
        val q = SlotSync.plan(input(local(3 to "n"), p.bases, read(3 to "gone"), remote("gone", "n"), known = setOf(sha("gone"))))
        assertTrue(q.asks.isEmpty())
        assertEquals(listOf(k("n"), k("gone")), q.table!!.entries(3).map { it.sha24 })
    }

    @Test fun anEmptiedTableNeverEmptiesASlot() {
        val p = SlotSync.plan(input(local(0 to "a"), bases(0 to "a"), SlotTableRead.Absent, remote("a")))
        assertEquals(mapOf(0 to k("a")), p.heads())
        assertTrue(p.pulls.isEmpty())
    }

    @Test fun aHeadThatCannotBeTakenIsNeverPulled() {
        fun why(r: List<SlotRemote>, l: Map<Int, SlotLocal> = local(1 to "a"), blocked: SlotWait? = null, base: Map<Int, String> = bases(1 to "a")): SlotWait {
            val p = SlotSync.plan(input(l, base, read(1 to "h"), remote("a", "mine") + r, pullBlocked = blocked))
            assertTrue(p.pulls.isEmpty() && p.asks.isEmpty() && p.moves.isEmpty() && p.table == null)
            return p.why(1)
        }
        for (l in listOf(local(1 to "a"), emptyMap(), local(1 to "mine"))) {
            val base = if (l.isEmpty()) bases(0 to "z") else bases(1 to "a")
            assertEquals(SlotWait.OTHER_ROM, why(remote("h", rom = SlotRom.OTHER), l, base = base))
            assertEquals(SlotWait.ROM_UNKNOWN, why(remote("h", rom = SlotRom.UNKNOWN), l, base = base))
            assertEquals(SlotWait.HEAD_MISSING, why(emptyList(), l, base = base))
            assertEquals(SlotWait.PLAYING, why(remote("h"), l, SlotWait.PLAYING, base))
            assertEquals(SlotWait.CLOCK_OFF, why(remote("h"), l, SlotWait.CLOCK_OFF, base))
        }
    }

    @Test fun aGameWithoutARomIdStillPushes() {
        val p = SlotSync.plan(input(local(0 to "a", 1 to "n"), bases(0 to "a"), read(0 to "a"), remote("a", "n", rom = SlotRom.UNKNOWN)))
        assertEquals(mapOf(0 to k("a"), 1 to k("n")), p.heads())
    }

    @Test fun downloadOnlyRunsNeverWriteTheTable() {
        val p = SlotSync.plan(input(local(0 to "n"), bases(5 to "z"), read(1 to "h"), remote("n", "h", "old", aware = false), canPush = false))
        assertNull(p.table)
        assertEquals(listOf(1), p.pulls.map { it.slot })
        assertEquals(SlotWait.NO_PUSH, p.why(0))
        assertEquals(SlotWait.NO_PUSH, p.why(null))
        assertTrue(SlotSync.plan(input(local(0 to "n"), canPush = false)).uploads.isEmpty())
    }

    @Test fun theSizeRulesOfTheUnionStillHold() {
        val full = SlotSync.plan(input(local(0 to "n"), serverBytes = ManualLimits.MAX_GAME_TOTAL_BYTES))
        assertTrue(full.uploads.isEmpty())
        assertEquals(listOf(sha("n")), full.overCap.map { it.sha })
        assertEquals(SlotWait.OVER_CAP, full.why(0))
        val big = SlotSync.plan(input(mapOf(0 to SlotLocal(sha("n"), StateLimits.MAX_STATE_BYTES + 1, 1, true))))
        assertTrue(big.uploads.isEmpty())
        assertEquals(SlotWait.TOO_BIG, big.why(0))
    }

    @Test fun anUnreadableSlotIsNeitherEmptyNorReplaced() {
        val l = mapOf(0 to SlotLocal(null, 5, 1, true))
        val p = SlotSync.plan(input(l, bases(1 to "z"), read(0 to "h"), remote("h")))
        assertTrue(p.pulls.isEmpty() && p.moves.isEmpty())
        assertEquals(SlotWait.UNREADABLE, p.why(0))
        val placed = SlotSync.plan(input(l, remote = remote("o", aware = false)))
        assertEquals(listOf(1), placed.pulls.map { it.slot })
    }

    @Test fun theRingGuardHoldsBackPulls() {
        val nine = ten.drop(1).toTypedArray()
        val l = local(*nine) + (0 to SlotLocal(sha("only here"), 100, 1, false))
        val p = SlotSync.plan(input(l, bases(*ten), read(*nine, 0 to "s0", 5 to "new"), remote(*tenNames, "new")))
        assertTrue(p.pulls.isEmpty())
        assertEquals(SlotWait.WOULD_EVICT, p.why(5))
        assertEquals(listOf(sha("only here")), p.uploads.map { it.sha })
        val after = SlotSync.plan(input(l, bases(*ten), read(*nine, 0 to "s0", 5 to "new"), remote(*tenNames, "new", "only here")))
        assertEquals(listOf(5), after.pulls.map { it.slot })
    }

    @Test fun aTableThatCannotBeReadStopsEverythingButTheUploads() {
        val p = SlotSync.plan(input(local(0 to "a", 1 to "n"), bases(0 to "a"), SlotTable.parse("junk".toByteArray()), remote("a", "h")))
        assertNotNull(p.unreadable)
        assertEquals(SlotPlan(uploads = p.uploads, unreadable = p.unreadable), p)
        assertEquals(listOf(sha("n")), p.uploads.map { it.sha })
    }

    // -- both changed

    private val clash = input(local(2 to "mine"), bases(2 to "old"), read(2 to "old", 2 to "theirs"), remote("old", "mine", "theirs"))
    private fun answer(c: SlotChoice, l: String = "mine", h: String = "theirs") = clash.copy(answers = mapOf(2 to SlotAnswer(sha(l), sha(h), c)))

    @Test fun bothChangedAsksWithKeepBothOnlyWhenASlotIsFreeOnBothSides() {
        val p = SlotSync.plan(clash)
        assertEquals(listOf(SlotAsk(2, sha("mine"), sha("theirs"), 0)), p.asks)
        assertTrue(p.idle())
        // Slots 0, 1, 3, 4 used here, 5 to 9 used in the cloud only (and deleted here): none is free on both.
        val l = local(0 to "s0", 1 to "s1", 3 to "s3", 4 to "s4", 2 to "mine")
        val deleted = (5..9).map { it to "s$it" }.toTypedArray()
        val rest = arrayOf(0 to "s0", 1 to "s1", 3 to "s3", 4 to "s4")
        val full = SlotSync.plan(input(l, bases(*rest, *deleted, 2 to "old"), read(*rest, *deleted, 2 to "theirs"), remote(*tenNames, "mine", "theirs")))
        assertEquals(listOf(SlotAsk(2, sha("mine"), sha("theirs"), null)), full.asks)
        // Not asked before this device's state is safe on the server.
        val unsent = SlotSync.plan(clash.copy(remote = remote("old", "theirs")))
        assertTrue(unsent.asks.isEmpty())
        assertEquals(SlotWait.NOT_SENT, unsent.why(2))
    }

    @Test fun keepCloud() {
        val p = SlotSync.plan(answer(SlotChoice.KEEP_CLOUD))
        assertEquals(listOf(SlotPull(2, sha("theirs"), 100, 52, sha("mine"))), p.pulls)
        assertTrue(p.asks.isEmpty() && p.table == null)
        val notImported = answer(SlotChoice.KEEP_CLOUD).let { it.copy(local = local(2 to "mine", unchanged = false)) }
        assertEquals(SlotWait.NOT_IMPORTED, SlotSync.plan(notImported).why(2))
    }

    @Test fun keepThisDevice() {
        val p = SlotSync.plan(answer(SlotChoice.KEEP_DEVICE))
        assertEquals(listOf(k("mine"), k("theirs"), k("old")), p.table!!.entries(2).map { it.sha24 })
        assertEquals(bases(2 to "mine"), p.bases)
        assertTrue(p.asks.isEmpty() && p.pulls.isEmpty())
    }

    @Test fun keepBothMovesThisDevicesStateAndResumesAfterAStop() {
        val p = SlotSync.plan(answer(SlotChoice.KEEP_BOTH))
        assertEquals(mapOf(0 to k("mine"), 2 to k("theirs")), p.heads())
        assertEquals(listOf(SlotMove(2, 0, sha("mine"))), p.moves)
        assertEquals(listOf(SlotPull(2, sha("theirs"), 100, 52, null)), p.pulls)
        // Stopped after the table was written; the answer is gone. Nothing is asked again.
        val again = SlotSync.plan(clash.copy(table = SlotTableRead.Ok(p.table!!)))
        assertEquals(p.moves, again.moves)
        assertEquals(p.pulls, again.pulls)
        assertTrue(again.asks.isEmpty() && again.table == null)
    }

    @Test fun laterAndStaleAnswersKeepTheQuestion() {
        val open = SlotSync.plan(clash)
        assertEquals(open, SlotSync.plan(answer(SlotChoice.LATER)))
        assertEquals(open, SlotSync.plan(answer(SlotChoice.KEEP_CLOUD, l = "older")))
        assertEquals(open, SlotSync.plan(answer(SlotChoice.KEEP_DEVICE, h = "older")))
    }

    // -- first unified sync

    @Test fun theFirstDeviceMakesTheTableFromItsSlots() {
        val p = SlotSync.plan(input(local(0 to "a", 4 to "b"), remote = remote("a", "b", aware = false)))
        assertEquals(mapOf(0 to k("a"), 4 to k("b")), p.heads())
        assertEquals(bases(0 to "a", 4 to "b"), p.bases)
        assertTrue(p.moves.isEmpty() && p.pulls.isEmpty())
    }

    @Test fun firstSyncMatchesByContentAndMovesToFreeNumbers() {
        val p = SlotSync.plan(input(local(0 to "a", 1 to "b", 2 to "c"), table = read(0 to "a", 2 to "b", 5 to "c"), remote = remote("a", "b", "c")))
        assertEquals(bases(0 to "a"), p.bases)
        // c leaves slot 2 before b takes it.
        assertEquals(listOf(SlotMove(2, 5, sha("c")), SlotMove(1, 2, sha("b"))), p.moves)
        assertTrue(p.table == null && p.pulls.isEmpty() && p.asks.isEmpty() && p.waiting.isEmpty())
    }

    @Test fun theSameTenStatesInAnotherOrderAreSwappedWithoutDuplicates() {
        val turned = (0..9).map { it to "s${(it + 3) % 10}" }.toTypedArray()
        val p = SlotSync.plan(input(local(*turned), table = read(*ten), remote = remote(*tenNames)))
        assertTrue(p.table == null && p.pulls.isEmpty() && p.asks.isEmpty() && p.waiting.isEmpty())
        assertTrue(p.moves.all { it.swap })
        val cur = HashMap(turned.associate { (s, n) -> s to sha(n) })
        for (m in p.moves) {
            assertEquals(m.sha, cur[m.from])
            assertEquals(m.other, cur[m.to])
            cur[m.from] = m.other!!
            cur[m.to] = m.sha
        }
        assertEquals(bases(*ten), cur)
    }

    @Test fun aSwapNeedsBothStatesOnTheServerAndUnchanged() {
        val i = input(local(0 to "b", 1 to "n"), table = read(1 to "b"), remote = remote("b"))
        val p = SlotSync.plan(i)
        assertTrue(p.moves.isEmpty() && p.pulls.isEmpty() && p.table == null)
        assertEquals(SlotWait.NOT_SENT, p.why(0))
        val q = SlotSync.plan(i.copy(remote = remote("b", "n")))
        assertEquals(listOf(SlotMove(0, 1, sha("b"), true, sha("n"))), q.moves)
        assertEquals(mapOf(0 to k("n"), 1 to k("b")), q.heads())
        assertEquals(SlotWait.PLAYING, SlotSync.plan(i.copy(remote = remote("b", "n"), pullBlocked = SlotWait.PLAYING)).why(0))
    }

    @Test fun firstSyncClashTakesAFreeSlotAndAsksOnlyWithoutOne() {
        val p = SlotSync.plan(input(local(0 to "mine"), table = read(0 to "theirs"), remote = remote("mine", "theirs")))
        assertEquals(listOf(SlotMove(0, 1, sha("mine"))), p.moves)
        assertEquals(mapOf(0 to k("theirs"), 1 to k("mine")), p.heads())
        assertEquals(listOf(0), p.pulls.map { it.slot })
        assertTrue(p.asks.isEmpty())
        val full = SlotSync.plan(input(local(0 to "mine"), table = read(*ten), remote = remote(*tenNames, "mine")))
        assertEquals(listOf(SlotAsk(0, sha("mine"), sha("s0"), null)), full.asks)
        assertEquals((1..9).toList(), full.pulls.map { it.slot })
    }

    // -- a state is moved only when it is safe, and only to a slot no sync has tied to another

    @Test fun keepBothWaitsForAStateThatIsNotImported() {
        val i = answer(SlotChoice.KEEP_BOTH).let { it.copy(local = local(2 to "mine", unchanged = false)) }
        val p = SlotSync.plan(i)
        assertTrue(p.idle() && p.asks.isEmpty())
        assertEquals(SlotWait.NOT_IMPORTED, p.why(2))
    }

    @Test fun aStateMovesToItsNumberOnlyWhenItIsSafeAndTheNumberWaitsForIt() {
        val i = input(local(0 to "b", unchanged = false), table = read(1 to "b"), remote = remote("b"))
        val p = SlotSync.plan(i)
        assertEquals(SlotWait.NOT_IMPORTED, p.why(0))
        assertTrue("slot 1 is not filled with a second copy", p.idle())
        assertEquals(listOf(SlotMove(0, 1, sha("b"))), SlotSync.plan(i.copy(local = local(0 to "b"))).moves)
    }

    @Test fun slotsThatWereSyncedBeforeAreAskedAboutAndNotSwapped() {
        val p = SlotSync.plan(input(local(0 to "b", 1 to "n"), bases(0 to "a"), read(0 to "c", 1 to "b"), remote("a", "b", "c", "n")))
        assertTrue(p.moves.isEmpty() && p.pulls.isEmpty() && p.table == null)
        assertEquals(listOf(0, 1), p.asks.map { it.slot })
    }

    @Test fun aSlotEmptiedHereIsNotFilledByAMove() {
        val p = SlotSync.plan(input(local(0 to "b"), bases(1 to "b"), read(1 to "b"), remote("b"), known = setOf(sha("b"))))
        assertTrue(p.moves.isEmpty() && p.pulls.isEmpty())
        assertEquals(mapOf(0 to k("b"), 1 to k("b")), p.heads())
        assertEquals(setOf(1), p.forgotten)
    }

    @Test fun theLastFreeSlotIsKeptForAnOpenQuestion() {
        val used = ten.filter { it.first != 2 && it.first != 9 }.toTypedArray()
        val i = input(local(*used, 2 to "mine"), bases(*used, 2 to "old"), read(*used, 2 to "old", 2 to "theirs"),
            remote(*used.map { it.second }.toTypedArray(), "old", "mine", "theirs") + SlotRemote(sha("extra"), 100, 999, SlotRom.SAME))
        val p = SlotSync.plan(i)
        assertEquals(listOf(SlotAsk(2, sha("mine"), sha("theirs"), 9)), p.asks)
        assertEquals(listOf(sha("extra")), p.unplaced)
        assertTrue(p.idle())
    }

    @Test fun aHeadThatIsTooBigIsNotPulled() {
        val big = SlotRemote(sha("h"), StateLimits.MAX_STATE_BYTES + 1, 60, SlotRom.SAME, true)
        val p = SlotSync.plan(input(bases = bases(0 to "z"), table = read(1 to "h"), remote = listOf(big)))
        assertTrue(p.pulls.isEmpty())
        assertEquals(SlotWait.TOO_BIG, p.why(1))
    }

    // -- a 3.2.0 device beside it

    @Test fun statesOfOldBuildsGetAFreeSlotButThoseOfNewBuildsDoNot() {
        val i = input(local(0 to "a"), bases(0 to "a"), read(0 to "a", 1 to "b"), remote("a", "b") + remote("old", aware = false), known = setOf(sha("a")))
        val p = SlotSync.plan(i)
        assertEquals(mapOf(0 to k("a"), 1 to k("b"), 2 to k("old")), p.heads())
        assertEquals(listOf(1 to sha("b"), 2 to sha("old")), p.pulls.map { it.slot to it.sha })
        // The other side of an open question, uploaded but in no slot: not placed a second time.
        assertNull(SlotSync.plan(i.copy(remote = remote("a", "b", "old"))).table)
        // Deleted here before, or made with another ROM.
        assertNull(SlotSync.plan(i.copy(known = setOf(sha("a"), sha("old")))).table)
        assertNull(SlotSync.plan(i.copy(remote = remote("a", "b") + remote("old", rom = SlotRom.OTHER, aware = false))).table)
        val full = SlotSync.plan(input(local(*ten), bases(*ten), read(*ten), remote(*tenNames) + SlotRemote(sha("old"), 100, 999, SlotRom.SAME)))
        assertEquals(listOf(sha("old")), full.unplaced)
        assertTrue(full.idle())
    }

    @Test fun aRaceForOneHeadIsPlannedAgainAndAsks() {
        val mine = input(local(2 to "mine"), bases(2 to "old"), read(2 to "old"), remote("old", "mine", "theirs"))
        assertNotNull(SlotSync.plan(mine).table) // 412: the other device was first
        val p = SlotSync.plan(mine.copy(table = read(2 to "old", 2 to "theirs")))
        assertNull(p.table)
        assertEquals(listOf(2), p.asks.map { it.slot })
    }

    // -- many runs of three devices, one of them on 3.2.0, with stops at any step

    private inner class Device(val name: String) {
        val slots = HashMap<Int, String>()
        val bases = HashMap<Int, String>()
        val known = HashSet<String>()
    }

    private inner class World(seed: Long) {
        val r = Random(seed)
        val objects = LinkedHashMap<String, SlotRemote>()
        var table: SlotTableRead = SlotTableRead.Absent
        var clock = 100L
        var asked = 0

        fun put(sha: String, aware: Boolean) = objects.putIfAbsent(sha, SlotRemote(sha, 100, ++clock, SlotRom.SAME, aware))

        fun input(d: Device, answers: Map<Int, SlotAnswer> = emptyMap()) = SlotInput(
            d.slots.mapValues { SlotLocal(it.value, 100, objects[it.value]?.madeMs ?: clock, true) }, HashMap(d.bases), table,
            objects.values.toList(), HashSet(d.known), 0, d.name, ++clock, answers = answers,
        )

        /** One run, stopped after [stop] steps. True when nothing was left to do. */
        fun sync(d: Device, stop: Int = Int.MAX_VALUE, answer: Boolean = false): Boolean {
            var left = stop
            fun step() = left-- > 0
            for (u in SlotSync.plan(input(d)).uploads) {
                if (!step()) return false
                put(u.sha, true)
                d.known.add(u.sha)
            }
            var p = SlotSync.plan(input(d))
            asked += p.asks.size
            if (answer && p.asks.isNotEmpty()) {
                val c = SlotChoice.values()
                p = SlotSync.plan(input(d, p.asks.associate { it.slot to SlotAnswer(it.localSha, it.headSha, c[r.nextInt(3)]) }))
            }
            assertTrue("${p.waiting}", p.waiting.isEmpty())
            p.table?.let {
                if (!step()) return false
                assertTrue(it.named().all { n -> objects.keys.any { o -> SlotDecide.key(o) == n } })
                table = SlotTable.parse(it.format().toByteArray())
            }
            for (m in p.moves) {
                if (!step()) return false
                assertEquals(m.sha, d.slots[m.from])
                assertEquals(m.other, d.slots[m.to])
                d.slots[m.to] = m.sha
                if (m.swap) d.slots[m.from] = m.other!! else d.slots.remove(m.from)
                d.bases.remove(m.from)
                d.bases[m.to] = m.sha
            }
            for ((s, b) in p.bases) {
                if (!step()) return false
                d.bases[s] = b
                d.known.add(b)
            }
            for (x in p.pulls) {
                if (!step()) return false
                assertEquals(x.replaces, d.slots[x.slot])
                if (x.replaces != null) assertTrue("replaced content is on the server", x.replaces in objects)
                d.slots[x.slot] = x.sha
                d.bases[x.slot] = x.sha
                d.known.add(x.sha)
            }
            return p.idle() && p.asks.isEmpty()
        }
    }

    @Test fun devicesAgreeAfterAnyMixOfPlayDeletesOldBuildsAndStops() {
        var asked = 0
        for (seed in 1L..400L) {
            val w = World(seed)
            val devices = listOf(Device("A"), Device("B"), Device("C"))
            val made = HashSet<String>()
            var n = 0
            // Before the update: a set of states that every device numbered its own way.
            val shared = (0 until w.r.nextInt(11)).map { sha("$seed/shared$it") }
            for (s in shared) w.put(s, false)
            for (d in devices) {
                shared.shuffled(w.r).forEachIndexed { i, s -> d.slots[i] = s }
                d.known.addAll(shared)
            }
            repeat(40) {
                val d = devices[w.r.nextInt(3)]
                when (w.r.nextInt(8)) {
                    0, 1 -> { // a Polaroid; only a slot that is on the server is ever replaced by one here
                        val s = sha("$seed/${n++}")
                        val slot = SlotTable.SLOTS.firstOrNull { it !in d.slots } ?: d.slots.keys.filter { d.slots[it] in w.objects }.shuffled(w.r).firstOrNull()
                        if (slot != null) {
                            d.slots[slot] = s
                            made.add(s)
                        }
                    }
                    2 -> d.slots.keys.toList().shuffled(w.r).firstOrNull()?.takeIf { d.slots[it] in w.objects }?.let { d.slots.remove(it) }
                    3 -> w.put(sha("$seed/${n++}").also { made.add(it) }, false) // a 3.2.0 device
                    4 -> w.sync(d, stop = w.r.nextInt(6))
                    else -> w.sync(d, answer = w.r.nextBoolean())
                }
                for (s in made) assertTrue("seed $seed: a state is gone", s in w.objects || devices.any { s in it.slots.values })
            }
            var rounds = 0
            while (devices.map { w.sync(it, answer = true) }.any { !it }) assertTrue("seed $seed does not settle", ++rounds < 30)
            val t = (w.table as? SlotTableRead.Ok)?.table ?: SlotTable.EMPTY
            for (d in devices) for (s in SlotTable.SLOTS) {
                val here = d.slots[s]?.let(SlotDecide::key)
                // A slot holds its head, or it was deleted here.
                if (here != null) assertEquals("seed $seed ${d.name} slot $s", t.head(s)?.sha24, here)
                else t.head(s)?.let { h -> assertTrue("seed $seed ${d.name} slot $s", d.known.any { SlotDecide.key(it) == h.sha24 }) }
            }
            asked += w.asked
        }
        assertTrue("questions came up", asked > 0)
    }

    @Test fun afterTheUpdateNothingIsAskedWhileASlotIsFreeAndNoDeviceHoldsDoubles() {
        for (seed in 1L..200L) {
            val w = World(seed)
            val devices = listOf(Device("A"), Device("B"), Device("C"))
            // Up to ten states in all: some that every device has under its own numbers, some that only one has.
            val shared = (0 until w.r.nextInt(11)).map { sha("$seed/s$it") }
            var room = 10 - shared.size
            val all = HashSet(shared)
            for (s in shared) w.put(s, false)
            for (d in devices) {
                val own = (0 until w.r.nextInt(room + 1)).map { sha("$seed/${d.name}$it") }
                room -= own.size
                all.addAll(own)
                (0..9).shuffled(w.r).zip(shared + own).forEach { (i, s) -> d.slots[i] = s }
                d.known.addAll(shared)
                var runs = 0
                while (!w.sync(d, stop = w.r.nextInt(8))) assertTrue("seed $seed ${d.name} does not settle: ${SlotSync.plan(w.input(d))}", ++runs < 200)
            }
            repeat(2) { for (d in devices) w.sync(d) }
            assertEquals("seed $seed", 0, w.asked)
            for (d in devices) {
                assertEquals("seed $seed ${d.name}", all.sorted(), d.slots.values.sorted())
                assertEquals("seed $seed ${d.name}", devices[0].slots, d.slots)
            }
        }
    }
}
