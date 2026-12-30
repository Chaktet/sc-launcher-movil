package com.tungsten.fcl.sc

import android.content.Context
import android.content.pm.ApplicationInfo
import com.google.gson.JsonParser
import com.tungsten.fcl.activity.MainActivity
import com.tungsten.fcl.game.ModpackHelper
import com.tungsten.fcl.setting.Profiles
import com.tungsten.fclauncher.utils.FCLPath
import com.tungsten.fclcore.task.FetchTask
import com.tungsten.fclcore.task.Schedulers
import com.tungsten.fclcore.task.Task
import com.tungsten.fclcore.task.TaskExecutor
import com.tungsten.fclcore.task.TaskListener
import com.tungsten.fclcore.util.Logging
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.zip.CRC32
import java.util.zip.ZipFile

/**
 * SC: keeps the server's mobile modpack installed and up to date, then launches straight into the server
 * (PLAN-APP-ANDROID.md, phase 3).
 *
 * movil/sc-pack.json (written by auto_descargas.js on OVH-A) gives the version, the VERSIONED .mrpack URL and its
 * sha256. A new version is downloaded, its sha256 checked, and applied with FCL's own modpack update task (which
 * backs up and rolls back on failure) to one fixed instance. Afterwards every remote file of modrinth.index.json is
 * checked against its sha1 (FCL skips files that already exist without checking them) and re-downloaded if wrong.
 * The installed version is only recorded once all of that succeeded, so an interrupted update is simply redone.
 */
object ScPack {
    const val INSTANCE = "SC Cobblemon"
    /** Installs of the modpack tried in a row before the player sees the error (downloads cut on mobile data). */
    private const val INTENTOS_INSTALAR = 3
    const val SERVER = "mc.servidorcobblemon.es"
    private const val PREFS = "sc"
    private const val KEY_VERSION = "pack_version"
    private const val KEY_ARCHIVE = "pack_archive_sha256"
    private const val KEY_PROFILE = "perfil"               // the profile the player picked in Ajustes
    private const val KEY_INSTALLED_PROFILE = "pack_perfil" // the profile the installed pack belongs to

    /**
     * The two phone modpacks (Felix 27-10): «Móvil», the light default, and «Móvil PRO», the PC PRO set without the
     * desktop-only mods (built on the website by movil_pro.js). Both install into the same instance, so switching is a
     * pack update: the mods of the other profile go, options.txt and the worlds, screenshots and controls stay.
     */
    const val PROFILE_LIGHT = "movil"
    const val PROFILE_PRO = "pro"
    // Felix 28-10: «Móvil Lite», the Móvil pack without the Pokémon skins (same items, menus and forms), for phones
    // that cannot hold the Móvil pack in memory; built on the website from the Móvil pack by monta_pack_lite.js
    const val PROFILE_LITE = "lite"
    private val MANIFESTS = mapOf(
        PROFILE_LIGHT to "https://descargas.servidorcobblemon.es/movil/sc-pack.json",
        PROFILE_PRO to "https://descargas.servidorcobblemon.es/movil/sc-pack-pro.json",
        PROFILE_LITE to "https://descargas.servidorcobblemon.es/movil/sc-pack-lite.json"
    )
    private val DEBUG_MANIFEST_KEYS = mapOf(PROFILE_LIGHT to "debug_manifest_url", PROFILE_PRO to "debug_manifest_pro_url",
        PROFILE_LITE to "debug_manifest_lite_url")
    private val ALLOWED_PACK_HOSTS = setOf("descargas.servidorcobblemon.es")
    private val ALLOWED_FILE_HOSTS = setOf("cdn.modrinth.com", "descargas.servidorcobblemon.es")
    private val OVERRIDE_DIRS = listOf("overrides/", "client-overrides/")
    private val PACK_OPTION_KEYS = setOf("resourcePacks", "incompatibleResourcePacks")

    private val work = ScPackWork<Request>()
    private data class Request(val activity: MainActivity, val repair: Boolean)
    @Volatile private var prefetchGuard: ScPrefetchGuard? = null

    // «Cancelar» / «Reintentar» while the pack downloads or installs (a player on a dropping connection had to close
    // the app to try again, 27-10): stops our own download and FCL's install task
    private val cancelado get() = work.cancelled
    @Volatile private var tareaActual: TaskExecutor? = null
    @Volatile private var conexionActual: HttpURLConnection? = null

    @Volatile private var protectedRepo: com.tungsten.fcl.game.FCLGameRepository? = null
    @JvmStatic fun protectsInstall(repo: com.tungsten.fcl.game.FCLGameRepository, id: String?) =
        id == INSTANCE && protectedRepo === repo

    fun changingSettingsLocked() = work.locked()

    fun cancelar() {
        // Never close a subsequent request's connection while the cancelled worker unwinds.
        val (task, connection) = synchronized(work) {
            if (!work.cancel()) return
            tareaActual to conexionActual
        }
        task?.cancel()
        runCatching { connection?.disconnect() }
    }

    private fun siCancelado() {
        if (cancelado || prefetchGuard?.stop() == true) throw ScError("Cancelado", "")
    }

    private fun beforeTransfer() {
        if (cancelado || prefetchGuard?.stop(force = true) == true) throw ScError("Cancelado", "")
    }

