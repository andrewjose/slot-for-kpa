package fyi.slot.konkr.sync

import fyi.slot.konkr.roms.RomLive
import fyi.slot.konkr.roms.RomQState
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.roms.RomRunState
import fyi.slot.konkr.roms.RomWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncDetailsTest {
    private fun item(path: String, state: RomQState, op: String = "get", error: String? = null) =
        RomQueueItem(id = path, op = op, path = path, unit = null, size = 1L, etag = null, hash = null, target = "t",
            state = state, error = error)

    @Test fun nothingAtAll() {
        assertEquals("NOW\nNothing running\n\nQUEUED\nNothing queued\n\nRECENT\nNothing logged yet",
            SyncDetailsText.body(SyncDetails()))
    }

    @Test fun whatMovesIsNowAndNotQueued() {
        val d = SyncDetails(
            cloudWork = "Sending Zelda (save)",
            live = RomLive(RomRunState.RUNNING, path = "psx/Game.chd", op = "get", done = 54, total = 100, index = 3, count = 12),
            queue = listOf(item("psx/Game.chd", RomQState.RUNNING), item("gba/A.gba", RomQState.QUEUED, "push")),
        )
        assertEquals(listOf("Sending Zelda (save)", "Downloading Game.chd \u00b7 54% (3 of 12)"), SyncDetailsText.now(d))
        assertEquals(listOf("Upload \u00b7 A.gba \u00b7 waiting"), SyncDetailsText.queued(d))
    }

    @Test fun whyNothingMoves() {
        val queue = listOf(item("gba/A.gba", RomQState.QUEUED))
        fun now(wait: RomWait) = SyncDetailsText.now(SyncDetails(queue = queue, wait = wait)).single()
        assertEquals("ROM transfers: paused", now(RomWait.PAUSED))
        assertEquals("ROM transfers: waiting for Wi-Fi", now(RomWait.WIFI))
        assertEquals("ROM transfers: waiting for the charger", now(RomWait.CHARGING))
        assertEquals("ROM transfers: waiting until you eject", now(RomWait.PLAYING))
        // nothing queued: a switch holds nothing back
        assertEquals(listOf("Nothing running"), SyncDetailsText.now(SyncDetails(wait = RomWait.WIFI)))
        assertEquals(listOf("Saves: waiting until you eject"),
            SyncDetailsText.now(SyncDetails(playing = true, uploads = listOf(PendingUpload("Zelda", SyncItem.SAVE)))))
    }

    @Test fun queuedSavesFirstFailedLastAndCapped() {
        val d = SyncDetails(
            uploads = listOf(PendingUpload("Zelda", SyncItem.STATE)),
            queue = listOf(item("gba/Bad.gba", RomQState.FAILED, error = "Network problem"), item("gba/Old.gba", RomQState.DONE)) +
                (1..24).map { item("gba/$it.gba", RomQState.QUEUED) },
        )
        val q = SyncDetailsText.queued(d)
        assertEquals(26, q.size)
        assertEquals("Upload \u00b7 Zelda (save state) \u00b7 not sent yet", q.first())
        assertEquals("Download \u00b7 Bad.gba \u00b7 failed: Network problem", q.last())
        val body = SyncDetailsText.body(d)
        assertTrue(body.contains("QUEUED (26)"))
        assertTrue(body.contains("and 6 more"))
    }

    @Test fun noServerUserPasswordOrAddress() {
        val d = SyncDetails(
            log = listOf(LogLine(0, "cannot reach https://pc.example:8080/dav/andy\nfrom 192.168.1.5 as Andy with hunter2 at PC.Example")),
            queue = listOf(item("gba/A.gba", RomQState.FAILED, error = "Refused by pc.example")),
            secrets = listOf("hunter2", "pc.example", "andy"),
        )
        val body = SyncDetailsText.body(d) { "12:00:00" }.lowercase()
        for (bad in listOf("https", "pc.example", "andy", "hunter2", "192.168")) assertFalse(bad, body.contains(bad))
        assertTrue(body.contains("12:00:00 cannot reach *** from *** as *** with *** at ***"))
    }

    @Test fun longLinesAreCut() {
        val line = SyncDetailsText.recent(SyncDetails(log = listOf(LogLine(0, "x".repeat(300))))) { "t" }.single()
        assertEquals("t ".length + SyncDetailsText.MAX_LINE, line.length)
    }

    @Test fun theRingKeepsTheNewestSyncLines() {
        val ring = LogRing()
        ring.add("SlotSaves", 0, "not sync")
        for (i in 1..20) ring.add("SlotCloud", i.toLong(), "line $i")
        ring.add("RomQueueRunner", 21, "downloaded A.gba")
        val lines = ring.newestFirst()
        assertEquals(LogRing.MAX, lines.size)
        assertEquals("downloaded A.gba", lines.first().text)
        assertEquals("line 7", lines.last().text)
    }

    @Test fun thePageHasNoRowsSoUpAndDownScroll() {
        val c = SyncDetailsPage.page { SyncDetails() }.content()
        assertEquals("SYNC DETAILS", c.title)
        assertTrue(c.rows.isEmpty())
        assertTrue(c.flowing)
        assertTrue(c.faults().toString(), c.faults().isEmpty())
    }

    @Test fun aShortServerOrUserNameIsHiddenToo() {
        fun shown(url: String, user: String, text: String) = SyncDetailsText.recent(SyncDetails(
            log = listOf(LogLine(0L, text)), names = SyncDetailsText.names(url, user))) { "" }.single()
        val nas = shown("http://nas:5005/dav", "ed", "ed: failed to connect to nas/192.0.2.7 (port 5005), needed nasal")
        assertFalse(nas, Regex("\\b(nas|ed)\\b").containsMatchIn(nas))
        assertFalse(nas, nas.contains("192.0.2.7"))
        assertTrue(nas, nas.contains("nasal"))
        // java.net.URI has no host for this one
        assertFalse(shown("http://my_box:5005/", "", "Unable to resolve host \"my_box\"").contains("my_box"))
        // the computer's own name, without its domain
        assertFalse(shown("https://mypc.example/dav", "", "mypc is asleep").contains("mypc"))
    }
}
