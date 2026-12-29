package com.tungsten.fcl.sc

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScInstallFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root
    private val state get() = File(root, "private-names")
    private fun transaction() = ScInstallFiles(root, state)

    private fun write(name: String, text: String = name) = File(root, name).also {
        it.parentFile!!.mkdirs()
        it.writeText(text)
    }

    private fun pack(name: String, remote: String, bundled: String): File {
        val archive = File(root, "$name.mrpack")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("modrinth.index.json"))
            zip.write("""{"files":[{"path":"mods/$remote.jar"},{"path":"resourcepacks/$name.zip"}]}""".toByteArray())
            zip.putNextEntry(ZipEntry("client-overrides/mods/$bundled.jar"))
            zip.write(bundled.toByteArray())
            zip.putNextEntry(ZipEntry("overrides/config/personal.json"))
            zip.write(byteArrayOf(0))
        }
        return archive
    }

    @Test
    fun cancellationBeforeParentCleanupDoesNotLosePreviousOrIntermediateNames() {
        val cfg = write("modpack.cfg", """{"manifest":{"files":[{"path":"mods/voicechat.jar"}]},
            "overrides":[{"path":"mods/emotes.jar"},{"path":"resourcepacks/old.zip"},{"path":"options.txt"}]}""")
        val previous = requireNotNull(ScInstallFiles.installed(cfg))
        check(previous == setOf("mods/voicechat.jar", "mods/emotes.jar", "resourcepacks/old.zip"))
        previous.forEach { write(it) }
        val personal = listOf("options.txt", "config/personal.json", "mods/user.jar", "resourcepacks/user.zip")
        personal.forEach { write(it) }
        val lite = pack("lite", "base", "core")
        val pro = pack("pro", "extra", "emotes")
        transaction().begin(previous, lite, false, false)
        // FCL wrote the NEW cfg but skipped the parent that removes retired files.
        cfg.writeText("""{"manifest":{"files":[{"path":"mods/base.jar"}]},"overrides":[]}""")
        write("mods/core.jar")
        transaction().begin(ScInstallFiles.installed(cfg), pro, true, false)
        write("mods/extra.jar")
        write("resourcepacks/pro.zip")
        // Android killed the process halfway through the second cfg write.
        cfg.writeText("{")
        check(ScInstallFiles.installed(cfg) == null)
        val retry = transaction()
        retry.begin(null, lite, true, false)
        write("mods/base.jar")
        write("resourcepacks/lite.zip")
        retry.reconcile()
        check(state.isFile)
        retry.reconcile()
        retry.finish()
        check(!state.exists())
        check(File(root, "mods").list()!!.toSet() == setOf("user.jar", "base.jar", "core.jar"))
        check(File(root, "resourcepacks").list()!!.toSet() == setOf("lite.zip", "user.zip"))
        for (name in personal) check(File(root, name).readText() == name)
        val saved = root.listFiles()!!.single { it.name.startsWith("sc-backup-retired-") }
        for (name in previous + setOf("mods/extra.jar", "resourcepacks/pro.zip"))
            check(File(saved, name).readText() == name)
    }

    @Test
    fun switchingBackProtectsUnclaimedFilesAndReusedNames() {
        val original = setOf("mods/core.jar", "mods/base.jar", "resourcepacks/lite.zip")
        for (name in original) write(name)
        val user = write("mods/extra.jar", "personal")
        val other = write("not-a-mod.jar")
        transaction().begin(original + "mods/../not-a-mod.jar", pack("pro", "extra", "big"), false, false)
        write("mods/big.jar")
        val retry = transaction()
        retry.begin(null, pack("lite", "base", "core"), true, false)
        retry.reconcile()
        check(user.readText() == "personal" && other.isFile)
        check(!File(root, "mods/big.jar").exists())
        for (name in original) check(File(root, name).readText() == name)
    }
}
