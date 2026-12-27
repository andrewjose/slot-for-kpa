package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.sha256Hex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.util.TreeMap

/** An in-memory server for states: records every call, honours preconditions, has no DELETE/MOVE. */
internal class StateFakeDav(var now: Long = 10_000L) : WebDavApi {
    class Node(val bytes: ByteArray, val etag: String, val mtime: Long)

    val files = TreeMap<String, Node>()
    val dirs = HashSet<String>().apply { add("") }
    val requests = ArrayList<String>()
    var counter = 0
    var down = false
    var etagOnPut = true
    /** A stop (cancel/time cap) between the state PUT and its sidecar: every sidecar PUT fails like a cut request. */
    var failMetaPut = false
    /** Called at the start of every PUT (a test makes another device write first). */
    var beforePut: ((String) -> Unit)? = null
    /** ETags that name the content, like the save server's; false: opaque ones. */
    var shaEtags = false
    /** The ETag of what a COPY makes, when it is not that of its content. */
    var copyEtag: String? = null
    /** Called before a request is answered. */
    var beforeRequest: ((String) -> Unit)? = null
    /** Called after a folder was listed: what happens on the server while a run works with that listing. */
    var afterList: (() -> Unit)? = null
    val timeouts = ArrayList<DavTimeouts>()
    /** What the server really stores for a PUT (a broken server): identity by default. */
    var mangle: (path: String, bytes: ByteArray) -> ByteArray = { _, b -> b }

    private fun etagOf(bytes: ByteArray) = if (shaEtags) "\"sha256-${sha256Hex(bytes)}\"" else "\"e${++counter}\""

    fun seed(path: String, bytes: ByteArray) {
        var p = path.substringBeforeLast('/', "")
        while (p.isNotEmpty()) {
            dirs.add(p)
            p = p.substringBeforeLast('/', "")
        }
        files[path] = Node(bytes, etagOf(bytes), now)
    }

    private fun log(s: String): DavFailure? {
        requests.add(s)
        beforeRequest?.invoke(s)
        return if (down) DavFailure.Network("down") else null
    }

    override fun options(): DavResult<DavServerInfo> = DavOk(DavServerInfo("1", emptySet()))

    override fun propfind(path: String, depth: Int): DavResult<List<DavEntry>> {
        log("PROPFIND $path")?.let { return it }
        val p = path.trim('/')
        if (p !in dirs) return DavFailure.NotFound(p)
        val out = arrayListOf(DavEntry(p, true, -1, null, 0))
        for ((f, n) in files) if (f.substringBeforeLast('/') == p) out.add(DavEntry(f, false, n.bytes.size.toLong(), n.etag, n.mtime))
        afterList?.invoke()
        return DavOk(out)
    }

    override fun stat(path: String): DavResult<DavEntry> {
        log("STAT $path")?.let { return it }
        val n = files[path] ?: return if (path in dirs) DavOk(DavEntry(path, true, -1, null, 0)) else DavFailure.NotFound(path)
        return DavOk(DavEntry(path, false, n.bytes.size.toLong(), n.etag, n.mtime))
    }

    override fun head(path: String): DavResult<DavEntry> = stat(path)

    override fun get(path: String, maxBytes: Int): DavResult<DavFile> {
        log("GET $path")?.let { return it }
        val n = files[path] ?: return DavFailure.NotFound(path)
        if (n.bytes.size > maxBytes) return DavFailure.TooLarge(0, "big")
        return DavOk(DavFile(n.bytes.copyOf(), n.etag, n.mtime))
    }

    override fun put(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> {
        log("PUT $path $condition")?.let { return it }
        beforePut?.invoke(path)
        if (failMetaPut && path.endsWith(".meta")) return DavFailure.Network("cut")
        if (path.substringBeforeLast('/') !in dirs) return DavFailure.Conflict(path)
        val old = files[path]
        when (condition) {
            // The server takes no write without a condition (428).
            PutCondition.Unconditional -> throw AssertionError("unconditional PUT of $path")
            PutCondition.CreateOnly -> if (old != null) return DavFailure.PreconditionFailed(path)
            is PutCondition.IfMatch -> if (old == null || old.etag != condition.etag) return DavFailure.PreconditionFailed(path)
        }
        val node = mangle(path, bytes.copyOf()).let { Node(it, etagOf(it), now) }
        files[path] = node
        return DavOk(DavPutResult(if (etagOnPut) node.etag else null, old == null))
    }

    override fun mkcol(path: String): DavResult<Unit> {
        log("MKCOL $path")?.let { return it }
        if (path in dirs) return DavFailure.NotAllowed(path)
        dirs.add(path)
        return DavOk(Unit)
    }

    override fun mkdirs(path: String): DavResult<Unit> {
        val parts = path.trim('/').split('/')
        for (i in parts.indices) mkcol(parts.subList(0, i + 1).joinToString("/"))
        return DavOk(Unit)
    }

    /** 3.0.20 (E ii): only the create-only server-side copy of a replaced eject state (never Overwrite: T). */
    override fun copy(from: String, to: String, overwrite: Boolean): DavResult<Unit> {
        log("COPY $from $to")?.let { return it }
        if (overwrite) throw AssertionError("states never COPY with overwrite")
        val n = files[from] ?: return DavFailure.NotFound(from)
        if (to.substringBeforeLast('/') !in dirs) return DavFailure.Conflict(to)
        if (files.containsKey(to)) return DavFailure.PreconditionFailed(to)
        files[to] = Node(n.bytes.copyOf(), copyEtag ?: etagOf(n.bytes), now)
        return DavOk(Unit)
    }

    override fun withTimeouts(timeouts: DavTimeouts): WebDavApi {
        this.timeouts.add(timeouts)
        return this
    }

    fun text(path: String) = files[path]?.bytes?.let { String(it) }
}

/** A device: one state file and one save per game, a backup list, and markers. */
internal class FakeLocal(private val dir: File) : LocalStates {
    val states = HashMap<String, ByteArray>()
    val mtimes = HashMap<String, Long>()
    val saves = HashMap<String, ByteArray>()
    val backups = ArrayList<Pair<String, ByteArray>>()
    val markers = HashMap<String, String>()
    var matches = true
    var failInstall = false
    var failBackup = false
    var copies = 0
    var saveShaCalls = 0
    var statCalls = 0

    private fun k(g: LibraryGame) = "${g.core}/${g.saveStem}"

    /** 3.0.20 (H): the autosave's picture per game. */
    val pictures = HashMap<String, ByteArray>()

    override fun picture(game: LibraryGame): ByteArray? = pictures[k(game)]

    override fun stat(game: LibraryGame): LocalStateStat? = run { statCalls++; statNow(game) }

    /** [stat] without counting it. */
    fun statNow(game: LibraryGame): LocalStateStat? =
        states[k(game)]?.let { LocalStateStat(it.size.toLong(), mtimes[k(game)] ?: 0L) }

    override fun copyTo(game: LibraryGame, dest: File): Boolean {
        val b = states[k(game)] ?: return false
        copies++
        dest.writeBytes(b)
        return true
    }

    /** The core's extra save files ("<core>/<stem>.<ext>": .nv, .mcr, .flash, .ngf). */
    val extraFiles = HashMap<String, ByteArray>()

    /** Save files ("<core>/<stem>.<ext>") that exist but cannot be read. */
    val unreadable = HashSet<String>()

    // The glue's rule (AndroidLocalStates.saveSha): StatePairing over every save file of the core.
    override fun saveSha(game: LibraryGame): String? = StatePairing.saveSha(game.core.also { saveShaCalls++ }) { ext ->
        val id = "${k(game)}.$ext"
        if (id in unreadable) throw IOException("unreadable")
        if (ext == "srm") saves[k(game)] else extraFiles[id]
    }

    override fun stateMatchesSave(game: LibraryGame, state: LocalStateStat): Boolean = matches

    override fun install(game: LibraryGame, src: File, sha: String, save: String) {
        if (failInstall) throw IOException("disk full")
        // The glue's rule (AndroidLocalStates.install): no backup of a current state, no replace.
        StateBackupRule.backUpOrAbort(stat(game)) {
            if (failBackup) null else states[k(game)]!!.also { backups.add(k(game) to it) }.let { File(dir, "backup") }
        }
        states[k(game)] = src.readBytes()
        mtimes[k(game)] = 99_999L
        markers[k(game)] = "$sha $save"
    }
}

class CloudStatesTest {
    private val game = LibraryGame("content://roms/Zelda.gba", "Zelda.gba", "gba", "GBA", "mGBA", "Zelda")
    private val library = LibraryIndex(listOf(game))
    private val statePath = "slot-saves/_states/mGBA/Zelda.state.auto"
    private val metaPath = "$statePath.meta"
    private val work: File = Files.createTempDirectory("states").toFile()

    private class Rig(val dav: StateFakeDav, val local: FakeLocal, val states: CloudStates, val index: StateIndex, val dir: File = File("."))

    private var playing = false
    private var manual = false
    private var enabled = true
    private var firstSync = false
    private var paused = false
    private var skewed = false
    private var skewMs: Long? = null
    private var hold: String? = null
    private var holdAction: (() -> Unit)? = null

    private fun rig(dav: StateFakeDav = StateFakeDav(), device: String = "A", now: Long = 50_000L): Rig {
        val dir = Files.createTempDirectory("dev").toFile()
        val local = FakeLocal(dir)
        val index = StateIndex(File(dir, "states.tsv"), "acct")
        val states = CloudStates(dav, index, local, LocalIo.DIRECT, File(dir, "work"), { device }, "3.0.18",
            isPlaying = { playing }, enabled = { enabled }, manualMode = { manual }, savesFirstSync = { firstSync },
            clock = { now }, isPaused = { _, _ -> paused }, clockSkewed = { skewed }, clockSkewMs = { skewMs }, saveHold = { holdAction?.invoke(); hold })
        return Rig(dav, local, states, index, dir)
    }

    private fun seedRemote(dav: StateFakeDav, bytes: ByteArray, save: String, made: Long, etagOverride: String? = null) {
        dav.seed(statePath, bytes)
        val etag = etagOverride ?: dav.files[statePath]!!.etag
        dav.seed(metaPath, StateMeta(sha256Hex(bytes), bytes.size.toLong(), etag, made, "B", "3.0.18", "mGBA", save).format().toByteArray())
    }

    // -- decision table --------------------------------------------------------------------------

    private fun side(sha: String, made: Long = 0, save: String? = "S") = StateSide(sha, 10, made, save)

