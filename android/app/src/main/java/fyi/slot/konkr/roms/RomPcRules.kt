package fyi.slot.konkr.roms

import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.WebDavApi
import java.io.File

/**
 * Per-device ignore rules kept on the PC: `<ROM folder>\_devices\<device name>\.slotignore`, same syntax as the shared
 * `.slotignore`, applied after it (so `!` can bring a file back) and before the list typed on the device. Read with a
 * plain GET, which every server that has `/slot-roms` answers; `_devices/` is reserved, so the file is never content.
 *
 * [file]: the name found, or null when the PC has none. [problem]: why the file that is there is not in use.
 */
internal data class RomPcList(val device: String, val file: String?, val text: String, val problem: String? = null)

/** [list]: what is in effect now; [failure]: the read failed and [list] is the last good copy (null: there is none). */
internal class RomPcRefresh(val list: RomPcList?, val failure: DavFailure?) {
    /** False: it is not known whether the PC has rules for this device, so nothing may be planned yet. */
    val known: Boolean get() = list != null
}

/** Reads and keeps the last good copy of this device's list ([store], a small JSON file). */
internal class RomPcRules(private val store: File) {
    companion object {
        /** Tried in this order; the second is what Notepad makes of the first. */
        val NAMES = listOf(".slotignore", ".slotignore.txt")
        const val MAX_BYTES = 65536
        const val SOURCE = "PC device"
        const val NOT_TEXT = "it is not a text file"
        const val TOO_BIG = "it is over 64 KB"

        /** The folder under `_devices/`: the status file's folder name, minus what Windows and the server refuse at the end. */
        fun folderOf(deviceName: String): String =
            RomSyncPlan.sanitizeDevice(deviceName).trimEnd('.', ' ').ifEmpty { "device" }

        /** The path to create, as written on the PC, below the ROM folder. */
        fun shownPath(deviceName: String, file: String = NAMES[0]): String = "_devices\\${folderOf(deviceName)}\\$file"

        /** UTF-8 (with or without BOM) or UTF-16 with a BOM, as Notepad saves; null for anything that is not text. */
        fun decode(bytes: ByteArray): String? {
            val b0 = if (bytes.size > 1) bytes[0].toInt() and 0xff else -1
            val b1 = if (bytes.size > 1) bytes[1].toInt() and 0xff else -1
            val t = when {
                b0 == 0xff && b1 == 0xfe -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                b0 == 0xfe && b1 == 0xff -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
                else -> String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
            }
            return if (t.indexOf('\u0000') >= 0) null else t
        }
    }

    @Synchronized fun load(): RomPcList? = try {
        if (!store.isFile) null else {
            val o = RomJson.obj(RomJson.parse(store.readText(Charsets.UTF_8)), "pc rules")
            RomPcList(RomJson.str(o["device"], "device"), RomJson.strOrNull(o["file"]), RomJson.strOrNull(o["text"]).orEmpty(),
                RomJson.strOrNull(o["problem"]))
        }
    } catch (e: Exception) {
        null
    }

    private fun save(l: RomPcList): RomPcList {
        try {
            val o = LinkedHashMap<String, Any?>()
            o["device"] = l.device
            o["file"] = l.file
            o["text"] = l.text
            o["problem"] = l.problem
            RomAtomicFile.write(store, RomJson.write(o) + "\n")
        } catch (e: Exception) {
            // not stored: the next read asks the server again
        }
        return l
    }

    /**
     * Reads the list of [deviceName]. Found: it replaces the copy. 404 for every name: the PC has none, the copy
     * becomes empty. Any other failure keeps the copy. A file that is not usable (not text, too big) keeps the rules
     * of the copy and records why.
     */
    @Synchronized fun refresh(api: WebDavApi, deviceName: String): RomPcRefresh {
        val dev = folderOf(deviceName)
        for (name in NAMES) {
            val r = api.get("slot-roms/_devices/$dev/$name", MAX_BYTES)
            if (r is DavOk) {
                val text = decode(r.value.bytes)
                return RomPcRefresh(save(if (text != null) RomPcList(dev, name, text) else unusable(dev, name, NOT_TEXT)), null)
            }
            if (r is DavFailure.TooLarge) return RomPcRefresh(save(unusable(dev, name, TOO_BIG)), null)
            if (r !is DavFailure.NotFound) return RomPcRefresh(load(), r as DavFailure)
        }
        return RomPcRefresh(save(RomPcList(dev, null, "")), null)
    }

    private fun unusable(dev: String, name: String, why: String) = RomPcList(dev, name, load()?.text.orEmpty(), why)
}
