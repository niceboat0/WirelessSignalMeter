package com.craxiom.networksurvey.ui.speedtest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FtpEntryTest {
    @Test
    fun directoryKeepsTrailingSlash() {
        val entry = ftpEntry("/", "mirror", isDirectory = true, isSymbolicLink = false)
        assertEquals("/mirror/", entry.path)
        assertTrue(entry.directory)
        assertFalse(entry.link)
    }

    @Test
    fun symlinkIsResolvedLaterNotTreatedAsFile() {
        // ftp.belnet.be: "pub -> mirror" is listed as a symlink, not a directory (#91).
        val entry = ftpEntry("/", "pub", isDirectory = false, isSymbolicLink = true)
        assertEquals("/pub", entry.path)
        assertFalse(entry.directory)
        assertTrue(entry.link)
    }

    @Test
    fun plainFileStaysFile() {
        val entry = ftpEntry("/test/", "100MB.bin", isDirectory = false, isSymbolicLink = false)
        assertEquals("/test/100MB.bin", entry.path)
        assertFalse(entry.directory || entry.link)
    }

    @Test
    fun linksSortWithDirectoriesBeforeFiles() {
        val sorted = sortEntries(listOf(
            SpeedEntry("a.bin", "/a.bin", false),
            SpeedEntry("ubuntu", "/ubuntu", false, link = true),
            SpeedEntry("mirror", "/mirror/", true),
        ))
        assertEquals(listOf("mirror", "ubuntu", "a.bin"), sorted.map { it.name })
    }
}
