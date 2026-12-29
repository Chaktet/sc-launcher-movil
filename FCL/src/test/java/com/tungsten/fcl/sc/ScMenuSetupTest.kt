package com.tungsten.fcl.sc

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScMenuSetupTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root
    private val folder get() = File(root, "config/fancymenu")
    private val marker get() = File(folder, "legacy_checklist.txt")
    private val screen get() = File(folder, "custom_gui_screens.txt")
    private val shipped = "type = custom_gui_screens\n\ncustom_gui {\n  identifier = sc_home\n}\n"

    private fun archive(text: String = shipped, addJar: Boolean = true): File {
        folder.mkdirs()
        screen.writeText(text)
        if (addJar) {
            val jar = File(root, "mods/fancymenu_fabric_3.9.14_MC_1.21.1.jar")
            jar.parentFile!!.mkdirs()
            jar.writeText("verified")
        }
        return File(root, "pack.mrpack").also { file ->
            ZipOutputStream(file.outputStream()).use {
                it.putNextEntry(ZipEntry("overrides/config/fancymenu/custom_gui_screens.txt"))
                it.write(text.toByteArray())
            }
        }
    }

    @Test fun cleanModernTemplateIsInitializedOnce() {
        val setup = checkNotNull(ScMenuSetup.capture(root))
        val pack = archive()
        check(setup.finish(pack))
        check(marker.readText() == "##[legacy]\n\nB:custom_guis_ported = 'true';")
        check(screen.readText() == shipped)
        check(!setup.finish(pack))
        check(ScMenuSetup.capture(root) == null)
    }

    @Test fun existingInstallOrLegacyContentIsNeverClaimed() {
        val setup = checkNotNull(ScMenuSetup.capture(root))
        val pack = archive()
        check(ScMenuSetup.capture(root) == null)
        val old = File(folder, "customguis")
        check(old.mkdir())
        check(!setup.finish(pack) && !marker.exists())
        check(old.delete())
        marker.writeText("player")
        check(!setup.finish(pack) && marker.readText() == "player")
    }

    @Test fun changedBytesMissingModOrOlderFormatStayOnTheNormalMigrationPath() {
        val setup = checkNotNull(ScMenuSetup.capture(root))
        check(!setup.finish(archive(addJar = false)))
        check(!setup.finish(archive("legacy screen")))
        val pack = archive()
        screen.writeText(shipped.replace("home", "user"))
        check(!setup.finish(pack))
        check(screen.readText().contains("sc_user"))
        pack.writeText("incomplete")
        check(!setup.finish(pack))
        check(!marker.exists())
    }
}
