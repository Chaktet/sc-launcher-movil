package com.tungsten.fcl.sc

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.tungsten.fclauncher.bridge.FCLBridge
import com.tungsten.fclcore.util.platform.MemoryUtils
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * SC: what the app corrects by itself between games (Felix 27-10: «detección de errores automáticos y correcciones
 * automáticas»). Each game leaves a note here (how it closed, how it ran) and the next JUGAR acts on it:
 *  - closed by a broken mod → the files are repaired before playing (ScPack);
 *  - closed by the graphics → another renderer is tried (ScPack.selectAndConfigure);
 *  - two closes in a row → the error screen offers «modo seguro» (basic graphics, minimum view distance);
 *  - stuttering (low FPS) or a hot phone → one step down the performance ladder ([antesDeJugar]), smooth games one up;
 *  - weak phones (memory, cores, GPU: [gama]) start a few steps down;
 *  - the first install picks the profile and the view distance from the phone's memory.
 * Everything lives in the «sc» preferences; options.txt is only changed through [opcion].
 */
object ScAuto {
    private const val PREFS = "sc"
    private const val K_REPARAR = "auto_reparar"
    private const val K_RENDER = "auto_render"
    private const val K_SEGUIDOS = "cierres_seguidos"
    private const val K_SEGURO = "modo_seguro"
    private const val K_LENTO = "auto_lento"
    private const val K_NOTA = "auto_nota"
    private const val K_INICIAL = "auto_inicial_hecho"
    private const val K_ELEGIDO = "perfil_elegido"
    private const val K_SIN_MEMORIA = "pack_sin_memoria"
    private const val K_NIVEL = "rend_nivel"
    private const val K_BUENO = "rend_bueno"
    private const val K_BUENAS = "rend_buenas"
    private const val K_GAMA_HECHA = "rend_gama_hecha"
    private const val K_GPU = "gpu"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- how the last game closed (ScCierre, GameMenu.onExit) ----

    @JvmStatic
    fun cierreConError(c: Context, causa: String) {
        val e = p(c).edit()
        if (causa == "mods" || causa == "mixin") e.putBoolean(K_REPARAR, true)
        if (causa == "graficos" || causa == "nativo") e.putBoolean(K_RENDER, true)
        e.putInt(K_SEGUIDOS, p(c).getInt(K_SEGUIDOS, 0) + 1).commit()
        ScExtras.finished(c, causa)
    }

    @JvmStatic
    fun cierreNormal(c: Context) {
        p(c).edit().putInt(K_SEGUIDOS, 0).commit()
        ScExtras.finished(c, null)
    }

    // A voluntary cap for this launcher. Never write maxFps or any graphics setting for it.
    fun batterySaver(c: Context): Boolean = p(c).getBoolean("battery_saver", false)
    fun setBatterySaver(c: Context, enabled: Boolean) {
        p(c).edit().putBoolean("battery_saver", enabled).apply()
    }

    fun cierresSeguidos(c: Context) = p(c).getInt(K_SEGUIDOS, 0)

    fun consumirReparar(c: Context): Boolean = p(c).getBoolean(K_REPARAR, false).also { if (it) p(c).edit().remove(K_REPARAR).apply() }
    fun consumirRender(c: Context): Boolean = p(c).getBoolean(K_RENDER, false).also { if (it) p(c).edit().remove(K_RENDER).apply() }

    fun pedirModoSeguro(c: Context) { p(c).edit().putBoolean(K_SEGURO, true).apply() }
    fun consumirModoSeguro(c: Context): Boolean = p(c).getBoolean(K_SEGURO, false).also { if (it) p(c).edit().remove(K_SEGURO).apply() }

    /** A line for the home page about what was corrected («» when nothing), shown once. */
    fun nota(c: Context): String = p(c).getString(K_NOTA, null).orEmpty().also { if (it.isNotEmpty()) p(c).edit().remove(K_NOTA).apply() }
    fun ponerNota(c: Context, texto: String) { p(c).edit().putString(K_NOTA, texto).apply() }

    private const val K_TIER = "auto_tier_v1"

