package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.AtomicText
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/*
 * Round B, part A: which ROM files a save name belongs to (docs/round-b-spec/SPEC.md A3 and A5).
 *
 * Pure: no Android types, no network. [OwnerRecord] is the server's `_ids/<Core>/<stem>.id`, [OwnersFile] is this
 * device's `owners.tsv`, and [SaveOwners] decides ([SaveOwners.check], [SaveOwners.nameFor]). Ids are [RomIdentity]
 * ids: 64 lower-case hex.
 */

/** Why a ROM is in an owner record (the last field of its line). */
internal enum class OwnerWhy(val word: String) {
    /** The ROM whose sync created the record. */
    FIRST("first"),

    /** As [FIRST], for a name this device had already synced before owner records existed. */
    BACKFILL("backfill"),

    /** Taken from the `rom=` of the name's eject state. */
    STATE("state"),

    /** The player answered SAME GAME. */
    SAME("same"),

    /** The ROM file was replaced in place. */
    REPLACED("replaced"),
}

/**
 * One owner record. Immutable; every line is kept as it was read, so lines (and extra fields) of a newer build
 * survive a rewrite. A record always lists at least one ROM.
 */
internal class OwnerRecord private constructor(private val lines: List<String>) {
    /** One `rom` line. [stamp] is `yyyyMMdd-HHmmss` UTC as written; [device], [stamp] and [why] may be empty. */
    data class Rom(val id: String, val device: String, val stamp: String, val why: String)

    val roms: List<Rom> = lines.mapNotNull(::romOf)

    val ids: Set<String> = roms.mapTo(LinkedHashSet()) { it.id }

    /** The ROM added last ("last: odin3, 2026-12-20" in the question). */
    val last: Rom get() = roms.last()

    fun format(): ByteArray = text(lines).toByteArray(Charsets.UTF_8)

    /**
     * This record with [id] added; the record itself when it lists [id] already. Above [MAX_ROMS] the oldest ROM that
     * is not `first` goes (the lines are in the order they were added; device clocks are not compared). Null when the
     * line cannot be written: not an id, or the record would pass [MAX_BYTES].
     */
    fun with(id: String, device: String, nowMs: Long, why: OwnerWhy): OwnerRecord? {
        if (id in ids) return this
        if (!StateMeta.isSha(id)) return null
        val out = ArrayList(lines)
        while (out.count { romOf(it) != null } >= MAX_ROMS) {
            val old = out.indexOfFirst { l -> romOf(l)?.let { it.why != OwnerWhy.FIRST.word } == true }
            // Only `first` lines (nothing slot writes): the oldest one stays, the next goes.
            out.removeAt(if (old >= 0) old else out.indices.filter { romOf(out[it]) != null }[1])
        }
        out.add(romLine(id, device, nowMs, why))
        return OwnerRecord(out).takeIf { it.format().size <= MAX_BYTES }
    }

    companion object {
        const val HEADER = "slot-save-owner 1"
        const val MAX_ROMS = 16
        const val MAX_BYTES = 8 * 1024

        /** A new record for [id]; null when [id] is not one. */
        fun create(id: String, device: String, nowMs: Long, why: OwnerWhy): OwnerRecord? =
            if (StateMeta.isSha(id)) OwnerRecord(listOf(romLine(id, device, nowMs, why))) else null

        /**
         * Null when it does not parse: another header, not UTF-8, too large, or no readable `rom` line. Such a file
         * counts as absent for reading and must never be written over (see [OwnersFile.CachedRecord.unreadable]).
         */
        fun parse(bytes: ByteArray): OwnerRecord? {
            if (bytes.size > MAX_BYTES) return null
            val text = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
            } catch (e: CharacterCodingException) {
                return null
            }
            val all = text.split('\n').map { it.removeSuffix("\r") }.filter { it.isNotEmpty() }
            if (all.firstOrNull() != HEADER) return null
            return OwnerRecord(all.drop(1)).takeIf { it.roms.isNotEmpty() }
        }

        private fun text(lines: List<String>) = lines.joinToString("\n", prefix = "$HEADER\n", postfix = "\n")

        private fun romLine(id: String, device: String, nowMs: Long, why: OwnerWhy) =
            "rom\t$id\t${CloudLayout.safeDevice(device)}\t${CloudLayout.stamp(nowMs)}\t${why.word}"

