package fyi.slot.konkr

import android.content.Context
import fyi.slot.konkr.SlotLog as Log
import java.io.File

/**
 * The same three official Libretro No-Intro DATs that original Cart Studio
 * requests, from the one cache ArtCatalogs keeps (fixed HTTPS GitHub paths).
 */
internal object OfficialDatSource {
    private const val TAG = "SlotAutoLabels"
    private const val MAX_BYTES = 5 * 1024 * 1024
    private val platforms = setOf("GB", "GBC", "GBA")

    fun load(context: Context, platform: String, shouldContinue: () -> Boolean):
        OfficialArtMatcher.Catalog? {
        if (platform !in platforms) return null
        val cacheDir = File(context.cacheDir, "slot-studio-dat")
        val cache = File(cacheDir, "$platform.dat")

        fun cached(): String? = if (cache.isFile && cache.length() in 1..MAX_BYTES.toLong())
            runCatching { cache.readText(Charsets.UTF_8) }
                .getOrNull()?.takeIf { it.startsWith("clrmamepro (") }
        else null

        val mark = LabelNet.peek()
        // ArtCatalogs downloads it (once, for every pass); the file in slot-studio-dat is only
        // a copy an earlier build left, read when there is nothing newer.
        val dat = ArtCatalogs.datBytes(context, platform, shouldContinue)
            ?.takeIf { it.size <= MAX_BYTES }?.let { String(it, Charsets.UTF_8) }
            ?.takeIf { it.startsWith("clrmamepro (") && it.contains("\ngame (") }
        val text = dat ?: cached()?.also { LabelNet.restore(mark) } ?: return null
        return runCatching { OfficialArtMatcher.Catalog.parse(text, platform) }
            .onFailure { Log.w(TAG, "Invalid No-Intro database $platform", it) }
            .getOrNull()
    }
}