    // Opt existing installations into adaptation once, keeping the effective base and the
    // user's graphics, renderer and heap. Later explicit choices always win.
    @Synchronized
    private fun migrate(c: Context) {
        val pr = p(c)
        if (pr.contains("auto_v2_previous")) return
        val installed = ScPack.installedVersion(c) != null
        val selected = pr.getBoolean(K_ELEGIDO, false)
        val requested = ScPack.profile(c)
        val effective = if (installed) ScPack.installedProfile(c) else null
        val edit = pr.edit().putString("auto_v2_previous", requested)
            .putString("auto_v2_installed", effective).putBoolean("auto_v2_manual", selected)
            .putBoolean(K_ELEGIDO, false).remove(K_SIN_MEMORIA)
        // Legacy automatic fallbacks were queued before the next download. A pending
        // manual choice is intentional and must survive the migration instead.
        if (effective != null && !selected && requested != effective) ScPack.setProfile(c, effective)
        if (installed || selected) edit.putBoolean(K_TIER, true).putBoolean(K_GAMA_HECHA, true)
        edit.apply()
    }

    fun automatico(c: Context): Boolean {
        migrate(c)
        return !p(c).getBoolean(K_ELEGIDO, false)
    }

    @Synchronized
    fun elegirPerfil(c: Context, valor: String) {
        if (valor !in setOf("auto", ScPack.PROFILE_LITE, ScPack.PROFILE_LIGHT, ScPack.PROFILE_PRO)) return
        migrate(c)
        val auto = valor == "auto"
        p(c).edit().putBoolean(K_ELEGIDO, !auto).remove(K_SIN_MEMORIA).remove(K_TIER).apply()
        if (auto) perfilInicial(c, true) else {
            ScPack.setProfile(c, valor)
            p(c).edit().remove(K_LENTO).remove(K_BUENO).putInt(K_BUENAS, 0).apply()
        }
    }

    // Classify once. Keep automatic fallbacks across launches and respect earlier manual choices.
    @Synchronized
    fun perfilInicial(c: Context, reset: Boolean = false) {
        val prefs = p(c)
        if (!automatico(c) || prefs.getBoolean(K_TIER, false)) return
        // A lower tier can remove voice, maps or skins. Adjust workload in place after
        // installation; only a deliberate manual choice may change the feature set.
        if (ScPack.installedVersion(c) != null) {
            ScPack.setProfile(c, ScPack.installedProfile(c))
            prefs.edit().putBoolean(K_TIER, true).apply()
            return
        }
        val keepLow = !reset && (ScPack.profile(c) == ScPack.PROFILE_LITE ||
            prefs.getBoolean(K_SIN_MEMORIA, false) || nivel(c) >= NIVEL_MAX)
        val perfil = when {
            keepLow || !ScMemoria.cabeMovil(c) -> ScPack.PROFILE_LITE
            else -> when (gama(c)) {
                "baja" -> ScPack.PROFILE_LITE
                "alta" -> ScPack.PROFILE_PRO
                else -> ScPack.PROFILE_LIGHT
            }
        }
        ScPack.setProfile(c, perfil)
        prefs.edit().putBoolean(K_TIER, true).remove(K_SIN_MEMORIA).apply()
    }

    fun memoryPressure(c: Context) {
        if (automatico(c)) p(c).edit().putString(K_LENTO, "memory").remove(K_BUENO).apply()
    }

    /** Right after the first install: a view distance this phone can carry (the pack ships 3). */
    fun ajustesIniciales(c: Context, opciones: File) {
        if (p(c).getBoolean(K_INICIAL, false)) return
        val cambios = mutableMapOf<String, String>()
        val distancia = when (gama(c)) {
            "baja" -> { cambios["particles"] = "2"; 3 }
            "media" -> 4
            else -> distanciaPorMemoria(c)
        }
        cambios["renderDistance"] = distancia.toString()
        ajustar(opciones, cambios)
        p(c).edit().putBoolean(K_INICIAL, true).apply()
    }

    // ---- before each game: performance ladder and safe mode ----

