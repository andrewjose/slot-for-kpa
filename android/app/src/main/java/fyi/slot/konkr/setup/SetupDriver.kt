package fyi.slot.konkr.setup

import fyi.slot.konkr.roms.RomQState
import fyi.slot.konkr.roms.RomQueueItem
import fyi.slot.konkr.saves.cloud.CloudLayout
import fyi.slot.konkr.saves.cloud.DavFailure
import fyi.slot.konkr.saves.cloud.DavOk
import fyi.slot.konkr.saves.cloud.DavResult
import fyi.slot.konkr.saves.cloud.DavEntry

/*
 * What moves guided setup from step to step (docs/round-b-spec/SPEC.md G): it gathers [SetupFacts] from [SetupEnv],
 * starts the work [SetupFlow] asks for and keeps what lives for one run of the pages. Pure: setup/android/SetupUi.kt
 * is the environment and shows the pages. Everything here runs on one thread (the UI thread), callbacks included.
 */

/** The account as stored. Never the password itself. */
internal data class SetupServer(val url: String, val user: String, val hasPassword: Boolean, val device: String)

/** The All Systems ROM folder. */
internal data class SetupFolder(val chosen: Boolean, val readable: Boolean)

/** What the device name check found; [failed] instead when the server could not be asked. */
internal data class SetupName(
    val neverSynced: Boolean,
    val taken: Boolean,
    val suggested: String,
    val failed: SetupProbe.Failed? = null,
)

/** The download queue as it is now. */
internal data class SetupTransfers(
    val items: List<RomQueueItem> = emptyList(),
    /** A runner holds the queue, or the library is being scanned or is about to be shown. */
    val busy: Boolean = false,
    val romNow: String = "",
    /** Cloud saves restored by this process so far. */
    val savesRestored: Int = 0,
    val waiting: Int = 0,
)

internal interface SetupEnv {
    fun server(): SetupServer
    fun folder(): SetupFolder
    fun metered(): Boolean
    /** Step 4's answer and "setup finished", in the app's preferences. */
    var choice: SetupChoice?
    var done: Boolean
    /** [wake]: the player pressed RETRY for a Tailscale that is down. */
    fun probe(wake: Boolean, then: (SetupProbe) -> Unit)
    fun lookUpName(then: (SetupName) -> Unit)
    fun listing(then: (SetupListing, freeBytes: Long) -> Unit)
    /** Applies the choice and queues its games; [then] gets why it could not, or null. */
    fun queue(choice: SetupChoice, then: (String?) -> Unit)
    /** Gets the saves of what was downloaded; [then] with false: the server was not reached, or slot was busy. */
    fun sync(then: (Boolean) -> Unit)
    fun transfers(): SetupTransfers
    fun finished(games: Int, saves: Int)
}

/** Games of this setup in the queue: what was finished or failed before it started is not counted. */
internal class SetupCounter {
    private var before: Set<String> = emptySet()
    /** Item id to its game and last state; an item cleared from the queue keeps the state last seen. */
    private val seen = LinkedHashMap<String, Pair<String, RomQState>>()

    fun start(items: List<RomQueueItem>) {
        before = items.filter { ended(it.state) }.mapTo(HashSet()) { it.id }
        seen.clear()
    }

    fun update(items: List<RomQueueItem>) {
        val now = HashSet<String>()
        for (item in items) {
            if (!item.isDownload || item.id in before) continue
            now.add(item.id)
            seen[item.id] = (item.unit ?: item.path) to item.state
        }
        // Gone while still open: cancelled by the player.
        seen.entries.removeAll { it.key !in now && !ended(it.value.second) }
    }

    private fun byGame() = seen.values.groupBy({ it.first }, { it.second })
    val total: Int get() = byGame().size
    /** Games with something left to do. */
    val open: Int get() = byGame().values.count { states -> states.any { !ended(it) } }
    val failed: Int get() = byGame().values.count { states -> states.all { ended(it) } && RomQState.FAILED in states }
    val done: Int get() = total - open - failed

    private fun ended(s: RomQState) = s == RomQState.DONE || s == RomQState.FAILED
}

