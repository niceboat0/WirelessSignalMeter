package com.craxiom.networksurvey.ui.deviceinfo

import android.app.Application
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 33], application = Application::class)
class DeviceInfoPublicTest {
    @Test fun missingPermissionStillReturnsKnownSlots() {
        val phone = mock<TelephonyManager>()
        val subscriptions = mock<SubscriptionManager>()
        whenever(phone.activeModemCount).thenThrow(SecurityException("denied"))
        whenever(phone.phoneCount).thenReturn(2)
        whenever(phone.getImei(any())).thenThrow(SecurityException("denied"))
        whenever(subscriptions.activeSubscriptionInfoList).thenThrow(SecurityException("denied"))
        val sims = DeviceInfoReader.publicSims(phone, subscriptions)
        assertEquals(listOf(0, 1), sims.map { it.slot })
        assertTrue(sims.all { it.imei == null && it.subscriptionId == null })
    }

    @Test fun failedScopedApisDoNotDiscardOtherSimInformation() {
        val phone = mock<TelephonyManager>()
        val scoped = mock<TelephonyManager>()
        val subscriptions = mock<SubscriptionManager>()
        val info = mock<SubscriptionInfo>()
        whenever(phone.activeModemCount).thenReturn(2)
        whenever(info.simSlotIndex).thenReturn(1)
        whenever(info.subscriptionId).thenReturn(42)
        whenever(info.carrierName).thenReturn("Carrier")
        whenever(info.iccId).thenThrow(SecurityException("denied"))
        whenever(subscriptions.activeSubscriptionInfoList).thenReturn(listOf(info))
        whenever(phone.createForSubscriptionId(42)).thenReturn(scoped)
        whenever(scoped.networkOperator).thenThrow(IllegalStateException("radio unavailable"))
        whenever(scoped.subscriberId).thenThrow(SecurityException("denied"))
        whenever(scoped.dataNetworkType).thenThrow(SecurityException("denied"))
        val sim = DeviceInfoReader.publicSims(phone, subscriptions)[1]
        assertEquals(42, sim.subscriptionId)
        assertEquals("Carrier", sim.carrierName)
        assertEquals("", sim.registeredPlmn)
        assertNull(sim.imsi)
        assertNull(sim.iccid)
    }

    @Test fun unavailableTelephonyAndInvalidModemCountsAreBounded() {
        assertTrue(DeviceInfoReader.publicSims(null, null).isEmpty())
        val phone = mock<TelephonyManager>()
        whenever(phone.activeModemCount).thenReturn(Int.MAX_VALUE)
        assertEquals(8, DeviceInfoReader.publicSims(phone, null).size)
    }
}
