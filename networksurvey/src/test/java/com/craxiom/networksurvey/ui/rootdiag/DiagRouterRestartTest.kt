package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagRouterRestartTest {
    @Test
    fun scriptRestartsOnlyAKnownService() {
        val script = DiagRouterRestart.script()
        assertTrue(script.contains("for name in vendor.diag-router diag-router; do"))
        assertTrue(script.contains("getprop init.svc.\$name"))
        assertTrue(script.contains("setprop ctl.restart \"\$svc\""))
        assertTrue(script.contains("echo service=none"))
    }

    @Test
    fun parsesOutcomes() {
        assertEquals(
            DiagRouterRestart.Outcome.Restarted("vendor.diag-router", "running"),
            DiagRouterRestart.parse("uid=0\nservice=vendor.diag-router\nrc=0\nstate=running\n", 0),
        )
        assertEquals(
            DiagRouterRestart.Outcome.DirectDevice,
            DiagRouterRestart.parse("uid=0\ntransport=devnode\nservice=none\n", 0),
        )
        assertEquals(DiagRouterRestart.Outcome.NoService, DiagRouterRestart.parse("uid=0\nservice=none\n", 0))
        assertEquals(DiagRouterRestart.Outcome.NoRoot, DiagRouterRestart.parse("uid=2000\n", 1))
        assertEquals(DiagRouterRestart.Outcome.NoRoot, DiagRouterRestart.parse("", 1))
        assertEquals(
            DiagRouterRestart.Outcome.Failed("diag-router", 1),
            DiagRouterRestart.parse("uid=0\nservice=diag-router\nrc=1\n", 0),
        )
        /* Timed out before the script could finish. */
        assertEquals(
            DiagRouterRestart.Outcome.Failed("diag-router", null),
            DiagRouterRestart.parse("uid=0\nservice=diag-router\n", null),
        )
        assertEquals(
            DiagRouterRestart.Outcome.Failed("other", null),
            DiagRouterRestart.parse("uid=0\nservice=other\nrc=0\n", 0),
        )
    }

    @Test
    fun collectorReasonNoLongerClaimsARouterRestart() {
        assertEquals("dci_client_rebuild_failed",
            CollectorRestartPolicy.collectorReason(RootDiagStatus.Unsupported, 7))
    }
}
