package com.craxiom.networksurvey.ui.wifi

import android.net.wifi.ScanResult
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WifiChannelTest {
    @Test
    fun matchesKnownChannels() {
        assertEquals(1, wifiChannelForMhz(2412))
        assertEquals(13, wifiChannelForMhz(2472))
        assertEquals(14, wifiChannelForMhz(2484))
        assertEquals(36, wifiChannelForMhz(5180))
        assertEquals(165, wifiChannelForMhz(5825))
        assertEquals(1, wifiChannelForMhz(5955))
        assertEquals(2, wifiChannelForMhz(5935))
        assertEquals(233, wifiChannelForMhz(7115))
        assertEquals(-1, wifiChannelForMhz(1000))
    }

    @Test
    fun agreesWithThePlatformWhereItExists() {
        for (mhz in listOf(2412, 2437, 2462, 2484, 5180, 5500, 5745, 5825, 5935, 5955, 6115, 58320, 1000)) {
            assertEquals("mhz=$mhz", ScanResult.convertFrequencyMhzToChannelIfSupported(mhz), wifiChannelForMhz(mhz))
        }
    }
}
