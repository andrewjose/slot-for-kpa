package fyi.slot.konkr

import org.junit.Assert.*
import org.junit.Test

class PreviousVersionsTest {
    private val sha = "a".repeat(64)

    private fun entry(version: String, code: Long, latest: Boolean = false, extra: String = "",
                      apk: String = "slot-aj-$version-rb$code.apk", sha256: String = sha,
                      size: Long = 40_000_000, tag: String = "v$version") =
        """{"versionName":"$version","originalTag":"$tag","stampedName":"$version (rollback from 3.0.11)",
            "versionCode":$code,"latest":$latest,"apk":"$apk","sha256":"$sha256","size":$size,
            "date":"2026-12-02","note":"Fix the thing"$extra}"""

    private fun index(vararg entries: String, schema: Int = 1) =
        """{"schema":$schema,"package":"fyi.slot.konkr.diag","basedOn":"v3.0.11","entries":[${entries.joinToString(",")}]}"""

    @Test fun aWellFormedIndexIsParsed() {
        val list = PreviousVersions.parseIndex(index(entry("3.0.11", 3061001, true), entry("3.0.10", 3061002)))
        assertEquals(2, list.size)
        assertEquals("3.0.10", list[1].versionName)
        assertEquals(3061002L, list[1].versionCode)
        assertTrue(list[0].latest)
        assertEquals("2026-12-02", list[1].date)
        assertEquals("https://github.com/andrewjose/slot-for-kpa/releases/download/rollbacks/slot-aj-3.0.10-rb3061002.apk",
            list[1].url)
        assertTrue(SlotUpdatePolicy.assetPath(java.net.URL(list[1].url).path))
    }

    @Test fun malformedIndexesGiveNothing() {
        assertTrue(PreviousVersions.parseIndex("").isEmpty())
        assertTrue(PreviousVersions.parseIndex("not json").isEmpty())
        assertTrue(PreviousVersions.parseIndex("[]").isEmpty())
        assertTrue(PreviousVersions.parseIndex("{}").isEmpty())
        assertTrue(PreviousVersions.parseIndex(index(entry("3.0.10", 3061002), schema = 2)).isEmpty())
    }

    @Test fun aBadEntryIsSkippedNotTrusted() {
        val bad = listOf(
            entry("3.0.10", 3061002, apk = "../../evil.apk"),
            entry("3.0.10", 3061002, apk = "slot-aj-3.0.10-rb3061003.apk"),   // code mismatch
            entry("3.0.10", 3061002, apk = "slot-aj-3.0.9-rb3061002.apk"),    // version mismatch
            entry("3.0.10", 3061002, sha256 = "xyz"),
            entry("3.0.10", 3061002, size = 10),
            entry("3.0.10", 3061002, size = 900_000_000),
            entry("3.0.10", 0, apk = "slot-aj-3.0.10-rb0.apk"),
            entry("3.0.10", 3061002, tag = "v2.2.3"),                         // not a fork tag
            entry("3.0.10", 3061002, tag = "v3.0.9"),                         // tag/version mismatch
            entry("main", 3061002, tag = "vmain", apk = "slot-aj-main-rb3061002.apk"))
        assertTrue(PreviousVersions.parseIndex(index(*bad.toTypedArray())).isEmpty())
        val mixed = PreviousVersions.parseIndex(index(bad[0], entry("3.0.9", 3061003)))
        assertEquals(listOf("3.0.9"), mixed.map { it.versionName })
    }

    @Test fun onlyCodesAndroidWillAcceptAreOffered() {
        // Latest has the top code; older releases get lower ones.
        val all = PreviousVersions.parseIndex(index(
            entry("3.0.14", 3061004, true), entry("3.0.13", 3061003),
            entry("3.0.12", 3061002), entry("3.0.11", 3061001)))
        assertEquals(listOf("3.0.14", "3.0.13", "3.0.12", "3.0.11"),
            PreviousVersions.offered(all, 3061000).map { it.versionName })
        // Running the 3.0.12 rollback: only newer ones (higher codes) remain, so a user can step forward.
        assertEquals(listOf("3.0.14", "3.0.13"),
            PreviousVersions.offered(all, 3061002).map { it.versionName })
        assertTrue(PreviousVersions.offered(all, 3061004).isEmpty())
        assertFalse(PreviousVersions.offered(all, 3061003).any { it.versionCode == 3061003L })
    }

    @Test fun theLatestIsListedFirstThenOlderVersions() {
        val all = PreviousVersions.parseIndex(index(
            entry("3.0.11", 3061001), entry("3.0.13", 3061003, true), entry("3.0.12", 3061002)))
        assertEquals(listOf("3.0.13", "3.0.12", "3.0.11"),
            PreviousVersions.offered(all, 1).map { it.versionName })
    }