    @Test
    fun decisionTable() {
        val d = StateDecide
        assertEquals(StateAction.NOTHING, d.decide(null, false, null, null, "S"))
        assertEquals(StateAction.SKIP_REMOTE_UNKNOWN, d.decide(side("a"), true, null, null, "S"))
        assertEquals(StateAction.PULL, d.decide(null, true, side("r"), null, "S"))
        assertEquals(StateAction.SKIP_PAIRING, d.decide(null, true, side("r", save = "OTHER"), null, "S"))
        assertEquals(StateAction.PUSH_NEW, d.decide(side("l"), false, null, null, "S"))
        assertEquals(StateAction.SKIP_UNPAIRED_LOCAL, d.decide(side("l", save = null), false, null, null, "S"))
        assertEquals(StateAction.SKIP_UNPAIRED_LOCAL, d.decide(side("l", save = "OLD"), false, null, null, "S"))
        assertEquals(StateAction.RECORD_BASE, d.decide(side("x"), true, side("x"), null, "S"))
        assertEquals(StateAction.PULL, d.decide(side("b"), true, side("r"), "b", "S"))
        assertEquals(StateAction.PUSH, d.decide(side("l"), true, side("b"), "b", "S"))
        // 3.0.20 (S-ASK): both changed and both go with this save: the player chooses, whatever the times say
        assertEquals(StateAction.ASK, d.decide(side("l", 200), true, side("r", 100), "b", "S"))
        assertEquals(StateAction.ASK, d.decide(side("l", 100), true, side("r", 200), "b", "S"))
        assertEquals(StateAction.ASK, d.decide(side("l", 0), true, side("r", 200), null, "S")) // no base, different
        // only one goes with this save: that one is the consistent pair
        assertEquals(StateAction.PUSH, d.decide(side("l", 100), true, side("r", 200, "OTHER"), null, "S"))
        assertEquals(StateAction.PULL, d.decide(side("l", 100, "OTHER"), true, side("r", 200), "b", "S"))
        // neither: both stay
        assertEquals(StateAction.UNDECIDED, d.decide(side("l", 200, null), true, side("r", 200, "OTHER"), null, "S"))
        // unknown save on this device: nothing moves
        assertEquals(StateAction.SKIP_PAIRING, d.decide(null, true, side("r"), null, null))
    }

    @Test
    fun sizeCapsApplyBothWays() {
        val big = StateSide("x", StateLimits.MAX_STATE_BYTES + 1, 1, "S")
        assertEquals(StateAction.SKIP_TOO_BIG, StateDecide.decide(null, true, big, null, "S"))
        assertEquals(StateAction.SKIP_TOO_BIG, StateDecide.decide(big, false, null, null, "S"))
        assertEquals(64L * 1024 * 1024, StateLimits.MAX_STATE_BYTES)
        assertTrue(StateLimits.TRANSFER.totalMillis >= 60_000L)
        assertTrue(StateLimits.MAX_STATE_BYTES > DAV_MAX_BODY)
    }

    @Test
    fun namingKeepsTheCoreInThePathAndRefusesUnsafeNames() {
        assertEquals("slot-saves/_states/mGBA/Zelda.state.auto", StateLayout.file("mGBA", "Zelda"))
        assertEquals("slot-saves/_states/mGBA/Zelda.state.auto.meta", StateLayout.meta("mGBA", "Zelda"))
        assertEquals("Zelda", StateLayout.stemOf("Zelda.state.auto"))
        assertNull(StateLayout.stemOf("Zelda.state.auto.meta"))
        assertNull(StateLayout.stemOf("Zelda.srm"))
        assertTrue(StateLayout.syncable(game))
        assertFalse(StateLayout.syncable(game.copy(core = "_versions")))
        assertFalse(StateLayout.syncable(game.copy(saveStem = "../x")))
        // the saves engine never treats _states as a core folder
        assertFalse(CloudLayout.syncable(fyi.slot.konkr.saves.SaveKey.primary("_states", "Zelda")))
    }

    @Test
    fun metaRoundTripsAndRejectsJunk() {
        val m = StateMeta("a".repeat(64), 123, "\"e1\"", 5, "dev", "3.0.18", "mGBA", StateMeta.NO_SAVE)
        assertEquals(m, StateMeta.parse(m.format().toByteArray()))
        assertNull(StateMeta.parse("hello".toByteArray()))
        assertNull(StateMeta.parse(m.format().replace("sha256=" + "a".repeat(64), "sha256=zz").toByteArray()))
        assertNull(StateMeta.parse(m.format().replace("save=none", "save=maybe").toByteArray()))
        assertNull(StateMeta.parse(ByteArray(StateLimits.MAX_META_BYTES + 1) { 'a'.code.toByte() }))
    }

    @Test
    fun markerVerdicts() {
        val c = StateMarker.content("s1", "v1")
        assertEquals(StateMarker.Verdict.PAIRED, StateMarker.verdict(c, "s1", "v1"))
        assertEquals(StateMarker.Verdict.UNPAIRED, StateMarker.verdict(c, "s1", "v2"))
        assertEquals(StateMarker.Verdict.NONE, StateMarker.verdict(c, "s2", "v1"))
        assertEquals(StateMarker.Verdict.NONE, StateMarker.verdict(null, "s1", "v1"))
        assertEquals(StateMarker.Verdict.PAIRED, StateMarker.verdict(StateMarker.content("s1", StateMeta.NO_SAVE), "s1", null))
    }

    // -- engine ----------------------------------------------------------------------------------

    @Test
    fun exitPushUploadsStateAndSidecarCreateOnlyWithLongTimeouts() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        r.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        val report = r.states.eject(game, stateWritten = true)
        assertEquals(listOf("Zelda"), report.pushed)
        assertArrayEquals("STATE-A".toByteArray(), r.dav.files[statePath]!!.bytes)
        val meta = StateMeta.parse(r.dav.files[metaPath]!!.bytes)!!
        assertEquals(sha256Hex("SAVE-A".toByteArray()), meta.save)
        assertEquals(r.dav.files[statePath]!!.etag, meta.etag)
        assertEquals(50_000L, meta.madeMs)
        assertTrue(r.dav.requests.any { it.startsWith("PUT $statePath") && it.contains("CreateOnly") })
        assertTrue(r.dav.timeouts.contains(StateLimits.TRANSFER))
        assertTrue(r.dav.requests.none { it.startsWith("DELETE") || it.startsWith("MOVE") })
    }

    @Test
    fun aStopBetweenThePutAndTheSidecarIsRepairedByTheNextRun() {
        val dav = StateFakeDav()
        val r = rig(dav)
        r.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        r.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        dav.failMetaPut = true
        r.states.eject(game, stateWritten = true)
        assertNotNull(dav.files[statePath])
        assertNull(dav.files[metaPath])
        assertNotNull(r.index.pending("mGBA", "Zelda"))
        dav.failMetaPut = false
        // another device would skip it forever; this device finishes the job on its next run
        val rep = r.states.syncAll(library, automatic = false)
        assertEquals(listOf("Zelda"), rep.pushed)
        val meta = StateMeta.parse(dav.files[metaPath]!!.bytes)!!
        assertEquals(sha256Hex("STATE-A".toByteArray()), meta.sha256)
        assertEquals(dav.files[statePath]!!.etag, meta.etag)
        assertEquals(sha256Hex("SAVE-A".toByteArray()), meta.save)
        assertEquals(50_000L, meta.madeMs)
        assertNull(r.index.pending("mGBA", "Zelda"))
        assertEquals(sha256Hex("STATE-A".toByteArray()), r.index.base("mGBA", "Zelda")?.sha)
        assertEquals(0, rig(dav, "B").states.syncAll(library, automatic = false).errors.size)
    }

    @Test
    fun aRepairGivesUpWhenAnotherDeviceWroteTheSidecarFirst() {
        val dav = StateFakeDav()
        val r = rig(dav)
        r.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        r.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        dav.failMetaPut = true
        r.states.eject(game, stateWritten = true)
        dav.failMetaPut = false
        dav.beforePut = { path -> if (path == metaPath) { dav.beforePut = null; dav.seed(metaPath, "OTHER DEVICE".toByteArray()) } }
        r.states.syncAll(library, automatic = false)
        assertEquals("OTHER DEVICE", dav.text(metaPath)) // never overwritten by the repair
        assertTrue(dav.requests.none { it.startsWith("PUT $metaPath") && it.contains("IfMatch") }) // no retry with a newer etag
    }

    @Test
    fun aRepairNeverBlessesAFileThatIsNotTheRecordedContent() {
        val dav = StateFakeDav()
        val r = rig(dav)
        r.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        r.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        dav.failMetaPut = true
        r.states.eject(game, stateWritten = true)
        dav.failMetaPut = false
        dav.seed(statePath, "SOMEONE-ELSE".toByteArray()) // another device's file, same name, no sidecar yet
        val rep = r.states.syncAll(library, automatic = false)
        assertTrue(rep.pushed.isEmpty())
        assertNull(dav.files[metaPath])
        assertNull(r.index.pending("mGBA", "Zelda"))
    }

    @Test
    fun aFailureAfterAStopIsCountedNotListed() {
        val dav = StateFakeDav()
        val r = rig(dav)
        r.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        r.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        dav.down = true
        val control = RunControl()
        val rep = control.run(0) { control.cancelAll(); r.states.eject(game, stateWritten = true) }
        assertTrue(rep.errors.isEmpty())
        assertTrue(rep.problems > 0 || rep.pushed.isEmpty())
        val rep2 = r.states.eject(game, stateWritten = true) // not stopped: a failure is listed
        assertTrue(rep2.errors.isNotEmpty())
    }

