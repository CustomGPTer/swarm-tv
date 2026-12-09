package uk.jj.dhtcrawler

/**
 * The JNI bridge to Mozilla's Bergamot translation engine (libdhttranslate.so, 64-bit ARM phones only).
 * The library is shared with the DHT Crawler app, which is why this class keeps that app's package name:
 * the native functions are looked up by it. The library's own sources are in DHT Crawler's native folder.
 */
object NativeTranslator {
    val supported: Boolean by lazy {
        android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a") && try { System.loadLibrary("dhttranslate"); true } catch (_: Throwable) { false }
    }
    @JvmStatic external fun load(model: String, lex: String, vocab: String): Long
    @JvmStatic external fun translate(handle: Long, texts: Array<ByteArray>): Array<ByteArray>
    @JvmStatic external fun free(handle: Long)
}
