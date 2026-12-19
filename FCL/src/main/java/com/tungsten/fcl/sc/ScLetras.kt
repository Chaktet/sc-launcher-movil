package com.tungsten.fcl.sc

import android.content.Context
import java.io.File

/**
 * SC: the game ran but drew no letters (a player's login screen on 19-12 had every frame and icon and not one
 * character; reinstalling changed nothing). The game does not close, so [ScCierre] never hears of it. Our mod
 * sc-avisos-cliente 1.10.0 draws a line of text after loading, reads the pixels back and, when nothing came out,
 * leaves the file [MARCA] in the game folder (and sends the anonymous notice SC-89). The next JUGAR reads it here and
 * moves to a renderer that has not failed that way yet; a game that closes well without the mark clears the list.
 */
object ScLetras {
    const val MARCA = ".sc-sin-letras"
    /** [consumir]'s answer when every renderer of the phone has already drawn no letters. */
    const val NINGUNO = "-"
    private const val PREFS = "sc"
    private const val K_PROBADOS = "letras_probados"

    /**
     * The renderer id the next game should use, [NINGUNO] when all of them were tried, or null when the last game
     * left no mark. The mark is deleted either way.
     */
    fun consumir(c: Context, runDir: File, actual: String, ids: List<String>): String? {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val marca = File(runDir, MARCA)
        if (!marca.isFile) {
            // letters were fine in a game that closed normally: an old list must not block a later, different fault
            if (ScAuto.cierresSeguidos(c) == 0 && p.contains(K_PROBADOS)) p.edit().remove(K_PROBADOS).apply()
            return null
        }
        marca.delete()
        val probados = p.getStringSet(K_PROBADOS, emptySet()).orEmpty() + actual
        p.edit().putStringSet(K_PROBADOS, probados).apply()
        return siguiente(actual, ids, probados) ?: NINGUNO
    }

    /** The first renderer after [actual], in the list's order and wrapping around, that is not in [probados]. */
    @JvmStatic
    fun siguiente(actual: String, ids: List<String>, probados: Set<String>): String? {
        if (ids.isEmpty()) return null
        val i = ids.indexOf(actual)
        for (k in 1..ids.size) {
            val id = ids[(i + k).mod(ids.size)]
            if (id != actual && id !in probados) return id
        }
        return null
    }
}
