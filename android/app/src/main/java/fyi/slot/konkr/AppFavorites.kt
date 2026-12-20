package fyi.slot.konkr

import android.content.Context

/**
 * Starred apps in the Apps drawer (Y, the same button that stars a game on the
 * shelf). A starred app sorts above the rest; both groups stay alphabetical.
 *
 * Apps are keyed by their launcher component ("pkg/pkg.Activity"), the same key
 * the drawer uses to drop duplicates, so one app with two launcher icons stars
 * only the one that was chosen. The set lives in private preferences on this
 * device: it is not synced, exported or backed up.
 */
object AppFavorites {
    private const val PREFS = "slot-app-favorites"
    private const val KEY = "components"

    /** Starred first, then the rest; each group case-insensitive A-Z, stable. */
    fun <T> order(items: List<T>, favorites: Set<String>, key: (T) -> String, label: (T) -> String): List<T> =
        items.sortedWith(Comparator { a, b ->
            val starA = key(a) in favorites
            val starB = key(b) in favorites
            if (starA != starB) { if (starA) -1 else 1 }
            else String.CASE_INSENSITIVE_ORDER.compare(label(a), label(b))
        })

    /** The set with [key] added, or removed if it was there. */
    fun toggled(favorites: Set<String>, key: String): Set<String> =
        if (key in favorites) favorites - key else favorites + key

    fun load(context: Context): Set<String> =
        try {
            // getStringSet's result must not be modified: copy it.
            HashSet(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY, emptySet()) ?: emptySet())
        } catch (_: RuntimeException) {
            emptySet()
        }

    fun save(context: Context, favorites: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY, HashSet(favorites)).apply()
    }
}
