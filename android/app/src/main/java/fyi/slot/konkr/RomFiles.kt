package fyi.slot.konkr

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.ByteBuffer

/** [RomContent]'s files over the ROM folders. Reads only. */
internal class RomFiles(private val context: Context) : RomContent.Files {
    private val resolver get() = context.contentResolver

    override fun stat(uri: String): RomContent.Stat? = resolver.query(Uri.parse(uri),
        arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use {
        if (!it.moveToFirst() || it.isNull(0)) null
        else RomContent.Stat(it.getLong(0), if (it.isNull(1)) -1L else it.getLong(1))
    }

    override fun open(uri: String): InputStream = resolver.openInputStream(Uri.parse(uri)) ?: throw FileNotFoundException(uri)

    override fun read(uri: String, offset: Long, length: Int): ByteArray {
        val file = resolver.openFileDescriptor(Uri.parse(uri), "r") ?: throw FileNotFoundException(uri)
        return file.use { fd ->
            FileInputStream(fd.fileDescriptor).use { input ->
                val buffer = ByteBuffer.allocate(length)
                while (buffer.hasRemaining() && input.channel.read(buffer, offset + buffer.position()) >= 0) { /* more */ }
                buffer.array().copyOf(buffer.position())
            }
        }
    }

    /** Only where document ids are paths, as on Android's own storage. */
    override fun beside(uri: String, path: String): String? {
        val parts = path.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || ".." in parts) return null
        val sheet = Uri.parse(uri)
        val id = DocumentsContract.getDocumentId(sheet)
        if ('/' !in id) return null
        val tree = DocumentsContract.buildTreeDocumentUri(sheet.authority, DocumentsContract.getTreeDocumentId(sheet))
        return DocumentsContract.buildDocumentUriUsingTree(tree, id.substringBeforeLast('/') + "/" + parts.joinToString("/")).toString()
    }
}
