package com.tungsten.fcl.sc

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Write beside the target and replace only a complete file. Never delete the old options first. */
internal fun replaceOptions(target: File, write: (File) -> Unit) {
    try {
        val tmp = File.createTempFile("sc-options-", ".tmp", target.parentFile)
        try {
            write(tmp)
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                if (!tmp.renameTo(target)) throw unsupported
            }
        } finally {
            tmp.delete()
        }
    } catch (_: java.io.IOException) {
        throw ScError("No se pudo guardar", "Comprueba el espacio para guardar los ajustes.")
    }
}

/** Persist user options before FCL starts. A killed install can retry with the same snapshot. */
internal class ScInstallBackup(c: Context, runDir: File) {
    private val options = File(runDir, "options.txt")
    private val identity = MessageDigest.getInstance("SHA-256").digest(runDir.canonicalPath.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val snapshot = File(c.filesDir, "sc-options-$identity")
    val files = ScInstallFiles(runDir, File(c.filesDir, "sc-managed-$identity"))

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
        files.finish()
        snapshot.delete()
    }

    private fun replace(source: File, target: File) {
        replaceOptions(target) { tmp -> source.inputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } } }
    }
}