internal class SetupDriver(private val env: SetupEnv, private val changed: () -> Unit) {
    private var probe: SetupProbe = SetupProbe.NotRun
    private var wake = false
    private var name: SetupName? = null
    private var nameRunning = false
    private var nameAnswered = false
    private var listing: SetupListing = SetupListing.NotAsked
    private var free = -1L
    private var queued = false
    private var queueing = false
    private var syncEnded = false
    private var syncing = false
    private var syncAgainAt = 0L
    private var quietTicks = 0
    private var restoredBefore = 0
    private var reported = false
    private val counter = SetupCounter()
    private var now = SetupTransfers()
    /** A finished step the player went back to with B; null follows the real state. */
    var view: SetupStep? = null
        private set
    /** Results of work started before a reset are dropped. */
    private var run = 0

    /** Downloads or saves of this run are still to come: the glue keeps ticking with the pages closed. */
    val working: Boolean get() = queued && !reported

    fun facts(): SetupFacts {
        val server = env.server()
        val folder = env.folder()
        val found = name
        return SetupFacts(
            url = server.url,
            user = server.user,
            hasPassword = server.hasPassword,
            deviceName = server.device,
            probe = probe,
            neverSynced = found?.neverSynced ?: true,
            nameTaken = found?.taken,
            suggestedName = found?.suggested.orEmpty(),
            nameAnswered = nameAnswered,
            folderChosen = folder.chosen,
            folderReadable = folder.readable,
            listing = listing,
            freeBytes = free,
            metered = env.metered(),
            // A finished setup asks again: it must not put EVERYTHING back over the player's own system modes.
            choice = if (env.done && !queued) null else env.choice,
            queued = queued,
            romOpen = counter.open,
            romDone = counter.done,
            romTotal = counter.total,
            romFailed = counter.failed,
            romNow = if (counter.open > 0) now.romNow else "",
            savesRestored = (now.savesRestored - restoredBefore).coerceAtLeast(0),
            waiting = now.waiting,
            syncEnded = syncEnded,
        )
    }

    fun shown(): SetupStep = view ?: SetupFlow.step(facts())

    /** The pages are opened again: a run that still works carries on, anything else starts from the real state. */
    fun reopen() {
        view = null
        if (working) return
        run++
        probe = SetupProbe.NotRun
        wake = false
        name = null
        nameRunning = false
        nameAnswered = false
        listing = SetupListing.NotAsked
        free = -1L
        queued = false
        queueing = false
        syncEnded = false
        syncing = false
        syncAgainAt = 0L
        quietTicks = 0
        reported = false
        counter.start(emptyList())
        now = SetupTransfers()
    }

    /** Looks at the real state and starts what the step needs. [nowMs] paces the save retries. */
    fun advance(nowMs: Long) {
        if (queued) follow(nowMs)
        if (view != null) return
        val facts = facts()
        if (SetupFlow.step(facts) == SetupStep.DONE) {
            if (!reported) {
                reported = true
                env.done = true
                env.finished(facts.romDone, facts.savesRestored)
            }
            return
        }
        val mine = run
        when (SetupFlow.work(facts)) {
            SetupWork.PROBE -> {
                probe = SetupProbe.Running
                val awake = wake
                wake = false
                val asked = facts.url to facts.user
                env.probe(awake) { result ->
                    // The account was edited meanwhile: this answer is about the old one.
                    if (mine != run || probe != SetupProbe.Running || env.server().let { it.url to it.user } != asked) return@probe
                    probe = result
                    changed()
                }
            }
            SetupWork.LOOK_UP_NAME -> if (!nameRunning) {
                nameRunning = true
                env.lookUpName { found ->
                    if (mine != run) return@lookUpName
                    nameRunning = false
                    if (found.failed != null) probe = found.failed else name = found
                    changed()
                }
            }
            SetupWork.FETCH_LISTING -> {
                listing = SetupListing.Loading
                env.listing { result, freeBytes ->
                    if (mine != run || listing != SetupListing.Loading) return@listing
                    listing = result
                    free = freeBytes
                    changed()
                }
            }
            SetupWork.QUEUE -> if (!queueing) {
                val choice = facts.choice ?: return
                queueing = true
                val start = env.transfers()
                counter.start(start.items)
                restoredBefore = start.savesRestored
                env.queue(choice) { failure ->
                    if (mine != run) return@queue
                    queueing = false
                    if (failure != null) {
                        env.choice = null
                        listing = SetupListing.Failed(failure)
                    } else {
                        queued = true
                        quietTicks = 0
                    }
                    changed()
                }
            }
            null -> {}
        }
    }