        private fun romOf(line: String): Rom? {
            val p = line.split('\t')
            if (p.size < 2 || p[0] != "rom" || !StateMeta.isSha(p[1])) return null
            return Rom(p[1], p.getOrElse(2) { "" }, p.getOrElse(3) { "" }, p.getOrElse(4) { "" })
        }
    }
}

/** What to do with one save name for one ROM. [row]: the row of the A5 table (0 = not in the table), for the log. */
internal sealed class OwnerVerdict(val row: Int) {
    /** The normal three-way decision runs. False: no file of this name moves for this ROM. */
    open val goesOn: Boolean get() = false

    /** The ROM has no id: as before owner records. Write no record. */
    object Legacy : OwnerVerdict(1) { override val goesOn get() = true }

    /** The ROM is listed. Remember it ([OwnersFile.Edit.accepted]). */
    object Ok : OwnerVerdict(2) { override val goesOn get() = true }

    /** No record yet, but the name's eject state was made with this ROM: create the record with [why], go on. */
    object Adopt : OwnerVerdict(3) {
        val why = OwnerWhy.STATE
        override val goesOn get() = true
    }

    /** No record: go on, and create it with [why] once something of this run was pushed, pulled or recorded. */
    data class GoAndRecord(val why: OwnerWhy) : OwnerVerdict(5) { override val goesOn get() = true }

    /** The ROM file was replaced in place: add the new id, go on. [seed]: see [SaveOwners.accept]. */
    data class Append(val seed: String?) : OwnerVerdict(7) {
        val why = OwnerWhy.REPLACED
        override val goesOn get() = true
    }

    /**
     * Two ROMs here could own the name, and it has no file anywhere: nothing to ask about and nothing to sync. The
     * caller writes NOTHING: no registry row, no record, no question. The first launch takes the plain name and then
     * has a row; the other ROM gets its own name by the registry or by row 8. Not in the table (changes/A2.md, gap 1).
     * It does not go on: a file that appears on the server between this check and the plan would be pulled for
     * whichever ROM is looked at first. The next run sees that file and asks.
     */
    object Unclaimed : OwnerVerdict(0)

    /** Another game: this ROM gets a name of its own. [answered]: the player said so (else slot worked it out). */
    data class Different(val answered: Boolean) : OwnerVerdict(if (answered) 9 else 8)

    /** SAME GAME / DIFFERENT GAME. */
    data class Ask(val because: AskWhy) : OwnerVerdict(because.row)
}

internal enum class AskWhy(val row: Int) {
    /** The name belongs to a ROM file that is not this one. */
    OTHER_ROM(10),

    /** Two ROMs here could own a save nobody claimed (the "Two games on this device" text). */
    CONTESTED(6),

    /** This path held the name's ROM, and that ROM is, or may be, still here under another path: moved or swapped, not updated. Gap 2. */
    SWAPPED(0),

    /** The player said DIFFERENT GAME here, and the record (or the eject state) says it is this ROM's. Gap 3. */
    ANSWERS_DIFFER(0),
}

internal object SaveOwners {
    const val IDS = "_ids"

    /**
     * Owner question Q1: when slot can tell by itself that a ROM is another game (row 8), does it ask first? This is
     * the only place that decides it. An answer the player gave (row 9) is never asked again either way.
     */
    const val ASK_WHEN_DIFFERENT = false

    fun idsDir(core: String): String = "${CloudLayout.ROOT}/$IDS/$core"

    fun idFile(core: String, stem: String): String = "${idsDir(core)}/$stem.id"

    /**
     * One save name, one ROM.
     *
     * @property id the ROM's identity; null ONLY when it can never be known (a descriptor, a big image that is no CHD).
     *   An id that is not known YET (not hashed, stopped, unreadable now) must not come here as null: null goes on
     *   without a check. The caller leaves such a game out of the run.
     * @property record the ids of the name's record; null or empty = no (readable) record. A record whose state is not
     *   known (the listing failed) is not "absent": the caller leaves the game out of the run.
     * @property hint the `rom=` of the name's eject state; null or [RomIdentity.NONE] = none. With no
     *   record this is the only sign that a device on 3.2.0 played another ROM, so it must be as fresh as the listing.
     * @property ownRow this URI has a registry row for this name.
     * @property prevId the id this URI was last accepted with under this name (the `U` line).
     * @property base this device has a cloud base for the name's primary file.
     * @property rivals the ids of the other library ROMs of the save family with the same plain stem; null for one whose
     *   id is not known. Copies of this same ROM may be in it, they do not count.
     * @property data the name has a file here or on the server. False ONLY when both were looked at and there is none
     *   (every save place of this device, and a listing of this account that succeeded); not known = true.
     * @property answeredDifferent a `D` line exists for this name and id.
     */
    data class Input(
        val id: String?,
        val record: Set<String>? = null,
        val hint: String? = null,
        val ownRow: Boolean = false,
        val prevId: String? = null,
        val base: Boolean = false,
        val rivals: List<String?> = emptyList(),
        val data: Boolean = true,
        val answeredDifferent: Boolean = false,
    )

