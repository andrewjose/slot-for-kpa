package fyi.slot.konkr.saves

import fyi.slot.konkr.Systems
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Library > Saves > Clean Up Save Names.
 *
 * Up to 3.2.0 a second ROM with a file name (another folder, or the same ROM moved) got the save name
 * "Name [1a2b3c4d]". The save name is the ROM's file name now, wherever it is; a game that has such a coded
 * name keeps it until this. The Rust side ([plan]) finds them, and the coded saves of ROMs that are gone; this
 * class does the file part:
 *
 *  - [preview] asks for the plan and checks, per game, whether anything already exists under the
 *    plain name in ANY folder that can hold it: saves in the save folder or slot.'s private
 *    Saves/, states (and their .png pictures) in slot.'s private States/ or the states folder, for
 *    the game's core AND every other core of its save family (mGBA/gpSP/Gambatte, FCEUmm/Nestopia,
 *    Snes9x/bsnes, Genesis Plus GX/PicoDrive: the cores that move saves between each other). A
 *    folder that cannot be listed counts as "exists". Those games are "needs your choice" and are
 *    left alone. A plain-name file that is a byte-for-byte copy of its hashed twin is our own copy
 *    from an earlier unfinished run and does not block.
 *  - [execute] COPIES the hashed-name files to the plain name, create-only. Nothing is ever
 *    overwritten and nothing is deleted (the hashed files stay where they are). Only when every
 *    copy of a game succeeded is that game handed to [apply], which edits SaveNames.tsv. Copies
 *    already made stay when a later step fails; the next preview recognises them as ours, so the
 *    game is never stuck behind its own leftovers.
 *
 * Calls are blocking; run them on the game loader.
 */
