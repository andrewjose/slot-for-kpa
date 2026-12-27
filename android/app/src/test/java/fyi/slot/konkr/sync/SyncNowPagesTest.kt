package fyi.slot.konkr.sync

import fyi.slot.konkr.ui.PageKey
import fyi.slot.konkr.ui.PageNav
import fyi.slot.konkr.ui.SlotPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncNowPagesTest {
    private val done = ArrayList<String>()
    private var view = SyncNowPages.View("Saves up to date. ROMs up to date.", running = false, didntSync = 0)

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

    private val page = SyncNowPages.page({ view }, object : SyncNowPages.Actions {
        override fun sync() { done.add("sync") }
        override fun cancel() { done.add("cancel") }
        override fun problems() { done.add("problems") }
        override fun details(nav: PageNav) { done.add("details") }
    })

    @Test fun whenItIsOver() {
        val c = page.content()
        assertEquals("SYNC NOW", c.title)
        assertEquals(view.line, c.note)
        assertEquals(listOf("SYNC AGAIN", "DETAILS", "CLOSE"), c.rows.map { it.label })
        assertEquals("sync", c.start)
        assertTrue(c.extras.isEmpty())
        assertTrue(c.faults().toString(), c.faults().isEmpty())
        c.rows.first().press(nav)
        assertEquals(listOf("sync"), done)
    }

    @Test fun whileItRuns() {
        view = SyncNowPages.View("Starting...", running = true, didntSync = 2)
        val c = page.content()
        assertEquals(listOf("SYNC AGAIN", "DIDN'T SYNC", "DETAILS", "CLOSE"), c.rows.map { it.label })
        assertEquals("sync", c.start)
        val again = c.rows.first { it.key == "sync" }
        assertEquals("Running", again.value)
        again.press(nav)
        assertTrue(done.isEmpty())
        assertEquals(PageKey.X, c.extras.single().key)
        c.extras.single().press(nav)
        assertEquals(listOf("cancel"), done)
        assertTrue(c.faults().toString(), c.faults().isEmpty())
    }

    @Test fun detailsIsThereWhileItRunsAndAfter() {
        page.content().rows.first { it.label == "DETAILS" }.press(nav)
        view = view.copy(running = true)
        page.content().rows.first { it.label == "DETAILS" }.press(nav)
        assertEquals(listOf("details", "details"), done)
    }

    @Test fun didntSyncClosesThePageAndOpensTheList() {
        view = view.copy(didntSync = 1)
        val row = page.content().rows.first { it.label == "DIDN'T SYNC" }
        assertEquals("1", row.value)
        row.press(nav)
        assertEquals(listOf("close", "problems"), done)
    }
}