    @Test
    fun exitWithoutAStateUploadsNothing() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "OLD".toByteArray()
        r.states.eject(game, stateWritten = false)
        assertTrue(r.dav.requests.isEmpty())
    }

    @Test
    fun secondExitReplacesWithIfMatchAndNoVersions() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "ONE".toByteArray()
        r.states.eject(game, true)
        val first = r.dav.files[statePath]!!.etag
        r.local.states["mGBA/Zelda"] = "TWO".toByteArray()
        r.local.mtimes["mGBA/Zelda"] = 2
        assertEquals(listOf("Zelda"), r.states.eject(game, true).pushed)
        assertTrue(r.dav.requests.any { it == "PUT $statePath IfMatch(etag=$first)" })
        assertTrue(r.dav.files.keys.none { it.contains("_versions") })
        // 3.0.20 (E ii): the replaced cloud state is kept under its content name, with its sidecar
        val kept = StateLayout.kept("mGBA", "Zelda", sha256Hex("ONE".toByteArray()))
        assertEquals("ONE", r.dav.text(kept))
        assertTrue(r.dav.files.containsKey(kept + StateLayout.META_SUFFIX))
        assertEquals("TWO", r.dav.text(statePath))
        // and the kept name is never taken for a live state
        assertNull(StateLayout.stemOf(kept.substringAfterLast('/')))
        assertNull(ManualLayout.shaPrefixOf("Zelda", kept.substringAfterLast('/')))
    }

    @Test
    fun e1AHeldSaveKeepsTheEjectStateOnThisDevice() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "ONE".toByteArray()
        hold = "the save needs your choice first (CHOOSE SAVES)"
        val report = r.states.eject(game, true)
        assertTrue(report.pushed.isEmpty())
        assertTrue(report.skipped.single().contains("state not uploaded"))
        assertNull(r.dav.text(statePath))
        hold = null
        assertEquals(listOf("Zelda"), r.states.syncAll(library, automatic = false).pushed)
    }

    @Test
    fun anotherDeviceTakesTheStateWithTheSaveAndKeepsItsOwnAsBackup() {
        val dav = StateFakeDav()
        val a = rig(dav, "A", now = 50_000L)
        a.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        a.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        a.states.eject(game, true)
        val b = rig(dav, "B", now = 60_000L)
        b.local.states["mGBA/Zelda"] = "STATE-B-OLD".toByteArray()
        b.local.mtimes["mGBA/Zelda"] = 10_000L
        b.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray() // the save sync already brought A's save
        // S-ASK: B's own (never synced) state differs: asked, then the player takes the cloud's
        assertEquals(listOf("Zelda"), b.states.syncAll(library, automatic = true).asked)
        assertEquals(CloudStates.StateResolve.Done, b.states.resolveQuestion(game, b.states.questions().single(), keepCloud = true))
        assertArrayEquals("STATE-A".toByteArray(), b.local.states["mGBA/Zelda"])
        assertArrayEquals("STATE-B-OLD".toByteArray(), b.local.backups.single().second)
        assertEquals("${sha256Hex("STATE-A".toByteArray())} ${sha256Hex("SAVE-A".toByteArray())}", b.local.markers["mGBA/Zelda"])
        // and the next sync is quiet
        val again = b.states.syncAll(library, automatic = true)
        assertTrue(again.pushed.isEmpty() && again.pulled.isEmpty())
    }

    @Test
    fun aCloudStateForAnotherSaveIsNeverTaken() {
        val r = rig()
        seedRemote(r.dav, "S".toByteArray(), sha256Hex("THEIR-SAVE".toByteArray()), 100)
        r.local.saves["mGBA/Zelda"] = "MY-SAVE".toByteArray()
        val report = r.states.syncAll(library, true)
        assertTrue(report.pulled.isEmpty())
        assertEquals(1, report.skipped.size)
        assertTrue(r.local.states.isEmpty())
    }

    @Test
    fun aNewerLocalStateIsNeverReplaced() {
        val r = rig()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        seedRemote(r.dav, "CLOUD".toByteArray(), sha256Hex("SAVE".toByteArray()), made = 100)
        r.local.states["mGBA/Zelda"] = "MINE".toByteArray()
        r.local.mtimes["mGBA/Zelda"] = 500
        val report = r.states.syncAll(library, true)
        assertTrue(report.pulled.isEmpty())
        assertArrayEquals("MINE".toByteArray(), r.local.states["mGBA/Zelda"])
        assertTrue(report.pushed.isEmpty()) // 3.0.20: never newest-wins; both go with this save, so it asks
        assertEquals(listOf("Zelda"), report.asked)
    }

    @Test
    fun anInconsistentSidecarIsSkipped() {
        val r = rig()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        seedRemote(r.dav, "CLOUD".toByteArray(), sha256Hex("SAVE".toByteArray()), 100, etagOverride = "\"stale\"")
        val report = r.states.syncAll(library, true)
        assertTrue(report.pulled.isEmpty())
        assertTrue(report.skipped.single().contains("being written"))
    }

    @Test
    fun aDownloadThatDoesNotMatchTheSidecarIsDropped() {
        val r = rig()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        seedRemote(r.dav, "CLOUD".toByteArray(), sha256Hex("SAVE".toByteArray()), 100)
        // the file changes between the stat and the GET, keeping the ETag (a broken server)
        val etag = r.dav.files[statePath]!!.etag
        val metaBytes = r.dav.files[metaPath]!!.bytes
        r.dav.files[metaPath] = StateFakeDav.Node(String(metaBytes).replace(sha256Hex("CLOUD".toByteArray()), "b".repeat(64)).toByteArray(), "\"m\"", 1)
        val report = r.states.syncAll(library, true)
        assertTrue(report.pulled.isEmpty())
        assertTrue(r.local.states.isEmpty())
        assertEquals(etag, r.dav.files[statePath]!!.etag)
    }

    @Test
    fun manualModeAutomaticCallsDoNothingButSyncNowWorks() {
        val r = rig()
        manual = true
        r.local.states["mGBA/Zelda"] = "S".toByteArray()
        r.states.noteEject(game, stateWritten = true) // noted in every mode
        assertEquals("manual sync mode", r.states.eject(game, true, automatic = true).notRun)
        assertEquals("manual sync mode", r.states.syncAll(library, automatic = true).notRun)
        assertTrue(r.dav.requests.isEmpty())
        val now = r.states.syncAll(library, automatic = false)
        assertNull(now.notRun)
        assertEquals(listOf("Zelda"), now.pushed)
    }

    @Test
    fun nothingBeforeTheFirstSaveSyncOrWhenOff() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "S".toByteArray()
        firstSync = true
        assertNotNull(r.states.syncAll(library, false).notRun)
        firstSync = false
        enabled = false
        assertNotNull(r.states.eject(game, true).notRun)
        assertTrue(r.dav.requests.isEmpty())
    }

    @Test
    fun aStateOfUnknownPairingIsNotUploaded() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "OLD".toByteArray() // no eject noted it: its file time (matches) proves nothing
        r.local.saves["mGBA/Zelda"] = "NEW-SAVE".toByteArray()
        val report = r.states.syncAll(library, true)
        assertTrue(report.pushed.isEmpty())
        assertFalse(r.dav.files.containsKey(statePath))
    }

    @Test
    fun whilePlayingADownloadWaitsAndIsOfferedAtTheNextLaunch() {
        val r = rig()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        seedRemote(r.dav, "CLOUD".toByteArray(), sha256Hex("SAVE".toByteArray()), 100)
        r.states.prefetch(game)
        assertTrue(r.local.states.isEmpty()) // nothing put in place
        r.dav.down = true
        val offer = r.states.launchCheck(game, network = false, deadlineNanos = System.nanoTime() + 2_000_000_000L)
        assertNotNull(offer)
        assertTrue(offer!!.downloaded)
        assertTrue(r.states.acceptOffer(offer))
        assertArrayEquals("CLOUD".toByteArray(), r.local.states["mGBA/Zelda"])
    }

    @Test
    fun launchCheckOnlyStatsAndReadsTheSidecarNeverTheState() {
        val r = rig()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        seedRemote(r.dav, "CLOUD".toByteArray(), sha256Hex("SAVE".toByteArray()), 100)
        val offer = r.states.launchCheck(game, network = true, deadlineNanos = System.nanoTime() + 2_000_000_000L)
        assertNotNull(offer)
        assertFalse(offer!!.downloaded)
        assertTrue(r.dav.requests.none { it == "GET $statePath" })
        assertTrue(r.dav.timeouts.all { it.totalMillis <= 2_000L })
        // no time left: no network at all
        r.dav.requests.clear()
        assertNull(r.states.launchCheck(game, network = true, deadlineNanos = System.nanoTime()))
        assertTrue(r.dav.requests.isEmpty())
    }

    @Test
    fun aDeclinedCloudStateIsNotOfferedOrTakenAgain() {
        val r = rig()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        seedRemote(r.dav, "CLOUD".toByteArray(), sha256Hex("SAVE".toByteArray()), 100)
        val offer = r.states.launchCheck(game, true, System.nanoTime() + 2_000_000_000L)!!
        r.states.declineOffer(offer)
        assertNull(r.states.launchCheck(game, true, System.nanoTime() + 2_000_000_000L))
        assertTrue(r.states.syncAll(library, true).pulled.isEmpty())
    }

    @Test
    fun aFailedInstallKeepsTheLocalStateAndReports() {
        val r = rig()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        r.local.failInstall = true
        seedRemote(r.dav, "CLOUD".toByteArray(), sha256Hex("SAVE".toByteArray()), 100)
        val report = r.states.syncAll(library, true)
        assertTrue(report.pulled.isEmpty())
        assertEquals(1, report.errors.size)
        assertNull(r.index.base("mGBA", "Zelda"))
    }

    @Test
    fun pairingHashKeepsTheOldSrmValueAndCoversEveryExtraSaveFile() {
        val srm = "SRAM".toByteArray()
        // Cores with only .srm: exactly the old value (sidecars and markers already written match).
        for (core in listOf("mGBA", "Snes9x", "gpSP")) {
            assertEquals(listOf("srm"), StatePairing.exts(core))
            assertEquals(sha256Hex(srm), StatePairing.combine(core, mapOf("srm" to srm)))
            assertEquals(sha256Hex(srm), StatePairing.combine(core, mapOf("srm" to srm, "rtc" to byteArrayOf(9), "nv" to byteArrayOf(1))))
            assertEquals(StateMeta.NO_SAVE, StatePairing.combine(core, mapOf("srm" to null)))
            assertEquals(StateMeta.NO_SAVE, StatePairing.combine(core, mapOf("srm" to ByteArray(0))))
        }
        // Cores with extra files: sorted by extension, .rtc never.
        assertEquals(listOf("mcr", "nv", "srm"), StatePairing.exts("Geolith"))
        assertEquals(listOf("flash", "srm"), StatePairing.exts("Beetle NeoPop"))
        assertEquals(listOf("ngf", "srm"), StatePairing.exts("RACE"))
        val nv = "NVRAM".toByteArray()
        val card = "CARD".toByteArray()
        val all = StatePairing.combine("Geolith", mapOf("srm" to srm, "nv" to nv, "mcr" to card))
        // the documented formula
        val text = "slot-save-set 1\nmcr=${sha256Hex(card)}\nnv=${sha256Hex(nv)}\nsrm=${sha256Hex(srm)}\n"
        assertEquals(sha256Hex(text.toByteArray()), all)
        assertTrue(StateMeta.isSha(all))
        // stable whatever the map order; the .rtc does not count
        assertEquals(all, StatePairing.combine("Geolith", linkedMapOf("mcr" to card, "rtc" to byteArrayOf(5), "nv" to nv, "srm" to srm)))
        // any one file changing changes it
        assertNotEquals(all, StatePairing.combine("Geolith", mapOf("srm" to srm, "nv" to "NVRAM2".toByteArray(), "mcr" to card)))
        assertNotEquals(all, StatePairing.combine("Geolith", mapOf("srm" to srm, "nv" to nv)))
        // only the extra file: still a save (the NeoPop flash is the whole save)
        val flashOnly = StatePairing.combine("Beetle NeoPop", mapOf("flash" to "F".toByteArray()))
        assertTrue(StateMeta.isSha(flashOnly))
        assertNotEquals(flashOnly, StatePairing.combine("Beetle NeoPop", mapOf("flash" to "G".toByteArray())))
        assertEquals(StateMeta.NO_SAVE, StatePairing.combine("RACE", mapOf("srm" to null, "ngf" to ByteArray(0))))
        // a file that cannot be read: unknown, never a hash
        assertNull(StatePairing.saveSha("Geolith") { ext -> if (ext == "nv") throw IOException("SAF") else srm })
        assertEquals(sha256Hex(srm), StatePairing.saveSha("mGBA") { srm })
        // the launch marker: unreadable is never PAIRED
        val c = StateMarker.content("s1", all)
        assertEquals(StateMarker.Verdict.PAIRED, StateMarker.verdict(c, "s1", all))
        assertEquals(StateMarker.Verdict.UNPAIRED, StateMarker.verdict(c, "s1", StatePairing.UNREADABLE))
        assertEquals(StateMarker.Verdict.UNPAIRED, StateMarker.verdict(StateMarker.content("s1", StateMeta.NO_SAVE), "s1", StatePairing.UNREADABLE))
        assertEquals(StateMarker.Verdict.UNPAIRED, StateMarker.verdict(c, "s1", sha256Hex(srm))) // the old .srm-only value
    }

    @Test
    fun aGeolithStateIsOnlyTakenWithTheSameNvramAndMemoryCard() {
        val kof = LibraryGame("content://roms/kof98.zip", "kof98.zip", "zip", "NEOGEO", "Geolith", "kof98")
        val lib = LibraryIndex(listOf(kof))
        val path = "slot-saves/_states/Geolith/kof98.state.auto"
        val dav = StateFakeDav()
        // Device A ejects: its state goes with its srm + nv + mcr.
        val a = rig(dav, "A", now = 50_000L)
        a.local.saves["Geolith/kof98"] = "SRAM".toByteArray()
        a.local.extraFiles["Geolith/kof98.nv"] = "NV-A".toByteArray()
        a.local.extraFiles["Geolith/kof98.mcr"] = "CARD".toByteArray()
        a.local.states["Geolith/kof98"] = "STATE-A".toByteArray()
        assertEquals(listOf("kof98"), a.states.eject(kof, true).pushed)
        val meta = StateMeta.parse(dav.files["$path.meta"]!!.bytes)!!
        assertEquals(a.local.saveSha(kof), meta.save)
        assertNotEquals(sha256Hex("SRAM".toByteArray()), meta.save) // not the .srm alone
        // Device B: same .srm, but its NVRAM is another one: the state is NOT taken (it would
        // roll B's NVRAM back on the next eject).
        val b = rig(dav, "B", now = 60_000L)
        b.local.saves["Geolith/kof98"] = "SRAM".toByteArray()
        b.local.extraFiles["Geolith/kof98.nv"] = "NV-B".toByteArray()
        b.local.extraFiles["Geolith/kof98.mcr"] = "CARD".toByteArray()
        val r1 = b.states.syncAll(lib, true)
        assertTrue(r1.pulled.isEmpty())
        assertTrue(r1.skipped.toString(), r1.skipped.isNotEmpty())
        assertNull(b.local.states["Geolith/kof98"])
        assertNull(b.states.launchCheck(kof, network = true, deadlineNanos = Long.MAX_VALUE))
        // A save file B cannot read: unknown, never paired.
        b.local.extraFiles["Geolith/kof98.nv"] = "NV-A".toByteArray()
        b.local.unreadable.add("Geolith/kof98.mcr")
        assertNull(b.local.saveSha(kof))
        assertTrue(b.states.syncAll(lib, true).pulled.isEmpty())
        assertNull(b.local.states["Geolith/kof98"])
        // Same files as A: taken.
        b.local.unreadable.clear()
        assertEquals(listOf("kof98"), b.states.syncAll(lib, true).pulled)
        assertEquals("STATE-A", String(b.local.states["Geolith/kof98"]!!))
        assertEquals("${sha256Hex("STATE-A".toByteArray())} ${meta.save}", b.local.markers["Geolith/kof98"])
    }

    @Test
    fun aGamesBackupsAreNotThoseOfAGameWhoseNameBeginsTheSame() {
        val ms = 1_800_000_000_000L
        for (stem in listOf("Super Mario Bros", "Super Mario Bros. 3", "Super Mario Bros.", "Zelda (U) [!]")) for (why in listOf("before-cloud", "undone-cloud")) {
            assertTrue(stem, StateBackupRule.isOf(stem, StateBackupRule.name(stem, ms, why)))
        }
        for (longer in listOf("Super Mario Bros. 3", "Super Mario Bros.", "Super Mario Bros.3", "Super Mario Bros. 1985-x")) {
            assertFalse(longer, StateBackupRule.isOf("Super Mario Bros", StateBackupRule.name(longer, ms, "before-cloud")))
        }
        assertFalse(StateBackupRule.isOf("Super Mario Bros", "Super Mario Bros.state.auto"))
    }

    @Test
    fun noBackupOfTheCurrentStateMeansNothingIsReplaced() {
        // The pure rule.
        val tmp = File(work, "b").apply { writeBytes(byteArrayOf(1)) }
        assertNull(StateBackupRule.backUpOrAbort(null) { throw AssertionError("no current state: no copy") })
        assertEquals(tmp, StateBackupRule.backUpOrAbort(LocalStateStat(5, 1)) { tmp })
        for (failing in listOf<() -> File?>({ null }, { throw IOException("disk full") })) {
            try {
                StateBackupRule.backUpOrAbort(LocalStateStat(5, 1), failing)
                fail("a current state without a backup must abort")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("nothing replaced"))
            }
        }
        // Through the engine with a fake device whose backup fails: the state stays, no base, no pair.
        val r = rig()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        r.local.states["mGBA/Zelda"] = "MINE".toByteArray()
        r.local.mtimes["mGBA/Zelda"] = 1L
        val old = StateIndex.Pair(sha256Hex("MINE".toByteArray()), sha256Hex("OLDER-SAVE".toByteArray()), 1L)
        r.index.setPair("mGBA", "Zelda", old)
        r.local.failBackup = true
        seedRemote(r.dav, "CLOUD".toByteArray(), sha256Hex("SAVE".toByteArray()), 100)
        val report = r.states.syncAll(library, true)
        assertTrue(report.pulled.isEmpty())
        assertEquals(report.errors.toString(), 1, report.errors.size)
        assertEquals("MINE", String(r.local.states["mGBA/Zelda"]!!))
        assertTrue(r.local.markers.isEmpty())
        assertNull(r.index.base("mGBA", "Zelda"))
        assertEquals(old, r.index.pair("mGBA", "Zelda"))
        // With the backup working the same pull goes through and keeps the old state.
        r.local.failBackup = false
        assertEquals(listOf("Zelda"), r.states.syncAll(library, true).pulled)
        assertEquals("MINE", String(r.local.backups.single().second))
    }

    @Test
    fun anUndoneStateIsNeitherUploadedNorReplacedAgain() {
        val dav = StateFakeDav()
        val a = rig(dav, "A", now = 50_000L)
        a.local.states["mGBA/Zelda"] = "CLOUD".toByteArray()
        a.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        a.states.eject(game, true)
        val b = rig(dav, "B", now = 60_000L)
        b.local.states["mGBA/Zelda"] = "MINE".toByteArray()
        b.local.mtimes["mGBA/Zelda"] = 1L
        b.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        // S-ASK: never synced and different, both with this save: asked; the player takes the cloud's
        assertEquals(listOf("Zelda"), b.states.syncAll(library, true).asked)
        assertEquals(CloudStates.StateResolve.Done, b.states.resolveQuestion(game, b.states.questions().single(), keepCloud = true))
        // the player puts the previous state back (the glue writes it, then tells the engine)
        b.local.states["mGBA/Zelda"] = b.local.backups.last().second
        b.local.mtimes["mGBA/Zelda"] = 70_000L
        b.states.noteUndone(game, sha256Hex("MINE".toByteArray()))
        val after = b.states.syncAll(library, true)
        assertTrue(after.pushed.isEmpty() && after.pulled.isEmpty())
        assertArrayEquals("MINE".toByteArray(), b.local.states["mGBA/Zelda"])
        assertArrayEquals("CLOUD".toByteArray(), dav.files[statePath]!!.bytes)
    }

    @Test
    fun aRacedUploadIsLeftForTheNextSync() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "S".toByteArray()
        r.local.saves["mGBA/Zelda"] = "V".toByteArray()
        // another device creates the state between our stat and our PUT
        val inner = r.dav
        val racing = object : WebDavApi by inner {
            override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
            override fun putFile(path: String, src: File, condition: PutCondition): DavResult<DavPutResult> {
                if (path == statePath && !inner.files.containsKey(path)) inner.seed(path, "OTHER".toByteArray())
                return inner.putFile(path, src, condition)
            }
        }
        val dir = Files.createTempDirectory("race").toFile()
        val states = CloudStates(racing, StateIndex(null, "a"), r.local, LocalIo.DIRECT, dir, { "A" }, "v",
            { false }, { true })
        val report = states.eject(game, true)
        assertTrue(report.pushed.isEmpty())
        assertArrayEquals("OTHER".toByteArray(), inner.files[statePath]!!.bytes)
    }

    @Test
    fun theIndexBelongsToOneAccount() {
        val f = File(work, "idx.tsv")
        StateIndex(f, "one").setBase("mGBA", "Zelda", StateIndex.Base("x", "\"e\""))
        assertEquals("x", StateIndex(f, "one").base("mGBA", "Zelda")?.sha)
        assertNull(StateIndex(f, "two").base("mGBA", "Zelda"))
        assertEquals("https://h|u", StateIndex.accountKey("https://h/", " u "))
    }

    @Test
    fun firstSyncPlanCounts() {
        val r = rig()
        val other = LibraryGame("content://roms/Metroid.gba", "Metroid.gba", "gba", "GBA", "mGBA", "Metroid")
        val third = LibraryGame("content://roms/Kirby.gba", "Kirby.gba", "gba", "GBA", "mGBA", "Kirby")
        r.dav.seed("slot-saves/_states/mGBA/Zelda.state.auto", "x".toByteArray())
        r.dav.seed("slot-saves/_states/mGBA/Metroid.state.auto", "y".toByteArray())
        r.local.states["mGBA/Metroid"] = "y".toByteArray()
        r.local.states["mGBA/Kirby"] = "z".toByteArray()
        val plan = r.states.plan(LibraryIndex(listOf(game, other, third)))
        assertEquals(StatePlan(1, 1, 1), plan)
        assertTrue(plan.message().contains("1 only on the server"))
    }

    // -- streaming transport -------------------------------------------------------------------

    @Test
    fun miniHttpStreamsLargeBodiesBothWays() {
        val payload = ByteArray(6 * 1024 * 1024) { (it * 31).toByte() }
        RawServer { req, socket ->
            val out = socket.getOutputStream()
            if (req.requestLine.startsWith("PUT")) {
                val ok = req.body.contentEquals(payload) && req.header("Content-Length") == payload.size.toString()
                out.write("HTTP/1.1 ${if (ok) 201 else 400} X\r\nETag: \"e9\"\r\nContent-Length: 0\r\n\r\n".toByteArray())
            } else {
                out.write("HTTP/1.1 200 OK\r\nETag: \"e9\"\r\nContent-Length: ${payload.size}\r\n\r\n".toByteArray())
                out.write(payload)
            }
        }.use { server ->
            val client = WebDavClient("http://127.0.0.1:${server.port}/", "u", "p")
                .withTimeouts(StateLimits.TRANSFER)
            val src = File(work, "up.bin").apply { writeBytes(payload) }
            val put = client.putFile("slot-saves/_states/mGBA/Big.state.auto", src, PutCondition.CreateOnly)
            assertTrue(put.toString(), put is DavOk)
            val dest = File(work, "down.bin")
            val got = client.getToFile("slot-saves/_states/mGBA/Big.state.auto", dest, StateLimits.MAX_STATE_BYTES)
            assertTrue(got.toString(), got is DavOk)
            assertEquals("\"e9\"", (got as DavOk).value.etag)
            assertArrayEquals(payload, dest.readBytes())
            // over the cap: refused and nothing left behind
            val small = client.getToFile("slot-saves/_states/mGBA/Big.state.auto", dest, 1024)
            assertTrue(small is DavFailure.TooLarge)
            assertFalse(dest.exists())
        }
    }

    @Test
    fun streamingResponseReaderHandlesChunkedAndErrors() {
        val sink = ByteArrayOutputStream()
        val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n"
        val r = MiniHttp.readResponseStreaming(chunked.byteInputStream(), "GET", 1024, sink, 100)
        assertEquals(200, r.status)
        assertEquals("abcde", sink.toString())
        val err = "HTTP/1.1 412 No\r\nContent-Length: 2\r\n\r\nno"
        val sink2 = ByteArrayOutputStream()
        val e = MiniHttp.readResponseStreaming(err.byteInputStream(), "GET", 1024, sink2, 100)
        assertEquals(412, e.status)
        assertEquals(0, sink2.size())
        try {
            MiniHttp.readResponseStreaming("HTTP/1.1 200 OK\r\nContent-Length: 500\r\n\r\n".byteInputStream(), "GET", 1024, ByteArrayOutputStream(), 100)
            throw AssertionError("expected too large")
        } catch (expected: HttpBodyTooLargeException) {
        }
    }

    @Test
    fun webDavApiHasNoDeleteOrMove() {
        val names = WebDavApi::class.java.methods.map { it.name.lowercase() }
        assertTrue(names.none { it.contains("delete") || it.contains("move") })
        assertTrue(URI("x").toString().isNotEmpty())
    }

    // -- 3.0.18 safeguards ------------------------------------------------------------------------

    @Test
    fun g1g4DecisionTableAdditions() {
        val d = StateDecide
        // G4 / 3.0.20: both changed is never decided by time (it asks), clock or not
        assertEquals(StateAction.ASK, d.decide(side("l", 200), true, side("r", 100), "b", "S", clockSkewed = true))
        assertEquals(StateAction.ASK, d.decide(side("l", 100), true, side("r", 200), "b", "S", clockSkewed = true))
        // one-sided changes still move
        assertEquals(StateAction.PULL, d.decide(side("b"), true, side("r"), "b", "S", clockSkewed = true))
        // G1: a tiny state never replaces a real one, either way
        val real = StateSide("l", 4096, 100, "S")
        val tiny = StateSide("r", 100, 200, "S")
        assertEquals(StateAction.SKIP_SMALLER, d.decide(real.copy(sha = "b"), true, tiny, "b", "S"))
        assertEquals(StateAction.SKIP_SMALLER, d.decide(tiny.copy(sha = "l"), true, real.copy(sha = "b"), "b", "S"))
        // a smaller but real state is fine (compressed states vary)
        assertEquals(StateAction.PULL, d.decide(real.copy(sha = "b"), true, StateSide("r", 1500, 200, "S"), "b", "S"))
        // nothing to replace: a new tiny state is not "shrinking"
        assertEquals(StateAction.PULL, d.decide(null, true, tiny, null, "S"))
    }

    @Test
    fun g5APausedGameMovesNoStateAnywhere() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        r.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        seedRemote(r.dav, "STATE-R".toByteArray(), sha256Hex("SAVE-A".toByteArray()), 99_000L)
        r.dav.requests.clear()
        paused = true
        val exit = r.states.eject(game, stateWritten = true)
        assertEquals(listOf("Zelda"), exit.paused)
        assertNotNull(exit.notRun)
        val all = r.states.syncAll(library, automatic = false)
        assertEquals(listOf("Zelda"), all.paused)
        assertTrue(all.summary().contains("1 paused"))
        assertNull(r.states.launchCheck(game, network = true, deadlineNanos = System.nanoTime() + 2_000_000_000L))
        r.states.prefetch(game)
        assertTrue(r.dav.requests.toString(), r.dav.requests.isEmpty())
        assertArrayEquals("STATE-A".toByteArray(), r.local.states["mGBA/Zelda"])
        paused = false
        assertTrue(r.states.syncAll(library, automatic = false).paused.isEmpty())
        assertTrue(r.dav.requests.any { it == "STAT $statePath" }) // looked at again once resumed
    }

    @Test
    fun g3AStateUploadIsCheckedByPropfindAndAMismatchRecordsNothing() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        r.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        val ok = r.states.eject(game, stateWritten = true)
        assertEquals(listOf("Zelda"), ok.pushed)
        // checked by a STAT after the PUT, never by a GET of the state itself; the sidecar is read back
        val put = r.dav.requests.indexOfFirst { it.startsWith("PUT $statePath ") }
        val stat = r.dav.requests.indexOfLast { it == "STAT $statePath" }
        assertTrue(r.dav.requests.toString(), put in 0 until stat)
        assertTrue(r.dav.requests.none { it == "GET $statePath" })
        assertTrue(r.dav.requests.any { it == "GET $metaPath" })
        // a server that stores something else: error, no sidecar update, no base
        val bad = rig()
        bad.dav.mangle = { path, bytes -> if (path == statePath) "CUT".toByteArray() else bytes }
        bad.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        bad.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        val report = bad.states.eject(game, stateWritten = true)
        assertTrue(report.pushed.isEmpty())
        assertTrue(report.errors.toString(), report.errors.single().contains("not recorded"))
        assertNull(bad.dav.files[metaPath])
        assertNull(bad.index.base("mGBA", "Zelda"))
        // a sidecar that does not read back as written: error, no base
        val badMeta = rig()
        badMeta.dav.mangle = { path, bytes -> if (path == metaPath) "slot-state-meta 1\n".toByteArray() else bytes }
        badMeta.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        badMeta.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        val r2 = badMeta.states.eject(game, stateWritten = true)
        assertTrue(r2.errors.toString(), r2.errors.single().contains("read back"))
        assertNull(badMeta.index.base("mGBA", "Zelda"))
    }

    @Test
    fun g4ASkewedClockLeavesBothChangedStatesAlone() {
        val dav = StateFakeDav()
        val a = rig(dav, "A", now = 50_000L)
        a.local.states["mGBA/Zelda"] = "STATE-A".toByteArray()
        a.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        a.states.eject(game, true)
        val b = rig(dav, "B", now = 90_000L)
        b.local.states["mGBA/Zelda"] = "STATE-B".toByteArray()
        b.local.mtimes["mGBA/Zelda"] = 80_000L // newer than A's 50_000 by the clock
        b.local.saves["mGBA/Zelda"] = "SAVE-A".toByteArray()
        skewed = true
        val report = b.states.syncAll(library, automatic = false)
        assertTrue(report.pushed.isEmpty() && report.pulled.isEmpty())
        assertEquals(listOf("Zelda"), report.asked) // 3.0.20: both changed always asks (no time compare at all)
        assertEquals("STATE-A", dav.text(statePath))
    }

    @Test
    fun h1ThePictureGoesUpCreateOnlyAndPairsTheCloudCard() {
        val r = rig()
        r.local.states["mGBA/Zelda"] = "ONE".toByteArray()
        r.local.saves["mGBA/Zelda"] = "SAVE-1".toByteArray()
        r.local.pictures["mGBA/Zelda"] = "PNG1".toByteArray()
        assertEquals(listOf("Zelda"), r.states.eject(game, true).pushed)
        val pic = StateLayout.picture("mGBA", "Zelda", sha256Hex("ONE".toByteArray()))
        assertEquals("PNG1", r.dav.text(pic))
        assertTrue(r.dav.requests.any { it == "PUT $pic CreateOnly" || it.startsWith("PUT $pic") && it.contains("CreateOnly") })
        // the cloud card: the state goes with save SAVE-1, so its picture and device are shown
        val info = r.states.cloudCopyInfo(game, sha256Hex("SAVE-1".toByteArray()))
        assertEquals("A", info.device)
        assertEquals("PNG1", String(info.picture!!))
        // another save: no picture (it would show the wrong moment)
        val other = r.states.cloudCopyInfo(game, sha256Hex("SAVE-2".toByteArray()))
        assertNull(other.picture)
        assertNull(other.device)
    }

    @Test
    fun s2AStateDecidedWithAnOldSaveIsNotPushedWhenTheSavePushChangedIt() {
        val dav = StateFakeDav()
        // Odin: save Y with state S_O in the cloud
        val odin = rig(dav, "Odin", now = 50_000L)
        odin.local.states["mGBA/Zelda"] = "S_O".toByteArray()
        odin.local.saves["mGBA/Zelda"] = "Y".toByteArray()
        odin.states.eject(game, true)
        // KPA: its own newer state with save X; the save push (inside the hold) pulls Y
        val kpa = rig(dav, "KPA", now = 90_000L)
        kpa.local.states["mGBA/Zelda"] = "S_K".toByteArray()
        kpa.local.saves["mGBA/Zelda"] = "X".toByteArray()
        holdAction = { kpa.local.saves["mGBA/Zelda"] = "Y".toByteArray() }
        val report = kpa.states.eject(game, true)
        assertTrue(report.pushed.isEmpty())
        assertTrue(report.skipped.toString(), report.skipped.any { it.contains("the save changed during this sync") })
        assertEquals("S_O", dav.text(statePath))
    }

    // -- 3.0.20 S-ASK: both changed eject states ask ------------------------------------------------

    /** Odin and KPA both synced S0 with save Y, then each made its own eject state with that save. */
    private fun bothChanged(): kotlin.Triple<StateFakeDav, Rig, Rig> {
        val dav = StateFakeDav()
        val odin = rig(dav, "Odin", now = 50_000L)
        odin.local.states["mGBA/Zelda"] = "S0".toByteArray()
        odin.local.saves["mGBA/Zelda"] = "Y".toByteArray()
        odin.states.eject(game, true)
        val kpa = rig(dav, "KPA", now = 60_000L)
        kpa.local.saves["mGBA/Zelda"] = "Y".toByteArray()
        kpa.states.syncAll(library, automatic = true) // pulls S0: base S0 on both
        assertArrayEquals("S0".toByteArray(), kpa.local.states["mGBA/Zelda"])
        odin.local.states["mGBA/Zelda"] = "S_ODIN".toByteArray()
        odin.local.mtimes["mGBA/Zelda"] = 70_000L
        assertEquals(listOf("Zelda"), odin.states.eject(game, true).pushed)
        kpa.local.states["mGBA/Zelda"] = "S_KPA".toByteArray()
        kpa.local.mtimes["mGBA/Zelda"] = 80_000L // newer by time: must still not win
        return kotlin.Triple(dav, odin, kpa)
    }

    @Test
    fun sa1BothChangedEjectStatesAskPersistAndUploadNothing() {
        val (dav, _, kpa) = bothChanged()
        val r = kpa.states.eject(game, true)
        assertTrue(r.pushed.isEmpty() && r.pulled.isEmpty())
        assertEquals(listOf("Zelda"), r.asked)
        assertEquals("S_ODIN", dav.text(statePath))
        val q = kpa.states.questions().single()
        assertEquals(sha256Hex("S_KPA".toByteArray()), q.localSha)
        assertEquals(sha256Hex("S_ODIN".toByteArray()), q.remoteSha)
        assertEquals("Odin", q.remoteDevice)
        // survives a restart (the index file)
        val reopened = StateIndex(File(kpa.dir, "states.tsv"), "acct")
        assertEquals(q, reopened.questions().single())
        // a sync while it is open moves nothing, and the launch offers nothing
        assertTrue(kpa.states.syncAll(library, automatic = false).let { it.pushed.isEmpty() && it.pulled.isEmpty() })
        assertNull(kpa.states.launchCheck(game, network = true, deadlineNanos = System.nanoTime() + 2_000_000_000L))
        kpa.states.prefetch(game)
        assertArrayEquals("S_KPA".toByteArray(), kpa.local.states["mGBA/Zelda"])
    }

    @Test
    fun sa2KeepThisDeviceUploadsAndKeepsTheCloudsAsAKeptCopy() {
        val (dav, _, kpa) = bothChanged()
        kpa.states.eject(game, true)
        val q = kpa.states.questions().single()
        assertEquals(CloudStates.StateResolve.Done, kpa.states.resolveQuestion(game, q, keepCloud = false))
        assertEquals("S_KPA", dav.text(statePath))
        assertEquals("S_ODIN", dav.text(StateLayout.kept("mGBA", "Zelda", sha256Hex("S_ODIN".toByteArray()))))
        assertTrue(kpa.states.questions().isEmpty())
    }

    @Test
    fun sa3KeepCloudInstallsItAndKeepsThisDevicesInTheBackups() {
        val (dav, _, kpa) = bothChanged()
        kpa.states.eject(game, true)
        assertEquals(CloudStates.StateResolve.Done, kpa.states.resolveQuestion(game, kpa.states.questions().single(), keepCloud = true))
        assertArrayEquals("S_ODIN".toByteArray(), kpa.local.states["mGBA/Zelda"])
        assertArrayEquals("S_KPA".toByteArray(), kpa.local.backups.last().second)
        assertEquals("S_ODIN", dav.text(statePath))
        assertTrue(kpa.states.questions().isEmpty())
        assertTrue(kpa.states.syncAll(library, automatic = false).let { it.asked.isEmpty() && it.pushed.isEmpty() })
    }

    @Test
    fun sa4OneSideChangedDoesNotAskAndAStaleQuestionCloses() {
        val (dav, odin, kpa) = bothChanged()
        kpa.states.eject(game, true)
        val q = kpa.states.questions().single()
        // KPA's state goes back to what the cloud has: same content = recorded, question closed
        kpa.local.states["mGBA/Zelda"] = "S_ODIN".toByteArray()
        kpa.local.mtimes["mGBA/Zelda"] = 90_000L
        val r = kpa.states.syncAll(library, automatic = false)
        assertTrue(r.asked.isEmpty())
        assertTrue(kpa.states.questions().isEmpty())
        assertEquals(CloudStates.StateResolve.Stale, kpa.states.resolveQuestion(game, q, keepCloud = false))
        assertEquals("S_ODIN", dav.text(statePath))
        // only Odin changes from here: a plain push, no question
        odin.local.states["mGBA/Zelda"] = "S_ODIN2".toByteArray()
        odin.local.mtimes["mGBA/Zelda"] = 95_000L
        val o = odin.states.eject(game, true)
        assertEquals(listOf("Zelda"), o.pushed)
        assertTrue(o.asked.isEmpty())
    }

    @Test
    fun sa5TheStateQuestionWaitsWhileTheSaveHasOne() {
        val (dav, _, kpa) = bothChanged()
        hold = "the save needs your choice first (CHOOSE SAVES)"
        val r = kpa.states.eject(game, true)
        assertTrue(r.asked.isEmpty())
        assertTrue(r.skipped.toString(), r.skipped.any { it.contains("state question waits") })
        assertTrue(kpa.states.questions().isEmpty())
        assertEquals("S_ODIN", dav.text(statePath))
        hold = null
        assertEquals(listOf("Zelda"), kpa.states.syncAll(library, automatic = false).asked)
    }

    // -- S-ASK review fixes ------------------------------------------------------------------------

    @Test
    fun m1ADeclinedCloudStateIsNotAskedAboutAgainButThisDevicesGoesUp() {
        val (dav, _, kpa) = bothChanged()
        kpa.index.setDeclined("mGBA", "Zelda", sha256Hex("S_ODIN".toByteArray())) // turned down at the launch offer
        val r = kpa.states.eject(game, true)
        assertTrue(r.asked.isEmpty())
        assertEquals(listOf("Zelda"), r.pushed)
        assertEquals("S_KPA", dav.text(statePath))
        assertEquals("S_ODIN", dav.text(StateLayout.kept("mGBA", "Zelda", sha256Hex("S_ODIN".toByteArray()))))
        assertTrue(kpa.states.questions().isEmpty())
    }

    @Test
    fun m2KeepThisDeviceClearsAPrefetchedCloudStateAndItIsNotOfferedAgain() {
        val (_, _, kpa) = bothChanged()
        // before KPA's own new state: the cloud's was fetched while it played (a plain pull then)
        kpa.local.states["mGBA/Zelda"] = "S0".toByteArray()
        kpa.local.mtimes["mGBA/Zelda"] = 60_000L
        playing = true
        kpa.states.prefetch(game)
        playing = false
        assertNotNull(kpa.states.launchCheck(game, network = false, deadlineNanos = 0L)) // the waiting copy is offered
        kpa.local.states["mGBA/Zelda"] = "S_KPA".toByteArray()
        kpa.local.mtimes["mGBA/Zelda"] = 80_000L
        kpa.states.eject(game, true)
        val incoming = File(kpa.dir, "work/incoming/mGBA")
        assertTrue(File(incoming, "Zelda.state.auto").isFile && File(incoming, "Zelda.state.auto.meta").isFile)
        assertEquals(CloudStates.StateResolve.Done, kpa.states.resolveQuestion(game, kpa.states.questions().single(), keepCloud = false))
        assertFalse(File(incoming, "Zelda.state.auto").exists())
        assertFalse(File(incoming, "Zelda.state.auto.meta").exists())
        assertNull(kpa.states.launchCheck(game, network = false, deadlineNanos = 0L))
        assertEquals(sha256Hex("S_ODIN".toByteArray()), kpa.index.declined("mGBA", "Zelda"))
    }

    @Test
    fun m2bKeepCloudAlsoClearsTheIncomingCopy() {
        val (_, _, kpa) = bothChanged()
        kpa.local.states["mGBA/Zelda"] = "S0".toByteArray()
        kpa.local.mtimes["mGBA/Zelda"] = 60_000L
        playing = true
        kpa.states.prefetch(game)
        playing = false
        kpa.local.states["mGBA/Zelda"] = "S_KPA".toByteArray()
        kpa.local.mtimes["mGBA/Zelda"] = 80_000L
        kpa.states.eject(game, true)
        val incoming = File(kpa.dir, "work/incoming/mGBA")
        assertTrue(File(incoming, "Zelda.state.auto").isFile)
        assertEquals(CloudStates.StateResolve.Done, kpa.states.resolveQuestion(game, kpa.states.questions().single(), keepCloud = true))
        assertFalse(File(incoming, "Zelda.state.auto").exists())
        assertFalse(File(incoming, "Zelda.state.auto.meta").exists())
        assertArrayEquals("S_ODIN".toByteArray(), kpa.local.states["mGBA/Zelda"])
    }

    @Test
    fun m3AQuestionCannotBeAnsweredPastTheSavesHoldAndIsClosedByIt() {
        val (dav, _, kpa) = bothChanged()
        kpa.states.eject(game, true)
        val q = kpa.states.questions().single()
        hold = "the save needs your choice first (CHOOSE SAVES)"
        val r = kpa.states.resolveQuestion(game, q, keepCloud = false)
        assertTrue(r is CloudStates.StateResolve.Failed && r.message.contains("waits"))
        assertEquals("S_ODIN", dav.text(statePath))
        kpa.states.syncAll(library, automatic = false)
        assertTrue(kpa.states.questions().isEmpty())
        hold = null
        assertEquals(listOf("Zelda"), kpa.states.syncAll(library, automatic = false).asked)
    }

    @Test
    fun m4ANewQuestionIsCountedOnceAndATransientSkipKeepsIt() {
        val (dav, _, kpa) = bothChanged()
        assertEquals(listOf("Zelda"), kpa.states.eject(game, true).asked)
        val again = kpa.states.syncAll(library, automatic = false)
        assertTrue(again.asked.isEmpty())
        assertEquals(1, again.open)
        // L3: the cloud sidecar is being rewritten (unknown): the question stays
        dav.files[metaPath] = dav.files[metaPath]!!.let { StateFakeDav.Node("junk".toByteArray(), it.etag, it.mtime) }
        kpa.states.syncAll(library, automatic = false)
        assertEquals(1, kpa.states.questions().size)
    }

    @Test
    fun staleWhenTheCloudStateMovesWhileTheQuestionIsOpen() {
        val (dav, odin, kpa) = bothChanged()
        kpa.states.eject(game, true)
        val q = kpa.states.questions().single()
        odin.local.states["mGBA/Zelda"] = "S_ODIN2".toByteArray()
        odin.local.mtimes["mGBA/Zelda"] = 99_000L
        odin.states.eject(game, true)
        assertEquals(CloudStates.StateResolve.Stale, kpa.states.resolveQuestion(game, q, keepCloud = true))
        assertArrayEquals("S_KPA".toByteArray(), kpa.local.states["mGBA/Zelda"])
        assertEquals("S_ODIN2", dav.text(statePath))
    }

    @Test
    fun m6OnlyTheLocalStateGoesWithTheSaveItIsPushedAndTheCloudsKept() {
        val r = rig()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        seedRemote(r.dav, "OTHER-STATE".toByteArray(), sha256Hex("OLD-SAVE".toByteArray()), made = 100)
        r.local.states["mGBA/Zelda"] = "MINE".toByteArray()
        r.states.noteEject(game, stateWritten = true)
        val rep = r.states.syncAll(library, true)
        assertEquals(listOf("Zelda"), rep.pushed)
        assertTrue(rep.asked.isEmpty())
        assertEquals("OTHER-STATE", r.dav.text(StateLayout.kept("mGBA", "Zelda", sha256Hex("OTHER-STATE".toByteArray()))))
    }

    @Test
    fun n1ADeclinedCloudStateIsStillNotReplacedByATinyOne() {
        val (dav, _, kpa) = bothChanged()
        // the cloud state is big, this device's tiny: even with the cloud state declined, the guard holds
        kpa.local.states["mGBA/Zelda"] = "x".toByteArray()
        val big = ByteArray(4096) { 7 }
        val odinSave = sha256Hex("Y".toByteArray())
        seedRemote(dav, big, odinSave, made = 99_000L)
        kpa.index.setDeclined("mGBA", "Zelda", sha256Hex(big))
        val r = kpa.states.eject(game, true)
        assertTrue(r.pushed.isEmpty())
        assertTrue(r.skipped.toString(), r.skipped.any { it.contains("much smaller") })
        assertArrayEquals(big, dav.files[statePath]!!.bytes)
    }

    @Test
    fun n2AnAnswerIsRefusedWhenTheSaveGetsHeldAfterTheFirstCheck() {
        val (dav, _, kpa) = bothChanged()
        kpa.states.eject(game, true)
        val q = kpa.states.questions().single()
        var calls = 0
        holdAction = { calls++; if (calls >= 2) hold = "the save upload of this eject has not finished" }
        val r = kpa.states.resolveQuestion(game, q, keepCloud = false)
        assertTrue(r.toString(), r is CloudStates.StateResolve.Failed && (r as CloudStates.StateResolve.Failed).message.contains("waits"))
        assertEquals("S_ODIN", dav.text(statePath))
        holdAction = null
        hold = null
        val tmp = File(kpa.dir, "work/tmp")
        // KEEP THIS DEVICE: the save gets held only at the last check, right before the upload
        calls = 0
        holdAction = { calls++; hold = if (calls >= 3) "the save upload of this eject has not finished" else null }
        val r3 = kpa.states.resolveQuestion(game, q, keepCloud = false)
        assertTrue(r3.toString(), r3 is CloudStates.StateResolve.Failed && r3.message.contains("waits"))
        assertEquals("S_ODIN", dav.text(statePath))
        assertTrue(tmp.listFiles().orEmpty().isEmpty())
        // KEEP CLOUD: held after the download: nothing installed, the downloaded temp file removed
        calls = 0
        val r4 = kpa.states.resolveQuestion(game, q, keepCloud = true)
        assertTrue(r4.toString(), r4 is CloudStates.StateResolve.Failed && r4.message.contains("waits"))
        assertArrayEquals("S_KPA".toByteArray(), kpa.local.states["mGBA/Zelda"])
        assertTrue(tmp.listFiles().orEmpty().toList().toString(), tmp.listFiles().orEmpty().isEmpty())
        holdAction = null
        hold = null
    }

    @Test
    fun n3TheQuestionFilterListsOnlyAnswerableQuestions() {
        val q = StateIndex.Question("mGBA", "Zelda", "l", 1, 1, "r", "e", 1, 1, "")
        val gone = q.copy(stem = "Gone")
        val f = StateQuestionFilter.filter(listOf(q, gone), listOf(game), syncStates = true)
        assertEquals(listOf(game to q), f.listed)
        assertEquals(listOf(gone), f.toClose)
        // states sync off: nothing listed or counted, nothing closed
        assertEquals(StateQuestionFilter.Result(emptyList(), emptyList()), StateQuestionFilter.filter(listOf(q), listOf(game), syncStates = false))
        // an empty library (a card not mounted): nothing closed
        assertTrue(StateQuestionFilter.filter(listOf(q), emptyList(), syncStates = true).toClose.isEmpty())
    }

    @Test
    fun n5AnUnstorableQuestionClosesTheOldOne() {
        val idx = StateIndex(null, "acct")
        val q = StateIndex.Question("mGBA", "Zelda", "l", 1, 1, "r", "e", 1, 1, "Odin")
        assertEquals(true, idx.setQuestion("mGBA", "Zelda", q))
        assertEquals(false, idx.setQuestion("mGBA", "Zelda", q))
        assertNull(idx.setQuestion("mGBA", "Zelda", q.copy(remoteSha = "r2", remoteDevice = "bad\tname")))
        assertNull(idx.question("mGBA", "Zelda"))
    }

    // -- a cloud state its device never described --------------------------------------------------

    private val tenMinutes = 10 * 60_000L
    private val shaX = sha256Hex("CLOUD-X".toByteArray())
    private val shaB = sha256Hex("STATE-B".toByteArray())
    private val keptX = StateLayout.kept("mGBA", "Zelda", shaX)

    /** Another device uploaded CLOUD-X and never its sidecar; this one ([age] later) has a new state. */
    private fun abandoned(age: Long = tenMinutes, etags: Boolean = true): Rig {
        val dav = StateFakeDav(now = 10_000_000L).apply { shaEtags = etags }
        skewMs = 0L
        dav.seed(statePath, "CLOUD-X".toByteArray())
        val r = rig(dav, "B", now = dav.now + age)
        r.local.states["mGBA/Zelda"] = "STATE-B".toByteArray()
        r.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        return r
    }

    /** Nothing was replaced: no copy, no upload of a state, and both sides as they were. */
    private fun assertLeftAlone(what: String, r: Rig, mine: String = "STATE-B") {
        assertTrue("$what ${r.dav.requests}", r.dav.requests.none { it.startsWith("COPY") || it.startsWith("PUT $statePath ") })
        assertEquals(what, "CLOUD-X", r.dav.text(statePath))
        assertEquals(what, mine, String(r.local.states["mGBA/Zelda"]!!))
    }

    @Test
    fun anAbandonedCloudStateIsKeptAndThenReplaced() {
        val r = abandoned()
        val rep = r.states.eject(game, true)
        assertEquals(listOf("Zelda"), rep.pushed)
        assertTrue("${rep.errors} ${rep.skipped}", rep.errors.isEmpty() && rep.skipped.isEmpty())
        assertEquals("CLOUD-X", r.dav.text(keptX))
        assertFalse(r.dav.files.containsKey("$keptX.meta"))
        assertEquals("STATE-B", r.dav.text(statePath))
        val meta = StateMeta.parse(r.dav.files[metaPath]!!.bytes)!!
        assertEquals(shaB, meta.sha256)
        assertEquals(sha256Hex("SAVE".toByteArray()), meta.save)
        assertEquals(shaB, r.index.base("mGBA", "Zelda")!!.sha)
        assertNull(r.index.pending("mGBA", "Zelda"))
        val q = r.dav.requests
        val steps = listOf(
            "STAT $statePath", "GET $metaPath", "GET $statePath.next", "GET $metaPath", "COPY $statePath $keptX", "STAT $keptX",
            "PUT $statePath IfMatch(etag=\"sha256-$shaX\")", "STAT $statePath", "PUT $metaPath CreateOnly", "GET $metaPath",
        )
        assertEquals(steps.map { it.substringBefore(" Create") }, q.take(steps.size).map { it.substringBefore(" Create").substringBefore(" fyi.") })
        assertTrue(q.none { it.startsWith("DELETE") || it.startsWith("MOVE") })
    }

    @Test
    fun anAbandonedStateIsReplacedByALaterRunTooAndUnderAStaleSidecar() {
        val r = abandoned()
        // The sidecar there is about the state before it.
        r.dav.seed(metaPath, StateMeta("a".repeat(64), 7, "\"sha256-${"a".repeat(64)}\"", 1, "A", "v", "mGBA", "none").format().toByteArray())
        val old = r.dav.files[metaPath]!!.etag
        r.states.noteEject(game, true)
        assertEquals(listOf("Zelda"), r.states.syncAll(library, automatic = true).pushed)
        assertTrue(r.dav.requests.contains("PUT $metaPath IfMatch(etag=$old)"))
        assertEquals(shaB, StateMeta.parse(r.dav.files[metaPath]!!.bytes)!!.sha256)
        assertEquals("CLOUD-X", r.dav.text(keptX))
    }

    @Test
    fun condition1OnlyANormalRunReplacesIt() {
        val r = abandoned()
        r.states.noteEject(game, true)
        r.states.pushSnapshot(game)
        assertLeftAlone("asleep", r)
        r.states.prefetch(game)
        assertLeftAlone("prefetch", r)
        r.states.checkLaunch(game, true, 0L)
        assertLeftAlone("launch", r)
        r.states.pullFor(listOf(game))
        assertLeftAlone("pull for a downloaded game", r)
        val empty = abandoned()
        empty.local.states.clear()
        empty.states.pullFor(listOf(game))
        assertTrue(empty.dav.requests.none { it.startsWith("COPY") || it.startsWith("PUT") })
    }

    @Test
    fun condition2TheServerMustNameTheContent() {
        val r = abandoned(etags = false)
        val rep = r.states.eject(game, true)
        assertLeftAlone("no sha", r)
        assertEquals(listOf("Zelda: the cloud state was never finished by its device; this device's state is not uploaded"), rep.skipped)
        assertTrue("Zelda" in rep.seenGames)
        assertTrue(r.index.isUnsent("mGBA", "Zelda")) // still owed
    }

    @Test
    fun condition2NotThisDevicesOwnUpload() {
        val r = abandoned()
        r.states.noteEject(game, true)
        r.index.setPending("mGBA", "Zelda", StateIndex.Pending(shaX, 7, 1, sha256Hex("SAVE".toByteArray()), ""))
        r.dav.failMetaPut = true // the repair can't finish now
        r.states.syncAll(library, automatic = true)
        assertLeftAlone("own upload", r)
        assertEquals(shaX, r.index.pending("mGBA", "Zelda")!!.sha)
        // The same on a server that names no content: it is not called another device's.
        val o = abandoned(etags = false)
        o.states.noteEject(game, true)
        o.index.setPending("mGBA", "Zelda", StateIndex.Pending(shaX, 7, 1, sha256Hex("SAVE".toByteArray()), ""))
        o.dav.failMetaPut = true
        val said = o.states.syncAll(library, automatic = true)
        assertLeftAlone("own upload, no sha", o)
        assertEquals(listOf("Zelda: the cloud state is being written or has no description"), said.skipped)
        // An upload of this device that never arrived says nothing about the file that is there.
        val s = abandoned()
        s.states.noteEject(game, true)
        s.index.setPending("mGBA", "Zelda", StateIndex.Pending(shaB, 7, 1, sha256Hex("SAVE".toByteArray()), s.dav.files[statePath]!!.etag))
        assertEquals(listOf("Zelda"), s.states.syncAll(library, automatic = true).pushed)
        assertEquals("CLOUD-X", s.dav.text(keptX))
    }

    @Test
    fun condition2NoAnnouncementDescribesItAndThatIsKnown() {
        val r = abandoned()
        r.dav.seed("$statePath.next", StateMeta(shaX, 7, StateMeta.NO_ETAG, 1, "A", "v", "mGBA", sha256Hex("SAVE".toByteArray())).format().toByteArray())
        assertEquals(listOf("Zelda"), r.states.eject(game, true).asked) // described now: the player chooses
        assertLeftAlone("announced", r)
        // The announcement can't be read: not known.
        val s = abandoned()
        val offline = object : WebDavApi by s.dav {
            override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
            override fun get(path: String, maxBytes: Int) = if (path.endsWith(".next")) DavFailure.Network("cut") else s.dav.get(path, maxBytes)
        }
        val states = CloudStates(offline, s.index, s.local, LocalIo.DIRECT, File(s.dir, "work"), { "B" }, "v", { false }, { true },
            clock = { s.dav.now + tenMinutes }, clockSkewMs = { 0L })
        states.eject(game, true)
        assertLeftAlone("announcement unreadable", s)
        // One about another state is none about this one.
        val t = abandoned()
        t.dav.seed("$statePath.next", StateMeta("c".repeat(64), 7, StateMeta.NO_ETAG, 1, "A", "v", "mGBA", "none").format().toByteArray())
        assertEquals(listOf("Zelda"), t.states.eject(game, true).pushed)
    }

    @Test
    fun condition3TenMinutesByTheServersClock() {
        val r = abandoned(age = tenMinutes - 1)
        val rep = r.states.eject(game, true)
        assertLeftAlone("too new", r)
        assertEquals(listOf("Zelda: the cloud state is being written or has no description"), rep.skipped)
        // This device's clock is behind or ahead: the measured difference counts.
        val behind = abandoned(age = -30_000L)
        skewMs = tenMinutes + 30_000L
        assertEquals(listOf("Zelda"), behind.states.eject(game, true).pushed)
        val ahead = abandoned(age = tenMinutes + 60_000L)
        skewMs = -60_001L
        ahead.states.eject(game, true)
        assertLeftAlone("a clock that is ahead", ahead)
        // Not known, or marked as wrong: not old.
        val unknown = abandoned(age = 100 * tenMinutes)
        skewMs = null
        val said = unknown.states.eject(game, true)
        assertLeftAlone("skew not known", unknown)
        assertEquals(listOf("Zelda: the cloud state was never finished by its device; this device's state is not uploaded"), said.skipped)
        val wrong = abandoned(age = 100 * tenMinutes)
        skewed = true
        wrong.states.eject(game, true)
        assertLeftAlone("clock marked as off", wrong)
        skewed = false
        val noTime = StateFakeDav(now = 0L).apply { shaEtags = true; seed(statePath, "CLOUD-X".toByteArray()) }
        val s = rig(noTime, "B", now = 100 * tenMinutes)
        skewMs = 0L
        s.local.states["mGBA/Zelda"] = "STATE-B".toByteArray()
        s.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
        s.states.eject(game, true)
        assertLeftAlone("the server gave no time", s)
    }

    @Test
    fun condition4OnlyANewStateThatGoesWithTheSaveHere() {
        val unpaired = abandoned()
        unpaired.states.syncAll(library, automatic = true) // no eject noted it
        assertLeftAlone("not known which save", unpaired)
        val moved = abandoned()
        moved.states.noteEject(game, true)
        moved.local.saves["mGBA/Zelda"] = "NEWER SAVE".toByteArray() // the other device's save arrived
        moved.states.syncAll(library, automatic = true)
        assertLeftAlone("another save", moved)
        val unreadable = abandoned()
        unreadable.states.noteEject(game, true)
        unreadable.local.unreadable.add("mGBA/Zelda.srm")
        unreadable.states.syncAll(library, automatic = true)
        assertLeftAlone("save unreadable", unreadable)
        val nothingNew = abandoned()
        nothingNew.states.noteEject(game, true)
        nothingNew.index.setBase("mGBA", "Zelda", StateIndex.Base(shaB, "\"sha256-$shaB\""))
        val rep = nothingNew.states.syncAll(library, automatic = true)
        assertLeftAlone("nothing new", nothingNew)
        assertEquals(listOf("Zelda: the cloud state is being written or has no description"), rep.skipped)
        val none = abandoned()
        none.local.states.clear()
        none.states.syncAll(library, automatic = true)
        assertTrue(none.dav.requests.none { it.startsWith("COPY") || it.startsWith("PUT") })
    }

    @Test
    fun condition5NotTinyAndTheSaveIsClean() {
        val r = abandoned()
        val big = "X".repeat(5_000).toByteArray()
        r.dav.seed(statePath, big)
        r.states.eject(game, true)
        assertTrue(r.dav.requests.none { it.startsWith("COPY") || it.startsWith("PUT") })
        assertArrayEquals(big, r.dav.files[statePath]!!.bytes)
        val h = abandoned()
        hold = "its save needs your choice first"
        assertTrue(h.states.eject(game, true).skipped.single().contains("state not uploaded: its save needs"))
        assertLeftAlone("held", h)
        assertTrue(h.index.isUnsent("mGBA", "Zelda"))
        hold = null
        // The save changes while the state waits for it.
        val s = abandoned()
        holdAction = { s.local.saves["mGBA/Zelda"] = "PULLED".toByteArray() }
        s.states.eject(game, true)
        assertLeftAlone("save changed", s)
        holdAction = null
    }

    @Test
    fun aKeptCopyThatIsNotProvenStopsTheUpload() {
        for ((what, etag) in listOf("no sha" to "\"e7\"", "another sha" to "\"sha256-${"b".repeat(64)}\"")) {
            val r = abandoned()
            r.dav.copyEtag = etag
            val rep = r.states.eject(game, true)
            assertEquals(what, 1, rep.errors.size)
            assertTrue(what, r.dav.requests.any { it.startsWith("COPY") } && r.dav.requests.none { it.startsWith("PUT") })
            assertEquals(what, "CLOUD-X", r.dav.text(statePath))
            assertTrue(what, r.index.isUnsent("mGBA", "Zelda"))
        }
        // Something else is under the kept name already.
        for (other in listOf("OTHER-7", "longer than that")) {
            val r = abandoned()
            r.dav.seed(keptX, other.toByteArray())
            assertEquals(1, r.states.eject(game, true).errors.size)
            assertTrue(r.dav.requests.none { it.startsWith("PUT") })
            assertEquals("CLOUD-X", r.dav.text(statePath))
            assertEquals(other, r.dav.text(keptX))
        }
        // It is kept already: that is enough.
        val r = abandoned()
        r.dav.seed(keptX, "CLOUD-X".toByteArray())
        assertEquals(listOf("Zelda"), r.states.eject(game, true).pushed)
    }

    @Test
    fun aDescriptionThatArrivesAtTheLastMomentStops() {
        val r = abandoned()
        var reads = 0
        r.dav.beforeRequest = {
            if (it == "GET $metaPath" && ++reads == 2) seedRemote(r.dav, "CLOUD-X".toByteArray(), sha256Hex("SAVE".toByteArray()), 1)
        }
        val rep = r.states.eject(game, true)
        assertLeftAlone("described", r)
        assertTrue(rep.errors.isEmpty() && rep.pushed.isEmpty())
        r.dav.beforeRequest = null
        assertEquals(listOf("Zelda"), r.states.syncAll(library, automatic = true).asked) // a normal state now
    }

    @Test
    fun aDescriptionThatCannotBeReadAgainStops() {
        val r = abandoned()
        var reads = 0
        r.dav.beforeRequest = { r.dav.down = it == "GET $metaPath" && ++reads == 2 }
        assertEquals(1, r.states.eject(game, true).errors.size)
        assertLeftAlone("unreadable", r)
    }

    @Test
    fun aFileThatChangesBeforeTheUploadStaysAsItIs() {
        val r = abandoned()
        r.dav.beforePut = { if (it == statePath) { r.dav.beforePut = null; r.dav.seed(statePath, "CLOUD-Y".toByteArray()) } }
        val rep = r.states.eject(game, true)
        assertTrue(rep.pushed.isEmpty())
        assertEquals("CLOUD-Y", r.dav.text(statePath))
        assertFalse(r.dav.files.containsKey(metaPath))
        assertEquals("CLOUD-X", r.dav.text(keptX))
        assertNull(r.index.pending("mGBA", "Zelda"))
        assertTrue(r.index.isUnsent("mGBA", "Zelda"))
    }

    @Test
    fun aSlowUploadersSidecarBetweenOurStateAndOursIsRepaired() {
        val r = abandoned()
        r.dav.beforePut = {
            if (it == metaPath) {
                r.dav.beforePut = null
                r.dav.seed(metaPath, StateMeta(shaX, 7, "\"sha256-$shaX\"", 1, "A", "v", "mGBA", "none").format().toByteArray())
            }
        }
        assertEquals(1, r.states.eject(game, true).errors.size)
        assertNotNull(r.index.pending("mGBA", "Zelda"))
        assertEquals(listOf("Zelda"), r.states.syncAll(library, automatic = true).pushed)
        assertEquals(shaB, StateMeta.parse(r.dav.files[metaPath]!!.bytes)!!.sha256)
        assertEquals("STATE-B", r.dav.text(statePath))
        assertEquals("CLOUD-X", r.dav.text(keptX))
    }

    @Test
    fun theUploaderComesBackAndLosesNothing() {
        for (ownNew in listOf(false, true)) {
            val dav = StateFakeDav().apply { shaEtags = true }
            skewMs = 0L
            val a = rig(dav, "A", now = dav.now)
            a.local.states["mGBA/Zelda"] = "CLOUD-X".toByteArray()
            a.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
            dav.failMetaPut = true // it falls asleep between the two uploads
            a.states.eject(game, true)
            dav.failMetaPut = false
            assertEquals(shaX, a.index.pending("mGBA", "Zelda")!!.sha)
            val b = rig(dav, "B", now = dav.now + tenMinutes)
            b.local.states["mGBA/Zelda"] = "STATE-B".toByteArray()
            b.local.saves["mGBA/Zelda"] = "SAVE".toByteArray()
            assertEquals(listOf("Zelda"), b.states.eject(game, true).pushed)
            if (ownNew) {
                a.local.states["mGBA/Zelda"] = "STATE-A2".toByteArray()
                a.local.mtimes["mGBA/Zelda"] = 77
                a.states.noteEject(game, true)
            }
            val rep = a.states.syncAll(library, automatic = true)
            assertNull(a.index.pending("mGBA", "Zelda"))
            assertEquals("CLOUD-X", dav.text(keptX))
            assertEquals("STATE-B", dav.text(statePath))
            if (ownNew) {
                assertEquals(listOf("Zelda"), rep.asked)
                assertEquals("STATE-A2", String(a.local.states["mGBA/Zelda"]!!))
            } else {
                assertEquals(listOf("Zelda"), rep.pulled)
                assertEquals("CLOUD-X", String(a.local.backups.single().second)) // kept before the install
                assertEquals("STATE-B", String(a.local.states["mGBA/Zelda"]!!))
            }
        }
    }
}

/** An eject as the glue does it: noted first, then sent. */
private fun CloudStates.eject(game: LibraryGame, stateWritten: Boolean, automatic: Boolean = true): StateReport {
    noteEject(game, stateWritten)
    return pushAfterExit(game, stateWritten, automatic)
}
