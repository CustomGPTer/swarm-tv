package uk.jj.swarm

import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

object Fmt {
    fun size(b: Long): String {
        if (b < 0) return "–"
        if (b < 1024) return "$b B"
        val u = arrayOf("K", "M", "G", "T")
        var v = b / 1024.0; var i = 0
        while (v >= 1024 && i < u.lastIndex) { v /= 1024; i++ }
        return if (v >= 100 || v == Math.floor(v)) String.format(Locale.UK, "%.0f %s", v, u[i]) else String.format(Locale.UK, "%.1f %s", v, u[i])
    }

    fun speed(bps: Long): String = size(bps) + "/s"

    fun eta(sec: Long): String = when {
        sec < 0 -> "∞"
        sec < 60 -> "${sec}s"
        sec < 3600 -> "${sec / 60}m ${sec % 60}s"
        sec < 86400 -> "${sec / 3600}h ${(sec % 3600) / 60}m"
        else -> "${sec / 86400}d ${(sec % 86400) / 3600}h"
    }

    fun age(epochMs: Long, now: Long = System.currentTimeMillis()): String {
        if (epochMs <= 0) return "–"
        val s = (now - epochMs) / 1000
        return when {
            s < 60 -> "just now"
            s < 3600 -> "${s / 60} min ago"
            s < 86400 -> "${s / 3600} h ago"
            s < 86400L * 30 -> "${s / 86400} d ago"
            s < 86400L * 365 -> "${s / (86400L * 30)} mo ago"
            else -> "${s / (86400L * 365)} y ago"
        }
    }

    fun time(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.UK, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60) else String.format(Locale.UK, "%d:%02d", s / 60, s % 60)
    }
}

object Magnet {
    private val HEX = Regex("[0-9a-fA-F]{40}")
    private val B32 = Regex("[A-Za-z2-7]{32}")

    /** Lower-case 40-char v1 hex info-hash from a magnet link, or null. */
    fun hash(magnet: String): String? = topics(magnet).firstOrNull { it.startsWith("urn:btih:") }?.removePrefix("urn:btih:")

    internal fun topics(magnet: String): Set<String> {
        if (!magnet.startsWith("magnet:?", ignoreCase = true)) return emptySet()
        return magnet.substringAfter('?').split('&').mapNotNullTo(linkedSetOf()) { entry ->
            val name = runCatching { URLDecoder.decode(entry.substringBefore('='), "UTF-8") }.getOrNull()
            if (!name.equals("xt", true)) return@mapNotNullTo null
            val urn = runCatching { URLDecoder.decode(entry.substringAfter('=', ""), "UTF-8").lowercase() }.getOrNull()
                ?: return@mapNotNullTo null
            when {
                urn.startsWith("urn:btih:") -> {
                    val value = urn.removePrefix("urn:btih:")
                    val hex = when {
                        HEX.matches(value) -> value
                        B32.matches(value) -> base32ToHex(value)
                        else -> null
                    }
                    hex?.let { "urn:btih:$it" }
                }
                urn.startsWith("urn:btmh:1220") && urn.removePrefix("urn:btmh:1220").matches(Regex("[0-9a-f]{64}")) -> urn
                else -> null
            }
        }
    }

    /** Validates v1, hybrid and BEP 52 v2-only links without loading a torrent session. */
    fun isLink(input: String): Boolean = topics(input).isNotEmpty()

    fun extract(text: String): String? =
        Regex("""magnet:\?[^\s"'<>]+""", RegexOption.IGNORE_CASE).findAll(text)
            .map { it.value.replace("&amp;", "&", ignoreCase = true) }.firstOrNull(::isLink)

    fun name(magnet: String): String? {
        val m = Regex("[?&]dn=([^&]+)").find(magnet) ?: return null
        return try { URLDecoder.decode(m.groupValues[1], "UTF-8") } catch (e: Exception) { m.groupValues[1] }
    }

    fun build(hash: String, name: String?, trackers: List<String> = emptyList()): String {
        val sb = StringBuilder("magnet:?xt=urn:btih:").append(hash)
        if (!name.isNullOrBlank()) sb.append("&dn=").append(URLEncoder.encode(name, "UTF-8"))
        for (t in trackers) sb.append("&tr=").append(URLEncoder.encode(t, "UTF-8"))
        return sb.toString()
    }

