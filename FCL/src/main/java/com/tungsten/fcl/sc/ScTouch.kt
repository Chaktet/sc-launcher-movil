package com.tungsten.fcl.sc

import android.content.Context
import com.tungsten.fcl.control.data.ControlButtonData
import com.tungsten.fcl.control.data.ControlDirectionData
import com.google.gson.JsonParser
import kotlin.math.roundToInt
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
            ?.bufferedReader()?.use { reader ->
                val view = JsonParser.parseReader(reader).asJsonObject.getAsJsonArray("viewGroups")[0]
                    .asJsonObject.getAsJsonObject("viewData")
                // Normalize the defaults FCL fills in when reading older controller versions.
                val buttons = ControlButtonData.Serializer()
                val directions = ControlDirectionData.Serializer()
                val original = view.getAsJsonArray("buttonList").map {
                    buttons.serialize(buttons.deserialize(it, null, null), null, null)
                }
                val stick = view.getAsJsonArray("directionList").single()
                original to directions.serialize(directions.deserialize(stick, null, null), null, null)
            }
    }

    private fun shortcuts(c: Context, template: ControlButtonData): List<ControlButtonData> {
        val file = File(c.filesDir, "sc-touch.json")
        if (!file.isFile || file.length() > 1024) return emptyList()
        val data = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return emptyList()
        return listOf("Voz", "Hablar", "Emotes", "Mini", "Mapa").mapNotNull { name ->
            val code = data.optInt(name, -1)
            if (code !in codes.values) return@mapNotNull null
            template.clone().also {
                it.text = name
                it.event.pressEvent.outputKeycodesList().setAll(code)
            }
        }
    }

    @JvmStatic fun layout(c: Context, base: List<ControlButtonData>, directions: List<ControlDirectionData>,
                          width: Int, height: Int): List<ControlButtonData> {
        if (width < height || height <= 0) return base
        val stick = directions.singleOrNull() ?: return base
        return runCatching {
            val (original, direction) = standard ?: return base
            val codec = ControlButtonData.Serializer()
            if (original.size != base.size || ControlDirectionData.Serializer().serialize(stick, null, null) != direction ||
                base.indices.any { codec.serialize(base[it], null, null) != original[it] }) return base

            val extra = shortcuts(c, base.single { it.text == "Chat" })
            fun geometry(button: ControlButtonData) = with(button.baseInfo) {
                ScTouchLayout.Key(button.text, percentageWidth.size, getXPosition(), getYPosition())
            }
            val keys = base.map(::geometry)
            val additions = extra.map(::geometry)
            val span = width * 1000f / height
            val stickRight = with(stick.baseInfo) {
                percentageWidth.size + ((span - percentageWidth.size) * getXPosition() / 1000f).roundToInt()
            }
            ScTouchLayout.fit(width, height, keys, additions, stickRight)
            // Preserve identifiers: FCL uses them to hide groups and return to the editor.
            val result = (base + extra).mapIndexed { i, button ->
                val key = if (i < base.size) keys[i] else additions[i - base.size]
                val info = button.baseInfo
                if (key.x == info.getXPosition() && key.y == info.getYPosition() &&
                    key.width == info.percentageWidth.size) button else {
                    val copy = if (i < base.size) codec.deserialize(original[i], null, null) else button
                    copy.baseInfo.setXPosition(key.x)
                    copy.baseInfo.setYPosition(key.y)
                    copy.baseInfo.percentageWidth.size = key.width
                    copy
                }
            }
            if (c.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
                android.util.Log.i("SC-controls", "Loaded " + extra.size + " extra shortcuts")
            result
        }.getOrDefault(base)
    }
}
