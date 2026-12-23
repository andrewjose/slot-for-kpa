package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.cloud.SaveOwners.Input
import fyi.slot.konkr.saves.cloud.SaveOwners.NameRow
import fyi.slot.konkr.saves.cloud.SaveOwners.Named
import fyi.slot.konkr.saves.cloud.SaveOwners.Wanted
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SaveOwnersTest {
    @get:Rule val tmp = TemporaryFolder()

    private val x = "a".repeat(64)
    private val y = "b".repeat(64)
    private val z = "c".repeat(64)
    private val now = 1_800_000_000_000L // 2027-01-15 08:00:00 UTC
    private fun hex(n: Int) = "%064x".format(n)

    private fun check(i: Input) = SaveOwners.check(i)
    private fun ask(why: AskWhy) = OwnerVerdict.Ask(why)

    // ---- the table, row by row (this device's ROM is y) ----

    @Test fun row1NoIdIsLegacyWhateverElseIsTrue() {
        assertSame(OwnerVerdict.Legacy, check(Input(null)))
        assertSame(OwnerVerdict.Legacy, check(Input(null, record = setOf(x), hint = x, rivals = listOf(x), data = true)))
        assertEquals(1, OwnerVerdict.Legacy.row)
    }

    @Test fun row2Listed() {
        assertSame(OwnerVerdict.Ok, check(Input(y, record = setOf(x, y))))
        assertSame(OwnerVerdict.Ok, check(Input(y, record = setOf(y), hint = x, rivals = listOf(x), data = true)))
    }

    @Test fun row3NoRecordButTheEjectStateIsOurs() {
        val v = check(Input(y, hint = y, rivals = listOf(x), data = true))
        assertSame(OwnerVerdict.Adopt, v)
        assertEquals(OwnerWhy.STATE, OwnerVerdict.Adopt.why)
    }

    @Test fun row4TheEjectStateStandsInForAMissingRecord() {
        // row 7
        assertEquals(OwnerVerdict.Append(seed = x), check(Input(y, hint = x, ownRow = true, prevId = x)))
        // row 8
        assertEquals(OwnerVerdict.Different(false), check(Input(y, hint = x, rivals = listOf(x))))
        // row 9
        assertEquals(OwnerVerdict.Different(true), check(Input(y, hint = x, answeredDifferent = true)))
        // row 10
        assertEquals(ask(AskWhy.OTHER_ROM), check(Input(y, hint = x, data = true)))
        assertEquals(ask(AskWhy.OTHER_ROM), check(Input(y, hint = x, ownRow = true, base = true)))
        assertEquals("an empty record counts as none", ask(AskWhy.OTHER_ROM), check(Input(y, record = emptySet(), hint = x)))
    }

    @Test fun row5NothingKnownAndNobodyElse() {
        assertEquals(OwnerVerdict.GoAndRecord(OwnerWhy.FIRST), check(Input(y, data = true)))
        assertEquals(OwnerVerdict.GoAndRecord(OwnerWhy.FIRST), check(Input(y, ownRow = true, rivals = listOf(x), data = true)))
        assertEquals(OwnerVerdict.GoAndRecord(OwnerWhy.BACKFILL), check(Input(y, ownRow = true, base = true)))
        assertEquals("a sidecar without a ROM is no hint", OwnerVerdict.GoAndRecord(OwnerWhy.FIRST), check(Input(y, hint = RomIdentity.NONE)))
        assertEquals("a second copy of the same file is no rival", OwnerVerdict.GoAndRecord(OwnerWhy.FIRST), check(Input(y, rivals = listOf(y), data = true)))
    }

    @Test fun row6TwoUnlaunchedRomsAndOneUnclaimedSave() {
        assertEquals(ask(AskWhy.CONTESTED), check(Input(y, rivals = listOf(x), data = true)))
        assertEquals("a rival with no id counts", ask(AskWhy.CONTESTED), check(Input(y, rivals = listOf(null), data = true)))
        assertEquals(6, check(Input(y, rivals = listOf(x), data = true)).row)
    }

    @Test fun row7ReplacedInPlace() {
        assertEquals(OwnerVerdict.Append(null), check(Input(y, record = setOf(x), ownRow = true, prevId = x, base = true, data = true)))
        assertEquals("another listed ROM elsewhere does not matter", OwnerVerdict.Append(null),
            check(Input(y, record = setOf(x, z), ownRow = true, prevId = x, rivals = listOf(z))))
        // Not without a row, and not when the id accepted before is unknown or not in the record.
        assertEquals(ask(AskWhy.OTHER_ROM), check(Input(y, record = setOf(x), prevId = x)))
        assertEquals(ask(AskWhy.OTHER_ROM), check(Input(y, record = setOf(x), ownRow = true)))
        assertEquals(ask(AskWhy.OTHER_ROM), check(Input(y, record = setOf(x), ownRow = true, prevId = z)))
        assertEquals(ask(AskWhy.OTHER_ROM), check(Input(y, record = setOf(x), ownRow = true, prevId = y)))
    }

    @Test fun row8TheOwnerIsHereToo() {
        assertEquals(OwnerVerdict.Different(false), check(Input(y, record = setOf(x), rivals = listOf(null, x), data = true)))
        assertEquals("the eject state's ROM counts as listed", OwnerVerdict.Different(false),
            check(Input(y, record = setOf(x), hint = z, rivals = listOf(z))))
        assertEquals("played here: ask", ask(AskWhy.OTHER_ROM), check(Input(y, record = setOf(x), ownRow = true, rivals = listOf(x))))
        assertEquals("a rival that is not listed proves nothing", ask(AskWhy.OTHER_ROM), check(Input(y, record = setOf(x), rivals = listOf(z, null))))
    }

    @Test fun row8AsksInsteadWhenTheOwnerWantsThat() {
        val i = Input(y, record = setOf(x), rivals = listOf(x), data = true)
        assertEquals(ask(AskWhy.OTHER_ROM), SaveOwners.check(i, askWhenDifferent = true))
        assertEquals("but never again once answered", OwnerVerdict.Different(true),
            SaveOwners.check(i.copy(answeredDifferent = true), askWhenDifferent = true))
    }

    @Test fun row9AnsweredBefore() {
        assertEquals(OwnerVerdict.Different(true), check(Input(y, record = setOf(x), ownRow = true, answeredDifferent = true)))
    }

    @Test fun row10AnythingElseAsks() {
        assertEquals(ask(AskWhy.OTHER_ROM), check(Input(y, record = setOf(x), data = true)))
        assertEquals(10, check(Input(y, record = setOf(x))).row)
    }

    // ---- what the table leaves open ----

    @Test fun gap1ContestedNameWithoutAnySaveIsNotAQuestion() {
        val i = Input(y, rivals = listOf(x), data = false)
        assertSame(OwnerVerdict.Unclaimed, check(i))
        assertSame(OwnerVerdict.Unclaimed, check(i.copy(rivals = listOf(null))))
        assertFalse("nothing moves, or the first ROM looked at would take a save that appears meanwhile", OwnerVerdict.Unclaimed.goesOn)
        assertEquals("not known is not none", ask(AskWhy.CONTESTED), check(Input(y, rivals = listOf(x))))
        // Everything that knows more still comes first.
        assertEquals(OwnerVerdict.Different(false), check(i.copy(record = setOf(x))))
        assertEquals(OwnerVerdict.Different(false), check(i.copy(hint = x)))
        assertSame(OwnerVerdict.Adopt, check(i.copy(hint = y)))
        assertEquals(ask(AskWhy.OTHER_ROM), check(i.copy(record = setOf(z))))
        assertEquals(OwnerVerdict.Different(true), check(i.copy(answeredDifferent = true)))
        assertEquals("nobody else wants it", OwnerVerdict.GoAndRecord(OwnerWhy.FIRST), check(i.copy(rivals = emptyList())))
    }

    /** I1 for gap 1: what follows the silent first launch, on this device and on the others. */
    @Test fun gap1TheFirstLaunchDoesNotOpenTheNameToTheOtherRom() {
        val first = Input(x, rivals = listOf(y), data = false)
        val other = Input(y, rivals = listOf(x), data = false)
        assertSame(OwnerVerdict.Unclaimed, check(first))
        assertSame(OwnerVerdict.Unclaimed, check(other))
        // x is launched, has a row and a save, and makes the record.
        assertEquals(OwnerVerdict.GoAndRecord(OwnerWhy.FIRST), check(first.copy(ownRow = true, data = true)))
        assertEquals("before the record is there", ask(AskWhy.CONTESTED), check(other.copy(data = true)))
        assertEquals("after", OwnerVerdict.Different(false), check(other.copy(record = setOf(x), data = true)))
        // Another device launched y first and only then sees the record of x.
        assertEquals(ask(AskWhy.OTHER_ROM), check(other.copy(ownRow = true, record = setOf(x), data = true)))
        // Another device has launched neither: x's save waits for the answer, or goes to x by its record.
        assertEquals(ask(AskWhy.CONTESTED), check(first.copy(data = true)))
        assertSame(OwnerVerdict.Ok, check(first.copy(record = setOf(x), data = true)))
    }

    @Test fun gap2SwappedFilesAreNotAnUpdate() {
        // The path held x (accepted), now holds y, and x is still in the library.
        val i = Input(y, ownRow = true, prevId = x, rivals = listOf(x), base = true, data = true)
        assertEquals(ask(AskWhy.SWAPPED), check(i.copy(record = setOf(x))))
        assertEquals("no record yet (new account)", ask(AskWhy.SWAPPED), check(i))
        assertEquals("only the eject state", ask(AskWhy.SWAPPED), check(i.copy(hint = x)))
        assertSame("listed is listed", OwnerVerdict.Ok, check(i.copy(record = setOf(x, y))))
        // A rival nobody hashed yet may be the ROM that was here.
        val unknown = i.copy(rivals = listOf(null))
        assertEquals(ask(AskWhy.SWAPPED), check(unknown.copy(record = setOf(x))))
        assertEquals(ask(AskWhy.SWAPPED), check(unknown.copy(hint = x)))
        assertEquals(ask(AskWhy.SWAPPED), check(unknown))
        assertEquals("the same ROM as before", OwnerVerdict.GoAndRecord(OwnerWhy.BACKFILL), check(unknown.copy(prevId = y)))
    }

    @Test fun gap3TheAnswerDifferentHoldsInEveryRow() {
        val d = Input(y, ownRow = true, base = true, data = true, answeredDifferent = true)
        assertEquals("row 7 must not undo it", OwnerVerdict.Different(true), check(d.copy(record = setOf(x), prevId = x)))
        assertEquals("row 5 must not undo it", OwnerVerdict.Different(true), check(d))
        assertEquals("row 6 must not ask again", OwnerVerdict.Different(true), check(d.copy(ownRow = false, rivals = listOf(x))))
        assertEquals("another device said SAME", ask(AskWhy.ANSWERS_DIFFER), check(d.copy(record = setOf(x, y))))
        assertEquals("the eject state says it is ours", ask(AskWhy.ANSWERS_DIFFER), check(d.copy(hint = y)))
    }

    /** Every combination of the inputs: no ROM goes on into a name that is known to be another ROM's, except row 7. */
    @Test fun everyCombinationKeepsTheGuarantee() {
        val bools = listOf(false, true)
        val rivalSets: List<List<String?>> = listOf(emptyList(), listOf(x), listOf(y), listOf(z), listOf(null), listOf(x, z), listOf(null, x), listOf(x, y))
        var n = 0
        for (record in listOf(null, emptySet(), setOf(x), setOf(y), setOf(z), setOf(x, y), setOf(x, z)))
            for (hint in listOf(null, RomIdentity.NONE, x, y, z)) for (ownRow in bools) for (prev in listOf(null, x, y, z))
                for (base in bools) for (rivals in rivalSets) for (data in bools) for (d in bools) for (strict in bools) {
                    n++
                    val i = Input(y, record, hint, ownRow, prev, base, rivals, data, d)
                    val v = SaveOwners.check(i, strict)
                    val known = record.orEmpty().ifEmpty { setOfNotNull(hint?.takeIf { it != RomIdentity.NONE }) }
                    val others = rivals.filter { it != y }
                    if (v.goesOn) {
                        assertFalse("$i", d)
                        when {
                            y in known -> assertTrue("$i", v === OwnerVerdict.Ok || v === OwnerVerdict.Adopt)
                            known.isEmpty() -> {
                                assertTrue("$i", v is OwnerVerdict.GoAndRecord)
                                assertTrue("$i", ownRow || others.isEmpty())
                                if (ownRow && prev != null && prev != y) assertTrue("$i", prev !in others && null !in others)
                            }
                            else -> {
                                assertTrue("$i", v is OwnerVerdict.Append && ownRow && prev in known && prev !in others && null !in others)
                                val made = SaveOwners.accept(null, (v as OwnerVerdict.Append).seed, y, v.why, "d", now)!!
                                if (record.isNullOrEmpty()) assertEquals("the owner is not left out", setOf(hint, y), made.ids)
                                else assertNull(v.seed)
                            }
                        }
                    }
                    if (v == OwnerVerdict.Different(false)) assertTrue("$i", !ownRow && !strict && others.any { it in known || it == hint })
                    if (v == OwnerVerdict.Different(true)) assertTrue("$i", d && y !in known)
                    val nobody = known.isEmpty() && !ownRow && others.isNotEmpty() && !data && !d
                    assertEquals("$i", nobody, v === OwnerVerdict.Unclaimed)
                }
        assertEquals(7 * 5 * 2 * 4 * 2 * 8 * 2 * 2 * 2, n)
    }

    // ---- the record ----

    private fun rec(vararg lines: String) = (listOf(OwnerRecord.HEADER) + lines).joinToString("\n", postfix = "\n").toByteArray()

    @Test fun recordFormatAndRoundTrip() {
        val r = OwnerRecord.create(x, "od in/3", now, OwnerWhy.FIRST)!!.with(y, "thor", now + 1000, OwnerWhy.SAME)!!
        assertEquals(
            "slot-save-owner 1\nrom\t$x\tod_in_3\t20270115-080000\tfirst\nrom\t$y\tthor\t20270115-080001\tsame\n",
            String(r.format()),
        )
        val back = OwnerRecord.parse(r.format())!!
        assertEquals(r.roms, back.roms)
        assertEquals(setOf(x, y), back.ids)
        assertEquals(OwnerRecord.Rom(y, "thor", "20270115-080001", "same"), back.last)
        assertEquals(listOf("first", "backfill", "state", "same", "replaced"), OwnerWhy.values().map { it.word })
    }

    @Test fun recordKeepsLinesItDoesNotKnow() {
        val bytes = rec("note\tfrom a newer build", "rom\t$x\todin3\t20261220-101112\tfirst\textra", "rom\tnot-an-id\td\ts\tsame")
        val r = OwnerRecord.parse(bytes)!!
        assertEquals(setOf(x), r.ids)
        assertEquals(String(bytes) + "rom\t$y\tthor\t20270115-080000\treplaced\n", String(r.with(y, "thor", now, OwnerWhy.REPLACED)!!.format()))
    }

    @Test fun recordThatDoesNotParse() {
        for (bad in listOf(
            "", "slot-save-owner 1", "slot-save-owner 1\n", "slot-save-owner 2\nrom\t$x\td\ts\tfirst\n", "rom\t$x\td\ts\tfirst\n",
            "slot-save-owner 1\nrom\t${x.uppercase()}\td\ts\tfirst\n", "<html>502</html>",
        )) assertNull(bad, OwnerRecord.parse(bad.toByteArray()))
        assertNull("not UTF-8", OwnerRecord.parse(rec("rom\t$x\td\ts\tfirst") + byteArrayOf(0xC3.toByte(), 0x28)))
        assertNull("too large", OwnerRecord.parse(rec("rom\t$x\td\ts\tfirst", "n".repeat(OwnerRecord.MAX_BYTES))))
        assertNotNull("CRLF and a missing last newline are fine", OwnerRecord.parse("slot-save-owner 1\r\nrom\t$x\td\ts\tfirst".toByteArray()))
    }

    @Test fun recordCapDropsTheOldestThatIsNotFirst() {
        var r = OwnerRecord.create(hex(0), "d", now, OwnerWhy.FIRST)!!
        for (i in 1..15) r = r.with(hex(i), "d", now, OwnerWhy.SAME)!!
        assertEquals(16, r.roms.size)
        r = r.with(hex(16), "d", now, OwnerWhy.SAME)!!
        assertEquals(listOf(0) + (2..16), r.roms.map { it.id.toInt(16) })
        assertSame("already listed: no change", r, r.with(hex(16), "e", now, OwnerWhy.SAME))
        var f = OwnerRecord.parse(rec(*(0..17).map { "rom\t${hex(it)}\td\ts\tfirst" }.toTypedArray()))!!
        f = f.with(y, "d", now, OwnerWhy.SAME)!!
        assertEquals("only first lines: the oldest stays", listOf(hex(0)) + (4..17).map(::hex) + y, f.roms.map { it.id })
    }

    @Test fun recordIsNotGrownPastItsLimit() {
        val r = OwnerRecord.parse(rec("rom\t$x\td\ts\tfirst", "n".repeat(OwnerRecord.MAX_BYTES - 100 - OwnerRecord.HEADER.length)))!!
        assertNull(r.with(y, "device", now, OwnerWhy.SAME))
        assertNull(r.with("nope", "d", now, OwnerWhy.SAME))
        assertNull(OwnerRecord.create("nope", "d", now, OwnerWhy.FIRST))
    }

    @Test fun acceptCreatesOrAppends() {
        val made = SaveOwners.accept(null, x, y, OwnerWhy.SAME, "d", now)!!
        assertEquals(listOf(x to "state", y to "same"), made.roms.map { it.id to it.why })
        assertEquals(listOf(y to "state"), SaveOwners.accept(null, y, y, OwnerWhy.STATE, "d", now)!!.roms.map { it.id to it.why })
        assertEquals(listOf(y), SaveOwners.accept(null, null, y, OwnerWhy.FIRST, "d", now)!!.roms.map { it.id })
        assertEquals("a record that exists needs no seed", listOf(x, y, z), SaveOwners.accept(made, hex(1), z, OwnerWhy.REPLACED, "d", now)!!.roms.map { it.id })
        assertNull("nothing to write", SaveOwners.accept(made, null, y, OwnerWhy.SAME, "d", now))
        assertNull(SaveOwners.accept(null, x, "nope", OwnerWhy.SAME, "d", now))
    }

    @Test fun paths() {
        assertEquals("slot-saves/_ids/mGBA/Game.id", SaveOwners.idFile("mGBA", "Game"))
        assertFalse(CloudLayout.syncable(fyi.slot.konkr.saves.SaveKey(SaveOwners.IDS, "Game", "id")))
    }

    // ---- owners.tsv ----

    private fun file() = File(tmp.newFolder(), "owners.tsv")

    private fun fill(o: OwnersFile) = o.edit {
        fetched("mGBA", "Game", "\"e1\"", OwnerRecord.create(x, "d", now, OwnerWhy.FIRST)!!.with(y, "d", now, OwnerWhy.SAME))
        fetched("mGBA", "Odd", "\"e2\"", null)
        accepted("content://a", "mGBA", "Game", x)
        hold("content://b", "mGBA", "Game", z)
        answeredDifferentGame("content://c", "gpSP", "Game", y)
        firstPassDone()
    }

    private fun assertFilled(v: OwnersFile.View) {
        assertEquals(OwnersFile.CachedRecord("\"e1\"", setOf(x, y)), v.record("mGBA", "Game"))
        assertTrue(v.record("mGBA", "Odd")!!.unreadable)
        assertEquals("an unreadable record lists nobody", listOf(Named("mGBA", "Game", setOf(x, y))), v.records("mGBA"))
        assertEquals(setOf("Game", "Odd"), v.cached("mGBA").keys)
        assertEquals(x, v.acceptedId("content://a", "mGBA", "Game"))
        assertEquals(listOf(OwnersFile.Held("mGBA", "Game", z, "content://b")), v.held())
        assertTrue(v.isHeld("content://b", "mGBA", "Game"))
        assertTrue(v.answeredDifferent("gpSP", "Game", y))
        assertFalse(v.answeredDifferent("mGBA", "Game", y))
        assertTrue(v.firstPassDone)
    }

    @Test fun ownersRoundTrip() {
        val f = file()
        assertTrue(fill(OwnersFile(f)))
        assertEquals(
            "#slot-owners 1\nR\tmGBA\tGame\t\"e1\"\t$x,$y\nR\tmGBA\tOdd\t\"e2\"\t\nU\tcontent://a\tmGBA\tGame\t$x\n" +
                "H\tmGBA\tGame\t$z\tcontent://b\nD\tgpSP\tGame\t$y\nB\tdone\n", f.readText(),
        )
        assertFilled(OwnersFile(f).view())
        val mem = OwnersFile(null)
        fill(mem)
        assertFilled(mem.view())
    }

    @Test fun ownersAccountChangeKeepsOnlyWhatThisDeviceAccepted() {
        val f = file()
        fill(OwnersFile(f))
        f.appendText("Q\tnewer\n")
        OwnersFile(f).edit { accountChanged() }
        assertEquals("#slot-owners 1\nU\tcontent://a\tmGBA\tGame\t$x\n", f.readText())
    }

    @Test fun ownersAnswers() {
        val o = OwnersFile(file())
        o.edit { hold("u", "mGBA", "Game", y); hold("u", "mGBA", "Game", z) }
        assertEquals("one question per ROM and name", listOf(z), o.view().held().map { it.id })
        o.edit { answeredDifferentGame("u", "mGBA", "Game", z) }
        assertTrue(o.view().held().isEmpty())
        assertTrue(o.view().answeredDifferent("mGBA", "Game", z))
        o.edit { answeredSame("u", "mGBA", "Game", z) }
        assertFalse(o.view().answeredDifferent("mGBA", "Game", z))
        assertEquals(z, o.view().acceptedId("u", "mGBA", "Game"))
        o.edit { fetched("mGBA", "Game", "e", null); recordGone("mGBA", "Game") }
        assertNull(o.view().record("mGBA", "Game"))
        o.edit { hold("u", "mGBA", "Game", y); hold("v", "mGBA", "Game", y); release("u", "mGBA", "Game") }
        assertEquals("only that ROM's question", listOf("v"), o.view().held().map { it.uri })
        assertEquals("releasing is no answer", z, o.view().acceptedId("u", "mGBA", "Game"))
    }

    @Test fun ownersDamagedAndUnknownLines() {
        val f = file()
        f.writeText("#slot-owners 1\nR\tmGBA\tGame\te\t$x,oops\nU\tu\tmGBA\tGame\nH\tmGBA\tGame\tbad\tu\nD\tmGBA\nB\n\nQ\tfrom a newer build\nU\tu\tmGBA\tOk\t$x\r\n")
        val o = OwnersFile(f)
        assertNull("fetched again, not trusted in part", o.view().record("mGBA", "Game"))
        assertEquals(x, o.view().acceptedId("u", "mGBA", "Ok"))
        assertTrue(o.view().held().isEmpty())
        assertFalse(o.view().firstPassDone)
        assertTrue(o.edit { firstPassDone(); accepted("u\t2", "mGBA", "Game", x); hold("u", "mGBA", "a\nb", x) })
        assertEquals("#slot-owners 1\nU\tu\tmGBA\tOk\t$x\nB\tdone\nQ\tfrom a newer build\n", f.readText())
    }

    @Test fun ownersTwoInstancesDoNotUndoEachOther() {
        val f = file()
        val a = OwnersFile(f)
        val b = OwnersFile(f)
        a.edit { accepted("1", "mGBA", "A", x) }
        b.edit { accepted("2", "mGBA", "B", y) }
        a.edit { firstPassDone() }
        assertEquals(y, a.view().acceptedId("2", "mGBA", "B"))
        assertEquals(x, b.view().acceptedId("1", "mGBA", "A"))
    }

    @Test fun ownersUnreadableFileIsNotWrittenOver() {
        val dir = tmp.newFolder("owners.tsv") // a folder: reading it fails
        assertFalse(OwnersFile(dir).edit { firstPassDone() })
        assertFalse(OwnersFile(dir).view().firstPassDone)
        assertFalse("not the same as an empty file", OwnersFile(dir).view().readable)
        assertTrue(OwnersFile(file()).view().readable)
        assertTrue(dir.isDirectory)
    }

    // ---- nameFor ----

    private val none = OwnersFile(null).view()
    private val game = Wanted("mGBA", "content://a", "Game", y)
    private fun named(vararg stems: String) = stems.map { Named("mGBA", it, setOf(x, y)) }

    @Test fun nameForOrder() {
        fun pick(vararg s: String) = SaveOwners.nameFor(game, named(*s), emptyList(), none)?.stem
        assertEquals("the plain name wins", "Game", pick("A", "Game [11112222]", "Game"))
        assertEquals("also in other case", "GAME", pick("A", "GAME"))
        assertEquals("exact before other case", "Game", pick("GAME", "Game"))
        assertEquals("then the shortest", "Game 2", pick("Aaaa [11112222]", "Game 2"))
        assertEquals("then alphabetical", "Game [11112222]", pick("Game [aaaabbbb]", "Game [11112222]"))
        assertNull(pick())
    }

    @Test fun nameForNoClaim() {
        assertNull("no id", SaveOwners.nameFor(game.copy(id = null), named("Game"), emptyList(), none))
        assertNull("not listed", SaveOwners.nameFor(game.copy(id = z), named("Game"), emptyList(), none))
        assertNull("another core", SaveOwners.nameFor(game.copy(core = "gpSP"), named("Game"), emptyList(), none))
        assertNull("has a row", SaveOwners.nameFor(game, named("Game"), listOf(NameRow(game.uri, "Game", "Game [11112222]")), none))
    }

    @Test fun nameForPassesOverHeldAndRefusedNames() {
        val both = named("Game", "Game [bbbbbbbb]")
        assertEquals("Game [bbbbbbbb]", SaveOwners.nameFor(game, both, listOf(NameRow("content://other", "Game", "GAME")), none)?.stem)
        assertNull(SaveOwners.nameFor(game, named("Game"), listOf(NameRow("content://other", "Game", "Game")), none))
        val said = OwnersFile(null).apply { edit { answeredDifferentGame(game.uri, "mGBA", "Game", y) } }.view()
        assertEquals("Game [bbbbbbbb]", SaveOwners.nameFor(game, both, emptyList(), said)?.stem)
    }
}
