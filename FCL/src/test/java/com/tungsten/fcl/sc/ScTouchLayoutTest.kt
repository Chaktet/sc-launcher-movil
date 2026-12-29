package com.tungsten.fcl.sc

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import kotlin.math.roundToInt
import org.junit.Test

class ScTouchLayoutTest {
    private val original = File("src/main/assets/controllers/00000000.json").reader().use {
        JsonParser.parseReader(it).asJsonObject.getAsJsonArray("viewGroups")[0].asJsonObject.getAsJsonObject("viewData")
    }
    private val buttons = original.getAsJsonArray("buttonList").map { it.asJsonObject }
    private val stick = original.getAsJsonArray("directionList").single().asJsonObject

    private fun key(button: JsonObject, name: String) = with(button.getAsJsonObject("baseInfo")) {
        ScTouchLayout.Key(name, getAsJsonObject("percentageWidth")["size"].asInt,
            get("xPosition").asInt, get("yPosition").asInt)
    }

    private data class Rect(val name: String, val mode: String, val left: Int, val top: Int,
                            val right: Int, val bottom: Int)

    @Test
    fun menuAndGameHaveSeparateTouchTargets() {
        val template = buttons.single { it["text"].asString == "Chat" }
        for (height in listOf(360, 720, 768, 1080, 1440)) {
            for (ratio in listOf(1000, 1125, 1250, 1279, 1280, 1333, 1500, 1600, 1778, 1850, 2000, 2222, 2400)) {
                val width = (height * ratio / 1000f).roundToInt()
                for (count in 0..5) {
                    val keys = buttons.map { key(it, it["text"].asString) }
                    val extras = List(count) { key(template, "extra$it") }
                    val pad = key(stick, "joystick")
                    val edge = pad.width + ((width * 1000f / height - pad.width) * pad.x / 1000f).roundToInt()
                    ScTouchLayout.fit(width, height, keys, extras, edge)

                    // Match ControlButton.refreshBaseInfo and ControlDirection.getSize, including truncation.
                    val bounds = (keys + extras + pad).zip(buttons + List(count) { template } + stick).map { (k, b) ->
                        val info = b.getAsJsonObject("baseInfo")
                        val w = (height * (k.width / 1000f)).toInt()
                        val h = (height * (info.getAsJsonObject("percentageHeight")["size"].asInt / 1000f)).toInt()
                        val x = ((width - w) * (k.x / 1000f)).roundToInt()
                        val y = ((height - h) * (k.y / 1000f)).roundToInt()
                        check(w > 0 && h > 0 && x >= 0 && y >= 0 && x + w <= width && y + h <= height)
                        Rect(k.label, info["visibilityType"].asString, x, y, x + w, y + h)
                    }
                    for ((i, a) in bounds.withIndex()) for (b in bounds.drop(i + 1)) {
                        if (a.mode != b.mode && a.mode != "ALWAYS" && b.mode != "ALWAYS") continue
                        check(a.right < b.left || a.left > b.right || a.bottom < b.top || a.top > b.bottom) {
                            "$width x $height ($count shortcuts): $a overlaps $b"
                        }
                    }
                }
            }
        }
    }
}