    fun check(input: Input, askWhenDifferent: Boolean = ASK_WHEN_DIFFERENT): OwnerVerdict {
        val id = input.id ?: return OwnerVerdict.Legacy
        val record = input.record?.takeIf { it.isNotEmpty() }
        val hint = input.hint?.takeIf { it != RomIdentity.NONE }
        // Row 4: with no record, the eject state's ROM stands in for one.
        val listed = record ?: hint?.let { setOf(it) }
        val mine = listed != null && id in listed

        // The player's own answer comes before everything slot can work out (gap 3).
        if (input.answeredDifferent) {
            return if (mine) OwnerVerdict.Ask(AskWhy.ANSWERS_DIFFER) else OwnerVerdict.Different(answered = true)
        }
        if (mine) return if (record != null) OwnerVerdict.Ok else OwnerVerdict.Adopt

        val rivals = input.rivals.filter { it != id }
        // "Replaced in place" is only true when the ROM that was here is gone (gap 2). A rival that is not known could be it.
        val before = input.prevId?.takeIf { input.ownRow && it != id }
        if (before != null && (before in rivals || null in rivals)) return OwnerVerdict.Ask(AskWhy.SWAPPED)

        if (listed == null) {
            return when {
                input.ownRow || rivals.isEmpty() ->
                    OwnerVerdict.GoAndRecord(if (input.base) OwnerWhy.BACKFILL else OwnerWhy.FIRST)
                input.data -> OwnerVerdict.Ask(AskWhy.CONTESTED)
                else -> OwnerVerdict.Unclaimed
            }
        }
        if (input.ownRow && input.prevId != null && input.prevId in listed) {
            return OwnerVerdict.Append(seed = if (record == null) hint else null)
        }
        val rivalListed = rivals.any { it != null && (it in listed || it == hint) }
        if (!input.ownRow && rivalListed && !askWhenDifferent) return OwnerVerdict.Different(answered = false)
        return OwnerVerdict.Ask(AskWhy.OTHER_ROM)
    }

    /**
     * The record to write when [id] is accepted (every verdict that records, and the answer SAME GAME): [current] with
     * [id] added, or a new one when there is none. [seed] is the eject state's ROM when that stood in for a missing
     * record: a new record lists it first, or its owner would be asked on its own device. Null = nothing to write
     * (listed already, or it cannot be written). Never call this for a record that is there but does not parse
     * ([OwnersFile.CachedRecord.unreadable]).
     */
    fun accept(current: OwnerRecord?, seed: String?, id: String, why: OwnerWhy, device: String, nowMs: Long): OwnerRecord? {
        if (current != null) return current.with(id, device, nowMs, why).takeIf { it !== current }
        if (!StateMeta.isSha(id)) return null
        val first = seed?.takeIf { it != id }?.let { OwnerRecord.create(it, device, nowMs, OwnerWhy.STATE) }
        return if (first != null) first.with(id, device, nowMs, why) else OwnerRecord.create(id, device, nowMs, why)
    }

    /** A ROM that may need a name. [stem]: its plain file stem; [core]: the save folder name. */
    data class Wanted(val core: String, val uri: String, val stem: String, val id: String?)

    /** A record as [nameFor] needs it. */
    data class Named(val core: String, val stem: String, val ids: Set<String>)

    /** A registry row of the game's save family. */
    data class NameRow(val uri: String, val stem: String, val assigned: String)

    /** The save name [stem] is this ROM's by content. */
    data class Claim(val stem: String)