    /**
     * Debug builds only (CI emulator test): prefs "sc" may point at a test manifest (debug_manifest_url, any host)
     * and skip launching the game after preparing it (debug_no_launch). Release builds ignore both.
     */
    private fun debugPrefs(context: Context) =
        if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) else null

    private class Manifest(val version: String, val url: String, val sha256: String, val size: Long)


    private fun ui(texto: String, pct: Int, detalle: String = "") {
        if (work.background) return // the background check works without touching the page
        ScUi.js("scApp.progreso(${JSONObject.quote(texto)}, $pct, ${JSONObject.quote(detalle)})")
    }

    // ---- In the background (Felix 27-10): on Wi-Fi the next pack is downloaded before JUGAR, and once a day the
    // installed files are checked (sha1 of the downloads, size+CRC of the bundled mods/packs) and the broken ones fixed.
    @Volatile private var ultimoFondo = 0L
    private const val KEY_REVISADO = "revision_silenciosa"

    fun prepararEnFondo(activity: MainActivity) {
        val ahora = System.currentTimeMillis()
        if (ahora - ultimoFondo < 30 * 60_000 || !ScAppUpdate.sinCoste(activity)) return
        if (!work.beginPrefetch()) return
        ultimoFondo = ahora
        Schedulers.io().execute {
            try {
                val perfil = profile(activity)
                prefetchGuard = ScPrefetchGuard {
                    !activity.isFinishing && !activity.isDestroyed && profile(activity) == perfil && ScAppUpdate.sinCoste(activity)
                }
                val repo = Profiles.getSelectedProfile().repository
                if (!repo.isLoaded) repo.refreshVersions()
                beforeTransfer()
                val debugUrl = debugPrefs(activity)?.getString(DEBUG_MANIFEST_KEYS.getValue(perfil), null)?.takeIf { it.isNotBlank() }
                val m = runCatching { fetchManifest(MANIFESTS.getValue(perfil), debugUrl) }.getOrNull() ?: return@execute
                beforeTransfer()
                val instalado = installedVersion(activity) == m.version && installedProfile(activity) == perfil && repo.hasVersion(INSTANCE)
                if (!instalado) {
                    download(m, if (repo.hasVersion(INSTANCE)) repo.getRunDirectory(INSTANCE) else null, silencioso = true) // JUGAR will find it ready
                } else {
                    val p = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    if (ahora - p.getLong(KEY_REVISADO, 0) > 20 * 3_600_000L) {
                        val cache = File(FCLPath.CACHE_DIR, "sc-pack-${m.version}.mrpack").takeIf { it.isFile && it.length() == m.size }
                        if (cache != null) {
                            verifyFiles(cache, repo.getRunDirectory(INSTANCE))
                            p.edit().putLong(KEY_REVISADO, System.currentTimeMillis()).apply()
                        }
                    }
                }
            } catch (e: Throwable) {
                Logging.LOG.log(Level.INFO, "SC pack: background work stopped", e)
            } finally {
                prefetchGuard = null
                work.finishPrefetch { ScUi.js("scApp.cancelado()") }?.let { next ->
                    startUserRequest(next.activity, next.repair)
                }
            }
        }
    }

    fun installedVersion(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_VERSION, null)

    /** Installs from before the profiles (0.1.0) have the light pack. */
    fun installedProfile(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_INSTALLED_PROFILE, null) ?: PROFILE_LIGHT

    fun profile(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PROFILE, null)?.takeIf { it in MANIFESTS } ?: PROFILE_LIGHT

    /** The new profile is installed on the next JUGAR. */
    fun setProfile(context: Context, profile: String) {
        if (profile !in MANIFESTS) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PROFILE, profile).apply()
    }

    /** JUGAR: makes sure the pack is current (installing/updating it if needed) and then launches the game. */
    fun playWhenReady(activity: MainActivity, forceRepair: Boolean = false) {
        val start = work.request(Request(activity, forceRepair)) {
            ScUi.js("scApp.progreso('Terminando una revisión de archivos…', -1, '')")
        }
        if (start) startUserRequest(activity, forceRepair)
    }

    private fun startUserRequest(activity: MainActivity, forceRepair: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) {
            work.finish()
            return
        }
        ScServicioDescarga.empezar(activity)
        Schedulers.io().execute {
            try {
                siCancelado()
                prepare(activity, forceRepair)
                val noLaunch = debugPrefs(activity)?.getBoolean("debug_no_launch", false) == true
                val request = if (forceRepair || noLaunch) null else
                    ScExtras.prepare(activity, Profiles.getSelectedProfile().repository.getRunDirectory(INSTANCE),
                        ::siCancelado, { conexionActual = it })
                siCancelado()
                Schedulers.androidUIThread().execute {
                    ScUi.js("scApp.listo()")
                    if (forceRepair) ScUi.js("scApp.dialogo('Reparar archivos', 'Todos los archivos están bien.', '', 'Entendido', '')")
                    else if (request != null && !activity.isFinishing && !activity.isDestroyed) activity.scLaunch(request)
                }
            } catch (e: ScError) {
                if (e.titulo == "Cancelado" || cancelado) { ScUi.js("scApp.cancelado()"); return@execute }
                // no notice for being offline: that is the player's connection, not something we can fix
                val codigo = when {
                    e.titulo == "Sin conexión" -> null
                    e.titulo == "Falta espacio" -> ScAvisos.SIN_ESPACIO
                    forceRepair -> ScAvisos.REPARAR
                    else -> ScAvisos.INSTALAR
                }
                codigo?.let { ScAvisos.enviar(activity, it, mapOf("k" to e.titulo.lowercase().replace(Regex("[^a-z]+"), "_").trim('_').take(40))) }
                ScUi.js("scApp.error(${JSONObject.quote(e.titulo)}, ${JSONObject.quote(e.texto)})")
            } catch (e: Throwable) {
                Logging.LOG.log(Level.WARNING, "SC pack: unexpected error", e)
                ScAvisos.enviar(activity, ScAvisos.INESPERADO, mapOf("n" to ScAvisos.clase(e)))
                ScUi.js("scApp.error('No se pudo preparar el juego', ${JSONObject.quote(e.message ?: e.javaClass.simpleName)})")
            } finally {
                try { ScServicioDescarga.terminar(activity) } finally { work.finish() }
            }
        }
    }

    private fun prepare(activity: MainActivity, forceRepair: Boolean) {
        val profile = Profiles.getSelectedProfile()
        val repo = profile.repository
        if (!repo.isLoaded) repo.refreshVersions()
        ui("Comprobando el modpack…", -1)

        ScAuto.perfilInicial(activity) // first install: the profile this phone can carry (only if never chosen)
        val perfil = profile(activity)
        val debugUrl = debugPrefs(activity)?.getString(DEBUG_MANIFEST_KEYS.getValue(perfil), null)?.takeIf { it.isNotBlank() }
        val manifest = runCatching { fetchManifest(MANIFESTS.getValue(perfil), debugUrl) }.getOrElse {
            Logging.LOG.log(Level.WARNING, "SC pack: manifest not reachable", it)
            null
        }
        val installed = installedVersion(activity)
        val hasInstance = repo.hasVersion(INSTANCE)

        if (manifest == null) {
            if (forceRepair) throw ScError("Sin conexión", "Hace falta internet para comprobar y reparar los archivos.")
            // Offline: playing is still possible with what is installed (the server will say if it is too old).
            if (hasInstance && installed != null) { antesDeJugar(activity, repo, null); return }
            throw ScError("Sin conexión", "Hace falta internet para descargar el modpack la primera vez.")
        }

        val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val digest = prefs.getString(KEY_ARCHIVE, null)
        if (!hasInstance || installed != manifest.version || installedProfile(activity) != perfil ||
            (digest != null && digest != manifest.sha256)) {
            val runDir = repo.getRunDirectory(INSTANCE)
            val mrpack = download(manifest, runDir)
            val configuration = repo.getModpackConfiguration(INSTANCE)
            val previous = if (configuration.isFile) ScInstallFiles.installed(configuration) else null
            val update = hasInstance && previous != null
            val reuseRuntime = installed != null && update && runCatching {
                !profile.getVersionSetting(INSTANCE).isNotCheckGame &&
                    repo.getVersionJar(repo.getVersion(INSTANCE)).length() > 0L
            }.getOrDefault(false)
            // A version-only publication with the identical SHA-256 needs no extraction.
            // Verification still repairs missing/corrupted mods and resource packs.
            if (reuseRuntime && installedProfile(activity) == perfil && digest == manifest.sha256) {
                verifyFiles(mrpack, runDir)
                pantallasRevisionCompleta(runDir)
                siCancelado()
                if (perfil == PROFILE_LITE) ScEmotes.remember(activity, mrpack, manifest.version)
                check(prefs.edit().putString(KEY_VERSION, manifest.version)
                    .putLong(KEY_REVISADO, System.currentTimeMillis()).commit())
                Logging.LOG.log(Level.INFO, "SC pack: identical archive verified")
                antesDeJugar(activity, repo, manifest)
                return
            }
            val options = ScInstallBackup(activity, runDir)
            val freshMenus = if (installed == null && !hasInstance && !configuration.exists() && !options.files.pending) {
                ScMenuSetup.capture(runDir)
            } else null
            val prior = options.capture(installed != null)
            val playerOptions = prior?.let { readOptions(it) }
            // Finish optional I/O while the previous installation is still fully valid.
            val candidate = if (update) {
                val modpack = ModpackHelper.readModpackManifest(mrpack.toPath(), StandardCharsets.UTF_8)
                resourceDelta(modpack.manifest as com.tungsten.fclcore.mod.modrinth.ModrinthManifest, runDir)
            } else null
            var complete = false
            try {
                siCancelado()
                val resuming = installed == null && options.files.pending
                val moveOldMods = hasInstance && !update && !resuming
                // Missing cfg still requires FCL's fresh install path. The last successful
                // inventory establishes ownership only, never runtime or integrity reuse.
                val known = previous ?: if (moveOldMods && installed != null && digest != null)
                    prefs.getStringSet(options.files.inventoryKey, null) else null
                options.files.begin(known, mrpack, resuming, moveOldMods)
                siCancelado()
                protectedRepo = repo
                // From here the instance is half one pack, half the other until this finishes: forget what was installed,
                // so a failure (or going back to the old profile) installs again instead of launching a mix
                check(activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_VERSION).remove(KEY_INSTALLED_PROFILE).remove(KEY_ARCHIVE)
                    .remove(options.files.inventoryKey).commit())
                options.files.protect()
                // If the previous catalog is missing, install over the folder. A tracked retry
                // keeps unrelated personal files in place, even when modpack.cfg was truncated.
                if (configuration.exists() && previous == null) {
                    // A process can die in the middle of FCL's non-atomic configuration write.
                    val damaged = File(configuration.parentFile, "sc-backup-" + java.util.UUID.randomUUID() + ".cfg")
                    if (!configuration.isFile || !configuration.renameTo(damaged))
                        throw ScError("No se pudo guardar", "No pudimos guardar la configuración incompleta.")
                }
                if (hasInstance && !update) {
                    // FCL refuses to install over a version that has no modpack.cfg («Version … already exists», CI 27-10):
                    // its version file goes too, so it installs as new; options.txt and the rest of the folder stay
                    repo.getVersionJson(INSTANCE).delete()
                    repo.refreshVersions()
                }
                var actualizar = update
                var intento = 1
                while (true) {
                    try {
                        install(profile, mrpack, actualizar, candidate, reuseRuntime && actualizar)
                        break
                    } catch (e: ScError) {
                        if (cancelado || e.titulo == "Cancelado" || intento >= INTENTOS_INSTALAR) throw e
                        intento++
                        if (actualizar) {
                            // An update that fails (NoSuchFileException seen on phones and in CI, 28-10) is not left broken:
                            // the pack is installed again from scratch over the folder, the way a first install does
                            Logging.LOG.log(Level.WARNING, "SC pack: update failed, installing from scratch")
                            ui("Reinstalando el modpack desde cero…", -1)
                            // Managed names survive the retry, so unrelated personal jars can stay in place.
                        } else {
                            // A download cut mid-install (SC-40 ModpackCompletionException, 0.1.20, 28-10: one player retried
                            // six times by hand) is retried by itself after a pause; the mods already downloaded stay in
                            // mods/ and are skipped, verifyFiles below checks them all afterwards
                            Logging.LOG.log(Level.WARNING, "SC pack: install failed, automatic retry $intento of $INTENTOS_INSTALAR")
                            val hasta = System.currentTimeMillis() + 5000L * intento
                            while (System.currentTimeMillis() < hasta) {
                                siCancelado()
                                ui("La conexión se cortó: reintentando sola ($intento de $INTENTOS_INSTALAR)…", -1)
                                Thread.sleep(500)
                            }
                        }
                        repo.getModpackConfiguration(INSTANCE).delete()
                        repo.getVersionJson(INSTANCE).delete()
                        repo.refreshVersions()
                        actualizar = false
                    }
                }
                verifyFiles(mrpack, runDir)
                siCancelado()
                options.files.reconcile()
                if (perfil == PROFILE_LITE) ScEmotes.remember(activity, mrpack, manifest.version)
                pantallasRevisionCompleta(runDir)
                playerOptions?.let { mergeOptions(File(runDir, "options.txt"), it, packOptions(mrpack)) }
                guardarOpcionesDelPack(activity, mrpack)
                if (!hasInstance && prior == null) ScAuto.ajustesIniciales(activity, File(runDir, "options.txt"))
                siCancelado()
                check(activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_VERSION, manifest.version).putString(KEY_INSTALLED_PROFILE, perfil)
                    .putString(KEY_ARCHIVE, manifest.sha256)
                    .putStringSet(options.files.inventoryKey, options.files.inventory)
                    // Skip the daily I/O pass right after a complete verification.
                    .putLong(KEY_REVISADO, System.currentTimeMillis()).commit())
                complete = true
                options.finish()
                if (freshMenus?.finish(mrpack) == true)
                    Logging.LOG.log(Level.INFO, "SC pack: new instance already has native FancyMenu screens")
                File(FCLPath.CACHE_DIR).listFiles { f -> f.name.matches(Regex("sc-pack-[a-zA-Z0-9._+-]+\\.mrpack")) }
                    ?.forEach { if (it != mrpack) it.delete() }
            } finally {
                protectedRepo = null
                candidate?.first?.delete()
                if (!complete) {
                    try { options.restore() } finally { options.files.restore() }
                }
            }
        } else if (forceRepair) {
            val archive = download(manifest)
            verifyFiles(archive, repo.getRunDirectory(INSTANCE))
            if (perfil == PROFILE_LITE) ScEmotes.remember(activity, archive, manifest.version)
            prefs.edit().putLong(KEY_REVISADO, System.currentTimeMillis()).apply()
            pantallasRevisionCompleta(repo.getRunDirectory(INSTANCE))
        }
        antesDeJugar(activity, repo, manifest)
    }

    /**
     * Felix 27-10, automatic corrections before every game: the server's packs active again and in their order
     * (Minecraft drops them all when a reload fails), a repair after a game closed by a broken mod, and what the last
     * game asked for (shorter view after stutter or heat, safe mode). Then the instance is pointed at the server.
     */
    private fun antesDeJugar(activity: MainActivity, repo: com.tungsten.fcl.game.FCLGameRepository, manifest: Manifest?) {
        val runDir = repo.getRunDirectory(INSTANCE)
        val opciones = File(runDir, "options.txt")
        if (ScAuto.consumirReparar(activity)) {
            val cache = manifest?.let { runCatching { download(it) }.getOrNull() }
                ?: File(FCLPath.CACHE_DIR, "sc-pack-${installedVersion(activity)}.mrpack").takeIf { it.isFile }
            if (cache != null) {
                ui("Revisando los archivos tras el último fallo…", -1)
                verifyFiles(cache, runDir)
                ScAuto.ponerNota(activity, "El juego se cerró por un archivo dañado: lo hemos revisado y reparado.")
            }
        }
        reponerPacks(activity, opciones)
        teclaDelMapa(opciones)
        ScAuto.antesDeJugar(activity, opciones)
        selectAndConfigure(serverFor(activity))
    }

    private const val KEY_PACK_OPCIONES = "pack_opciones"

    /** The pack's own resourcePacks lines, kept to put them back before every game. */
    private fun guardarOpcionesDelPack(c: Context, mrpack: File) {
        val lineas = runCatching {
            ZipFile(mrpack).use { z ->
                val e = OVERRIDE_DIRS.firstNotNullOfOrNull { z.getEntry(it + "options.txt") } ?: return
                z.getInputStream(e).bufferedReader().readLines().filter { l -> PACK_OPTION_KEYS.any { l.startsWith("$it:") } }
            }
        }.getOrNull() ?: return
        if (lineas.isNotEmpty()) c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PACK_OPCIONES, lineas.joinToString("\n")).apply()
    }

    private fun reponerPacks(c: Context, opciones: File) {
        var guardadas = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PACK_OPCIONES, null)
        if (guardadas == null) {
            // installs from before 0.1.14: read them from the cached pack once
            File(FCLPath.CACHE_DIR, "sc-pack-${installedVersion(c)}.mrpack").takeIf { it.isFile }?.let { guardarOpcionesDelPack(c, it) }
            guardadas = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PACK_OPCIONES, null) ?: return
        }
        ScAuto.ajustar(opciones, guardadas.lineSequence().filter { it.contains(':') }
            .associate { it.substringBefore(':') to it.substringAfter(':') })
    }

    /** options.txt as ordered key → line ("key:value"), or null when there is none. */
    private fun readOptions(f: File): LinkedHashMap<String, String>? {
        if (!f.isFile) return null
        val m = LinkedHashMap<String, String>()
        f.readLines(StandardCharsets.UTF_8).forEach { l -> l.substringBefore(':', "").takeIf { it.isNotEmpty() }?.let { m[it] = l } }
        return m
    }

    /** The options.txt inside the .mrpack, as [readOptions] gives a file; empty when it has none. */
    private fun packOptions(mrpack: File): LinkedHashMap<String, String> {
        val m = LinkedHashMap<String, String>()
        runCatching {
            ZipFile(mrpack).use { z ->
                val e = OVERRIDE_DIRS.firstNotNullOfOrNull { z.getEntry(it + "options.txt") } ?: return@use
                z.getInputStream(e).bufferedReader(StandardCharsets.UTF_8).readLines()
                    .forEach { l -> l.substringBefore(':', "").takeIf { it.isNotEmpty() }?.let { m[it] = l } }
            }
        }
        return m
    }

    /**
     * A pack update ships its own options.txt; the player's settings (keys, video, sound, language…) are kept on top
     * of it. Only the resource pack lists come from the pack, so a new pack order still applies.
     * The pack's lines are read from the .mrpack ([pack]): FCL's update leaves a file the game has rewritten as it is,
     * so on disk there is only the player's, and the keys the pack sets for mods the player did not have before (Móvil →
     * Móvil PRO: Xaero's map on N) never arrived (Felix 12-11: the «Pokémon» button, M, opened the map).
     */
    private fun mergeOptions(f: File, player: Map<String, String>, pack: Map<String, String>) {
        val fromPack = LinkedHashMap(readOptions(f) ?: LinkedHashMap())
        for ((k, line) in pack) fromPack[k] = line
        for ((k, line) in player) if (k !in PACK_OPTION_KEYS) fromPack[k] = line
        replaceOptions(f) { it.writeText(fromPack.values.joinToString("\n", postfix = "\n"), StandardCharsets.UTF_8) }
    }

    private const val TECLA_MAPA = "key_gui.xaero_open_map"
    private const val TECLA_POKEMON = "key_key.cobblemon.summary"

    /**
     * Before every game: Xaero's world map opens with M unless options.txt says otherwise, the same key as Cobblemon's
     * Pokémon menu and our «Pokémon» touch button, and the map wins. With no line for the map, or the map on the Pokémon
     * key, the map goes to N (the key the PC packs give it). Any other key the player chose stays. Without Xaero the
     * game drops the line by itself.
     */
    internal fun teclaDelMapa(opciones: File) {
        if (!opciones.isFile) return
        val pokemon = ScAuto.leer(opciones, TECLA_POKEMON) ?: "key.keyboard.m"
        val mapa = ScAuto.leer(opciones, TECLA_MAPA)
        if (mapa != null && mapa != pokemon) return
        if (pokemon == "key.keyboard.n") return
        ScAuto.ajustar(opciones, mapOf(TECLA_MAPA to "key.keyboard.n"))
    }

    private fun fetchManifest(url: String, debugUrl: String?): Manifest {
        val j = JSONObject(httpText(debugUrl ?: url))
        val m = Manifest(j.getString("version"), j.getString("url"), j.getString("sha256").lowercase(), j.getLong("size"))
        val u = URL(m.url)
        require(m.version.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._+-]{0,99}")) && m.size in 1L..1_073_741_824L)
        require(debugUrl != null || (u.protocol == "https" && u.host in ALLOWED_PACK_HOSTS)) { "pack URL not allowed: ${m.url}" }
        require(Regex("^[0-9a-f]{64}$").matches(m.sha256)) { "bad sha256" }
        return m
    }

    /**
     * Downloads the .mrpack into the cache (kept until the next version) and checks its sha256. Built for bad mobile
     * connections (Felix 27-10, «descargas a prueba de cortes»): a cut resumes where it stopped (HTTP Range on the .part
     * file), it retries by itself with growing waits, and from the second try it also uses the direct route
     * (directo.servidorcobblemon.es, the same files without Cloudflare, as the desktop launcher does). A background
     * prefetch and JUGAR never download the same file at the same time (descargaLock).
     */
    private val descargaLock = java.util.concurrent.locks.ReentrantLock()

    // Read only an unambiguous, locally installed SC jar. Archive names and
    // network metadata never choose a file on the player's phone.
    private fun installedMenu(runDir: File?): File? = runCatching {
        val mods = File(runDir?.canonicalFile ?: return null, "mods")
        if (mods.canonicalFile != mods.absoluteFile) return null
        val pattern = Regex("sc-menus-cliente-[0-9]+[.][0-9]+[.][0-9]+[.]jar")
        mods.listFiles { _, name -> pattern.matches(name) }?.singleOrNull()
            ?.takeIf { it.isFile && it.canonicalFile == it.absoluteFile }
    }.getOrNull()

    private fun installedUi(runDir: File?): File? = runCatching {
        val packs = File(runDir?.canonicalFile ?: return null, "resourcepacks")
        if (packs.canonicalFile != packs.absoluteFile) return null
        listOf("Cobblemon Interface Modded v1.9.4.zip", "Cobblemon Interface v1.6.0.zip")
            .map { File(packs, it) }
            .singleOrNull { it.canonicalFile == it.absoluteFile && it.isFile && it.length() >= 1_048_576L }
    }.getOrNull()

    private fun download(m: Manifest, runDir: File? = null, silencioso: Boolean = false): File {
        val dir = File(FCLPath.CACHE_DIR).apply { mkdirs() }
        val target = File(dir, "sc-pack-${m.version}.mrpack")
        if (target.length() == m.size && sha256(target) == m.sha256) return target
        if (!descargaLock.tryLock()) {
            if (!silencioso) ui("Terminando la descarga que empezó en segundo plano…", -1)
            descargaLock.lock()
        }
        try {
            if (target.length() == m.size && sha256(target) == m.sha256) return target
            val previous = dir.listFiles()?.filter { it != target && it.isFile &&
                it.name.matches(Regex("sc-pack-[a-zA-Z0-9._+-]+\\.mrpack")) }?.maxByOrNull { it.lastModified() }
            if (previous != null && previous.length() == m.size && sha256(previous) == m.sha256) {
                siCancelado()
                if (previous.renameTo(target)) return target
            }
            if (dir.usableSpace < m.size * 3) {
                throw ScError("Falta espacio", "Libera unos ${m.size * 3 / 1_048_576} MB en el móvil y vuelve a pulsar JUGAR.")
            }
            val part = File(dir, target.name + ".part")
            if (part.length() > m.size) part.delete()
            // A resumable transfer wins over starting a new delta.
            if (previous != null && part.length() == 0L) {
                val tmp = File(dir, target.name + ".delta")
                tmp.delete()
                if (!silencioso) ui("Reutilizando archivos del móvil…", -1)
                beforeTransfer()
                if (ScRanges.assemble(previous, tmp, m.url, m.size, m.sha256, ::siCancelado,
                        { conexionActual = it }, installedMenu(runDir), installedUi(runDir))) {
                    siCancelado()
                    if (tmp.renameTo(target)) return target
                    tmp.delete()
                }
            }
            if (part.length() == m.size && sha256(part) == m.sha256 && part.renameTo(target)) return target
            if (part.length() == m.size) part.delete()
            val urls = listOf(m.url) + listOfNotNull(
                URL(m.url).takeIf { it.host == "descargas.servidorcobblemon.es" }?.let { m.url.replaceFirst("://descargas.", "://directo.") })
            var ultimo: Exception? = null
            for (intento in 0 until 5) {
                siCancelado()
                if (intento > 0) {
                    val espera = longArrayOf(0, 3, 8, 15, 30)[intento]
                    if (!silencioso) ui("Se cortó la conexión · reintentando en $espera s (intento ${intento + 1} de 5)", -1)
                    for (s in 0 until espera) { siCancelado(); Thread.sleep(1000) }
                }
                val url = urls[if (intento == 0) 0 else intento % urls.size]
                try {
                    beforeTransfer()
                    descargarTramo(m, url, part, silencioso)
                    if (part.length() == m.size) break
                } catch (e: ScError) {
                    throw e
                } catch (e: Exception) {
                    ultimo = e
                    Logging.LOG.log(Level.INFO, "SC pack: download try ${intento + 1} failed at ${part.length()} bytes", e)
                }
            }
            if (part.length() != m.size) {
                if (ultimo != null) MainActivity.getInstance()?.let { ScAvisos.enviar(it, ScAvisos.DESCARGA_PARADA, mapOf("n" to ScAvisos.clase(ultimo!!))) }
                throw ScError("No se pudo descargar", "La conexión se cortó varias veces. Lo descargado se guarda: pulsa Reintentar y seguirá donde se quedó.")
            }
            if (!silencioso) ui("Comprobando la descarga…", -1)
            if (sha256(part) != m.sha256) {
                part.delete()
                throw ScError("Descarga dañada", "El modpack no llegó completo. Vuelve a intentarlo.")
            }
            target.delete()
            if (!part.renameTo(target)) throw ScError("No se pudo guardar", "No se pudo guardar el modpack en el móvil.")
            return target
        } finally {
            descargaLock.unlock()
        }
    }

    /** One try: continues the .part file from its length (Range) or starts again if the server ignores the range. */
    private fun descargarTramo(m: Manifest, url: String, part: File, silencioso: Boolean) {
        val desde = part.length()
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("Accept-Encoding", "identity")
        if (desde > 0) c.setRequestProperty("Range", "bytes=$desde-")
        conexionActual = c
        try {
            val code = c.responseCode
            val anadir = desde > 0 && code == 206
            if (code == 206 && c.getHeaderField("Content-Range") != "bytes $desde-${m.size-1}/${m.size}")
                throw java.io.IOException("Wrong range")
            if (code != 200 && code != 206) throw java.io.IOException("HTTP $code")
            java.io.FileOutputStream(part, anadir).buffered(128 * 1024).use { out ->
                c.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    var done = if (anadir) desde else 0L
                    var lastPct = -1
                    while (true) {
                        siCancelado()
                        val n = input.read(buf)
                        if (n < 0) break
                        if (done + n > m.size) throw java.io.IOException("more bytes than announced")
                        out.write(buf, 0, n)
                        done += n
                        val pct = (done * 100 / m.size).toInt()
                        if (pct != lastPct && !silencioso) {
                            lastPct = pct
                            // Changing the stage title resets the remaining-time estimate in the WebView.
                            ui("Descargando el modpack", pct, "${done / 1_048_576} / ${m.size / 1_048_576}\u00a0MB · ${m.version.substringBefore('-')}")
                        }
                    }
                }
            }
        } finally {
            conexionActual = null
            c.disconnect()
        }
    }

    private fun resourceDelta(index: com.tungsten.fclcore.mod.modrinth.ModrinthManifest, runDir: File): Pair<File, File>? {
        val f = index.files.singleOrNull { it.path == "resourcepacks/SC-Pack-Movil.zip" ||
            it.path == "resourcepacks/SC-Pack.zip" } ?: return null
        val digest = f.hashes["sha512"]?.lowercase() ?: return null
        val source = f.downloads.firstOrNull()?.toExternalForm() ?: return null
        val old = File(runDir, f.path)
        if (!old.isFile || old.length() == f.fileSize.toLong() || old.canonicalFile != old.absoluteFile) return null
        val tmp = File(old.parentFile, old.name + ".sc-new")
        if (tmp.isFile) tmp.delete()
        ui("Reutilizando texturas…", -1)
        return if (ScRanges.assemble(old, tmp, source, f.fileSize.toLong(), digest, ::siCancelado, { conexionActual = it }))
            tmp to old else null
    }

    /** Installs or updates the instance with FCL's own modpack tasks and waits for them, reporting progress. */
    private fun install(profile: com.tungsten.fcl.setting.Profile, mrpack: File, update: Boolean,
                        candidate: Pair<File, File>?, reuseRuntime: Boolean) {
        val modpack = ModpackHelper.readModpackManifest(mrpack.toPath(), StandardCharsets.UTF_8)
        val task: Task<*> = if (update) {
            // Not FCL's update task: it first copies the whole instance (~400 MB, 10,000+ files) to .minecraft/backup
            // as a single step («0 / 1 pasos» for minutes, Felix 27-10) and never deletes those copies, so every pack
            // update filled the phone a bit more. The Modrinth install task updates by itself: with the old
            // modpack.cfg it removes the files the new pack dropped and keeps the rest.
            val index = modpack.manifest as com.tungsten.fclcore.mod.modrinth.ModrinthManifest
            object : com.tungsten.fclcore.mod.modrinth.ModrinthInstallTask(profile.getDependency(), mrpack, modpack,
                index, INSTANCE, reuseRuntime) {
                override fun execute() {
                    super.execute()
                    // FCL removed stale entries. Its completion task will obtain any missing
                    // files if an atomic swap here fails.
                    candidate?.let { (tmp, dest) -> if (!dest.exists()) tmp.renameTo(dest) }
                }
            }
        } else {
            ModpackHelper.getInstallTask(profile, mrpack, INSTANCE, modpack)
        }
        val texto = if (update) "Actualizando el modpack…" else "Instalando el modpack…"
        ui(texto, 0)
        val latch = CountDownLatch(1)
        var ok = false
        var error: Exception? = null
        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        val progress = ScProgress(FetchTask.speedEvent.channel(FetchTask.SpeedEvent::class.java))
        lateinit var executor: TaskExecutor
        // The last steps are the big downloads (Cobblemon alone is 140 MB) and can take minutes on a slow connection:
        // the download speed shows they are moving (players reported «stuck at 99 %», 27-10)
        val speed = java.util.concurrent.atomic.AtomicInteger(0)
        // Unpacking the overrides (~10,000 small files, SC-Pack-Movil.zip included) runs locally with no download speed
        // and used to look frozen on one step («18 / 37 pasos», 27-10): while it runs, its own file count is shown.
        val local = java.util.concurrent.atomic.AtomicReference<com.tungsten.fclcore.mod.ModpackInstallTask<*>?>(null)
        val inicio = java.util.concurrent.ConcurrentHashMap<Task<*>, Long>()
        var ultimoHecho = -1L
        var desdeHecho = 0L
        val primerFallo = java.util.concurrent.atomic.AtomicReference<Pair<Task<*>, Throwable>?>(null)
        fun paint(force: Boolean = false) = progress.render(force) {
            local.get()?.let { t ->
                val hechos = t.filesDone
                val de = t.filesTotal
                val ahora = System.currentTimeMillis()
                if (hechos != ultimoHecho) { ultimoHecho = hechos; desdeHecho = ahora }
                // one big file (the 72 MB resource pack) takes a while by itself: say which one instead of a still count
                val nombre = t.messageProperty().get()?.substringAfterLast('/')?.takeIf { ahora - desdeHecho > 3000 && it.isNotEmpty() }
                val detalle = if (de > 0) "%,d de %,d archivos".format(hechos, de).replace(',', '.') +
                    (nombre?.let { " · $it" } ?: "") else ""
                ui("Descomprimiendo el modpack (archivos del juego)…", if (de > 0) (hechos * 100 / de).toInt() else -1, detalle)
                return@render
            }
            val finished = completed.get()
            val total = executor.taskCount.coerceAtLeast(1)
            val mbs = if (speed.get() > 0) " · " + "%.1f".format(speed.get() / 1_048_576.0) + " MB/s" else ""
            val detail = if (total - finished in 1..50 && speed.get() > 0) "Descargando los últimos archivos$mbs" else "$finished / $total pasos$mbs"
            ui(texto, (finished * 100 / total).coerceAtMost(99), detail)
        }
        fun detach(task: Task<*>) {
            if (task is com.tungsten.fclcore.mod.ModpackInstallTask<*>) {
                task.setFileProgressListener(null)
                local.compareAndSet(task, null)
            }
        }
        executor = task.executor(object : TaskListener() {
            override fun onRunning(task: Task<*>) {
                inicio[task] = System.currentTimeMillis()
                if (task is com.tungsten.fclcore.mod.ModpackInstallTask<*>) {
                    local.set(task)
                    // A cache hit may unpack thousands of files between network ticks.
                    // Use the same bounded renderer as downloads and task completions.
                    task.setFileProgressListener {
                        if (local.get() === task) runCatching { paint() }
                    }
                    paint(true)
                }
            }

            override fun onFinished(task: Task<*>) {
                // which step takes the time on a real phone (players saw one step last for minutes, 27-10)
                inicio.remove(task)?.let { t0 ->
                    val ms = System.currentTimeMillis() - t0
                    if (ms > 2000) Logging.LOG.log(Level.INFO, "SC pack: step ${task.javaClass.simpleName} took $ms ms")
                }
                detach(task)
                completed.incrementAndGet()
                paint()
            }

            override fun onFailed(task: Task<*>, throwable: Throwable) {
                inicio.remove(task)
                detach(task)
                // the first step that broke: FCL's final error is a bare ModpackCompletionException (0.1.20 SC-40s, 28-10)
                primerFallo.compareAndSet(null, task to throwable)
            }

            override fun onStop(success: Boolean, executor: TaskExecutor) {
                ok = success
                error = executor.exception
                progress.close()
                latch.countDown()
            }
        })
        // The speed timer fires every second from its own thread, even after FCL stops.
        // a download that stays at 0 B/s for 3 minutes is reported once (SC-41), with the step it stopped at (s) and the
        // step running longest (k). The speed timer fires every second even when nothing downloads, so the clock only
        // runs while a FetchTask is executing: local steps (unpacking, «103 / 103 pasos») sent false SC-41s (27-10)
        val movido = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val avisado = AtomicBoolean(false)
        val speedHandler = java.util.function.Consumer<FetchTask.SpeedEvent> { e ->
            runCatching {
                speed.set(e.speed); paint()
                val ahora = System.currentTimeMillis()
                if (e.speed > 0 || inicio.keys.none { it is FetchTask<*> }) movido.set(ahora)
                else if (ahora - movido.get() > 180_000 && avisado.compareAndSet(false, true)) {
                    val paso = inicio.entries.minByOrNull { it.value }?.key?.javaClass?.simpleName
                        ?.takeIf { Regex("^[A-Za-z0-9._-]{1,60}$").matches(it) } ?: "otro"
                    MainActivity.getInstance()?.let {
                        ScAvisos.enviar(it, ScAvisos.DESCARGA_PARADA, mapOf("s" to "${completed.get()}-${executor.taskCount}", "k" to paso))
                    }
                }
            }
        }
        progress.listen(speedHandler)
        try {
            siCancelado()
            executor.start()
            // cancel() rejects executors that have not started. Publish only when it is safe,
            // and close the gap if a cancellation arrived during start().
            tareaActual = executor
            if (cancelado) executor.cancel()
            latch.await()
            siCancelado()
        } finally {
            tareaActual = null
            // Also release the handlers if start() fails or the waiting thread is interrupted.
            progress.close()
            local.getAndSet(null)?.setFileProgressListener(null)
        }
        if (!ok) {
            Logging.LOG.log(Level.WARNING, "SC pack: install/update failed", error)
            // the class of FCL's failure says what broke (download, disk, bad file); the ScError below adds SC-40
            val fallo = primerFallo.get()
            (fallo?.second ?: error)?.let { err ->
                // the deepest cause of the first failed step and the file it was writing (name only, no path)
                var raiz: Throwable = err
                while (raiz.cause != null && raiz.cause !== raiz) raiz = raiz.cause!!
                val paso = fallo?.first
                val destino = (paso as? com.tungsten.fclcore.task.FileDownloadTask)?.file?.name
                val archivo = (destino ?: (raiz.message ?: "").substringAfterLast('/')).replace(Regex("[^A-Za-z0-9._-]"), "_").take(60)
                val extra = mutableMapOf("n" to ScAvisos.clase(raiz), "f" to archivo)
                paso?.javaClass?.simpleName?.takeIf { it.isNotEmpty() }?.let { extra["k"] = it }
                // an HTTP status says «server/CDN refused», no status «the phone's connection»
                (raiz as? com.tungsten.fclcore.util.io.ResponseCodeException)?.let { extra["h"] = it.responseCode.toString() }
                MainActivity.getInstance()?.let { ScAvisos.enviar(it, ScAvisos.INSTALAR, extra) }
                Logging.LOG.log(Level.WARNING, "SC pack: install failed at ${paso?.javaClass?.simpleName} ($archivo): ${raiz.javaClass.simpleName}: ${raiz.message}", raiz)
            }
            throw ScError(if (update) "No se pudo actualizar" else "No se pudo instalar",
                "Ha fallado la instalación del modpack. Vuelve a intentarlo; si sigue fallando, usa «Reparar archivos».")
        }
        profile.repository.refreshVersions()
    }

    private fun fileLabel(path: String) = when {
        path.startsWith("resourcepacks/") -> "Texturas del juego"
        path.startsWith("mods/") -> "Mods del juego"
        else -> "Recursos del juego"
    }

    /**
     * Checks every remote file of the pack (modrinth.index.json, sha1) in the instance folder and downloads again
     * the missing or wrong ones. Paths are confined to the instance folder.
     */
    private fun verifyFiles(mrpack: File, runDir: File) {
        val index = ZipFile(mrpack).use { z ->
            val e = z.getEntry("modrinth.index.json") ?: throw ScError("Modpack no válido", "Al modpack le falta su índice.")
            z.getInputStream(e).bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
        }
        val files = index.getAsJsonArray("files")
        val root = runDir.canonicalFile
        files.forEachIndexed { i, el ->
            // 29-10: «Reparar archivos» never looked at Cancelar, so it ran to the end with the button stuck on
            // «Cancelando…» and every new try did nothing until then
            siCancelado()
            val f = el.asJsonObject
            val env = f.getAsJsonObject("env")
            if (env != null && env.get("client")?.asString == "unsupported") return@forEachIndexed
            val rel = f.get("path").asString
            val dest = File(root, rel).canonicalFile
            if (!dest.path.startsWith(root.path + File.separator)) throw ScError("Modpack no válido", "Ruta no permitida: $rel")
            val sha1 = f.getAsJsonObject("hashes").get("sha1").asString.lowercase()
            ui("Comprobando archivos…", i * 100 / files.size(), fileLabel(rel))
            if (dest.isFile && hash(dest, "SHA-1") == sha1) return@forEachIndexed
            val url = f.getAsJsonArray("downloads").map { it.asString }
                .firstOrNull { runCatching { URL(it) }.getOrNull()?.let { u -> u.protocol == "https" && u.host in ALLOWED_FILE_HOSTS } == true }
                ?: throw ScError("Modpack no válido", "Falta una dirección de descarga válida. Avisa a soporte.")
            ui("Descargando archivos…", i * 100 / files.size(), fileLabel(rel))
            val tmp = File(dest.path + ".sc-tmp")
            dest.parentFile?.mkdirs()
            runCatching {
                beforeTransfer()
                val c = URL(url).openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 30000
                conexionActual = c // Cancelar cuts it
                try {
                    if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
                    c.inputStream.use { input ->
                        tmp.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                siCancelado()
                                val n = input.read(buffer)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                } finally {
                    conexionActual = null
                    c.disconnect()
                }
            }.onFailure { tmp.delete(); siCancelado(); throw ScError("No se pudo descargar", "Revisa tu conexión y vuelve a intentarlo.") }
            if (hash(tmp, "SHA-1") != sha1) {
                tmp.delete()
                throw ScError("Descarga dañada", "Un archivo llegó dañado. Vuelve a intentarlo.")
            }
            if (!tmp.renameTo(dest)) throw ScError("No se pudo guardar", "Comprueba que tengas espacio libre en el móvil y vuelve a intentarlo.")
        }
        verifyOverrides(mrpack, root)
    }

    /**
     * sc-menus-cliente (movil.2+) skips its 10,000-file screens check while its stamp says the last full pass was clean
     * for the same manifest (docs/PLAN-ARRANQUE-RAPIDO.md, 1a). «Reparar archivos» and every pack install or update
     * remove the stamp, so the next game start checks every screen file again.
     */
    private fun pantallasRevisionCompleta(runDir: File) {
        runCatching { File(runDir, "config/sc-menus-cliente/rapido.txt").delete() }
    }

    /**
     * Files shipped inside the .mrpack (overrides/), not in the download list: our mobile pack carries Cobblemon,
     * sc-avisos-cliente and the resource pack this way. Only mods/ and resourcepacks/ are checked (size + CRC-32 from
     * the zip) and restored from the .mrpack itself; configs and options.txt belong to the player and are left alone.
     */
    private fun verifyOverrides(mrpack: File, root: File) {
        ZipFile(mrpack).use { z ->
            val entries = z.entries().asSequence().filter { e ->
                !e.isDirectory && OVERRIDE_DIRS.any { d -> e.name.startsWith(d) } &&
                    e.name.substringAfter('/').let { it.startsWith("mods/") || it.startsWith("resourcepacks/") }
            }.toList()
            entries.forEachIndexed { i, e ->
                siCancelado()
                val rel = e.name.substringAfter('/')
                val dest = File(root, rel).canonicalFile
                if (!dest.path.startsWith(root.path + File.separator)) throw ScError("Modpack no válido", "Ruta no permitida: $rel")
                ui("Comprobando archivos…", i * 100 / entries.size, fileLabel(rel))
                if (dest.isFile && dest.length() == e.size && crc32(dest) == e.crc) return@forEachIndexed
                val tmp = File(dest.path + ".sc-tmp")
                dest.parentFile?.mkdirs()
                z.getInputStream(e).use { inp -> tmp.outputStream().use { inp.copyTo(it, 64 * 1024) } }
                if (tmp.length() != e.size || crc32(tmp) != e.crc) {
                    tmp.delete()
                    throw ScError("Modpack dañado", "El modpack contiene un archivo dañado. Vuelve a intentarlo.")
                }
                if (!tmp.renameTo(dest)) throw ScError("No se pudo guardar", "Comprueba que tengas espacio libre en el móvil y vuelve a intentarlo.")
            }
        }
    }

    private fun crc32(f: File): Long {
        val c = CRC32()
        f.inputStream().use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                c.update(buf, 0, n)
            }
        }
        return c.value
    }

    /**
     * The server JUGAR enters. Debug builds only: debug_no_server makes the game stop at its title screen (the CI
     * emulator checks the menus there and must not join the real server with its test account).
     */
    private fun serverFor(context: Context) =
        if (debugPrefs(context)?.getBoolean("debug_no_server", false) == true) "" else SERVER

    /** Selects our instance and points it at the server (quickPlay: JUGAR enters the server directly). */
    private fun selectAndConfigure(server: String) {
        val latch = CountDownLatch(1)
        Schedulers.androidUIThread().execute {
            try {
                val profile = Profiles.getSelectedProfile()
                profile.selectedVersion = INSTANCE
                profile.repository.specializeVersionSetting(INSTANCE)?.let { vs ->
                    if (vs.serverIp != server) vs.serverIp = server
                    // the last game closed because of the graphics: try the next renderer (Felix 27-10, automatic)
                    MainActivity.getInstance()?.let { a ->
                        val lista = com.mio.manager.RendererManager.rendererList
                        // the last game drew its screens without letters (mod notice SC-89): always read, so the mark goes
                        val sinLetras = ScLetras.consumir(a, profile.repository.getRunDirectory(INSTANCE), vs.renderer, lista.map { it.id })
                        if (ScAuto.consumirRender(a)) {
                            if (lista.size > 1) {
                                val i = lista.indexOfFirst { it.id == vs.renderer }
                                val otro = lista[(i + 1).mod(lista.size)]
                                vs.renderer = otro.id
                                ScAuto.ponerNota(a, "La última vez fallaron los gráficos: ahora probamos el modo «${otro.name}». Puedes cambiarlo en Ajustes.")
                            }
                        } else if (sinLetras == ScLetras.NINGUNO) {
                            ScAuto.ponerNota(a, "El juego no consigue dibujar las letras con ningún modo gráfico de este móvil. Pulsa «Informe para soporte» en Ajustes y envíanoslo.")
                        } else if (sinLetras != null) {
                            lista.firstOrNull { it.id == sinLetras }?.let { otro ->
                                vs.renderer = otro.id
                                ScAuto.ponerNota(a, "La última vez el juego no dibujó las letras: ahora probamos el modo gráfico «${otro.name}». Puedes cambiarlo en Ajustes.")
                            }
                        }
                    }
                    // the game's own notices (sc-avisos-cliente) follow the app's switch, as -Dsc.avisos does on the PC
                    val avisos = "-Dsc.avisos=" + (if (MainActivity.getInstance()?.let { ScAvisos.activo(it) } != false) "1" else "0")
                    val args = (vs.javaArgs.split(Regex("\\s+")).filter { it.isNotBlank() && !it.startsWith("-Dsc.avisos=") } + avisos).joinToString(" ")
                    if (vs.javaArgs != args) vs.javaArgs = args
                }
            } finally {
                latch.countDown()
            }
        }
        latch.await()
    }

    private fun httpText(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 10000
        c.useCaches = false
        c.setRequestProperty("Cache-Control", "no-cache")
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun sha256(f: File) = hash(f, "SHA-256")

    private fun hash(f: File, alg: String): String {
        val md = MessageDigest.getInstance(alg)
        f.inputStream().use { inp ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