internal class SaveNameCleanup(
    private val places: (LibraryGame) -> List<Place>,
    private val plan: (libraryJson: String) -> String,
    private val apply: (fixesJson: String) -> String,
    private val isPlaying: () -> Boolean = { false },
    /** Called on the loader thread with each game that really got its plain name (cloud bookkeeping). */
    private val onRenamed: (LibraryGame, Fix) -> Unit = { _, _ -> },
    /**
     * The plain-name files this tool created and has not yet committed with a rename, with the size and sha-256 of
     * the bytes it wrote. A file in it is our leftover ONLY while it still holds exactly those bytes (or a strict
     * prefix of them: a short write), so a file the game has written to since never counts as ours.
     */
    private val journal: CleanupJournal = MemoryCleanupJournal(),
    /** 3.0.20 (K): log lines (folders read, each game's verdict, why it is blocked). No credentials ever reach here. */
    private val log: (String) -> Unit = {},
    /** 5a: the family's OTHER system folders (saves "with the ROMs"): [Place.checkOnly] places, looked at, never written. */
    private val siblings: (LibraryGame) -> List<Place> = { emptyList() },
    private val homes: Homes = object : Homes {},
) {
    /** The save folder that every copy of a game shares when saves go with the ROMs. */
    interface Homes {
        /** The saves under the plain name go to another copy's folder, not to [game]'s own. */
        fun apart(game: LibraryGame, fix: Fix): Boolean = false

        /** Just before the name is switched: the side that won is the one the next launch goes on with. */
        fun settle(game: LibraryGame, fix: Fix, codedWins: Boolean) {}
    }

    /**
     * A folder that can hold a game's files. [states] picks the state-file naming rule; [core] is
     * the save folder name of the core whose files live there (its extras, such as Geolith's .nv,
     * decide which save files count); null means the game's own core.
     */
    class Place(
        val store: SaveStore,
        val dir: String,
        val states: Boolean,
        val core: String? = null,
        val label: String = "",
        /** 5a: only asked whether the plain name is taken there: nothing is copied or replaced in it. */
        val checkOnly: Boolean = false,
    ) {
        /** The journal key of file [name]: the store's REAL identity (path or tree URI), never a label that survives a folder change. */
        fun key(name: String) = "${store.identity.ifEmpty { label }}|$dir/$name"
    }

    /** What the native planner returns for one coded save (save_names.rs `Fix`). */
    data class Fix(
        val family: String,
        /** The library game it belongs to. */
        val uri: String,
        /** The ROM the coded name was given to: [uri], or one that is gone. */
        val rowUri: String,
        val stem: String,
        val hashed: String,
        /** The name it gets: the plain stem, or "Name [GBA]" when another system has that. */
        val plain: String,
        /** slot. has states of its own under [plain] already. */
        val taken: Boolean = false,
        /** Told to [apply]: the coded save goes on, so slot.'s own files of it go along. */
        val codedWins: Boolean = false,
    )

    /** [overwrite]: [to] is a leftover of ours from an earlier run (journal): replaced by a fresh copy. */
    class Copy(val place: Place, val from: String, val to: String, val overwrite: Boolean = false)

    /**
     * 3.0.20 (K): a plain-name file that is not ours ([plain] in [place]) with its code-name twin [twin] (null when the
     * game has no such file under the code name). Sizes and times for the choice screen (-1 / 0 unknown).
     */
    class Clash(
        val place: Place,
        val plain: String,
        val twin: String?,
        val plainSize: Long,
        val plainMtime: Long,
        val twinSize: Long,
        val twinMtime: Long,
    )

    /** 3.0.20 (K): what the player chose for a "needs your choice" game. */
    enum class Choice {
        /** The code-name files win: each clashing plain file is kept aside (create-only `<name>.kept-<time>`), then replaced. */
        USE_HASHED,

        /** The plain files win: they stay as they are; only files the plain name lacks are copied; the name is switched. */
        KEEP_PLAIN,

        /** The plain files win, and each clashing code-name file is also copied to a visible `<plain> (code xxxx)` name. */
        KEEP_BOTH,
    }

    /**
     * [plainKeys]: the journal keys of every plain-name file of the game found or planned in any place.
     * 3.0.20 (K): [clashes] (plain-name files that are not ours), [unreadable] (a folder could not be listed: no choice
     * is possible until it can) and [reasons] (why it is blocked, for the screen and the log).
     */
    class Item(
        val game: LibraryGame,
        val fix: Fix,
        val copies: List<Copy>,
        val blocked: Boolean,
        val plainKeys: List<String> = emptyList(),
        val clashes: List<Clash> = emptyList(),
        val unreadable: Boolean = false,
        val reasons: List<String> = emptyList(),
    )

    class Preview(val items: List<Item>) {
        val ready: List<Item> get() = items.filter { !it.blocked }
        val needsChoice: List<Item> get() = items.filter { it.blocked }
    }

    class Result(
        val renamed: List<LibraryGame>,
        val needsChoice: List<LibraryGame>,
        val failed: List<LibraryGame>,
        /** A game was running: nothing was copied or changed. */
        val gameRunning: Boolean = false,
    )

    /** @param games every copy of the library ([LibraryIndex.copies]). */
    fun preview(games: List<LibraryGame>): Preview {
        val fixes = parseFixes(plan(libraryJson(games)))
        log("clean up: the planner found ${fixes.size} save(s) with a code in the name")
        val items = ArrayList<Item>()
        for (fix in fixes) {
            val game = games.firstOrNull { it.uri == fix.uri }
                // Another ROM's save, or one named "Game (folder)": this game has the plain name already.
                ?.takeIf { fix.rowUri != fix.uri || it.saveStem == fix.hashed || !CODE.containsMatchIn(fix.hashed) }
                ?.copy(saveStem = fix.hashed)
            if (game == null) {
                log("clean up: '${fix.hashed}' skipped (no library game uses that name now)")
                continue
            }
            val item = classify(game, fix)
            log("clean up: ${game.title}: " + when {
                item.unreadable -> "blocked: ${item.reasons.joinToString("; ")}"
                item.blocked -> "needs your choice: ${item.reasons.joinToString("; ")}"
                else -> "ready, ${item.copies.size} file(s) to copy"
            })
            items.add(item)
        }
        return Preview(items)
    }

    private fun classify(game: LibraryGame, fix: Fix): Item {
        val copies = ArrayList<Copy>()
        val plainKeys = ArrayList<String>()
        val clashes = ArrayList<Clash>()
        val reasons = ArrayList<String>()
        var blocked = fix.taken
        var unreadable = false
        if (fix.taken) reasons.add("slot. has states of its own under the plain name")
        val mine = journal.load()
        for (place in places(game) + siblings(game)) {
            val entries = try {
                place.store.list(place.dir).filter { !it.isDir }
            } catch (e: Exception) {
                // Cannot see the folder (no permission, card not mounted): cannot prove the plain name is free.
                blocked = true
                unreadable = true
                reasons.add("the folder ${placeName(place)} cannot be read (${e.javaClass.simpleName})")
                continue
            }
            log("clean up: read ${placeName(place)}: ${entries.size} file(s)")
            val byName = entries.associateBy { it.name }
            val plainNames = entries.map { it.name }.filter { owns(place, game, fix.plain, it) }
            val hashedNames = if (place.checkOnly) emptyList() else entries.map { it.name }.filter { owns(place, game, fix.hashed, it) }
            val ourCopies = HashSet<String>()
            val leftovers = HashSet<String>()
            for (name in plainNames) {
                plainKeys.add(place.key(name))
                val twin = fix.hashed + name.substring(fix.plain.length)
                if (twin in hashedNames && sameBytes(place, name, twin)) ourCopies.add(name.lowercase())
                else if (isLeftover(place, name, twin.takeIf { it in hashedNames }, mine[place.key(name)])) leftovers.add(name.lowercase())
                else {
                    blocked = true
                    val realTwin = hashedNames.firstOrNull { it.equals(twin, ignoreCase = true) }
                    val p = byName[name]
                    val t = realTwin?.let { byName[it] }
                    clashes.add(Clash(place, name, realTwin, p?.size ?: -1L, p?.mtime ?: 0L, t?.size ?: -1L, t?.mtime ?: 0L))
                }
            }
            for (name in hashedNames) {
                val target = fix.plain + name.substring(fix.hashed.length)
                when {
                    target.lowercase() in ourCopies -> {}
                    target.lowercase() in leftovers -> {
                        val actual = plainNames.first { it.lowercase() == target.lowercase() }
                        copies.add(Copy(place, name, actual, overwrite = true))
                    }
                    else -> {
                        copies.add(Copy(place, name, target))
                        plainKeys.add(place.key(target))
                    }
                }
            }
        }
        if (clashes.isNotEmpty()) {
            reasons.add("files already exist under the plain name: " + clashes.joinToString(", ") { "${placeName(it.place)}/${it.plain}" })
        }
        // A clashing plain file is never also a copy target (the copy would fail create-only): left to the choice.
        val clashTargets = clashes.map { it.place.key(it.plain).lowercase() }.toSet()
        val planned = copies.filter { it.place.key(it.to).lowercase() !in clashTargets }
        return Item(game, fix, planned, blocked, plainKeys.distinct(), clashes, unreadable, reasons)
    }

    private fun placeName(place: Place): String = (place.label.ifEmpty { if (place.states) "states" else "saves" }) + "/" + place.dir

    /** What a preview item would do, to see whether it changed: every copy (place, from, to, overwrite) and the verdict. */
    private fun signature(item: Item): List<String> =
        item.copies.map { "${it.place.key(it.from)}>${it.to}:${it.overwrite}" }.sorted() + "blocked=${item.blocked}" +
            item.clashes.map { "clash:${it.place.key(it.plain)}<${it.twin}:${it.plainSize}:${it.plainMtime}:${it.twinSize}:${it.twinMtime}" }.sorted() +
            "unreadable=${item.unreadable}"

    private fun limitOf(place: Place) = if (place.states) SaveArchiveReader.MAX_STATE else SaveKinds.MAX_SAVE

    /**
     * Whether the plain-name file [name] is a leftover of ours: the journal has an entry for it and it still holds
     * exactly the bytes we wrote, or a strict prefix of them (a short write; proven against the hashed twin while
     * the twin still holds those bytes). Anything else, a game's own progress included, is not ours.
     */
    private fun isLeftover(place: Place, name: String, twin: String?, entry: JournalEntry?): Boolean {
        if (entry == null) return false
        return try {
            val cur = place.store.read(SaveStorePaths.join(place.dir, name), limitOf(place)) ?: return false
            // The entry we were about to write, or (an overwrite that may not have happened) the one it replaces.
            if (cur.size.toLong() == entry.size && sha256Hex(cur) == entry.sha) return true
            entry.old?.let { o -> if (cur.size.toLong() == o.size && sha256Hex(cur) == o.sha) return true }
            if (cur.size.toLong() >= entry.size || twin == null) return false
            val t = place.store.read(SaveStorePaths.join(place.dir, twin), limitOf(place)) ?: return false
            t.size.toLong() == entry.size && sha256Hex(t) == entry.sha && t.copyOfRange(0, cur.size).contentEquals(cur)
        } catch (e: Exception) {
            false
        }
    }

    /** Whether the two files of [place] hold the same bytes (an unreadable or oversized file is "different"). */
    private fun sameBytes(place: Place, a: String, b: String): Boolean = try {
        val limit = if (place.states) SaveArchiveReader.MAX_STATE else SaveKinds.MAX_SAVE
        val x = place.store.read(SaveStorePaths.join(place.dir, a), limit)
        val y = place.store.read(SaveStorePaths.join(place.dir, b), limit)
        x != null && y != null && x.contentEquals(y)
    } catch (e: Exception) {
        false
    }

    /** Whether [name] is one of the files a game with save stem [stem] has in [place] (stem compared without case). */
    private fun owns(place: Place, game: LibraryGame, stem: String, name: String): Boolean {
        if (place.states) {
            if (name.length < stem.length) return false
            return stateMatches(name.substring(0, stem.length), name) &&
                name.substring(0, stem.length).equals(stem, ignoreCase = true)
        }
        return SaveKinds.extsFor(place.core ?: game.core).any { ext -> name.equals("$stem.$ext", ignoreCase = true) }
    }

    /** 3.0.20 (K): what [choose] did. */
    sealed class ChoiceResult {
        data class Renamed(val game: LibraryGame, val keptAside: List<String>, val alternates: List<String>) : ChoiceResult()

        /** Nothing was renamed; [why] says what to do next. Files already copied stay (they are recognised next time). */
        data class Failed(val game: LibraryGame, val why: String) : ChoiceResult()
    }

    /**
     * 3.0.20 (K): resolves a "needs your choice" game with [choice]. Run it under the same exclusive gate as
     * [execute]. The game is looked at again first and nothing happens unless it is exactly what the player saw.
     * Every file written is create-only (kept-aside copies, alternates, and the plain copies through the journal),
     * except the one USE_HASHED overwrite of a clashing plain file, which happens only after that file was kept
     * aside and read back. Nothing is deleted.
     */
    fun choose(item: Item, choice: Choice, nowMs: Long = System.currentTimeMillis()): ChoiceResult {
        val game = item.game
        if (isPlaying()) return ChoiceResult.Failed(game, "a game is running; close it and try again")
        val fresh = try { classify(game, item.fix) } catch (e: Exception) { null }
            ?: return ChoiceResult.Failed(game, "its folders could not be read again")
        if (fresh.unreadable) return ChoiceResult.Failed(game, fresh.reasons.joinToString("; "))
        if (signature(fresh) != signature(item)) return ChoiceResult.Failed(game, "its files changed since you looked; open Clean Up again")
        val fix = fresh.fix
        val plainSrm = "${fix.plain}.${SaveKinds.PRIMARY_EXT}"
        // When the plain side goes on, a file it has in one folder (the save folder) is not brought in from the coded side
        // in another (slot.'s own storage): the two would be taken for one save at the next launch.
        val plainHas = fresh.clashes.filter { !it.place.checkOnly }.mapTo(HashSet()) { it.plain.lowercase() }
        val notLacking = if (choice == Choice.USE_HASHED) emptyList() else fresh.copies.filter { it.to.lowercase() in plainHas }
        val codeSrmComesIn = (fresh.copies - notLacking.toSet()).any { it.to.equals(plainSrm, ignoreCase = true) }
        // The plain side goes on, but its save is in another copy's folder, or is only a state in slot.: a coded file
        // under the plain name would be taken for that save's (NAMES-SPEC R2, sequence 8).
        val nothingComesIn = choice != Choice.USE_HASHED && (homes.apart(game, fix) || (fix.taken && codeSrmComesIn))
        // F2: the plain name has only a resume state / picture / clock of its own (no save to go with it) while the
        // code-name save would come in: no choice can pair them, so one message for all three choices.
        val plainOnlyPairedAll = fresh.clashes.filter { !it.place.checkOnly && it.twin == null && pairedWithSave(it.plain, fix.plain) }
        if (!nothingComesIn && plainOnlyPairedAll.isNotEmpty() && codeSrmComesIn) return ChoiceResult.Failed(game, strayText(plainOnlyPairedAll))
        // C1: a resume state (and its picture) or a real-time clock file belongs to ITS save. Under USE_HASHED a
        // plain-only one would stay next to the code-name save it does not match: refused, with what to do.
        if (choice == Choice.USE_HASHED) {
            val plainOnly = fresh.clashes.filter { !it.place.checkOnly && it.twin == null && pairedWithSave(it.plain, fix.plain) }
            if (plainOnly.isNotEmpty()) {
                return ChoiceResult.Failed(game, plainOnly.joinToString(", ") { it.plain } +
                    " exists only under the plain name and would not match the code-name save; choose KEEP BOTH, " +
                    "or move that file out of the folder by hand and try again")
            }
        }
        // D2: USE_HASHED with a save file that exists only under the plain name while the code-name side brings a
        // resume state / picture / clock: that state would be resumed over the plain save (and its SRAM written over
        // the plain .srm with no kept-aside copy). Refused with the reason.
        if (choice == Choice.USE_HASHED) {
            val plainOnlySaves = fresh.clashes.filter { !it.place.checkOnly && it.twin == null && !it.place.states && !pairedWithSave(it.plain, fix.plain) }
            val bringsState = fresh.copies.any { pairedWithSave(it.to, fix.plain) }
            if (plainOnlySaves.isNotEmpty() && bringsState) {
                return ChoiceResult.Failed(game, plainOnlySaves.joinToString(", ") { it.plain } +
                    " exists only under the plain name, and the code-name side has a resume state or clock without that save; " +
                    "choose KEEP BOTH, or move that file out of the folder by hand and try again")
            }
        }
        // C1: KEEP_PLAIN / KEEP_BOTH never copy the code-name side's resume state or clock into the plain name
        // (KEEP_BOTH keeps them under the "(code ...)" name instead) ... D2: unless the code-name .srm itself is copied
        // in (the plain side had none): then its own resume state and clock come with it, so the pair stays together.
        val srmComesIn = codeSrmComesIn && !nothingComesIn
        if (choice != Choice.USE_HASHED && srmComesIn) {
            val plainPaired = fresh.clashes.filter { !it.place.checkOnly && pairedWithSave(it.plain, fix.plain) }
            if (plainPaired.isNotEmpty()) {
                return ChoiceResult.Failed(game, "the plain name has ${plainPaired.joinToString(", ") { it.plain }} but no save, so the " +
                    "code-name save cannot be copied next to it; choose USE THE CODE-NAME COPY, or move that file out of the folder by hand")
            }
        }
        val held = if (nothingComesIn) fresh.copies else if (choice == Choice.USE_HASHED || srmComesIn) notLacking
            else fresh.copies.filter { it in notLacking || pairedWithSave(it.to, fix.plain) }
        val toCopy = Item(fresh.game, fix, fresh.copies - held.toSet(), fresh.blocked, fresh.plainKeys, fresh.clashes, fresh.unreadable, fresh.reasons)
        val kept = ArrayList<String>()
        val alternates = ArrayList<String>()
        if (choice == Choice.KEEP_BOTH) {
            val sources = fresh.clashes.mapNotNull { c -> c.twin?.let { Triple(c.place, it, c.plain) } } +
                held.map { Triple(it.place, it.from, it.to) }
            for ((place, from, plainName) in sources) {
                val bytes = try {
                    place.store.read(SaveStorePaths.join(place.dir, from), limitOf(place))
                } catch (e: Exception) {
                    null
                } ?: return ChoiceResult.Failed(game, "$from could not be read to keep it")
                val alt = writeAlternate(place, fix, plainName, bytes)
                    ?: return ChoiceResult.Failed(game, "could not keep $from under a \"(code ...)\" name; free some space and try again " +
                        "(a partial copy, if any, is never used and can be deleted by hand)")
                alternates.add("${placeName(place)}/$alt")
            }
        }
        // C3: the copies that create plain files come first; overwriting existing plain files (USE_HASHED) comes LAST.
        if (isPlaying()) return ChoiceResult.Failed(game, "a game started; close it and try again")
        if (!copyAll(toCopy)) return ChoiceResult.Failed(game, "a copy could not be made; run Clean Up again to continue")
        if (choice == Choice.USE_HASHED) {
            for (clash in fresh.clashes) {
                val twin = clash.twin ?: continue
                if (isPlaying()) {
                    return ChoiceResult.Failed(game, "a game started; close it and try again" +
                        if (kept.isEmpty()) "" else " (kept aside so far: ${kept.joinToString(", ")})")
                }
                val store = clash.place.store
                val limit = limitOf(clash.place)
                val plainPath = SaveStorePaths.join(clash.place.dir, clash.plain)
                val twinBytes = try { store.read(SaveStorePaths.join(clash.place.dir, twin), limit) } catch (e: Exception) { null }
                    ?: return ChoiceResult.Failed(game, "${clash.plain}: the code-name copy could not be read" + keptNote(kept))
                val plainBytes = try { store.read(plainPath, limit) } catch (e: Exception) { null }
                    ?: return ChoiceResult.Failed(game, "${clash.plain}: could not be read to keep it aside" + keptNote(kept))
                val aside = keepAside(clash.place, clash.plain, plainBytes, nowMs)
                    ?: return ChoiceResult.Failed(game, "${clash.plain}: could not be kept aside; nothing replaced" + keptNote(kept))
                kept.add("${placeName(clash.place)}/$aside")
                val written = try {
                    store.write(plainPath, twinBytes, createOnly = false) && store.read(plainPath, limit)?.contentEquals(twinBytes) == true
                } catch (e: Exception) {
                    false
                }
                if (!written) return ChoiceResult.Failed(game, "${clash.plain}: the code-name copy could not be written" + keptNote(kept))
            }
        }
        val done = try {
            val codedWins = choice == Choice.USE_HASHED || srmComesIn
            homes.settle(game, fix, codedWins)
            parseUris(apply(fixesJson(listOf(fix.copy(codedWins = codedWins)))))
        } catch (e: Exception) {
            try { onRenamed(game, fix) } catch (x: Exception) { /* bookkeeping only */ }
            return ChoiceResult.Failed(game, "the save name list could not be updated" + keptNote(kept))
        }
        if (game.uri !in done) return ChoiceResult.Failed(game, "the save name list did not take the change" + keptNote(kept))
        journal.remove(fresh.plainKeys + toCopy.copies.map { it.place.key(it.to) })
        try { onRenamed(game, fix) } catch (e: Exception) { /* bookkeeping only */ }
        log("clean up: ${game.title}: $choice done, ${kept.size} kept aside, ${alternates.size} alternate(s), ${held.size} resume/clock file(s) not copied")
        return ChoiceResult.Renamed(game, kept, alternates)
    }

    /** F2: the one message for a plain-name resume state / clock that has no plain save to go with. */
    private fun strayText(stray: List<Clash>): String =
        stray.joinToString(", ") { "${placeName(it.place)}/${it.plain}" } + " belongs to no save under the plain name; " +
            "move it out of that folder by hand (keep it somewhere safe), then run Clean Up again"

    private fun keptNote(kept: List<String>) = if (kept.isEmpty()) "" else " (the plain files replaced so far are kept aside as ${kept.joinToString(", ")})"

    /** C1: a file that only makes sense with its own save: the resume state, its picture, the real-time clock. */
    private fun pairedWithSave(name: String, plain: String): Boolean {
        if (name.length < plain.length) return false
        val rest = name.substring(plain.length).lowercase()
        return rest == ".state.auto" || rest == ".state.auto.png" || rest == ".rtc"
    }

    /**
     * C2: KEEP BOTH's create-only copy under "<plain> (code x)<ext>", or "(code x) 2", "(code x) 3"... when that name
     * holds something else (a partial copy of an earlier try is left alone, never reused). Read back; the name, or null.
     */
    private fun writeAlternate(place: Place, fix: Fix, plainName: String, bytes: ByteArray): String? {
        val first = alternateName(fix, plainName)
        for (n in 1..MAX_ALTERNATES) {
            val alt = if (n == 1) first else alternateName(fix, plainName, n)
            val path = SaveStorePaths.join(place.dir, alt)
            try {
                val wrote = place.store.write(path, bytes, createOnly = true)
                if (place.store.read(path, limitOf(place))?.contentEquals(bytes) == true) return alt
                if (wrote) log("clean up: $alt did not read back the same; trying another name")
            } catch (e: Exception) {
                log("clean up: $alt not written (${e.javaClass.simpleName}); trying another name")
            }
        }
        return null
    }

    /** Create-only `<name>.kept-<yyyyMMdd-HHmmss>` (next free second) holding [bytes], read back; its name, or null. */
    private fun keepAside(place: Place, name: String, bytes: ByteArray, nowMs: Long): String? {
        val fmt = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        for (i in 0 until 10) {
            val aside = "$name.kept-${fmt.format(java.util.Date(nowMs + i * 1000L))}"
            val path = SaveStorePaths.join(place.dir, aside)
            try {
                if (place.store.write(path, bytes, createOnly = true)) {
                    return aside.takeIf { place.store.read(path, limitOf(place))?.contentEquals(bytes) == true }
                }
            } catch (e: Exception) {
                return null
            }
        }
        return null
    }

    fun execute(preview: Preview): Result {
        // A running game keeps writing under the hashed name: copying now would hand the next launch a stale copy.
        if (isPlaying()) return Result(emptyList(), preview.needsChoice.map { it.game }, preview.ready.map { it.game }, gameRunning = true)
        val renamed = ArrayList<LibraryGame>()
        val failed = ArrayList<LibraryGame>()
        val fixes = ArrayList<Fix>()
        val fixed = ArrayList<Item>()
        var running = false
        for (item in preview.ready) {
            if (running || isPlaying()) {
                running = true
                failed.add(item.game)
            } else {
                // The preview may be stale (a state was pulled, a save written, a folder changed since): look again
                // now, and only go on when nothing differs from what the player saw.
                val fresh = try { classify(item.game, item.fix) } catch (e: Exception) { null }
                if (fresh == null || fresh.blocked || signature(fresh) != signature(item)) {
                    failed.add(item.game)
                } else if (copyAll(fresh)) {
                    fixes.add(fresh.fix)
                    fixed.add(fresh)
                } else {
                    failed.add(item.game)
                }
            }
        }
        if (fixes.isNotEmpty()) {
            val done = try {
                for (item in fixed) homes.settle(item.game, item.fix, codedWins = true)
                parseUris(apply(fixesJson(fixes.map { it.copy(codedWins = true) })))
            } catch (e: Exception) {
                // SaveNames.tsv may or may not have been written: the games count as failed, but each one may have
                // been renamed, so the cloud bookkeeping runs for all of them (it only makes the next sync ask).
                for (item in fixed) try { onRenamed(item.game, item.fix) } catch (x: Exception) { /* bookkeeping only */ }
                emptySet()
            }
            for (item in fixed) {
                if (item.game.uri in done) {
                    renamed.add(item.game)
                    // The game owns its plain names now: no journal key of any of them may survive (a later ROM
                    // change must not make a file the game wrote look like our leftover).
                    journal.remove(item.plainKeys + item.copies.map { it.place.key(it.to) })
                    try { onRenamed(item.game, item.fix) } catch (e: Exception) { /* bookkeeping only */ }
                } else failed.add(item.game)
            }
        }
        return Result(renamed, preview.needsChoice.map { it.game }, failed, gameRunning = running)
    }

    /**
     * Copies every file of [item]; false when any copy could not be made. Copies already made stay: they are
     * byte-for-byte twins of the hashed files, which the next preview recognises as ours (they do not block).
     */
    private fun copyAll(item: Item): Boolean {
        for (copy in item.copies) {
            val key = copy.place.key(copy.to)
            var bytes: ByteArray? = null
            var oldEntry: JournalEntry? = null
            try {
                val store = copy.place.store
                val from = SaveStorePaths.join(copy.place.dir, copy.from)
                val to = SaveStorePaths.join(copy.place.dir, copy.to)
                val limit = limitOf(copy.place)
                bytes = store.read(from, limit) ?: return false
                val entry = JournalEntry(bytes.size.toLong(), sha256Hex(bytes))
                if (copy.overwrite) {
                    // A leftover of ours: replaced only while it STILL holds what we wrote (the game may have used it).
                    val twin = copy.from
                    oldEntry = journal.load()[key]
                    val old = oldEntry
                    if (!isLeftover(copy.place, copy.to, twin, old)) {
                        journal.remove(listOf(key))
                        return false
                    }
                    // Both entries stay accepted until the write is confirmed: a crash in between leaves either file.
                    journal.put(key, entry.copy(old = oldEntry?.copy(old = null)))
                    if (!store.write(to, bytes, createOnly = false)) {
                        cleanKey(copy.place, to, key, bytes, oldEntry, copy.from, allowPrefix = true)
                        return false
                    }
                    journal.put(key, entry) // confirmed: collapse to the new entry
                } else {
                    // Write the intent down first: a crash or a short SAF write after this still counts as ours.
                    journal.put(key, entry)
                    if (!store.write(to, bytes, createOnly = true)) {
                        // Someone else made the target meanwhile: not ours unless it is the same content.
                        if (store.read(to, limit)?.contentEquals(bytes) != true) {
                            journal.remove(listOf(key))
                            return false
                        }
                    }
                }
                val mtime = store.stat(from)?.mtime ?: 0L
                if (mtime > 0) store.setMtime(to, mtime)
            } catch (e: Exception) {
                cleanKey(copy.place, SaveStorePaths.join(copy.place.dir, copy.to), key, bytes, oldEntry, copy.from, allowPrefix = copy.overwrite)
                return false
            }
        }
        return true
    }

    /**
     * After a failed or thrown write, the journal keeps what is still true of the file: the OLD entry when it still
     * holds the old bytes (an overwrite that failed before touching it), the NEW entry when it holds the new bytes
     * or a strict prefix of them that the hashed twin ([from]) can still prove; otherwise no key.
     */
    private fun cleanKey(place: Place, path: String, key: String, bytes: ByteArray?, old: JournalEntry?, from: String, allowPrefix: Boolean) {
        try {
            val cur = place.store.read(path, limitOf(place))
            if (cur != null) {
                if (old != null && cur.size.toLong() == old.size && sha256Hex(cur) == old.sha) { journal.put(key, old); return }
                if (bytes != null) {
                    val fresh = JournalEntry(bytes.size.toLong(), sha256Hex(bytes))
                    if (cur.contentEquals(bytes)) { journal.put(key, fresh); return }
                    if (allowPrefix && cur.size < bytes.size) {
                        val twin = place.store.read(SaveStorePaths.join(place.dir, from), limitOf(place))
                        if (twin != null && twin.contentEquals(bytes) && bytes.copyOfRange(0, cur.size).contentEquals(cur)) { journal.put(key, fresh); return }
                    }
                }
            }
        } catch (e: Exception) {
            // unreadable: not provably ours
        }
        journal.remove(listOf(key))
    }

    companion object {
        // Copies of LibraryCache.validStem / StateNames.matches (saves/android/AndroidSaves.kt,
        // which needs a Context to compile): this file stays testable on the JVM.
        private fun validStem(stem: String): Boolean =
            stem.isNotEmpty() && stem != "." && stem != ".." &&
                stem.none { it == '/' || it == '\\' || it.code < 32 }

        /** A state file of [stem] or its picture (Game.state1.png): same rule as StateNames.matches plus ".png". */
        fun stateMatches(stem: String, name: String): Boolean {
            val body = if (name.endsWith(".png", ignoreCase = true)) name.dropLast(4) else name
            if (body == "$stem.state" || body == "$stem.state.auto") return true
            if (!body.startsWith("$stem.state")) return false
            val rest = body.substring(stem.length + ".state".length)
            return rest.length == 1 && rest[0] in '1'..'9'
        }

        /**
         * The cores whose saves meet (they share a folder or move saves between each other); the save
         * folder names. Mirrors save_names.rs `family`. A game's plain name must be free in all of them.
         */
        fun familyFolders(core: String): List<String> = when (core.lowercase()) {
            "mgba", "gpsp", "gambatte" -> listOf("mGBA", "gpSP", "Gambatte")
            "fceumm", "nestopia" -> listOf("FCEUmm", "Nestopia")
            "snes9x", "bsnes" -> listOf("Snes9x", "bsnes")
            "genesis plus gx", "picodrive" -> listOf("Genesis Plus GX", "PicoDrive")
            else -> listOf(core)
        }

        /**
         * 5a: the games whose save folders can hold a file under [game]'s plain name: every library game of its
         * save family, and a stand-in inside each of the family's own system folders ([systemDocs]: document URI to extension), even one with no ROM left.
         */
        fun familyProbes(
            game: LibraryGame,
            library: List<LibraryGame>,
            systemDocs: List<Pair<String, String>>,
        ): List<LibraryGame> {
            val cores = familyFolders(game.core)
            return library.filter { it.core in cores } +
                systemDocs.map { (uri, ext) -> game.copy(uri = uri, romExt = ext) }
        }

        /** 5a: [roots] without [own], one per real folder ([folderOf]; two tree URIs can name the same one). */
        fun otherRoots(own: String?, roots: List<String>, folderOf: (String) -> String): List<String> {
            val mine = own?.let(folderOf)
            return roots.filter { folderOf(it) != mine }.distinctBy(folderOf)
        }

        private val CODE = Regex("\\[([0-9a-fA-F]{8})]\\s*$")

        /** C2: KEEP BOTH tries at most this many "(code x) n" names. */
        private const val MAX_ALTERNATES = 5

        /** 3.0.20 (K): KEEP BOTH's visible name for a code-name file: "Game (code 1a2b3c4d).srm" (n > 1: "... 2"). */
        fun alternateName(fix: Fix, plainName: String, n: Int = 1): String {
            val code = CODE.find(fix.hashed)?.groupValues?.get(1) ?: "old"
            return "${fix.plain} (code $code)${if (n > 1) " $n" else ""}" + plainName.substring(fix.plain.length)
        }

        /** Every copy, as save_names.rs `LibEntry`. */
        /**
         * [copyOf]: for the address of a hidden copy, that of the ROM shown in its place. [uncompared]: the addresses of
         * those that can be copies of another one with their name, or not.
         */
        fun libraryJson(games: List<LibraryGame>, copyOf: Map<String, String> = emptyMap(), uncompared: Set<String> = emptySet()): String {
            val array = JSONArray()
            for (game in games) {
                array.put(
                    JSONObject().put("core", game.core).put("system", Systems.saveSystem(game.romExt, game.platform))
                        .put("uri", game.uri).put("stem", game.plainStem).put("copy_of", copyOf[game.uri].orEmpty())
                        .put("uncompared", game.uri in uncompared),
                )
            }
            return array.toString()
        }

        fun parseFixes(json: String): List<Fix> {
            val array = try { JSONArray(json) } catch (e: Exception) { return emptyList() }
            val out = ArrayList<Fix>()
            for (i in 0 until array.length()) {
                val o = array.optJSONObject(i) ?: continue
                val fix = Fix(
                    o.optString("family"), o.optString("uri"), o.optString("row_uri"), o.optString("stem"),
                    o.optString("hashed"), o.optString("plain"), o.optBoolean("taken"), o.optBoolean("coded_wins"),
                )
                if (fix.uri.isEmpty() || fix.hashed.isEmpty() || fix.plain.isEmpty() || fix.hashed == fix.plain) continue
                if (!validStem(fix.plain)) continue
                out.add(fix)
            }
            return out
        }

        fun fixesJson(fixes: List<Fix>): String {
            val array = JSONArray()
            for (f in fixes) {
                array.put(
                    JSONObject().put("family", f.family).put("uri", f.uri).put("row_uri", f.rowUri).put("stem", f.stem)
                        .put("hashed", f.hashed).put("plain", f.plain).put("taken", f.taken).put("coded_wins", f.codedWins),
                )
            }
            return array.toString()
        }

        fun parseUris(json: String): Set<String> {
            val array = try { JSONArray(json) } catch (e: Exception) { return emptySet() }
            return (0 until array.length()).map { array.optString(it) }.toSet()
        }
    }
}

