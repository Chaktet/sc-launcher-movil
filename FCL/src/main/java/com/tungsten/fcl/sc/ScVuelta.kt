package com.tungsten.fcl.sc

import android.app.Activity
import android.content.Intent
import com.tungsten.fcl.activity.MainActivity
import com.tungsten.fclcore.util.Logging
import java.util.logging.Level

/**
 * SC: coming back to a game Android already closed (helper report 01-12: «si cambio de app, cuando vuelvo al launcher
 * se queda la pantalla en negro y no deja hacer nada»).
 *
 * While the player is in another app, Android may kill our process to free memory (the game uses a lot). The task
 * stays in recents, so coming back recreates JVMActivity in a fresh process: the game, its bridge and its controls are
 * gone and FCL's JVMActivity only returned from onCreate, leaving a black screen with no way out but closing the app.
 * Now it opens the launcher instead, with a note on the main screen, and JUGAR starts the game again.
 */
object ScVuelta {
    const val NOTA = "El juego se cerró|El móvil cerró el juego mientras estabas en otra app para liberar memoria. Pulsa JUGAR para volver a entrar."

    /** Called by JVMActivity.onCreate when there is no game behind it. Finishes [activity]. */
    @JvmStatic
    fun juegoPerdido(activity: Activity) {
        val m = "SC: JVMActivity recreated without a game (process killed in background), back to the launcher"
        Logging.LOG.log(Level.WARNING, m)
        android.util.Log.w("SC", m)
        ScAuto.ponerNota(activity, NOTA)
        activity.startActivity(
            Intent(activity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        activity.finish()
    }
}
