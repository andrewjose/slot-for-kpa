package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import java.io.File
import java.io.IOException

/**
 * The network and device work of manual-state sync for one game at a time (see [ManualDecide]
 * for the rule). Owned by [CloudStates], which holds the lock, the gate (mode, first sync, pause)
 * and the report; every call here happens under that lock.
 */
internal class ManualStateSync(
    private val dav: WebDavApi,
    private val index: StateIndex,
    private val local: LocalManualStates,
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
) {
    private val transfer: WebDavApi get() = dav.withTimeouts(StateLimits.TRANSFER)

    /** One local manual state with its content hash. */
    private data class Local(val slot: LocalSlot, val sha: String)

    /** ST3: per game, the server's manual states (name and sidecar ETag) that were looked at and rightly not taken. */
    private val refused = HashMap<StateId, Set<String>>()

    /** What the server holds under `_states/<core>/`, listed once per core per run. */
    class Listing(val entries: List<DavEntry>) {
        private val byName = entries.associateBy { it.name }
        private val manual: Map<String, List<DavEntry>> =
            entries.filter { ManualLayout.stemOf(it.name) != null }.groupBy { ManualLayout.stemOf(it.name)!! }

        fun get(name: String): DavEntry? = byName[name]

        /** The manual state files of a game. */
        fun manualOf(stem: String): List<DavEntry> = manual[stem].orEmpty()
    }

    fun forget(core: String, stem: String) {
        synchronized(refused) { refused.remove(StateId(core, stem)) }
    }

    private fun tag(e: DavEntry, meta: DavEntry) = "${e.name} ${meta.etag}"

    /** ST3: does the listing show a manual state that is neither known here nor refused before? Reads nothing. */
    fun wants(game: LibraryGame, listing: Listing): Boolean {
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
     * downloads (ST6). [needs] gets what waits for the player. [stopped]: the engine was retired. Returns false when
     * the game must be looked at again (a failure, a stop, something that has to wait); silent when the game has
     * none on either side.
     */
    fun sync(
        game: LibraryGame,
        listing: Listing,
        report: StateReport,
        canPull: Boolean,
        saveSha: String?,
        canPush: Boolean = true,
        needs: MutableList<StateNeed> = ArrayList(),
        stopped: () -> Boolean = { false },
    ): Boolean {
        if (!ManualLayout.syncable(game)) return true
        val before = report.errors.size + report.problems
        val waiting = report.waiting.size
        val complete = syncGame(game, listing, report, canPull, saveSha, canPush, needs, stopped)
        val done = complete && report.errors.size + report.problems == before && report.waiting.size == waiting &&
            CancelScope.stopped() == null && !stopped()
        synchronized(refused) {
            val id = StateId(game.core, game.saveStem)
            if (!done) {
                refused.remove(id)
            } else {
                refused[id] = listing.manualOf(game.saveStem).mapNotNullTo(HashSet()) { e ->
                    listing.get(e.name + StateLayout.META_SUFFIX)?.let { tag(e, it) }
                }
            }
        }
        return done
    }

    /** False when something was left for the next run without being a failure. */
    private fun syncGame(
        game: LibraryGame, listing: Listing, report: StateReport, canPull: Boolean, saveSha: String?, canPush: Boolean,
        needs: MutableList<StateNeed>, stopped: () -> Boolean,
    ): Boolean {
        val core = game.core
        val stem = game.saveStem
        var complete = true
        fun need(kind: StateNeedKind, sha: String, detail: String) = needs.add(StateNeed(game, kind, sha, detail))
        try {
            val mine = listing.entries.filter { ManualLayout.belongsTo(stem, it.name) }
            index.keepSidecars(core, stem, mine.mapTo(HashSet()) { it.name })
            val serverBytes = mine.sumOf { maxOf(0L, it.size) }
            val byName = mine.associateBy { it.name }

            // --- this device
            val locals = hashLocals(game, report, needs) ?: return false
            // --- the server: every state object with a sidecar that describes it
            val skewed = skewed()
            val serverNow = serverNow()
            val remote = ArrayList<ManualItem>()
            val remoteRom = HashMap<String, String>()
            val remoteMeta = HashMap<String, Pair<DavEntry, StateMeta>>()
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
                remote.add(ManualItem(meta.sha256, meta.size, made))
                remoteRom[meta.sha256] = meta.rom
                remoteMeta[meta.sha256] = metaEntry to meta
            }
            if (locals.isEmpty() && remote.isEmpty()) return complete

            // Which ROM this is: a server state belongs to this game only when its sidecar names the same ROM
            // (the same file name can be a hack, a translation or another region). Sidecars from before the
            // identity existed, and an unreadable ROM, never pull.
            // Hashing a ROM can take seconds: it runs here on the network thread (never on the game loader) and stops with the run.
            val rom = local.romIdentity(game)
            // A sidecar without a ROM identity (written by this device when it could not read its ROM yet) for a state
            // THIS device uploaded: completed with its identity (a conditional replace of the sidecar only; the
            // state is never touched; a 412 means someone else changed it and it is left alone).
            if (rom != null && !skewed) {
                for (l in locals) {
                    val (metaEntry, meta) = remoteMeta[l.sha] ?: continue
                    // Only THIS install, for sidecars it wrote itself without an identity (recorded in the index when it
                    // uploaded them), stamps the identity: it is then the identity of the ROM the state was taken with.
                    // Not the device name (two phones of one model share it), and not a device that merely holds the
                    // same bytes (it may have another ROM, a hack).
                    val mine = l.sha in index.noRomUploads(core, stem)
                    if (canPush && !stopped() && mine && meta.rom == RomIdentity.NONE && CancelScope.stopped() == null) completeSidecar(game, metaEntry, meta, rom, report)
                }
            }
            val foreign = remote.filter { r -> val theirs = remoteRom[r.sha]; rom == null || theirs == null || theirs == RomIdentity.NONE || theirs != rom }
            val comparable = remote - foreign.toSet()
            if (foreign.isNotEmpty()) {
                val unknownRom = rom == null
                report.skipped.add(
                    "${game.title}: ${foreign.size} cloud manual save state(s) not taken: " +
                        if (unknownRom) "this ROM could not be read to compare it"
                        else "taken with another ROM or an older slot. version (no ROM recorded)",
                )
            }
            val knownBefore = index.knownManual(core, stem)
            val plan = ManualDecide.plan(
                locals.map { ManualItem(it.sha, it.slot.size, it.slot.mtime) },
                comparable + foreign.filter { f -> locals.any { it.sha == f.sha } }, // a state we hold ourselves still counts as on the server
                knownBefore,
                serverBytes,
            )

            // Contents seen on both sides: remember them so that deleting one here sticks.
            for (b in plan.both) index.addKnownManual(core, stem, b.sha, clock())

            val onServer = HashSet<String>(remote.map { it.sha })
            for (item in plan.push) {
                if (!canPush || stopped() || CancelScope.stopped() != null) break
                // ST3: a launch waits: nothing more is queued for the game loader.
                if (isPlaying()) {
                    complete = false
                    break
                }
                when (push(game, item, locals, item.sha in onServer, report, saveSha, rom, skewed, serverNow)) {
                    true -> onServer.add(item.sha)
                    false -> {}
                    null -> complete = false
                }
            }
            // T6: the ones the player can do something about; not the ones outside the newest, held here, or deleted here.
            val held = locals.mapTo(HashSet()) { it.sha }
            val window = (remote + locals.map { ManualItem(it.sha, it.slot.size, it.slot.mtime) }).distinctBy { it.sha }
                .sortedByDescending { it.madeMs }.take(ManualLimits.WANTED).mapTo(HashSet()) { it.sha }
            for (f in foreign) {
                if (f.sha in held || f.sha in knownBefore || f.sha !in window) continue
                need(StateNeedKind.MANUAL_ROM, f.sha, if (rom == null || remoteRom[f.sha] == RomIdentity.NONE) "its ROM can't be compared" else "made with another version of this ROM")
            }
            if (canPush) for (o in plan.overCap) need(StateNeedKind.MANUAL_GAME_CAP, o.sha, "this game's share of the server is full")
            if (canPush && plan.overCap.isNotEmpty()) {
                report.skipped.add(
                    "${game.title}: ${plan.overCap.size} manual save state(s) not uploaded: the server already holds " +
                        "${serverBytes shr 20} MiB for this game (limit ${ManualLimits.MAX_GAME_TOTAL_BYTES shr 20} MiB); " +
                        "remove old ones from _states/$core/ on the server",
                )
            }
            if (plan.tooBig > 0) report.skipped.add("${game.title}: ${plan.tooBig} manual save state(s) over ${StateLimits.MAX_STATE_BYTES shr 20} MiB")
            if (plan.outsideWindow > 0) {
                report.skipped.add(
                    "${game.title}: ${plan.outsideWindow} older manual save state(s) are outside the newest ${ManualLimits.WANTED}: " +
                        "kept on the server, not copied to other devices",
                )
            }

            if (plan.pull.isNotEmpty()) {
                val items = locals.map { ManualItem(it.sha, it.slot.size, it.slot.mtime) }
                if (skewed) {
                    complete = false
                    for (item in plan.pull) need(StateNeedKind.CLOCK_OFF, item.sha, "this device's clock is off")
                    report.skipped.add("${game.title}: ${plan.pull.size} cloud manual save state(s) not taken: this device's clock is off")
                } else if (!canPull || isPlaying()) {
                    report.waiting.add("${game.title} (${plan.pull.size} manual save state(s))")
                } else if (ManualDecide.pullEvictsUnsent(items, plan.pull.size, onServer)) {
                    // Importing would push a Polaroid that only this device has out of the ring: upload it first.
                    report.waiting.add("${game.title} (${plan.pull.size} manual save state(s): a state not on the server yet would be pushed out)")
                } else {
                    for (item in plan.pull) {
                        if (stopped() || CancelScope.stopped() != null) break
                        pull(game, item, onServer, report, needs, stopped)
                    }
                }
            }
        } catch (e: Exception) {
            report.fail("${game.title}: manual save states: ${e.javaClass.simpleName}")
        }
        return complete
    }

    // -- this device ----------------------------------------------------------------------------

    /** Null when a launch waits: nothing more is queued for the game loader (ST3). */
    private fun hashLocals(game: LibraryGame, report: StateReport, needs: MutableList<StateNeed>): List<Local>? {
        val slots = localIo.call { local.list(game) }
        val out = ArrayList<Local>()
        val seen = HashSet<String>()
        for (slot in slots) {
            if (isPlaying()) return null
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
                    if (!localIo.call { local.copyTo(game, slot.suffix, tmp) }) continue
                    CloudStates.sha256Of(tmp).also {
                        index.setSlotHash(game.core, game.saveStem, slot.suffix, StateIndex.SlotHash(slot.size, slot.mtime, it))
                    }
                } catch (e: IOException) {
                    report.fail("${game.title}: manual save state ${slot.suffix} could not be read")
                    continue
                } finally {
                    tmp.delete()
                }
            }
            if (seen.add(sha)) out.add(Local(slot, sha)) // two slots with the same content: one object
        }
        return out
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
     * True when the state is on the server afterwards (uploaded now, or already there and recorded). Null: the slot holds
     * something else than was thought; the next run looks at it again.
     */
    private fun push(
        game: LibraryGame, item: ManualItem, locals: List<Local>, onServer: Boolean, report: StateReport,
        saveSha: String?, rom: String?, skewed: Boolean, serverNow: Long?,
    ): Boolean? {
        if (onServer) return true
        val core = game.core
        val stem = game.saveStem
        val mineLocal = locals.firstOrNull { it.sha == item.sha } ?: return false
        val tmp = tempFile("mup")
        val thumb = tempFile("mthumb")
        try {
            if (!localIo.call { local.copyTo(game, mineLocal.slot.suffix, tmp) }) return false
            val sha = CloudStates.sha256Of(tmp)
            if (sha != item.sha) {
                // The remembered hash is wrong (same size, same time): never trust it again.
                index.setSlotHash(core, stem, mineLocal.slot.suffix, StateIndex.SlotHash(-1L, 0L, sha))
                report.skipped.add("${game.title}: manual save state ${mineLocal.slot.suffix} changed during the sync")
                return null
            }
            // A truncated or foreign slot file must never reach the server (another device would install it).
            if (!localIo.call { local.isUsable(tmp) }) {
                report.skipped.add("${game.title}: manual save state ${mineLocal.slot.suffix} is not a state slot. can load (damaged?): not uploaded")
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
            // "Made" time: the slot file's, never later than the server's clock; unknown (0) when this clock is off.
            val made = when {
                // Device clock off: its file time is corrected by the measured skew; unknown skew = unknown time.
                skewed -> skewMs()?.let { k -> mineLocal.slot.mtime.takeIf { it > 0 }?.let { t -> (t + k).coerceAtLeast(0L) } } ?: 0L
                else -> (mineLocal.slot.mtime.takeIf { it > 0 } ?: clock()).let { t -> if (serverNow != null && t > serverNow) serverNow else t }
            }
            val meta = StateMeta(sha, tmp.length(), etag, made,
                StateMeta.clean(CloudLayout.safeDevice(safe { deviceName() })), StateMeta.clean(appVersion), core,
                saveSha ?: StateMeta.NO_SAVE, rom ?: RomIdentity.NONE)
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
            return true
        } catch (e: IOException) {
            report.fail("${game.title}: manual save state: ${e.javaClass.simpleName}")
            return false
        } finally {
            tmp.delete()
            thumb.delete()
        }
    }

    /** [onServer]: what the server has now; only such a slot may be replaced. */
    private fun pull(
        game: LibraryGame, item: ManualItem, onServer: Set<String>, report: StateReport, needs: MutableList<StateNeed>, stopped: () -> Boolean,
    ) {
        val core = game.core
        val stem = game.saveStem
        val tmp = tempFile("mdown")
        val thumb = tempFile("mdownthumb")
        try {
            val r = transfer.getToFile(ManualLayout.path(core, stem, item.sha), tmp, StateLimits.MAX_STATE_BYTES)
            when (r) {
                is DavFailure -> {
                    report.fail("${game.title}: manual save state download failed ($r)", r)
                    return
                }
                is DavOk -> {}
            }
            val sha = try {
                CloudStates.sha256Of(tmp)
            } catch (e: IOException) {
                null
            }
            if (sha != item.sha || tmp.length() != item.size) {
                report.skipped.add("${game.title}: a cloud manual save state changed during the download")
                return
            }
            var hasThumb = false
            try {
                val t = dav.get(ManualLayout.thumbPath(core, stem, item.sha), ManualLimits.MAX_THUMB_BYTES)
                if (t is DavOk && t.value.bytes.isNotEmpty()) {
                    thumb.writeBytes(t.value.bytes)
                    hasThumb = true
                }
            } catch (e: Exception) {
                log("manual state picture not downloaded: ${e.javaClass.simpleName}")
            }
            val slot = if (isPlaying() || stopped()) null else localIo.call {
                if (isPlaying() || stopped()) null else local.install(game, tmp, if (hasThumb) thumb else null, item.sha, { it in onServer }, item.madeMs)
            }
            if (slot == null) {
                if (stopped()) return
                if (!isPlaying()) needs.add(StateNeed(game, StateNeedKind.MANUAL_NO_SLOT, item.sha, "no free slot on this device"))
                if (isPlaying()) report.waiting.add("${game.title} (manual save state)")
                else report.skipped.add(
                    "${game.title}: a cloud manual save state has no free slot (all 10 hold states that are not on the server yet or were changed)",
                )
                return
            }
            index.addKnownManual(core, stem, item.sha, clock())
            report.manualPulled.add(game.title)
        } catch (e: IOException) {
            report.fail("${game.title}: manual save state not put in place (${e.javaClass.simpleName})")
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
     */
    fun pullByHand(game: LibraryGame, path: String, meta: StateMeta, thumbPath: String?, allowUnknownRom: Boolean = false): Pair<String?, String?> {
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
            var hasThumb = false
            if (thumbPath != null) {
                try {
                    val t = dav.get(thumbPath, ManualLimits.MAX_THUMB_BYTES)
                    if (t is DavOk && t.value.bytes.isNotEmpty()) {
                        thumb.writeBytes(t.value.bytes)
                        hasThumb = true
                    }
                } catch (e: Exception) {
                    log("picture not downloaded: ${e.javaClass.simpleName}")
                }
            }
            val there = whatIsThere(game)
            val slot = localIo.call {
                if (isPlaying()) null else local.install(game, tmp, if (hasThumb) thumb else null, meta.sha256, { it.take(ManualLayout.HEX) in there }, meta.madeMs)
            } ?: return null to if (isPlaying()) "a game is running" else "no free state slot (every slot holds a state that is not on the server yet)"
            // U9: only a manual object is "known" (on the server as one); a pulled eject state is not.
            if (ManualLayout.shaPrefixOf(stem, path.substringAfterLast('/')) != null) index.addKnownManual(core, stem, meta.sha256, clock())
            log("cloud copies: ${game.title}: a cloud state was put in slot $slot by hand")
            return slot to null
        } catch (e: IOException) {
            return null to "not put in place (${e.javaClass.simpleName})"
        } finally {
            tmp.delete()
            thumb.delete()
        }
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
