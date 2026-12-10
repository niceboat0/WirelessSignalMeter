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
}
