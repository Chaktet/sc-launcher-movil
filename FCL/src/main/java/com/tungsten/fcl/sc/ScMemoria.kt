package com.tungsten.fcl.sc

import android.app.ActivityManager
import android.content.Context
import com.tungsten.fcl.setting.Profiles
import com.tungsten.fcl.setting.VersionSetting
import com.tungsten.fclcore.util.platform.MemoryUtils
import org.json.JSONObject
import java.io.File

/** Size the optional heap above the pack minimum from current device headroom. */
object ScMemoria {
    private const val PREFS = "sc"
    private const val KEY_LOG_VISTO = "pack_oom_log_visto"

    private class Necesidad(val minimo: Int, val ideal: Int)

    // SuperLite loads about a quarter of the Pokémon models and animations of Móvil (no skins)
    private fun necesidad(perfil: String) = when (perfil) {
        ScPack.PROFILE_PRO -> Necesidad(3072, 4096)
        ScPack.PROFILE_LITE -> Necesidad(1024, 2048)
        else -> Necesidad(2048, 3072)
    }

    private fun tope(total: Int) = ScHeapBudget.capacity(total)

    /** Whether this phone can give the game the minimum heap the Móvil pack needs (3.5 GB of RAM or more). */
    fun cabeMovil(c: Context) = tope(MemoryUtils.getTotalDeviceMemory(c)) >= necesidad(ScPack.PROFILE_LIGHT).minimo

    /** Heap in MB for the automatic mode. */
    private fun automatica(c: Context, perfil: String, estado: JSONObject? = null): Int {
        val total = MemoryUtils.getTotalDeviceMemory(c)
        val n = necesidad(perfil)
        val manager = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val available = (info.availMem / 1048576L).toInt()
        val threshold = (info.threshold / 1048576L).toInt()
        val tier = ScAuto.gama(c, probeGpu = false)
        if (info.lowMemory || ScHeapBudget.headroom(available, threshold, tier) < n.minimo) {
            estado?.put("aviso", "Queda poca memoria disponible. Cierra otras aplicaciones antes de jugar.")
        }
        return ScHeapBudget.choose(total, available, threshold, info.lowMemory || manager.isLowRamDevice,
            tier, n.minimo, n.ideal)
    }

    /** Hook in FCLGameRepository.getLaunchOptions: the -Xmx in MB for [version], or -1 to keep FCL's own value. */
    @JvmStatic
    fun heapMb(c: Context, version: String, vs: VersionSetting): Int {
        if (version != ScPack.INSTANCE || !vs.isAutoMemory) return -1
        return automatica(c, ScPack.installedProfile(c))
    }

    /** For the page (estado().ram): what the game will get and whether it is enough for the chosen profile. */
    fun estado(c: Context, vs: VersionSetting): JSONObject {
        val perfil = ScPack.profile(c)
        val n = necesidad(perfil)
        val total = MemoryUtils.getTotalDeviceMemory(c)
        val o = JSONObject()
        val usada = if (vs.isAutoMemory) automatica(c, perfil, o) else vs.maxMemory
        o.put("usada", usada).put("necesaria", n.minimo)
        if (usada < n.minimo) {
            o.put("aviso", when {
                !vs.isAutoMemory && tope(total) >= n.minimo ->
                    "Has puesto $usada MB de memoria y el modpack necesita al menos ${n.minimo} MB para cargar el pack " +
                        "de texturas. Activa «Automática» en Ajustes."
                perfil == ScPack.PROFILE_PRO ->
                    "Puede que falte memoria para cargar las texturas. Equilibrar el consumo y el detalle " +
                        "reduce el uso de memoria y conserva los aspectos especiales."
                perfil == ScPack.PROFILE_LIGHT ->
                    "Puede que falte memoria para cargar las texturas. Al ahorrar memoria, los Pokémon " +
                        "con aspectos especiales se muestran con su aspecto normal."
                else ->
                    "Tu móvil tiene poca memoria para el modpack: puede que el juego entre sin las texturas del servidor. " +
                        "Cierra las demás apps antes de jugar."
            })
        }
        return o
    }

    /**
     * At start: did the last game drop our pack because it ran out of memory? Minecraft logs «Caught error loading
     * resourcepacks» followed by the OutOfMemoryError and goes on without the packs. Reported once per game log.
     */
    fun packFallido(c: Context): String {
        val log = runCatching {
            File(Profiles.getSelectedProfile().repository.getRunDirectory(ScPack.INSTANCE), "logs/latest.log")
        }.getOrNull()?.takeIf { it.isFile } ?: return ""
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val marca = "${log.lastModified()}:${log.length()}"
        if (p.getString(KEY_LOG_VISTO, null) == marca) return ""
        p.edit().putString(KEY_LOG_VISTO, marca).apply()
        var tras = -1
        var oom = false
        log.bufferedReader().useLines { lines ->
            for ((i, l) in lines.withIndex()) {
                if (l.contains("Caught error loading resourcepacks")) tras = i
                else if (tras >= 0 && i - tras <= 3 && l.contains("OutOfMemoryError")) { oom = true; break }
            }
        }
        if (!oom) return ""
        ScAuto.memoryPressure(c)
        val vs = runCatching { Profiles.getSelectedProfile().repository.getVersionSetting(ScPack.INSTANCE) }.getOrNull()
        val texto = when {
            vs != null && !vs.isAutoMemory ->
                "La última vez el juego se quedó sin memoria y entraste sin las texturas del servidor. " +
                    "Activa «Memoria automática» en Ajustes o sube la memoria."
            ScPack.installedProfile(c) != ScPack.PROFILE_LITE -> {
                val action = if (ScAuto.automatico(c)) {
                    "En Ajustes, desactiva «Ajuste automático» y elige «Ahorrar memoria»."
                } else {
                    "En Ajustes, cambia la prioridad a «Ahorrar memoria»."
                }
                "Faltó memoria para cargar las texturas. Cierra otras aplicaciones antes de jugar. $action"
            }
            else ->
                "La última vez el juego se quedó sin memoria y entraste sin las texturas del servidor. " +
                    "Cierra las demás apps antes de jugar."
        }
        return JSONObject().put("texto", texto).toString()
    }
}
