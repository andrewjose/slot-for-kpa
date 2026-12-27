package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.ManualStateLinks
import fyi.slot.konkr.saves.AtomicText
import fyi.slot.konkr.saves.LibraryGame
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/** One manual slot file here. EVERY file that exists is listed: a slot that is left out counts as empty. */
internal data class SlotFile(
    val suffix: String,
    val size: Long,
    val mtime: Long,
    /** The content its Polaroid was linked at, only while the file's time and size are still the link's. */
    val linkSha: String? = null,
    /** When that Polaroid was taken. */
    val linkMs: Long? = null,
)

/** A game's manual slots. [place] names the folder they are in: the slot bases of another folder do not count. */
internal data class SlotsHere(val place: String, val files: List<SlotFile>)

/** What the unified sync needs of the device besides [LocalManualStates]. All calls run through the engine's [LocalIo]. */
internal interface LocalSlotStates : LocalManualStates {
    /**
     * Cleans up after a [move] or [replace] that was cut off, then lists the slots. Throws [IOException] when either
     * cannot be done: a folder that cannot be read is not ten empty slots, and the game is skipped.
     */
    fun slots(game: LibraryGame): SlotsHere

    /** Runs [m]; the Polaroid links go with the files. False (nothing done): a slot is not what the plan saw any more. */
    fun move(game: LibraryGame, m: SlotMove): Boolean

    /**
     * Puts [src] (sha [sha]) into the slot [suffix]. [replaces] null: only while the slot is empty. Else only while the
     * slot holds exactly that, unchanged since its Polaroid was linked, and [onServer] says its content is on the server
     * now. False: not so, and nothing was done.
     */
    fun replace(game: LibraryGame, suffix: String, src: File, thumb: File?, sha: String, replaces: String?, onServer: (String) -> Boolean, madeMs: Long): Boolean
}

/** The files of one game's manual slots, by their name after the game's (".state3", and its picture ".state3.png"). */
internal interface SlotFiles {
    /** Throws [IOException] when the folder cannot be opened: with the card out every file looks deleted. */
    fun requireFolder()

    /** Null when there is no such file, or an empty one. */
    fun stat(name: String): ManualStateLinks.Seen?
    fun copyTo(name: String, dest: File): Boolean

    /** Writes the file whole and onto the storage; its time becomes [mtime] (0: any) where that can be set. */
    fun write(name: String, src: File, mtime: Long)

    /** Also removes an empty file. Nothing there: fine. */
    fun delete(name: String)
    fun links(): Map<String, ManualStateLinks.Link>
    fun setLinks(links: Map<String, ManualStateLinks.Link>)
}

/**
 * Changes slot files so that a stop at any moment loses nothing. SAF can neither rename nor write a file in one step, so
 * everything a change touches is copied to [dir] (private storage) first, with a journal that says what was where; the
 * journal goes when the change is done. [recover] finishes the book-keeping of a change that was complete, and puts
 * every slot back otherwise: the table on the server already says where a state belongs, so the next plan does it again.
 * A slot that holds something else by then (the player saved in RetroArch) is left alone.
 */
internal class SlotMover(private val files: SlotFiles, private val dir: File) {
    /** [old] and [new]: the content of [slot] before and after, null = empty. [link]: its Polaroid before. */
    private class Entry(val slot: String, val old: String?, val new: String?, val oldTime: Long, val newTime: Long, val link: ManualStateLinks.Link?)

    private val journal = File(dir, "journal")

    fun move(from: String, to: String, sha: String, other: String?): Boolean {
        recover()
        val links = files.links()
        val a = unchanged(from, sha, links) ?: return false
        val b = if (other != null) unchanged(to, other, links) ?: return false else null
        if (other == null && files.stat(to) != null) return false
        val entries = listOf(
            Entry(from, sha, other, a.modified, b?.modified ?: 0L, links[from]),
            Entry(to, other, sha, b?.modified ?: 0L, a.modified, links[to].takeIf { other != null }),
        )
        change(entries) {
            keep(from, sha)
            if (other != null) keep(to, other)
        }
        return true
    }

    fun replace(slot: String, src: File, thumb: File?, sha: String, replaces: String?, onServer: (String) -> Boolean, madeMs: Long): Boolean {
        recover()
        val links = files.links()
        val old = if (replaces != null) unchanged(slot, replaces, links) ?: return false else null
        if (replaces == null && files.stat(slot) != null) return false
        if (replaces != null && !onServer(replaces)) return false
        if (sha == replaces) return true
        change(listOf(Entry(slot, replaces, sha, old?.modified ?: 0L, madeMs, links[slot].takeIf { old != null }))) {
            if (replaces != null) keep(slot, replaces)
            store(src, content(sha))
            if (CloudStates.sha256Of(content(sha)) != sha) throw IOException("the state could not be kept")
            if (thumb != null && thumb.length() > 0L) store(thumb, picture(sha))
        }
        return true
    }

    /** True when something was cleaned up. */
    fun recover(): Boolean {
        if (!journal.isFile) {
            if (dir.exists()) dir.deleteRecursively() // cut off before anything was changed, or after everything was
            return false
        }
        val entries = read()
        files.requireFolder()
        val now = entries.associate { it.slot to shaOf(it.slot) }
        if (entries.all { now[it.slot] == it.new }) {
            for (e in entries) if (e.new != null) putPicture(e.slot, e.new)
            relink(entries)
        } else {
            putBack(entries, HashMap(now))
        }
        files.requireFolder() // gone in between: nothing above can be trusted, and the copies stay
        drop()
        return true
    }

    /** The slot's file when it holds exactly [sha] and still is what its Polaroid link says. */
    private fun unchanged(slot: String, sha: String, links: Map<String, ManualStateLinks.Link>): ManualStateLinks.Seen? {
        val seen = files.stat(slot) ?: return null
        val link = links[slot] ?: return null
        return seen.takeIf { link.hash == sha && slot in ManualStateLinks.unchanged(links, mapOf(slot to seen)) && shaOf(slot) == sha }
    }

    private fun change(entries: List<Entry>, stash: () -> Unit) {
        dir.deleteRecursively()
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("no room to change a slot safely")
        try {
            stash()
            AtomicText.write(journal, entries.joinToString("\n", "$HEADER\n", "\n") { e ->
                listOf(e.slot, e.old ?: NONE, e.new ?: NONE, e.oldTime, e.newTime, e.link?.let { ManualStateLinks.format(mapOf(e.slot to it)).trimEnd('\n') } ?: NONE).joinToString("\t")
            })
        } catch (e: IOException) {
            dir.deleteRecursively()
            throw e
        }
        try {
            // What arrives is written before anything is emptied.
            for (e in entries) if (e.new != null) put(e.slot, e.new, e.newTime)
            for (e in entries) if (e.new == null) remove(e.slot)
            relink(entries)
            files.requireFolder() // a card pulled out now would make a file that is still there look removed
        } catch (e: Exception) {
            try {
                recover()
            } catch (again: Exception) {
                // The journal and both contents stay: the next run tries again.
            }
            throw e
        }
        drop()
    }

