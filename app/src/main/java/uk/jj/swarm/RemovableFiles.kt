package uk.jj.swarm

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/** Grants read access to a single file inside a mounted app-specific removable download folder. */
class RemovableFiles : ContentProvider() {
    companion object {
        private fun roots(context: Context): List<File> {
            val primary = context.getExternalFilesDir(null)?.canonicalFile
            return context.getExternalFilesDirs(null).filterNotNull().map { it.canonicalFile }
                .filter { it != primary }.map { File(it, "Downloads").canonicalFile }
        }

        fun uri(context: Context, file: File): Uri {
            val canonical = file.canonicalFile
            val root = roots(context).firstOrNull { canonical.path.startsWith(it.path + File.separator) }
                ?: throw FileNotFoundException("File is outside removable download storage")
            if (!canonical.isFile) throw FileNotFoundException("File is unavailable")
            return Uri.Builder().scheme("content").authority(BuildConfig.APPLICATION_ID + ".removable")
                .appendPath(root.path).appendPath(canonical.relativeTo(root).path).build()
        }
    }

    override fun onCreate() = true

    private fun resolve(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException()
        val parts = uri.pathSegments
        if (parts.size != 2) throw FileNotFoundException()
        val root = roots(ctx).firstOrNull { it.path == parts[0] } ?: throw FileNotFoundException()
        val file = File(root, parts[1]).canonicalFile
        if (!file.path.startsWith(root.path + File.separator) || !file.isFile) throw FileNotFoundException()
        return file
    }

    override fun getType(uri: Uri): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(resolve(uri).extension.lowercase()) ?: "application/octet-stream"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
                       sortOrder: String?): Cursor {
        val file = resolve(uri)
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) file.name else file.length() })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read-only file")
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
