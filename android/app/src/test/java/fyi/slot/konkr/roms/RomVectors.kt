package fyi.slot.konkr.roms

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Loads the JSON files in docs/rom-sync-spec/vectors, in place by walking up from the working directory. */
internal object RomVectors {
    private fun root(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "docs/rom-sync-spec/vectors").isDirectory) return dir
            dir = dir.parentFile
        }
        throw IllegalStateException("docs/rom-sync-spec/vectors not found above ${System.getProperty("user.dir")}")
    }

    fun load(name: String): JSONObject =
        JSONObject(File(root(), "docs/rom-sync-spec/vectors/$name").readText(Charsets.UTF_8))

    fun strings(a: JSONArray): List<String> = (0 until a.length()).map { a.getString(it) }
}

/** A virtual file whose byte j is j % 251 (the hash vectors' generator); counts reads. */
internal class PatternSource(override val size: Long) : RomSource {
    var reads = 0
    var bytesRead = 0L
    val offsets = ArrayList<Long>()

    override fun readAt(offset: Long, length: Int): ByteArray {
        require(offset >= 0 && offset + length <= size) { "read past end" }
        reads++
        bytesRead += length
        offsets.add(offset)
        return ByteArray(length) { ((offset + it) % 251).toByte() }
    }
}
