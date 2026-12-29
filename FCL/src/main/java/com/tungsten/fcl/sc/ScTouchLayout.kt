package com.tungsten.fcl.sc

import kotlin.math.roundToInt

/** Work in thousandths of screen height. FCL positions are fractions of the remaining space. */
internal object ScTouchLayout {
    private const val GAP = 12
    internal class Key(val label: String, var width: Int, var x: Int, var y: Int)

    fun fit(screenWidth: Int, screenHeight: Int, keys: List<Key>, extras: List<Key>, stickRight: Int) {
        val span = (screenWidth * 1000f / screenHeight).roundToInt()
        val byName = keys.associateBy { it.label }
        fun key(label: String) = byName.getValue(label)
        fun Key.left() = (span - width) * x / 1000f
        fun Key.place(left: Float) {
            x = (left * 1000f / (span - width)).roundToInt().coerceIn(0, 1000)
        }
        fun Key.before(next: Key) {
            val limit = next.left() - GAP - width
            if (left() > limit) place(limit)
        }
        fun Key.after(edge: Float) {
            if (left() < edge + GAP) place(edge + GAP)
        }

        // Chat is in-game only. Enter and Backspace use the same keyboard anchor in menus.
        val columns = if (span < 1280 && extras.size > 2) (extras.size + 1) / 2 else extras.size
        val header = listOf(key("Menú"), key("Chat"), key("Teclado"))
        val space = span - 50 - (2 + columns) * GAP
        val scale = minOf(1f, space.toFloat() / (header.sumOf { it.width } + columns * key("Chat").width))
        for (item in header + extras) item.width = (item.width * scale).toInt()
        key("Chat").before(key("Menú"))
        val keyboard = key("Teclado")
        keyboard.before(key("Chat"))
        key("Enter").before(keyboard)
        key("Borrar").before(key("Enter"))
        if (columns > 0) {
            val size = extras.first().width
            val gap = minOf(40f, (keyboard.left() - columns * size) / (columns + 1))
            extras.forEachIndexed { index, button ->
                button.place(gap + index % columns * (size + gap))
                if (index >= columns) button.y = 184
            }
        }

        // Keep the movement pad and outer actions anchored. Give the inner actions room
        // even on a foldable in landscape, without making the jump or attack targets shorter.
        val actions = listOf("Inventario", "Soltar", "Atacar", "Usar", "Agachar", "Saltar")
        val room = span - stickRight - (3 * GAP) - 60
        val factor = minOf(1f, room.toFloat() /
                (key("Inventario").width + key("Atacar").width + key("Saltar").width))
        for (name in actions) key(name).apply { width = (width * factor).toInt() }
        for (name in listOf("Inventario", "Soltar", "◀")) key(name).after(stickRight.toFloat())
        val arrows = key("Poké ▲")
        for (name in listOf("Pokémon", "Lanzar")) key(name).after(arrows.left() + arrows.width)
        key("Atacar").before(key("Usar"))
        key("Agachar").apply {
            before(key("Saltar"))
            val arrow = key("▶")
            if (left() < arrow.left() + arrow.width + GAP) y = 869
        }
    }
}
