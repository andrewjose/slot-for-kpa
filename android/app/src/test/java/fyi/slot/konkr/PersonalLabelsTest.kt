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
        assertEquals("_pocket_labels_none", PersonalLabels.resetKey(""))
        assertEquals("_pocket_labels_ab12", PersonalLabels.resetKey("ab12"))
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
}