    /**
     * Downgrade workload after sustained stutter or heat, recover after three smooth
     * sessions. Keep the full display resolution, installed features and personal overrides.
     */
    fun antesDeJugar(c: Context, opciones: File) {
        if (consumirModoSeguro(c)) {
            ajustar(opciones, mapOf("renderDistance" to "2", "simulationDistance" to "5",
                "graphicsMode" to "0", "particles" to "2", "entityShadows" to "false"))
            ponerNota(c, "Modo seguro: gráficos básicos y distancia mínima. Puedes subirlos en las opciones del juego.")
            return
        }
        val pr = p(c)
        if (!automatico(c)) {
            ScAdaptiveOptions.apply(c, opciones, 0)
            pr.edit().remove(K_LENTO).remove(K_BUENO).putInt(K_NIVEL, 0).apply()
            return
        }
        ScAdaptiveOptions.observe(c, opciones)
        if (!pr.getBoolean(K_GAMA_HECHA, false)) {
            val inicial = when (gama(c)) { "baja" -> 3; "media" -> 1; else -> 0 }
            pr.edit().putBoolean(K_GAMA_HECHA, true).apply()
            if (inicial > nivel(c) && aplicarNivel(c, opciones, inicial)) {
                ponerNota(c, "Hemos ajustado los gráficos a tu móvil para que el juego vaya fluido. Puedes cambiarlos en las opciones del juego.")
                return
            }
        }
        val lento = pr.getString(K_LENTO, null)
        val bueno = pr.getBoolean(K_BUENO, false)
        pr.edit().remove(K_LENTO).remove(K_BUENO).apply()
        if (lento != null) {
            pr.edit().putInt(K_BUENAS, 0).apply()
            val n = nivel(c)
            if (n >= NIVEL_MAX) return
            if (!aplicarNivel(c, opciones, n + 1, 1)) return
            val reason = when (lento) {
                "calor" -> "El móvil se calentó"
                "memory" -> "Faltó memoria"
                else -> "El juego iba a tirones"
            }
            ponerNota(c, "$reason. Ajustamos el rendimiento sin cambiar tus mods.")
        } else if (bueno) {
            val buenas = pr.getInt(K_BUENAS, 0) + 1
            if (buenas < 3 || nivel(c) == 0) { pr.edit().putInt(K_BUENAS, buenas).apply(); return }
            pr.edit().putInt(K_BUENAS, 0).apply()
            subirNivel(c, opciones)
        }
    }

    private const val NIVEL_MAX = 4
    private fun nivel(c: Context) = p(c).getInt(K_NIVEL, 0).coerceIn(0, NIVEL_MAX)
    fun nivelActual(c: Context) = nivel(c)

    private fun aplicarNivel(c: Context, opciones: File, n: Int, direction: Int = 0): Boolean {
        val applied = ScAdaptiveOptions.apply(c, opciones, n, direction) ?: return false
        p(c).edit().putInt(K_NIVEL, applied).apply()
        return true
    }

    private fun subirNivel(c: Context, opciones: File) {
        if (!aplicarNivel(c, opciones, (nivel(c) - 1).coerceAtLeast(0), -1)) {
            p(c).edit().putInt(K_NIVEL, 0).apply()
            return
        }
        ponerNota(c, "El juego va fluido. Recuperamos tus ajustes poco a poco.")
    }

    private fun distanciaPorMemoria(c: Context): Int {
        val total = MemoryUtils.getTotalDeviceMemory(c)
        return when { total >= 11 * 1024 -> 6; total >= 7 * 1024 -> 5; total >= 5 * 1024 -> 4; else -> 3 }
    }

    // ---- the phone's class (Felix 28-10, «ajustes según el móvil») ----

    /**
     * «baja», «media» or «alta» from the memory, the CPU cores and the GPU (read once through an offscreen EGL context
     * and kept in the preferences). Weak GPUs: Mali-4xx/T/G31-G57, PowerVR, Adreno up to 61x.
     */
    @JvmOverloads
    fun gama(c: Context, probeGpu: Boolean = true): String {
        val total = MemoryUtils.getTotalDeviceMemory(c)
        val nucleos = Runtime.getRuntime().availableProcessors()
        val g = if (probeGpu) gpu(c) else p(c).getString(K_GPU, null).orEmpty()
        val gpuFloja = Regex("""SwiftShader|llvmpipe|Mali-(4\d\d|T\d+|G3\d|G5[0-7])(?!\d)|PowerVR|Adreno\s*(?:\(TM\)\s*)?([1-5]\d\d|6[01]\d)\b""", RegexOption.IGNORE_CASE).containsMatchIn(g)
        val gpuAlta = Regex("""(?:Mali|Immortalis)-G(?:7[78]|[79]\d\d)\b|Adreno\s*(?:\(TM\)\s*)?(?:6[56]\d|7[3-9]\d|8\d\d)\b|Xclipse 9\d\d""", RegexOption.IGNORE_CASE).containsMatchIn(g)
        return when {
            total < 4608 || nucleos <= 4 || gpuFloja -> "baja"
            total >= 7168 && gpuAlta -> "alta"
            else -> "media"
        }
    }

    // An animated backdrop would compete for CPU time with setup on software renderers.
    // Use only the cached device classification, never create an EGL context for a repaint.
    private val softwareGpu = Regex("SwiftShader|llvmpipe|softpipe|software rasterizer", RegexOption.IGNORE_CASE)

