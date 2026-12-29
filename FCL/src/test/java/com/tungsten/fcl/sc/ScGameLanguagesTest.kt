package com.tungsten.fcl.sc

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

class ScGameLanguagesTest {
    @get:Rule val folder = TemporaryFolder()
    private val assets = linkedMapOf(
        "minecraft/lang/en_gb.json" to "en", "minecraft/lang/es_ar.json" to "es",
        "minecraft/lang/pt_br.json" to "br", "minecraft/lang/pt_pt.json" to "pt",
        "minecraft/lang/fr_fr.json" to "fr", "minecraft/lang/zh_tw.json" to "tw",
        "minecraft/lang/he_il.json" to "he", "minecraft/lang/id_id.json" to "id",
        "minecraft/lang/special.json" to "other", "minecraft/sounds/a.ogg" to "sample",
        "minecraft/sounds/b.ogg" to "sample", "minecraft/textures/lang/zh_tw.json" to "texture"
    )
    private val basic = listOf("en", "es", "other", "sample", "texture")
    private val all = assets.values.distinct()
    private val options get() = File(folder.root, "options.txt")
    private fun select(vararg locales: Locale, full: Boolean = false) =
        ScGameLanguages.select(assets, options, locales.toList(), full) { it }.toList()

    @Test fun noOptionsOrEnglishKeepsCoreAssetsAndDeduplicatesAliases() {
        assertEquals(basic, select())
        options.writeText("lang:en_us\n")
        assertEquals(basic, select(Locale.US))
        assertEquals(all, select(full = true))
        assertEquals(basic, select())
    }

    @Test fun combinesPhoneAndSelectedLanguagesWithoutChangingOptions() {
        val text = "lang:fr_fr\r\nrenderDistance:7\r\nlang:PT_BR\r\n"
        options.writeText(text)
        assertEquals(all - setOf("he", "id"), select(Locale.FRENCH, Locale.TAIWAN))
        assertEquals(text, options.readText())
        assertEquals(all - setOf("fr", "tw"), select(Locale.forLanguageTag("iw"), Locale.forLanguageTag("in")))
    }

    @Test fun preservesUnknownOrUnreadableLocales() {
        options.mkdir()
        assertEquals(all, select())
        options.delete()
        for (tag in listOf("mod_variant", "", "../../x")) {
            options.writeText("lang:$tag\n")
            assertEquals(all, select())
        }
    }
}
