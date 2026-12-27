package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DAV_ROM_CHUNK
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.DavRangeStart
import fyi.slot.konkr.saves.cloud.DavSink
import fyi.slot.konkr.saves.cloud.PutCondition
import fyi.slot.konkr.saves.cloud.WebDavApi
import java.io.IOException
import java.io.OutputStream

/** What `roms-status.json` calls `state` (40-app.md 9). */
internal enum class RomRunState(val wire: String) {
    RUNNING("running"), IDLE("idle"), PAUSED("paused"), PLAYING("playing"),
    WAITING_WIFI("waiting-wifi"), WAITING_CHARGE("waiting-charge"), OFFLINE("offline"), ERROR("error"),

    /** test4: the server answered 409 busy (an earlier upload of the file still holds it); a retry is coming. Not a failure. */
    WAITING_SERVER("waiting-server");

    companion object {
        fun of(w: RomWait): RomRunState = when (w) {
            RomWait.PAUSED -> PAUSED
            RomWait.PLAYING -> PLAYING
            RomWait.WIFI -> WAITING_WIFI
            RomWait.CHARGING -> WAITING_CHARGE
        }
    }
}

/** Why [RomTransferEngine.run] returned. */
internal enum class RomRunResult { IDLE, AUTH, WAITING, NO_SPACE, STOPPED }

/** Events from the transfer thread. Implementations must be quick and must not throw. */
internal interface RomTransferListener {
    fun onState(state: RomRunState, reason: String?) {}
    fun onProgress(item: RomQueueItem, done: Long, total: Long) {}
    fun onItemDone(item: RomQueueItem) {}
    fun onItemFailed(item: RomQueueItem, error: String) {}

    /** The item's file left the server (404): it was dropped from the queue. */
    fun onItemDropped(item: RomQueueItem, reason: String) {}

    /** A push met 412: the path exists on the server now; the caller re-plans that file (30-operations.md 6). */
    fun onReplan(item: RomQueueItem) {}
}

/**
 * Runs the queue one file at a time (30-operations.md 10, 40-app.md 6.2). No Android types, no real clock, no real
 * network: everything comes in through the constructor so plain JUnit drives it.
 *
 * - [waitReason] is asked at the start of each file and between 1 MiB of a download: PAUSED and PLAYING block (polling
 *   with [sleep]) and the download resumes from the part file; WIFI and CHARGING let only the [own] files run, and
 *   [run] returns WAITING when none of them is left.
 * - Network failures back off [BACKOFF_MS] then fail the file for this run; 401 stops the run; 404 on a download drops
 *   the item; 413 and 507 fail it with the server's reason; 412 on a push asks for a re-plan.
 * - A download resumes from the part file's real size (`Range` + `If-Range`); a 200 answer restarts it. A part is
 *   continued only when the ETag recorded beside it ([RomTargets.partTagName], written when its first byte arrives)
 *   is this item's ETag (test5): a part of another server copy, or with no record, starts again from 0 (it could
 *   splice two versions, and above 64 MiB the content hash only samples the file). The
 *   first answer's ETag is stored at once; when it differs from the planned one the expected hash and size are taken
 *   from that answer (the ETag carries the hash), so a server copy that changed restarts cleanly instead of failing.
 * - Just before a download becomes visible the local file is checked again: `get` and `conflict` are create-only (a
 *   file that appeared since the plan is never replaced) and `update` replaces only a copy whose hash is still the
 *   base. Otherwise the item asks for a re-plan.
 * - An upload is done only when the server confirmed it: a 201 for the final chunk (or for a finish retry), or a HEAD
 *   whose ETag proves this file's hash. A server that holds every byte without a 201 gets a finish retry (HEAD with
 *   the upload id, then the last byte again); anything else fails or retries the item and never records a base.
 */