    /** After the queue: the saves of the downloaded games, once nothing is left to fetch or to scan. */
    private fun follow(nowMs: Long) {
        now = env.transfers()
        counter.update(now.items)
        if (syncEnded || syncing) return
        // Twice in a row: between the last download and its rescan the queue looks idle for a moment.
        quietTicks = if (counter.open == 0 && !now.busy) quietTicks + 1 else 0
        if (quietTicks < 2 || nowMs < syncAgainAt) return
        syncing = true
        val mine = run
        env.sync { reached ->
            if (mine != run) return@sync
            syncing = false
            now = env.transfers()
            if (reached) syncEnded = true else syncAgainAt = nowMs + SYNC_RETRY_MS
            changed()
        }
    }

    /** B on a step page. False: leave the setup. */
    fun back(from: SetupStep): Boolean {
        view = SetupFlow.back(from) ?: return false
        return true
    }

    /** RETRY on the check page or the list. */
    fun retry() {
        val failed = probe as? SetupProbe.Failed
        if (failed != null) {
            wake = failed.cause == SetupCheckFail.TAILSCALE
            probe = SetupProbe.NotRun
        }
        if (listing is SetupListing.Failed) listing = SetupListing.NotAsked
    }

    /** SAVE on the server form. */
    fun serverSaved() {
        view = null
        probe = SetupProbe.NotRun
        name = null
        nameRunning = false
        nameAnswered = false
        listing = SetupListing.NotAsked
    }

    /** THIS IS THAT DEVICE, or a new name was stored. */
    fun nameAnswered() {
        nameAnswered = true
    }

    /** The picker came back with a folder. */
    fun folderChanged() {
        view = null
        if (!queued) listing = SetupListing.NotAsked
    }

    fun choose(choice: SetupChoice) {
        view = null
        env.done = false
        env.choice = choice
        queued = false
        syncEnded = false
        syncing = false
        syncAgainAt = 0L
        reported = false
    }

    private companion object {
        const val SYNC_RETRY_MS = 15_000L
    }
}

/** Reads of the server that only the setup needs. */
internal object SetupServerFiles {
    /** Core folder to the file names in `slot-saves/<Core>/`, for [SetupPick.offer]; null when a listing failed. */
    fun saves(list: (String) -> DavResult<List<DavEntry>>): Map<String, List<String>>? {
        val root = when (val r = list(CloudLayout.ROOT)) {
            is DavOk -> r.value
            is DavFailure.NotFound -> return emptyMap()
            else -> return null
        }
        val out = LinkedHashMap<String, List<String>>()
        for (dir in root) {
            if (!dir.isDir || dir.path == CloudLayout.ROOT || dir.name.startsWith("_")) continue
            when (val r = list(CloudLayout.coreDir(dir.name))) {
                is DavOk -> out[dir.name] = r.value.filter { !it.isDir }.map { it.name }
                is DavFailure.NotFound -> {}
                else -> return null
            }
        }
        return out
    }

    /** The device names that have a file in `_devices/`; null when it could not be listed. */
    fun devices(list: (String) -> DavResult<List<DavEntry>>): List<String>? = when (val r = list(CloudLayout.devicesDir())) {
        is DavOk -> r.value.filter { !it.isDir && !it.name.startsWith(".") && it.name.endsWith(".json") }
            .map { it.name.removeSuffix(".json") }
        is DavFailure.NotFound -> emptyList()
        else -> null
    }
}

/**
 * P7: whether a name that has a device file belongs to another device. This install writes that file itself after its
 * first sync, so what was there is noted before (the stored [seen] answer).
 */
internal object SetupNameSeen {
    fun neverSynced(anyBase: Boolean, firstSyncDone: Boolean?, seen: Boolean?): Boolean =
        !anyBase && (seen != null || firstSyncDone != true)

    fun key(url: String, name: String): String = url + "\n" + name.lowercase(java.util.Locale.ROOT)

    fun encode(key: String, taken: Boolean): String = (if (taken) "1" else "0") + "\n" + key

    fun decode(stored: String?, key: String): Boolean? {
        if (stored == null || stored.length < 2 || stored.substring(2) != key) return null
        return stored[0] == '1'
    }
}
