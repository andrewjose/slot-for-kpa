package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.BackupFile
import fyi.slot.konkr.saves.BackupId
import fyi.slot.konkr.saves.BackupInfo
import fyi.slot.konkr.saves.BackupReason
import fyi.slot.konkr.saves.cloud.android.CloudUiText
import fyi.slot.konkr.saves.testutil.FakeWebDav
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3.0.18 safeguards: the pure rules (G1, G2 pick, G3 etag, G4 clock, G5 prefs, G6 size). */
class CloudGuardsTest {
    @Test fun g1ShrinkThresholds() {
        assertEquals(1024L, ShrinkGuard.MIN_OLD_BYTES)
        assertEquals(50L, ShrinkGuard.MIN_PERCENT)
        assertEquals(16L, ShrinkGuard.TINY_BYTES)
        // under half of an old save of 1 KiB or more
        assertTrue(ShrinkGuard.shrinks(1024, 511))
        assertFalse(ShrinkGuard.shrinks(1024, 512))
        assertTrue(ShrinkGuard.shrinks(32768, 8192))
        assertFalse(ShrinkGuard.shrinks(32768, 32000))
        // the ratio rule needs an old save of 1 KiB
        assertFalse(ShrinkGuard.shrinks(1023, 100))
        // anything non-trivial to under 16 bytes
        assertTrue(ShrinkGuard.shrinks(16, 15))
        assertTrue(ShrinkGuard.shrinks(500, 1))
        assertFalse(ShrinkGuard.shrinks(15, 1)) // both tiny already
        // zero (no save) and unknown sizes never count
        assertFalse(ShrinkGuard.shrinks(0, 1))
        assertFalse(ShrinkGuard.shrinks(4096, 0))
        assertFalse(ShrinkGuard.shrinks(-1, 10))
        assertFalse(ShrinkGuard.shrinks(4096, -1))
        // growing is always fine
        assertFalse(ShrinkGuard.shrinks(100, 8192))
        // states: only the tiny rule, with a 1 KiB floor
        assertTrue(ShrinkGuard.stateShrinks(300_000, 1023))
        assertFalse(ShrinkGuard.stateShrinks(300_000, 1024))
        assertFalse(ShrinkGuard.stateShrinks(500, 100))
        assertFalse(ShrinkGuard.stateShrinks(300_000, 0))
    }

    private fun info(folder: String, reason: BackupReason, sha: String?, private: Boolean = false) = BackupInfo(
        BackupId("mGBA", "Game", folder), reason, "", folder.toLong(),
        if (sha == null) listOf(BackupFile("sav", 1, "x")) else listOf(BackupFile("srm", 10, sha)), private,
    )

    @Test fun g2PickTakesTheNewestCloudBackupThatDiffersFromTheCurrentSave() {
        val list = listOf( // newest first
            info("9", BackupReason.MANUAL, "m"),
            info("8", BackupReason.CLOUD, "cur", private = false),
            info("7", BackupReason.CLOUD, "p", private = true),
            info("6", BackupReason.CLOUD, null),
            info("5", BackupReason.CLOUD, "old"),
            info("4", BackupReason.CLOUD, "older"),
        )
        assertEquals("5", PreviousSave.pick(list, mapOf("srm" to "cur"))!!.id.folder)
        assertEquals("8", PreviousSave.pick(list, emptyMap())!!.id.folder)
        assertNull(PreviousSave.pick(list.filter { it.reason != BackupReason.CLOUD }, mapOf("srm" to "cur")))
        assertNull(PreviousSave.pick(emptyList(), mapOf("srm" to "cur")))
    }

    @Test fun g3EtagCheck() {
        val sha = "ab".repeat(32)
        assertEquals(true, UploadCheck.byEtag(sha, "\"sha256-$sha\""))
        assertEquals(true, UploadCheck.byEtag(sha.uppercase(), "W/\"sha256-$sha\""))
        assertEquals(false, UploadCheck.byEtag(sha, "\"sha256-${"cd".repeat(32)}\""))
        assertNull(UploadCheck.byEtag(sha, "\"e12\""))
        assertNull(UploadCheck.byEtag(sha, null))
        val seen = DavEntry("p", false, 100, "\"e2\"", 0)
        assertNull(UploadCheck.stateProblem(sha, 100, "\"e2\"", seen))
        assertNull(UploadCheck.stateProblem(sha, 100, null, seen))
        assertNull(UploadCheck.stateProblem(sha, 100, "\"e2\"", seen.copy(size = -1)))
        assertTrue(UploadCheck.stateProblem(sha, 101, "\"e2\"", seen)!!.contains("100 bytes"))
        assertTrue(UploadCheck.stateProblem(sha, 100, "\"e1\"", seen)!!.contains("changed"))
        assertTrue(UploadCheck.stateProblem(sha, 100, null, seen.copy(etag = "\"sha256-${"cd".repeat(32)}\""))!!.contains("other content"))
        assertTrue(UploadCheck.stateProblem(sha, 100, null, seen.copy(isDir = true)) != null)
    }

