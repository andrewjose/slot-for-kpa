package fyi.slot.konkr.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ByteLruTest {
    private fun cache() = ByteLru<String, ByteArray>(100) { it.size }

    @Test
    fun theOldestGoOnceTheBytesAreOver() {
        val c = cache()
        c.put("a", ByteArray(40))
        c.put("b", ByteArray(40))
        c.get("a")
        c.put("c", ByteArray(40))
        assertNull("least recently used", c.get("b"))
        assertEquals(40, c.get("a")!!.size)
        assertEquals(80, c.bytes)
        c.put("d", ByteArray(100))
        assertNull(c.get("a"))
        assertNull(c.get("c"))
        assertEquals(100, c.bytes)
    }

    @Test
    fun replacingAndOverBudgetValuesKeepTheCountRight() {
        val c = cache()
        c.put("a", ByteArray(60))
        c.put("a", ByteArray(10))
        assertEquals(10, c.bytes)
        c.put("big", ByteArray(101))
        assertNull(c.get("big"))
        assertEquals(10, c.bytes)
        repeat(1000) { c.put("k$it", ByteArray(1)) }
        assertEquals("not limited by count", 100, c.bytes)
    }

    @Test
    fun aFacesKeyIsItsTextKindAndScale() {
        val key = MenuNativeFormat.FaceKey("Back", MenuNativeFormat.TEXT, 1.5f)
        assertEquals(key, MenuNativeFormat.FaceKey("Back", MenuNativeFormat.TEXT, 1.5f))
        assertNotEquals(key, key.copy(kind = MenuNativeFormat.DIM))
        assertNotEquals(key, key.copy(scale = 2f))
        assertEquals(8 * 1024 * 1024, MenuNativeFormat.CACHE_BYTES)
    }
}
