package com.craxiom.networksurvey.ui.rootdiag

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DetailTreeTest {
    private val plain = DiagRecord(1, 1, JSONObject().put("type", "rrc")
        .put("decoded_tree", "DL-CCCH-Message\n  rrcConnectionSetup"))
    private val withPrivate = DiagRecord(2, 2, JSONObject().put("type", "rrc")
        .put("decoded_tree", "PCCH-Message\n  m-TMSI: 已隐藏")
        .put("decoded_tree_private", "PCCH-Message\n  m-TMSI: 0x12345678"))

    @Test
    fun messagesWithoutPrivateFieldsKeepTheirTreeWhenPrivateFieldsAreShown() {
        // Regression (#56 feedback): with private fields on, messages that hide nothing
        // fell back to the compact summary because decoded_tree_private is absent.
        assertEquals("DL-CCCH-Message\n  rrcConnectionSetup", plain.detailTree(showPrivateFields = true))
        assertEquals("DL-CCCH-Message\n  rrcConnectionSetup", plain.detailTree(showPrivateFields = false))
    }

    @Test
    fun privateTreeIsUsedOnlyWhenShown() {
        assertEquals("PCCH-Message\n  m-TMSI: 0x12345678", withPrivate.detailTree(showPrivateFields = true))
        assertEquals("PCCH-Message\n  m-TMSI: 已隐藏", withPrivate.detailTree(showPrivateFields = false))
    }
}
