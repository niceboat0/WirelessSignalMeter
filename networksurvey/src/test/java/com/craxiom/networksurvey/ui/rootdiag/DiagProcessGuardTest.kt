package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagProcessGuardTest {
    private val script = DiagProcessGuard.shellPrelude()

    @Test
    fun onlyTargetsOwnCollectorDirectory() {
        assertTrue(script.contains("/data/local/tmp/wireless-root-diag.*"))
        assertTrue(script.contains("collector_owned_by_app"))
        assertTrue(script.contains("kill -TERM"))
        assertFalse(script.contains("pkill"))
        assertFalse(script.contains("diag_mdlog"))
        assertFalse(script.contains("killall"))
    }

    @Test
    fun reportsOtherDiagServiceOwnersWithoutKillingThem() {
        assertTrue(script.contains("diag_services="))
        assertTrue(script.contains("diag_service_count"))
        assertTrue(script.contains("*diag*|*Diag*"))
    }

    @Test
    fun filtersProcessesBeforeInspectingFileDescriptors() {
        val nameFilter = script.indexOf("case \"${'$'}name\" in")
        val fdLoop = script.indexOf("for fd in")
        assertTrue(nameFilter >= 0)
        assertTrue(fdLoop > nameFilter)
        assertTrue(script.contains("[ \"${'$'}name\" = collector ]"))
        assertFalse(script.contains("tr -d"))
    }
}
