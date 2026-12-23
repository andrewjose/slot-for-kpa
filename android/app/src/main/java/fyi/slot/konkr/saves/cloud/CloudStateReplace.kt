package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.AtomicText
import java.io.File
import java.io.IOException

/**
 * Replacing a resume state so that being killed half way loses nothing (review M5).
 *
 * A file in a folder the player picked (SAF) can only be written in place: there is no rename over an existing one. So a
 * small note is stored first, with what is being written and where the state from before is kept. Whoever looks at the
 * game's state next ([settle]) finds the note and finishes the job, or puts the state from before back. A state that
 * something else wrote in the meantime (an eject, RetroArch) is left alone.
 *
 * Pure Kotlin/JDK. All calls for a game come from one thread (the game loader).
 */
internal class StateReplace(private val dir: File, private val log: (String) -> Unit = {}) {
    /** The game's resume state file. */
    interface Target {
        /** Copies it into [dest]; false when there is none. An empty file may count as none. */
        fun copyTo(dest: File): Boolean

        /** Writes [src] over it, and has it on the storage when it returns. */
        fun write(src: File)

        fun remove()

        /** [file] is a whole state, not the first part of one. */
        fun isWhole(file: File): Boolean
    }

    /**
     * @property sha the state being put in place.
     * @property save the save a cloud state goes with; null for one of this device that is put back.
     * @property before the copy of the state from before; null when there was none.
     * @property disc the disc from before; null for a game on one disc.
     */
    data class Job(val sha: String, val save: String?, val before: File?, val disc: Int?)

    enum class Settled {
        /** Nothing was open. */
        NOTHING,

        /** The new state is in place, whole: what follows a replacement has to be done (again). */
        NEW_IN_PLACE,

        /** The state from before is in place. */
        PUT_BACK,

        /** Something else is there by now. */
        LEFT,
    }

    private fun note(key: String) = File(dir, "$key.replacing")

    /** What was half written, kept for hand recovery: the last one of each game. */
    private fun damaged(key: String) = File(dir, "$key.damaged")

    fun isOpen(key: String): Boolean = note(key).isFile

    /**
     * Puts [src] in place and reads it back; then [finish] (markers, the undo record), and only then is the job closed.
     * When it can't be written the state from before is put back and the failure is thrown; when that fails too, the note
     * stays and [settle] tries again.
     */
    fun replace(key: String, target: Target, src: File, job: Job, finish: () -> Unit) {
        open(key, job)
        try {
            target.write(src)
            if (shaOf(target) != job.sha) throw IOException("the state did not read back the same")
        } catch (e: Exception) {
            try {
                putBack(key, target, job, shaOf(target))
                note(key).delete()
            } catch (again: Exception) {
                log("the previous state is not back yet; it is kept in ${job.before?.path}: ${again.javaClass.simpleName}")
            }
            throw e
        }
        finish()
        note(key).delete()
    }

    /**
     * Ends a replacement that was cut off. Throws [IOException] when that can't be done now: the state must not be used
     * or sent then. [finish] gets the job when the new state turned out to be in place, [back] when the old one was put back.
     */
    fun settle(key: String, target: Target, finish: (Job) -> Unit, back: (Job) -> Unit = {}): Settled {
        if (!isOpen(key)) return Settled.NOTHING
        val job = read(key)
        if (job == null) { // never written by this version: nothing can be said, and nothing is touched
            log("an unreadable note about a state was dropped")
            note(key).delete()
            return Settled.LEFT
        }
        val tmp = File(dir, "$key.look")
        val result = try {
            val there = target.copyTo(tmp)
            val sha = if (there) CloudStates.sha256Of(tmp) else null
            when {
                sha == job.sha -> Settled.NEW_IN_PLACE.also { finish(job) }
                sha != null && target.isWhole(tmp) && sha != beforeSha(job) -> Settled.LEFT
                else -> {
                    putBack(key, target, job, sha)
                    back(job)
                    Settled.PUT_BACK
                }
            }
        } finally {
            tmp.delete()
        }
        note(key).delete()
        log("a state replacement that was cut off is settled: $result")
        return result
    }

    private fun beforeSha(job: Job): String? = job.before?.takeIf { it.isFile }?.let { CloudStates.sha256Of(it) }

    /** [now]: the content that is there. */
    private fun putBack(key: String, target: Target, job: Job, now: String?) {
        val before = job.before
        if (before == null) {
            if (now != null) keepDamaged(key, target)
            target.remove()
            return
        }
        // Without the copy there is nothing better than what is there: it stays, and the launch deals with it.
        val sha = beforeSha(job) ?: return log("the copy of the previous state is gone")
        if (now == sha) return
        if (now != null && now != job.sha) keepDamaged(key, target)
        target.write(before)
        if (shaOf(target) != sha) throw IOException("the previous state did not read back the same")
    }

    private fun keepDamaged(key: String, target: Target) {
        try {
            target.copyTo(damaged(key))
        } catch (e: IOException) {
            log("the half-written state was not kept: ${e.javaClass.simpleName}")
        }
    }

    private fun shaOf(target: Target): String? {
        dir.mkdirs()
        val tmp = File.createTempFile("verify-", ".part", dir)
        try {
            return if (target.copyTo(tmp)) CloudStates.sha256Of(tmp) else null
        } finally {
            tmp.delete()
        }
    }

    private fun open(key: String, job: Job) {
        val lines = listOf(HEADER, job.sha, job.save ?: OWN, job.before?.path.orEmpty(), job.disc?.toString().orEmpty(), END)
        if (lines.any { l -> l.any { it == '\n' || it == '\r' } }) throw IOException("the state can't be noted; nothing replaced")
        dir.mkdirs()
        AtomicText.write(note(key), lines.joinToString("\n"))
    }

    private fun read(key: String): Job? {
        val l = note(key).readText(Charsets.UTF_8).split('\n')
        if (l.size != 6 || l[0] != HEADER || l[5] != END) return null
        return Job(l[1], l[2].takeIf { it != OWN }, l[3].takeIf { it.isNotEmpty() }?.let { File(it) }, l[4].toIntOrNull())
    }

    private companion object {
        const val HEADER = "slot-state-replace 1"
        const val OWN = "own"
        const val END = "end"
    }
}
