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
) {
    private val transfer: WebDavApi get() = dav.withTimeouts(StateLimits.TRANSFER)

    /** One local manual state with its content hash. */
    private data class Local(val slot: LocalSlot, val sha: String)

    private data class HashKey(val core: String, val stem: String, val suffix: String)
    private data class Hashed(val size: Long, val mtime: Long, val sha: String)

    private val hashes = HashMap<HashKey, Hashed>()

    /** What the server holds under `_states/<core>/`, listed once per core per run. */
    class Listing(val entries: List<DavEntry>)

    /** The core folder's listing, or null when the server could not be asked (reported by the caller). */
    fun list(core: String): Listing? = when (val r = dav.propfind(StateLayout.coreDir(core), 1)) {
        is DavOk -> Listing(r.value.filter { !it.isDir })
        is DavFailure.NotFound -> Listing(emptyList())
        is DavFailure -> null
    }

    /**
     * Syncs this game's manual states. [canPull] false (a game is running): only uploads. Returns
     * silently when the game has none on either side.
     */
    fun sync(game: LibraryGame, listing: Listing, report: StateReport, canPull: Boolean, saveSha: String?) {
        if (!ManualLayout.syncable(game)) return
        val core = game.core
        val stem = game.saveStem
        try {
            val mine = listing.entries.filter { ManualLayout.belongsTo(stem, it.name) }
            val serverBytes = mine.sumOf { maxOf(0L, it.size) }
            val byName = mine.associateBy { it.name }

            // --- this device
            val locals = hashLocals(game, report)
            // --- the server: every state object with a sidecar that describes it
            val remote = ArrayList<ManualItem>()
            for (e in mine) {
                val prefix = ManualLayout.shaPrefixOf(stem, e.name) ?: continue
                if (e.size <= 0L) continue
                val metaEntry = byName[e.name + StateLayout.META_SUFFIX] ?: continue // being written: skipped until its sidecar is there
                val meta = readMeta(game, e, metaEntry) ?: continue
                if (!meta.sha256.startsWith(prefix)) continue
                remote.add(ManualItem(meta.sha256, meta.size, meta.madeMs))
            }
            val plan = ManualDecide.plan(
                locals.map { ManualItem(it.sha, it.slot.size, it.slot.mtime) },
                remote,
                index.knownManual(core, stem),
                serverBytes,
            )
            if (locals.isEmpty() && remote.isEmpty()) return

            // Contents seen on both sides: remember them so that deleting one here sticks.
            for (b in plan.both) index.addKnownManual(core, stem, b.sha, clock())

            for (item in plan.push) push(game, item, locals, remote.any { it.sha == item.sha }, report, saveSha)
            if (plan.overCap.isNotEmpty()) {
                report.skipped.add(
                    "${game.title}: ${plan.overCap.size} manual save state(s) not uploaded: the server already holds " +
                        "${serverBytes shr 20} MiB for this game (limit ${ManualLimits.MAX_GAME_TOTAL_BYTES shr 20} MiB); " +
                        "remove old ones from _states/$core/ on the server",
                )
            }
            if (plan.tooBig > 0) report.skipped.add("${game.title}: ${plan.tooBig} manual save state(s) over ${StateLimits.MAX_STATE_BYTES shr 20} MiB")

            if (plan.pull.isNotEmpty()) {
                if (!canPull || isPlaying()) {
                    report.waiting.add("${game.title} (${plan.pull.size} manual save state(s))")
                } else {
                    for (item in plan.pull) pull(game, item, report)
                }
            }
        } catch (e: Exception) {
            report.errors.add("${game.title}: manual save states: ${e.javaClass.simpleName}")
        }
    }

    // -- this device ----------------------------------------------------------------------------

    private fun hashLocals(game: LibraryGame, report: StateReport): List<Local> {
        val slots = localIo.call { local.list(game) }
        val out = ArrayList<Local>()
        val seen = HashSet<String>()
        for (slot in slots) {
            if (slot.size > StateLimits.MAX_STATE_BYTES) {
                report.skipped.add("${game.title}: manual save state ${slot.suffix} over ${StateLimits.MAX_STATE_BYTES shr 20} MiB")
                continue
            }
            val key = HashKey(game.core, game.saveStem, slot.suffix)
            val cached = hashes[key]
            val sha = if (cached != null && slot.mtime > 0 && cached.size == slot.size && cached.mtime == slot.mtime) {
                cached.sha
            } else {
                val tmp = tempFile("mhash")
                try {
                    if (!localIo.call { local.copyTo(game, slot.suffix, tmp) }) continue
                    CloudStates.sha256Of(tmp).also { hashes[key] = Hashed(slot.size, slot.mtime, it) }
                } catch (e: IOException) {
                    report.errors.add("${game.title}: manual save state ${slot.suffix} could not be read")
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

    private fun readMeta(game: LibraryGame, state: DavEntry, metaEntry: DavEntry): StateMeta? {
        val m = dav.get(StateLayout.coreDir(game.core) + "/" + metaEntry.name, StateLimits.MAX_META_BYTES)
        val meta = (m as? DavOk)?.value?.let { StateMeta.parse(it.bytes) } ?: return null
        val ok = meta.core == game.core && state.etag != null && meta.etag == state.etag &&
            (state.size < 0 || meta.size == state.size) &&
            (CloudLayout.shaFromEtag(state.etag)?.let { it == meta.sha256 } ?: true)
        return meta.takeIf { ok }
    }

    private fun push(game: LibraryGame, item: ManualItem, locals: List<Local>, onServer: Boolean, report: StateReport, saveSha: String?) {
        if (onServer) return
        val core = game.core
        val stem = game.saveStem
        val mineLocal = locals.firstOrNull { it.sha == item.sha } ?: return
        val tmp = tempFile("mup")
        val thumb = tempFile("mthumb")
        try {
            if (!localIo.call { local.copyTo(game, mineLocal.slot.suffix, tmp) }) return
            val sha = CloudStates.sha256Of(tmp)
            if (sha != item.sha) {
                report.skipped.add("${game.title}: manual save state ${mineLocal.slot.suffix} changed during the sync")
                return
            }
            val path = ManualLayout.path(core, stem, sha)
            val client = transfer
            var put = client.putFile(path, tmp, PutCondition.CreateOnly)
            if (put is DavFailure.Conflict) {
                client.mkdirs(StateLayout.coreDir(core))
                put = client.putFile(path, tmp, PutCondition.CreateOnly)
            }
            when (put) {
                is DavOk -> {}
                // The same content is already there (another device, or an earlier try): checked below.
                is DavFailure.PreconditionFailed -> {}
                is DavFailure -> {
                    report.errors.add("${game.title}: manual save state upload failed ($put)")
                    return
                }
            }
            val putEtag = (put as? DavOk)?.value?.etag
            val seen = when (val st = client.stat(path)) {
                is DavOk -> st.value
                is DavFailure -> {
                    report.errors.add("${game.title}: the uploaded manual save state could not be checked ($st)")
                    return
                }
            }
            UploadCheck.stateProblem(sha, tmp.length(), putEtag, seen)?.let { why ->
                report.errors.add("${game.title}: manual save state uploaded, but $why; not recorded")
                return
            }
            val etag = putEtag ?: seen.etag
            if (etag == null) {
                report.errors.add("${game.title}: the server sent no ETag for the uploaded manual save state")
                return
            }
            // The picture is a nicety: best effort, never a reason to fail the state.
            try {
                if (localIo.call { local.thumbTo(game, mineLocal.slot.suffix, thumb) } && thumb.length() in 1..ManualLimits.MAX_THUMB_BYTES.toLong()) {
                    client.putFile(ManualLayout.thumbPath(core, stem, sha), thumb, PutCondition.CreateOnly)
                }
            } catch (e: Exception) {
                log("manual state picture not uploaded: ${e.javaClass.simpleName}")
            }
            val meta = StateMeta(sha, tmp.length(), etag, mineLocal.slot.mtime.takeIf { it > 0 } ?: clock(),
                StateMeta.clean(CloudLayout.safeDevice(safe { deviceName() })), StateMeta.clean(appVersion), core,
                saveSha ?: StateMeta.NO_SAVE)
            val metaPath = ManualLayout.metaPath(core, stem, sha)
            val bytes = meta.format().toByteArray(Charsets.UTF_8)
            val metaPut = dav.put(metaPath, bytes, PutCondition.CreateOnly)
            // PreconditionFailed: another device wrote the same content's sidecar first: fine, it describes the same bytes.
            if (metaPut !is DavOk && metaPut !is DavFailure.PreconditionFailed) {
                report.errors.add("${game.title}: the manual save state description was not written")
                return
            }
            val back = dav.get(metaPath, StateLimits.MAX_META_BYTES)
            val parsed = (back as? DavOk)?.value?.let { StateMeta.parse(it.bytes) }
            if (parsed == null || parsed.sha256 != sha || parsed.size != meta.size) {
                report.errors.add("${game.title}: the manual save state description could not be read back; not recorded")
                return
            }
            index.addKnownManual(core, stem, sha, clock())
            report.manualPushed.add(game.title)
        } catch (e: IOException) {
            report.errors.add("${game.title}: manual save state: ${e.javaClass.simpleName}")
        } finally {
            tmp.delete()
            thumb.delete()
        }
    }

    private fun pull(game: LibraryGame, item: ManualItem, report: StateReport) {
        val core = game.core
        val stem = game.saveStem
        val tmp = tempFile("mdown")
        val thumb = tempFile("mdownthumb")
        try {
            val r = transfer.getToFile(ManualLayout.path(core, stem, item.sha), tmp, StateLimits.MAX_STATE_BYTES)
            when (r) {
                is DavFailure -> {
                    report.errors.add("${game.title}: manual save state download failed ($r)")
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
            val known = index.knownManual(core, stem)
            val slot = localIo.call {
                if (isPlaying()) null else local.install(game, tmp, if (hasThumb) thumb else null, item.sha, known)
            }
            if (slot == null) {
                if (isPlaying()) report.waiting.add("${game.title} (manual save state)")
                else report.skipped.add(
                    "${game.title}: a cloud manual save state has no free slot (all 10 hold states that are not on the server yet or were changed)",
                )
                return
            }
            index.addKnownManual(core, stem, item.sha, clock())
            report.manualPulled.add(game.title)
        } catch (e: IOException) {
            report.errors.add("${game.title}: manual save state not put in place (${e.javaClass.simpleName})")
        } finally {
            tmp.delete()
            thumb.delete()
        }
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
