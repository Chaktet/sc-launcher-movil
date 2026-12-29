package com.tungsten.fcl.sc

import android.content.Context
import com.tungsten.fcl.control.data.ControlButtonData
import com.google.gson.JsonParser
import java.io.File
import org.json.JSONObject

/** Optional shortcuts use actual bindings. Never change a saved controller or show them in edit mode. */
object ScTouch {
    private val codes = mapOf(
        "q" to 16, "w" to 17, "e" to 18, "r" to 19, "t" to 20, "y" to 21, "u" to 22, "i" to 23,
        "o" to 24, "p" to 25, "a" to 30, "s" to 31, "d" to 32, "f" to 33, "g" to 34, "h" to 35,
        "j" to 36, "k" to 37, "l" to 38, "z" to 44, "x" to 45, "c" to 46, "v" to 47, "b" to 48,
        "n" to 49, "m" to 50, "caps.lock" to 58
    )

    internal fun write(c: Context, controls: String?) {
        val file = File(c.filesDir, "sc-touch.json")
        file.delete()
        if (controls != null) runCatching { file.writeText(controls) }
    }

    internal fun bindings(dir: File, installed: Set<String>): String? {
        if (installed.isEmpty()) return null
        return runCatching {
            val options = File(dir, "options.txt")
            val data = JSONObject()
            fun key(mod: String, label: String, option: String, default: String) {
                if (mod !in installed) return
                val binding = ScAuto.leer(options, option)?.removePrefix("key.keyboard.") ?: default
                val code = codes[binding] ?: return
                data.put(label, code)
            }
            key("voicechat", "Voz", "key_key.voice_chat", "v")
            key("voicechat", "Hablar", "key_key.push_to_talk", "caps.lock")
            key("emotecraft", "Emotes", "key_key.emotecraft.fastchoose", "b")
            key("xaerominimap", "Mini", "key_gui.xaero_minimap_settings", "y")
            key("xaeroworldmap", "Mapa", "key_gui.xaero_open_map", "n")
            data.toString()
        }.getOrNull()
    }

    private val standard by lazy {
        ScTouch::class.java.getResourceAsStream("/assets/controllers/00000000.json")
            ?.bufferedReader()?.use { JsonParser.parseReader(it).asJsonObject
                .getAsJsonArray("viewGroups")[0].asJsonObject.getAsJsonObject("viewData")
                .getAsJsonArray("buttonList").map { entry ->
                    // Match FCL's in-memory defaults as well as the fields in older bundled layouts.
                    val codec = ControlButtonData.Serializer()
                    codec.serialize(codec.deserialize(entry, null, null), null, null)
                } }
    }

    @JvmStatic fun buttons(c: Context, base: List<ControlButtonData>, width: Int, height: Int): List<ControlButtonData> {
        val template = base.singleOrNull { it.text == "Chat" } ?: return emptyList()
        return runCatching {
            val f = File(c.filesDir, "sc-touch.json")
            if (!f.isFile || f.length() > 1024) return emptyList()
            val original = standard ?: return emptyList()
            val serializer = ControlButtonData.Serializer()
            if (base.size != original.size || base.indices.any {
                    serializer.serialize(base[it], null, null) != original[it]
                }) return emptyList()
            val display = c.resources.displayMetrics
            val ratio = if (width > 0 && height > 0) width.toFloat() / height
                else display.widthPixels.toFloat() / display.heightPixels
            if (ratio < 1.28f) return emptyList()
            val data = JSONObject(f.readText())
            val labels = listOf("Voz", "Hablar", "Emotes", "Mini", "Mapa")
            val buttons = mutableListOf<ControlButtonData>()
            for (name in labels) {
                val code = data.optInt(name, -1)
                if (code !in codes.values) continue
                val button = template.clone()
                button.text = name
                button.event.pressEvent.outputKeycodesList().setAll(code)
                // Leave room for the always-visible keyboard at x=759, including 4:3 tablets.
                if (ratio < 1.6f) button.baseInfo.percentageWidth.size = 146
                button.baseInfo.setXPosition(8 + 140 * buttons.size)
                buttons.add(button)
            }
            if (c.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
                android.util.Log.i("SC-controls", "Loaded " + buttons.size + " extra shortcuts")
            buttons
        }.getOrDefault(emptyList())
    }
}
