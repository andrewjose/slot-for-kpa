package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.sha256Hex
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Review M5: a resume state that is written in place, cut off at any byte. */
class CloudStateReplaceTest {
    @get:Rule val tmp = TemporaryFolder()

    /** slot is killed: nothing after it runs, not even a catch of Exception. */
    private class Killed : Error()

    private class Folder(var content: String?) : StateReplace.Target {
        /** The next write stops after this many bytes. */
        var killAt: Int? = null
        var failWrites = 0

        override fun copyTo(dest: File): Boolean {
            dest.writeText(content?.takeIf { it.isNotEmpty() } ?: return false)
            return true
        }

        override fun write(src: File) {
            val new = src.readText()
            if (failWrites > 0) {
                failWrites--
                content = new.take(2)
                throw IOException("no space")
            }
            killAt?.let {
                killAt = null
                content = new.take(it)
                throw Killed()
            }
            content = new
        }

        override fun remove() {
            content = null
        }

        override fun isWhole(file: File) = file.readText().endsWith("END")
    }

    private val dir by lazy { File(tmp.root, "replacing") }
    private val new = "CLOUD-STATE-END"
    private val src by lazy { File(tmp.root, "src").apply { writeText(new) } }
    private var finished = ArrayList<StateReplace.Job>()
    private var backs = ArrayList<StateReplace.Job>()

    private fun job(before: String?) =
        StateReplace.Job(sha256Hex(new.toByteArray()), "save", before?.let { b -> File(tmp.root, "before").apply { writeText(b) } }, 1)

    /** A new process looks at the state. */
    private fun next(f: Folder) = StateReplace(dir).settle("zelda", f, { finished.add(it) }, { backs.add(it) })

    @Test fun cutOffAtAnyByteTheStateFromBeforeComesBack() {
        for (at in 0 until new.length) {
            val f = Folder("MINE-END").apply { killAt = at }
            try {
                StateReplace(dir).replace("zelda", f, src, job("MINE-END")) { fail("not finished") }
                fail("killed")
            } catch (e: Killed) {
            }
            assertEquals(StateReplace.Settled.PUT_BACK, next(f))
            assertEquals("MINE-END", f.content)
            assertEquals(StateReplace.Settled.NOTHING, next(f))
        }
        assertTrue(finished.isEmpty())
        assertEquals(1, backs.last().disc) // the disc from before goes with it
    }

    @Test fun cutOffAfterTheLastByteTheReplacementIsFinished() {
        val f = Folder("MINE-END")
        try {
            StateReplace(dir).replace("zelda", f, src, job("MINE-END")) { throw Killed() }
            fail("killed")
        } catch (e: Killed) {
        }
        assertEquals(StateReplace.Settled.NEW_IN_PLACE, next(f))
        assertEquals(new, f.content)
        assertEquals("save", finished.single().save)
        assertEquals("MINE-END", finished.single().before!!.readText()) // for UNDO CLOUD STATE
    }

    @Test fun withNoStateBeforeTheHalfOneIsTakenAwayAndKeptAside() {
        val f = Folder(null).apply { killAt = 5 }
        try {
            StateReplace(dir).replace("zelda", f, src, job(null)) {}
            fail("killed")
        } catch (e: Killed) {
        }
        assertEquals(StateReplace.Settled.PUT_BACK, next(f))
        assertNull(f.content)
        assertEquals("CLOUD", File(dir, "zelda.damaged").readText())
    }

    @Test fun aStateThatWasWrittenSinceIsLeftAlone() {
        val f = Folder("MINE-END").apply { killAt = 5 }
        try {
            StateReplace(dir).replace("zelda", f, src, job("MINE-END")) {}
            fail("killed")
        } catch (e: Killed) {
        }
        f.content = "PLAYED-ON-END"
        assertEquals(StateReplace.Settled.LEFT, next(f))
        assertEquals("PLAYED-ON-END", f.content)
        assertEquals(StateReplace.Settled.NOTHING, next(f))
    }

    @Test fun aFailedWritePutsTheStateBackAndWhenThatFailsTooTheNextLookDoes() {
        val f = Folder("MINE-END").apply { failWrites = 1 }
        fun failing() = try {
            StateReplace(dir).replace("zelda", f, src, job("MINE-END")) { fail("not finished") }
            fail("must throw")
        } catch (e: IOException) {
        }
        failing()
        assertEquals("MINE-END", f.content)
        assertFalse(StateReplace(dir).isOpen("zelda"))
        f.failWrites = 3
        failing()
        assertEquals("MI", f.content) // putting it back was cut short too
        try {
            next(f) // the storage still fails: said, not hidden, and tried again later
            fail("must throw")
        } catch (e: IOException) {
        }
        assertEquals(StateReplace.Settled.PUT_BACK, next(f))
        assertEquals("MINE-END", f.content)
    }

    @Test fun aGoodReplacementLeavesNothingBehind() {
        val f = Folder("MINE-END")
        var done = 0
        StateReplace(dir).replace("zelda", f, src, job("MINE-END")) { done++ }
        assertEquals(new, f.content)
        assertEquals(1, done)
        assertEquals(StateReplace.Settled.NOTHING, next(f))
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }
}