    @Test fun g4ClockSkewMathAndThreshold() {
        assertEquals(120_000L, ClockCheck.MAX_SKEW_MS)
        assertNull(ClockCheck.skewMs(0, 1000, 2000))
        // midpoint of the request: sent 1000, received 3000 -> 2000
        assertEquals(8_000L, ClockCheck.skewMs(10_000, 1_000, 3_000))
        assertEquals(-2_999L, ClockCheck.skewMs(1, 2_000, 4_000)) // the server is behind
        assertFalse(ClockCheck.skewed(null))
        assertFalse(ClockCheck.skewed(120_000))
        assertTrue(ClockCheck.skewed(120_001))
        assertTrue(ClockCheck.skewed(-120_001))
        assertNull(ClockCheck.warning(60_000))
        assertNull(ClockCheck.warning(null))
        assertTrue(ClockCheck.warning(600_000)!!.contains("10 min behind"))
        assertTrue(ClockCheck.warning(-3 * 3_600_000L)!!.contains("3 h ahead of"))
        assertTrue(ClockCheck.warning(5L * 86_400_000L)!!.contains("5 days"))
    }

    @Test fun g4MeasureUsesTheServerDateAndAnInjectableClock() {
        val dav = FakeWebDav()
        var t = 1_000_000L
        dav.serverDate = 1_000_000L + 300_000L
        val skew = ClockCheck.measure(dav) { t.also { t += 2_000 } }
        assertEquals(DavOk(299_000L), skew) // sent 1_000_000, received 1_002_000: midpoint 1_001_000
        dav.serverDate = 0L
        assertEquals(DavOk<Long?>(null), ClockCheck.measure(dav) { 5L })
        dav.networkDown = true
        assertTrue(ClockCheck.measure(dav) { 5L } is DavFailure.Network)
    }

    @Test fun g6Thresholds() {
        assertEquals(1L shl 30, StorageCheck.USED_WARN_BYTES)
        assertEquals(500L shl 20, StorageCheck.AVAILABLE_MIN_BYTES)
        assertEquals(10L, StorageCheck.AVAILABLE_MIN_PERCENT)
        assertNull(StorageCheck.warning(null))
        assertNull(StorageCheck.warning(StorageUse(null, null)))
        assertNull(StorageCheck.warning(StorageUse(200L shl 20, 50L shl 30)))
        assertNull(StorageCheck.warning(StorageUse(1L shl 30, null))) // exactly 1 GiB is fine
        val used = StorageCheck.warning(StorageUse((1L shl 30) + 1, 100L shl 30))!!
        assertTrue(used, used.contains("1.0 GiB") && used.contains("_versions") && used.contains("move its data folder"))
        assertTrue(StorageCheck.warning(StorageUse(10L shl 20, 400L shl 20))!!.contains("only 400 MiB is free"))
        // 9% free of a big disk, more than 500 MiB in absolute terms
        val pct = StorageCheck.warning(StorageUse(null, 900L shl 20))
        assertNull(pct) // the percentage needs both numbers
        assertTrue(StorageCheck.warning(StorageUse(900L shl 20, 80L shl 20))!!.contains("only 80 MiB"))
        assertTrue(StorageCheck.warning(StorageUse(9L shl 30, 900L shl 20))!!.contains("less than 10%"))
        assertTrue(StorageCheck.warning(StorageUse(2L shl 30, null, fromListing = true, partial = true))!!.contains("or more"))
    }

