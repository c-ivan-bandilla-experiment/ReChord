package com.music.bitchord.ui.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ControlSpreadStepTest {

    @Test
    fun convergesToEvenPixelsWithoutOscillation() {
        var current = 0
        val maxSpread = 200f
        val targetSlack = 48f
        repeat(20) {
            val next = computeNextControlSpreadPx(current, targetSlack, maxSpread)
            assertEquals(0, next % 2, "Spread must stay even pixels to avoid half-pixel spacer rounding")
            assertTrue(next in 0..200)
            current = next
        }
        assertEquals(46, current) // rests within ±2 px deadband of 48
    }

    @Test
    fun absorbsSubpixelJitterWithDeadband() {
        val settled = 40
        assertEquals(settled, computeNextControlSpreadPx(settled, 41f, 200f))
        assertEquals(settled, computeNextControlSpreadPx(settled, 42f, 200f))
        assertEquals(settled, computeNextControlSpreadPx(settled, 39f, 200f))
        assertEquals(settled, computeNextControlSpreadPx(settled, 38f, 200f))
    }

    @Test
    fun clampsNegativeAndExcessSlack() {
        assertEquals(0, computeNextControlSpreadPx(0, -10f, 100f))
        var current = 0
        repeat(30) {
            current = computeNextControlSpreadPx(current, 500f, 100f)
        }
        assertEquals(98, current) // rests within ±2 px deadband of 100
    }
}
