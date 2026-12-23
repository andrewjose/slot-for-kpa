package fyi.slot.konkr.roms

import fyi.slot.konkr.roms.RomAutoPolicy.Next
import fyi.slot.konkr.roms.RomAutoPolicy.Result
import fyi.slot.konkr.roms.RomAutoPolicy.Trigger
import org.junit.Assert.assertEquals
import org.junit.Test

class RomAutoPolicyTest {
    private var now = 1_000_000L
    private val p = RomAutoPolicy { now }

    private fun on(t: Trigger, playing: Boolean = false, net: Boolean = true, work: Boolean = false) =
        p.on(t, playing, net, work)

    private fun goodStart() {
        assertEquals(Next.Now, on(Trigger.START))
        assertEquals(Next.None, p.ended(Result.OK))
    }

    @Test
    fun aCheckSkippedForWifiOrChargingStaysDue() {
        goodStart()
        p.skipped()
        assertEquals(Next.Now, on(Trigger.NETWORK))
        p.ended(Result.OK)
        assertEquals(Next.None, on(Trigger.NETWORK))
        p.skipped()
        assertEquals(Next.Now, on(Trigger.RESUME))
    }

    @Test
    fun everyStartChecks() {
        goodStart()
        assertEquals(Next.Now, on(Trigger.START))
    }

    @Test
    fun returnWithinTheGapIsNone() {
        goodStart()
        now += 10L * 60 * 1000
        assertEquals(Next.None, on(Trigger.RESUME))
        now += 1
        assertEquals(Next.Now, on(Trigger.RESUME))
    }

    @Test
    fun backOffSequence() {
        on(Trigger.START)
        for (ms in listOf(60_000L, 300_000L, 900_000L, 1_800_000L, 1_800_000L)) {
            assertEquals(Next.In(ms), p.ended(Result.UNREACHABLE))
            assertEquals(Next.Now, on(Trigger.TIMER))
        }
    }

    @Test
    fun networkReturnChecksAfterAFailureOrWithQueueWork() {
        goodStart()
        assertEquals(Next.None, on(Trigger.NETWORK))
        assertEquals(Next.Now, on(Trigger.NETWORK, work = true))
        p.ended(Result.FAILED)
        assertEquals(Next.Now, on(Trigger.NETWORK))
    }

    @Test
    fun networkReturnRestartsTheSequence() {
        on(Trigger.START)
        p.ended(Result.FAILED)
        p.ended(Result.FAILED)
        assertEquals(Next.Now, on(Trigger.NETWORK))
        assertEquals(Next.In(60_000), p.ended(Result.FAILED))
    }

    @Test
    fun noTimerWithoutANetwork() {
        assertEquals(Next.None, on(Trigger.START, net = false))
        assertEquals(Next.None, p.ended(Result.UNREACHABLE_NO_NET))
        assertEquals(Next.None, on(Trigger.TIMER))
        assertEquals(Next.Now, on(Trigger.NETWORK))
    }

    @Test
    fun triggerWhilePlayingWaitsForGameEnd() {
        goodStart()
        assertEquals(Next.None, on(Trigger.FOLDERS_CHANGED, playing = true))
        assertEquals(Next.Now, on(Trigger.GAME_ENDED))
        assertEquals(Next.None, on(Trigger.GAME_ENDED))
    }

    @Test
    fun backgroundDropsTheTimer() {
        on(Trigger.START)
        p.ended(Result.UNREACHABLE)
        p.background()
        assertEquals(Next.None, on(Trigger.TIMER))
        assertEquals(Next.None, p.ended(Result.UNREACHABLE))
        assertEquals(Next.Now, on(Trigger.RESUME))
    }

    @Test
    fun busyRetriesSoonAndDoesNotAdvanceTheBackOff() {
        on(Trigger.START)
        assertEquals(Next.In(5_000), p.ended(Result.BUSY))
        assertEquals(Next.In(60_000), p.ended(Result.FAILED))
    }
}