    @Test fun g6MeasurePrefersQuotaAndFallsBackToTheListing() {
        val dav = FakeWebDav()
        dav.seed("slot-saves/mGBA/A.srm", ByteArray(1000))
        dav.seed("slot-saves/_versions/mGBA/A/20270101-000000-d.srm", ByteArray(500))
        dav.seed("slot-saves/_states/mGBA/A.state.auto", ByteArray(3000))
        assertEquals(DavOk(StorageUse(4500L, null, fromListing = true)), StorageCheck.measure(dav))
        dav.quotaReport = DavQuota(123L, 456L)
        assertEquals(DavOk(StorageUse(123L, 456L)), StorageCheck.measure(dav))
        dav.quotaReport = DavQuota(null, null) // reported nothing usable: count instead
        assertEquals(4500L, (StorageCheck.measure(dav) as DavOk).value.usedBytes)
        assertEquals(DavOk(StorageUse(0L, null, fromListing = true)), StorageCheck.measure(FakeWebDav()))
        val down = FakeWebDav().also { it.networkDown = true }
        assertTrue(StorageCheck.measure(down) is DavFailure)
        assertTrue(StorageCheck.measure(dav).let { it is DavOk })
        dav.assertSafe()
    }

    @Test fun g5PausePrefsAreKeyedLikeSavesAndNeverExported() {
        val store = MemoryKeyValueStore()
        val prefs = CloudPrefs(store)
        assertFalse(prefs.isPaused("mGBA", "Game"))
        assertTrue(prefs.setPaused("mGBA", "Game", true))
        assertTrue(prefs.setPaused("Snes9x", "Game [1a2b3c4d]", true))
        assertTrue(prefs.isPaused("mGBA", "Game"))
        assertFalse(prefs.isPaused("mGBA", "game")) // exact case, like save keys
        assertFalse(prefs.isPaused("gpSP", "Game")) // per core folder
        assertEquals(2, prefs.pausedCount)
        assertTrue(CloudPrefs(store).isPaused("Snes9x", "Game [1a2b3c4d]")) // persisted
        assertTrue(prefs.setPaused("mGBA", "Game", false))
        assertFalse(prefs.isPaused("mGBA", "Game"))
        assertEquals(1, prefs.pausedCount)
        assertFalse(prefs.setPaused("mGBA", "a\tb", true))
        assertFalse(prefs.setPaused("", "Game", true))
        assertFalse(prefs.exportableSettings().keys.contains(CloudPrefs.K_PAUSED))
        prefs.setPaused("Snes9x", "Game [1a2b3c4d]", false)
        assertNull(store.getString(CloudPrefs.K_PAUSED))
        // the warnings for the page
        prefs.clockWarning = "x"
        prefs.storageWarning = "y"
        assertEquals("x y", CloudUiText.warningsLine(prefs.clockWarning, prefs.storageWarning))
        prefs.clockWarning = ""
        assertNull(store.getString(CloudPrefs.K_CLOCK_WARNING))
        assertEquals("y", CloudUiText.warningsLine(prefs.clockWarning, prefs.storageWarning))
    }

    @Test fun g4TheLastSkewIsKeptWhileOverTwoMinutesAndClearedByACleanCheck() {
        val store = MemoryKeyValueStore()
        val prefs = CloudPrefs(store)
        assertNull(prefs.clockSkewMs)
        prefs.rememberClockCheck(600_000L)
        assertEquals(600_000L, CloudPrefs(store).clockSkewMs) // survives a restart
        assertTrue(prefs.clockWarning.contains("10 min behind"))
        prefs.rememberClockCheck(-3 * 3_600_000L)
        assertEquals(-3 * 3_600_000L, prefs.clockSkewMs)
        prefs.rememberClockCheck(90_000L) // clean: within 2 minutes
        assertNull(prefs.clockSkewMs)
        assertNull(store.getString(CloudPrefs.K_CLOCK_SKEW))
        assertEquals("", prefs.clockWarning)
        prefs.rememberClockCheck(600_000L)
        prefs.rememberClockCheck(null) // the server sent no Date: unknown, newest-wins as before
        assertNull(prefs.clockSkewMs)
        assertFalse(prefs.exportableSettings().keys.contains(CloudPrefs.K_CLOCK_SKEW))
    }