    private fun read(): List<Entry> {
        val lines = journal.readText(Charsets.UTF_8).trimEnd('\n').split('\n')
        val out = lines.drop(1).map { line ->
            val f = line.split('\t', limit = 6)
            if (f.size != 6 || f[0] !in ManualStateLinks.SUFFIXES) throw IOException("a slot journal can't be read")
            Entry(f[0], f[1].takeIf { it != NONE }, f[2].takeIf { it != NONE }, f[3].toLongOrNull() ?: 0L, f[4].toLongOrNull() ?: 0L, ManualStateLinks.parse(f[5])[f[0]])
        }
        if (lines[0] != HEADER || out.isEmpty()) throw IOException("a slot journal can't be read")
        return out
    }

    private fun drop() {
        // The journal first: without it the copies are only leftovers.
        if (journal.exists() && !journal.delete()) throw IOException("a slot journal can't be removed")
        dir.deleteRecursively()
    }

    private fun putBack(entries: List<Entry>, now: HashMap<String, String?>) {
        val ours = entries.flatMapTo(HashSet()) { listOfNotNull(it.old, it.new) }
        fun mine(slot: String) = now[slot].let { it == null || it in ours || ours.any { c -> isStartOf(slot, content(c)) } }
        for (e in entries) {
            if (e.old == null) continue
            if (now[e.slot] != e.old) {
                if (!mine(e.slot)) continue
                put(e.slot, e.old, e.oldTime)
                now[e.slot] = e.old
            } else {
                putPicture(e.slot, e.old)
            }
            link(e.slot, e.link)
        }
        for (e in entries) {
            if (e.old != null || !mine(e.slot)) continue
            if (now[e.slot] != null && now[e.slot] == e.new && now.none { (slot, sha) -> slot != e.slot && sha == e.new }) {
                link(e.slot, linkOf(entries, e.new)) // its old slot holds something newer: this is the only copy in a slot
            } else {
                remove(e.slot) // also the empty file of a write that had only begun: it would take the slot from new Polaroids
                link(e.slot, null)
            }
        }
    }

    /** The Polaroid of [sha], from the slot that held it before. */
    private fun linkOf(entries: List<Entry>, sha: String?) = entries.firstOrNull { it.old != null && it.old == sha }?.link

    /** After a complete change. A pulled state has no Polaroid yet: its slot keeps the old link, which it no longer matches. */
    private fun relink(entries: List<Entry>) {
        for (e in entries) {
            val from = linkOf(entries, e.new)
            if (e.new != null && from == null) continue
            val seen = files.stat(e.slot)
            val has = files.links()[e.slot]
            // A launch in between may have linked it already.
            if (has != null && seen != null && has.hash == e.new && has.modified == seen.modified && has.size == seen.size) continue
            link(e.slot, from)
        }
    }

    private fun link(slot: String, link: ManualStateLinks.Link?) {
        val links = files.links()
        val next = ManualStateLinks.follow(links, slot, link, files.stat(slot))
        if (next != links) files.setLinks(next)
    }

    private fun put(slot: String, sha: String, time: Long) {
        files.write(slot, content(sha), time)
        if (shaOf(slot) != sha) throw IOException("the manual state did not read back the same")
        putPicture(slot, sha)
    }

    /** Best effort: a slot without its picture is fine, one with another state's picture is not. */
    private fun putPicture(slot: String, sha: String) {
        try {
            if (picture(sha).isFile) {
                files.write("$slot.png", picture(sha), 0L)
                return
            }
        } catch (e: Exception) {
            // removed below
        }
        try {
            if (files.stat("$slot.png") != null) files.delete("$slot.png")
        } catch (e: Exception) {
            // the state is what counts
        }
    }

    private fun remove(slot: String) {
        files.delete(slot)
        try {
            if (files.stat("$slot.png") != null) files.delete("$slot.png")
        } catch (e: Exception) {
            // the state is what counts
        }
    }

    private fun content(sha: String) = File(dir, "$sha.state")

    private fun picture(sha: String) = File(dir, "$sha.png")

    private fun keep(slot: String, sha: String) {
        if (!files.copyTo(slot, content(sha)) || CloudStates.sha256Of(content(sha)) != sha) throw IOException("a slot could not be kept")
        sync(content(sha))
        try {
            if (files.stat("$slot.png") == null) return
            if (files.copyTo("$slot.png", picture(sha))) sync(picture(sha)) else picture(sha).delete()
        } catch (e: IOException) {
            picture(sha).delete()
        }
    }

    private fun store(src: File, dest: File) {
        FileInputStream(src).use { i -> FileOutputStream(dest).use { o -> i.copyTo(o); o.fd.sync() } }
    }

    private fun sync(f: File) = FileOutputStream(f, true).use { it.fd.sync() }

    private fun <T> withCopy(slot: String, block: (File) -> T): T {
        dir.absoluteFile.parentFile?.mkdirs()
        val tmp = File.createTempFile("slot-", ".part", dir.absoluteFile.parentFile)
        try {
            if (!files.copyTo(slot, tmp)) throw IOException("a slot could not be read")
            return block(tmp)
        } finally {
            tmp.delete()
        }
    }

    /** The content of [slot], null when it is empty. One too large to be ours is only named as such. */
    private fun shaOf(slot: String): String? {
        val seen = files.stat(slot) ?: return null
        return if (seen.size > StateLimits.MAX_STATE_BYTES) TOO_LARGE else withCopy(slot) { CloudStates.sha256Of(it) }
    }

    /** Is what [slot] holds a write of [whole] that was cut off? After a power loss the rest can be there as zeros. */
    private fun isStartOf(slot: String, whole: File): Boolean {
        val seen = files.stat(slot) ?: return true
        if (seen.size > StateLimits.MAX_STATE_BYTES || !whole.isFile) return false
        return withCopy(slot) { part ->
            part.length() <= whole.length() && part.inputStream().buffered().use { a ->
                whole.inputStream().buffered().use { b ->
                    var x = a.read()
                    while (x >= 0 && x == b.read()) x = a.read()
                    while (x == 0) x = a.read()
                    x < 0
                }
            }
        }
    }

    private companion object {
        const val HEADER = "slot-journal 1"
        const val NONE = "-"
        const val TOO_LARGE = "?"
    }
}

/** Round B: both this device and the cloud have another state in [slot] (0..9) than at the last sync. The player chooses. */
internal data class SlotQuestion(
    val game: LibraryGame,
    val slot: Int,
    val localSha: String,
    val localSize: Long,
    val localMadeMs: Long,
    val headSha: String,
    /** The cloud's state: its device and time are for the card. */
    val head: StateMeta?,
    val headPicture: String,
    /** The slot KEEP BOTH would use; null = it is not offered. */
    val freeSlot: Int?,
) {
    fun sameAs(o: SlotQuestion) = slot == o.slot && localSha == o.localSha && headSha == o.headSha
}

/** One slot as the target of a restore from Cloud Copies. [why]: it cannot be chosen now, null = it can. */
internal data class SlotTarget(val slot: Int, val suffix: String, val empty: Boolean, val madeMs: Long, val why: SlotWait?)

/** What a look at one game's slots is given ([answers]) and leaves behind. */
internal class SlotOutcome(val answers: Map<Int, SlotAnswer> = emptyMap()) {
    /** The questions that are open now; null = the look did not get that far, and those of the last one stand. */
    var asks: List<SlotQuestion>? = null

    /** [SlotPlan.held] of the look: the listed questions of these stay. */
    var held: List<SlotAsk> = emptyList()

    /** slot -> why nothing could be done with it now. */
    val blocked = HashMap<Int, String>()

    /** An answer was for something that is not there any more: nothing was done. */
    var stale = false
}

