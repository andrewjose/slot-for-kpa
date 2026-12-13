package fyi.slot.konkr

import fyi.slot.konkr.RetroArchStorage.FolderSaveAction
import fyi.slot.konkr.RetroArchStorage.FolderSaveChoice
import fyi.slot.konkr.RetroArchStorage.SharedGbaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Issue #116: a save put in the save folder outside slot. is not silently
 *  covered by slot.'s own state any more. */
class FolderSaveChangeTest {
    private val slotSave = ByteArray(8192) { 1 }
    private val pasted = ByteArray(8192) { 2 }
    private val print = { bytes: ByteArray -> RetroArchStorage.digestOf(bytes) }

    @Test fun aPastedSaveAsksWhenSlotWouldResumeItsOwnState() {
        assertEquals(FolderSaveAction.ASK, RetroArchStorage.folderSaveAction(
            pasted, slotSave, print(slotSave), resumable = true, stateOutside = false))
    }

    @Test fun aGameNeverPlayedInSlotJustUsesTheFolderSave() {
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(
            pasted, null, null, resumable = false, stateOutside = false))
    }

    @Test fun anOlderSaveIsSeenToo() {
        // Contents, never dates: an older save pasted back still asks.
        val older = ByteArray(8192) { 0 }
        assertEquals(FolderSaveAction.ASK, RetroArchStorage.folderSaveAction(
            older, slotSave, print(slotSave), resumable = true, stateOutside = false))
    }

    @Test fun retroArchWithItsOwnAutoStateResumesItWithoutAsking() {
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(
            pasted, slotSave, print(slotSave), resumable = true, stateOutside = true))
    }

    @Test fun whatSlotWroteItselfNeverAsks() {
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(
            slotSave, slotSave, print(slotSave), resumable = true, stateOutside = false))
    }

    @Test fun aTradeWhoseExportFailedIsNotLostAtTheNextStart() {
        val beforeTrade = slotSave
        val afterTrade = ByteArray(8192) { 3 }
        // The folder still holds what slot. last synced; slot.'s copy has the trade.
        assertEquals(FolderSaveAction.KEEP_SLOT_SAVE, RetroArchStorage.folderSaveAction(
            beforeTrade, afterTrade, print(beforeTrade), resumable = true, stateOutside = false))
    }

    @Test fun shareCoreSavesMirrorsNeverAskNorKeepTheOlderPrivateCopy() {
        // gpSP played; slot. wrote the mGBA mirror; mGBA's private copy is older.
        val mirror = pasted
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(
            mirror, slotSave, print(mirror), resumable = true, stateOutside = false,
            shared = true))
        // Before 2.4.2 (no print), the shared journal says it is slot.'s.
        val journal = ByteArray(131072) { 0xff.toByte() }.also { mirror.copyInto(it) }
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(
            mirror, slotSave, null, resumable = true, stateOutside = false,
            shared = true, journal = journal))
    }

    @Test fun beforeAnyPrintTheFolderIsComparedWithSlotsCopy() {
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(
            slotSave, slotSave.copyOf(), null, resumable = true, stateOutside = false))
        assertEquals(FolderSaveAction.ASK, RetroArchStorage.folderSaveAction(
            pasted, slotSave, null, resumable = true, stateOutside = false))
    }

    @Test fun aStatePutInTheFolderIsSeenWhateverItsDate() {
        val state = ByteArray(64) { 4 }
        val other = ByteArray(64) { 5 }
        assertFalse(RetroArchStorage.stateChangedOutside(null, print(state), null))
        assertFalse(RetroArchStorage.stateChangedOutside(state, print(state), null))
        assertTrue(RetroArchStorage.stateChangedOutside(other, print(state), null))
        // No print yet: slot.'s own export decides.
        assertFalse(RetroArchStorage.stateChangedOutside(state, null, matchesSlotExport = true))
        assertTrue(RetroArchStorage.stateChangedOutside(state, null, matchesSlotExport = false))
        assertTrue(RetroArchStorage.stateChangedOutside(state, null, matchesSlotExport = null))
    }

    @Test fun printsBelongToOneFolder() {
        val files = Files.createTempDirectory("slot-files").toFile()
        try {
            RetroArchStorage.rememberSynced(files, "tree-a", "mGBA", "Game.srm", slotSave)
            assertEquals(print(slotSave),
                RetroArchStorage.lastSynced(files, "tree-a", "mGBA", "Game.srm"))
            assertNull(RetroArchStorage.lastSynced(files, "tree-b", "mGBA", "Game.srm"))
            assertNull(RetroArchStorage.lastSynced(files, "tree-a", "gpSP", "Game.srm"))
        } finally {
            files.deleteRecursively()
        }
    }

    // 3.0.17 WP5: a save put in the folder by Restore or Import is adopted
    // at the next launch, without asking and without resuming over it.

    @Test fun theRomIdentityIsTheSha256OfTheUri() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            RetroArchStorage.romIdentity("abc"))
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AROMs/document/x.gba"
        assertEquals(RetroArchStorage.digestOf(uri.toByteArray(Charsets.UTF_8)),
            RetroArchStorage.romIdentity(uri))
    }

    @Test fun theAdoptMarkerSitsBesideTheOtherLaunchMarkers() {
        val files = File("/files")
        val uri = "content://x/tree/a/document/Game.gba"
        val id = RetroArchStorage.romIdentity(uri)
        assertEquals(File(files, "Saves/$id.mgba.adopt-folder.once"),
            RetroArchStorage.adoptMarker(files, uri, "mGBA"))
        assertEquals(File(files, "Saves/$id.genesis_plus_gx.adopt-folder.once"),
            RetroArchStorage.adoptMarker(files, uri, "Genesis Plus GX"))
    }

    @Test fun withoutTheMarkerNothingChanges() {
        for (action in FolderSaveAction.values()) {
            assertEquals(action, RetroArchStorage.adoptAction(action, markerPresent = false))
            for (asked in listOf(null, FolderSaveChoice.USE_FOLDER, FolderSaveChoice.RESUME)) {
                assertEquals(asked, RetroArchStorage.adoptChoice(action, false, asked))
            }
        }
    }

    @Test fun theMarkerAnswersTheQuestionWithTheFolderSave() {
        assertEquals(FolderSaveAction.ASK,
            RetroArchStorage.adoptAction(FolderSaveAction.ASK, markerPresent = true))
        for (asked in listOf(null, FolderSaveChoice.USE_FOLDER, FolderSaveChoice.RESUME)) {
            assertEquals(FolderSaveChoice.USE_FOLDER,
                RetroArchStorage.adoptChoice(FolderSaveAction.ASK, true, asked))
        }
    }

    @Test fun theMarkerUsesTheFolderSaveSlotWouldKeepBack() {
        // The restore wrote what the folder held at the last sync, while
        // slot.'s private copy differs: the restored save still wins.
        val action = RetroArchStorage.adoptAction(FolderSaveAction.KEEP_SLOT_SAVE, true)
        assertEquals(FolderSaveAction.ASK, action)
        assertEquals(FolderSaveChoice.USE_FOLDER, RetroArchStorage.adoptChoice(action, true, null))
    }

    @Test fun theMarkerLeavesNothingToDoAlone() {
        assertEquals(FolderSaveAction.NONE,
            RetroArchStorage.adoptAction(FolderSaveAction.NONE, markerPresent = true))
        assertNull(RetroArchStorage.adoptChoice(FolderSaveAction.NONE, true, null))
    }

    @Test fun theMarkerIsConsumedByOneLaunch() {
        val files = Files.createTempDirectory("slot-files").toFile()
        try {
            val uri = "content://x/tree/a/document/Game.gba"
            val marker = RetroArchStorage.adoptMarker(files, uri, "mGBA")
            RetroArchStorage.stage(marker, byteArrayOf(1))
            // The same steps importBeforeLaunch takes.
            fun launch(found: FolderSaveAction): Pair<FolderSaveAction, FolderSaveChoice?> {
                val adopt = marker.isFile
                val action = RetroArchStorage.adoptAction(found, adopt)
                val choice = RetroArchStorage.adoptChoice(action, adopt, null)
                if (adopt) marker.delete()
                return action to choice
            }
            assertEquals(FolderSaveAction.ASK to FolderSaveChoice.USE_FOLDER,
                launch(FolderSaveAction.KEEP_SLOT_SAVE))
            assertFalse(marker.exists())
            assertEquals(FolderSaveAction.KEEP_SLOT_SAVE to null,
                launch(FolderSaveAction.KEEP_SLOT_SAVE))
            assertEquals(FolderSaveAction.ASK to null, launch(FolderSaveAction.ASK))
            // Another core's marker for the same ROM is its own.
            RetroArchStorage.stage(RetroArchStorage.adoptMarker(files, uri, "gpSP"), byteArrayOf(1))
            assertFalse(marker.exists())
        } finally {
            files.deleteRecursively()
        }
    }

    @Test fun markStateStaleWritesTheMarkerTheNativeSideReads() {
        val files = Files.createTempDirectory("slot-files").toFile()
        try {
            val uri = "content://x/tree/a/document/Game.gb"
            RetroArchStorage.markStateStale(files, uri, "Gambatte")
            val id = RetroArchStorage.romIdentity(uri)
            assertTrue(File(files, "Saves/$id.gambatte.state-stale.once").isFile)
            RetroArchStorage.markStateStale(files, uri, "Gambatte") // idempotent
            assertTrue(File(files, "Saves/$id.gambatte.state-stale.once").isFile)
        } finally {
            files.deleteRecursively()
        }
    }

    @Test fun sharedGbaTakesTheAdoptedSave() {
        val restored = ByteArray(32768) { 7 }
        val peer = ByteArray(32768) { 8 }
        val published = ByteArray(32768) { 9 }
        // Would be a conflict, or the peer: adopted, this core's save wins.
        assertEquals(SharedGbaSource.CONFLICT,
            RetroArchStorage.chooseGbaSource(restored, peer, published))
        assertEquals(SharedGbaSource.OWN,
            RetroArchStorage.chooseGbaSource(restored, peer, published, adoptOwn = true))
        assertEquals(SharedGbaSource.OTHER,
            RetroArchStorage.chooseGbaSource(restored, peer, restored))
        assertEquals(SharedGbaSource.OWN,
            RetroArchStorage.chooseGbaSource(restored, peer, restored, adoptOwn = true))
        assertEquals(SharedGbaSource.OWN,
            RetroArchStorage.chooseGbaSource(restored, null, null, adoptOwn = true))
        // Nothing of its own to adopt: the usual choice.
        assertEquals(SharedGbaSource.OTHER,
            RetroArchStorage.chooseGbaSource(null, peer, null, adoptOwn = true))
        assertEquals(SharedGbaSource.NONE,
            RetroArchStorage.chooseGbaSource(null, null, null, adoptOwn = true))
        // Unchanged without the marker (resolveSharedGbaConflict's call).
        assertEquals(SharedGbaSource.OWN,
            RetroArchStorage.chooseGbaSource(peer, restored, restored))
    }
}
