package com.tungsten.fcl.sc

import android.content.Context
import android.content.pm.ApplicationInfo
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

/** The digest-checked Lite archive contains a small index, never an arbitrary download URL. */
internal object ScEmotes {
    private const val INDEX = "sc-emotes.json"
    private const val ORIGIN = "https://descargas.servidorcobblemon.es/movil/"
    private const val LIMIT = 32L * 1024 * 1024
    private val leaf = Regex("""[a-zA-Z0-9][a-zA-Z0-9._ -]{0,95}\.(emotecraft|png)""")
    private val hex = Regex("[0-9a-f]{64}")

    /** The same catalog can already be on disk from Móvil, PRO or a previous opt-in. */
    @JvmStatic fun sharedAsset(root: File, path: String) =
        root.name == ScPack.INSTANCE && path.startsWith("emotes/sc/") && leaf.matches(path.removePrefix("emotes/sc/"))

    private fun index(c: Context) = File(c.filesDir, INDEX)
    private fun stamp(c: Context) = File(c.filesDir, "sc-emotes-ready")

    fun remember(c: Context, pack: File, version: String) {
        stamp(c).delete()
        ZipFile(pack).use { zip ->
            val entry = zip.getEntry(INDEX)
            if (entry == null) {
                index(c).delete() // pre-split packs already include the catalog
                return
            }
            require(entry.size in 1..524288L)
            val meta = zip.getInputStream(entry).bufferedReader().use { JSONObject(it.readText()) }
            meta.put("pack", version)
            replaceOptions(index(c)) { it.writeText(meta.toString()) }
        }
    }

    private fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(32768)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                hash.update(bytes, 0, n)
            }
        }
        val digits = "0123456789abcdef"
        return buildString(64) {
            for (byte in hash.digest()) {
                append(digits[(byte.toInt() ushr 4) and 15])
                append(digits[byte.toInt() and 15])
            }
        }
    }

    private fun origin(c: Context): String {
        if (c.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return ORIGIN
        val url = c.getSharedPreferences("sc", Context.MODE_PRIVATE).getString("debug_manifest_lite_url", null)
        val relative = url?.removePrefix(ORIGIN) ?: return ORIGIN
        return if (url.startsWith(ORIGIN) && relative.matches(Regex("prueba-ci-adapt-[a-f0-9]{24}/sc-pack-lite[.]json")))
            url.substringBeforeLast('/') + "/" else ORIGIN
    }

    /** No request on a normal launch, including after switching from a profile with the emotes. */
    fun prepare(c: Context, dir: File, version: String, cancel: () -> Unit, connection: (HttpURLConnection?) -> Unit) {
        val saved = index(c)
        if (!saved.isFile) return
        val folder = File(dir.canonicalFile, "emotes/sc")
        require(folder.canonicalFile == folder)
        val ready = stamp(c)
        fun identity() = "$version|${folder.path}|${folder.lastModified()}"
        if (folder.isDirectory && ready.isFile && ready.readText() == identity()) return
        val meta = JSONObject(saved.readText())
        require(meta.getString("pack") == version)
        val sha = meta.getString("sha256")
        val length = meta.getLong("size")
        val files = meta.getJSONObject("files")
        require(hex.matches(sha) && length in 1..LIMIT && files.length() in 2..2048)
        val receipt = File(c.filesDir, "sc-emotes-applied.json")
        val prior = runCatching { JSONObject(receipt.readText()) }.getOrNull()
        val missing = linkedSetOf<String>()
        val names = hashSetOf<String>()
        for (name in files.keys()) {
            cancel()
            require(leaf.matches(name) && names.add(name.lowercase()) && hex.matches(files.getString(name)))
            val dest = File(folder, name)
            require(dest.canonicalFile == dest)
            val old = prior?.optString(name).orEmpty()
            // Never replace a player's custom file. Refresh only a known, unchanged older version.
            if (!dest.isFile || (old.isNotEmpty() && old != files.getString(name) &&
                    dest.length() <= 1048576 && digest(dest) == old)) missing.add(name)
        }
        if (missing.isNotEmpty()) {
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Emote folder unavailable")
            val file = File(c.filesDir, "sc-emotes.zip")
            ScExtras.obtain(file, URL(origin(c) + "SC-Emotes-$sha.zip"), length, cancel, connection) {
                it.isFile && it.length() == length && digest(it) == sha
            }
            ZipFile(file).use { zip ->
                require(zip.size() == files.length())
                var total = 0L
                for (name in missing) {
                    cancel()
                    val entry = zip.getEntry(name) ?: throw IOException("Missing emote")
                    require(entry.size in 1..1048576L)
                    total += entry.size
                    require(total <= LIMIT)
                    val dest = File(folder, name)
                    replaceOptions(dest) { tmp ->
                        zip.getInputStream(entry).use { input -> tmp.outputStream().use { input.copyTo(it) } }
                        require(tmp.length() == entry.size && digest(tmp) == files.getString(name))
                    }
                }
            }
            file.delete()
        }
        replaceOptions(receipt) { it.writeText(files.toString()) }
        replaceOptions(ready) { it.writeText(identity()) }
    }
}