/** Size and sha-256 of the bytes a cleanup wrote to a plain-name file. */
internal data class JournalEntry(val size: Long, val sha: String, val old: JournalEntry? = null)

/** The plain-name files a cleanup created and has not committed yet, by real store identity (see [SaveNameCleanup]). */
internal interface CleanupJournal {
    fun load(): Map<String, JournalEntry>
    fun put(key: String, entry: JournalEntry)
    fun remove(keys: Collection<String>)
}

internal class MemoryCleanupJournal : CleanupJournal {
    private val map = LinkedHashMap<String, JournalEntry>()
    override fun load(): Map<String, JournalEntry> = synchronized(map) { LinkedHashMap(map) }
    override fun put(key: String, entry: JournalEntry) { synchronized(map) { map[key] = entry } }
    override fun remove(keys: Collection<String>) { synchronized(map) { keys.forEach { map.remove(it) } } }
}

/** One `key<TAB>size<TAB>sha` line per file in [file]; written whole through a temp file and a rename. */
internal class FileCleanupJournal(private val file: File) : CleanupJournal {
    private val map = LinkedHashMap<String, JournalEntry>()
    private var loaded = false

    private fun ensure() {
        if (loaded) return
        loaded = true
        try {
            if (!file.isFile) return
            for (line in file.readLines(Charsets.UTF_8)) {
                val p = line.split('\t')
                val size = p.getOrNull(1)?.toLongOrNull()
                val oldSize = p.getOrNull(3)?.toLongOrNull()
                if ((p.size == 3 || (p.size == 5 && oldSize != null)) && p[0].isNotEmpty() && size != null) {
                    map[p[0]] = JournalEntry(size, p[2], if (p.size == 5) JournalEntry(oldSize!!, p[4]) else null)
                }
            }
        } catch (e: IOException) {
            // an unreadable journal only means leftovers block until the player decides
        }
    }

