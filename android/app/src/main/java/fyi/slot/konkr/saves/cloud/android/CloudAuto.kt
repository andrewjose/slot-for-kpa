package fyi.slot.konkr.saves.cloud.android

import fyi.slot.konkr.saves.cloud.AutoSyncPolicy
import fyi.slot.konkr.saves.cloud.AutoSyncPolicy.Result
import fyi.slot.konkr.saves.cloud.AutoSyncPolicy.Trigger
import fyi.slot.konkr.saves.cloud.Owed
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * When the cloud sync runs by itself, in front (T1) and after slot left the screen (T8, T7 ST9). It owns
 * [AutoSyncPolicy], its one timer and the hold on the keep-alive service; [Env] (CloudUi) does the work. No Android
 * classes, so the tests drive it with a clock of their own.
 *
 * Everything happens on [pacer], one thread that never waits for the network or for the game loader. The public calls return at once.
 */
internal class CloudAuto(
    private val env: Env,
    private val pacer: ScheduledExecutorService,
    private val clock: () -> Long,
) {
    interface Env {
        /** A server is set and the mode is not OFF. */
        val configured: Boolean

        /** [configured] and AUTOMATIC. */
        val automatic: Boolean

        /** A game is loaded or on its way. */
        fun playing(): Boolean

        /** Looks at the device's networks now. */
        fun network(): NetworkSeen

        /**
         * Queues one run: saves, then their states, then [ended], once, on any thread. The run calls [begin] when its
         * turn comes and is told whether it is a full one. In MANUAL it only gets the saves of downloaded games (G1).
         */
        fun run(begin: () -> Boolean, ended: (Result, full: Boolean, progressed: Boolean) -> Unit)

        /** G1: downloaded games wait for their saves. */
        fun wanted(): Boolean

        /** ST9: the game that is loaded was put to sleep, and what it wrote has not been sent. */
        fun asleep(): Boolean

        /** ST9: sends what the sleeping game wrote. */
        fun snapshot(ended: (Result) -> Unit)

        /** Something of this device is not on the server and only a connection is in the way. */
        fun unsent(): Boolean

        fun owed(): Owed

        /** Work out what is owed again, and show it. [settled]: [fyi.slot.konkr.saves.cloud.OwedFacts.settled]. */
        fun refresh(retry: Boolean, settled: Boolean)

        fun starting(on: Boolean)

        /** The keep-alive service; [hold] on the main thread, from onPause. */
        fun hold()
        fun release()

        /** The upload job for what is left: set, or not needed any more. */
        fun leftOver(set: Boolean)
    }

    /** [key] changes when the device got or lost a network or a VPN. */
    data class NetworkSeen(val any: Boolean, val key: String)

    private var policy = AutoSyncPolicy(clock)
    private var started = false
    private var timer: ScheduledFuture<*>? = null
    private var look: ScheduledFuture<*>? = null
    private var lookMs = LOOK_MS
    private var back: ScheduledFuture<*>? = null
    private var settled = false
    private var lastNetwork: String? = null
    private var lastResult: Result? = null
    private var ejects = 0
    /** When the last run ended. */
    private var lastEndMs = 0L
    /** Counts the times slot left the screen or came back: what an earlier time started must not go on in this one. */
    private var away = 0
    /** An eject or a sleep is still being copied to its folders ([onBackground]). */
    private var exporting: () -> Boolean = { false }
    /** The work after slot left the screen is not over. */
    private var inBack = false

    /** Guarded by itself: a run is queued and has not begun, and it is to be a full one. */
    private val queue = Any()
    private var queued = false
    private var wantFull = false
    private var running = 0

    @Volatile private var front = true
    /**
     * CANCEL SYNC was pressed: nothing goes on by itself until something new happens (a trigger that starts a run, an
     * eject, a sleep, slot being left). [OwedFacts.cancelled]. Leaving slot is such an occasion whether the cancelled
     * run has ended by then or not: only a run that was started after slot left, and is cancelled, stays cancelled.
     */
    @Volatile var cancelled = false
        private set
    /** [close] was called: the screen is gone, nothing new starts. A request that is under way is not stopped. */
    @Volatile private var closed = false
    /** [retire] was called: another [CloudAuto] took over, this one does nothing any more. */
    @Volatile private var retired = false
    private val held = AtomicBoolean(false)

    val inFront: Boolean get() = front

    private fun post(block: () -> Unit) {
        try {
            pacer.execute(block)
        } catch (e: RejectedExecutionException) {
            // slot is closing
        }
    }

    private fun later(ms: Long, block: () -> Unit): ScheduledFuture<*>? = try {
        pacer.schedule(block, ms, TimeUnit.MILLISECONDS)
    } catch (e: RejectedExecutionException) {
        null
    }

    // --- what happens to slot ------------------------------------------------------------------------

    /** onResume. */
    fun onForeground() {
        front = true
        letGo()
        post {
            away++
            inBack = false
            cancel(back)
            back = null
            step(if (started) Trigger.RESUME else Trigger.START)
        }
    }

    /**
     * onPause, on the main thread, after the suspend export was queued. Android lets a foreground service start only
     * now, so it is held when there may be something to send; what there really is shows [BACK_MS] later.
     * [leaving]: an eject or a sleep is still being exported, so nothing else can know yet that it is to be sent. It is
     * asked again later, on [pacer]: a slow card can take longer than [BACK_MS], and the hold must outlast the copy.
     */
    fun onBackground(leaving: () -> Boolean = { false }) {
        front = false
        if (retired) return
        if (env.automatic && (leaving() || env.playing() || env.unsent() || busy()) && env.network().any && held.compareAndSet(false, true)) env.hold()
        post {
            policy.background()
            cancelled = false // leaving is a new occasion: what is unsent is not left on this device
            refresh()
            cancel(timer)
            timer = null
            cancel(look)
            look = null
            cancel(back)
            // Android's own dialogs and quick settings pause slot for a moment: nothing is sent before this is over.
            val mine = ++away
            inBack = true
            exporting = leaving
            back = later(BACK_MS) { sendInBack(0, mine) }
        }
    }

    /**
     * ST9: the loaded game was put to sleep and what it wrote is to be sent. Usually before [BACK_MS] are over; a slow
     * card can take longer than that, and then this starts it.
     */
    fun slept() = post {
        cancelled = false
        settled = false
        refresh()
        if (!front && !inBack) {
            inBack = true
            sendInBack(0, away)
        }
    }

    /**
     * A network or a VPN appeared, or changed. Android says so every few seconds (the signal is a little stronger now),
     * so only a real change starts over. Without one a server that was away is tried again now and then: the back-off
     * must not become a request every few seconds.
     */
    fun onNetwork() = post {
        val seen = env.network()
        val changed = seen.key != lastNetwork
        lastNetwork = seen.key
        val gone = lastResult == Result.UNREACHABLE || lastResult == Result.UNREACHABLE_NO_NET
        when {
            changed -> if (seen.any && started) step(Trigger.NETWORK) else refresh()
            gone && seen.any && front && env.automatic && !busy() && !env.playing() && clock() - lastEndMs >= NUDGE_MS -> start(full = false)
        }
    }

    fun onNetworkLost() = post {
        lastNetwork = env.network().key
        refresh()
    }

    /** The library was scanned. [changed]: it holds other games now. */
    fun onLibraryReady(changed: Boolean) = post {
        when {
            !started -> step(Trigger.START)
            changed -> step(Trigger.LIBRARY_CHANGED)
            env.wanted() && !env.playing() && env.network().any -> start(full = false)
        }
    }

    /** A full run is wanted: Sync Save States was turned on. */
    fun wantAll() = post { step(Trigger.LIBRARY_CHANGED) }

    /** The mode became AUTOMATIC, or the account was changed: everything starts over. */
    fun restart() = post {
        policy = AutoSyncPolicy(clock)
        lastResult = null
        settled = false
        cancel(timer)
        timer = null
        step(Trigger.START)
    }

    /** The game loaded is gone. Its uploads come first, and end with the same trigger. */
    fun onGameEnded() {
        later(AFTER_GAME_MS) { if (ejects == 0) step(Trigger.GAME_ENDED) }
    }

    /** Something changed here that is not on the server. */
    fun changed() = post {
        cancelled = false
        settled = false
        refresh()
    }

    /** The uploads after an eject were queued; [ejectEnded] follows. */
    fun ejectBegan() = post {
        cancelled = false
        ejects++
        settled = false
        refresh()
    }

    /** [r]: the worse of the save's and the state's upload. */
    fun ejectEnded(r: Result) = post {
        ejects = maxOf(0, ejects - 1)
        if (env.automatic) apply(policy.exitPushEnded(r))
        if (r == Result.UNREACHABLE || r == Result.UNREACHABLE_NO_NET) lastResult = r
        if (r == Result.CANCELLED) {
            if (front) halt()
            refresh()
        } else {
            step(Trigger.GAME_ENDED) // what waited for this game
        }
    }

    /** CANCEL SYNC ended a run that is not one of these: SYNC NOW. */
    fun cancel() = post {
        if (front) halt()
        refresh()
    }

    /** SYNC NOW ended; [good]: with nothing left to try. */
    fun handRunEnded(good: Boolean) = post {
        cancelled = false
        settled = good
        refresh()
    }

    /** Something changed here outside a game: send it now rather than at the next trigger. */
    fun lookNow() = post {
        settled = false
        if (front && env.automatic && !env.playing() && env.network().any) start(full = false) else refresh()
    }

    /** What is owed may be something else now (an answer, an option). */
    fun recount() = post { refresh() }

    /**
     * For the upload job, on its thread: sends what is owed and waits for it. True: nothing is left to send. In front
     * the timers do it.
     */
    fun sendOwed(waitMs: Long = JOB_MS): Boolean {
        if (retired || cancelled || front || !env.automatic) return true
        if (!env.network().any) return !sendable()
        val over = CountDownLatch(1)
        post { send { over.countDown() } }
        try {
            over.await(waitMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return !sendable()
    }

    /** Something is to be sent and can be: with a game loaded, only what that game wrote when it was put to sleep. */
    private fun sendable(): Boolean = env.asleep() || (env.unsent() && !env.playing())

    /**
     * onDestroy: the game loader and the screen are gone, so no run can be started any more, in front or for what slot
     * left behind. A request that is already under way is not stopped. What is unsent stays marked, and the next start
     * of slot sends it (not built: sending without slot, turnkey-sync 3.12).
     */
    fun close() {
        closed = true
        post {
            cancel(timer)
            timer = null
            cancel(look)
            look = null
            // It could do nothing after the shutdown but look at a game loader that is no longer there.
            cancel(back)
            back = null
            inBack = false
        }
        letGo()
        pacer.shutdown()
    }

    /** A newer one exists in this process (the screen was made again): nothing of this one runs any more. */
    fun retire() {
        retired = true
        closed = true
        cancel(timer)
        cancel(look)
        cancel(back)
        letGo()
        pacer.shutdown()
    }

    // --- in front ------------------------------------------------------------------------------------

    private fun step(t: Trigger) {
        if (closed) return
        val seen = env.network()
        lastNetwork = seen.key
        if (!env.configured) return refresh()
        if (!env.automatic) {
            // MANUAL: only the saves of downloaded games are still looked for.
            started = true
            if (env.wanted() && !env.playing() && seen.any) start(full = false) else refresh()
            return
        }
        if (!started) env.starting(true)
        started = true
        apply(policy.on(t, env.playing(), seen.any))
        refresh()
    }

    private fun apply(next: AutoSyncPolicy.Next) {
        when (next) {
            is AutoSyncPolicy.Next.Now -> start(next.full)
            is AutoSyncPolicy.Next.In -> {
                cancel(timer)
                timer = later(next.ms) {
                    timer = null
                    step(Trigger.TIMER)
                }
            }
            AutoSyncPolicy.Next.None -> {}
        }
    }

    private fun start(full: Boolean) {
        if (closed) return
        cancelled = false
        cancel(timer)
        timer = null
        cancel(look)
        look = null
        settled = false
        synchronized(queue) {
            wantFull = wantFull || full
            if (queued) return
            queued = true
            running++
        }
        env.run(::begun) { r, wasFull, progressed -> post { ended(r, wasFull, progressed) } }
    }

    /** The queued run has its turn: a later wish needs a run of its own. */
    private fun begun(): Boolean = synchronized(queue) {
        val full = wantFull
        queued = false
        wantFull = false
        full
    }

    private fun ended(r: Result, full: Boolean, progressed: Boolean) {
        synchronized(queue) { running = maxOf(0, running - 1) }
        if (retired) return
        lastResult = r
        lastEndMs = clock()
        env.starting(false)
        if (env.automatic) apply(policy.ended(r, full, progressed))
        // MANUAL has no other occasion: the look for the saves of downloaded games came before the names were settled, say.
        else if (r == Result.BUSY && front && env.wanted()) apply(AutoSyncPolicy.Next.In(AutoSyncPolicy.BUSY_MS))
        // Pressed in front, ended after slot was left: leaving sends what is unsent all the same ([onBackground]).
        if (r == Result.CANCELLED && front) halt()
        settled = r == Result.OK && !scheduled()
        refresh()
        lookAgain()
    }

    /** Drops what was set to start by itself. */
    private fun halt() {
        cancelled = true
        cancel(timer)
        timer = null
        cancel(look)
        look = null
    }

    private fun busy(): Boolean = synchronized(queue) { running > 0 } || ejects > 0

    private fun scheduled(): Boolean = timer != null || synchronized(queue) { queued }

    private fun refresh() = env.refresh(retry = scheduled(), settled = settled)

    /**
     * A run went through and something is still to come, above all a state that another device has announced: look
     * again soon, then less and less often.
     */
    private fun lookAgain() {
        val owed = env.owed()
        if (!front || !env.automatic || cancelled || scheduled() || owed.byItself == 0) {
            if (owed.byItself == 0) lookMs = LOOK_MS
            return
        }
        cancel(look)
        look = later(lookMs) {
            look = null
            if (front && !env.playing() && env.network().any) start(full = false)
        }
        lookMs = minOf(lookMs * 2, LOOK_MAX_MS)
    }

    // --- in the background ---------------------------------------------------------------------------

    /** The run, and two quick tries more; then what is left waits for the job, or for the next start. */
    private fun sendInBack(attempt: Int, mine: Int, copied: Boolean = false) {
        if (retired || closed || front || mine != away) return
        back = null
        if (!env.automatic) {
            inBack = false
            return letGo()
        }
        // The copy of an eject or a sleep, its uploads, or a run that was under way: they come first.
        if (exporting() || busy()) {
            back = later(BUSY_MS) { sendInBack(attempt, mine) }
            return
        }
        // CANCEL while a run under way was waited for.
        if (cancelled) {
            inBack = false
            return letGo()
        }
        // The copy may have ended just now: what it queued here ([ejectBegan]) goes before the verdict.
        if (!copied) return post { sendInBack(attempt, mine, copied = true) }
        if (!sendable() || !env.network().any) return over()
        send { r ->
            if (r == Result.CANCELLED) {
                // No quick try and no upload job: the next start, return or eject sends it.
                halt()
                inBack = false
                letGo()
                refresh()
            } else if (!front && mine == away) {
                val wait = RETRY_MS.getOrNull(attempt)
                // Still asleep after a good one: the game wrote something newer while this was under way.
                if ((r == Result.OK && !env.asleep()) || wait == null) over() else back = later(wait) { sendInBack(attempt + 1, mine) }
            }
        }
    }

    private fun over() {
        inBack = false
        env.leftOver(sendable())
        letGo()
    }

    /** [then] on the pacer. */
    private fun send(then: (Result) -> Unit) {
        when {
            retired -> then(Result.OK) // the newer one sends
            env.playing() -> if (env.asleep()) env.snapshot { r -> post { refresh(); then(r) } } else then(Result.OK)
            else -> {
                synchronized(queue) { running++ }
                env.run({ false }) { r, full, progressed ->
                    post {
                        ended(r, full, progressed) // the policy hears of every run
                        then(r)
                    }
                }
            }
        }
    }

    private fun letGo() {
        if (held.compareAndSet(true, false)) env.release()
    }

    private fun cancel(f: ScheduledFuture<*>?) {
        f?.cancel(false)
    }

    companion object {
        /** C14: how long slot must be away before anything of a sleeping game is sent. */
        const val BACK_MS = 5_000L
        private const val BUSY_MS = 1_000L
        private val RETRY_MS = longArrayOf(5_000L, 15_000L)
        /** How often a mere word from Android about the same network may start another try. */
        private const val NUDGE_MS = 60_000L
        private const val AFTER_GAME_MS = 1_500L
        private const val LOOK_MS = 60_000L
        private const val LOOK_MAX_MS = 300_000L
        private const val JOB_MS = 9L * 60 * 1000
    }
}