/** The slot table as the server has it now, with the ETag a change of it needs. */
internal class SlotTableFile(val read: SlotTableRead, val etag: String?)

/**
 * The network and device work of manual-state sync for one game at a time (see [SlotSync]
 * for the rule and the order). Owned by [CloudStates], which holds the lock, the gate (mode, first sync, pause)
 * and the report; every call here happens under that lock.
 */
internal class ManualStateSync(
    private val server: WebDavApi,
    private val index: StateIndex,
    private val local: LocalSlotStates,
    private val localIo: LocalIo,
    private val workDir: File,
    private val deviceName: () -> String,
    private val appVersion: String,
    private val clock: () -> Long,
    private val isPlaying: () -> Boolean,
    private val log: (String) -> Unit,
    /** The device clock is more than the allowed gap off the server's. */
    private val clockSkewed: () -> Boolean = { false },
    /** Server time minus device time (ms), null = unknown. */
    private val clockSkewMs: () -> Long? = { null },
    /** Called before a slot file here is written or moved. */
    private val changed: () -> Unit = {},
) {
    /** Set by [CloudStates] for the length of a pass, for its timing line. */
    @Volatile var timer: PassTimer? = null

    private val dav: WebDavApi get() = timer?.let { TimedDav(server, it) } ?: server

    private fun <T> timed(kind: PassTimer.Kind, block: () -> T): T {
        val t = timer ?: return block()
        return t.time(kind, block)
    }

    private val transfer: WebDavApi get() = dav.withTimeouts(StateLimits.TRANSFER)

    /** One manual slot file with its content hash (null: it could not be read, or is too large). */
    private data class Local(val slot: SlotFile, val sha: String?) {
        val number: Int get() = ManualSlotPick.SUFFIXES.indexOf(slot.suffix)

        /** When the state was taken: the file's time, or the Polaroid's (whole seconds) when the file was moved since. */
        val madeMs: Long get() = slot.linkMs?.takeIf { it / 1000 != slot.mtime / 1000 } ?: slot.mtime
        fun forPlan() = SlotLocal(sha, slot.size, madeMs, sha != null && slot.linkSha == sha)
    }

    /** What the server has of one game. */
    private class There(val serverBytes: Long, val states: List<SlotRemote>, val sidecars: Map<String, Pair<DavEntry, StateMeta>>) {
        val shas: Set<String> = states.mapTo(HashSet()) { it.sha }
    }

    /** ST3: per game, the server's manual states (name and sidecar ETag) that were looked at and rightly not taken. */
    private val refused = HashMap<StateId, Set<String>>()

    /** What the server holds under `_states/<core>/`, listed once per core per run. */
    class Listing(val entries: List<DavEntry>) {
        private val byName = entries.associateBy { it.name }
        private val manual: Map<String, List<DavEntry>> =
            entries.filter { ManualLayout.stemOf(it.name) != null }.groupBy { ManualLayout.stemOf(it.name)!! }

        fun get(name: String): DavEntry? = byName[name]

        /** The slot table of a game. */
        fun table(stem: String): DavEntry? = byName["$stem.${SlotTable.EXT}"]

        /** The manual state files of a game. */
        fun manualOf(stem: String): List<DavEntry> = manual[stem].orEmpty()
    }

    fun forget(core: String, stem: String) {
        synchronized(refused) { refused.remove(StateId(core, stem)) }
    }

    private fun tag(e: DavEntry, meta: DavEntry) = "${e.name} ${meta.etag}"

    /**
     * ST3: does the listing show a manual state that is neither known here nor refused before, or a slot table that was
     * not looked at yet? Reads nothing.
     */
    fun wants(game: LibraryGame, listing: Listing): Boolean {
        listing.table(game.saveStem)?.etag?.let { etag ->
            val seen = index.slotsSeen(game.core, game.saveStem)?.tableEtag
            if (seen == null || !CloudLayout.sameEtag(seen, etag)) return true
        }
        val theirs = listing.manualOf(game.saveStem)
        if (theirs.isEmpty()) return false
        val known = index.knownManual(game.core, game.saveStem).mapTo(HashSet()) { it.take(ManualLayout.HEX) }
        val no = synchronized(refused) { refused[StateId(game.core, game.saveStem)] }.orEmpty()
        return theirs.any { e ->
            val meta = listing.get(e.name + StateLayout.META_SUFFIX)
            // Without its sidecar it is still being written.
            e.size > 0L && meta != null && ManualLayout.shaPrefixOf(game.saveStem, e.name) !in known && tag(e, meta) !in no
        }
    }

    /**
     * Syncs this game's manual states. [canPull] false (a game is running): only uploads. [canPush] false: only
     * downloads (ST6). [needs] gets what waits for the player, [outcome] the questions. [stopped]: the engine was
     * retired. Returns false when the game must be looked at again (a failure, a stop, a question, something that has to
     * wait); silent when the game has none on either side.
     */
    fun sync(
        game: LibraryGame,
        listing: Listing,
        report: StateReport,
        canPull: Boolean,
        saveSha: String?,
        canPush: Boolean = true,
        needs: MutableList<StateNeed> = ArrayList(),
        outcome: SlotOutcome = SlotOutcome(),
        /** Gives the save hash in place of [saveSha], asked only when a state is uploaded. It sets
         *  [StateReport.gameStarted] when a launch is in the way: nothing is uploaded then. */
        saveLater: (() -> String?)? = null,
        /** The slot files here when they are known to be none ([CloudStates.idleSlots]); null: the folder is read. */
        here: SlotsHere? = null,
        stopped: () -> Boolean = { false },
    ): Boolean {
        if (!ManualLayout.syncable(game)) return true
        val before = report.errors.size + report.problems
        val waiting = report.waiting.size
        val later = saveLater?.let { lazy(it) }
        val save: () -> String? = if (later != null) ({ later.value }) else ({ saveSha })
        val run = Run(game, report, canPull, save, canPush, needs, outcome, stopped)
        val complete = try {
            run.sync(listing, here)
        } catch (e: Exception) {
            report.fail("${game.title}: manual save states: ${e.javaClass.simpleName}")
            false
        }
        val done = complete && report.errors.size + report.problems == before && report.waiting.size == waiting &&
            outcome.asks.isNullOrEmpty() && CancelScope.stopped() == null && !stopped()
        // A run that may not upload leaves work behind that is no reason to try it again.
        val settled = done && !run.owesUploads
        synchronized(refused) {
            val id = StateId(game.core, game.saveStem)
            if (!settled) {
                refused.remove(id)
            } else {
                refused[id] = listing.manualOf(game.saveStem).mapNotNullTo(HashSet()) { e ->
                    listing.get(e.name + StateLayout.META_SUFFIX)?.let { tag(e, it) }
                }
            }
        }
        if (!settled) index.setTableSeen(game.core, game.saveStem, null) else run.tableEtag?.let { index.setTableSeen(game.core, game.saveStem, it) }
        return done
    }

    /** One look at one game, in the order [SlotSync] asks for. */
    private inner class Run(
        val game: LibraryGame, val report: StateReport, val canPull: Boolean, val save: () -> String?, val canPush: Boolean,
        val needs: MutableList<StateNeed>, val outcome: SlotOutcome, val stopped: () -> Boolean,
    ) {
        private val core = game.core
        private val stem = game.saveStem
        private val skewed = skewed()
        private val serverNow = serverNow()
        private var rom: String? = null
        private val locals = LinkedHashMap<Int, Local>()

        /** Contents that are no state slot. can load: they are never uploaded, and that is no news. */
        private val damaged = HashSet<String>()
        private var complete = true
        var tableEtag: String? = null
            private set
        var owesUploads = false
            private set

        private fun halted() = stopped() || CancelScope.stopped() != null

        /** Nothing more may be changed: noted, the next run goes on. */
        private fun ends(): Boolean {
            if (!halted() && !isPlaying()) return false
            complete = false
            return true
        }

        private fun need(kind: StateNeedKind, sha: String, detail: String) {
            if (needs.none { it.kind == kind && it.sha == sha }) needs.add(StateNeed(game, kind, sha, detail))
        }

        fun sync(listing: Listing, here: SlotsHere?): Boolean {
            if (!hashLocals(game, report, needs, locals, here)) return false
            index.noteDeleted(core, stem, locals.mapValues { it.value.sha })
            if (locals.isEmpty() && listing.manualOf(stem).isEmpty()) {
                outcome.asks = emptyList()
                tableEtag = listing.table(stem)?.etag
                return true
            }
            // Which ROM this is: a server state belongs to this game only when its sidecar names the same ROM
            // (the same file name can be a hack, a translation or another region). Sidecars from before the
            // identity existed, and an unreadable ROM, never pull.
            // Hashing a ROM can take seconds: it runs here on the network thread (never on the game loader) and stops with the run.
            rom = timed(PassTimer.Kind.ROM) { local.romIdentity(game) }
            var there = read(listing)
            completeSidecars(there)
            // Not listed: there was none when the run began. Should there be one by now, creating it fails and it is read then.
            var table = when (val t = if (listing.table(stem) == null) DavOk(SlotTableFile(SlotTableRead.Absent, null)) else table(game)) {
                is DavOk -> t.value
                is DavFailure -> {
                    report.fail("${game.title}: manual save states: the slot table could not be read ($t)", t)
                    return false
                }
            }
            if (outcome.answers.any { (slot, a) -> !stands(slot, a, table.read) }) {
                outcome.stale = true
                return false
            }
            var plan = plan(there, table)

            // 1. The objects. A state only counts as sent once a listing after the upload shows it.
            for (item in plan.uploads) {
                if (halted()) break
                // ST3: a launch waits: nothing more is queued for the game loader.
                if (isPlaying()) {
                    complete = false
                    break
                }
                if (push(game, item, locals, report, save, rom, skewed, serverNow, damaged) == null) complete = false
            }
            if (plan.unreadable != null) {
                report.skipped.add("${game.title}: the list of its save state slots on the server is damaged (${plan.unreadable}): only uploads until it is repaired")
                tableEtag = table.etag ?: listing.table(stem)?.etag
                finish(plan, there)
                return complete
            }
            if (plan.uploads.isNotEmpty() || plan.table != null || plan.moves.isNotEmpty() || plan.pulls.isNotEmpty()) {
                if (ends()) return false
                there = relist() ?: return false
                plan = plan(there, table)
            }

            // 2. The table. Nothing here was changed yet, so a lost race only means planning again, once.
            var tries = 0
            while (canPush) {
                val next = plan.table ?: break
                if (ends()) return false
                when (val w = write(next, table)) {
                    is DavOk -> {
                        table = SlotTableFile(SlotTableRead.Ok(next), w.value.etag)
                        break
                    }
                    is DavFailure.PreconditionFailed -> {
                        if (++tries > 1) return false // the other device is busy with it: the next run
                        table = when (val t = table(game)) {
                            is DavOk -> t.value
                            is DavFailure -> {
                                report.fail("${game.title}: manual save states: the slot table could not be read ($t)", t)
                                return false
                            }
                        }
                        if (outcome.answers.any { (slot, a) -> !stands(slot, a, table.read) }) {
                            outcome.stale = true
                            return false
                        }
                        there = relist() ?: return false
                        plan = plan(there, table)
                        // Written by a build that is not understood, or torn: the next run says so.
                        if (plan.unreadable != null) return false
                    }
                    is DavFailure -> {
                        report.fail("${game.title}: manual save states: the slot table was not written ($w)", w)
                        return false
                    }
                }
            }
            tableEtag = table.etag

            // 3. to 5. This device.
            for (m in plan.moves) {
                if (ends()) return false
                if (!move(m)) return false
            }
            if (plan.bases.isNotEmpty()) index.setSlotBases(core, stem, index.slotBases(core, stem) + plan.bases)
            for (l in locals.values) if (l.sha != null && l.sha in there.shas) index.addKnownManual(core, stem, l.sha, clock())
            finish(plan, there)
            for (p in plan.pulls) {
                if (ends()) {
                    for (left in plan.pulls) if (index.slotBases(core, stem)[left.slot] != left.sha) outcome.blocked[left.slot] = "it was interrupted"
                    return false
                }
                pull(p, there)
            }
            return complete
        }

        /** Does the slot still hold what the answer [a] was given for, on both sides? */
        private fun stands(slot: Int, a: SlotAnswer, table: SlotTableRead): Boolean {
            val head = (table as? SlotTableRead.Ok)?.table?.head(slot)?.sha24
            return locals[slot]?.sha == a.localSha && head == SlotDecide.key(a.headSha)
        }

        private fun plan(there: There, table: SlotTableFile): SlotPlan = SlotSync.plan(
            SlotInput(
                local = locals.mapValues { it.value.forPlan() },
                bases = index.slotBases(core, stem),
                table = table.read,
                remote = there.states,
                known = index.knownManual(core, stem),
                serverBytes = there.serverBytes,
                device = CloudLayout.safeDevice(safe { deviceName() }),
                nowMs = serverNow ?: if (skewed) 0L else clock(),
                canPush = canPush,
                pullBlocked = if (!canPull || isPlaying()) SlotWait.PLAYING else SlotWait.CLOCK_OFF.takeIf { skewed },
                answers = outcome.answers,
                deleted = index.deletedManual(core, stem),
            ),
        )

        /** Every state object with a sidecar that describes it. */
        private fun read(listing: Listing): There {
            val mine = listing.entries.filter { ManualLayout.belongsTo(stem, it.name) }
            index.keepSidecars(core, stem, mine.mapTo(HashSet()) { it.name })
            val byName = mine.associateBy { it.name }
            val states = ArrayList<SlotRemote>()
            val sidecars = HashMap<String, Pair<DavEntry, StateMeta>>()
            for (e in mine) {
                val prefix = ManualLayout.shaPrefixOf(stem, e.name) ?: continue
                if (e.size <= 0L) continue
                val metaEntry = byName[e.name + StateLayout.META_SUFFIX] ?: continue // being written: skipped until its sidecar is there
                val meta = readMeta(game, e, metaEntry, report) ?: continue
                if (!meta.sha256.startsWith(prefix)) continue
                // A "made" time in the future (a device with a wrong clock) is clamped to the server's time; with
                // this device's own clock off, no time can be trusted: 0 = unknown (never orders anything first).
                val made = when {
                    skewed -> 0L
                    serverNow != null && meta.madeMs > serverNow -> serverNow
                    else -> meta.madeMs
                }
                val same = when {
                    rom == null || meta.rom == RomIdentity.NONE -> SlotRom.UNKNOWN
                    meta.rom == rom -> SlotRom.SAME
                    else -> SlotRom.OTHER
                }
                states.add(SlotRemote(meta.sha256, meta.size, made, same, meta.slot != null))
                sidecars[meta.sha256] = metaEntry to meta
            }
            return There(mine.sumOf { maxOf(0L, it.size) }, states, sidecars)
        }

        /** What the server has now, not when the run began. Null (reported) when it does not say. */
        private fun relist(): There? = when (val r = dav.propfind(StateLayout.coreDir(core), 1)) {
            is DavOk -> read(Listing(r.value.filter { !it.isDir }))
            is DavFailure.NotFound -> read(Listing(emptyList()))
            is DavFailure -> {
                report.fail("${game.title}: manual save states: the server listing failed ($r)", r)
                null
            }
        }

        /**
         * A sidecar without a ROM identity (written by this device when it could not read its ROM yet) for a state
         * THIS device uploaded: completed with its identity (a conditional replace of the sidecar only; the
         * state is never touched; a 412 means someone else changed it and it is left alone).
         */
        private fun completeSidecars(there: There) {
            val rom = rom ?: return
            if (skewed || !canPush) return
            // Only THIS install, for sidecars it wrote itself without an identity (recorded in the index when it
            // uploaded them), stamps the identity: it is then the identity of the ROM the state was taken with.
            // Not the device name (two phones of one model share it), and not a device that merely holds the
            // same bytes (it may have another ROM, a hack).
            val mine = index.noRomUploads(core, stem)
            for (sha in locals.values.mapNotNullTo(LinkedHashSet()) { it.sha }) {
                val (metaEntry, meta) = there.sidecars[sha] ?: continue
                if (sha in mine && meta.rom == RomIdentity.NONE && !halted()) completeSidecar(game, metaEntry, meta, rom, report)
            }
        }

        private fun write(next: SlotTable, now: SlotTableFile): DavResult<DavPutResult> {
            val path = ManualLayout.tablePath(core, stem)
            val bytes = next.format().toByteArray(Charsets.UTF_8)
            // Without an ETag a change of another device could not be told from none: never written over.
            val condition = if (now.read is SlotTableRead.Absent) PutCondition.CreateOnly
            else PutCondition.IfMatch(now.etag ?: return DavFailure.Unexpected(0, "the server sent no ETag for the slot table"))
            return dav.put(path, bytes, condition)
        }

        private fun move(m: SlotMove): Boolean {
            val done = try {
                localIo.call {
                    if (isPlaying() || stopped()) null else {
                        changed()
                        local.move(game, m)
                    }
                }
            } catch (e: Exception) {
                report.fail("${game.title}: a manual save state could not be moved to its slot (${e.message ?: e.javaClass.simpleName})")
                return false
            }
            if (done != true) {
                if (done == false) report.waiting.add("${game.title} (manual save state ${m.from + 1} changed during the sync)")
                return false
            }
            rehash(m.from)
            rehash(m.to)
            index.setSlotBases(core, stem, index.slotBases(core, stem) - m.from + (m.to to m.sha))
            log("cloud states: ${game.title}: slot ${m.from + 1} is slot ${m.to + 1} now${if (m.swap) ", and the other way round" else ""}")
            return true
        }

        /** One state into its slot. [there]: what the server has now; only a slot whose content is there may be replaced. */
        private fun pull(p: SlotPull, there: There) {
            fun not(why: String) {
                outcome.blocked[p.slot] = why
                complete = false
            }
            val tmp = tempFile("mdown")
            val thumb = tempFile("mdownthumb")
            try {
                val r = transfer.getToFile(ManualLayout.path(core, stem, p.sha), tmp, StateLimits.MAX_STATE_BYTES)
                if (r is DavFailure) {
                    report.fail("${game.title}: manual save state download failed ($r)", r)
                    return not("the download failed")
                }
                if (CloudStates.sha256Of(tmp) != p.sha || tmp.length() != p.size) {
                    report.skipped.add("${game.title}: a cloud manual save state changed during the download")
                    return not("it changed during the download")
                }
                val hasThumb = picture(ManualLayout.thumbPath(core, stem, p.sha), thumb)
                // The download took a while: what is about to be replaced must still be on the server, whole.
                val kept = p.replaces?.let { stillThere(it, there) }
                if (kept == false) {
                    report.waiting.add("${game.title} (slot ${p.slot + 1}: the state here is not on the server any more)")
                    return not("the state here is not on the server any more")
                }
                val put = localIo.call {
                    if (isPlaying() || stopped()) null
                    else {
                        changed()
                        local.replace(game, ManualSlotPick.SUFFIXES[p.slot], tmp, if (hasThumb) thumb else null, p.sha, p.replaces, { it == p.replaces && kept == true }, p.madeMs)
                    }
                }
                if (put != true) {
                    if (stopped()) return not("the server account changed")
                    report.waiting.add("${game.title} (slot ${p.slot + 1}${if (put == false) ": it changed during the sync" else ""})")
                    return not(if (put == false) "the slot changed during the sync" else "a game is running")
                }
                rehash(p.slot)
                index.addKnownManual(core, stem, p.sha, clock())
                index.setSlotBases(core, stem, index.slotBases(core, stem) + (p.slot to p.sha))
                report.manualPulled.add(game.title)
                log("cloud: downloaded a manual save state of ${game.title}")
            } catch (e: Exception) {
                report.fail("${game.title}: manual save state not put in place (${e.javaClass.simpleName})")
                not("not put in place (${e.javaClass.simpleName})")
            } finally {
                tmp.delete()
                thumb.delete()
            }
        }

        /** The slot's file is another one now, maybe with the size and the time of the one before. */
        private fun rehash(slot: Int) = index.setSlotHash(core, stem, ManualSlotPick.SUFFIXES[slot], StateIndex.SlotHash(-1L, 0L, "-"))

        private fun stillThere(sha: String, there: There): Boolean {
            val (_, meta) = there.sidecars[sha] ?: return false
            val now = (dav.stat(ManualLayout.path(core, stem, sha)) as? DavOk)?.value ?: return false
            return now.size == meta.size && now.etag != null && CloudLayout.sameEtag(now.etag, meta.etag)
        }

        /** The questions, and what waits: for the player, for a launch, or for a later run. */
        private fun finish(plan: SlotPlan, there: There) {
            outcome.held = plan.held
            outcome.asks = if (plan.unreadable != null) emptyList() else plan.asks.mapNotNull { a ->
                val mine = locals.values.firstOrNull { it.sha == a.localSha } ?: return@mapNotNull null // by content: it may just have moved
                SlotQuestion(game, a.slot, a.localSha, mine.slot.size, mine.madeMs, a.headSha, there.sidecars[a.headSha]?.second,
                    ManualLayout.thumbPath(core, stem, a.headSha), a.freeSlot)
            }
            val foreign = there.states.filter { it.rom != SlotRom.SAME }
            if (foreign.isNotEmpty()) {
                report.skipped.add(
                    "${game.title}: ${foreign.size} cloud manual save state(s) not taken: " +
                        if (rom == null) "this ROM could not be read to compare it"
                        else "taken with another ROM or an older slot. version (no ROM recorded)",
                )
            }
            // T6: the ones the player can do something about; not the ones outside the newest, held here, or deleted here.
            val known = index.knownManual(core, stem)
            val held = locals.values.mapNotNullTo(HashSet()) { it.sha }
            val window = (there.states.map { it.sha to it.madeMs } + locals.values.filter { it.sha != null }.map { it.sha!! to it.madeMs }).distinctBy { it.first }
                .sortedByDescending { it.second }.take(ManualLimits.WANTED).mapTo(HashSet()) { it.first }
            for (f in foreign) {
                if (f.sha in held || f.sha in known || f.sha !in window) continue
                need(StateNeedKind.MANUAL_ROM, f.sha, if (f.rom == SlotRom.UNKNOWN) "its ROM can't be compared" else "made with another version of this ROM")
            }
            if (canPush && plan.overCap.isNotEmpty()) {
                for (o in plan.overCap) need(StateNeedKind.MANUAL_GAME_CAP, o.sha, "this game's share of the server is full")
                report.skipped.add(
                    "${game.title}: ${plan.overCap.size} manual save state(s) not uploaded: the server already holds " +
                        "${there.serverBytes shr 20} MiB for this game (limit ${ManualLimits.MAX_GAME_TOTAL_BYTES shr 20} MiB); " +
                        "remove old ones from _states/$core/ on the server",
                )
            }
            var clockOff = 0
            for (w in plan.waiting) {
                if (w.slot != null) outcome.blocked[w.slot] = textOf(w.why)
                when (w.why) {
                    SlotWait.CLOCK_OFF -> {
                        if (w.sha != null) need(StateNeedKind.CLOCK_OFF, w.sha, textOf(w.why))
                        clockOff++
                        complete = false
                    }
                    SlotWait.NO_PUSH -> owesUploads = true
                    // One that can't be loaded was reported at its upload. One over the size limit has its own line.
                    SlotWait.NOT_SENT -> if (!canPush) owesUploads = true else if (w.sha !in damaged) later(w)
                    SlotWait.PLAYING, SlotWait.NOT_IMPORTED, SlotWait.WOULD_EVICT -> later(w)
                    SlotWait.UNREADABLE, SlotWait.OVER_CAP, SlotWait.TOO_BIG, SlotWait.OTHER_ROM, SlotWait.ROM_UNKNOWN -> {}
                    SlotWait.HEAD_MISSING -> report.skipped.add("${game.title}: slot ${(w.slot ?: 0) + 1}: ${textOf(w.why)}")
                }
            }
            if (clockOff > 0) report.skipped.add("${game.title}: $clockOff cloud manual save state(s) not taken: ${textOf(SlotWait.CLOCK_OFF)}")
            for (sha in plan.unplaced) need(StateNeedKind.MANUAL_NO_SLOT, sha, "no free slot on this device")
            if (plan.unplaced.isNotEmpty()) {
                report.skipped.add("${game.title}: ${plan.unplaced.size} cloud manual save state(s) of an older slot. version: no free slot (Cloud Copies has them)")
            }
        }

        private fun later(w: SlotWaiting) {
            report.waiting.add("${game.title} (${w.slot?.let { "slot ${it + 1}" } ?: "manual save state"}: ${textOf(w.why)})")
        }
    }

    private fun textOf(why: SlotWait): String = when (why) {
        SlotWait.PLAYING -> "a game is running"
        SlotWait.CLOCK_OFF -> "this device's clock is off"
        SlotWait.NO_PUSH -> "this run only downloads"
        SlotWait.UNREADABLE -> "the state here could not be read"
        SlotWait.NOT_IMPORTED -> "the state here is no Polaroid yet; start the game once"
        SlotWait.NOT_SENT -> "the state here is not on the server yet"
        SlotWait.OVER_CAP -> "this game's share of the server is full"
        SlotWait.TOO_BIG -> "over ${StateLimits.MAX_STATE_BYTES shr 20} MiB"
        SlotWait.OTHER_ROM -> "the cloud's state was made with another version of this ROM"
        SlotWait.ROM_UNKNOWN -> "its ROM can't be compared"
        SlotWait.HEAD_MISSING -> "the cloud's state is missing on the server"
        SlotWait.WOULD_EVICT -> "a state not on the server yet would be pushed out"
    }

    // -- this device ----------------------------------------------------------------------------

    /**
     * Every slot file here with its hash, into [out]. False: a launch waits (nothing more is queued for the game loader,
     * ST3), or the folder could not be read (reported).
     */
    private fun hashLocals(
        game: LibraryGame, report: StateReport, needs: MutableList<StateNeed>, out: MutableMap<Int, Local>, known: SlotsHere? = null,
    ): Boolean {
        if (isPlaying()) return false
        val here = known ?: try {
            localIo.call { if (isPlaying()) null else timed(PassTimer.Kind.SLOTS) { local.slots(game) } } ?: return false
        } catch (e: IOException) {
            report.fail("${game.title}: its manual save states could not be listed (${e.message ?: e.javaClass.simpleName})")
            return false
        }
        index.slotsAt(game.core, game.saveStem, here.place)
        for (slot in here.files) {
            val number = ManualSlotPick.SUFFIXES.indexOf(slot.suffix)
            if (number < 0) continue
            if (isPlaying()) return false
            out[number] = Local(slot, null)
            if (slot.size > StateLimits.MAX_STATE_BYTES) {
                report.skipped.add("${game.title}: manual save state ${slot.suffix} over ${StateLimits.MAX_STATE_BYTES shr 20} MiB")
                needs.add(StateNeed(game, StateNeedKind.MANUAL_TOO_BIG, "${slot.size}-${slot.mtime}", "over ${StateLimits.MAX_STATE_BYTES shr 20} MiB"))
                continue
            }
            val cached = index.slotHash(game.core, game.saveStem, slot.suffix)
            val sha = if (cached != null && slot.mtime > 0 && cached.size == slot.size && cached.mtime == slot.mtime) {
                cached.sha
            } else {
                val tmp = tempFile("mhash")
                try {
                    val read = timed(PassTimer.Kind.HASH) {
                        if (localIo.call { local.copyTo(game, slot.suffix, tmp) }) CloudStates.sha256Of(tmp) else null
                    } ?: throw IOException("gone")
                    read.also {
                        index.setSlotHash(game.core, game.saveStem, slot.suffix, StateIndex.SlotHash(slot.size, slot.mtime, it))
                    }
                } catch (e: IOException) {
                    report.fail("${game.title}: manual save state ${slot.suffix} could not be read")
                    continue
                } finally {
                    tmp.delete()
                }
            }
            out[number] = Local(slot, sha)
        }
        return true
    }

    /** The slot table on the server. A missing one is an answer ([SlotTableRead.Absent]), any other failure is not. */
    fun table(game: LibraryGame): DavResult<SlotTableFile> =
        when (val r = dav.get(ManualLayout.tablePath(game.core, game.saveStem), SlotTable.MAX_BYTES + 1)) {
            is DavOk -> DavOk(SlotTableFile(SlotTable.parse(r.value.bytes), r.value.etag))
            is DavFailure.NotFound -> DavOk(SlotTableFile(SlotTableRead.Absent, null))
            is DavFailure.TooLarge -> DavOk(SlotTableFile(SlotTableRead.Unreadable("too large"), null))
            is DavFailure -> r
        }

    /** The picture at [path] into [dest]: a nicety, never a reason to fail the state. */
    private fun picture(path: String, dest: File): Boolean {
        try {
            val t = dav.get(path, ManualLimits.MAX_THUMB_BYTES)
            if (t is DavOk && t.value.bytes.isNotEmpty()) {
                dest.writeBytes(t.value.bytes)
                return true
            }
        } catch (e: Exception) {
            log("manual state picture not downloaded: ${e.javaClass.simpleName}")
        }
        return false
    }

    // -- server ---------------------------------------------------------------------------------

    private fun completeSidecar(game: LibraryGame, metaEntry: DavEntry, meta: StateMeta, rom: String, report: StateReport) {
        val etag = metaEntry.etag ?: return
        val path = StateLayout.coreDir(game.core) + "/" + metaEntry.name
        val updated = meta.copy(rom = rom)
        when (val r = dav.put(path, updated.format().toByteArray(Charsets.UTF_8), PutCondition.IfMatch(etag))) {
            is DavOk -> {
                index.removeNoRom(game.core, game.saveStem, meta.sha256)
                log("manual state sidecar completed with the ROM identity: ${game.title}")
            }
            is DavFailure.PreconditionFailed -> {} // another device changed it first: seen next run
            is DavFailure -> if (CancelScope.stopped() == null) log("manual state sidecar not completed: $r")
        }
    }

    private fun skewed(): Boolean = try {
        clockSkewed()
    } catch (e: Exception) {
        false
    }

    /** The measured server-minus-device clock skew (ms), null when none was measured. */
    private fun skewMs(): Long? = try {
        clockSkewMs()
    } catch (e: Exception) {
        null
    }

    /** The server's clock now (device clock + the last measured skew), null when no skew was measured. */
    private fun serverNow(): Long? = try {
        clockSkewMs()?.let { clock() + it }
    } catch (e: Exception) {
        null
    }

    private fun readMeta(game: LibraryGame, state: DavEntry, metaEntry: DavEntry, report: StateReport): StateMeta? {
        // ST12: a sidecar read before is not fetched again while its ETag stays the same.
        val seen = index.sidecar(game.core, game.saveStem, state.name, metaEntry.etag)
        val meta = seen ?: when (val m = dav.get(StateLayout.coreDir(game.core) + "/" + metaEntry.name, StateLimits.MAX_META_BYTES)) {
            is DavOk -> (StateMeta.parse(m.value.bytes) ?: return null).also {
                if (it.core == game.core) index.setSidecar(game.core, game.saveStem, state.name, m.value.etag, it)
            }
            is DavFailure.NotFound, is DavFailure.TooLarge -> return null
            is DavFailure -> {
                report.fail("${game.title}: manual save states: a description could not be read ($m)", m)
                return null
            }
        }
        val ok = meta.core == game.core && state.etag != null && meta.etag == state.etag &&
            (state.size < 0 || meta.size == state.size) &&
            (CloudLayout.shaFromEtag(state.etag)?.let { it == meta.sha256 } ?: true)
        return meta.takeIf { ok }
    }

    /**
     * True when the state is on the server afterwards. Null: a launch is in the way of reading the save (nothing is sent),
     * or the slot holds something else than was thought; that one counts as unreadable for this run, and the next one looks
     * at it again. [damaged] gets a state that slot. cannot load.
     */
    private fun push(
        game: LibraryGame, item: ManualItem, locals: MutableMap<Int, Local>, report: StateReport,
        save: () -> String?, rom: String?, skewed: Boolean, serverNow: Long?, damaged: MutableSet<String>,
    ): Boolean? {
        val core = game.core
        val stem = game.saveStem
        // Asked before anything is sent: a sidecar must never say "no save" because a launch was in the way.
        val saveSha = save()
        if (report.gameStarted) return null
        val mineLocal = locals.values.firstOrNull { it.sha == item.sha } ?: return false
        val tmp = tempFile("mup")
        val thumb = tempFile("mthumb")
        try {
            if (!localIo.call { local.copyTo(game, mineLocal.slot.suffix, tmp) }) return false
            val sha = CloudStates.sha256Of(tmp)
            if (sha != item.sha) {
                // The remembered hash is wrong (same size, same time): never trust it again.
                index.setSlotHash(core, stem, mineLocal.slot.suffix, StateIndex.SlotHash(-1L, 0L, sha))
                locals[mineLocal.number] = mineLocal.copy(sha = null)
                report.skipped.add("${game.title}: manual save state ${mineLocal.slot.suffix} changed during the sync")
                return null
            }
            // A truncated or foreign slot file must never reach the server (another device would install it).
            if (!localIo.call { local.isUsable(tmp) }) {
                report.skipped.add("${game.title}: manual save state ${mineLocal.slot.suffix} is not a state slot. can load (damaged?): not uploaded")
                damaged.add(item.sha)
                return false
            }
            // Fetched before the upload: afterwards a launch may be waiting for the game loader.
            val hasThumb = try {
                localIo.call { local.thumbTo(game, mineLocal.slot.suffix, thumb) } && thumb.length() in 1..ManualLimits.MAX_THUMB_BYTES.toLong()
            } catch (e: Exception) {
                false
            }
            val path = ManualLayout.path(core, stem, sha)
            val client = transfer
            var put = client.putFile(path, tmp, PutCondition.CreateOnly)
            if (put is DavFailure.Conflict) {
                client.mkdirs(StateLayout.coreDir(core))
                put = client.putFile(path, tmp, PutCondition.CreateOnly)
            }
            if (put is DavFailure.PreconditionFailed) put = CloudStates.overEmpty(client, path, tmp) ?: put
            when (put) {
                is DavOk -> {}
                // The same content is already there (another device, or an earlier try): checked below.
                is DavFailure.PreconditionFailed -> {}
                is DavFailure -> {
                    report.fail("${game.title}: manual save state upload failed ($put)", put)
                    return false
                }
            }
            val putEtag = (put as? DavOk)?.value?.etag
            val seen = when (val st = client.stat(path)) {
                is DavOk -> st.value
                is DavFailure -> {
                    report.fail("${game.title}: the uploaded manual save state could not be checked ($st)", st)
                    return false
                }
            }
            UploadCheck.stateProblem(sha, tmp.length(), putEtag, seen)?.let { why ->
                report.fail("${game.title}: manual save state uploaded, but $why; not recorded")
                return false
            }
            val etag = putEtag ?: seen.etag
            if (etag == null) {
                report.fail("${game.title}: the server sent no ETag for the uploaded manual save state")
                return false
            }
            // The picture is a nicety: best effort, never a reason to fail the state.
            try {
                if (hasThumb) {
                    client.putFile(ManualLayout.thumbPath(core, stem, sha), thumb, PutCondition.CreateOnly)
                }
            } catch (e: Exception) {
                log("manual state picture not uploaded: ${e.javaClass.simpleName}")
            }
            // "Made" time: the Polaroid's or the slot file's, never later than the server's clock; unknown (0) when this clock is off.
            val made = when {
                // Device clock off: its file time is corrected by the measured skew; unknown skew = unknown time.
                skewed -> skewMs()?.let { k -> mineLocal.madeMs.takeIf { it > 0 }?.let { t -> (t + k).coerceAtLeast(0L) } } ?: 0L
                else -> (mineLocal.madeMs.takeIf { it > 0 } ?: clock()).let { t -> if (serverNow != null && t > serverNow) serverNow else t }
            }
            val meta = StateMeta(sha, tmp.length(), etag, made,
                StateMeta.clean(CloudLayout.safeDevice(safe { deviceName() })), StateMeta.clean(appVersion), core,
                saveSha ?: StateMeta.NO_SAVE, rom ?: RomIdentity.NONE, slot = mineLocal.number)
            val metaPath = ManualLayout.metaPath(core, stem, sha)
            val bytes = meta.format().toByteArray(Charsets.UTF_8)
            val metaPut = dav.put(metaPath, bytes, PutCondition.CreateOnly)
            // PreconditionFailed: another device wrote the same content's sidecar first: fine, it describes the same bytes.
            if (metaPut !is DavOk && metaPut !is DavFailure.PreconditionFailed) {
                report.fail("${game.title}: the manual save state description was not written")
                return false
            }
            val back = dav.get(metaPath, StateLimits.MAX_META_BYTES)
            val parsed = (back as? DavOk)?.value?.let { StateMeta.parse(it.bytes) }
            if (parsed == null || parsed.sha256 != sha || parsed.size != meta.size) {
                report.fail("${game.title}: the manual save state description could not be read back; not recorded")
                return false
            }
            // THIS install wrote a sidecar without an identity: only these (never a lookalike device) are completed later.
            if (metaPut is DavOk && (rom ?: RomIdentity.NONE) == RomIdentity.NONE) index.addNoRom(core, stem, sha)
            index.addKnownManual(core, stem, sha, clock())
            report.manualPushed.add(game.title)
            log("cloud: uploaded a manual save state of ${game.title}")
            return true
        } catch (e: IOException) {
            report.fail("${game.title}: manual save state: ${e.javaClass.simpleName}")
            return false
        } finally {
            tmp.delete()
            thumb.delete()
        }
    }

    /**
     * 3.0.20 CLOUD COPIES: the player pulls the server state [path] (an eject state or a manual object, described
     * by [meta]) into a manual slot of this device: a free slot, else the oldest Polaroid that is already on the
     * server and unchanged (an unsent one is never evicted). Same checks as a sync pull: the content must match the
     * sidecar, and a state made with another ROM is refused. Returns the slot suffix, or why it was not done.
     *
     * Round B: with [slot] (0..9) it goes there and nowhere else, by the same rule ([targets] says it beforehand). To the
     * next sync it is a change made here: it becomes the slot's head, and what it replaced becomes history.
     */
    fun pullByHand(game: LibraryGame, path: String, meta: StateMeta, thumbPath: String?, allowUnknownRom: Boolean = false, slot: Int? = null): Pair<String?, String?> {
        val core = game.core
        val stem = game.saveStem
        if (meta.core != core) return null to "it was made by another core"
        // U4/E2: two known, different ROM identities are refused outright. An identity that cannot be known (.cue /
        // .m3u / .gdi games, large non-CHD images, a sidecar without one) is refused only until the player confirms a
        // second time (UNKNOWN_ROM): slot. then cannot check which version of the game the state belongs to.
        val rom = try { localIo.call { local.romIdentity(game) } } catch (e: Exception) { null }
        if (rom != null && meta.rom != RomIdentity.NONE && rom != meta.rom) return null to "it was made with another version of the game (ROM)"
        if ((rom == null || meta.rom == RomIdentity.NONE) && !allowUnknownRom) return null to UNKNOWN_ROM
        val tmp = tempFile("hdown")
        val thumb = tempFile("hdownthumb")
        try {
            when (val r = transfer.getToFile(path, tmp, StateLimits.MAX_STATE_BYTES)) {
                is DavFailure -> return null to "download failed ($r)"
                is DavOk -> {}
            }
            val sha = try { CloudStates.sha256Of(tmp) } catch (e: IOException) { null }
            if (sha != meta.sha256 || tmp.length() != meta.size) return null to "it changed during the download; try again"
            val hasThumb = thumbPath != null && picture(thumbPath, thumb)
            val there = whatIsThere(game)
            val onServer = { s: String -> s.take(ManualLayout.HEX) in there }
            val into = if (slot == null) {
                localIo.call {
                    if (isPlaying()) null else {
                        changed()
                        local.install(game, tmp, if (hasThumb) thumb else null, meta.sha256, onServer, meta.madeMs)
                    }
                } ?: return null to if (isPlaying()) "a game is running" else "no free state slot (every slot holds a state that is not on the server yet)"
            } else {
                val (all, why) = targets(game, there)
                if (why != null) return null to why
                val target = all.first { it.first.slot == slot }
                target.first.why?.let { return null to textOf(it) }
                val suffix = target.first.suffix
                val put = localIo.call {
                    if (isPlaying()) null
                    else {
                        changed()
                        local.replace(game, suffix, tmp, if (hasThumb) thumb else null, meta.sha256, target.second, onServer, meta.madeMs)
                    }
                }
                if (put != true) return null to if (put == null) "a game is running" else "the slot changed; try again"
                suffix
            }
            // U9: only a manual object is "known" (on the server as one); a pulled eject state is not.
            if (ManualLayout.shaPrefixOf(stem, path.substringAfterLast('/')) != null) index.addKnownManual(core, stem, meta.sha256, clock())
            log("cloud copies: ${game.title}: a cloud state was put in slot $into by hand")
            return into to null
        } catch (e: IOException) {
            return null to "not put in place (${e.javaClass.simpleName})"
        } finally {
            tmp.delete()
            thumb.delete()
        }
    }

    /** The ten slots as targets of [pullByHand], or why they can't be told. */
    fun targets(game: LibraryGame): Pair<List<SlotTarget>, String?> {
        val (all, why) = targets(game, whatIsThere(game))
        return all.map { it.first } to why
    }

    /** Each slot with the content it holds now. */
    private fun targets(game: LibraryGame, there: Set<String>): Pair<List<Pair<SlotTarget, String?>>, String?> {
        val report = StateReport()
        val locals = LinkedHashMap<Int, Local>()
        if (!hashLocals(game, report, ArrayList(), locals)) {
            return emptyList<Pair<SlotTarget, String?>>() to (report.errors.firstOrNull() ?: "a game is running")
        }
        return SlotTable.SLOTS.map { n ->
            val l = locals[n]
            val why = l?.let { SlotDecide.whyNotReplace(it.forPlan()) { k -> k in there } }
            SlotTarget(n, ManualSlotPick.SUFFIXES[n], l == null, l?.madeMs ?: 0L, why) to l?.sha
        } to null
    }

    /** The manual states the server has now, whole and with their sidecar ([ManualLayout.HEX] digits); none when it can't be asked. */
    private fun whatIsThere(game: LibraryGame): Set<String> {
        val entries = (dav.propfind(StateLayout.coreDir(game.core), 1) as? DavOk)?.value.orEmpty().filter { !it.isDir && it.size > 0L }
        val names = entries.mapTo(HashSet()) { it.name }
        return names.filter { it + StateLayout.META_SUFFIX in names }.mapNotNullTo(HashSet()) { ManualLayout.shaPrefixOf(game.saveStem, it) }
    }

    companion object {
        /** E2: [pullByHand]'s answer when the ROM cannot be checked: ask once more, then call with allowUnknownRom. */
        const val UNKNOWN_ROM = "UNKNOWN_ROM"
    }

    private fun tempFile(kind: String): File {
        val dir = File(workDir, "tmp").apply { mkdirs() }
        return File.createTempFile("state-$kind-", ".part", dir)
    }

    private inline fun safe(block: () -> String): String = try {
        block()
    } catch (e: Exception) {
        ""
    }
}
