package com.craxiom.networksurvey.ui.deviceinfo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegedOutputParserTest {
    @Test
    fun readsIdentifiersPerSlotAndErrors() {
        val output = PrivilegedOutputParser.parse(
            """
            uid=0
            sim.0.imei=861234567890123
            sim.0.imsi=460001234567890
            sim.0.iccid=89860012345678901234
            error.getMeidForSlot=SecurityException: denied
            sim.1.imei=861234567890131
            sim.1.msisdn=
            WARNING: linker noise
            """.trimIndent()
        )
        assertEquals(0, output.uid)
        assertEquals("861234567890123", output.slots[0]?.get("imei"))
        assertEquals("460001234567890", output.slots[0]?.get("imsi"))
        assertEquals("89860012345678901234", output.slots[0]?.get("iccid"))
        assertEquals("861234567890131", output.slots[1]?.get("imei"))
        assertNull(output.slots[1]?.get("msisdn"))
        assertEquals(listOf("getMeidForSlot: SecurityException: denied"), output.errors)
    }

    @Test
    fun deniedSuHasNoUid() {
        val output = PrivilegedOutputParser.parse("Permission denied\n")
        assertNull(output.uid)
        assertTrue(output.slots.isEmpty())
    }

    @Test
    fun invalidOrUnboundedSlotNumbersAreIgnored() {
        val output = PrivilegedOutputParser.parse("uid=0\nsim.999999999999999999999.imei=x\nsim.8.imsi=y\nsim.0.imei=123\n")
        assertEquals(setOf(0), output.slots.keys)
        assertEquals("123", output.slots[0]?.get("imei"))
    }
}
