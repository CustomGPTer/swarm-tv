package uk.jj.swarm

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Where downloads live, and how they move between Swarm's private storage and the phone's gallery.
 *
 * Private: inside Swarm's own folder on the phone (Android/data/uk.jj.swarm/files/Downloads). The gallery,
 * music apps and other apps can't see it. Android deletes it if Swarm is uninstalled.
 * Gallery: Movies/Swarm, Music/Swarm or Pictures/Swarm, where the phone's own apps show it.
 * Older downloads kept in Download/Swarm count as in the gallery too.
 */
object Store {
    fun privateRoot(c: Context): File {
        val f = File(c.getExternalFilesDir(null) ?: c.filesDir, "Downloads")
        f.mkdirs()
        // Belt and braces: the media scanner already ignores app folders, and this marks it as not for galleries.
        try { File(f, ".nomedia").let { if (!it.exists()) it.createNewFile() } } catch (_: Exception) { }
        return f
    }

    fun isPrivate(c: Context, f: File): Boolean {
        val p = f.absolutePath
        return c.getExternalFilesDirs(null).filterNotNull().any { p.startsWith(it.absolutePath + "/") } || p.startsWith(c.filesDir.absolutePath + "/")
    }

    private fun pub(type: String) = Environment.getExternalStoragePublicDirectory(type)

    /** The gallery folder a file goes to when it is added to the gallery. */
    fun galleryDir(name: String): File = File(pub(when {
        Kind.isVideo(name) -> Environment.DIRECTORY_MOVIES
        Kind.isAudio(name) -> Environment.DIRECTORY_MUSIC
        Kind.ext(name) in Kind.IMAGE -> Environment.DIRECTORY_PICTURES
        else -> Environment.DIRECTORY_DOWNLOADS
    }), "Swarm TV")