    @Synchronized override fun load(): Map<String, JournalEntry> { ensure(); return LinkedHashMap(map) }

    @Synchronized override fun put(key: String, entry: JournalEntry) {
        ensure()
        if (key.any { it == '\n' || it == '\r' || it == '\t' }) return
        if (map.put(key, entry) != entry) persist()
    }

    @Synchronized override fun remove(keys: Collection<String>) {
        ensure()
        var changed = false
        for (k in keys) if (map.remove(k) != null) changed = true
        if (changed) persist()
    }

    private fun persist() {
        try {
            AtomicText.write(file, map.entries.joinToString("") { (k, v) -> "$k\t${v.size}\t${v.sha}" + (v.old?.let { "\t${it.size}\t${it.sha}" } ?: "") + "\n" })
        } catch (e: IOException) {
            // best effort
        }
    }
}

internal object SaveNameCleanupText {
    const val CLOUD_BUSY = "A cloud sync is running. Cancel it (Cloud Saves page) or wait for it to finish, then clean up save names."

    const val NAMES_PENDING = "slot. is still going through your games. Try again when the scan has finished."

    /**
     * Why Clean Up must not start now, or null: a cloud run would read the names it renames; before the first scan of
     * this start ([namesPending]) the games that come along by themselves are not done, and it would offer those too.
     */
    fun refusal(cloudRunning: Boolean, namesPending: Boolean = false): String? =
        if (namesPending) NAMES_PENDING else if (cloudRunning) CLOUD_BUSY else null

