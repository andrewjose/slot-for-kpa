package fyi.slot.konkr

import org.junit.Assert.*
import org.junit.Test

class SlotUpdatePolicyTest {
    private val day = SlotUpdatePolicy.DAY_MS
    @Test fun automaticChecksRunOnlyAfter24Hours() {
        assertFalse(SlotUpdatePolicy.due(day, 1, 0))
        assertTrue(SlotUpdatePolicy.due(day + 1, 1, 0))
        assertFalse(SlotUpdatePolicy.due(day + 1, 1, day))
        assertTrue(SlotUpdatePolicy.due(day + SlotUpdatePolicy.RETRY_MS + 1, 1, day))
        assertTrue(SlotUpdatePolicy.due(day, 0, 0))
    }

    @Test fun onlyPublishedStableIsEligibleForStableInstallations() {
        assertTrue(SlotUpdatePolicy.eligible("1.1.0", "1.2.0", false))
        assertFalse(SlotUpdatePolicy.eligible("1.1.0", "1.2.0-beta2", true))
        assertFalse(SlotUpdatePolicy.eligible("1.1.0", "1.2.0-beta2", false))
        assertFalse(SlotUpdatePolicy.eligible("1.2.0", "1.2.0-beta3", true))
    }

    @Test fun betaCanUpdateToAnotherBetaOrNewStable() {
        assertTrue(SlotUpdatePolicy.eligible("1.2.0-beta2", "1.2.0-beta3", true))
        assertTrue(SlotUpdatePolicy.eligible("1.2.0-beta2", "1.2.0", false))
        assertFalse(SlotUpdatePolicy.eligible("1.2.0-beta2", "1.1.0", false))
        assertFalse(SlotUpdatePolicy.newer("1.2.0-beta1", "1.2.0-beta2"))
        assertTrue(SlotUpdatePolicy.newer("1.2.0-beta10", "1.2.0-beta2"))
        assertFalse(SlotUpdatePolicy.newer("1.2.0-beta2", "1.2.0-beta10"))
    }

    @Test fun invalidOrForgedVersionCannotBeAnUpgrade() {
        assertFalse(SlotUpdatePolicy.newer("beta-latest", "1.1.0"))
        assertFalse(SlotUpdatePolicy.newer("1.2.0-extra", "1.2.0"))
        assertFalse(SlotUpdatePolicy.newer("1.1.0", "1.1.0"))
        assertFalse(SlotUpdatePolicy.newer("konkr-v1.1.0", "1.2.0-beta2"))
    }

    @Test fun installedStableGreaterThanOlderRelease() {
        assertTrue(SlotUpdatePolicy.newer("konkr-v1.2.0", "1.1.0"))
        assertTrue(SlotUpdatePolicy.newer("1.3.0", "1.2.99"))
    }

    @Test fun onlyTheForksReleasesAreAccepted() {
        assertTrue(SlotUpdatePolicy.releasePage("https://github.com/andrewjose/slot-for-kpa/releases/tag/v2.2.2-fork.24"))
        assertFalse(SlotUpdatePolicy.releasePage("https://github.com/Baggio94/slot-for-android/releases/tag/v3.0.0"))
        assertFalse(SlotUpdatePolicy.releasePage("https://github.com/andrewjose/slot-for-kpax/releases/tag/v2.2.2-fork.24"))
        assertFalse(SlotUpdatePolicy.releasePage("https://github.com/someone/slot-for-kpa/releases/tag/v2.2.2-fork.24"))
        assertTrue(SlotUpdatePolicy.assetPath("/andrewjose/slot-for-kpa/releases/download/v2.2.2-fork.24/a.apk"))
        assertFalse(SlotUpdatePolicy.assetPath("/Baggio94/slot-for-android/releases/download/v3.0.0/a.apk"))
        assertFalse(SlotUpdatePolicy.assetPath("/andrewjose/slot-for-kpa/archive/v2.2.2-fork.24.zip"))
    }

