package fyi.slot.konkr

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 3.0.13: a Neo Geo game's cart label from slot. for Android's own art set
 * (art.slot-android.app, NEOGEO.json), asked before LaunchBox and libretro.
 * Ported from upstream slot. 3.2.x (HomeCartLabels.neoGeoKey / pick): the set
 * knows a Neo Geo game by its MAME / FinalBurn Neo set name in lower case
 * ("mslug"), or by its parent's, never by a checksum, and holds the label
 * scans (type "support-texture", per region) that fit the AES cart's
 * landscape label well. The pure parts are testable on the JVM.
 */
internal object NeoGeoArt {
    private const val TAG = "NeoGeoArt"

    /** DiscLabels' state key: set once the 3.0.12 Neo Geo labels were dropped. */
    const val RESET_KEY = "_neogeo_art_v1"

    /** 3.0.13: the Neo Geo cart is slot.'s own (upstream's shape) and its label
     *  comes from slot.'s art set first. A Neo Geo label 3.0.12 saved by itself
     *  (a cart scan cut for the old well, with a `.kind` sidecar, or a box art
     *  with a cached cover in `covers`) is deleted with its sidecars and
     *  cached cover and the game's recorded miss is forgotten, so it is
     *  fetched again once; a label Cart Studio saved (neither sidecar nor
     *  cached cover) stays. True when the state changed (to be written). */
    internal fun dropOldLabels(filesDir: File, covers: File, state: JSONObject, uris: List<String>): Boolean {
        if (state.optBoolean(RESET_KEY)) return false
        for (uri in uris) {
            state.remove(uri)
            val label = CartLabelPaths.file(filesDir, uri)
            val cover = File(covers, label.name)
            if (!label.isFile || !(CartArt.kindOf(label) != null || cover.isFile)) continue
            label.delete()
            CartArt.markKind(label, null)
            CartLabelPaths.markBorrowed(label, false)
            cover.delete()
        }
        state.put(RESET_KEY, true)
        return true
    }

    /**
     * The key the art set knows a game by: the file's own set ("mslug.neo",
     * "Title (set).neo", "mslug.zip"), else its parent's in the dat, else the
     * longest known name it begins with (`resolve`: SlotArtSet.neoGeoSet),
     * else a clone of it the set has ("savagereb" for "savagere"). A file
     * whose name names no set at all (a renamed .neo) is looked up by the
     * title the library read from its header. Falls back to the set name.
     */
    internal fun keyIn(
        sets: Map<String, NeoGeoSets.Entry>, filename: String, title: String,
        has: (String) -> Boolean, resolve: (String) -> String?,
    ): String {
        var set = NeoGeoSets.setIn(sets, filename)
        if (set !in sets && title.isNotBlank()) {
            NeoGeoSets.byTitle(sets, NeoGeoSets.shelfTitle(title))?.let { set = it }
        }
        if (has(set)) return set
        sets[set]?.parent?.takeIf { it.isNotBlank() && it != set }?.let { parent ->
            resolve(parent)?.let { return it }
        }
        resolve(set)?.let { return it }
        for (clone in sets.filter { it.value.parent == set }.keys.sorted()) if (has(clone)) return clone
        return set
    }

    /** The longest known name a clone's name begins with (FinalBurn Neo names
     *  a clone as its parent and a letter or two: "mslugh" is "mslug"'s). */
    internal fun parentSet(name: String, known: (String) -> Boolean): String? {
        for (end in name.length - 1 downTo maxOf(3, name.length - 3)) {
            val parent = name.substring(0, end)
            if (known(parent)) return parent
        }
        return null
    }

    /** The scan regions that fit a file, best first: Japan-only files take
     *  the Japanese label, everything else the western ones (upstream's
     *  order for the home systems), any region last. */
    internal fun regionsFor(filename: String): List<String> {
        // Same name-tag -> translation rule as HomeCartLabels. Neo Geo has no
        // header region here, so an untagged non-translation keeps the old west-first order.
        val regions = HomeCartLabels.nameRegions(filename)
        val japanOnly = regions?.let { it.first && !it.second && !it.third }
            ?: ArtGuess.translated(filename)
        val usa = regions?.second == true
        val europe = listOf("eu", "fr", "de", "uk", "sp", "it", "nl", "se", "au")
        val order = if (japanOnly) listOf("jp") + europe + listOf("us", "wor", "asi", "kr", "ss")
        else if (usa) listOf("us", "wor") + europe + listOf("ss", "jp", "asi", "kr")
        else europe + listOf("us", "wor", "ss", "jp", "asi", "kr")
        return order
    }

    /** The label scan to use among a set's entries: a "support-texture" of the
     *  best region, else any support-texture (a bare cart is worse than
     *  another region's label). Front renders ("support-2D") are not used:
     *  slot. knows no label window in them for the Neo Geo. */
    internal fun <T> pick(entries: List<T>, filename: String, type: (T) -> String, region: (T) -> String): T? {
        val scans = entries.filter { type(it) == "support-texture" }
        for (r in regionsFor(filename)) scans.firstOrNull { region(it) == r }?.let { return it }
        return scans.firstOrNull()
    }

    /** The label for a Neo Geo file as PNG, or null (the set does not hold
     *  it, or cannot be reached right now: the caller asks LaunchBox next). */
    fun fetch(context: Context, filename: String, title: String): ByteArray? {
        val key = keyIn(NeoGeoSets.table(context), filename, title,
            has = { SlotArtSet.entries(context, Systems.NEOGEO, it) != null },
            resolve = { SlotArtSet.neoGeoSet(context, it) })
        val entries = SlotArtSet.entries(context, Systems.NEOGEO, key) ?: return null
        val scan = pick(entries, filename, { it.type }, { it.region }) ?: return null
        SlotLog.i(TAG, "OWN_SET $key ${filename.take(60)} -> ${scan.region}")
        return SlotArtSet.file(context, scan)?.let(SlotArtSet::toPng)
    }
}
