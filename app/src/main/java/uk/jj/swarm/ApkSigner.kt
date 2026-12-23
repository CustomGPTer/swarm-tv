package uk.jj.swarm

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Reads the signing certificate straight out of an APK's signing block (v2/v3),
 * as a second check beside Android's own reader, in case that returns nothing
 * on a particular phone. Android itself verifies the signature with this certificate when the
 * app is installed, so a forged certificate would fail there.
 */
object ApkSigner {
    private const val V2 = 0x7109871a
    private const val V3 = -0xfac9740 // 0xf05368c0
    private const val V31 = 0x1b93ad61

    fun signers(f: File): Set<String> = runCatching { read(f) }.getOrDefault(emptySet())

    private fun read(f: File): Set<String> = RandomAccessFile(f, "r").use { raf ->
        val len = raf.length()
        val tail = minOf(len, 65_557L).toInt()
        val buf = ByteArray(tail)
        raf.seek(len - tail); raf.readFully(buf)
        var eocd = -1
        for (i in tail - 22 downTo 0) {
            if (buf[i] == 0x50.toByte() && buf[i + 1] == 0x4b.toByte() && buf[i + 2] == 0x05.toByte() && buf[i + 3] == 0x06.toByte()) { eocd = i; break }
        }
        if (eocd < 0) return emptySet()
        val cdOffset = ByteBuffer.wrap(buf, eocd + 16, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        if (cdOffset < 32) return emptySet()
        val foot = ByteArray(24)
        raf.seek(cdOffset - 24); raf.readFully(foot)
        if (String(foot, 8, 16, Charsets.US_ASCII) != "APK Sig Block 42") return emptySet()
        val size = ByteBuffer.wrap(foot, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long
        if (size < 24 || size > Int.MAX_VALUE || size > cdOffset) return emptySet()
        val block = ByteArray(size.toInt() - 24)
        // Block = [size][id/value pairs][size]["APK Sig Block 42"]; read just the pairs.
        raf.seek(cdOffset - size); raf.readFully(block)
        val pairs = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        val found = HashMap<Int, ByteBuffer>()
        while (pairs.remaining() >= 12) {
            val l = pairs.long
            if (l < 4 || l > pairs.remaining()) break
            val id = pairs.int
            val v = pairs.slice().order(ByteOrder.LITTLE_ENDIAN); v.limit((l - 4).toInt())
            found[id] = v
            pairs.position(pairs.position() + (l - 4).toInt())
        }
        val scheme = found[V31] ?: found[V3] ?: found[V2] ?: return emptySet()
        val out = HashSet<String>()
        val signers = prefixed(scheme)
        while (signers.hasRemaining()) {
            val signer = prefixed(signers)
            val signed = prefixed(signer)
            prefixed(signed) // digests
            val certs = prefixed(signed)
            if (certs.hasRemaining()) {
                val c = prefixed(certs)
                val der = ByteArray(c.remaining()); c.get(der)
                out.add(MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) })
            }
        }
        out
    }

    private fun prefixed(b: ByteBuffer): ByteBuffer {
        val n = b.int
        require(n >= 0 && n <= b.remaining())
        val s = b.slice().order(ByteOrder.LITTLE_ENDIAN); s.limit(n)
        b.position(b.position() + n)
        return s
    }
}
