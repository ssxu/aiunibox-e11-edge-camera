package org.e11camera.edge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionSignalPolicyTest {
    @Test
    fun `motion supports strong short event and slower accumulated change`() {
        val strong = MotionSignalPolicy.evaluate(shortRatio = 0.23, lagRatio = 0.0, baseThreshold = 0.07)
        assertTrue(strong.regularActive)
        assertTrue(strong.strongActive)

        val accumulated = MotionSignalPolicy.evaluate(shortRatio = 0.02, lagRatio = 0.09, baseThreshold = 0.07)
        assertTrue(accumulated.regularActive)
        assertFalse(accumulated.strongActive)
    }

    @Test
    fun `quiet frame stays below both channels`() {
        val quiet = MotionSignalPolicy.evaluate(shortRatio = 0.001, lagRatio = 0.002, baseThreshold = 0.07)
        assertFalse(quiet.regularActive)
        assertFalse(quiet.strongActive)
    }
}