    fun isHash(s: String) = HEX.matches(s.trim())

    private fun base32ToHex(s: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var bits = 0L; var n = 0
        val out = StringBuilder()
        for (ch in s.uppercase()) {
            val v = alphabet.indexOf(ch); if (v < 0) return null
            bits = (bits shl 5) or v.toLong(); n += 5
            while (n >= 4) { out.append(((bits shr (n - 4)) and 0xF).toString(16)); n -= 4 }
            bits = bits and ((1L shl n) - 1)
        }
        return if (out.length >= 40) out.substring(0, 40) else null
    }
}

object Kind {
    val VIDEO = setOf("mkv", "mp4", "avi", "mov", "wmv", "m4v", "webm", "ts", "mpg", "mpeg", "flv", "m2ts", "3gp", "vob", "rmvb")
    val AUDIO = setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "wma", "m4b", "alac", "ape", "dsf", "aiff")
    val BOOK = setOf("epub", "mobi", "azw3", "azw", "pdf", "cbz", "cbr", "djvu", "fb2", "lit", "doc", "docx", "txt", "rtf")
    val IMAGE = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "tif", "tiff", "heic", "heif", "raw", "cr2", "nef", "arw", "dng", "psd", "svg")
    val ARCHIVE = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst")
    val SOFTWARE = setOf("exe", "msi", "apk", "xapk", "apks", "dmg", "pkg", "deb", "rpm", "appimage", "iso", "img", "jar")
    val GAME = setOf("nsp", "xci", "nsz", "pkg", "cia", "3ds", "nds", "gba", "gbc", "gb", "sfc", "smc", "n64", "z64", "wbfs", "wad", "rvz", "cso", "chd", "pbp", "bin", "cue")
    val RISKY = setOf("exe", "scr", "bat", "cmd", "com", "msi", "apk", "vbs", "js", "jar", "lnk", "ps1", "pif", "hta", "wsf", "dmg")
    private val TV = Regex("(?i)(s\\d{1,2}[ ._-]?e\\d{1,3}|\\b\\d{1,2}x\\d{2}\\b|season[ ._-]?\\d+|complete[ ._-]series)")
    private val GAME_WORDS = Regex("(?i)(\\brepack\\b|fitgirl|dodi|\\bcodex\\b|\\bskidrow\\b|\\bplaza\\b|\\bempress\\b|\\btenoke\\b|\\brune\\b|\\bgog\\b|\\bps[2345]\\b|\\bpsp\\b|\\bxbox\\b|\\bswitch\\b|\\bnsw\\b|\\bwii\\b|\\bnes\\b|\\bsnes\\b|\\bromset\\b|\\broms?\\b|\\bgame of the year\\b|\\bgoty\\b|\\bdlc\\b)")

    /** The type chips used by the filters, in the order they are shown. */
    val TYPES = listOf("All", "Video", "Audio", "Images", "Books", "Software", "Games", "Archives", "Other")

    fun ext(name: String): String = name.substringAfterLast('.', "").lowercase()
    fun isVideo(name: String) = ext(name) in VIDEO
    fun isAudio(name: String) = ext(name) in AUDIO

    /**
     * What a torrent mostly is, from its file list when known (the type holding the most bytes wins), else from its name.
     * Returns one of [TYPES] other than "All".
     */
    fun category(title: String, files: List<Pair<String, Long>>?): String {
        if (!files.isNullOrEmpty()) {
            val bytes = HashMap<String, Long>()
            for ((path, size) in files) {
                val t = typeOfFile(path, title) ?: continue
                bytes[t] = (bytes[t] ?: 0) + maxOf(size, 1)
            }
            val best = bytes.maxByOrNull { it.value }?.key
            if (best != null) return if ((best == "Software" || best == "Archives") && GAME_WORDS.containsMatchIn(title)) "Games" else best
        }
        return categoryOfTitle(title)
    }

    /** The type of one file, or null for small extras that say nothing (.nfo, .txt beside a video, .srt and so on). */
    fun typeOfFile(path: String, title: String = ""): String? {
        val e = ext(path)
        return when {
            e in VIDEO -> "Video"
            e in AUDIO -> "Audio"
            e in IMAGE -> "Images"
            e in GAME && e !in SOFTWARE && e != "bin" && e != "cue" -> "Games"
            e == "pkg" || e == "iso" || e == "bin" || e == "cue" -> if (GAME_WORDS.containsMatchIn(title) || GAME_WORDS.containsMatchIn(path)) "Games" else "Software"
            e in SOFTWARE -> if (GAME_WORDS.containsMatchIn(title)) "Games" else "Software"
            e in ARCHIVE || Regex("\\.(r\\d{2}|part\\d+\\.rar|\\d{3})$").containsMatchIn(path.lowercase()) -> "Archives"
            e in BOOK && e != "txt" -> "Books"
            e in setOf("nfo", "txt", "srt", "ass", "ssa", "sub", "idx", "vtt", "sfv", "md5", "url", "html", "htm", "db", "ini", "log", "cue") -> null
            else -> "Other"
        }
    }

    /** Best guess from the name alone, for search results whose file list is not known yet. */
    fun categoryOfTitle(title: String): String {
        val t = title.lowercase()
        return when {
            Regex("(1080p|720p|2160p|480p|\\b4k\\b|x264|x265|h\\.?264|h\\.?265|hevc|bluray|blu-ray|web-?dl|webrip|hdtv|dvdrip|hdrip|\\.mkv|\\.mp4|\\.avi|s\\d{2}e\\d{2}|\\bseason\\b)").containsMatchIn(t) -> "Video"
            GAME_WORDS.containsMatchIn(t) -> "Games"
            Regex("(flac|\\bmp3\\b|320kbps|\\balbum\\b|discography|\\.m4a|\\bost\\b|\\bsoundtrack\\b|\\b24bit\\b|\\bvinyl\\b)").containsMatchIn(t) -> "Audio"
            Regex("(epub|mobi|azw3|\\.pdf|\\bebook|\\bcomics?\\b|\\bcbz\\b|\\bcbr\\b|\\bmagazine)").containsMatchIn(t) -> "Books"
            Regex("(\\bphotos?\\b|\\bwallpapers?\\b|\\bimages?\\b|\\bpictures?\\b|\\.jpe?g\\b|\\.png\\b|\\bstock photo|\\bimageset\\b)").containsMatchIn(t) -> "Images"
            Regex("(\\.iso\\b|\\blinux\\b|ubuntu|debian|fedora|\\bmint\\b|\\barch\\b|windows|macos|\\bandroid\\b|\\.apk\\b|\\.exe\\b|\\bx64\\b|\\bx86\\b|amd64|arm64|\\bportable\\b|\\bsetup\\b|\\bv\\d+\\.\\d+)").containsMatchIn(t) -> "Software"
            Regex("(\\.zip\\b|\\.rar\\b|\\.7z\\b|\\.tar)").containsMatchIn(t) -> "Archives"
            else -> "Other"
        }
    }

    /** Video quality from a name: "4K", "1080p", "720p", "SD", or "" when the name does not say. */
    fun quality(title: String): String {
        val t = title.lowercase()
        return when {
            Regex("(2160p|\\b4k\\b|\\buhd\\b)").containsMatchIn(t) -> "4K"
            t.contains("1080p") || t.contains("1080i") -> "1080p"
            t.contains("720p") -> "720p"
            Regex("(480p|576p|360p|\\bdvdrip\\b|\\bdvd5\\b|\\bdvd9\\b|\\bxvid\\b|\\bsdtv\\b|\\bcam\\b|\\bhdcam\\b|\\btelesync\\b)").containsMatchIn(t) -> "SD"
            else -> ""
        }
    }

    /** Folder a finished torrent is sorted into, from its name and its files. */
    fun folder(torrentName: String, biggestFile: String, files: List<Pair<String, Long>>? = null): String {
        val cat = if (!files.isNullOrEmpty()) category(torrentName, files) else typeOfFile(biggestFile, torrentName) ?: categoryOfTitle(torrentName)
        return when (cat) {
            "Video" -> if (TV.containsMatchIn(torrentName) || TV.containsMatchIn(biggestFile)) "TV" else "Movies"
            "Audio" -> "Music"
            "Books" -> "Books"
            "Images" -> "Pictures"
            "Software" -> "Software"
            "Games" -> "Games"
            "Archives" -> "Archives"
            else -> "Other"
        }
    }
}
