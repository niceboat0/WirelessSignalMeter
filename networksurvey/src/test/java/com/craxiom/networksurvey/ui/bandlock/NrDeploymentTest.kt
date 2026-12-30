package com.craxiom.networksurvey.ui.bandlock

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NrDeploymentTest {
    private fun reply(mode: String, mask: String) = QmiLockOutcome(
        0, "QMI bands nr_mode=$mode\nQMI bands mode_pref=0x$mask\nVERDICT ok\n", "ok", true,
    )

    @Test fun deploymentAndRatMustBothMatch() = runBlocking {
        for ((mode, value, mask) in listOf(
            Triple(NrDeployment.Nsa, "nsa(1)", "0050"),
            Triple(NrDeployment.Both, "both(0)", "0050"),
            Triple(NrDeployment.Sa, "sa(2)", "0040"),
        )) {
            val calls = mutableListOf<List<String>>()
            val c = NrDeploymentController({ calls.add(it); reply(value, mask) }, { error("unexpected") }, {}, {})
            assertEquals(mode, c.read()?.deployment)
            assertTrue(c.apply(NrPreference(mode), false).accepted)
            assertEquals(listOf("nr-mode", mode.code.toString(), mode.rat), calls[1])
            assertEquals(listOf("bands-get"), calls.last())
        }
        val c = NrDeploymentController({ reply("nsa(1)", "0040") }, { null }, {}, {})
        assertFalse(c.apply(NrPreference(NrDeployment.Nsa), false).accepted)
        assertNull(c.verified)
    }

    @Test fun rejectsUnknownAndNeverRetriesAnAmbiguousWrite() = runBlocking {
        var writes = 0
        val c = NrDeploymentController({
            if (it.first() == "bands-get") reply("other(257)", "0050")
            else { writes++; QmiLockOutcome(1, "", "timeout", false) }
        }, { assertNull(it); null }, {}, {})
        assertNull(c.read())
        assertFalse(c.legacyModeAllowed)
        assertFalse(c.apply(NrPreference(NrDeployment.Nsa), false).accepted)
        assertEquals(1, writes)
    }

    @Test fun legacyModeRequiresMissingFieldOrUnavailableTransport() = runBlocking {
        suspend fun allowed(reply: QmiLockOutcome): Boolean {
            val c = NrDeploymentController({ reply }, { null }, {}, {})
            c.read()
            return c.legacyModeAllowed
        }
        assertTrue(allowed(QmiLockOutcome.unavailable()))
        assertTrue(allowed(QmiLockOutcome(0, "VERDICT ok", "ok", true)))
        assertFalse(allowed(QmiLockOutcome(1, "", "timeout", false)))
        assertFalse(allowed(QmiLockOutcome(1, "QMI bands fail=sim_bind", "unavailable", false)))
        assertFalse(allowed(reply("nsa(1)", "0050")))
    }

    @Test fun samsungFallbackRequiresRejectionAndReadback() = runBlocking {
        var current = NrDeployment.Sa
        val c = NrDeploymentController({
            if (it.first() == "nr-mode") QmiLockOutcome(7, "", "rejected", true)
            else reply("sa(2)", "00ff")
        }, { if (it != null) current = it; current }, {}, {})
        assertTrue(c.apply(NrPreference(NrDeployment.Both), true).accepted)
        assertEquals(NrPreference(NrDeployment.Both, true), c.verified)
    }

    @Test fun diagRestartWaitsThenDoesNotOverwriteDeploymentOnFailure() = runBlocking {
        val steps = mutableListOf<String>()
        val execution = BandLockCommand.apply(LockRadio.Nr, LockTarget.Frequency, "", "627264", "", 30)
            .executeWithMode(pause = { steps.add("wait") }, onModemRestartRequested = { steps.add("restart") },
                applyDeployment = { assertTrue(it); steps.add("deployment"); false }) {
                steps.add(it.arguments.first())
                BandLockOutcome(0, "RESULT restart_sent\n")
            }
        assertEquals(listOf("nr-freq", "restart", "wait", "deployment"), steps)
        assertEquals(false, execution.modeConfirmed)
    }

    @Test fun bandPlanSkipsImplicitNrOnlyWhenDeploymentIsHandled() = runBlocking {
        val steps = mutableListOf<List<String>>()
        val ok = QmiLockOutcome(0, "QMI bands lte=0x0000000000000001\n", "ok", true)
        QmiLockCommand.bandPlan(LockRadio.Nr, listOf(78)).execute({}, {
            steps.add(listOf("deployment")); ok
        }) { steps.add(it); ok }
        assertEquals(listOf("bands-get", "bands-set", "deployment"), steps.map { it.first() })
        assertFalse("--mode" in steps[1])
    }
}
