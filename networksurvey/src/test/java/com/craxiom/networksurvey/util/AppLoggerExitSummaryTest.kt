package com.craxiom.networksurvey.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLoggerExitSummaryTest {
    @Test
    fun crashDescriptionYieldsClassWithoutTheMessage() {
        val summary = AppLogger.exitSummary(
            "java.lang.IllegalStateException: secret user text",
            listOf(
                "java.lang.IllegalStateException: secret user text",
                "    at com.craxiom.networksurvey.ui.main.HomeScreenKt.home(HomeScreen.kt:120)",
                "\tat androidx.compose.runtime.Composer.changed(Composer.kt:88)",
                "",
            ),
        )
        assertEquals("java.lang.IllegalStateException", summary.errorClass)
        assertEquals(2, summary.frames.size)
        assertTrue(summary.frames[0].startsWith("at com.craxiom.networksurvey"))
        assertTrue(summary.frames.none { it.contains("secret user text") })
    }

    @Test
    fun nonExceptionDescriptionIsNotTreatedAsAClass() {
        val summary = AppLogger.exitSummary("Input dispatching timed out (12000ms)", emptyList())
        assertNull(summary.errorClass)
        assertTrue(summary.frames.isEmpty())
    }

    @Test
    fun framesAreCappedAndTrimmed() {
        val frames = (1..20).map { index -> "   at com.example.Class$index.method$index(File$index.kt:$index)" }
        val summary = AppLogger.exitSummary(null, frames)
        assertEquals(8, summary.frames.size)
        assertTrue(summary.frames[7].startsWith("at com.example.Class8"))
    }
}