internal class RomTransferEngine(
    private val api: WebDavApi,
    private val files: RomFiles,
    private val queue: RomQueue,
    private val listener: RomTransferListener = object : RomTransferListener {},
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val waitReason: () -> RomWait? = { null },
    /** The player's own files ([RomOwnRun]): they run while Wi-Fi Only or Only While Charging holds the others back. */
    private val own: (RomQueueItem) -> Boolean = { false },
    private val stopRequested: () -> Boolean = { false },
    private val chunkBytes: Int = DAV_ROM_CHUNK,
    /**
     * The sync index's base hash of a server path (30-operations.md 5), read just before an `update` replaces a local
     * file. Null (tests without an index): the re-check of the local copy is skipped.
     */
    private val baseOf: ((String) -> String?)? = null,
    /**
     * The index's mtime of a server path. A sampled (`samp1:`) base can't show a same-size patch, so an `update` replaces
     * such a file only while its mtime is the recorded one. Null (tests without an index): hash only.
     */
    private val syncedMtimeOf: ((String) -> Long?)? = null,
    /** A transfer bigger than this may step aside for smaller waiting files (test4). */
    private val yieldBig: Long = YIELD_BIG,
    /** Waiting files smaller than this make a big transfer step aside. */
    private val yieldSmall: Long = YIELD_SMALL,
    /** A cancel of this queue item id requested from outside ([RomCancelFlags.consume]); true once per request. */
    private val cancelRequested: (String) -> Boolean = { false },
    /** 3e: the longest single [sleep] of a network-retry wait, so Cancel and stop are seen during it. */
    private val waitStepMs: Long = WAIT_STEP_MS,
) {
    companion object {
        private const val SIGN_IN_FAILED = "Sign-in failed. Check Library > Saves > Cloud Saves"
        val BACKOFF_MS: LongArray = longArrayOf(30_000L, 120_000L, 600_000L)
        const val SPACE_MARGIN: Long = 256L * 1024 * 1024
        const val CHECK_STEP: Long = 1024L * 1024
        const val POLL_MS: Long = 1_000L
        const val WAIT_STEP_MS: Long = 500L
        const val ROOT = "slot-roms/"
        const val BUSY_TEXT = "The server is busy with an earlier upload of this file, trying again"

        /** Big transfers (above [YIELD_BIG]) step aside between 1 MiB pieces for waiting files below [YIELD_SMALL]. */
        const val YIELD_BIG: Long = 64L * 1024 * 1024
        const val YIELD_SMALL: Long = 64L * 1024 * 1024

        /** At most this many yields in a row; the count starts again after [YIELD_BIG] bytes of progress. */
        const val MAX_YIELDS: Int = 3
        const val YIELD_TEXT = "Paused for smaller files"

        /** `slot-f-` plus 32 hex digits of SHA-256 over path, size and mtime: same file, same id. */
        internal fun stableUploadId(path: String, size: Long, mtime: Long): String {
            val d = java.security.MessageDigest.getInstance("SHA-256").digest("$path\n$size\n$mtime".toByteArray(Charsets.UTF_8))
            val sb = StringBuilder("slot-f-")
            for (i in 0 until 16) sb.append(String.format(java.util.Locale.ROOT, "%02x", d[i].toInt() and 0xff))
            return sb.toString()
        }
    }

    @Volatile private var cancelCurrent = false

    /** The id of the item being transferred, or null. */
    @Volatile var currentId: String? = null
        private set

    /** The id of the item whose network-retry wait is running, or null (3e): Cancel means this one then. */
    @Volatile var waitingId: String? = null
        private set

    /** Cancel current file (its part file stays so a later Get resumes). */
    fun cancelCurrent() { cancelCurrent = true }

    private val retries = HashMap<String, Int>()

    /**
     * The best offset the item ever reached at a network failure (test5; test5 round 2: the best, not the last). The
     * retry count starts again only when an attempt that kept its bytes ([attemptFrom] at least this) got past it.
     */
    private val retryAt = HashMap<String, Long>()

    /** The lowest offset the current attempt of an item worked from (0 when its part or held upload was lost). */
    private val attemptFrom = HashMap<String, Long>()

    private fun noteFrom(id: String, offset: Long) {
        val cur = attemptFrom[id]
        if (cur == null || offset < cur) attemptFrom[id] = offset
    }
    private val verifyRetries = HashMap<String, Int>()
    private val yieldStreak = HashMap<String, Int>()

    /**
     * Whether the big transfer [item] ([total] bytes) steps aside now: only when a smaller file waits, only after it
     * moved some bytes in this turn ([moved]), and at most [MAX_YIELDS] times in a row (the streak resets once the
     * item moved [yieldBig] bytes in one turn); never once every byte is there ([done]). Its part file (download) or
     * held upload and upload id stay.
     */
    private fun shouldYield(item: RomQueueItem, total: Long, done: Long, moved: Long): Boolean {
        if (total <= yieldBig || moved <= 0L || done >= total) return false
        var streak = yieldStreak[item.id] ?: 0
        if (streak > 0 && moved >= yieldBig) { yieldStreak.remove(item.id); streak = 0 }
        if (streak >= MAX_YIELDS) return false
        val w = waitReason()
        val runs: (RomQueueItem) -> Boolean = if (w != null && ownPasses(w)) own else { _ -> true }
        if (!queue.smallerWaiting(item.copy(size = total), yieldSmall, runs)) return false
        yieldStreak[item.id] = streak + 1
        return true
    }

    private sealed class Step {
        object Done : Step()
        class Interrupted(val wait: RomWait?) : Step()
        class Failed(val error: String) : Step()
        class Dropped(val reason: String) : Step()
        class Auth(val detail: String) : Step()
        class NoSpace(val message: String) : Step()
        class Replan(val error: String) : Step()
        class Transient(val failure: DavFailure) : Step()
        object Cancelled : Step()

        /** A big transfer stepped aside for smaller waiting files; it stays queued with its part. */
        object Yielded : Step()
    }

    /** Runs until the queue has nothing runnable. See [RomRunResult]. */
    fun run(): RomRunResult {
        queue.recover()
        var ranOwn = false
        while (true) {
            if (stopRequested()) return RomRunResult.STOPPED
            val w = waitReason()
            val ownOnly = w != null && ownPasses(w)
            if (w != null && !ownOnly) {
                listener.onState(RomRunState.of(w), null)
                sleep(POLL_MS)
                continue
            }
            val item = if (ownOnly) queue.next(own) else queue.next()
            if (item == null) {
                // others still wait; after the player's own files alone, an empty queue is just done
                if (w != null && (!ranOwn || queue.hasRunnable())) {
                    listener.onState(RomRunState.of(w), null)
                    return RomRunResult.WAITING
                }
                listener.onState(RomRunState.IDLE, null)
                return RomRunResult.IDLE
            }
            if (ownOnly) ranOwn = true
            listener.onState(RomRunState.RUNNING, null)
            currentId = item.id
            cancelCurrent = false
            cancelRequested(item.id) // a request left from an earlier turn of this item (it had already ended) is stale
            if (queue.setState(item.id, RomQState.RUNNING) == null) {
                // Cancel All (or a Cancel) removed it between next() and now: skip it.
                currentId = null
                continue
            }
            attemptFrom.remove(item.id)
            val step0 = try {
                if (item.isPush) upload(queue.get(item.id) ?: item) else download(queue.get(item.id) ?: item)
            } catch (e: IOException) {
                Step.Failed("cannot access the file: " + e.javaClass.simpleName)
            } catch (e: RuntimeException) {
                Step.Failed("internal error: " + e.javaClass.simpleName)
            }
            // Set before currentId clears, so there is no moment in which a Cancel finds neither.
            if (step0 is Step.Transient) waitingId = item.id
            currentId = null
            // A cancel that arrived while the file stepped aside or was interrupted is not lost: the item ends Cancelled
            // instead of going back to the queue (review fix 2).
            val step = if ((step0 is Step.Yielded || step0 is Step.Interrupted) && (cancelCurrent || cancelRequested(item.id))) Step.Cancelled else step0
            when (step) {
                is Step.Yielded -> {
                    queue.setState(item.id, RomQState.QUEUED, YIELD_TEXT)
                }
                is Step.Done -> {
                    retries.remove(item.id)
                    retryAt.remove(item.id)
                    yieldStreak.remove(item.id)
                    val done = queue.setState(item.id, RomQState.DONE) ?: item
                    listener.onItemDone(done)
                }
                is Step.Interrupted -> {
                    queue.setState(item.id, RomQState.QUEUED)
                    if (step.wait == null && stopRequested()) return RomRunResult.STOPPED
                }
                is Step.Cancelled -> {
                    val f = queue.setState(item.id, RomQState.FAILED, "Cancelled") ?: item
                    listener.onItemFailed(f, "Cancelled")
                }
                is Step.Failed -> {
                    val f = queue.setState(item.id, RomQState.FAILED, step.error) ?: item
                    listener.onItemFailed(f, step.error)
                }
                is Step.Replan -> {
                    val f = queue.setState(item.id, RomQState.FAILED, step.error) ?: item
                    listener.onReplan(f)
                    listener.onItemFailed(f, step.error)
                }
                is Step.Dropped -> {
                    queue.remove(item.id)
                    listener.onItemDropped(item, step.reason)
                }
                is Step.Auth -> {
                    queue.setState(item.id, RomQState.QUEUED, SIGN_IN_FAILED)
                    listener.onState(RomRunState.ERROR, "sign-in failed")
                    return RomRunResult.AUTH
                }
                is Step.NoSpace -> {
                    queue.setState(item.id, RomQState.PAUSED, step.message)
                    listener.onState(RomRunState.ERROR, step.message)
                    return RomRunResult.NO_SPACE
                }
                is Step.Transient -> {
                    val at = queue.get(item.id)?.offset ?: 0L
                    val best = retryAt[item.id]
                    val from = attemptFrom.remove(item.id) ?: 0L
                    // Not stuck only when this attempt kept its bytes and got past the best offset ever reached: an
                    // attempt that restarted from byte 0 and got a little further each time must not reset forever.
                    if (best != null && at > best && from >= best) retries.remove(item.id)
                    if (best == null || at > best) retryAt[item.id] = at
                    val n = retries[item.id] ?: 0
                    if (n < BACKOFF_MS.size) {
                        retries[item.id] = n + 1
                        if (step.failure is DavFailure.Conflict) {
                            // 409 without an offset: the server answered, but another upload of this file or a missing
                            // folder blocks this one. Not a network problem.
                            queue.setState(item.id, RomQState.QUEUED, BUSY_TEXT)
                            listener.onState(RomRunState.WAITING_SERVER, BUSY_TEXT)
                        } else {
                            queue.setState(item.id, RomQState.QUEUED, "Network problem; trying again")
                            listener.onState(RomRunState.OFFLINE, step.failure.detail.ifEmpty { "network" })
                        }
                        if (waitOrCancel(item.id, BACKOFF_MS[n])) {
                            retries.remove(item.id)
                            retryAt.remove(item.id)
                            yieldStreak.remove(item.id)
                            val f = queue.setState(item.id, RomQState.FAILED, "Cancelled") ?: item
                            listener.onItemFailed(f, "Cancelled")
                        }
                    } else {
                        retries.remove(item.id)
                        retryAt.remove(item.id)
                        val msg = if (step.failure is DavFailure.Conflict) BUSY_TEXT.replace(", trying again", "")
                            else "Network problem: " + describe(step.failure)
                        val f = queue.setState(item.id, RomQState.FAILED, msg) ?: item
                        listener.onItemFailed(f, msg)
                    }
                    waitingId = null
                }
            }
        }
    }

    /**
     * The network-retry wait of item [id] (3e), in steps of [waitStepMs]. Ends early when the item is cancelled (also
     * by Cancel All, which takes it off the queue) or a stop is requested. True when it was cancelled; its part stays.
     */
    private fun waitOrCancel(id: String, ms: Long): Boolean {
        waitingId = id
        var left = ms
        var cancelled = false
        while (true) {
            if (cancelCurrent || cancelRequested(id) || queue.get(id) == null) { cancelled = true; break }
            if (left <= 0L || stopRequested()) break
            val step = minOf(left, waitStepMs)
            sleep(step)
            left -= step
        }
        waitingId = null
        // A Cancel that read [waitingId] just before it cleared.
        return cancelled || cancelRequested(id)
    }

    // ----------------------------------------------------------------------------------------- downloads

    private fun interrupt(): Step? {
        if (cancelCurrent) return Step.Cancelled
        val cur = currentId
        if (cur != null && cancelRequested(cur)) return Step.Cancelled
        // The item left the queue (Cancel All, or a Cancel that removed it): stop, keeping the part file.
        if (cur != null && queue.get(cur) == null) return Step.Cancelled
        if (stopRequested()) return Step.Interrupted(null)
        if (cur != null && queue.get(cur)?.let { RomTransferGate.holds(it) } == true) return Step.Interrupted(null)
        val w = waitReason()
        if (w != null && !(ownPasses(w) && cur != null && queue.get(cur)?.let(own) == true)) return Step.Interrupted(w)
        return null
    }

    private fun ownPasses(w: RomWait): Boolean = w == RomWait.WIFI || w == RomWait.CHARGING

    private class Stop : IOException("interrupted")

    private fun download(item0: RomQueueItem): Step {
        var item = item0
        val t = try { RomTargets.parse(item.target) } catch (e: IllegalArgumentException) { return Step.Failed("bad target") }
        val sink = files.sinkFor(item.target)
        val finalName = t.name
        val part = RomTargets.partName(finalName)
        sink.repair(finalName)
        // The plan can be older than the file: one that is there already is not downloaded again.
        if (item.op == "get" && sink.exists(finalName)) return alreadyThere(item, sink, finalName)
        var restarts = 0
        while (true) {
            var have = sink.size(part)
            if (have < 0) have = 0
            if (item.size > 0 && have > item.size) { dropPart(sink, finalName); have = 0 }
            // Continue only a part of this very server copy (test5): no validator, or a part recorded for another ETag
            // (an older Get of a file that changed since), could splice two versions. Start over.
            if (have > 0 && (item.etag == null || partTag(sink, finalName) != item.etag)) { dropPart(sink, finalName); have = 0 }
            noteFrom(item.id, have)
            if (item.size > 0 && have < item.size) {
                val need = item.size - have + SPACE_MARGIN
                val free = sink.freeBytes()
                if (free >= 0 && free < need) {
                    return Step.NoSpace("Not enough space for " + finalName + " (needs " + RomSyncPlan.fmt(need) + ", " + RomSyncPlan.fmt(free) + " free)")
                }
            }
            if (have == 0L || have < item.size || item.size <= 0L) {
                val before = interrupt()
                if (before != null) return before
                val result = fetch(item, sink, part, have)
                when (result) {
                    is Fetched.Failure -> return result.step
                    is Fetched.Restart -> {
                        dropPart(sink, finalName)
                        if (++restarts > 2) return Step.Failed("The server keeps refusing to continue this download")
                        continue
                    }
                    is Fetched.Ok -> {
                        if (result.restarted) {
                            queue.update(item.id) { it.copy(error = "Server copy changed while downloading; starting over", etag = result.etag ?: it.etag, size = if (result.total >= 0) result.total else it.size) }
                        } else if (result.total >= 0 && item.size != result.total) {
                            queue.update(item.id) { it.copy(size = result.total) }
                        }
                        // begin() may have refreshed the etag, hash and size from the server's answer.
                        item = queue.get(item.id) ?: item
                    }
                }
            }
            // Verify before the file becomes visible (30-operations.md 10).
            val got = sink.size(part)
            var problem: String? = null
            if (item.size > 0 && got != item.size) problem = "size"
            if (problem == null && item.hash != null) {
                val h = sink.openRead(part)?.use { RomHash.contentHash(it) }
                if (h == null || !h.equals(item.hash, ignoreCase = true)) problem = "hash"
            }
            if (problem != null) {
                dropPart(sink, finalName)
                val n = verifyRetries[item.id] ?: 0
                if (n < 1) {
                    verifyRetries[item.id] = n + 1
                    restarts++
                    continue
                }
                verifyRetries.remove(item.id)
                return Step.Failed("The downloaded copy did not match the server")
            }
            verifyRetries.remove(item.id)
            // Re-check the local side just before the file becomes visible (the plan may be minutes old).
            val exists = sink.exists(finalName)
            if (exists) {
                if (item.op != "update") return alreadyThere(item, sink, finalName)
                val baseLookup = baseOf
                if (baseLookup != null) {
                    val base = baseLookup(item.path)
                    val lh = sink.openRead(finalName)?.use { RomHash.contentHash(it) }
                    val unchanged = lh != null && ((base != null && lh.equals(base, ignoreCase = true)) ||
                        (item.hash != null && lh.equals(item.hash, ignoreCase = true)))
                    val sampled = lh != null && lh.startsWith("samp1:", ignoreCase = true)
                    val then = if (sampled) syncedMtimeOf?.let { it(item.path) ?: 0L } else null
                    if (!unchanged || (then != null && (then <= 0L || files.mtimeOf(item.target) != then))) {
                        return Step.Replan(finalName + " changed on this device since the plan, so it was not replaced; checking again")
                    }
                }
            }
            // a game may have been loaded while the last bytes were checked: the finished part waits
            if (RomTransferGate.holds(item)) return Step.Interrupted(null)
            sink.finish(part, finalName, exists)
            try { sink.delete(RomTargets.partTagName(finalName)) } catch (_: IOException) {}
            queue.update(item.id) { it.copy(offset = got) }
            listener.onProgress(item, got, got)
            return Step.Done
        }
    }

    /** A download finds its file here: the server's own content is done, another one is left for the next plan. */
    private fun alreadyThere(item: RomQueueItem, sink: LocalSink, finalName: String): Step {
        val want = item.hash
        val here = if (want == null) null else sink.openRead(finalName)?.use { RomHash.contentHash(it) }
        if (want != null && here != null && here.equals(want, ignoreCase = true)) {
            dropPart(sink, finalName)
            queue.update(item.id) { it.copy(offset = item.size) }
            return Step.Done
        }
        return Step.Replan(finalName + " appeared on this device since the plan, so it was not replaced; checking again")
    }

    /** The ETag recorded beside the part of [finalName], or null (no record, unreadable). */
    private fun partTag(sink: LocalSink, finalName: String): String? = try {
        val n = RomTargets.partTagName(finalName)
        val sz = sink.size(n)
        if (sz <= 0L || sz > 4096L) null else sink.openRead(n)?.use { String(it.readAt(0L, sz.toInt()), Charsets.UTF_8) }
    } catch (e: IOException) {
        null
    }

    /** Records [tag] as the server copy a part starting at byte 0 comes from (no tag: no record, so it is never continued). */
    private fun writePartTag(sink: LocalSink, finalName: String, tag: String?) {
        val n = RomTargets.partTagName(finalName)
        sink.delete(n)
        if (tag != null) sink.openAppend(n).use { it.write(tag.toByteArray(Charsets.UTF_8)) }
    }

    private fun dropPart(sink: LocalSink, finalName: String) {
        sink.delete(RomTargets.partName(finalName))
        try { sink.delete(RomTargets.partTagName(finalName)) } catch (_: IOException) {}
    }

    private sealed class Fetched {
        class Ok(val restarted: Boolean, val total: Long, val etag: String?) : Fetched()
        class Failure(val step: Step) : Fetched()

        /** The held part cannot be continued (416, or the server continued at another byte): start again from 0. */
        object Restart : Fetched()
    }

    private fun fetch(item: RomQueueItem, sink: LocalSink, part: String, startAt: Long): Fetched {
        var out: OutputStream? = null
        var written = startAt
        var sinceCheck = 0L
        var stop: Step? = null
        var badStart = false
        var moved = 0L
        val dav = object : DavSink {
            override fun begin(start: DavRangeStart) {
                val tag = start.etag
                if (tag != null && tag != item.etag) {
                    // First validator for this item, or the server copy changed since the plan: remember it now (so a
                    // resume after a kill sends it as If-Range) and expect the hash and size this answer stands for.
                    val first = item.etag == null
                    queue.update(item.id) {
                        it.copy(
                            etag = tag,
                            hash = RomEtag.hashOf(tag) ?: (if (first) it.hash else null),
                            size = if (start.totalBytes >= 0) start.totalBytes else it.size,
                        )
                    }
                }
                if (start.restart) {
                    sink.delete(part)
                    written = 0L
                    noteFrom(item.id, 0L)
                } else if (start.firstByte != written) {
                    badStart = true
                    throw IOException("the server continued at the wrong byte")
                }
                // A part that starts now records which server copy its bytes are (test5), before the first byte lands.
                if (written == 0L) writePartTag(sink, item.target.let { RomTargets.parse(it).name }, tag)
                out = sink.openAppend(part)
            }

            override fun write(buf: ByteArray, off: Int, len: Int) {
                out!!.write(buf, off, len)
                written += len
                moved += len
                sinceCheck += len
                if (sinceCheck >= CHECK_STEP) {
                    sinceCheck = 0L
                    queue.noteProgress(item.id, written)
                    listener.onProgress(item, written, item.size)
                    val i = interrupt() ?: (if (shouldYield(item, queue.get(item.id)?.size ?: item.size, written, moved)) Step.Yielded else null)
                    if (i != null) {
                        stop = i
                        throw Stop()
                    }
                }
            }
        }
        val ifRange = if (startAt > 0) item.etag else null
        val r = try {
            api.getRange(ROOT + item.path, startAt, ifRange, Long.MAX_VALUE, dav)
        } finally {
            try { out?.close() } catch (_: IOException) {}
        }
        queue.noteProgress(item.id, sink.size(part).coerceAtLeast(0L))
        stop?.let { return Fetched.Failure(it) }
        if (badStart) return Fetched.Restart
        return when (r) {
            is DavOk -> Fetched.Ok(r.value.restart, r.value.totalBytes, r.value.etag)
            is DavFailure -> when {
                r is DavFailure.Unauthorized -> Fetched.Failure(Step.Auth(r.detail))
                r is DavFailure.NotFound -> Fetched.Failure(Step.Dropped("no longer on the server"))
                r.status == 416 -> Fetched.Restart
                r is DavFailure.NoSpace -> Fetched.Failure(Step.NoSpace("Not enough space on this device"))
                r.transient -> Fetched.Failure(Step.Transient(r))
                else -> Fetched.Failure(Step.Failed(describe(r)))
            }
        }
    }

    // ------------------------------------------------------------------------------------------- uploads

    /**
     * An upload id of 16 to 64 characters of [A-Za-z0-9_-]. A stored id is kept. Otherwise it comes from the file
     * (path, size, last-modified), not from the queue id, so the same file queued again (after a cancel or a retry)
     * continues the server's held part instead of opening a second session the server must refuse.
     */
    private fun uploadIdFor(item: RomQueueItem, size: Long): String {
        val raw = item.uploadId ?: stableUploadId(item.path, size, files.mtimeOf(item.target))
        val s = raw.map { if (it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-') it else '-' }.joinToString("")
        return (if (s.length < 16) s.padEnd(16, '0') else s).take(64)
    }

    private fun upload(item0: RomQueueItem): Step {
        var item = item0
        val t = try { RomTargets.parse(item.target) } catch (e: IllegalArgumentException) { return Step.Failed("bad target") }
        val sink = files.sinkFor(item.target)
        val handle = sink.openRead(t.name) ?: return Step.Failed("The file is not on this device any more")
        handle.use { src ->
            val total = src.size
            val id = uploadIdFor(item, total)
            if (item.uploadId != id) { queue.update(item.id) { it.copy(uploadId = id) }; item = queue.get(item.id) ?: item }
            val hash = item.hash ?: RomHash.contentHash(src)
            if (item.hash == null) { queue.update(item.id) { it.copy(hash = hash) }; item = queue.get(item.id) ?: item }
            val path = ROOT + item.path
            if (total == 0L) {
                return when (val r = api.romPut(path, ByteArray(0), PutCondition.CreateOnly)) {
                    is DavOk -> uploaded(item, total, hash, r.value.etag)
                    is DavFailure ->
                        if (r is DavFailure.PreconditionFailed) confirmOrReplan(item, path, total, hash) else uploadFailure(r, item)
                }
            }
            var held = when (val r = api.uploadOffset(path, id)) {
                is DavOk -> r.value.held
                is DavFailure -> when {
                    // 201 to HEAD: the server held the whole file and has just published it (finish retry).
                    r.status == 201 -> return confirmPublished(item, path, total, hash)
                    // 412: the path exists. Maybe it is this very upload, finished before its answer was lost.
                    r is DavFailure.PreconditionFailed -> return confirmOrReplan(item, path, total, hash)
                    r is DavFailure.Conflict && ensureParent(item.path) -> 0L
                    else -> return uploadFailure(r, item)
                }
            }
            if (held > total) return Step.Failed("The server holds more than this file")
            val heldAtStart = held
            noteFrom(item.id, held)
            var recoveries = 0
            var finishTries = 0
            while (true) {
                val i = interrupt()
                if (i != null) return i
                if (held < total && shouldYield(item, total, held, held - heldAtStart)) return Step.Yielded
                if (held >= total) {
                    // Every byte is on the server but nothing confirmed the publish: retry the finish by sending the
                    // last byte again (the server then only re-tries the publish). Never "done" without a 201.
                    if (finishTries++ >= 2) return confirmOrFail(item, path, total, hash, null)
                    when (val r = api.uploadChunk(path, id, total - 1, src.readAt(total - 1, 1), total, hash)) {
                        is DavOk -> return if (r.value.finished) uploaded(item, total, hash, r.value.etag)
                        else Step.Failed("Unexpected answer from the server")
                        is DavFailure.OffsetMismatch -> {
                            if (r.held > total) return Step.Failed("The server holds more than this file")
                            held = r.held
                            noteFrom(item.id, held)
                            if (held < total) queue.noteProgress(item.id, held)
                        }
                        is DavFailure.PreconditionFailed -> return confirmOrReplan(item, path, total, hash)
                        is DavFailure -> return confirmOrFail(item, path, total, hash, r)
                    }
                    continue
                }
                val n = minOf(chunkBytes.toLong(), total - held).toInt()
                val bytes = src.readAt(held, n)
                val last = held + n >= total
                listener.onProgress(item, held, total)
                when (val r = api.uploadChunk(path, id, held, bytes, total, if (last) hash else null)) {
                    is DavOk -> {
                        if (r.value.finished) return uploaded(item, total, hash, r.value.etag)
                        if (r.value.held <= held || r.value.held >= total) return Step.Failed("Unexpected answer from the server")
                        held = r.value.held
                        queue.noteProgress(item.id, held)
                    }
                    is DavFailure.OffsetMismatch -> {
                        if (++recoveries > 3) return Step.Failed("The server keeps a different upload position")
                        when (val h = api.uploadOffset(path, id)) {
                            is DavOk -> { held = h.value.held; noteFrom(item.id, held) }
                            is DavFailure -> return when {
                                h.status == 201 -> confirmPublished(item, path, total, hash)
                                h is DavFailure.PreconditionFailed -> confirmOrReplan(item, path, total, hash)
                                else -> uploadFailure(h, item)
                            }
                        }
                        if (held > total) return Step.Failed("The server holds more than this file")
                    }
                    is DavFailure.Conflict -> {
                        if (recoveries++ == 0 && ensureParent(item.path)) continue
                        return uploadFailure(r, item)
                    }
                    is DavFailure.PreconditionFailed -> return confirmOrReplan(item, path, total, hash)
                    is DavFailure -> {
                        // A final chunk whose answer failed may still have been published: look before retrying.
                        return if (last) confirmOrFail(item, path, total, hash, r) else uploadFailure(r, item)
                    }
                }
            }
        }
    }

    /** The upload is confirmed (201, or a HEAD whose ETag proves [hash]): store what the index records as the base. */
    private fun uploaded(item: RomQueueItem, total: Long, hash: String, etag: String?): Step {
        queue.update(item.id) { it.copy(offset = total, hash = hash, etag = etag ?: it.etag, error = null) }
        return Step.Done
    }

    /** HEAD answered 201 (published by the finish retry): done once the file's ETag proves the hash. */
    private fun confirmPublished(item: RomQueueItem, path: String, total: Long, hash: String): Step {
        val h = api.head(path)
        if (h is DavOk && (h.value.size < 0 || h.value.size == total) && RomEtag.proves(h.value.etag, hash)) {
            return uploaded(item, total, hash, h.value.etag)
        }
        if (h is DavFailure && h.transient) return Step.Transient(h)
        return Step.Failed("The server published the upload but it could not be confirmed; it will be checked again")
    }

    /** 412: the path exists. Our own earlier upload (same hash) counts as done; anything else asks for a re-plan. */
    private fun confirmOrReplan(item: RomQueueItem, path: String, total: Long, hash: String): Step =
        when (val h = api.head(path)) {
            is DavOk ->
                if ((h.value.size < 0 || h.value.size == total) && RomEtag.proves(h.value.etag, hash)) uploaded(item, total, hash, h.value.etag)
                else Step.Replan("The server has this file now; checking again")
            is DavFailure -> if (h.transient) Step.Transient(h) else Step.Replan("The server has this file now; checking again")
        }

    /** The finish was not confirmed ([r] null: retries used up): done only if the server copy proves the hash. */
    private fun confirmOrFail(item: RomQueueItem, path: String, total: Long, hash: String, r: DavFailure?): Step {
        val h = api.head(path)
        if (h is DavOk && (h.value.size < 0 || h.value.size == total) && RomEtag.proves(h.value.etag, hash)) {
            return uploaded(item, total, hash, h.value.etag)
        }
        if (r != null) return uploadFailure(r, item)
        return Step.Failed("The server holds the whole file but did not confirm it; try again later")
    }

    private fun ensureParent(path: String): Boolean {
        if (!path.contains('/')) return false
        return api.mkdirs(ROOT + path.substringBeforeLast('/')) is DavOk
    }

    private fun uploadFailure(r: DavFailure, item: RomQueueItem): Step = when {
        r is DavFailure.Unauthorized -> Step.Auth(r.detail)
        r is DavFailure.PreconditionFailed -> Step.Replan("The server has this file now; checking again")
        // 409 with no upload offset: the folder was just created or another session of this file is still open on the
        // server (it replaces an idle one after a short while). Worth retrying, and not a network problem.
        r is DavFailure.Conflict -> Step.Transient(r)
        r.transient -> Step.Transient(r)
        else -> Step.Failed(describe(r))
    }

    /** Short sentences for the Transfers page (40-app.md 6.4). Never contains credentials. */
    fun describe(f: DavFailure): String = when (f) {
        is DavFailure.Unauthorized -> SIGN_IN_FAILED
        is DavFailure.NoSpace -> "The server has no room: " + f.detail.ifEmpty { "507" }
        is DavFailure.TooLarge -> "The server refused the size" + (if (f.detail.isEmpty()) "" else ": " + f.detail)
        is DavFailure.HashMismatch -> "The server's copy did not match; nothing was kept"
        is DavFailure.Network -> "cannot reach the server"
        is DavFailure.Tls -> "secure connection failed"
        else -> f.javaClass.simpleName.lowercase() + (if (f.status > 0) " (" + f.status + ")" else "") + (if (f.detail.isEmpty()) "" else ": " + f.detail)
    }
}