    @Test fun theCachedListExpiresAfterSevenDays() {
        val day = 24L * 60 * 60 * 1000
        assertTrue(PreviousVersions.stale(10, 0))
        assertFalse(PreviousVersions.stale(1000 + 6 * day, 1000))
        assertTrue(PreviousVersions.stale(1000 + 7 * day, 1000))
        assertTrue(PreviousVersions.stale(5, 1000))   // clock went back
    }

    @Test fun stampedBuildsKeepTheirVersionForUpdateChecks() {
        val name = "3.0.5 (rollback from 3.0.11)"
        assertTrue(PreviousVersions.isStamped(name))
        assertTrue(PreviousVersions.isStamped("3.0.11 (re-stamped)"))
        assertFalse(PreviousVersions.isStamped("3.0.11"))
        assertEquals("3.0.5", PreviousVersions.baseVersion(name))
        assertEquals("3.0.5", PreviousVersions.baseVersion("3.0.5"))
        assertTrue(SlotUpdatePolicy.newer("3.0.11", name))
        assertFalse(SlotUpdatePolicy.newer("3.0.5", name))
        assertFalse(SlotUpdatePolicy.newer("3.0.4", name))
        assertTrue(SlotUpdatePolicy.eligible(name, "3.0.6", false))
        assertFalse(SlotUpdatePolicy.newer("3.0.11", "3.0.11 (re-stamped)"))
    }

    @Test fun overAStampedBuildTheUpdateIsItsRestamp() {
        val all = PreviousVersions.parseIndex(index(
            entry("3.0.13", 3061003, true), entry("3.0.12", 3061002)))
        assertEquals(3061003L, PreviousVersions.stampOf(all, "3.0.13", 3061002)?.versionCode)
        // Already on the latest stamp: nothing installable for 3.0.13.
        assertNull(PreviousVersions.stampOf(all, "3.0.13", 3061003))
        assertNull(PreviousVersions.stampOf(all, "3.0.12", 3061000))   // not the latest: no stamp for updates
        assertNull(PreviousVersions.stampOf(all, "3.0.14", 3061000))
    }

    @Test fun updateChoiceUsesStampThenRawThenNothing() {
        val all = PreviousVersions.parseIndex(index(
            entry("3.0.13", 3061003, true), entry("3.0.12", 3061002)))
        val stamp = PreviousVersions.updateChoice(all, "3.0.13", 3061002)
        assertTrue(stamp is PreviousVersions.UpdateChoice.Stamp)
        // The release is newer than the cached index: its own APK (code above every stamp).
        assertSame(PreviousVersions.UpdateChoice.Raw, PreviousVersions.updateChoice(all, "3.0.14", 3061002))
        // The index covers it and the installed stamp is already the latest: up to date.
        assertSame(PreviousVersions.UpdateChoice.None, PreviousVersions.updateChoice(all, "3.0.13", 3061003))
    }

    @Test fun personalBuildsAreRecognisedByTheirAssets() {
        assertFalse(PreviousVersions.isPersonalBuild(null, null))
        assertFalse(PreviousVersions.isPersonalBuild(emptyList(), emptyList()))
        assertTrue(PreviousVersions.isPersonalBuild(listOf("scph5501.bin"), emptyList()))
        assertTrue(PreviousVersions.isPersonalBuild(emptyList(), listOf("wallpaper.png")))
        assertTrue(PreviousVersions.isPersonalBuild(null, listOf("wallpaper.png")))
    }

    @Test fun theConfirmationNamesBothVersionsAndTheRisks() {
        val e = PreviousVersions.parseIndex(index(entry("3.0.9", 3061003)))[0]
        val text = PreviousVersions.confirmMessage(e, "3.0.11", false)
        assertTrue(text.contains("3.0.11 to 3.0.9"))
        assertTrue(text.contains("Fix the thing"))
        assertTrue(text.contains("backup"))
        assertFalse(text.contains("personal build"))
        assertTrue(PreviousVersions.confirmMessage(e, "3.0.5 (rollback from 3.0.11)", true)
            .contains("personal build"))
        assertTrue(PreviousVersions.confirmMessage(e, "3.0.5 (rollback from 3.0.11)", true)
            .startsWith("3.0.5 to 3.0.9"))
        assertEquals("3.0.9  2026-12-02", PreviousVersions.label(e))
    }

    @Test fun backupsAreNamedByTimeAndPrunedOldestFirst() {
        assertEquals("20261208-143005-slot-konkr-settings.json",
            PreviousVersions.backupName("20261208-143005", "slot-konkr-settings.json"))
        val names = listOf("20261201-000000-a.json", "20261203-000000-a.json", "20261202-000000-a.json",
            "notes.txt", "20261204-000000-a.json")
        assertEquals(listOf("20261201-000000-a.json", "20261202-000000-a.json"),
            PreviousVersions.prune(names, 2))
        assertTrue(PreviousVersions.prune(names, 10).isEmpty())
    }
}
