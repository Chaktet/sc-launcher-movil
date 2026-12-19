package com.tungsten.fcl.sc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScLetrasTest {
    private val ids = listOf("a", "b", "c")

    @Test
    fun movesToTheNextRenderer() {
        assertEquals("b", ScLetras.siguiente("a", ids, setOf("a")))
    }

    @Test
    fun wrapsAroundAndSkipsTheOnesThatAlreadyFailed() {
        assertEquals("b", ScLetras.siguiente("c", ids, setOf("a", "c")))
    }

    @Test
    fun stopsWhenEveryRendererFailed() {
        assertNull(ScLetras.siguiente("b", ids, setOf("a", "b", "c")))
        assertNull(ScLetras.siguiente("a", listOf("a"), setOf("a")))
        assertNull(ScLetras.siguiente("a", emptyList(), setOf("a")))
    }

    @Test
    fun aRendererThatIsNoLongerListedStartsFromTheFirst() {
        assertEquals("a", ScLetras.siguiente("gone", ids, setOf("gone")))
    }
}
