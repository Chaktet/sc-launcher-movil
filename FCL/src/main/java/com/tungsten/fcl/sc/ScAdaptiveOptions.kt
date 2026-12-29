package com.tungsten.fcl.sc

import android.content.Context
import java.io.File

/** Reversible, between-session changes only. Never reduce the whole phone UI's resolution.
 * options.txt belongs to the shared instance. A manual change relinquishes ownership of that key.
 */
internal object ScAdaptiveOptions {
    private val keys = listOf("entityShadows", "renderClouds", "biomeBlendRadius", "particles",
        "renderDistance", "graphicsMode", "simulationDistance", "mipmapLevels")

    private fun target(key: String, original: String, step: Int): String {
        if (step == 0) return original
        fun cap(limit: Int) = original.toIntOrNull()?.coerceAtMost(limit)?.toString() ?: original
        return when (key) {
            "entityShadows" -> "false"
            "renderClouds" -> "\"false\""
            "biomeBlendRadius" -> cap(1)
            "particles" -> maxOf(original.toIntOrNull() ?: return original, if (step >= 4) 2 else 1).toString()
            "graphicsMode" -> if (step >= 2) cap(0) else original
            "renderDistance" -> when (step) {
                4 -> cap(2)
                3 -> cap(3)
                2 -> cap(4)
                else -> original
            }
            "simulationDistance" -> if (step >= 2) cap(5) else original
            "mipmapLevels" -> if (step >= 3) cap(0) else original
            else -> original
        }
    }

    fun apply(c: Context, file: File, step: Int) {
        if (!file.isFile) return
        val prefs = c.getSharedPreferences("sc_adaptive_options", Context.MODE_PRIVATE)
        val edit = prefs.edit()
        val rows = file.readLines().toMutableList()
        var changed = false
        for (key in keys) {
            val index = rows.indexOfFirst { it.startsWith("$key:") }
            if (index < 0 || prefs.getBoolean("manual_$key", false)) continue
            val now = rows[index].substringAfter(':')
            val last = prefs.getString("last_$key", null)
            if (last != null && last != now) {
                edit.putBoolean("manual_$key", true).remove("last_$key").remove("original_$key")
                continue
            }
            val original = prefs.getString("original_$key", null) ?: now
            val next = target(key, original, step)
            if (now != next) {
                rows[index] = "$key:$next"
                changed = true
            }
            edit.putString("original_$key", original).putString("last_$key", next)
        }
        if (changed) {
            val tmp = File(file.parentFile, "options.txt.sc-adaptive")
            tmp.writeText(rows.joinToString("\n", postfix = "\n"))
            if (!tmp.renameTo(file)) {
                tmp.delete()
                throw ScError("No se pudo guardar", "No se pudieron ajustar los gráficos. Comprueba el espacio libre.")
            }
        }
        edit.apply()
    }
}
