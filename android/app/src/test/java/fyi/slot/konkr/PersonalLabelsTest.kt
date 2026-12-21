package fyi.slot.konkr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream

class PersonalLabelsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val png = byteArrayOf(0x52, 0x49, 0x46, 0x46, 1, 2, 3, 4, 5, 6)

    @Test fun pocketSystemsHaveAFolderOthersDoNot() {
        assertEquals("ws", PersonalLabels.folder(Systems.WS))
        assertEquals("ngp", PersonalLabels.folder(Systems.NGP))
        assertNull(PersonalLabels.folder(Systems.NES))
        assertNull(PersonalLabels.folder(Systems.NEOGEO))
    }

    @Test fun assetPathIsUpperCaseCrcAndRejectsMalformed() {
        assertEquals("personal/labels/ws/0A1B2C3D.webp", PersonalLabels.assetPath(Systems.WS, "0a1b2c3d"))
        assertEquals("personal/labels/ngp/DEADBEEF.webp", PersonalLabels.assetPath(Systems.NGP, "DEADBEEF"))
        assertNull(PersonalLabels.assetPath(Systems.MD, "DEADBEEF"))
        assertNull(PersonalLabels.assetPath(Systems.WS, "../../x"))
        assertNull(PersonalLabels.assetPath(Systems.WS, "DEADBEE"))
    }

    @Test fun findTriesEachChecksumAndReturnsTheFirstHit() {
        val asked = mutableListOf<String>()
        val open: (String) -> java.io.InputStream? = { path ->
            asked += path
            if (path.endsWith("22222222.webp")) ByteArrayInputStream(png) else null
        }
        assertArrayEquals(png, PersonalLabels.find(open, Systems.WS, listOf("11111111", "22222222", "33333333")))
        assertEquals(2, asked.size)
    }

    @Test fun findMissesForOtherSystemsAndOversizeFiles() {
        val open: (String) -> java.io.InputStream? = { ByteArrayInputStream(png) }
        assertNull(PersonalLabels.find(open, Systems.SNES, listOf("11111111")))
        assertNull(PersonalLabels.find(open, Systems.WS, listOf("11111111"), max = 4))
        assertNull(PersonalLabels.find({ throw java.io.IOException("x") }, Systems.WS, listOf("11111111")))
    }

    @Test fun resetKeyNamesTheBundle() {
        assertEquals("_pocket_labels_none_2", PersonalLabels.resetKey(""))
        assertEquals("_pocket_labels_ab12_2", PersonalLabels.resetKey("ab12"))
    }

    @Test fun onlyALabelEqualToTheAutomaticCopyIsReplaceable() {
        val real = tmp.newFolder("real")
        val label = tmp.newFile("label.png")
        label.writeBytes(png)
        java.io.File(real, "AAAAAAAA.png").writeBytes(png)
        assertTrue(PersonalLabels.isUnchangedAuto(label, real, listOf("BBBBBBBB", "AAAAAAAA")))
        label.writeBytes(png + 7) // made by someone else
        assertFalse(PersonalLabels.isUnchangedAuto(label, real, listOf("AAAAAAAA")))
        assertFalse(PersonalLabels.isUnchangedAuto(java.io.File(real, "none.png"), real, listOf("AAAAAAAA")))
        label.writeBytes(png)
        assertFalse(PersonalLabels.isUnchangedAuto(label, real, emptyList()))
    }

    @Test fun titleCandidatesTakeTheBestPickAndItsNearEquals() {
        // Real scores for "Digimon Adventure 02 - Tag Tamers (English v1.4.5)".
        val picks = listOf(1.04 to "AAAAAAAA", 1.03 to "BBBBBBBB", 0.81 to "CCCCCCCC")
        assertEquals(listOf("AAAAAAAA", "BBBBBBBB"), PersonalLabels.titleCandidates(picks))
    }

    @Test fun aLowScoringBestPickIsStillUsedAboveTheFloorButNeverBelow() {
        assertEquals(listOf("AAAAAAAA"), PersonalLabels.titleCandidates(listOf(0.60 to "AAAAAAAA", 0.55 to "BBBBBBBB")))
        assertTrue(PersonalLabels.titleCandidates(listOf(0.53 to "AAAAAAAA", 0.52 to "BBBBBBBB")).isEmpty())
        assertTrue(PersonalLabels.titleCandidates(emptyList()).isEmpty())
        assertEquals(listOf("BBBBBBBB"), PersonalLabels.titleCandidates(listOf(0.9 to null, 0.89 to "BBBBBBBB")))
    }
}
