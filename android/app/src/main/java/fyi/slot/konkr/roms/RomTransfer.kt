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
    WAITING_WIFI("waiting-wifi"), WAITING_CHARGE("waiting-charge"), OFFLINE("offline"), ERROR("error");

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
 *   with [sleep]) and the download resumes from the part file; WIFI and CHARGING make [run] return WAITING.
 * - Network failures back off [BACKOFF_MS] then fail the file for this run; 401 stops the run; 404 on a download drops
 *   the item; 413 and 507 fail it with the server's reason; 412 on a push asks for a re-plan.
 * - A download resumes from the part file's real size (`Range` + `If-Range`); a 200 answer restarts it.
 */
internal class RomTransferEngine(
    private val api: WebDavApi,
    private val files: RomFiles,
    private val queue: RomQueue,
    private val listener: RomTransferListener = object : RomTransferListener {},
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val waitReason: () -> RomWait? = { null },
    private val stopRequested: () -> Boolean = { false },
    private val chunkBytes: Int = DAV_ROM_CHUNK,
) {
    companion object {
        val BACKOFF_MS: LongArray = longArrayOf(30_000L, 120_000L, 600_000L)
        const val SPACE_MARGIN: Long = 256L * 1024 * 1024
        const val CHECK_STEP: Long = 1024L * 1024
        const val POLL_MS: Long = 1_000L
        const val ROOT = "slot-roms/"
    }

    @Volatile private var cancelCurrent = false

    /** The id of the item being transferred, or null. */
    @Volatile var currentId: String? = null
        private set

    /** Cancel current file (its part file stays so a later Get resumes). */
    fun cancelCurrent() { cancelCurrent = true }

    private val retries = HashMap<String, Int>()
    private val verifyRetries = HashMap<String, Int>()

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
    }

    /** Runs until the queue has nothing runnable. See [RomRunResult]. */
    fun run(): RomRunResult {
        queue.recover()
        while (true) {
            if (stopRequested()) return RomRunResult.STOPPED
            val w = waitReason()
            if (w != null) {
                listener.onState(RomRunState.of(w), null)
                if (w == RomWait.WIFI || w == RomWait.CHARGING) return RomRunResult.WAITING
                sleep(POLL_MS)
                continue
            }
            val item = queue.next()
            if (item == null) {
                listener.onState(RomRunState.IDLE, null)
                return RomRunResult.IDLE
            }
            listener.onState(RomRunState.RUNNING, null)
            currentId = item.id
            cancelCurrent = false
            queue.setState(item.id, RomQState.RUNNING)
            val step = try {
                if (item.isPush) upload(queue.get(item.id) ?: item) else download(queue.get(item.id) ?: item)
            } catch (e: IOException) {
                Step.Failed("cannot access the file: " + e.javaClass.simpleName)
            } catch (e: RuntimeException) {
                Step.Failed("internal error: " + e.javaClass.simpleName)
            }
            currentId = null
            when (step) {
                is Step.Done -> {
                    retries.remove(item.id)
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
                    queue.setState(item.id, RomQState.QUEUED, "Sign-in failed. Check Settings > Library > Cloud Saves")
                    listener.onState(RomRunState.ERROR, "sign-in failed")
                    return RomRunResult.AUTH
                }
                is Step.NoSpace -> {
                    queue.setState(item.id, RomQState.PAUSED, step.message)
                    listener.onState(RomRunState.ERROR, step.message)
                    return RomRunResult.NO_SPACE
                }
                is Step.Transient -> {
                    val n = retries[item.id] ?: 0
                    if (n < BACKOFF_MS.size) {
                        retries[item.id] = n + 1
                        queue.setState(item.id, RomQState.QUEUED, "Network problem; trying again")
                        listener.onState(RomRunState.OFFLINE, step.failure.detail.ifEmpty { "network" })
                        sleep(BACKOFF_MS[n])
                    } else {
                        retries.remove(item.id)
                        val msg = "Network problem: " + describe(step.failure)
                        val f = queue.setState(item.id, RomQState.FAILED, msg) ?: item
                        listener.onItemFailed(f, msg)
                    }
                }
            }
        }
    }

    // ----------------------------------------------------------------------------------------- downloads

    private fun interrupt(): Step? {
        if (cancelCurrent) return Step.Cancelled
        if (stopRequested()) return Step.Interrupted(null)
        val w = waitReason()
        if (w != null) return Step.Interrupted(w)
        return null
    }

    private class Stop : IOException("interrupted")

    private fun download(item0: RomQueueItem): Step {
        var item = item0
        val t = try { RomTargets.parse(item.target) } catch (e: IllegalArgumentException) { return Step.Failed("bad target") }
        val sink = files.sinkFor(item.target)
        val finalName = t.name
        val part = RomTargets.partName(finalName)
        sink.repair(finalName)
        var restarts = 0
        while (true) {
            var have = sink.size(part)
            if (have < 0) have = 0
            if (item.size > 0 && have > item.size) { sink.delete(part); have = 0 }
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
                        sink.delete(part)
                        if (++restarts > 2) return Step.Failed("The server keeps refusing to continue this download")
                        continue
                    }
                    is Fetched.Ok -> {
                        if (result.restarted) {
                            queue.update(item.id) { it.copy(error = "Server copy changed while downloading; starting over", etag = result.etag ?: it.etag, size = if (result.total >= 0) result.total else it.size) }
                            item = queue.get(item.id) ?: item
                        } else if (result.total >= 0 && item.size != result.total) {
                            queue.update(item.id) { it.copy(size = result.total) }
                            item = queue.get(item.id) ?: item
                        }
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
                sink.delete(part)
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
            sink.finish(part, finalName, sink.exists(finalName))
            queue.update(item.id) { it.copy(offset = got) }
            listener.onProgress(item, got, got)
            return Step.Done
        }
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
        val dav = object : DavSink {
            override fun begin(start: DavRangeStart) {
                if (start.restart) {
                    sink.delete(part)
                    written = 0L
                } else if (start.firstByte != written) {
                    badStart = true
                    throw IOException("the server continued at the wrong byte")
                }
                out = sink.openAppend(part)
            }

            override fun write(buf: ByteArray, off: Int, len: Int) {
                out!!.write(buf, off, len)
                written += len
                sinceCheck += len
                if (sinceCheck >= CHECK_STEP) {
                    sinceCheck = 0L
                    queue.noteProgress(item.id, written)
                    listener.onProgress(item, written, item.size)
                    val i = interrupt()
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

    /** An upload id of 16 to 64 characters of [A-Za-z0-9_-] derived from the queue id. */
    private fun uploadIdFor(item: RomQueueItem): String {
        val s = (item.uploadId ?: ("slot-" + item.id)).map { if (it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-') it else '-' }.joinToString("")
        return (if (s.length < 16) s.padEnd(16, '0') else s).take(64)
    }

    private fun upload(item0: RomQueueItem): Step {
        var item = item0
        val t = try { RomTargets.parse(item.target) } catch (e: IllegalArgumentException) { return Step.Failed("bad target") }
        val sink = files.sinkFor(item.target)
        val handle = sink.openRead(t.name) ?: return Step.Failed("The file is not on this device any more")
        handle.use { src ->
            val total = src.size
            val id = uploadIdFor(item)
            if (item.uploadId != id) { queue.update(item.id) { it.copy(uploadId = id) }; item = queue.get(item.id) ?: item }
            val hash = item.hash ?: RomHash.contentHash(src)
            val path = ROOT + item.path
            if (total == 0L) {
                return when (val r = api.romPut(path, ByteArray(0), PutCondition.CreateOnly)) {
                    is DavOk -> Step.Done
                    is DavFailure -> uploadFailure(r, item)
                }
            }
            var held = when (val r = api.uploadOffset(path, id)) {
                is DavOk -> r.value.held
                is DavFailure -> {
                    if (r is DavFailure.Conflict && ensureParent(item.path)) 0L else return uploadFailure(r, item)
                }
            }
            if (held > total) return Step.Failed("The server holds more than this file")
            var recoveries = 0
            while (held < total) {
                val i = interrupt()
                if (i != null) return i
                val n = minOf(chunkBytes.toLong(), total - held).toInt()
                val bytes = src.readAt(held, n)
                val last = held + n >= total
                listener.onProgress(item, held, total)
                when (val r = api.uploadChunk(path, id, held, bytes, total, if (last) hash else null)) {
                    is DavOk -> {
                        if (r.value.finished) {
                            queue.update(item.id) { it.copy(offset = total) }
                            return Step.Done
                        }
                        if (r.value.held <= held || r.value.held >= total) return Step.Failed("Unexpected answer from the server")
                        held = r.value.held
                        queue.noteProgress(item.id, held)
                    }
                    is DavFailure.OffsetMismatch -> {
                        if (++recoveries > 3) return Step.Failed("The server keeps a different upload position")
                        when (val h = api.uploadOffset(path, id)) {
                            is DavOk -> held = h.value.held
                            is DavFailure -> return uploadFailure(h, item)
                        }
                        if (held > total) return Step.Failed("The server holds more than this file")
                    }
                    is DavFailure.Conflict -> {
                        if (recoveries++ == 0 && ensureParent(item.path)) continue
                        return uploadFailure(r, item)
                    }
                    is DavFailure -> return uploadFailure(r, item)
                }
            }
            return Step.Done
        }
    }

    private fun ensureParent(path: String): Boolean {
        if (!path.contains('/')) return false
        return api.mkdirs(ROOT + path.substringBeforeLast('/')) is DavOk
    }

    private fun uploadFailure(r: DavFailure, item: RomQueueItem): Step = when {
        r is DavFailure.Unauthorized -> Step.Auth(r.detail)
        r is DavFailure.PreconditionFailed -> Step.Replan("The server has this file now; checking again")
        r.transient -> Step.Transient(r)
        else -> Step.Failed(describe(r))
    }

    /** Short sentences for the Transfers page (40-app.md 6.4). Never contains credentials. */
    fun describe(f: DavFailure): String = when (f) {
        is DavFailure.Unauthorized -> "Sign-in failed. Check Settings > Library > Cloud Saves"
        is DavFailure.NoSpace -> "The server has no room: " + f.detail.ifEmpty { "507" }
        is DavFailure.TooLarge -> "The server refused the size" + (if (f.detail.isEmpty()) "" else ": " + f.detail)
        is DavFailure.HashMismatch -> "The server's copy did not match; nothing was kept"
        is DavFailure.Network -> "cannot reach the server"
        is DavFailure.Tls -> "secure connection failed"
        else -> f.javaClass.simpleName.lowercase() + (if (f.status > 0) " (" + f.status + ")" else "") + (if (f.detail.isEmpty()) "" else ": " + f.detail)
    }
}
