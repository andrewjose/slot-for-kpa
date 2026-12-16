package fyi.slot.konkr

/**
 * Carts whose label file was just written, waiting to be shown on the shelf.
 * The label worker adds, MainActivity's 100 ms pulse drains. Each cart is
 * queued once however many times it is saved (a rescrape over an auto label),
 * and the pulse takes [PER_PULSE] at a time: the native side only marks the
 * cart's face stale (the redraw is on the render workers), so a burst of
 * labels reaches the carousel in a second or two instead of one label per
 * 100 ms pulse and only after 3.2 s without scrolling (3.0.20 and before).
 */
internal class LabelPublishQueue {
    companion object { const val PER_PULSE = 8 }

    private val waiting = LinkedHashSet<String>()

    @Synchronized fun add(uri: String) { waiting.add(uri) }

    /** Up to [max] carts, oldest first; they leave the queue. */
    @Synchronized fun drain(max: Int = PER_PULSE): List<String> {
        val out = ArrayList<String>(minOf(max, waiting.size))
        val it = waiting.iterator()
        while (it.hasNext() && out.size < max) {
            out.add(it.next())
            it.remove()
        }
        return out
    }

    @Synchronized fun size(): Int = waiting.size
}