    const val NOTHING = "Nothing to clean up. Every game saves under the name its ROM file has."

    private const val MAX_LISTED = 8

    private fun titles(games: List<LibraryGame>): String {
        val names = games.map { it.title }.sorted()
        val shown = names.take(MAX_LISTED).joinToString("\n") { "  $it" }
        return if (names.size > MAX_LISTED) "$shown\n  and ${names.size - MAX_LISTED} more" else shown
    }

    fun preview(preview: SaveNameCleanup.Preview): String {
        val ready = preview.ready
        val blocked = preview.needsChoice
        val text = StringBuilder()
        if (ready.isNotEmpty()) {
            text.append("${ready.size} game${if (ready.size == 1) "" else "s"} ")
            text.append("save under a name with a code in it (like Game [1a2b3c4d]). Clean up gives them the name ")
            text.append("of their ROM file, so they match the same game on your other devices.\n\n")
            text.append(titles(ready.map { it.game }))
            text.append("\n\nYour saves and states are copied to the plain name. Nothing is overwritten or deleted; ")
            text.append("the old files stay where they are.")
        }
        if (blocked.isNotEmpty()) {
            if (text.isNotEmpty()) text.append("\n\n")
            text.append("Needs your choice (files already exist under the plain name, so they are left alone):\n")
            text.append(titles(blocked.map { it.game }))
        }
        return text.toString()
    }

