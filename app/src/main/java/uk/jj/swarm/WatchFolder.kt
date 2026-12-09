package uk.jj.swarm

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import uk.jj.swarm.engine.Engine
import java.io.File
import java.security.MessageDigest

internal object WatchFolder {
    data class Status(val folder: String? = null, val detail: String = "Choose a folder to grant access.")
    val status = MutableStateFlow(Status())
    private var observedTree: Uri? = null
    private val observations = mutableMapOf<String, String>()
    private val importedDocuments = mutableMapOf<String, Pair<Long, Long>>()
    private var scanOffset = 0

    fun selected(ctx: Context): Uri? {
        val uri = Prefs.getS("watchTree", "").takeIf(String::isNotBlank)?.let(Uri::parse) ?: return null
        return uri.takeIf { ctx.contentResolver.persistedUriPermissions.any { grant -> grant.uri == uri && grant.isReadPermission } }
    }

    @Synchronized fun select(ctx: Context, uri: Uri): Boolean {
        val resolver = ctx.contentResolver
        val old = selected(ctx)
        if (!runCatching { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess) return false
        Prefs.setS("watchTree", uri.toString())
        if (old != null && old != uri) runCatching { resolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        observations.clear()
        updateStatus(ctx)
        return true
    }

    fun updateStatus(ctx: Context) {
        val tree = selected(ctx)
        if (tree == null) {
            status.value = Status(detail = "Choose a folder to grant access. Older folder paths need a new selection.")
        } else {
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val folder = runCatching {
                ctx.contentResolver.query(root, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull()
            status.value = if (folder == null) Status(detail = "The selected folder is unavailable. Reconnect it or choose another.")
            else Status(folder, "Ready to import completed .torrent files up to 8 MB.")
        }
    }

    private data class Candidate(val id: String, val name: String, val size: Long, val modified: Long)
    private fun rows(ctx: Context, tree: Uri): List<Candidate> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val fields = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        return ctx.contentResolver.query(children, fields, null, null, null)?.use { cursor ->
            buildList<Candidate> {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(1).orEmpty()
                    if (name.endsWith(".torrent", true)) add(Candidate(cursor.getString(0), name,
                        if (cursor.isNull(2)) -1L else cursor.getLong(2), cursor.getLong(3)))
                }
            }
        } ?: error("No readable directory")
    }

    @Synchronized fun scan(ctx: Context) {
        val tree = selected(ctx) ?: run { updateStatus(ctx); return }
        if (observedTree != tree) {
            observedTree = tree
            observations.clear()
            importedDocuments.clear()
            scanOffset = 0
        }
        val file = AtomicFile(File(ctx.filesDir, "watch-imports.json"))
        val completed = runCatching { JSONObject(file.readFully().decodeToString()) }.getOrElse { JSONObject() }
        val problems = mutableListOf<String>()
        var attempts = 0
        try {
            val entries = rows(ctx, tree).sortedBy { it.id }
            val ids = entries.mapTo(HashSet()) { it.id }
            observations.keys.retainAll(ids)
            importedDocuments.keys.retainAll(ids)
            val awaitingImport = entries.filter {
                it.modified <= 0L || it.size < 0L || importedDocuments[it.id] != (it.modified to it.size)
            }
            val offset = scanOffset.takeIf { it < awaitingImport.size } ?: 0
            val batch = awaitingImport.drop(offset).take(40)
            scanOffset = offset + batch.size
            for (entry in batch) {
                if (entry.size > Actions.MAX_TORRENT_BYTES) {
                    observations.remove(entry.id)
                    if (problems.size < 3) {
                        problems.add("${entry.name} exceeds 8 MB")
                    }
                    continue
                }
                val item = DocumentsContract.buildDocumentUriUsingTree(tree, entry.id)
                val bytes = try {
                    ctx.contentResolver.openInputStream(item)?.use(Actions::readTorrent) ?: error("Unavailable")
                } catch (_: Actions.TorrentTooLarge) {
                    observations.remove(entry.id)
                    if (problems.size < 3) {
                        problems.add("${entry.name} exceeds 8 MB")
                    }
                    continue
                } catch (_: Exception) {
                    observations.remove(entry.id)
                    if (problems.size < 3) {
                        problems.add("${entry.name} is unreadable")
                    }
                    continue
                }
                if (entry.size >= 0 && entry.size != bytes.size.toLong()) {
                    observations.remove(entry.id)
                    continue
                }
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                if (completed.optBoolean(digest)) {
                    importedDocuments[entry.id] = entry.modified to entry.size
                    continue
                }
                val stamp = "${entry.modified}:${bytes.size}:$digest"
                if (observations.put(entry.id, stamp) != stamp || attempts >= 20) continue
                attempts++
                if (Engine.addTorrentBytes(bytes, "Watch folder") == null) {
                    if (problems.size < 3) {
                        problems.add("${entry.name} could not be queued")
                    }
                    continue
                }
                completed.put(digest, true)
                val out = file.startWrite()
                try {
                    out.write(completed.toString().encodeToByteArray())
                    file.finishWrite(out)
                } catch (error: Exception) {
                    file.failWrite(out)
                    throw error
                }
                importedDocuments[entry.id] = entry.modified to entry.size
                Ui.say("Added from your watch folder: ${entry.name}")
            }
            if (status.value.folder == null) updateStatus(ctx)
            val previous = status.value
            status.value = previous.copy(detail = problems.joinToString(" · ").ifBlank { "Ready to import completed .torrent files up to 8 MB." })
        } catch (_: Exception) {
            status.value = Status(detail = "Could not read the watch folder. Reconnect it or choose another.")
        }
    }
}
