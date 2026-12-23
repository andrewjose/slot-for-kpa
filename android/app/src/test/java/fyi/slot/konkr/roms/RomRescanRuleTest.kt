package fyi.slot.konkr.roms

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RomRescanRuleTest {
    private var now = 0L
    private val rule = RomRescanRule({ now })

    private fun item(id: String, unit: String? = null, state: RomQState = RomQState.DONE, op: String = "get") =
        RomQueueItem(id = id, op = op, path = "gba/$id.gba", unit = unit, size = 1, etag = null, hash = null,
            target = "/t/$id", state = state)

    private fun finish(n: Int, from: Int = 0) = repeat(n) { rule.itemDone(item("g${from + it}"), emptyList()) }

    @Test fun afterTenGamesAndNotBefore() {
        finish(9)
        assertFalse(rule.due(false))
        finish(1, 9)
        assertTrue(rule.due(false))
        assertFalse("counted once", rule.due(false))
    }

    @Test fun afterTenMinutesWithAtLeastOneGame() {
        now = 20 * 60_000L
        assertFalse("nothing finished", rule.due(false))
        finish(1)
        assertTrue(rule.due(false))
        finish(1, 1)
        now += 10 * 60_000L - 1
        assertFalse(rule.due(false))
        now += 1
        assertTrue(rule.due(false))
    }

    @Test fun neverWhileAGameIsLoadedAndTheCountIsKept() {
        finish(10)
        assertFalse(rule.due(true))
        assertTrue(rule.due(false))
    }

    @Test fun aDiscSetIsOneGameAndCountsWhenItsLastFileEnds() {
        val second = item("d2", "set", RomQState.QUEUED)
        finish(9)
        rule.itemDone(item("d1", "set"), listOf(item("d1", "set"), second))
        assertFalse(rule.due(false))
        rule.itemDone(item("d2", "set"), listOf(item("d1", "set"), item("d2", "set")))
        assertTrue(rule.due(false))
    }

    @Test fun uploadsDoNotCount() {
        repeat(20) { rule.itemDone(item("p$it", op = "push"), emptyList()) }
        now = 60 * 60_000L
        assertFalse(rule.due(false))
    }
}