    /** 3.0.20 (K): why there is no CLEAN UP button (said on the screen, not only in a toast). */
    fun noActionReason(preview: SaveNameCleanup.Preview): String? {
        if (preview.ready.isNotEmpty()) return null
        val unreadable = preview.needsChoice.count { it.unreadable }
        return if (unreadable == preview.needsChoice.size) {
            "Nothing can be cleaned up now: a save or states folder cannot be read. Choose it again in Library > Saves > Save Folder (or Save State Folder)."
        } else {
            "Nothing can be cleaned up by itself: each game below already has files under the plain name. Choose a game to decide which copy to keep."
        }
    }

    /** 3.0.20 (K): the short preview (the dialog shows a few lines; the games are buttons). */
    fun shortPreview(preview: SaveNameCleanup.Preview): String {
        val ready = preview.ready.size
        val choice = preview.needsChoice.size
        val parts = ArrayList<String>()
        if (ready > 0) {
            parts.add("$ready game${if (ready == 1) "" else "s"} can get the plain save name back (like Game instead of Game [1a2b3c4d]), " +
                "so ${if (ready == 1) "it matches" else "they match"} your other devices. Files are copied, nothing is overwritten or deleted.")
        }
        if (choice > 0) parts.add("$choice need${if (choice == 1) "s" else ""} your choice (listed below).")
        noActionReason(preview)?.let { parts.add(it) }
        return parts.joinToString(" ")
    }

