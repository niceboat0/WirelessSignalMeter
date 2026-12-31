package com.craxiom.networksurvey.ui.main

import android.app.Application
import androidx.preference.PreferenceManager
import org.robolectric.RuntimeEnvironment
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExitConfirmPrefTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        ExitConfirmPref.resetCacheForTest()
    }

    @After
    fun tearDown() = ExitConfirmPref.resetCacheForTest()

    @Test
    fun enabledByDefault() {
        assertTrue(ExitConfirmPref.isEnabled(context))
    }

    @Test
    fun turningOffIsStoredAndObservable() {
        val state = ExitConfirmPref.state(context)
        ExitConfirmPref.setEnabled(context, false)
        assertFalse(state.value)
        assertFalse(PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(ExitConfirmPref.KEY, true))
        ExitConfirmPref.resetCacheForTest()
        assertFalse(ExitConfirmPref.isEnabled(context))
    }

    @Test
    fun corruptValueFallsBackToDefault() {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(ExitConfirmPref.KEY, "yes").commit()
        assertEquals(ExitConfirmPref.DEFAULT, ExitConfirmPref.isEnabled(context))
    }

    @Test
    fun exitFlagIsConsumedOnce() {
        assertFalse(AppExitCoordinator.consumeExitedInProcess())
    }
}
