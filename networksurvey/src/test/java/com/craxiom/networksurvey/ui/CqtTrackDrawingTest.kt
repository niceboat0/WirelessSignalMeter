package com.craxiom.networksurvey.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.craxiom.networksurvey.ui.rootdiag.CanvasFit
import com.craxiom.networksurvey.ui.rootdiag.CqtCanvasPoint
import com.craxiom.networksurvey.ui.rootdiag.CqtSignalSample
import com.craxiom.networksurvey.ui.rootdiag.shouldUseAndroidCqtFallback
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CqtTrackDrawingTest {
    @Test fun interpolatesOnlyRealSamplesBetweenAnchors() {
        val anchors = listOf(
            CqtCanvasPoint(0.0, 0.0, 100, 100, 1000, 1000, "c", "t", null, rsrpDbm = -90.0),
            CqtCanvasPoint(100.0, 0.0, 100, 100, 3000, 3000, "c", "t", null, rsrpDbm = -100.0),
        )
        val samples = listOf(CqtSignalSample(1500, 1500, -95.0), CqtSignalSample(2500, 2500, -105.0),
            CqtSignalSample(4000, 4000, -80.0))
        val track = interpolateCqtTrack(anchors, samples)
        assertEquals(listOf(0.0, 25.0, 75.0, 100.0), track.map { it.x })
        assertEquals(listOf(-90.0, -95.0, -105.0, -100.0), track.map { it.rsrpDbm })
    }

    @Test fun interpolationDoesNotCrossFloorRevision() {
        val anchors = listOf(
            CqtCanvasPoint(0.0, 0.0, 100, 100, 1000, 1000, "c", "t", null),
            CqtCanvasPoint(100.0, 0.0, 100, 100, 3000, 3000, "c", "t", null, floorRevision = 2),
        )
        val track = interpolateCqtTrack(anchors, listOf(CqtSignalSample(2000, 2000, -95.0)))
        assertEquals(listOf(0.0, 100.0), track.map { it.x })
        assertFalse(track.last().connectFromPrevious)
    }

    @Test fun staleDiagDoesNotPermitAndroidCqtFallback() {
        assertFalse(shouldUseAndroidCqtFallback("diag"))
        org.junit.Assert.assertEquals(true, shouldUseAndroidCqtFallback("android"))
    }
    @Test fun drawsConnectedSegmentsUsingEachNewPointsRsrpColor() {
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        val points = listOf(CqtTrackVertex(10.0, 50.0, -90.0),
            CqtTrackVertex(90.0, 50.0, -120.0), CqtTrackVertex(190.0, 50.0, -65.0))
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(200f, 100f)) {
            drawCqtTrack(points, CanvasFit(0f, 0f, 200f, 100f), 200.0, 100.0)
        }
        assertEquals(cqtRsrpColor(-120.0), bitmap.getPixel(50, 50))
        assertEquals(cqtRsrpColor(-65.0), bitmap.getPixel(140, 50))
        assertEquals(0, bitmap.getPixel(100, 10))
        bitmap.recycle()
    }

    @Test fun interpolatedSamplesRemainDotsInsteadOfNumberedAnchors() {
        val anchors = listOf(
            CqtCanvasPoint(0.0, 0.0, 100, 100, 1000, 1000, "c", "t", null, rsrpDbm = -90.0),
            CqtCanvasPoint(100.0, 0.0, 100, 100, 3000, 3000, "c", "t", null, rsrpDbm = -100.0),
        )
        val track = interpolateCqtTrack(anchors, listOf(CqtSignalSample(2000, 2000, -95.0)))
        assertEquals(2, track.count { it.anchor })
        assertEquals(1, track.count { !it.anchor })
    }
}
