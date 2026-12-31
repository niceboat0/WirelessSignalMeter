package com.craxiom.networksurvey.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InterfaceStylePreferenceTest {
    @Test fun legacyValuesMigrateToTheirReplacements() {
        assertEquals(InterfaceStylePreference.STANDARD, InterfaceStylePreference.migrate("classic"))
        assertEquals(InterfaceStylePreference.ENGINEERING, InterfaceStylePreference.migrate("compact"))
        assertEquals(InterfaceStylePreference.STANDARD, InterfaceStylePreference.migrate("minimal"))
    }

    @Test fun missingOrUnknownValuesUseTheDefault() {
        assertEquals(InterfaceStylePreference.STANDARD, InterfaceStylePreference.migrate(null))
        assertEquals(InterfaceStylePreference.STANDARD, InterfaceStylePreference.migrate(""))
        assertEquals(InterfaceStylePreference.STANDARD, InterfaceStylePreference.migrate("MIUI"))
    }

    @Test fun currentValuesAreKeptAndNotRewritten() {
        InterfaceStylePreference.values.forEach {
            assertEquals(it, InterfaceStylePreference.migrate(it))
            assertFalse(it, InterfaceStylePreference.needsRewrite(it))
        }
        assertFalse(InterfaceStylePreference.needsRewrite(null))
        assertTrue(InterfaceStylePreference.needsRewrite("classic"))
        assertTrue(InterfaceStylePreference.needsRewrite("compact"))
    }

    @Test fun everyStoredValueMapsToAnEnumEntry() {
        assertEquals(InterfaceStylePreference.values, InterfaceStyle.entries.map { it.preferenceValue })
        assertEquals(InterfaceStyle.STANDARD, InterfaceStyle.fromPreference("classic"))
        assertEquals(InterfaceStyle.ENGINEERING, InterfaceStyle.fromPreference("compact"))
        assertEquals(InterfaceStyle.STANDARD, InterfaceStyle.fromPreference("minimal"))
        assertEquals(InterfaceStyle.OUTDOOR, InterfaceStyle.fromPreference("outdoor"))
        assertEquals(InterfaceStyle.STANDARD, InterfaceStyle.fromPreference(null))
    }
}
