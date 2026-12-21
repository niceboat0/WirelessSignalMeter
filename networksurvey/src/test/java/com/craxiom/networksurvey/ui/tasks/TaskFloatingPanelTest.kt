package com.craxiom.networksurvey.ui.tasks

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Test

class TaskFloatingPanelTest {
    @Test fun titleDragMovesBothAxes() {
        assertEquals(Offset(65f, 140f), panelDragOffset(Offset(20f, 40f), Offset(45f, 100f), 200f, 900f))
    }
    @Test fun boundsKeepThePanelVisible() {
        assertEquals(Offset(200f, 0f), panelDragOffset(Offset(150f, 30f), Offset(500f, -80f), 200f, 900f))
    }
    @Test fun rotationClampsPreviousPositionAndTinyScreensRemainValid() {
        assertEquals(Offset(0f, 60f), panelDragOffset(Offset(400f, 700f), Offset.Zero, -20f, 60f))
    }
}