    /**
     * The save name a ROM without a row takes: that of a record of its core that lists it. With several, its plain name
     * wins, then the shortest, then alphabetical order (by code unit, so every device picks the same). Null: the
     * registry decides (the ROM has a row, no id, or no record lists it).
     *
     * Passed over: a name another URI holds (the registry refuses the claim), compared without case as the registry
     * does, and a name the player said is a different game.
     */
    fun nameFor(game: Wanted, records: Collection<Named>, rows: Collection<NameRow>, facts: OwnersFile.View): Claim? {
        val id = game.id ?: return null
        if (rows.any { it.uri == game.uri && it.stem == game.stem }) return null
        val names = records.filter { r ->
            r.core == game.core && id in r.ids &&
                rows.none { it.uri != game.uri && it.assigned.equals(r.stem, ignoreCase = true) } &&
                !facts.answeredDifferent(r.core, r.stem, id)
        }.map { it.stem }
        return names.minWithOrNull(
            compareBy<String>({ if (it == game.stem) 0 else if (it.equals(game.stem, ignoreCase = true)) 1 else 2 }, { it.length })
                .then(naturalOrder()),
        )?.let { Claim(it) }
    }
}

/**
 * `owners.tsv` (null = memory only): the cached records (`R`), what each URI was accepted as (`U`), the open questions
 * (`H`), the DIFFERENT GAME answers (`D`) and whether this account's first full pass ran (`B`).
 *
 * Nothing is cached here: [view] reads the file, [edit] reads, changes and writes it under one process-wide lock, so
 * two instances never undo each other's changes. Take one [view] per run, not one per game. Lines of a kind this build
 * does not know are kept; damaged ones are dropped. A name or URI with a tab or a line break is not stored.
 */
internal class OwnersFile(private val file: File?) {
    data class Name(val core: String, val stem: String)

    /** [ids] empty: the server has a record that this build cannot read. It counts as absent and is never written over. */
    data class CachedRecord(val etag: String, val ids: Set<String>) {
        val unreadable: Boolean get() = ids.isEmpty()
    }

    data class Held(val core: String, val stem: String, val id: String, val uri: String)

    private data class Use(val uri: String, val core: String, val stem: String)
    private data class Answer(val core: String, val stem: String, val id: String)

    open class View internal constructor() {
        private val r = LinkedHashMap<Name, CachedRecord>()
        private val u = LinkedHashMap<Use, String>()
        private val h = LinkedHashSet<Held>()
        private val d = LinkedHashSet<Answer>()
        private var b = false
        private val unknown = ArrayList<String>()

        /** False: the file is there but could not be read. Open questions are then not known, so no game may move files. */
        var readable = true
            internal set

        fun record(core: String, stem: String): CachedRecord? = r[Name(core, stem)]

        /** The readable records of [core]. */
        fun records(core: String): List<SaveOwners.Named> =
            r.filter { (n, c) -> n.core == core && !c.unreadable }.map { (n, c) -> SaveOwners.Named(n.core, n.stem, c.ids) }

        /** Every cached name of [core] with its record, unreadable ones too (to compare ETags with a listing). */
        fun cached(core: String): Map<String, CachedRecord> = r.filterKeys { it.core == core }.mapKeys { it.key.stem }

        /** `prevId`: what [uri] was last accepted with under this name. */
        fun acceptedId(uri: String, core: String, stem: String): String? = u[Use(uri, core, stem)]

        fun held(): List<Held> = h.toList()

        fun isHeld(uri: String, core: String, stem: String): Boolean =
            h.any { it.uri == uri && it.core == core && it.stem == stem }

        fun answeredDifferent(core: String, stem: String, id: String): Boolean = Answer(core, stem, id) in d

        val firstPassDone: Boolean get() = b

        protected fun setRecord(core: String, stem: String, value: CachedRecord?) {
            if (value == null) r.remove(Name(core, stem))
            else if (storable(core, stem, value.etag) && value.ids.all(StateMeta::isSha)) r[Name(core, stem)] = value
        }

        protected fun setUse(uri: String, core: String, stem: String, id: String?) {
            if (id == null) u.remove(Use(uri, core, stem))
            else if (storable(uri, core, stem) && StateMeta.isSha(id)) u[Use(uri, core, stem)] = id
        }

        protected fun setHeld(uri: String, core: String, stem: String, id: String?) {
            h.removeAll { it.uri == uri && it.core == core && it.stem == stem }
            if (id != null && storable(uri, core, stem) && StateMeta.isSha(id)) h.add(Held(core, stem, id, uri))
        }

        protected fun setDifferent(core: String, stem: String, id: String, on: Boolean) {
            if (!on) d.remove(Answer(core, stem, id))
            else if (storable(core, stem) && StateMeta.isSha(id)) d.add(Answer(core, stem, id))
        }

