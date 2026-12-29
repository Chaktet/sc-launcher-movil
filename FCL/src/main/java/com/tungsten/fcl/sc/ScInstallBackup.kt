package com.tungsten.fcl.sc

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** Persist user options before FCL starts. A killed install can retry with the same snapshot. */
internal class ScInstallBackup(c: Context, runDir: File) {
    private val options = File(runDir, "options.txt")
    private val identity = MessageDigest.getInstance("SHA-256").digest(runDir.canonicalPath.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val snapshot = File(c.filesDir, "sc-options-$identity")

    fun capture(installed: Boolean): File? {
        if (installed) snapshot.delete()
        if (snapshot.isFile) return snapshot
        if (!options.isFile) return null
        replace(options, snapshot)
        return snapshot
    }

    fun restore() {
        if (snapshot.isFile) replace(snapshot, options)
    }

    fun finish() {
        snapshot.delete()
    }

    private fun replace(source: File, target: File) {
        val tmp = File.createTempFile("sc-options-", ".tmp", target.parentFile)
        try {
            source.copyTo(tmp, overwrite = true)
            if (!tmp.renameTo(target)) throw ScError("No se pudo guardar", "Comprueba el espacio para guardar los ajustes.")
        } finally {
            tmp.delete()
        }
    }
}
