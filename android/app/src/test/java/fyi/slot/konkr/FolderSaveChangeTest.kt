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

    @Test fun aSaveThatNeverReachedTheFolderIsNotReplacedUnseen() {
        val mine = ByteArray(8192) { 3 }
        // The folder changed too, and there is no state to resume: this used to take the folder's.
        assertEquals(FolderSaveAction.ASK, RetroArchStorage.folderSaveAction(
            pasted, mine, print(slotSave), resumable = false, stateOutside = false, uncopied = true))
        assertEquals(FolderSaveAction.ASK, RetroArchStorage.folderSaveAction(
            pasted, mine, print(slotSave), resumable = true, stateOutside = true, uncopied = true))
        // Shared GBA saves: this core's own newer save, not a copy left behind.
        assertEquals(FolderSaveAction.KEEP_SLOT_SAVE, RetroArchStorage.folderSaveAction(
            slotSave, mine, print(slotSave), resumable = true, stateOutside = false, shared = true, uncopied = true))
        // It did arrive, or nothing is there.
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(
            mine, mine.copyOf(), print(mine), resumable = true, stateOutside = false, uncopied = true))
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(
            null, mine, print(slotSave), resumable = true, stateOutside = false, uncopied = true))
    }

    @Test fun aPrintSaysWhenTheFolderWasLastSeen() {
        val files = Files.createTempDirectory("slot-files").toFile()
        try {
            RetroArchStorage.rememberSynced(files, "tree", "mGBA", "Game.state.auto", slotSave)
            val seen = RetroArchStorage.syncPrint(files, "mGBA", "Game.state.auto")
            seen.setLastModified(1_000_000L)
            val export = File(files, "export").apply { writeBytes(pasted); setLastModified(2_000_000L) }
            assertTrue(FolderCopies.writtenSince(export, seen))
            // Copied, with the same bytes as the time before: seen again all the same.
            RetroArchStorage.rememberSynced(files, "tree", "mGBA", "Game.state.auto", slotSave)
            assertFalse(FolderCopies.writtenSince(export, seen))
        } finally {
            files.deleteRecursively()
        }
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

    @Test fun theAdoptMarkerSitsBesideTheOtherLaunchMarkers() {
        val files = File("/files")
        val id = "ab".repeat(32) // PrivateId of the save name: the same for every copy of the game
        assertEquals(File(files, "Saves/$id.mgba.adopt-folder.once"),
            RetroArchStorage.adoptMarker(files, id, "mGBA"))
        assertEquals(File(files, "Saves/$id.genesis_plus_gx.adopt-folder.once"),
            RetroArchStorage.adoptMarker(files, id, "Genesis Plus GX"))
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
            val id = "ab".repeat(32)
            val marker = RetroArchStorage.adoptMarker(files, id, "mGBA")
            RetroArchStorage.stage(marker, RetroArchStorage.adoptMarkerContent(pasted))
            // The same steps importBeforeLaunch takes (the folder still holds the restored save).
            fun launch(found: FolderSaveAction): Pair<FolderSaveAction, FolderSaveChoice?> {
                val adopt = marker.isFile &&
                    RetroArchStorage.adoptMarkerMatches(marker.readBytes(), pasted)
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
            RetroArchStorage.stage(RetroArchStorage.adoptMarker(files, id, "gpSP"),
                RetroArchStorage.adoptMarkerContent(pasted))
            assertFalse(marker.exists())
        } finally {
            files.deleteRecursively()
        }
    }

    // Review M7: the marker holds the hash of the save Restore or Import wrote.

    @Test fun theMarkerHoldsTheHashOfTheWrittenSave() {
        assertEquals(RetroArchStorage.digestOf(pasted),
            String(RetroArchStorage.adoptMarkerContent(pasted), Charsets.UTF_8))
        assertEquals(RetroArchStorage.ADOPT_NO_SRM,
            String(RetroArchStorage.adoptMarkerContent(null), Charsets.UTF_8))
        assertEquals(RetroArchStorage.ADOPT_NO_SRM,
            String(RetroArchStorage.adoptMarkerContent(ByteArray(0)), Charsets.UTF_8))
    }

    @Test fun theMarkerCountsOnlyWhileTheFolderStillHasThatSave() {
        val marker = RetroArchStorage.adoptMarkerContent(pasted)
        assertTrue(RetroArchStorage.adoptMarkerMatches(marker, pasted))
        // A trailing newline (an editor, a sync tool) does not matter.
        assertTrue(RetroArchStorage.adoptMarkerMatches(marker + '\n'.code.toByte(), pasted))
        // The folder save changed since (a later sync, a paste): not adopted.
        assertFalse(RetroArchStorage.adoptMarkerMatches(marker, slotSave))
        assertFalse(RetroArchStorage.adoptMarkerMatches(marker, null))
        // Extras only: no .srm was there and none is now.
        val none = RetroArchStorage.adoptMarkerContent(null)
        assertTrue(RetroArchStorage.adoptMarkerMatches(none, null))
        assertTrue(RetroArchStorage.adoptMarkerMatches(none, ByteArray(0)))
        assertFalse(RetroArchStorage.adoptMarkerMatches(none, pasted))
        // A marker of an earlier build (one byte, no hash), garbage or nothing: not adopted.
        assertFalse(RetroArchStorage.adoptMarkerMatches(byteArrayOf(1), pasted))
        assertFalse(RetroArchStorage.adoptMarkerMatches("xyz".toByteArray(), pasted))
        assertFalse(RetroArchStorage.adoptMarkerMatches(null, pasted))
        assertFalse(RetroArchStorage.adoptMarkerMatches(ByteArray(4096) { 'a'.code.toByte() }, pasted))
    }

    @Test fun aStaleMarkerLeavesTheFolderQuestionToThePlayer() {
        // A save Restore wrote, then the folder changed again before the next launch.
        val marker = RetroArchStorage.adoptMarkerContent(pasted)
        val changedAgain = ByteArray(8192) { 3 }
        val adopt = RetroArchStorage.adoptMarkerMatches(marker, changedAgain)
        assertFalse(adopt)
        assertEquals(FolderSaveAction.ASK,
            RetroArchStorage.adoptAction(FolderSaveAction.ASK, adopt))
        assertNull(RetroArchStorage.adoptChoice(FolderSaveAction.ASK, adopt, null))
    }

    // Review M3: extras (.nv/.mcr/.flash/.ngf) Restore or Import put in the folder.

    @Test fun folderExtrasComeInOnlyWhenThereIsNoPrivateCopyOrTheyWereAdopted() {
        val files = Files.createTempDirectory("slot-files").toFile()
        try {
            val local = File(files, "Saves/Geolith/Game.nv")
            val backups = File(files, "Saves/FolderBackups/Geolith")
            val own = byteArrayOf(1, 2, 3)
            val restored = byteArrayOf(4, 5, 6)
            // No private copy: the folder's comes in, adopted or not.
            assertTrue(RetroArchStorage.bringInFolderExtra(local, restored, false, backups, "Game", 7L))
            assertTrue(restored.contentEquals(local.readBytes()))
            // A private copy and no marker: the private one is the live save and stays.
            RetroArchStorage.stage(local, own)
            assertFalse(RetroArchStorage.bringInFolderExtra(local, restored, false, backups, "Game", 8L))
            assertTrue(own.contentEquals(local.readBytes()))
            assertFalse(backups.exists())
            // Adopted: the private copy is kept in FolderBackups, then replaced.
            assertTrue(RetroArchStorage.bringInFolderExtra(local, restored, true, backups, "Game", 9L))
            assertTrue(restored.contentEquals(local.readBytes()))
            assertTrue(own.contentEquals(File(backups, "Game.9.nv").readBytes()))
            // Adopted but identical, or nothing in the folder: nothing happens.
            assertFalse(RetroArchStorage.bringInFolderExtra(local, restored, true, backups, "Game", 10L))
            assertFalse(RetroArchStorage.bringInFolderExtra(local, null, true, backups, "Game", 11L))
            assertFalse(RetroArchStorage.bringInFolderExtra(local, ByteArray(0), true, backups, "Game", 12L))
            assertTrue(restored.contentEquals(local.readBytes()))
            assertEquals(listOf("Game.9.nv"), backups.list()!!.sorted())
        } finally {
            files.deleteRecursively()
        }
    }

    // A newer extra in the folder was ignored at launch and written over at eject.

    @Test fun aNewerExtraInTheFolderIsUsedOrAskedAboutNeverIgnored() {
        val use = { folder: ByteArray?, own: ByteArray?, last: ByteArray?, resumes: Boolean ->
            RetroArchStorage.extraUse(folder, own, last?.let(print)) { resumes }
        }
        val old = ByteArray(8192) { 3 }
        // Only the folder's changed: used, or asked about when slot.'s state would cover it.
        assertEquals(FolderCopies.StateUse.FOLDER, use(pasted, slotSave, slotSave, false))
        assertEquals(FolderCopies.StateUse.ASK, use(pasted, slotSave, slotSave, true))
        // Both changed, or slot. never saw this folder's: asked, with or without a state.
        assertEquals(FolderCopies.StateUse.ASK, use(pasted, slotSave, old, false))
        assertEquals(FolderCopies.StateUse.ASK, use(pasted, slotSave, null, false))
        // Only slot.'s changed (the copy failed), the same, a cut-off copy, or none: slot.'s own.
        assertEquals(FolderCopies.StateUse.OWN, use(old, slotSave, old, true))
        assertEquals(FolderCopies.StateUse.OWN, use(slotSave, slotSave, null, true))
        assertEquals(FolderCopies.StateUse.OWN, use(slotSave.copyOf(100), slotSave, old, true))
        assertEquals(FolderCopies.StateUse.OWN, use(null, slotSave, old, true))
        assertEquals(FolderCopies.StateUse.OWN, use(ByteArray(0), slotSave, old, true))
        // None here yet: the folder's.
        assertEquals(FolderCopies.StateUse.FOLDER, use(pasted, null, null, true))
    }

    // Round B: one save name for the copies in two folders, and Clean Up.

    @Test fun anExtraSeenInAnotherCopysFolderIsAskedAbout() {
        val files = Files.createTempDirectory("slot-files").toFile()
        try {
            RetroArchStorage.rememberSynced(files, "tree-a", "Geolith", "Game.nv", slotSave)
            val use = { tree: String -> RetroArchStorage.extraUse(pasted, slotSave,
                RetroArchStorage.lastSynced(files, tree, "Geolith", "Game.nv")) { false } }
            assertEquals(FolderCopies.StateUse.FOLDER, use("tree-a"))
            // The first copy is in another folder now: which of the two is newer is not known.
            assertEquals(FolderCopies.StateUse.ASK, use("tree-b"))
        } finally { files.deleteRecursively() }
    }

    @Test fun cleanUpForgetsWhatWasSeenOfEverySaveFile() {
        val files = Files.createTempDirectory("slot-files").toFile()
        try {
            for ((core, exts) in mapOf("Geolith" to listOf("nv", "mcr"), "Beetle NeoPop" to listOf("flash"),
                "RACE" to listOf("ngf"), "mGBA" to listOf("srm", "rtc", "state.auto"))) {
                for (ext in exts) for (stem in listOf("Game", "Game [1a2b3c4d]")) {
                    RetroArchStorage.rememberSynced(files, "tree", core, "$stem.$ext", slotSave)
                }
                RetroArchStorage.forgetSynced(files, core, "Game")
                for (ext in exts) {
                    assertNull("$core $ext", RetroArchStorage.lastSynced(files, "tree", core, "Game.$ext"))
                    assertEquals(print(slotSave), RetroArchStorage.lastSynced(files, "tree", core, "Game [1a2b3c4d].$ext"))
                }
            }
            // The coded save won and the folder's was kept aside: slot.'s own replaces it, without a question.
            RetroArchStorage.keepOwn(files, "tree", "Geolith", "Game.nv", pasted)
            assertEquals(FolderCopies.StateUse.OWN, RetroArchStorage.extraUse(pasted, slotSave,
                RetroArchStorage.lastSynced(files, "tree", "Geolith", "Game.nv")) { true })
        } finally { files.deleteRecursively() }
    }

    @Test fun ejectKeepsASaveSlotHasNotSeen() {
        for (name in listOf("Game.srm", "Game.nv", "Game.mcr", "Game.flash", "Game.ngf")) {
            assertTrue(RetroArchStorage.changedSaveBackup(name, pasted, slotSave, print(slotSave))!!
                .matches(Regex(Regex.escape(name) + "\\.folder-\\d{8}-\\d{6}")))
            assertTrue(RetroArchStorage.changedSaveBackup(name, pasted, slotSave, null) != null)
            assertNull(RetroArchStorage.changedSaveBackup(name, pasted, slotSave, print(pasted)))
            assertNull(RetroArchStorage.changedSaveBackup(name, ByteArray(0), slotSave, null))
            assertNull(RetroArchStorage.changedSaveBackup(name, slotSave.copyOf(100), slotSave, null)) // cut off
        }
        // The clock changes at every launch, and states have their own rules.
        assertNull(RetroArchStorage.changedSaveBackup("Game.rtc", pasted, slotSave, null))
        assertNull(RetroArchStorage.changedSaveBackup("Game.state.auto", pasted, slotSave, null))
    }

    // Review N2: the marker names the extras Restore or Import wrote; only those are adopted.

    @Test fun theMarkerListsTheExtrasThatWereWritten() {
        val text = String(RetroArchStorage.adoptMarkerContent(pasted, listOf("srm", "MCR", "nv", "nv")), Charsets.UTF_8)
        assertEquals(RetroArchStorage.digestOf(pasted) + "\nexts=mcr,nv", text)
        val marker = text.toByteArray(Charsets.UTF_8)
        // Line 1 keeps its meaning.
        assertTrue(RetroArchStorage.adoptMarkerMatches(marker, pasted))
        assertFalse(RetroArchStorage.adoptMarkerMatches(marker, slotSave))
        assertEquals(setOf("mcr", "nv"), RetroArchStorage.adoptMarkerExtras(marker))
        // Extras only, no .srm in the folder.
        val none = RetroArchStorage.adoptMarkerContent(null, listOf("flash"))
        assertTrue(RetroArchStorage.adoptMarkerMatches(none, null))
        assertEquals(setOf("flash"), RetroArchStorage.adoptMarkerExtras(none))
        // No extras written: one line, as before.
        assertEquals(RetroArchStorage.digestOf(pasted),
            String(RetroArchStorage.adoptMarkerContent(pasted, listOf("srm")), Charsets.UTF_8))
    }

    @Test fun oldOrOddMarkersAdoptNoExtras() {
        val oneLine = RetroArchStorage.adoptMarkerContent(pasted)
        assertEquals(emptySet<String>(), RetroArchStorage.adoptMarkerExtras(oneLine))
        assertEquals(emptySet<String>(), RetroArchStorage.adoptMarkerExtras(oneLine + '\n'.code.toByte()))
        assertEquals(emptySet<String>(), RetroArchStorage.adoptMarkerExtras(null))
        assertEquals(emptySet<String>(), RetroArchStorage.adoptMarkerExtras(ByteArray(4096) { 'a'.code.toByte() }))
        // Tolerant: CRLF, spaces, junk entries dropped, unknown lines ignored.
        val crlf = (RetroArchStorage.digestOf(pasted) + "\r\nnote=x\r\nexts= nv , ../x ,,MCR\r\n").toByteArray()
        assertTrue(RetroArchStorage.adoptMarkerMatches(crlf, pasted))
        assertEquals(setOf("nv", "mcr"), RetroArchStorage.adoptMarkerExtras(crlf))
        // "exts=" on line 1 is not a hash: the marker does not count at all.
        assertFalse(RetroArchStorage.adoptMarkerMatches("exts=nv".toByteArray(), null))
    }

    @Test fun anExtraTheMarkerDoesNotNameKeepsThePrivateCopy() {
        // The launch passes adopt = (ext in the marker's exts) to bringInFolderExtra per file.
        val files = Files.createTempDirectory("slot-files").toFile()
        try {
            val backups = File(files, "Saves/FolderBackups/Geolith")
            val nv = File(files, "Saves/Geolith/Game.nv")
            val mcr = File(files, "Saves/Geolith/Game.mcr")
            RetroArchStorage.stage(nv, byteArrayOf(1))
            RetroArchStorage.stage(mcr, byteArrayOf(2))
            val marker = RetroArchStorage.adoptMarkerContent(pasted, listOf("nv"))
            val adopted = RetroArchStorage.adoptMarkerExtras(marker)
            for ((file, folder) in listOf(nv to byteArrayOf(9), mcr to byteArrayOf(8))) {
                RetroArchStorage.bringInFolderExtra(file, folder, file.extension in adopted, backups, "Game", 5L)
            }
            assertTrue(byteArrayOf(9).contentEquals(nv.readBytes()))
            assertTrue(byteArrayOf(2).contentEquals(mcr.readBytes()))
            assertEquals(listOf("Game.5.nv"), backups.list()!!.sorted())
        } finally {
            files.deleteRecursively()
        }
    }

    @Test fun aSaveLastSeenInAnotherFolderIsAskedAboutWithOrWithoutAResumePoint() {
        for (resumable in listOf(false, true)) for (stateOutside in listOf(false, true)) {
            fun action(folder: ByteArray?, own: ByteArray?) = RetroArchStorage.folderSaveAction(folder, own, null,
                resumable, stateOutside, elsewhere = true)
            assertEquals(FolderSaveAction.ASK, action(pasted, slotSave))
            assertEquals(FolderSaveAction.NONE, action(slotSave, slotSave))
            assertEquals(FolderSaveAction.NONE, action(null, slotSave))
        }
        // Nothing of slot.'s own to lose, and as before when it was never seen anywhere.
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(pasted, null, null, false, false, elsewhere = true))
        assertEquals(FolderSaveAction.NONE, RetroArchStorage.folderSaveAction(pasted, slotSave, null, false, false))
    }

    @Test fun markStateStaleWritesTheMarkerTheNativeSideReads() {
        val files = Files.createTempDirectory("slot-files").toFile()
        try {
            val id = "ab".repeat(32)
            RetroArchStorage.markStateStale(files, id, "Gambatte")
            assertTrue(File(files, "Saves/$id.gambatte.state-stale.once").isFile)
            RetroArchStorage.markStateStale(files, id, "Gambatte") // idempotent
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
