package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.SaveKey
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/*
 * 3.0.20 CLOUD COPIES (stage 3, droppable on its own): what the server holds for one game, read
 * only. The current save, the older copies in `_versions/`, the eject state and the manual states.
 * Pure parsing here; the engines ([CloudSync.listCopies], [CloudStates.listStateCopies]) only use
 * stat / PROPFIND / GET, never a write.
 */

/** One save copy on the server. [device] from the `_versions` file name, null for the current file. */
internal data class SaveCopy(
    val path: String,
    val current: Boolean,
    val size: Long,
    /** Saved time: the `_versions` stamp (UTC) when the name has one, else the server's mtime. */
    val savedMs: Long,
    val device: String?,
    val etag: String?,
)

/** One save state on the server. [manual] false = the eject state. [meta] null = no usable sidecar. */
internal data class StateCopy(
    val path: String,
    val manual: Boolean,
    val size: Long,
    val meta: StateMeta?,
    val picturePath: String?,
)

internal object CloudCopies {
    private val VERSION = Regex("^(\\d{8}-\\d{6})-(.+)\\.([A-Za-z0-9]+)$")
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** Parses a `_versions/<Core>/<stem>/` name "<yyyyMMdd-HHmmss>-<device>.<ext>" (stamp ms, device), or null. */
    fun parseVersionName(name: String, ext: String): Pair<Long, String>? {
        val m = VERSION.matchEntire(name) ?: return null
        if (!m.groupValues[3].equals(ext, ignoreCase = true)) return null
        val ms = try {
            LocalDateTime.parse(m.groupValues[1], STAMP).toInstant(ZoneOffset.UTC).toEpochMilli()
        } catch (e: Exception) {
            return null
        }
        return ms to m.groupValues[2]
    }

    /** The `_versions` listing of [key] as copies, newest first (other extensions, folders and odd names left out). */
    fun versions(key: SaveKey, entries: List<DavEntry>): List<SaveCopy> {
        val dir = CloudLayout.versionsDir(key)
        return entries.filter { !it.isDir && it.path != dir && it.size != 0L }.mapNotNull { e ->
            parseVersionName(e.name, key.ext)?.let { (ms, device) -> SaveCopy(e.path, false, e.size, ms, device, e.etag) }
        }.sortedByDescending { it.savedMs }
    }

    /**
     * The game's states in a `_states/<Core>/` listing: the eject state "<stem>.state.auto" and the manual
     * "<stem>.m-<sha24>.state" objects (kept `.a-` copies, sidecars and pictures are not states).
     */
    fun states(stem: String, core: String, entries: List<DavEntry>): List<Pair<DavEntry, Boolean>> {
        val names = entries.filter { !it.isDir && it.size != 0L }
        val eject = names.filter { it.name == StateLayout.fileName(stem) }.map { it to false }
        val manual = names.filter { ManualLayout.shaPrefixOf(stem, it.name) != null }.map { it to true }
        return eject + manual
    }
}
