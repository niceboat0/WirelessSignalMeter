package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SimSelectionTest {
    @Test
    fun pinnedSlotWinsWhenTaggedAndServing() {
        assertEquals(2, SimSelection.resolve(true, 2, 1))
        assertEquals(1, SimSelection.resolve(true, 1, 2))
    }

    @Test
    fun followModeUsesAutoPick() {
        assertEquals(2, SimSelection.resolve(true, 0, 2))
    }

    @Test
    fun automaticSelectionNeverUsesSnapshotOrderToChooseBetweenCards() {
        assertEquals(-1, SimSelection.automaticSim(listOf(1, 2)))
        assertEquals(-1, SimSelection.automaticSim(listOf(2, 1)))
        assertEquals(1, SimSelection.automaticSim(listOf(0, 1, 1)))
        assertEquals(0, SimSelection.automaticSim(emptyList()))
        assertEquals(0, SimSelection.automaticSim(listOf(0)))
        val unresolved = SimSelection.automaticSim(listOf(1, 2))
        assertEquals(-1, SimSelection.resolve(true, 0, unresolved))
        assertEquals(2, SimSelection.resolve(true, 2, unresolved))
    }

    @Test
    fun untaggedRecordsIgnoreSelection() {
        assertEquals(1, SimSelection.resolve(false, 0, 1))
    }

    @Test
    fun idleSelectedCardNeverFallsBackToTheOtherCard() {
        assertEquals(2, SimSelection.resolve(true, 2, 1))
        assertEquals(-1, SimSelection.resolve(true, -1, 1))
        assertEquals(-1, SimSelection.resolve(false, -1, 1))
    }

    @Test
    fun outOfRangeSlotFallsBack() {
        assertEquals(1, SimSelection.resolve(true, 3, 1))
    }

    @Test
    fun swappedModemSubscriptionsMapBackToAndroidSlots() {
        val mapping = requireNotNull(ModemSimBindings.parse("SIM_MAP primary_slot=2 secondary_slot=1\nVERDICT ok\n"))
        assertEquals(2, mapping.subscription(1))
        assertEquals(1, mapping.subscription(2))
        assertNull(mapping.subscription(0))
        assertNull(mapping.subscription(3))
    }

    @Test
    fun missingOrAmbiguousSessionsCannotGuessASubscription() {
        val single = requireNotNull(ModemSimBindings.parse("SIM_MAP primary_slot=2 secondary_slot=0\n"))
        assertNull(single.subscription(1))
        assertEquals(1, single.subscription(2))
        assertNull(ModemSimBindings.parse("SIM_MAP primary_slot=1 secondary_slot=1"))
        assertNull(ModemSimBindings.parse("SIM_MAP primary_slot=0 secondary_slot=0"))
        assertNull(ModemSimBindings.parse("SIM_MAP primary_slot=3 secondary_slot=1"))
        assertNull(ModemSimBindings.parse("SIM_MAP primary_slot=1 secondary_slot=2\nSIM_MAP primary_slot=2 secondary_slot=1"))
    }
}
