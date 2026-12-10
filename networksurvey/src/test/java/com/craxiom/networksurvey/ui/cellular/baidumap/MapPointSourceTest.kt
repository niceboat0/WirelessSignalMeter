package com.craxiom.networksurvey.ui.cellular.baidumap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapPointSourceTest {
    private fun sample(source: MapPointSource, at: Long, rsrp: Int = -95, pci: Int = 1) = MapSignalSample(
        source, at, "NR", rsrp, 10, -11, 123L, 4, 5, pci, 627264, 460, 0, 1)

    @Test
    fun diagModeUsesFreshDiagSample() {
        val choice = MapPointSourcePolicy.choose(true, sample(MapPointSource.Diag, 10_000, pci = 7),
            sample(MapPointSource.Android, 9_000, pci = 1), 12_000)!!
        assertEquals(MapPointSource.Diag, choice.sample.source)
        assertEquals(7, choice.sample.pci)
        assertFalse(choice.diagFallback)
        assertEquals("自动打点 · DIAG", choice.remark)
    }

    @Test
    fun diagOlderThanThreeSecondsFallsBackToAndroidAndSaysSo() {
        val diag = sample(MapPointSource.Diag, 10_000)
        val android = sample(MapPointSource.Android, 12_500)
        assertEquals(MapPointSource.Diag,
            MapPointSourcePolicy.choose(true, diag, android, 13_000)!!.sample.source)
        val stale = MapPointSourcePolicy.choose(true, diag, android, 13_001)!!
        assertEquals(MapPointSource.Android, stale.sample.source)
        assertTrue(stale.diagFallback)
        assertTrue(stale.remark.contains("DIAG 超过 3 秒未更新"))
    }

    @Test
    fun diagWithoutValidSignalFallsBack() {
        val choice = MapPointSourcePolicy.choose(true, sample(MapPointSource.Diag, 10_000, rsrp = -999).copy(sinr = -999),
            sample(MapPointSource.Android, 9_000), 10_100)!!
        assertEquals(MapPointSource.Android, choice.sample.source)
        assertTrue(choice.diagFallback)
    }

    @Test
    fun nonDiagModeUsesAndroid() {
        val choice = MapPointSourcePolicy.choose(false, sample(MapPointSource.Diag, 10_000),
            sample(MapPointSource.Android, 9_000), 10_100)!!
        assertEquals(MapPointSource.Android, choice.sample.source)
        assertFalse(choice.diagFallback)
        assertEquals("自动打点 · Android", choice.remark)
        assertNull(MapPointSourcePolicy.choose(false, null, null, 0))
    }

    @Test
    fun throttleWritesEachSampleOnceAndAtMostEveryHalfSecond() {
        val throttle = MapTickThrottle(500)
        val a = sample(MapPointSource.Diag, 1_000)
        assertTrue(throttle.shouldWrite(1_000, a))
        // Same sample on later ticks: not written again.
        assertFalse(throttle.shouldWrite(1_500, a))
        assertFalse(throttle.shouldWrite(2_000, a))
        // New sample but within 0.5 s of the last write: throttled.
        val b = sample(MapPointSource.Diag, 2_100)
        assertTrue(throttle.shouldWrite(2_100, b))
        val c = sample(MapPointSource.Diag, 2_300)
        assertFalse(throttle.shouldWrite(2_300, c))
        assertTrue(throttle.shouldWrite(2_600, c))
        // Same timestamp from another source is a different sample.
        assertTrue(throttle.shouldWrite(3_100, sample(MapPointSource.Android, 2_300)))
    }
}
