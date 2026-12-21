package com.craxiom.networksurvey.ui.speedtest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class SpeedServerTest {
    private fun ftp(address: String) = SpeedServer(SpeedProtocol.FTP, address)

    @Test fun cacheBypassAddsUniqueTokenToUnsignedUrlAndPreservesSignedUrl() {
        val plain = "https://speed.example/file.bin".toHttpUrlOrNull()!!
        assertEquals("run-a", cacheBypassDownloadUrl(plain, "run-a").queryParameter("wsm_speed_run"))
        assertTrue(cacheBypassDownloadUrl(plain, "run-a").toString() != cacheBypassDownloadUrl(plain, "run-b").toString())
        val signed = "https://speed.example/file.bin?token=a%2Fb&part=4".toHttpUrlOrNull()!!
        assertEquals(signed, cacheBypassDownloadUrl(signed, "ignored"))
    }

    @Test fun ftpPreservesSymbolsSpacesAndUnicode() {
        val input = "  @#%2F!\$&+:?=\\/\"'中文  "
        assertEquals(input, ftpCredential(input, "密码"))
        assertEquals(input, ftpCredential("\n$input\r\n", "密码"))
        assertEquals("tester", ftpCredential("tester\r", "用户名"))
        assertEquals("", ftpCredential("", "密码"))
    }

    @Test fun ftpRejectsEmbeddedSeparatorsWithoutEchoingValues() {
        for (field in listOf("用户名", "密码")) {
            for (input in listOf("test\rdata", "test\ndata", "test\r\ndata", "test\u0000", "\r\n")) {
                val error = assertThrows(IllegalArgumentException::class.java) { ftpCredential(input, field) }
                assertTrue(field in error.message!! && "test" !in error.message!!)
            }
        }
    }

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

    @Test
    fun runDeadlineCoversALongTimedTest() { // #85
        assertTrue(runDeadlineSeconds(120, MAX_SPEED_SECONDS) >= 120 + MAX_SPEED_SECONDS + 60)
        assertEquals(runDeadlineSeconds(60), runDeadlineSeconds(60, 0))
    }

    private val v4 = java.net.InetAddress.getByName("193.190.198.27")
    private val v6 = java.net.InetAddress.getByName("2001:6a8:3c80::27")

    @Test
    fun ipFamilyFiltersResolvedAddresses() { // #82
        assertEquals(listOf(v6, v4), pickAddresses("ftp.belnet.be", listOf(v6, v4), IpFamily.AUTO))
        assertEquals(listOf(v4), pickAddresses("ftp.belnet.be", listOf(v6, v4), IpFamily.IPV4))
        assertEquals(listOf(v6), pickAddresses("ftp.belnet.be", listOf(v6, v4), IpFamily.IPV6))
    }

    @Test
    fun forcedFamilyWithNoAddressFailsInsteadOfFallingBack() {
        assertThrows(java.net.UnknownHostException::class.java) {
            pickAddresses("v4only.example", listOf(v4), IpFamily.IPV6)
        }
    }

    @Test
    fun ipLiteralsIgnoreTheFamilySwitch() {
        assertTrue(isIpLiteral("10.0.0.1"))
        assertTrue(isIpLiteral("2020::25"))
        assertTrue(isIpLiteral("[2020::25]"))
        assertEquals(false, isIpLiteral("ftp.belnet.be"))
    }

    @Test
    fun newServersDefaultToAutomaticFamily() {
        assertEquals(IpFamily.AUTO, SpeedServer(SpeedProtocol.FTP, "ftp.belnet.be").ipFamily)
    }
}
