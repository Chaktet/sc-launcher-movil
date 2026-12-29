package com.tungsten.fcl.sc

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager
import com.google.gson.JsonParser
import com.tungsten.fcl.FCLApp
import com.tungsten.fclcore.game.AssetIndex
import com.tungsten.fclcore.game.AssetObject
import com.tungsten.fclcore.game.GameRepository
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

    private fun needsSettings(c: Activity) = !mic(c) && prefs(c).getBoolean("micAsked", false) &&
        !c.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)

    @JvmStatic
    fun gameAssets(index: AssetIndex, repo: GameRepository, version: String, id: String): Collection<AssetObject> {
        val objects = index.objects
        if (version != ScPack.INSTANCE || id != "17" || index.isVirtual) return objects.values
        return try {
            val all = prefs(FCLApp.getAppContext()).getBoolean("languages", false)
            val locales = Resources.getSystem().configuration.locales
            ScGameLanguages.select(objects, File(repo.getRunDirectory(version), "options.txt"),
                List(locales.size()) { locales[it] }, all) { it.hash }
        } catch (_: Exception) {
            // Preserve FCL's original behavior if the system or instance is not available yet.
            objects.values
        }
    }

    fun state(c: Activity): JSONObject {
        val p = ScPack.profile(c)
        val settings = JSONObject().put("micSettings", needsSettings(c)).put("mic", mic(c)).put("touch", prefs(c).getBoolean("touch", false))
            .put("languages", prefs(c).getBoolean("languages", false))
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
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (needsSettings(activity)) {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", activity.packageName, null))
                    runCatching { activity.startActivity(intent) }.onFailure {
                        ScAuto.ponerNota(activity, "Activa el micrófono desde los permisos de la aplicación en Android.")
                    }
                } else {
                    prefs(activity).edit().putBoolean("micAsked", true).apply()
                    activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7143)
                }
            }
            "touch", "languages" -> prefs(activity).edit().putBoolean(id, on).apply()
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
        return obtain(file, URL("https://cdn.modrinth.com/data/" + e.endpoint), e.size, cancelled, connection) {
            verified(it, e)
        }
    }

    internal fun obtain(file: File, url: URL, size: Long, cancelled: () -> Unit,
                        connection: (HttpURLConnection?) -> Unit, verified: (File) -> Boolean): File {
        if (verified(file)) return file
        val tmp = File(file.parentFile, file.name + ".part")
        val request = url.openConnection() as HttpURLConnection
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
                        if (bytes > size) throw IOException("Extra too large")
                        out.write(buf, 0, n)
                    }
                }
            }
            if (!verified(tmp) || !tmp.renameTo(file)) throw IOException("Bad extra")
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

    /** A one-shot request travels with one LauncherHelper, never with a global list of launch arguments. */
    class Selection internal constructor(
        internal val directory: File, internal val profile: String, internal val version: String,
        internal val requested: Set<String>, internal val touch: Boolean, internal val installed: Set<String>,
        internal val files: Map<String, File>, internal val key: String
    ) {
        internal var injected = false
        internal var controls: String? = null
    }

    private fun requested(c: Context, profile: String) = catalogue
        .filter { !bundled(profile, it.id) && enabled(c, profile, it.id) }.map { it.id }.toSet()

    // Android's launcher and game live in separate processes. Only exchange launch identifiers
    // through private files. Preferences are read and changed in the launcher process.
    private fun active(c: Context) = File(c.filesDir, "sc-extras-active")
    private fun failed(c: Context) = File(c.filesDir, "sc-extras-failed")

    internal fun prepare(c: Context, dir: File, cancelled: () -> Unit,
                         connection: (HttpURLConnection?) -> Unit): Selection {
        val p = ScPack.installedProfile(c)
        val version = ScPack.installedVersion(c) ?: throw ScError("Instalación incompleta", "Pulsa Jugar para reintentar.")
        val requested = requested(c, p)
        val candidates = catalogue.filter { it.id in requested }
        val touch = prefs(c).getBoolean("touch", false)
        val ids: MutableSet<String>? = if (candidates.isEmpty() && !touch) mutableSetOf() else
            runCatching { installed(dir).toMutableSet() }.getOrNull()
        val mods = mutableMapOf<String, File>()
        if (ids == null && candidates.isNotEmpty())
            ScAuto.ponerNota(c, "No se pudieron comprobar los mods. Repara los archivos para volver a usar los extras.")
        if (ids != null) for (extra in candidates) {
            cancelled()
            if (extra.id in ids) continue
            try {
                val file = jar(c, extra, cancelled, connection)
                if (extra.id == "emotecraft" && p == ScPack.PROFILE_LITE)
                    ScEmotes.prepare(c, dir, version, cancelled, connection)
                mods[extra.id] = file
            } catch (e: Exception) {
                cancelled()
                ScAuto.ponerNota(c, "No se pudo cargar un extra. Puedes reintentarlo en Ajustes.")
            }
        }
        cancelled()
        val directory = dir.canonicalFile
        val key = if (mods.isEmpty()) "" else "$directory|$version|$p|" + mods.keys.sorted().joinToString(",")
        if (key.isNotEmpty() && failed(c).takeIf { it.isFile }?.readText() == "2:$key") {
            mods.clear()
            ScAuto.ponerNota(c, "Dos arranques fallaron al cargar mods. Esta vez iniciaremos sin los extras que añadiste.")
        }
        return Selection(directory, p, version, requested, touch, ids.orEmpty(), mods, key)
    }

    @JvmStatic fun arguments(c: Context, version: String, dir: File, args: List<String>, request: Selection?): List<String> {
        if (request == null || version != ScPack.INSTANCE || dir.canonicalFile != request.directory ||
            request.profile != ScPack.installedProfile(c) || request.version != ScPack.installedVersion(c) ||
            request.requested != requested(c, request.profile) || request.touch != prefs(c).getBoolean("touch", false))
            return args
        val result = args.toMutableList()
        if (ScAuto.automatico(c) && result.none { it.startsWith("-Dsc.memoria.shared=") })
            result.add("-Dsc.memoria.shared=true")
        if (ScAuto.batterySaver(c) && result.none { it.startsWith("-Dsc.memoria.battery=") })
            result.add("-Dsc.memoria.battery=true")
        if (request.files.isNotEmpty() && result.none { it.startsWith("-Dfabric.addMods=") }) {
            result.add("-Dfabric.addMods=" + request.files.values.joinToString(File.pathSeparator) { it.absolutePath })
            request.injected = true
        }
        val ids = request.installed + (if (request.injected) request.files.keys else emptySet())
        if (request.touch) request.controls = ScTouch.bindings(dir, ids)
        return result
    }

    @JvmStatic fun confirm(c: Context, request: Selection?) {
        // Called immediately before starting JVMActivity. A repair and FCL's advanced launcher
        // cannot mark optional jars active. A changed launch resets the consecutive failure count.
        val key = if (request?.injected == true) request.key else ""
        val file = active(c)
        file.delete()
        ScTouch.write(c, request?.controls)
        runCatching {
            if (key.isEmpty()) failed(c).delete()
            else {
                if (failed(c).takeIf { it.isFile }?.readText() != "1:$key") failed(c).delete()
                file.writeText(key)
            }
        }
    }

    fun finished(c: Context, cause: String?) {
        runCatching {
            val file = active(c)
            val key = file.takeIf { it.isFile }?.readText().orEmpty()
            file.delete()
            if (key.isEmpty() || (cause != "mods" && cause != "mixin")) {
                failed(c).delete()
            } else {
                val count = if (failed(c).takeIf { it.isFile }?.readText() == "1:$key") 2 else 1
                failed(c).writeText("$count:$key")
            }
        }
    }
}
