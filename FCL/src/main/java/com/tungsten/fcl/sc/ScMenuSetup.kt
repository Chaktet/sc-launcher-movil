package com.tungsten.fcl.sc

import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.zip.ZipFile

/**
 * FancyMenu 3.9.14 imports FM2 custom GUIs on first launch, even when no FM2 directory
 * exists. Rewriting the supplied FM3 file makes the next signed sync download it again.
 * Only a brand new instance with the exact, already modern template can skip that import.
 */
internal class ScMenuSetup private constructor(private val folder: File) {
    companion object {
        private const val MOD = "mods/fancymenu_fabric_3.9.14_MC_1.21.1.jar"
        private const val GUI = "custom_gui_screens.txt"
        private const val MARKER = "legacy_checklist.txt"
        private const val PORTED = "##[legacy]\n\nB:custom_guis_ported = 'true';"
        private const val HEADER = "type = custom_gui_screens\n"

        fun capture(runDir: File): ScMenuSetup? = try {
            val folder = File(runDir.canonicalFile, "config/fancymenu")
            if (folder.canonicalFile == folder && Files.notExists(folder.toPath(), NOFOLLOW_LINKS))
                ScMenuSetup(folder) else null
        } catch (_: Exception) { null }
    }

    private fun InputStream.exact(size: Int): ByteArray? = DataInputStream(this).use {
        val data = ByteArray(size)
        it.readFully(data)
        if (it.read() < 0) data else null
    }

    // Called only after a successful installation, including verification of the mods.
    // Any uncertainty leaves FancyMenu in charge of its normal migration.
    fun finish(archive: File): Boolean {
        try {
            if (folder.toPath().toRealPath() != folder.toPath() || !folder.isDirectory) return false
            val root = folder.parentFile?.parentFile ?: return false
            if (!Files.isRegularFile(File(root, MOD).toPath(), NOFOLLOW_LINKS)) return false
            val gui = File(folder, GUI)
            val marker = File(folder, MARKER).toPath()
            val legacy = File(folder, "customguis").toPath()
            if (!Files.isRegularFile(gui.toPath(), NOFOLLOW_LINKS) ||
                !Files.notExists(marker, NOFOLLOW_LINKS) || !Files.notExists(legacy, NOFOLLOW_LINKS)) return false
            ZipFile(archive).use { zip ->
                val entry = zip.getEntry("overrides/config/fancymenu/$GUI") ?: return false
                if (entry.size !in 1L..(2L shl 20) || entry.size != gui.length()) return false
                val bytes = zip.getInputStream(entry).exact(entry.size.toInt()) ?: return false
                if (bytes.size < HEADER.length || String(bytes, 0, HEADER.length, Charsets.UTF_8) != HEADER)
                    return false
                if (!bytes.contentEquals(gui.inputStream().exact(bytes.size))) return false
            }
            if (folder.toPath().toRealPath() != folder.toPath() || !Files.notExists(legacy, NOFOLLOW_LINKS)) return false
            Files.write(marker, PORTED.toByteArray(), CREATE_NEW, WRITE)
            return true
        } catch (_: Exception) { return false }
    }
}
