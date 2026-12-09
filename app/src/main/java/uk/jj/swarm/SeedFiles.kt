package uk.jj.swarm

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.ensureActive

/** Makes an app-owned copy of a document or tree expressly selected for seeding. */
object SeedFiles {
    suspend fun stage(context: Context, uri: Uri, tree: Boolean): File? {
        val root = File(context.filesDir, "seeding/${UUID.randomUUID()}")
        return try {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val resolver = context.contentResolver
                if (tree) {
                    val id = DocumentsContract.getTreeDocumentId(uri)
                    val picked = DocumentsContract.buildDocumentUriUsingTree(uri, id)
                    val target = File(root, name(resolver, picked))
                    copyTree(resolver, uri, id, target)
                    target
                } else File(root, name(resolver, uri)).also { copy(resolver, uri, it) }
            }
            result
        } catch (e: Exception) {
            root.deleteRecursively()
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    private fun name(resolver: ContentResolver, uri: Uri) =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) safeName(cursor.getString(0)) else null
        } ?: "Selected files"

    private fun safeName(value: String?): String =
        value.orEmpty().map { ch -> if (ch == '/' || ch == '\\' || ch.isISOControl()) '_' else ch }
            .joinToString("").trim().take(180).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "File"

    private suspend fun copyTree(resolver: ContentResolver, tree: Uri, start: String, dest: File) {
        val entries = ArrayDeque<Triple<String, File, Int>>().apply { add(Triple(start, dest, 0)) }
        val visited = hashSetOf<String>()
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        var copied = 0
        while (entries.isNotEmpty()) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val (id, folder, depth) = entries.removeFirst()
            if (!visited.add(id) || depth > 64 || !folder.mkdirs() && !folder.isDirectory) throw IOException("Cannot copy folder")
            val listing = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            resolver.query(listing, cols, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (++copied > 20_000) throw IOException("Too many files in the selected folder")
                    val child = cursor.getString(0)
                    val target = Store.freeName(folder, safeName(cursor.getString(1)))
                    if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (!target.mkdir()) throw IOException("Cannot create folder")
                        entries.add(Triple(child, target, depth + 1))
                    } else copy(resolver, DocumentsContract.buildDocumentUriUsingTree(tree, child), target)
                }
            } ?: throw IOException("Cannot read selected folder")
        }
    }

    private suspend fun copy(resolver: ContentResolver, uri: Uri, dest: File) {
        dest.parentFile?.mkdirs()
        resolver.openInputStream(uri)?.use { input ->
            dest.outputStream().buffered().use { output ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val length = input.read(buffer)
                    if (length < 0) break
                    output.write(buffer, 0, length)
                }
            }
        } ?: throw IOException("Cannot read selected file")
    }
}
