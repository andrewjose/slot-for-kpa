package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a cloud state that its device never described may be replaced. */
class StateDecideTest {
    private val old = StateLimits.NO_DESCRIPTION_MS
    private val mine = StateSide("L", 5_000, 1, "SAVE")

    private fun may(
        local: StateSide? = mine, save: String? = "SAVE", base: String? = "B", size: Long = 5_000, sha: String? = "R", age: Long? = old,
    ) = StateDecide.replacesAbandoned(local, save, base, size, sha, age)

    @Test fun allConditionsHold() {
        assertTrue(may())
        assertTrue(may(base = null)) // never synced here
        assertTrue(may(age = 365L * 24 * 3_600_000))
    }

    @Test fun itIsTenMinutesOldByAKnownClock() {
        assertEquals(600_000L, old)
        assertFalse(may(age = old - 1))
        assertFalse(may(age = -old))
        assertFalse(may(age = null))
    }

    @Test fun theServerNamesItsContent() {
        assertFalse(may(sha = null))
        assertFalse(may(sha = "L")) // the same state: nothing to replace
    }

    @Test fun thisDeviceHasANewStateOfTheSaveThatIsHere() {
        assertFalse(may(local = null))
        assertFalse(may(local = mine.copy(pairedSave = null)))
        assertFalse(may(local = mine.copy(pairedSave = "OLDER SAVE")))
        assertFalse(may(save = null))
        assertFalse(may(local = mine.copy(pairedSave = null), save = null))
        assertFalse(may(base = "L")) // nothing new since the last sync
    }

    @Test fun aTinyStateReplacesNothing() {
        assertFalse(may(local = mine.copy(size = 100)))
        assertTrue(may(local = mine.copy(size = 100), size = 100))
        assertFalse(may(size = -1)) // its copy could not be checked
        assertFalse(may(size = 0))
    }

    @Test fun theUsualRuleStillLeavesItAlone() {
        assertEquals(StateAction.SKIP_REMOTE_UNKNOWN, StateDecide.decide(mine, true, null, "B", "SAVE"))
    }

    /** test25: [StateDecide.withoutSave] may only ever say what [StateDecide.decide] says, whatever the save is. */
    @Test
    fun theActionWithoutTheSaveIsAlwaysTheDecision() {
        val big = StateLimits.MAX_STATE_BYTES + 1
        fun side(sha: String, size: Long = 10, save: String? = "a") = StateSide(sha, size, 0, save)
        val locals = listOf(null, side("l"), side("l", save = null), side("l", size = big))
        // (present on the server, its description)
        val remotes = listOf(false to null, true to null, true to side("l"), true to side("l", save = "b"), true to side("r"), true to side("l", size = big), true to side("r", size = big))
        var known = 0
        for (local in locals) for ((present, remote) in remotes) {
            val quick = StateDecide.withoutSave(local, present, remote) ?: continue
            known++
            for (base in listOf(null, "l", "r")) for (save in listOf(null, "a", "b")) for (skewed in listOf(false, true)) {
                assertEquals("$local $remote $base $save", StateDecide.decide(local, present, remote, base, save, skewed), quick)
            }
        }
        assertTrue(known > 0)
    }
}
