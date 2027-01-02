package com.craxiom.networksurvey.indoor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM: camera maths, grid levels, the plan layer, the spatial index and the track. */
class IndoorGeometryTest {
    private val w = 1000f
    private val h = 600f

    @Test fun screenAndWorldRoundTrip() {
        val cam = IndoorCamera(12.5, -3.0, 40f)
        assertEquals(w / 2, cam.toScreenX(12.5, w), 1e-3f)
        assertEquals(h / 2, cam.toScreenY(-3.0, h), 1e-3f)
        for (x in listOf(-1e4, -7.25, 0.0, 3.5, 9e3)) assertEquals(x, cam.toWorldX(cam.toScreenX(x, w), w), 1e-2)
        assertEquals(12.5 + 100 / 40.0, cam.toWorldX(w / 2 + 100, w), 1e-9)
    }

    @Test fun panIsUnboundedAndFollowsTheFinger() {
        var cam = IndoorCamera(0.0, 0.0, 10f)
        repeat(1000) { cam = cam.panBy(-500f, 250f) }
        // 1000 drags of 500 px left at 10 px/m = 50 km to the right; nothing clamps it.
        assertEquals(50_000.0, cam.centerX, 1e-6)
        assertEquals(-25_000.0, cam.centerY, 1e-6)
    }

    @Test fun zoomKeepsTheWorldPointUnderTheFocus() {
        val cam = IndoorCamera(5.0, 5.0, 20f)
        val fx = 800f; val fy = 100f
        val before = cam.toWorldX(fx, w) to cam.toWorldY(fy, h)
        val zoomed = cam.zoomAbout(fx, fy, 3f, w, h)
        assertEquals(60f, zoomed.pxPerMeter, 1e-4f)
        assertEquals(before.first, zoomed.toWorldX(fx, w), 1e-9)
        assertEquals(before.second, zoomed.toWorldY(fy, h), 1e-9)
        assertEquals(INDOOR_MAX_PX_PER_M, cam.zoomAbout(0f, 0f, 1e6f, w, h).pxPerMeter, 0f)
        assertEquals(INDOOR_MIN_PX_PER_M, cam.zoomAbout(0f, 0f, 1e-6f, w, h).pxPerMeter, 0f)
        assertEquals(cam, cam.zoomAbout(0f, 0f, Float.NaN, w, h))
    }

    @Test fun fitShowsEverythingInsideThePadding() {
        val bounds = WorldRect(-10.0, 0.0, 30.0, 10.0)
        val cam = IndoorCamera.fit(bounds, w, h, paddingPx = 50f)
        assertEquals(10.0, cam.centerX, 1e-9); assertEquals(5.0, cam.centerY, 1e-9)
        assertEquals(22.5f, cam.pxPerMeter, 1e-4f) // (1000-100)/40
        assertTrue(cam.toScreenX(-10.0, w) >= 49.9f && cam.toScreenX(30.0, w) <= w - 49.9f)
        assertEquals(20f, IndoorCamera.fit(null, w, h).pxPerMeter, 0f)
        assertEquals(20f, IndoorCamera.fit(WorldRect(3.0, 3.0, 3.0, 3.0), w, h).pxPerMeter, 0f)
        val visible = cam.visible(w, h)
        assertTrue(visible.contains(-10.0, 0.0) && visible.contains(30.0, 10.0))
    }

    @Test fun gridStepsFollowTheZoomIn125Steps() {
        assertEquals(1.0, IndoorScale.niceStepAtLeast(0.8), 1e-12)
        assertEquals(2.0, IndoorScale.niceStepAtLeast(1.01), 1e-12)
        assertEquals(5.0, IndoorScale.niceStepAtLeast(2.5), 1e-12)
        assertEquals(10.0, IndoorScale.niceStepAtLeast(5.0001), 1e-9)
        assertEquals(0.2, IndoorScale.niceStepAtLeast(0.15), 1e-12)
        val near = IndoorScale.grid(pxPerMeter = 100f, minMajorPx = 96f, minMinorPx = 12f)
        assertEquals(1.0, near.majorM, 1e-9); assertEquals(0.2, near.minorM, 1e-9)
        val far = IndoorScale.grid(pxPerMeter = 2f, minMajorPx = 96f, minMinorPx = 12f)
        assertEquals(50.0, far.majorM, 1e-9); assertEquals(10.0, far.minorM, 1e-9)
        val two = IndoorScale.grid(pxPerMeter = 60f, minMajorPx = 96f, minMinorPx = 12f)
        assertEquals(2.0, two.majorM, 1e-9); assertEquals(1.0, two.minorM, 1e-9)
        // Minor lines fade as they crowd together.
        assertTrue(IndoorScale.grid(96f, 96f, 12f).minorAlpha < near.minorAlpha)
    }

    @Test fun scaleBarFitsAndIsLabelled() {
        val bar = IndoorScale.scaleBar(pxPerMeter = 20f, maxPx = 120f)
        assertEquals(5.0, bar.meters, 1e-9); assertEquals(100f, bar.lengthPx, 1e-3f); assertEquals("5 m", bar.label)
        assertTrue(IndoorScale.scaleBar(0.5f, 120f).lengthPx <= 120f)
        assertEquals("200 m", IndoorScale.scaleBar(0.5f, 120f).label)
        assertEquals("20 cm", IndoorScale.scaleBar(500f, 120f).label)
        assertEquals("2 km", IndoorScale.formatMeters(2000.0))
    }

