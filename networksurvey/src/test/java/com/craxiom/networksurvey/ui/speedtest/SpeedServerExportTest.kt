package com.craxiom.networksurvey.ui.speedtest

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpeedServerExportTest {
    private val ftp = SpeedServer(SpeedProtocol.FTP, "ftp://[2020::25]:21", "/pub/1G.bin", "/up/", "u", "secret",
        passive = false, name = "实验网", uploadMode = true, timeoutSeconds = 90, ipFamily = IpFamily.IPV6)
    private val http = SpeedServer(SpeedProtocol.HTTP, "https://example.com/10M.bin")

    @Test
    fun roundTripKeepsEveryFieldWhenPasswordsIncluded() { // #84
        assertEquals(listOf(ftp, http), importSpeedServers(exportSpeedServers(listOf(ftp, http), includePasswords = true)))
    }

    @Test
    fun passwordsAreLeftOutByDefault() {
        val text = exportSpeedServers(listOf(ftp), includePasswords = false)
        assertFalse("secret" in text)
        assertEquals("", importSpeedServers(text).single().password)
    }

    @Test
    fun importWithoutPasswordKeepsTheOneOnTheDevice() {
        val imported = importSpeedServers(exportSpeedServers(listOf(ftp.copy(timeoutSeconds = 30)), false))
        val merged = mergeImportedServers(listOf(ftp), imported)
        assertEquals(1, merged.size)
        assertEquals("secret", merged.single().password)
        assertEquals(30, merged.single().timeoutSeconds)
    }

    @Test
    fun importKeepsFileOrderNewestFirst() {
        val merged = mergeImportedServers(emptyList(), listOf(ftp, http))
        assertEquals(listOf(ftp, http), merged)
    }

    @Test
    fun olderExportsWithoutAddressFamilyStillImport() {
        val json = JSONObject(exportSpeedServers(listOf(ftp), false))
        json.getJSONArray("servers").getJSONObject(0).remove("ip_family")
        assertEquals(IpFamily.AUTO, importSpeedServers(json.toString()).single().ipFamily)
    }

    @Test
    fun importReaderStopsBeforeLoadingAnOversizedFile() {
        val input = java.io.ByteArrayInputStream(ByteArray(MAX_SPEED_IMPORT_BYTES + 20))
        assertThrows(SpeedImportException::class.java) { readSpeedServerImport(input) }
        assertEquals(19, input.available())
        val text = exportSpeedServers(listOf(ftp), false)
        assertEquals(text, readSpeedServerImport(text.byteInputStream()))
    }

    @Test
    fun rejectsForeignOrEmptyFiles() {
        assertThrows(SpeedImportException::class.java) { importSpeedServers("not json") }
        assertThrows(SpeedImportException::class.java) { importSpeedServers("{\"servers\":[]}") }
        assertThrows(SpeedImportException::class.java) {
            importSpeedServers(JSONObject().put("format", SPEED_EXPORT_FORMAT).put("version", 99).toString())
        }
        assertThrows(SpeedImportException::class.java) {
            importSpeedServers("{\"format\":\"$SPEED_EXPORT_FORMAT\",\"version\":1,\"servers\":[{\"protocol\":\"SMB\",\"address\":\"x\"}]}")
        }
    }
}
