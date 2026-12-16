package fyi.slot.konkr

import org.junit.Assert.assertEquals
import org.junit.Test

class LabelPublishQueueTest {
    @Test fun aCartSavedTwiceIsPublishedOnce() {
        val q = LabelPublishQueue()
        q.add("a"); q.add("b"); q.add("a")
        assertEquals(2, q.size())
        assertEquals(listOf("a", "b"), q.drain())
        assertEquals(0, q.size())
    }

    @Test fun aPulseTakesAtMostEightOldestFirst() {
        val q = LabelPublishQueue()
        (1..20).forEach { q.add("u$it") }
        assertEquals((1..LabelPublishQueue.PER_PULSE).map { "u$it" }, q.drain())
        assertEquals(12, q.size())
        assertEquals(listOf("u9", "u10"), q.drain(2))
    }

    @Test fun anEmptyQueueDrainsNothing() {
        assertEquals(emptyList<String>(), LabelPublishQueue().drain())
    }
}
