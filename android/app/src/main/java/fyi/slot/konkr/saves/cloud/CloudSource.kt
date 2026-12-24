package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.Candidate
import fyi.slot.konkr.saves.SaveKey
import fyi.slot.konkr.saves.SaveKinds
import fyi.slot.konkr.saves.SaveSource
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/*
 * The cloud as a save source (task G, WG2), last in the precedence list local -> mirror ->
 * backup -> cloud. The launch path asks it about ONE game with a 2 s budget
 * ([DavTimeouts.LAUNCH_CHECK]); [fetch] downloads with the normal limits.
 */

/** What a quick look at one remote save file found. */
internal sealed class RemoteCheck {
    /** The file exists ([entry] is never a collection). */
    data class Found(val entry: DavEntry) : RemoteCheck()

    /** No such file on the server (or the key is not one that is synced). */
    object Absent : RemoteCheck()

    /** The server could not be asked (network, timeout, login, server error). */
    data class Unreachable(val failure: DavFailure) : RemoteCheck()
}

/**
 * [SaveSource] "cloud" over [dav]. [enabled] is the Sync ON/OFF setting: when off, [latest]
 * answers null without any network request.
 *
 * [latest] is a single request through `dav.withTimeouts(LAUNCH_CHECK)`, so a launch never waits more than about 2 s
 * for it: a PROPFIND depth 0 (WebDavApi.stat) on `slot-saves/<Core>/<stem>.srm`, or for a core with extra save files
 * (which may write no .srm at all) a listing of the core's folder ([checkSave]).
 * Empty files and files over [SaveKinds.MAX_SAVE] are not offered. The candidate's sha256 is
 * known only when the server's ETag carries it (`"sha256-<hex>"`); otherwise it is "" and
 * SaveRestore skips its "changed since listed" check.
 */
internal class CloudSource(
    private val dav: WebDavApi,
    /** 3.0.20 (G): the launch check's limits (OPTIONS > LAUNCH CHECK BUDGET, [LaunchBudget.timeouts]). */
    launchTimeouts: DavTimeouts = DavTimeouts.LAUNCH_CHECK,
    private val enabled: () -> Boolean = { true },
) : SaveSource {
    private val launchDav: WebDavApi = dav.withTimeouts(launchTimeouts)

    override val name: String = NAME

    /** Stat of the remote file for [key] (exact extension) within the launch budget. */
    fun check(key: SaveKey): RemoteCheck {
        if (!CloudLayout.syncable(key)) return RemoteCheck.Absent
        return when (val r = launchDav.stat(CloudLayout.file(key))) {
            is DavOk -> if (r.value.isDir) RemoteCheck.Absent else RemoteCheck.Found(r.value)
            is DavFailure.NotFound -> RemoteCheck.Absent
            is DavFailure -> RemoteCheck.Unreachable(r)
        }
    }

    /** The main save file of the game of [key] on the server ([SaveKinds.mainExts]) and what the look at it found. */
    fun checkSave(key: SaveKey): Pair<SaveKey, RemoteCheck> {
        val primary = key.withExt(SaveKinds.PRIMARY_EXT)
        val exts = SaveKinds.mainExts(key.core)
        if (exts.size == 1 || !CloudLayout.syncable(primary)) return primary to check(primary)
        return when (val r = launchDav.propfind(CloudLayout.coreDir(key.core), 1)) {
            is DavOk -> {
                val files = r.value.filter { !it.isDir && it.size != 0L }.associateBy { it.name }
                exts.firstNotNullOfOrNull { ext -> files[key.withExt(ext).fileName]?.let { key.withExt(ext) to RemoteCheck.Found(it) } }
                    ?: (primary to RemoteCheck.Absent)
            }
            is DavFailure.NotFound -> primary to RemoteCheck.Absent
            is DavFailure -> primary to RemoteCheck.Unreachable(r)
        }
    }

    override fun latest(key: SaveKey): Candidate? {
        if (!enabled()) return null
        val (main, look) = checkSave(key)
        val entry = (look as? RemoteCheck.Found)?.entry ?: return null
        if (entry.size == 0L || entry.size > SaveKinds.MAX_SAVE) return null
        return candidateOf(main, entry)
    }

    override fun fetch(candidate: Candidate): Map<String, ByteArray> {
        if (candidate.source != NAME || !CloudLayout.syncable(candidate.key)) return emptyMap()
        val out = LinkedHashMap<String, ByteArray>()
        for (ext in SaveKinds.extsFor(candidate.key.core)) {
            val r = dav.get(CloudLayout.file(candidate.key.withExt(ext)), SaveKinds.MAX_SAVE)
            if (r is DavFailure && r !is DavFailure.NotFound && r !is DavFailure.TooLarge) throw IOException("the .$ext could not be downloaded")
            if (r is DavOk) {
                val bytes = r.value.bytes
                if (bytes.isNotEmpty() && bytes.size <= SaveKinds.MAX_SAVE) out[ext] = bytes
            }
        }
        return out
    }

    companion object {
        const val NAME = "cloud"

        private val LABEL_TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC)

        /** A candidate for the remote primary file [primary] described by [entry]. */
        fun candidateOf(primary: SaveKey, entry: DavEntry): Candidate = Candidate(
            source = NAME,
            key = primary,
            sha256 = CloudLayout.shaFromEtag(entry.etag) ?: "",
            mtime = entry.mtime,
            size = entry.size,
            ref = entry.etag ?: "",
            label = if (entry.mtime > 0) {
                "cloud save of ${LABEL_TIME.format(Instant.ofEpochMilli(entry.mtime))} UTC"
            } else {
                "cloud save"
            },
        )
    }
}
