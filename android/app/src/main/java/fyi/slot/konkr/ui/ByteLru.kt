package fyi.slot.konkr.ui

/**
 * A least-recently-used cache limited by the bytes its values hold, not by
 * their count. A value over the whole budget is not kept. No Android, so it is
 * tested on the JVM. Safe from any thread.
 */
internal class ByteLru<K : Any, V : Any>(private val maxBytes: Int, private val sizeOf: (V) -> Int) {
    private val entries = LinkedHashMap<K, V>(16, .75f, true)

    /** Bytes held now. */
    var bytes = 0
        @Synchronized get
        private set

    @Synchronized
    fun get(key: K): V? = entries[key]

    @Synchronized
    fun put(key: K, value: V) {
        entries.remove(key)?.let { bytes -= sizeOf(it) }
        val size = sizeOf(value)
        if (size > maxBytes) return
        entries[key] = value
        bytes += size
        val oldest = entries.values.iterator()
        while (bytes > maxBytes && oldest.hasNext()) {
            bytes -= sizeOf(oldest.next())
            oldest.remove()
        }
    }
}