    @Test fun gridLinesAreMultiplesInsideTheRange() {
        assertEquals(listOf(-10.0, -5.0, 0.0, 5.0), IndoorScale.lines(-12.0, 7.0, 5.0).toList())
        assertEquals(0, IndoorScale.lines(1.0, 0.0, 5.0).size)
        assertEquals(400, IndoorScale.lines(0.0, 1e9, 1.0).size)
    }

    @Test fun planLayerMovesScalesAndCalibratesWithoutTouchingTheWorld() {
        val layer = IndoorPlanLayer(originXM = 2.0, originYM = 3.0, metersPerPixel = 0.05)
        assertEquals(2.0 + 100 * 0.05, layer.worldX(100.0), 1e-12)
        assertEquals(100.0, layer.imageX(layer.worldX(100.0)), 1e-9)
        val moved = layer.movedBy(1.0, -1.0)
        assertEquals(3.0, moved.originXM, 1e-12); assertEquals(2.0, moved.originYM, 1e-12)
        val scaled = layer.scaledAbout(7.0, 8.0, 2.0)
        assertEquals(0.1, scaled.metersPerPixel, 1e-12)
        // The pinch focus stays on the same image pixel.
        assertEquals(layer.imageX(7.0), scaled.imageX(7.0), 1e-9)
        // A: pixel (100, 100); B: pixel (400, 500) -> 500 px apart, really 25 m.
        val calibrated = layer.calibrate(100.0, 100.0, 400.0, 500.0, 25.0)!!
        assertEquals(0.05, calibrated.metersPerPixel, 1e-12)
        assertTrue(calibrated.calibrated)
        val half = layer.calibrate(100.0, 100.0, 400.0, 500.0, 12.5)!!
        assertEquals(0.025, half.metersPerPixel, 1e-12)
        assertEquals(layer.worldX(100.0), half.worldX(100.0), 1e-12) // A did not move
        assertEquals(half, half.scaledAbout(0.0, 0.0, 3.0)) // a calibrated image keeps its scale
        assertNull(layer.calibrate(1.0, 1.0, 1.0, 1.0, 5.0))
        assertNull(layer.calibrate(0.0, 0.0, 10.0, 0.0, -1.0))
        assertEquals(WorldRect(2.0, 3.0, 2.0 + 20 * 0.05, 3.0 + 10 * 0.05), layer.bounds(20, 10))
    }

    @Test fun spatialIndexReturnsWhatIsInViewAndTheNearestPoint() {
        val xs = DoubleArray(10_000) { (it % 100) * 1.0 }
        val ys = DoubleArray(10_000) { (it / 100) * 1.0 }
        val index = IndoorSpatialIndex(xs, ys, cellM = 4.0)
        val hits = mutableSetOf<Int>()
        index.query(WorldRect(10.0, 10.0, 12.0, 12.0)) { hits += it }
        val inside = hits.filter { xs[it] in 10.0..12.0 && ys[it] in 10.0..12.0 }
        assertEquals(9, inside.size)
        assertTrue(hits.size < 200) // only nearby buckets were visited
        val all = mutableSetOf<Int>()
        index.query(WorldRect(-1e6, -1e6, 1e6, 1e6)) { all += it }
        assertEquals(10_000, all.size)
        assertEquals(5 * 100 + 7, index.nearest(xs, ys, 7.2, 4.9, 1.0))
        assertEquals(-1, index.nearest(xs, ys, 500.0, 500.0, 1.0))
        val negative = IndoorSpatialIndex(doubleArrayOf(-3.5, Double.NaN), doubleArrayOf(-7.0, 0.0))
        val found = mutableListOf<Int>()
        negative.query(WorldRect(-4.0, -8.0, -3.0, -6.0)) { found += it }
        assertEquals(listOf(0), found)
    }

    @Test fun trackPlacesReadingsByTimeBetweenMarksOfTheSameSegment() {
        val anchors = listOf(
            IndoorAnchor(0.0, 0.0, 1000, -90.0, "f:1"),
            IndoorAnchor(10.0, 0.0, 3000, -100.0, "f:1"),
            IndoorAnchor(10.0, 10.0, 5000, -80.0, "f:2"),
        )
        val samples = listOf(IndoorSample(2500, -105.0), IndoorSample(1500, -95.0), IndoorSample(4000, -70.0), IndoorSample(900, -60.0))
        val track = IndoorTrack.build(anchors, samples)
        assertEquals(listOf(2.5, 7.5), track.sampleX.toList())
        assertEquals(listOf(-95.0, -105.0), track.sampleRsrp.toList())
        assertFalse(track.connect[0]); assertTrue(track.connect[1]); assertFalse(track.connect[2])
        assertEquals(WorldRect(0.0, 0.0, 10.0, 10.0), track.bounds)
        assertNull(IndoorTrack.EMPTY.bounds)
        // Out-of-order marks still find their own readings.
        val back = IndoorTrack.build(listOf(IndoorAnchor(0.0, 0.0, 5000, null), IndoorAnchor(1.0, 0.0, 1000, null),
            IndoorAnchor(2.0, 0.0, 3000, null)), samples)
        assertEquals(listOf(1.25, 1.75), back.sampleX.toList())
    }
}