    @Test fun eachForkRunIsNewerThanTheLast() {
        assertEquals("2.2.2-fork.24", SlotUpdatePolicy.tagVersion("v2.2.2-fork.24"))
        assertTrue(SlotUpdatePolicy.newer("2.2.2-fork.24", "2.2.2-fork.23"))
        assertTrue(SlotUpdatePolicy.newer("2.2.2-fork.100", "2.2.2-fork.99"))
        assertFalse(SlotUpdatePolicy.newer("2.2.2-fork.24", "2.2.2-fork.24"))
        assertFalse(SlotUpdatePolicy.newer("2.2.2-fork.23", "2.2.2-fork.24"))
        // A fork build offers prereleases and stable releases alike.
        assertTrue(SlotUpdatePolicy.eligible("2.2.2-fork.23", "2.2.2-fork.24", prerelease = false))
        assertEquals(2, SlotUpdatePolicy.apkRank("slot-for-android-2.2.2-fork.24-arm64.apk", "2.2.2-fork.24"))
    }

    @Test fun onlyForkTagsNameAVersion() {
        assertEquals("2.2.3-fork.1", SlotUpdatePolicy.tagVersion("v2.2.3-fork.1"))
        // Upstream's tags, old and new, are never offered by the fork.
        assertNull(SlotUpdatePolicy.tagVersion("v2.2.3"))
        assertNull(SlotUpdatePolicy.tagVersion("konkr-v1.3.5"))
        assertNull(SlotUpdatePolicy.tagVersion("v1.3.6"))
        assertNull(SlotUpdatePolicy.tagVersion("v1.3.6-beta2"))
        assertNull(SlotUpdatePolicy.tagVersion("konkr-v2.2.2-fork.3"))
        assertNull(SlotUpdatePolicy.tagVersion("v2.2.2-fork."))
        assertNull(SlotUpdatePolicy.tagVersion("1.3.6"))
        assertNull(SlotUpdatePolicy.tagVersion("konkr-1.3.6"))
        assertNull(SlotUpdatePolicy.tagVersion("other-v1.3.6"))
    }

    @Test fun slotAjVersionsFollowTheForkBuilds() {
        assertEquals("3.0.0", SlotUpdatePolicy.tagVersion("v3.0.0"))
        assertEquals("3.1.12", SlotUpdatePolicy.tagVersion("v3.1.12"))
        assertEquals("10.0.0", SlotUpdatePolicy.tagVersion("v10.0.0"))
        assertNull(SlotUpdatePolicy.tagVersion("v3.0.0-beta1"))
        assertNull(SlotUpdatePolicy.tagVersion("v03.0.0"))
        assertNull(SlotUpdatePolicy.tagVersion("v2.9.9"))
        // A 2.2.2-fork.N install is offered 3.0.0, and 3.x moves on normally.
        assertTrue(SlotUpdatePolicy.eligible("2.2.2-fork.44", "3.0.0", prerelease = false))
        assertTrue(SlotUpdatePolicy.eligible("3.0.0", "3.0.1", prerelease = false))
        assertFalse(SlotUpdatePolicy.eligible("3.0.0", "2.2.2-fork.99", prerelease = false))
        assertFalse(SlotUpdatePolicy.eligible("3.0.1", "3.0.0", prerelease = false))
        assertEquals(3, SlotUpdatePolicy.apkRank("slot-aj-3.0.0-arm64.apk", "3.0.0"))
        assertEquals(2, SlotUpdatePolicy.apkRank("slot-for-android-3.0.0-arm64.apk", "3.0.0"))
        assertEquals(0, SlotUpdatePolicy.apkRank("slot-aj-3.0.1-arm64.apk", "3.0.0"))
    }

    @Test fun newApkNameIsPreferredOverTheOldOne() {
        assertEquals(2, SlotUpdatePolicy.apkRank("slot-for-android-1.3.6-arm64.apk", "1.3.6"))
        assertEquals(1, SlotUpdatePolicy.apkRank("slot-for-konkr-1.3.6-arm64.apk", "1.3.6"))
        assertEquals(0, SlotUpdatePolicy.apkRank("slot-for-android-1.3.5-arm64.apk", "1.3.6"))
        assertEquals(0, SlotUpdatePolicy.apkRank("SHA256SUMS.txt", "1.3.6"))
    }

    @Test fun aRolledBackBuildStillParsesAndUpdates() {
        val stamped = "3.0.5 (rollback from 3.0.11)"
        assertNotNull(SlotUpdatePolicy.parse(stamped))
        assertTrue(SlotUpdatePolicy.newer("3.0.6", stamped))
        assertFalse(SlotUpdatePolicy.newer("3.0.5", stamped))
        assertNull(SlotUpdatePolicy.parse("(rollback from 3.0.11)"))
        assertNull(SlotUpdatePolicy.tagVersion("rollbacks"))
    }
}
