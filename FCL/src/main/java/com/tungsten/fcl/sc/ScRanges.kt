package com.tungsten.fcl.sc

import com.tungsten.fclcore.util.Logging
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.logging.Level

/** A failed optimization must not discard a resumable download or an installed file. */
internal object ScRanges {
    fun assemble(old: File, tmp: File, address: String, length: Long, hash: String,
                 cancelled: () -> Unit, connection: (HttpURLConnection?) -> Unit,
                 installedMenu: File? = null, installedUi: File? = null): Boolean {
        if (!old.isFile || length !in 1_048_577L..1_073_741_824L || tmp.exists()) return false
        return try {
            val url = URL(address)
            if (url.protocol != "https" || url.host != "descargas.servidorcobblemon.es" ||
                url.port !in setOf(-1, 443) || url.userInfo != null || url.ref != null) return false
            // Reads are sequential, including nested packs. Keep one buffer per
            // assembly, never shared with concurrent downloads.
            val buffer = ByteArray(65536)
            val bytes = ScPackDelta.build(old, tmp, length, hash, { from, count, output ->
                cancelled()
                val request = url.openConnection() as HttpURLConnection
                try {
                    connection(request)
                    read(request, from, count, length, output, buffer, cancelled)
                } finally {
                    connection(null)
                    request.disconnect()
                }
            }, { cancelled() }, installedMenu, installedUi)
            Logging.LOG.log(Level.INFO, "SC incremental: $bytes of $length bytes verified")
            true
        } catch (e: Exception) {
            cancelled()
            Logging.LOG.log(Level.INFO, "SC incremental: fallback to full download (${e.javaClass.simpleName})")
            false
        }
    }

    private fun read(c: HttpURLConnection, from: Int, count: Int, length: Long,
                     out: OutputStream, buffer: ByteArray, cancelled: () -> Unit) {
        val last = from.toLong() + count - 1
        if (from < 0 || count <= 0 || last >= length) throw IOException("Range outside archive")
        c.instanceFollowRedirects = false
        c.connectTimeout = 8000
        c.readTimeout = 15000
        c.setRequestProperty("Range", "bytes=$from-$last")
        c.setRequestProperty("Accept-Encoding", "identity")
        if (c.responseCode != 206 || c.getHeaderField("Content-Range") != "bytes $from-$last/$length" ||
            (c.contentEncoding ?: "identity") != "identity") throw IOException("Expected byte range")
        c.inputStream.use { input ->
            var left = count
            while (left > 0) {
                cancelled()
                val n = input.read(buffer, 0, minOf(left, buffer.size))
                if (n <= 0) throw IOException("Incomplete range")
                out.write(buffer, 0, n)
                left -= n
            }
            if (input.read() != -1) throw IOException("Oversized range")
        }
    }
}
