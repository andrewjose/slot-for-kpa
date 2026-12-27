package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.FileSaveStore
import fyi.slot.konkr.saves.FolderSurvey
import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.NoSaveEvents
import fyi.slot.konkr.saves.SaveBackups
import fyi.slot.konkr.saves.SaveIndex
import fyi.slot.konkr.saves.SaveLocation
import fyi.slot.konkr.saves.SaveLocationKind
import fyi.slot.konkr.saves.SaveRestore
import fyi.slot.konkr.saves.sha256Hex
import fyi.slot.konkr.saves.testutil.FakeLocator
import fyi.slot.konkr.saves.testutil.MemorySaveStore
import fyi.slot.konkr.saves.testutil.testGame
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The client's uploads against the real tools/save-server/save_server.py on localhost: its path rules,
 * its preconditions (it refuses unconditional saves) and URL encoding. Skipped where python3 or the
 * script is not there.
 */
class RealServerTest {
    @get:Rule val tmp = TemporaryFolder()

    private var process: Process? = null

    /** What the server printed since it started: every request it answered. */
    private var said = LinkedBlockingQueue<String>()

    @After fun stop() {
        process?.destroy()
        process?.waitFor(5, TimeUnit.SECONDS)
    }

    private fun script(): File? = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "tools/save-server/save_server.py") }
        .firstOrNull { it.isFile }

    /** Skips where a tool is missing; in CI that is a failure, so the test can't go quietly unrun. */
    private fun need(what: String, there: Boolean) {
        if (System.getenv("CI").isNullOrEmpty()) assumeTrue(what, there) else assertTrue(what, there)
    }

    /** Starts the server on a free port and returns its URL. */
    private fun serve(root: File): String {
        val script = script()
        need("save_server.py not found", script != null)
        val started = runCatching {
            ProcessBuilder(
                "python3", "-u", script!!.path, root.path,
                "--port", "0", "--user", "test", "--password", "secret", "--no-roms",
            ).redirectErrorStream(true).apply { environment()["LC_ALL"] = "C.UTF-8" }.start()
        }.getOrNull()
        need("python3 not available", started != null)
        process = started
        val lines = LinkedBlockingQueue<String>()
        said = lines
        // Read to the end, so a full pipe never stops the server.
        thread(isDaemon = true) { started!!.inputStream.bufferedReader().forEachLine { lines.put(it) } }
        val address = Regex("""on (http://127\.0\.0\.1:\d+/)""")
        repeat(20) {
            val line = lines.poll(1, TimeUnit.SECONDS) ?: return@repeat
            address.find(line)?.let { return it.groupValues[1] }
        }
        throw AssertionError("the save server did not start")
    }

    /** The real client, and what was asked of it. */
    private class Counting(private val inner: WebDavApi, val asked: MutableList<String>) : WebDavApi by inner {
        override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = Counting(inner.withTimeouts(timeouts), asked)
        override fun propfind(path: String, depth: Int) = inner.propfind(path, depth).also { asked.add("LIST $path") }
        override fun stat(path: String) = inner.stat(path).also { asked.add("STAT $path") }
        override fun head(path: String) = inner.head(path).also { asked.add("HEAD $path") }
        override fun get(path: String, maxBytes: Int) = inner.get(path, maxBytes).also { asked.add("GET $path") }
    }

    private inner class Device(url: String, private val name: String, game: LibraryGame, clockAheadMs: Long = 0L) {
        /** The look at the state folders; null: none. */
        var survey: ((List<LibraryGame>) -> StatesSurvey?)? = null

        val dav = Counting(WebDavClient(url, "test", "secret"), ArrayList())
        val folder = MemorySaveStore(System.currentTimeMillis())
        private val locator = FakeLocator().apply {
            map[game.uri] = SaveLocation(folder, game.core, tmp.newFolder(), SaveLocationKind.FOLDER)
        }
        private val backups = SaveBackups(MemorySaveStore(System.currentTimeMillis()), locator, System::currentTimeMillis)
        val local = FakeLocal(tmp.newFolder())
        private val library = LibraryIndex(listOf(game))
        private val sync = CloudSync(
            dav, SaveIndex.open(File(tmp.newFolder(), "index.tsv")), locator, backups,
            SaveRestore(backups, locator, NoSaveEvents) { _, _, _ -> }, MemorySaveStore(System.currentTimeMillis()),
            deviceName = { name }, isPlaying = { false },
        )
        private val states = CloudStates(
            dav, StateIndex(File(tmp.newFolder(), "states.tsv"), "acct"), local, LocalIo.DIRECT, tmp.newFolder(),
            { name }, "v", isPlaying = { false }, enabled = { true },
            clock = { System.currentTimeMillis() + clockAheadMs }, clockSkewMs = { 0L },
            survey = { games -> survey?.invoke(games) },
        )

        fun syncSaves(): SyncReport {
            val outcome = sync.syncAll(library, confirmedFirstSync = true)
            assertTrue("expected Done, got $outcome", outcome is SyncOutcome.Done)
            return (outcome as SyncOutcome.Done).report.also { assertEquals(null, it.failure) }
        }

        fun eject(game: LibraryGame, state: String): StateReport {
            local.states["${game.core}/${game.saveStem}"] = state.toByteArray()
            local.mtimes["${game.core}/${game.saveStem}"] = System.currentTimeMillis()
            states.noteEject(game, true)
            assertTrue("announced", states.announce(game))
            return states.pushAfterExit(game, true)
        }

        fun syncStates(): StateReport = states.syncChanged(library, emptySet())
        fun fullStates(vararg games: LibraryGame): StateReport = states.syncAll(LibraryIndex(games.toList()), automatic = true)
    }

    @Test fun aFullRunWithNothingToDoOnlyListsTheFolder() {
        val root = tmp.newFolder("server")
        val url = serve(root)
        val games = (1..6).map { testGame("Game $it (é).gba", "mGBA") }
        val a = Device(url, "Device A", games[0])
        for (g in games.take(3)) {
            a.local.saves["${g.core}/${g.saveStem}"] = "SAVE".toByteArray()
            assertEquals(emptyList<String>(), a.eject(g, "STATE ${g.saveStem}").errors)
        }
        fun disk() = root.walk().filter { it.isFile && "_states" in it.path }.associate { it.relativeTo(root).path to it.readBytes().toList() }
        val before = disk()
        a.fullStates(*games.toTypedArray()) // reads the three sidecars
        a.dav.asked.clear()
        val r = a.fullStates(*games.toTypedArray())
        assertEquals(emptyList<String>(), r.errors)
        assertEquals(3, r.recorded.size)
        assertEquals(listOf("LIST ${StateLayout.coreDir("mGBA")}"), a.dav.asked)
        assertEquals(before, disk())
    }

    /** test25: the same with the games' states settled from one listing of a real folder. */
    @Test fun aFullRunWithTheStatesFolderListedOnceDoesTheSame() {
        val root = tmp.newFolder("server")
        val url = serve(root)
        val games = (1..9).map { testGame("Game $it (é).gba", "mGBA") }
        val a = Device(url, "Device A", games[0])
        for (g in games.take(3)) {
            a.local.saves["${g.core}/${g.saveStem}"] = "SAVE".toByteArray()
            assertEquals(emptyList<String>(), a.eject(g, "STATE ${g.saveStem}").errors)
        }
        val here = tmp.newFolder("states")
        File(here, "mGBA").mkdirs()
        for (g in games.take(3)) {
            val f = File(here, "mGBA/${StateLayout.fileName(g.saveStem)}")
            f.writeBytes(a.local.states.getValue("${g.core}/${g.saveStem}"))
            assertTrue(f.setLastModified(a.local.mtimes.getValue("${g.core}/${g.saveStem}")))
        }
        fun disk() = root.walk().filter { it.isFile && "_states" in it.path }.associate { it.relativeTo(root).path to it.readBytes().toList() }
        a.fullStates(*games.toTypedArray()) // reads the sidecars, and records each state's time
        for (g in games.take(3)) {
            File(here, "mGBA/${StateLayout.fileName(g.saveStem)}").setLastModified(a.local.mtimes.getValue("${g.core}/${g.saveStem}"))
        }
        val before = disk()
        var looks = 0
        a.survey = { all ->
            looks++
            val folder = FolderSurvey.take(FileSaveStore(here), all.mapTo(HashSet()) { it.core }) { here.isDirectory }
            ListedStates({ folder }, { "place" }, { false }, { false })
        }
        a.dav.asked.clear()
        a.local.statCalls = 0
        val r = a.fullStates(*games.toTypedArray())
        assertEquals(emptyList<String>(), r.errors)
        assertEquals(3, r.recorded.size)
        assertEquals(1, looks)
        assertEquals(0, a.local.statCalls)
        assertEquals(listOf("LIST ${StateLayout.coreDir("mGBA")}"), a.dav.asked)
        assertEquals(before, disk())
        val log = said.toList()
        assertTrue("$log", log.none { " DELETE " in it || " MOVE " in it })
    }

    @Test fun anUnfinishedStateIsKeptAndReplacedOnTheRealServer() {
        val root = tmp.newFolder("server")
        val url = serve(root)
        val game = testGame("Zelda [é].gba", "mGBA")
        val path = StateLayout.file(game.core, game.saveStem)
        fun onServer(rel: String) = File(root, rel).takeIf { it.isFile }?.readText()
        // Device A: the state, and never its sidecar.
        val a = WebDavClient(url, "test", "secret")
        a.mkdirs(StateLayout.coreDir(game.core))
        assertTrue(a.put(path, "STATE-A".toByteArray(), PutCondition.CreateOnly) is DavOk)
        val kept = StateLayout.kept(game.core, game.saveStem, sha256Hex("STATE-A".toByteArray()))
        // Device B now: too early. Eleven minutes later: replaced.
        for ((ahead, state) in listOf(0L to "STATE-B0", 11 * 60_000L to "STATE-B")) {
            val b = Device(url, "Device B", game, clockAheadMs = ahead)
            b.local.saves["${game.core}/${game.saveStem}"] = "SAVE".toByteArray()
            val r = b.eject(game, state)
            assertEquals(emptyList<String>(), r.errors)
            assertEquals(if (ahead == 0L) emptyList() else listOf(game.title), r.pushed)
            assertEquals(if (ahead == 0L) "STATE-A" else state, onServer(path))
            assertEquals(if (ahead == 0L) null else "STATE-A", onServer(kept))
        }
        val meta = StateMeta.parse(onServer(StateLayout.meta(game.core, game.saveStem))!!.toByteArray())!!
        assertEquals(sha256Hex("STATE-B".toByteArray()), meta.sha256)
        assertEquals("STATE-B".length.toLong(), meta.size)
        val log = said.toList()
        assertTrue("$log", log.any { " COPY " in it } && log.any { " PUT " in it })
        assertTrue("$log", log.none { " DELETE " in it || " MOVE " in it })
    }

    @Test fun savesAndStatesGoUpAndComeDownThroughTheRealServer() {
        val root = tmp.newFolder("server")
        val url = serve(root)
        // ".." inside a name, spaces, brackets and non-ASCII: all of them must pass both ends.
        val stem = "Time Twist - Rekishi no Katasumi de... (English v1.1) [é & #1]"
        val game = testGame("$stem.gba", "mGBA")
        val path = "${game.core}/${game.saveStem}.srm"
        val a = Device(url, "Device A", game)
        val b = Device(url, "Device B", game)
        fun onServer(rel: String) = File(root, rel).takeIf { it.isFile }?.readText()

        a.folder.put(path, "SAVE-1".toByteArray(), System.currentTimeMillis())
        a.local.saves["${game.core}/$stem"] = "SAVE-1".toByteArray()
        a.syncSaves()
        assertEquals("SAVE-1", onServer("slot-saves/$path"))

        val sent = a.eject(game, "STATE-1")
        assertEquals(emptyList<String>(), sent.errors)
        assertEquals(listOf(stem), sent.pushed)
        val note = StateLayout.next(game.core, stem)
        assertTrue(onServer(note)!!.contains(sha256Hex("STATE-1".toByteArray()))) // created

        b.syncSaves()
        assertEquals("SAVE-1", String(b.folder.bytes(path)!!))
        b.local.saves["${game.core}/$stem"] = "SAVE-1".toByteArray()
        val got = b.syncStates()
        assertEquals(emptyList<String>(), got.errors)
        assertEquals("STATE-1", String(b.local.states["${game.core}/$stem"]!!))

        // Replacing what is there is conditional: the server answers 428 to anything else.
        b.folder.put(path, "SAVE-2".toByteArray(), System.currentTimeMillis() + 2_000)
        b.syncSaves()
        assertEquals("SAVE-2", onServer("slot-saves/$path"))
        b.local.saves["${game.core}/$stem"] = "SAVE-2".toByteArray()
        assertEquals(emptyList<String>(), b.eject(game, "STATE-2").errors)
        assertTrue(onServer(note)!!.contains(sha256Hex("STATE-2".toByteArray()))) // replaced under its ETag
        assertEquals("STATE-2", onServer(StateLayout.file(game.core, stem)))
        a.syncSaves()
        assertEquals("SAVE-2", String(a.folder.bytes(path)!!))
    }
}
