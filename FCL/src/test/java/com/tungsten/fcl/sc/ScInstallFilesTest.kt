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

    @Test
    fun validIntermediateConfigCannotClaimPersonalFilesAfterAnInterruptedSwitch() {
        // FCL's child can finish writing the next profile's valid cfg even if extraction is cancelled.
        for (stop in 0..3) {
            val run = temp.newFolder("resume-$stop")
            val journal = File(root, "resume-state-$stop")
            val cfg = File(run, "modpack.cfg")
            val original = setOf("mods/base.jar", "mods/core.jar", "resourcepacks/lite.zip")
            val privateNames = listOf("mods/extra.jar", "mods/big.jar", "resourcepacks/SC-Pack.zip")
            val pro = pack("SC-Pack", "extra", "big")
            val lite = pack("lite", "base", "core")
            fun item(name: String) = File(run, name).also { it.parentFile!!.mkdirs() }
            fun tx() = ScInstallFiles(run, journal)
            for (name in privateNames) item(name).writeText("personal-$name")
            val attempt = tx()
            attempt.begin(original, pro, false, false)
            attempt.protect()
            cfg.writeText("""{"manifest":{"files":[{"path":"mods/extra.jar"},{"path":"resourcepacks/SC-Pack.zip"}]},
                "overrides":[{"path":"mods/big.jar"}]}""")
            val staged = requireNotNull(ScInstallFiles.installed(cfg))
            check(staged == privateNames.toSet())
            // Abrupt death, partial override extraction, explicit cancellation, or an interrupted restore.
            if (stop > 0) item(privateNames[1]).writeText("pack")
            if (stop == 2) attempt.restore()
            if (stop == 3) {
                // Death after the first of several originals has made it back.
                val saved = run.listFiles()!!.single { it.name.startsWith("sc-backup-personal-") }
                check(File(saved, privateNames.first()).renameTo(item(privateNames.first())))
            }
            val retry = tx()
            retry.begin(staged, lite, true, false)
            retry.protect()
            // Both FCL cleanup passes see the intermediate cfg. The emulator runs the real tasks.
            for (removed in staged - original) item(removed).delete()
            retry.reconcile()
            retry.finish()
            for (name in privateNames) check(item(name).readText() == "personal-$name")
            check(!journal.exists())
        }
    }

    @Test
    fun aCompletedSwitchKeepsTheOriginalUntilTheNextProfileStopsUsingThatName() {
        val lite = setOf("mods/base.jar", "mods/core.jar", "resourcepacks/lite.zip")
        val pro = setOf("mods/extra.jar", "mods/big.jar", "resourcepacks/SC-Pack.zip")
        pro.forEach { write(it, "user-$it") }
        val files = transaction()
        files.begin(lite, pack("SC-Pack", "extra", "big"), false, false)
        files.protect()
        for (path in pro) {
            check(!File(root, path).exists())
            write(path, "required")
        }
        files.reconcile()
        files.finish()
        for (path in pro) check(File(root, path).readText() == "required")

        val update = transaction()
        update.begin(pro, pack("SC-Pack", "extra", "big"), false, false)
        update.protect()
        update.reconcile()
        update.finish()

        val back = transaction()
        back.begin(pro, pack("lite", "base", "core"), false, false)
        back.protect()
        pro.forEach { File(root, it).delete() }
        back.reconcile()
        back.finish()
        pro.forEach { check(File(root, it).readText() == "user-$it") }
        check(!File(root, "personal-" + state.name).exists())
    }

    @Test
    fun restoredNamesRemainSafeWhenTheConfigWriteWasInterrupted() {
        val name = "mods/big.jar"
        val source = write(name, "my jar")
        val pro = pack("SC-Pack", "extra", "big")
        val tx = transaction()
        tx.begin(emptySet(), pro, false, false)
        tx.protect()
        write(name, "partial")
        tx.restore()
        check(source.readText() == "my jar")
        val retry = transaction()
        retry.begin(null, pro, true, false)
        retry.protect()
        check(!source.exists())
        write(name, "second partial")
        retry.restore()
        check(source.readText() == "my jar")
    }

    @Test
    fun aChangedBackupIsNeverInstalledAsAnExecutableMod() {
        val source = write("mods/extra.jar", "private")
        val tx = transaction()
        tx.begin(emptySet(), pack("SC-Pack", "extra", "big"), false, false)
        tx.protect()
        val saved = root.listFiles()!!.single { it.name.startsWith("sc-backup-personal-") }
        File(saved, "mods/extra.jar").writeText("not original")
        check(runCatching { tx.restore() }.exceptionOrNull() is ScError)
        check(!source.exists())
    }

    @Test
    fun repairingWithoutCfgDoesNotReactivateOldModsOnTheNextSwitch() {
        val old = setOf("mods/voice.jar", "mods/emotes.jar", "resourcepacks/movil.zip")
        val next = setOf("mods/base.jar", "mods/core.jar", "resourcepacks/lite.zip")
        val archive = pack("movil", "voice", "emotes")
        for (name in old) write(name, "prior")
        val repair = transaction()
        repair.begin(null, archive, false, true)
        repair.protect()
        for (path in old) check(!File(root, path).exists())
        for (name in old) write(name, "new")
        repair.reconcile()
        repair.finish()
        val lite = transaction()
        lite.begin(old, pack("lite", "base", "core"), false, false)
        lite.protect()
        for (path in old) File(root, path).delete()
        for (path in next) write(path)
        lite.reconcile()
        lite.finish()
        val leftovers = old.filter { File(root, it).exists() }
        check(leftovers.isEmpty()) { "Unexpected retired files: $leftovers" }
        val backedUp = root.walkTopDown().filter { it.extension in setOf("jar", "zip") && it.readText() == "prior" }
        check(backedUp.count() == old.size)
    }

    @Test
    fun confirmedInventoryReusesModsAndKeepsPersonalCollisionsAfterCfgLoss() {
        val oldPack = pack("movil", "voice", "emotes")
        val old = setOf("mods/voice.jar", "mods/emotes.jar", "resourcepacks/movil.zip")
        val initial = transaction()
        initial.begin(null, oldPack, false, false)
        initial.protect()
        old.forEach { write(it, "managed") }
        initial.reconcile()
        val committed = initial.inventory
        check(committed == old)
        initial.finish()
        val unknown = write("mods/unknown.jar", "unknown")
        val mine = write("mods/core.jar", "my mod")
        val myPack = write("resourcepacks/lite.zip", "my pack")
        val update = transaction()
        check(update.inventoryKey == initial.inventoryKey)
        update.begin(committed, pack("lite", "voice", "core"), false, true)
        update.protect()
        check(!unknown.exists() && !mine.exists() && !myPack.exists())
        check(File(root, "mods/voice.jar").readText() == "managed")
        update.inventory.forEach { write(it, "updated") }
        update.reconcile()
        update.finish()
        check(!File(root, "mods/emotes.jar").exists())
        check(!File(root, "resourcepacks/movil.zip").exists())
        check(root.walk().single { it.name == "unknown.jar" }.readText() == "unknown")
        val retry = transaction()
        retry.begin(update.inventory, oldPack, false, false)
        retry.protect()
        old.forEach { write(it, "current") }
        retry.reconcile()
        retry.finish()
        check(mine.readText() == "my mod" && myPack.readText() == "my pack")
    }
}
