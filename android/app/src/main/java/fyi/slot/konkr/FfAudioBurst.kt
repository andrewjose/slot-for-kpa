package fyi.slot.konkr

import kotlin.math.abs

/** What happened to the sound during one Fast Forward, summed into one Debug Log line when it ends. A silent
 *  Fast Forward was reported with the switch showing On (2026-12-24); this line tells which step lost it.
 *  Audio thread only. Pure, for the JVM tests. */
internal class FfAudioBurst {
    private var active = false
    private var speed = 0
    private var gateOn = false
    private var mode = 0
    private var chunks = 0
    private var empty = 0
    private var readShorts = 0L
    private var writtenShorts = 0L
    private var peak = 0
    private var head = 0L

    /** One pass of the writer while Fast Forwarding. [state] is nativeFfAudioState(): 0x100 = switch on, low byte = mode. */
    fun read(speedPermille: Int, state: Int, samples: ShortArray, count: Int) {
        if (!active) {
            active = true
            chunks = 0; empty = 0; readShorts = 0L; writtenShorts = 0L; peak = 0; head = 0L
        }
        speed = speedPermille
        gateOn = state and 0x100 != 0
        mode = state and 0xff
        if (count <= 0) { empty++; return }
        chunks++
        readShorts += count
        for (i in 0 until minOf(count, samples.size)) peak = maxOf(peak, abs(samples[i].toInt()))
    }

    /** After the chunk went to AudioTrack: shorts accepted and the track's playback head. */
    fun wrote(shorts: Int, playbackHead: Long) {
        if (!active) return
        writtenShorts += shorts
        head = playbackHead
    }

    /** The summary line, once; null when no Fast Forward is being counted. */
    fun finish(): String? {
        if (!active) return null
        active = false
        val name = when (mode) {
            0 -> "muted"; 1 -> "android-stretch"; 2 -> "raised-pitch"; 3 -> "slot-stretch"; else -> "mode$mode"
        }
        return "FF audio summary: speed=${speed / 1000f}x switch=${if (gateOn) "on" else "off"} mode=$name " +
            "chunks=$chunks empty=$empty read=$readShorts written=$writtenShorts peak=$peak played_frames=$head"
    }
}