        protected fun setFirstPass(done: Boolean) { b = done }

        protected fun clearAllButUses() {
            r.clear(); h.clear(); d.clear(); b = false
            unknown.clear() // cannot be told apart from facts of the old account
        }

        internal fun load(text: String) {
            for (raw in text.lineSequence()) {
                val line = raw.removeSuffix("\r")
                if (line.isEmpty() || line.startsWith("#")) continue
                val p = line.split('\t')
                when (p[0]) {
                    "R" -> if (p.size == 5) setRecord(p[1], p[2], CachedRecord(p[3], p[4].split(',').filterTo(LinkedHashSet()) { it.isNotEmpty() }))
                    "U" -> if (p.size == 5) setUse(p[1], p[2], p[3], p[4])
                    "H" -> if (p.size == 5) setHeld(p[4], p[1], p[2], p[3])
                    "D" -> if (p.size == 4) setDifferent(p[1], p[2], p[3], true)
                    "B" -> if (p.size == 2 && p[1] == "done") b = true
                    else -> unknown.add(line)
                }
            }
        }

        internal fun text(): String = buildString {
            append(HEADER).append('\n')
            for ((n, c) in r) append("R\t${n.core}\t${n.stem}\t${c.etag}\t${c.ids.joinToString(",")}\n")
            for ((k, id) in u) append("U\t${k.uri}\t${k.core}\t${k.stem}\t$id\n")
            for (x in h) append("H\t${x.core}\t${x.stem}\t${x.id}\t${x.uri}\n")
            for (x in d) append("D\t${x.core}\t${x.stem}\t${x.id}\n")
            if (b) append("B\tdone\n")
            for (l in unknown) append(l).append('\n')
        }

        private fun storable(vararg s: String) = s.all { v -> v.none { it == '\t' || it == '\n' || it == '\r' } }
    }

    class Edit internal constructor() : View() {
        /** What a fetch of the record gave; [record] null = it is there but does not parse. */
        fun fetched(core: String, stem: String, etag: String, record: OwnerRecord?) =
            setRecord(core, stem, CachedRecord(etag, record?.ids ?: emptySet()))

        /** The server has no record of this name (any more). */
        fun recordGone(core: String, stem: String) = setRecord(core, stem, null)

        /** The record lists [id]: remembered for this URI, and its question is closed. */
        fun accepted(uri: String, core: String, stem: String, id: String) {
            setUse(uri, core, stem, id)
            setHeld(uri, core, stem, null)
        }

        /** The verdict was ASK. */
        fun hold(uri: String, core: String, stem: String, id: String) = setHeld(uri, core, stem, id)

        /** SAME GAME, once the record lists [id]. An earlier DIFFERENT answer goes, or it would ask again. */
        fun answeredSame(uri: String, core: String, stem: String, id: String) {
            setDifferent(core, stem, id, false)
            accepted(uri, core, stem, id)
        }

        /** DIFFERENT GAME. The caller holds the name again ([hold]) when the ROM's own name could not be given. */
        fun answeredDifferentGame(uri: String, core: String, stem: String, id: String) {
            setDifferent(core, stem, id, true)
            setHeld(uri, core, stem, null)
        }

        /** A later check did not ask any more (its files are gone, or the ROM has another name now): the question is closed. */
        fun release(uri: String, core: String, stem: String) = setHeld(uri, core, stem, null)

        fun firstPassDone() = setFirstPass(true)

        /** Another account or server: only the `U` lines (facts about this device) stay. */
        fun accountChanged() = clearAllButUses()
    }

    private var memory = ""

    /** What the file says now; empty and not [View.readable] when it cannot be read. */
    fun view(): View = synchronized(LOCK) {
        View().also { v ->
            try {
                v.load(read())
            } catch (e: IOException) {
                v.readable = false
            }
        }
    }

    /** False when the change could not be stored: an unreadable file is never written over. */
    fun edit(change: Edit.() -> Unit): Boolean = synchronized(LOCK) {
        try {
            val e = Edit()
            e.load(read())
            val before = e.text()
            e.change()
            val after = e.text()
            if (after != before) if (file == null) memory = after else AtomicText.write(file, after)
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun read(): String {
        val f = file ?: return memory
        if (!f.exists()) return ""
        return f.readText(Charsets.UTF_8).also { AtomicText.noteEmpty(f, it) }
    }

    private companion object {
        const val HEADER = "#slot-owners 1"
        val LOCK = Any()
    }
}
