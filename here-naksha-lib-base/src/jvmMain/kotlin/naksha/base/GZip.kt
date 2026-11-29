package naksha.base

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

object GZip {

    fun gzip(raw: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(raw) }
        return bos.toByteArray()
    }

    /** Compress bytes without changing the GZIP format or the ordinary compression default. @since 3.0 */
    fun gzipAtLevel(raw: ByteArray, level: Int): ByteArray {
        if (level !in 1..9) throw illegalArg("GZIP level must be 1–9")
        if (level == 6) return gzip(raw)
        val bytes = ByteArrayOutputStream()
        object : GZIPOutputStream(bytes) {
            init { def.setLevel(level) }
        }.use { it.write(raw) }
        return bytes.toByteArray()
    }

    fun gunzip(raw: ByteArray): ByteArray =
            GZIPInputStream(raw.inputStream()).use { it.readBytes() }
}
