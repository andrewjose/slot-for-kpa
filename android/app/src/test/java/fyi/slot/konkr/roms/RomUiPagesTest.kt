package fyi.slot.konkr.roms

import fyi.slot.konkr.ui.PageCursor
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RomUiPagesTest {
    private val done = ArrayList<String>()

    private val nav = object : PageNav {
        override fun open(page: SlotPage) {}
        override fun replace(page: SlotPage) {}
        override fun back() {}
        override fun close() { done.add("close") }
        override fun update() {}
        override var busy = false
        override fun prompt(title: String, initial: String, secret: Boolean, hint: String, onDone: (String) -> Unit) {}
        override fun isCurrent(page: SlotPage) = true
    }

    private fun pressAll(page: SlotPage) = page.content().rows.forEach { it.press(nav) }

    @Test fun notConfigured() {
        val page = RomPages.notConfigured { done.add("cloud") }
        val content = page.content()
        assertEquals("ROM SYNC", content.title)
        assertEquals("Set up Cloud Saves and turn it on first; ROM Sync uses the same server.", content.note)
        assertEquals(listOf("OPEN CLOUD SAVES", "CLOSE"), content.rows.map { it.label })
        assertTrue(content.faults().isEmpty())
        pressAll(page)
        assertEquals(listOf("close", "cloud", "close"), done)
    }

    @Test fun firstPush() {
        val page = RomPages.firstPush("psx", 3, "1.2 GB") { done.add(it.name) }
        val content = page.content()
        assertEquals("UPLOAD NEW ROMS?", content.title)
        assertEquals("PSX: 3 file(s) on this device are not on the server (1.2 GB). " +
            "Upload them so your other devices can get them?", content.body)
        assertEquals(listOf("NOT NOW", "UPLOAD THEM", "KEEP THEM ON THIS DEVICE ONLY"), content.rows.map { it.label })
        assertEquals(0, PageCursor.first(content).selected)
        assertTrue(content.question)
        pressAll(page)
        assertEquals(listOf("close", "NOT_NOW", "close", "UPLOAD", "close", "KEEP_LOCAL"), done)
    }

    @Test fun request() {
        val page = RomPages.request("Get 2 games", { done.add("do") }, { done.add("dismiss") })
        val content = page.content()
        assertEquals("REQUEST FROM ANOTHER MACHINE", content.title)
        assertEquals("Get 2 games", content.body)
        assertEquals(listOf("DO IT", "DISMISS"), content.rows.map { it.label })
        assertTrue(content.question)
        pressAll(page)
        assertEquals(listOf("close", "do", "close", "dismiss"), done)
    }
}
