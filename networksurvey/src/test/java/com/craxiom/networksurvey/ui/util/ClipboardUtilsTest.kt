package com.craxiom.networksurvey.ui.util

import android.content.ClipDescription
import android.content.ClipboardManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClipboardUtilsTest {
    @Test
    fun sensitiveCopyMarksThePrimaryClip() {
        val app = RuntimeEnvironment.getApplication()
        copyTextToClipboard(app, "raw", "001122", "copied", sensitive = true)

        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val clip = requireNotNull(clipboard.primaryClip)
        assertEquals("001122", clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
    }
}
