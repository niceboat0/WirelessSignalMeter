package com.craxiom.networksurvey.model

import com.craxiom.networksurvey.ui.speedtest.MAX_SPEED_STREAMS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TestStepStreamsTest {
    @Test
    fun streamLimitIsSixty() = assertEquals(60, MAX_SPEED_STREAMS)

    @Test
    fun streamsOutsideRangeAreRejected() {
        for (streams in listOf(0, MAX_SPEED_STREAMS + 1)) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                TestStep(streams = streams).validate()
            }
            assertEquals("请检查测试项目参数", error.message)
        }
    }
}
