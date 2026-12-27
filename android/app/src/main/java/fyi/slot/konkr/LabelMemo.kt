package fyi.slot.konkr

/** Kept per file (URI, size, date) for this run of the app; a changed size or date drops it. */
internal class LabelMemo<V : Any> {
    private class Kept<V>(val size: Long, val modified: Long, val value: V)

    private val kept = java.util.concurrent.ConcurrentHashMap<String, Kept<V>>()

    fun get(uri: String, size: Long, modified: Long): V? {
        val old = kept[uri] ?: return null
        if (old.size == size && old.modified == modified) return old.value
        kept.remove(uri)
        return null
    }

    fun put(uri: String, size: Long, modified: Long, value: V) {
        kept[uri] = Kept(size, modified, value)
    }

    fun forget(uri: String) { kept.remove(uri) }

    fun clear() = kept.clear()
}
