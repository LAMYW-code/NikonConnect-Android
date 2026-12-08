package com.nikonconnect.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LiveViewPacingTest {
    @Test
    fun sampleSizeKeepsNormalLiveViewAtFullResolution() {
        assertEquals(1, liveViewSampleSize(1_920, 1_080))
    }

    @Test
    fun sampleSizeUsesPowerOfTwoForLargeFrames() {
        assertEquals(2, liveViewSampleSize(3_840, 2_160))
        assertEquals(8, liveViewSampleSize(8_192, 5_464))
    }

    @Test
    fun sampleSizeRejectsInvalidDimensions() {
        assertThrows(IllegalStateException::class.java) {
            liveViewSampleSize(0, 1_080)
        }
    }

    @Test
    fun remainingDelayTargetsFifteenFramesPerSecondWithoutExtraLag() {
        assertEquals(67L, liveViewRemainingDelay(0))
        assertEquals(27L, liveViewRemainingDelay(40))
        assertEquals(0L, liveViewRemainingDelay(67))
        assertEquals(0L, liveViewRemainingDelay(120))
    }
}
