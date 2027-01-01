package com.craxiom.networksurvey.ui.main

import com.craxiom.networksurvey.ui.main.SignalSwipePages.SIGNAL
import com.craxiom.networksurvey.ui.main.SignalSwipePages.SIGNALING
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalSwipePagesTest {
    @Test
    fun backOnSignalingReturnsToSignalPage() {
        assertEquals(SIGNAL, SignalSwipePages.backTarget(homeTabSettled = true, innerPage = SIGNALING))
    }

    @Test
    fun backOnSignalPageFallsThroughToHomeExitHandling() {
        assertNull(SignalSwipePages.backTarget(homeTabSettled = true, innerPage = SIGNAL))
    }

    @Test
    fun backIsNotTakenWhileAnotherHomeTabIsShown() {
        assertNull(SignalSwipePages.backTarget(homeTabSettled = false, innerPage = SIGNALING))
    }

    @Test
    fun onlyTheSettledPageIsActive() {
        assertTrue(SignalSwipePages.signalActive(true, SIGNAL))
        assertFalse(SignalSwipePages.signalActive(true, SIGNALING))
        assertFalse(SignalSwipePages.signalActive(false, SIGNAL))
        assertTrue(SignalSwipePages.signalingActive(true, SIGNALING))
        assertFalse(SignalSwipePages.signalingActive(true, SIGNAL))
        assertFalse(SignalSwipePages.signalingActive(false, SIGNALING))
    }

    @Test
    fun signalPageStaysDrawnWhileSwiping() {
        // Settled on signaling, dragging back towards signal.
        assertTrue(SignalSwipePages.signalVisible(true, SIGNALING, SIGNALING, SIGNAL))
        assertTrue(SignalSwipePages.signalVisible(true, SIGNALING, SIGNAL, SIGNALING))
        assertFalse(SignalSwipePages.signalVisible(true, SIGNALING, SIGNALING, SIGNALING))
        assertFalse(SignalSwipePages.signalVisible(false, SIGNAL, SIGNAL, SIGNAL))
    }

    @Test
    fun signalingIsComposedLazilyThenKept() {
        assertFalse(SignalSwipePages.signalingNeeded(false, SIGNAL, SIGNAL))
        assertTrue(SignalSwipePages.signalingNeeded(false, SIGNAL, SIGNALING))
        assertTrue(SignalSwipePages.signalingNeeded(true, SIGNAL, SIGNAL))
    }

    @Test
    fun reselectingSignalTabLeavesSignaling() {
        assertTrue(SignalSwipePages.resetOnTabReselect(homeTabCurrent = true, innerPage = SIGNALING))
        assertFalse(SignalSwipePages.resetOnTabReselect(homeTabCurrent = true, innerPage = SIGNAL))
        assertFalse(SignalSwipePages.resetOnTabReselect(homeTabCurrent = false, innerPage = SIGNALING))
    }
}