    /** 3.0.20 (K): the choice screen for one game. */
    fun choiceText(item: SaveNameCleanup.Item, time: (Long) -> String): String {
        if (item.unreadable) return "${item.game.title}: ${item.reasons.joinToString("; ")}. Choose that folder again in Library > Saves, then open Clean Up Save Names again."
        fun side(size: Long, mtime: Long) = (if (size >= 0) "${size} B" else "size ?") + (if (mtime > 0) ", ${time(mtime)}" else "")
        val shown = item.clashes.take(3).joinToString("; ") { c ->
            "${c.plain}: plain ${side(c.plainSize, c.plainMtime)}" + (c.twin?.let { " / code ${side(c.twinSize, c.twinMtime)}" } ?: " (no code copy)")
        }
        val more = if (item.clashes.size > 3) " and ${item.clashes.size - 3} more" else ""
        val plainOnly = item.clashes.filter { it.twin == null && it.plain.lowercase().let { n -> n.endsWith(".state.auto") || n.endsWith(".state.auto.png") || n.endsWith(".rtc") } }
        val srmComesIn = item.copies.any { it.to.equals("${item.fix.plain}.${SaveKinds.PRIMARY_EXT}", ignoreCase = true) }
        val warn = when {
            plainOnly.isEmpty() -> ""
            // F2: no choice can pair it: say the one thing that helps.
            srmComesIn -> " First move ${plainOnly.joinToString(", ") { it.plain }} out of its folder by hand (it belongs to no save under the plain name), then open Clean Up again."
            else -> " USE THE CODE-NAME COPY is not possible while ${plainOnly.joinToString(", ") { it.plain }} exists only under the plain name."
        }
        val what = if (shown.isEmpty()) "slot. has states of its own under the plain name." else "$shown$more."
        return "${item.game.title} has files under both names. $what Nothing is deleted whatever you pick: " +
            "a replaced plain file is kept aside as <name>.kept-<time>. The resume state and clock of the code-name copy are only kept under its \"(code ...)\" name (KEEP BOTH).$warn"
    }

