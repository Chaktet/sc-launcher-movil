package com.tungsten.fcl.sc

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import com.google.gson.JsonParser
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Only approved client extras. Jars live outside the instance; the base pack always wins. */
object ScExtras {
    private data class Extra(val id: String, val size: Long, val endpoint: String, val sha512: String)
    private val catalogue = listOf(
        Extra("voicechat", 5353254, "9eGKb6K1/versions/CFP1TPw9/voicechat-fabric-1.21.1-2.6.17.jar",
            "2bfb79e7a3e66fe623cdced43bce444814b11ef5f88cacf79086d01a40df1bd5f88dbe332dbe217f35dca8cf7bf31541ac24ff0443ec72bdaf10a733056cd88a"),
        Extra("emotecraft", 863362, "pZ2wrerK/versions/daqt5qcK/emotecraft-for-MC1.21.1-2.4.12-fabric.jar",
            "c5b7211468e657c321e574f5179547407ad6a4d82c290dc747fde500e2c3b4e8b49bff1ea95da4ff2111e228c86edf72d6ceb084fbb9c2ec01f3d6d7c7424ae0"),
        Extra("xaerominimap", 2234556, "1bokaNcj/versions/W4dcLcUs/xaerominimap-fabric-1.21.1-26.6.0.jar",
            "bad6dfbdfa4fa83c10155380e44e7c7a181c86144cbb377548a3df94e1fdadb88a27dbf18dca89bf8748a49a1c485a03b458e1f74a7881029763297106ed26b7"),
        Extra("xaeroworldmap", 1456162, "NcUtCpym/versions/XIR7GzC3/xaeroworldmap-fabric-1.21.1-1.47.0.jar",
            "7bdf96a45ab729ad5b8c56b1de421ab8c94006a65e62f21e45a4733a38a7a1655b8be03ef3bdfcdc52401c66894b9f4f80fc28b41d47a787a9fa45094629f5c7")
    )
    private fun prefs(c: Context) = c.getSharedPreferences("sc_extras", Context.MODE_PRIVATE)
    private fun bundled(profile: String, id: String) = profile == ScPack.PROFILE_PRO ||
        (profile == ScPack.PROFILE_LIGHT && id in setOf("voicechat", "emotecraft"))

    private fun enabled(c: Context, p: String, id: String) = prefs(c).getBoolean("${p}_$id", false)
    private fun mic(c: Context) = c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun state(c: Context): JSONObject {
        val p = ScPack.profile(c)
        val settings = JSONObject().put("mic", mic(c)).put("touch", prefs(c).getBoolean("touch", false))
        for (e in catalogue) settings.put(e.id,
            if (bundled(p, e.id)) "base" else if (enabled(c, p, e.id)) "on" else "off")
        return settings
    }