    /** List all mounted app-owned download directories, plus supported legacy public locations. */
    fun roots(c: Context): List<File> {
        val private = c.getExternalFilesDirs(null).filterNotNull().filter { root ->
            runCatching { Environment.getExternalStorageState(root) in setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY) }
                .getOrDefault(false)
        }.map { File(it, "Downloads") }
        val public = listOf(File(Prefs.defaultBase), File(Prefs.baseDir), File(pub(Environment.DIRECTORY_MOVIES), "Swarm TV"),
            File(pub(Environment.DIRECTORY_MUSIC), "Swarm TV"), File(pub(Environment.DIRECTORY_PICTURES), "Swarm TV"))
        return (listOf(privateRoot(c), File(c.filesDir, "Downloads")) + private + public).distinctBy(File::getAbsolutePath)
    }

    /** A name that isn't taken in [dir]: "Film.mkv", then "Film (2).mkv" and so on. */
    fun freeName(dir: File, name: String): File {
        var f = File(dir, name); var n = 2
        val stem = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        while (f.exists()) f = File(dir, "$stem ($n)$ext").also { n++ }
        return f
    }

    fun exportVideo(context: Context, source: File): Boolean {
        if (!source.isFile) return false
        val resolver = context.contentResolver
        val values = android.content.ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, source.name)
            put(MediaStore.Video.Media.MIME_TYPE, android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(source.extension.lowercase()) ?: "video/*")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Swarm TV")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = runCatching { resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) }
            .getOrNull() ?: return false
        return try {
            source.inputStream().use { input ->
                resolver.openOutputStream(uri, "w")?.use { output -> input.copyTo(output) } ?: error("No destination")
            }
            val ready = android.content.ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            check(resolver.update(uri, ready, null, null) == 1)
            true
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            false
        }
    }

    data class GalleryDeletion(val deleted: Boolean, val consent: android.content.IntentSender? = null,
                               val retryAfterConsent: Boolean = false)

    fun deleteGalleryVideo(context: Context, file: File): GalleryDeletion {
        val resolver = context.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val record = runCatching {
            resolver.query(collection, arrayOf(MediaStore.Video.Media._ID, MediaStore.MediaColumns.VOLUME_NAME),
                "${MediaStore.Video.Media.DATA}=?", arrayOf(file.absolutePath), null)?.use { cursor ->
                if (!cursor.moveToFirst()) null else android.content.ContentUris.withAppendedId(
                    MediaStore.Video.Media.getContentUri(cursor.getString(1)), cursor.getLong(0),
                )
            }
        }.getOrNull()
        if (record == null) return GalleryDeletion(wipe(context, listOf(file)).isEmpty() && !file.exists())
        return try {
            GalleryDeletion(resolver.delete(record, null, null) > 0 && !file.exists())
        } catch (error: SecurityException) {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val consent = runCatching { MediaStore.createDeleteRequest(resolver, listOf(record)).intentSender }.getOrNull()
                GalleryDeletion(false, consent)
            } else GalleryDeletion(false, (error as? android.app.RecoverableSecurityException)
                ?.userAction?.actionIntent?.intentSender, retryAfterConsent = true)
        } catch (_: Exception) { GalleryDeletion(false) }
    }

    /** Tells the phone's media list about files (new ones appear in the gallery; ones that are gone disappear). */
    fun scan(c: Context, paths: Collection<String>) {
        if (paths.isNotEmpty()) try { MediaScannerConnection.scanFile(c, paths.toTypedArray(), null, null) } catch (_: Exception) { }
    }

    /** Removes files from the phone's media list, so the gallery and its thumbnails forget them. */
    fun unindex(c: Context, paths: Collection<String>) {
        if (paths.isEmpty()) return
        val uri = MediaStore.Files.getContentUri("external")
        for (chunk in paths.chunked(200)) {
            try { c.contentResolver.delete(uri, "_data IN (${chunk.joinToString(",") { "?" }})", chunk.toTypedArray()) } catch (_: Exception) { }
        }
        // Scanning a path whose file is gone also drops its entry, in case the delete above was refused.
        scan(c, paths.filter { !File(it).exists() })
    }

    /** Deletes empty folders from [start] upwards, stopping at Swarm's own folders. */
    fun pruneEmpty(c: Context, start: File?) {
        // Stops at Swarm's private folder and the phone's own Movies, Music, Pictures and Download folders; an empty
        // Swarm folder inside those goes too, so nothing is left to show Swarm was used.
        val stops = setOf(privateRoot(c).absolutePath) + setOf(pub(Environment.DIRECTORY_MOVIES).absolutePath, pub(Environment.DIRECTORY_MUSIC).absolutePath,
            pub(Environment.DIRECTORY_PICTURES).absolutePath, pub(Environment.DIRECTORY_DOWNLOADS).absolutePath)
        var d = start
        while (d != null && d.isDirectory && d.absolutePath !in stops) {
            val children = d.listFiles() ?: break
            if (children.any { it.name != ".nomedia" }) break
            children.forEach { it.delete() }
            if (!d.delete()) break
            d = d.parentFile
        }
    }

    /**
     * Deletes files so nothing is left behind: the files themselves, their entries in the phone's media list
     * (with their gallery thumbnails), Swarm's play positions for them, and any folders left empty.
     * Returns any file that is still there afterwards, so the caller can say so rather than claim it has gone.
     */
    fun wipe(c: Context, files: Collection<File>): List<File> {
        val paths = files.map { it.absolutePath }.distinct()
        Db.get(c).forgetPaths(paths)
        for (f in files) if (f.isFile) f.delete()
        // Taking a gallery file out of the phone's media list also deletes it, which can work when a plain delete is
        // refused (a gallery file Swarm saved before All files access was turned off).
        unindex(c, paths)
        for (dir in files.mapNotNull { it.parentFile }.distinctBy { it.absolutePath }) pruneEmpty(c, dir)
        val left = files.filter { it.exists() }
        // Anything still there stays in the gallery list, so it can be found and deleted by hand.
        if (left.isNotEmpty()) scan(c, left.filter { it.isFile }.map { it.absolutePath })
        return left
    }

    fun copyForPrivateMove(from: File, to: File): Boolean {
        var created = false
        return try {
            if (!from.isFile) return false
            to.parentFile?.mkdirs()
            if (!to.createNewFile()) return false
            created = true
            val length = from.length()
            val modified = from.lastModified()
            val copied = from.inputStream().use { input ->
                java.io.FileOutputStream(to).use { output ->
                    input.copyTo(output, 1 shl 20).also { output.fd.sync() }
                }
            }
            if (copied != length || from.length() != length || from.lastModified() != modified) {
                to.delete()
                return false
            }
            true
        } catch (_: Exception) {
            if (created) to.delete()
            false
        }
    }

    /** Updates the library only after the source has been removed. */
    fun completePrivateMove(c: Context, from: File, to: File): Boolean {
        if (from.exists() || !to.isFile) return false
        Db.get(c).movePath(from.absolutePath, to.absolutePath)
        unindex(c, listOf(from.absolutePath))
        return true
    }

}