    fun choiceResult(r: SaveNameCleanup.ChoiceResult): String = when (r) {
        is SaveNameCleanup.ChoiceResult.Renamed -> buildString {
            append("${r.game.title} uses the plain save name now. Cloud Saves asks at the next SYNC NOW before it replaces anything.")
            if (r.keptAside.isNotEmpty()) append(" Kept aside: ${r.keptAside.joinToString(", ")}.")
            if (r.alternates.isNotEmpty()) append(" Also kept as: ${r.alternates.joinToString(", ")}.")
        }
        is SaveNameCleanup.ChoiceResult.Failed -> "${r.game.title} was not changed: ${r.why}."
    }

    fun result(result: SaveNameCleanup.Result): String {
        val text = StringBuilder()
        val n = result.renamed.size
        text.append(if (n == 0) "No game was changed." else "$n game${if (n == 1) "" else "s"} got the plain name back.")
        if (n > 0) text.append(" Cloud Saves treats the plain name as new on this device: the first SYNC NOW asks before it replaces anything. Your old files stay as they are.")
        if (result.gameRunning) text.insert(0, "A game is running, so nothing was changed. Close it and run Clean Up again.\n\n")
        if (result.failed.isNotEmpty() && !result.gameRunning) {
            text.append("\n\nCould not finish (nothing was lost; copies already made are recognised, so running Clean Up again continues):\n").append(titles(result.failed))
        }
        if (result.needsChoice.isNotEmpty()) {
            text.append("\n\nLeft alone, files exist under the plain name:\n").append(titles(result.needsChoice))
        }
        return text.toString()
    }
}