    fun select(activity: Activity, value: String) {
        val parts = value.split('/')
        if (parts.size != 3 || parts[0] != ScPack.profile(activity) || parts[2] !in setOf("0", "1")) return
        val (profile, id, raw) = parts
        val on = raw == "1"
        when (id) {
            "mic" -> if (on && !mic(activity)) activity.runOnUiThread {
                if (!activity.isFinishing) activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7143)
            }
            "touch" -> prefs(activity).edit().putBoolean("touch", on).apply()
            else -> if (catalogue.any { it.id == id } && !bundled(profile, id))
                prefs(activity).edit().putBoolean("${profile}_$id", on).apply()
        }
    }

    private fun verified(file: File, e: Extra): Boolean {
        if (!file.isFile || file.length() != e.size) return false
        val hash = MessageDigest.getInstance("SHA-512")
        file.inputStream().use { stream ->
            val buf = ByteArray(65536)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                hash.update(buf, 0, n)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) } == e.sha512
    }

    private fun jar(c: Context, e: Extra, cancelled: () -> Unit, connection: (HttpURLConnection?) -> Unit): File {
        val dir = File(c.filesDir, "sc-extras").apply { mkdirs() }
        val file = File(dir, e.endpoint.substringAfterLast('/'))
        if (verified(file, e)) return file
        val tmp = File(dir, file.name + ".part")
        val request = URL("https://cdn.modrinth.com/data/" + e.endpoint).openConnection() as HttpURLConnection
        try {
            connection(request)
            request.instanceFollowRedirects = false
            request.connectTimeout = 10000
            request.readTimeout = 15000
            if (request.responseCode != 200) throw IOException("Mod unavailable")
            request.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(65536)
                    var bytes = 0L
                    while (true) {
                        cancelled()
                        val n = input.read(buf)
                        if (n < 0) break
                        bytes += n
                        if (bytes > e.size) throw IOException("Extra too large")
                        out.write(buf, 0, n)
                    }
                }
            }
            if (!verified(tmp, e) || !tmp.renameTo(file)) throw IOException("Bad extra")
            return file
        } finally {
            connection(null)
            request.disconnect()
            tmp.delete()
        }
    }

    private fun installed(dir: File): Set<String> {
        val ids = mutableSetOf<String>()
        val jars = File(dir, "mods").listFiles() ?: throw IOException("Missing mods")
        for (f in jars) {
            if (!f.isFile || !f.name.endsWith(".jar", ignoreCase = true)) continue
            ZipFile(f).use { z ->
                val meta = z.getEntry("fabric.mod.json") ?: return@use
                if (meta.size !in 1L..1048576L) throw IOException("Invalid mod metadata")
                val json = z.getInputStream(meta).bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
                ids.add(json.get("id").asString)
                json.getAsJsonArray("provides")?.forEach { ids.add(it.asString) }
            }
        }
        return ids
    }

    private data class Selection(val profile: String, val paths: List<File>)
    @Volatile private var selected: Selection? = null

    internal fun prepare(c: Context, dir: File, cancelled: () -> Unit,
                         connection: (HttpURLConnection?) -> Unit) {
        selected = null
        val p = ScPack.installedProfile(c)
        val candidates = catalogue.filter { !bundled(p, it.id) && enabled(c, p, it.id) }
        val touch = prefs(c).getBoolean("touch", false)
        val ids: MutableSet<String>? = if (candidates.isEmpty() && !touch) mutableSetOf() else
            runCatching { installed(dir).toMutableSet() }.getOrNull()
        val mods = mutableListOf<File>()
        val used = mutableSetOf<String>()
        if (ids == null && candidates.isNotEmpty())
            ScAuto.ponerNota(c, "No se pudieron comprobar los mods. Repara los archivos para volver a usar los extras.")
        if (ids != null) for (extra in candidates) {
            cancelled()
            if (extra.id in ids) continue
            try {
                mods.add(jar(c, extra, cancelled, connection))
                ids.add(extra.id)
                used.add(extra.id)
            } catch (e: Exception) {
                cancelled()
                ScAuto.ponerNota(c, "No se pudo cargar un extra. Puedes reintentarlo en Ajustes.")
            }
        }
        cancelled()
        prefs(c).edit().putString("activeProfile", p).putStringSet("active", used).commit()
        ScTouch.write(c, dir, if (touch) ids.orEmpty() else emptySet())
        selected = Selection(p, mods)
    }

    /** Hook only the launch options in memory, never a saved -Dfabric.addMods argument. */
    @JvmStatic fun arguments(c: Context, version: String, args: List<String>): List<String> {
        if (version != ScPack.INSTANCE) return args
        val result = args.toMutableList()
        if (ScAuto.automatico(c) && result.none { it.startsWith("-Dsc.memoria.shared=") })
            result.add("-Dsc.memoria.shared=true")
        val current = selected ?: return result
        if (current.paths.isEmpty() || current.profile != ScPack.installedProfile(c) ||
            result.any { it.startsWith("-Dfabric.addMods=") }) return result
        result.add("-Dfabric.addMods=" + current.paths.joinToString(File.pathSeparator) { it.absolutePath })
        return result
    }

    fun recover(c: Context, failures: Int) {
        if (failures < 2) return
        val pr = prefs(c)
        val profile = pr.getString("activeProfile", null) ?: return
        if (profile != ScPack.installedProfile(c)) return
        val used = pr.getStringSet("active", emptySet()).orEmpty()
        if (used.isEmpty()) return
        val edit = pr.edit().remove("active")
        for (id in used) edit.remove("${profile}_$id")
        edit.commit()
        ScAuto.ponerNota(c, "Tras dos cierres seguidos, desactivamos los extras opcionales. Puedes recuperarlos en Ajustes.")
    }
}