    @Test fun textsForTheGlue() {
        assertEquals("CLOUD SYNC: ON", CloudUiText.pauseRow(false))
        assertEquals("CLOUD SYNC: PAUSED", CloudUiText.pauseRow(true))
        assertTrue(CloudUiText.pauseNote(true).startsWith("Paused: "))
        assertEquals("Clock: matches the server.", CloudUiText.clockText(1_000))
        assertTrue(CloudUiText.clockText(600_000).startsWith("WARNING"))
        assertEquals("Clock: the server sent no time.", CloudUiText.clockText(null))
        assertEquals("Server size: 12 MiB used, 3.0 GiB free.", CloudUiText.storageText(StorageUse(12L shl 20, 3L shl 30)))
        assertTrue(CloudUiText.storageText(StorageUse(2L shl 30, null, fromListing = true)).startsWith("WARNING"))
        assertTrue(CloudUiText.restorePreviousQuestion("Zelda", "2026-12-13 10:00", 8192).contains("8 KiB"))
        val page = CloudUiText.page("https://pc.ts.net", "u", "d", SyncMode.MANUAL, false, "Synced.", false, 0,
            warnings = "This device's clock is 10 min behind the server's.")
        assertTrue(page, page.lines().contains("This device's clock is 10 min behind the server's."))
        assertTrue(page.lines().size <= 5)
    }

    @Test fun b0BlankGuardThresholds() {
        assertFalse(BlankGuard.looksBlank(ByteArray(15))) // too short to say
        assertTrue(BlankGuard.looksBlank(ByteArray(16)))
        assertTrue(BlankGuard.looksBlank(ByteArray(8192) { 0xff.toByte() }))
        val almost = ByteArray(1000) { 0 }.also { for (i in 0 until 20) it[i] = i.toByte() } // 98.1% zero
        assertTrue(BlankGuard.looksBlank(almost))
        val real = ByteArray(1000) { 0 }.also { for (i in 0 until 30) it[i] = (i + 1).toByte() } // 97% zero
        assertFalse(BlankGuard.looksBlank(real))
        assertTrue(BlankGuard.blanks(real, ByteArray(1000)))
        assertFalse(BlankGuard.blanks(ByteArray(1000), ByteArray(1000)))
        assertFalse(BlankGuard.blanks(ByteArray(1000), real))
    }

    @Test fun c0SizeGuard() {
        assertTrue(SizeGuard.changes(8192, 32768))
        assertTrue(SizeGuard.changes(16, 17))
        assertFalse(SizeGuard.changes(15, 32)) // tiny old copy: G1's rule
        assertFalse(SizeGuard.changes(8192, 8192))
        assertFalse(SizeGuard.changes(8192, -1))
    }

    @Test fun g0LaunchBudgetChoices() {
        assertEquals(10_000L, LaunchBudget.DEFAULT)
        assertEquals(5_000L, LaunchBudget.next(2_000L))
        assertEquals(2_000L, LaunchBudget.next(20_000L))
        assertEquals(10_000L, LaunchBudget.valid(1234L))
        assertEquals(10_000L, LaunchBudget.valid(null))
        assertEquals(2_000L, LaunchBudget.valid(2_000L)) // a stored 2 s choice is kept
        assertEquals(1_000L, LaunchBudget.lockWaitMs(2_000L))
        assertEquals(5_000L, LaunchBudget.lockWaitMs(10_000L))
        assertEquals(10_000L, LaunchBudget.timeouts(10_000L).totalMillis)
    }

    // -- 5d: one launch, one budget ------------------------------------------------------------

    @Test fun launchMeterAddsUpTheChecksButNotTheWaitForThePlayer() {
        var now = 0L
        val meter = LaunchMeter { now }
        meter.charge { stop ->
            now += 4_000_000_000L
            stop()
            now += 60_000_000_000L // the dialog
            stop()
        }
        assertEquals(4_000L, meter.spentMs)
        assertEquals(6_000L, meter.leftMs(10_000L))
        meter.charge { now += 9_000_000_000L }
        assertEquals(0L, meter.leftMs(10_000L))
    }

    @Test fun launchMeterCountsACheckThatThrows() {
        var now = 0L
        val meter = LaunchMeter { now }
        try {
            meter.charge<Unit> { now += 2_000_000_000L; throw IllegalStateException() }
        } catch (e: IllegalStateException) {
        }
        assertEquals(2_000L, meter.spentMs)
    }

    @Test fun aSpentBudgetNeverMeansNoTimeLimit() {
        assertEquals(1L, LaunchBudget.timeoutsLeft(0L).totalMillis)
        assertEquals(1, LaunchBudget.timeoutsLeft(-5L).connectMillis)
        assertEquals(7_000L, LaunchBudget.timeoutsLeft(7_000L).totalMillis)
    }
}
