package com.craxiom.networksurvey.ui.bandlock

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 33], application = Application::class)
class SystemRadioInfoTest {
    @Test fun firstAccessibleComponentIsOpenedOnceWithAnExplicitIntent() {
        val intents = mutableListOf<Intent>()
        assertTrue(SystemRadioInfo.open(RuntimeEnvironment.getApplication()) { intents += it })
        assertEquals(1, intents.size)
        assertEquals(SystemRadioInfo.candidates.first(), intents.single().component)
        assertEquals(Intent.ACTION_MAIN, intents.single().action)
        assertTrue(intents.single().flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun missingAndProtectedComponentsFallBackToNextCandidate() {
        val attempted = mutableListOf<ComponentName?>()
        val opened = SystemRadioInfo.open(RuntimeEnvironment.getApplication()) { intent ->
            attempted += intent.component
            when (attempted.size) {
                1 -> throw ActivityNotFoundException()
                2 -> throw SecurityException("not exported")
            }
        }
        assertTrue(opened)
        assertEquals(SystemRadioInfo.candidates, attempted)
    }

    @Test fun absentComponentsReturnFailureWithoutThrowing() {
        var attempts = 0
        assertFalse(SystemRadioInfo.open(RuntimeEnvironment.getApplication()) {
            attempts++
            throw ActivityNotFoundException()
        })
        assertEquals(SystemRadioInfo.candidates.size, attempts)
    }

    @Test fun protectedComponentsReturnFailureWithoutThrowing() {
        var attempts = 0
        assertFalse(SystemRadioInfo.open(RuntimeEnvironment.getApplication()) {
            attempts++
            throw SecurityException("not exported")
        })
        assertEquals(SystemRadioInfo.candidates.size, attempts)
    }
}