    fun softwareGraphics(c: Context): Boolean =
        softwareGpu.containsMatchIn(p(c).getString(K_GPU, null).orEmpty())

    @Synchronized
    fun gpu(c: Context): String {
        p(c).getString(K_GPU, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val nombre = runCatching { ScGpu.read() }.getOrNull().orEmpty()
        if (nombre.isNotBlank()) p(c).edit().putString(K_GPU, nombre).apply()
        return nombre
    }

    private fun limpio(s: String) = s.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(60).ifEmpty { "x" }

    /**
     * While playing: every 5 s the FPS (FCL's counter) and, from Android 10, the phone's thermal state. After two
     * minutes of warm-up, a game that averages under 20 FPS for two minutes, or a phone that reaches «severe» heat,
     * leaves a note for the next JUGAR and sends the anonymous SC-46 (FPS, level, phone and GPU). A game that has run
     * 10 minutes at over 45 FPS on average marks itself smooth. Written as it happens, so a crash does not lose it.
     */
    @JvmStatic
    fun vigilarRendimiento(activity: Activity) {
        if (!automatico(activity)) return
        val c = activity.applicationContext
        Thread({
            runCatching {
                // measuring starts 2 min after the game's first frame, not after the menu opens: loading takes 2-13 min
                // on phones (SC-47) and used to count as heat with 0 FPS
                while (!activity.isFinishing && ScArranque.primerFotograma == 0L) Thread.sleep(5_000)
                if (activity.isFinishing) return@Thread
                Thread.sleep(120_000)
                val muestras = ArrayDeque<Int>()
                val goodFps = if (batterySaver(c)) 28 else 45
                // real FPS = frames drawn / seconds elapsed, from a counter nobody resets: getFps() returned the frames
                // since ANY last read (5 s worth here = 5x the real FPS, and less with the FPS overlay reading it too)
                var fotogramas = FCLBridge.getFramesTotal()
                var instante = android.os.SystemClock.elapsedRealtime()
                var suma = 0L; var cuenta = 0
                val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
                val lento = { causa: String, fps: Int ->
                    p(c).edit().putString(K_LENTO, causa).remove(K_BUENO).apply()
                    ScAvisos.enviar(c, "SC-46", mapOf("x" to causa, "f" to "$fps", "n" to "${nivel(c)}",
                        "m" to limpio(Build.MODEL), "g" to limpio(p(c).getString(K_GPU, null) ?: "")))
                }
                while (!activity.isFinishing) {
                    Thread.sleep(5_000)
                    if (Build.VERSION.SDK_INT >= 29 && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                        lento("calor", if (cuenta > 0) (suma / cuenta).toInt() else 0); return@Thread
                    }
                    val ahoraF = FCLBridge.getFramesTotal()
                    val ahoraT = android.os.SystemClock.elapsedRealtime()
                    val ms = ahoraT - instante
                    val fps = if (ms > 0) ((ahoraF - fotogramas) * 1000 / ms).toInt() else 0
                    fotogramas = ahoraF; instante = ahoraT
                    if (fps <= 0 || ms > 10_000) {
                        // A paused/suspended session must not join two short stutters into a sustained one.
                        muestras.clear()
                        continue
                    }
                    suma += fps; cuenta++
                    muestras.addLast(fps); if (muestras.size > 24) muestras.removeFirst()
                    if (muestras.size == 24 && muestras.average() < 20) { lento("fps", muestras.average().toInt()); return@Thread }
                    if (cuenta >= 120 && suma / cuenta >= goodFps && !p(c).getBoolean(K_BUENO, false)) p(c).edit().putBoolean(K_BUENO, true).apply()
                }
            }
        }, "SC rendimiento").apply { isDaemon = true }.start()
    }

    // ---- options.txt ----

    fun leer(f: File, clave: String): String? =
        runCatching { f.readLines(StandardCharsets.UTF_8).firstOrNull { it.startsWith("$clave:") }?.substringAfter(':') }.getOrNull()

    fun ajustar(f: File, values: Map<String, String>) {
        if (!f.isFile || values.isEmpty()) return
        val lines = f.readLines(StandardCharsets.UTF_8).toMutableList()
        var changed = false
        for ((key, value) in values) {
            val i = lines.indexOfFirst { it.startsWith("$key:") }
            val next = "$key:$value"
            if (i >= 0 && lines[i] == next) continue
            if (i >= 0) lines[i] = next else lines.add(next)
            changed = true
        }
        if (changed) replaceOptions(f) { it.writeText(lines.joinToString("\n", postfix = "\n"), StandardCharsets.UTF_8) }
    }
}
