package com.craxiom.networksurvey.ui.speedtest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedServerTest {
    private fun ftp(address: String) = SpeedServer(SpeedProtocol.FTP, address)

    @Test
    fun bareIpv6FtpAddressIsAccepted() { // #75
        val uri = ftp("2020::25").ftp()
        assertEquals("[2020::25]", uri.host)
        assertEquals("2020::25", uri.dialHost())
        assertEquals(-1, uri.port)
    }

    @Test
    fun ipv6WithSchemePathAndBracketedPort() {
        assertEquals("/pub/10MB.bin", ftp("ftp://2020::25/pub/10MB.bin").download())
        val bracketed = ftp("ftp://[2408:8000::1]:2121/pub/a.bin").ftp()
        assertEquals("2408:8000::1", bracketed.dialHost())
        assertEquals(2121, bracketed.port)
        assertEquals("ftp://[2020::25]/pub/a.bin", ftp("2020::25/pub/a.bin").endpoint(upload = false))
    }

    @Test
    fun ipv4AndHostnamesAreUnchanged() {
        assertEquals("10.1.2.3", ftp("10.1.2.3:21").ftp().dialHost())
        assertEquals(21, ftp("ftp://example.com:21").ftp().port)
        assertEquals("example.com:21", bracketIpv6("example.com:21"))
    }

    @Test
    fun malformedIpv6IsRejected() {
        assertThrows(IllegalArgumentException::class.java) { ftp("2020:::25:zz").ftp() }
    }

    @Test
    fun bareIpv6HttpAddressIsAccepted() {
        assertEquals("2020::25", SpeedServer(SpeedProtocol.HTTP, "http://2020::25/file").http().host)
    }

    @Test
    fun namedProfilesKeepUploadAndDownloadAccountsApart() { // #74
        val download = SpeedServer(SpeedProtocol.FTP, "10.0.0.1", user = "down", name = "下载")
        val upload = SpeedServer(SpeedProtocol.FTP, "10.0.0.1", user = "up", name = "上传", uploadMode = true)
        var saved = mergeSavedServer(emptyList(), download)
        saved = mergeSavedServer(saved, upload)
        assertEquals(listOf("上传", "下载"), saved.map { it.name })
        // Saving under an existing name (any case, trimmed) replaces that profile.
        saved = mergeSavedServer(saved, download.copy(user = "down2", name = " 下载 "))
        assertEquals(listOf("下载", "上传"), saved.map { it.name })
        assertEquals("down2", saved.first().user)
    }

    @Test
    fun unnamedProfilesStillDeduplicateByAddressAndNeverReplaceNamedOnes() {
        val named = SpeedServer(SpeedProtocol.FTP, "10.0.0.1", name = "A")
        val plain = SpeedServer(SpeedProtocol.FTP, "10.0.0.1")
        var saved = mergeSavedServer(listOf(named), plain)
        saved = mergeSavedServer(saved, plain)
        assertEquals(2, saved.size)
    }

    @Test
    fun timeoutDefaultsToSixtySecondsAndClamps() { // #75
        assertEquals(60, SpeedServer(SpeedProtocol.FTP).timeout())
        assertEquals(60, SpeedServer(SpeedProtocol.FTP, timeoutSeconds = 0).timeout())
        assertEquals(10, SpeedServer(SpeedProtocol.FTP, timeoutSeconds = 3).timeout())
        assertEquals(45, SpeedServer(SpeedProtocol.FTP, timeoutSeconds = 45).timeout())
        assertEquals(120, SpeedServer(SpeedProtocol.FTP, timeoutSeconds = 999).timeout())
    }

    @Test
    fun watchdogsLeaveRoomForAFullLengthConnect() { // #75
        for (timeout in listOf(10, 60, 120)) {
            assertTrue(firstByteDeadlineSeconds(timeout) > timeout)
            assertTrue(runDeadlineSeconds(timeout) >= timeout + 180)
        }
    }

    @Test
    fun savingKeepsTheNewTimeout() {
        val first = SpeedServer(SpeedProtocol.FTP, "10.0.0.1", name = "慢服务器", timeoutSeconds = 30)
        val saved = mergeSavedServer(listOf(first), first.copy(timeoutSeconds = 90))
        assertEquals(listOf(90), saved.map { it.timeoutSeconds })
    }
}
