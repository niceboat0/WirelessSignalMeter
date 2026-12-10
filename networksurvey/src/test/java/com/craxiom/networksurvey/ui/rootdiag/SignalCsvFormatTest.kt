package com.craxiom.networksurvey.ui.rootdiag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class SignalCsvFormatTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")

    @Test
    fun timestampIsLocalIso8601WithMillisecondsAndOffset() {
        // 2026-12-09T04:33:01.007Z
        val millis = 1_796_790_781_007L
        assertEquals("2026-12-09T12:33:01.007+08:00", SignalCsvFormat.timestamp(millis, shanghai))
        assertEquals("2026-12-09T04:33:01.007Z", SignalCsvFormat.timestamp(millis, ZoneId.of("UTC")))
    }

    @Test
    fun escapeQuotesOnlyWhenNeeded() {
        assertEquals("NR", SignalCsvFormat.escape("NR"))
        assertEquals("", SignalCsvFormat.escape(""))
        assertEquals("\"a,b\"", SignalCsvFormat.escape("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", SignalCsvFormat.escape("say \"hi\""))
        assertEquals("\"line1\nline2\"", SignalCsvFormat.escape("line1\nline2"))
        assertEquals("\"cr\r\"", SignalCsvFormat.escape("cr\r"))
    }

    @Test
    fun headerStartsWithTimestampAndUsesFieldHeaders() {
        val header = SignalCsvFormat.headerLine(listOf(SignalCsvField.Rat, SignalCsvField.Rsrp, SignalCsvField.DlMcs))
        assertEquals("Timestamp,Latitude,Longitude,Altitude_m,Accuracy_m,Speed_mps,RAT,RSRP_dBm,DL_MCS", header)
    }

    @Test
    fun rowLeavesMissingValuesEmptyAndKeepsColumnOrder() {
        val fields = listOf(SignalCsvField.Rat, SignalCsvField.Pci, SignalCsvField.Rsrp, SignalCsvField.Rrc, SignalCsvField.DlBler)
        val row = SignalCsvFormat.rowLine(
            "2026-12-09T12:33:01.007+08:00",
            null,
            fields,
            mapOf(
                SignalCsvField.Rat to "NR",
                SignalCsvField.Rsrp to "-85.5",
                SignalCsvField.Rrc to SIGNAL_UNAVAILABLE,
                SignalCsvField.DlBler to null,
                // Not selected: must not appear.
                SignalCsvField.Sinr to "12",
            ),
        )
        assertEquals("2026-12-09T12:33:01.007+08:00,,,,,,NR,,-85.5,,", row)
        assertEquals(fields.size + 1 + SignalCsvFormat.LOCATION_HEADERS.size, row.split(',').size)
    }

    @Test
    fun rowEscapesValuesHoldingSeparators() {
        val row = SignalCsvFormat.rowLine("t", null, listOf(SignalCsvField.Rrc, SignalCsvField.Pci),
            mapOf(SignalCsvField.Rrc to "Connected, \"DRX\"", SignalCsvField.Pci to "17"))
        assertEquals("t,,,,,,\"Connected, \"\"DRX\"\"\",17", row)
    }

    @Test
    fun placeholderValuesBecomeEmpty() {
        listOf(null, "", "  ", "-", "—", "–", "?").forEach {
            assertEquals("", SignalCsvFormat.cleanValue(it))
        }
        assertEquals("-3", SignalCsvFormat.cleanValue(" -3 "))
    }

    @Test
    fun numbersUseDotAndTrimTrailingZeros() {
        assertEquals("12", SignalCsvFormat.number(12.0))
        assertEquals("12.5", SignalCsvFormat.number(12.5))
        assertEquals("-85.13", SignalCsvFormat.number(-85.125001))
        assertEquals("0", SignalCsvFormat.number(-0.001))
        assertEquals("3", SignalCsvFormat.number(2.6, 0))
        assertNull(SignalCsvFormat.number(null))
        assertNull(SignalCsvFormat.number(Double.NaN))
        assertNull(SignalCsvFormat.number(Double.POSITIVE_INFINITY))
    }

    @Test
    fun fieldSelectionRoundTripsInCanonicalOrder() {
        val chosen = setOf(SignalCsvField.DlPhyMbps, SignalCsvField.Rat, SignalCsvField.UlMcs)
        val serialized = SignalCsvFormat.serializeFields(chosen)
        assertEquals("rat,ul_mcs,dl_phy", serialized)
        assertEquals(listOf(SignalCsvField.Rat, SignalCsvField.UlMcs, SignalCsvField.DlPhyMbps),
            SignalCsvFormat.parseFields(serialized))
    }

    @Test
    fun unknownOrMissingSelectionFallsBackToDefaults() {
        assertEquals(SignalCsvField.DEFAULTS, SignalCsvFormat.parseFields(null))
        assertEquals(SignalCsvField.DEFAULTS, SignalCsvFormat.parseFields(""))
        assertEquals(SignalCsvField.DEFAULTS, SignalCsvFormat.parseFields("gone,also_gone"))
        assertEquals(listOf(SignalCsvField.Pci), SignalCsvFormat.parseFields(" gone , pci "))
    }

    @Test
    fun fieldKeysAndHeadersAreUnique() {
        val entries = SignalCsvField.entries
        assertEquals(entries.size, entries.map { it.key }.toSet().size)
        assertEquals(entries.size, entries.map { it.header }.toSet().size)
        assertTrue(entries.none { it.key.contains(',') || it.header.contains(',') })
        assertTrue(SignalCsvField.DEFAULTS.isNotEmpty())
    }

    @Test
    fun intervalParsingAcceptsSecondsWithinRange() {
        assertEquals(500L, SignalCsvFormat.parseIntervalSeconds("0.5"))
        assertEquals(1_500L, SignalCsvFormat.parseIntervalSeconds("1,5"))
        assertEquals(2_000L, SignalCsvFormat.parseIntervalSeconds(" 2 "))
        assertEquals(100L, SignalCsvFormat.parseIntervalSeconds("0.1"))
        assertNull(SignalCsvFormat.parseIntervalSeconds("0.05"))
        assertNull(SignalCsvFormat.parseIntervalSeconds("0"))
        assertNull(SignalCsvFormat.parseIntervalSeconds("-1"))
        assertNull(SignalCsvFormat.parseIntervalSeconds("abc"))
        assertNull(SignalCsvFormat.parseIntervalSeconds("3601"))
        assertNull(SignalCsvFormat.parseIntervalSeconds("NaN"))
    }

    @Test
    fun storedIntervalOutsideRangeFallsBackToOneSecond() {
        assertEquals(1_000L, SignalCsvFormat.clampInterval(0))
        assertEquals(1_000L, SignalCsvFormat.clampInterval(99))
        assertEquals(5_000L, SignalCsvFormat.clampInterval(5_000))
        assertEquals(1_000L, SignalCsvFormat.DEFAULT_INTERVAL_MS)
        assertEquals(listOf(500L, 1_000L, 2_000L, 5_000L), SignalCsvFormat.INTERVAL_PRESETS_MS)
    }

    @Test
    fun intervalLabels() {
        assertEquals("0.5 s", SignalCsvFormat.intervalLabel(500))
        assertEquals("1 s", SignalCsvFormat.intervalLabel(1_000))
        assertEquals("2.25 s", SignalCsvFormat.intervalLabel(2_250))
    }

    @Test
    fun ticksStayOnTheGridAndSkipMissedSlots() {
        assertEquals(1_000L, SignalCsvFormat.nextTickDelay(10_000, 10_000, 1_000))
        assertEquals(990L, SignalCsvFormat.nextTickDelay(10_000, 10_010, 1_000))
        // Late by 2.3 slots: wait for the next slot instead of writing a burst.
        assertEquals(700L, SignalCsvFormat.nextTickDelay(10_000, 12_300, 1_000))
        assertEquals(500L, SignalCsvFormat.nextTickDelay(10_000, 10_000, 500))
        assertEquals(5L, SignalCsvFormat.nextTickDelay(10_000, 9_995, 1_000))
    }

    @Test
    fun rowWritesLocationRightAfterTheTimestamp() {
        val located = CsvLocation(31.2304123456, 121.4737, altitudeM = 12.34, accuracyM = 4.0, speedMps = 13.888)
        val row = SignalCsvFormat.rowLine("t", located, listOf(SignalCsvField.Rat), mapOf(SignalCsvField.Rat to "LTE"))
        assertEquals("t,31.2304123,121.4737,12.3,4,13.89,LTE", row)
        val partial = CsvLocation(-33.5, -70.25, accuracyM = 8.5)
        assertEquals(listOf("-33.5", "-70.25", "", "8.5", ""), SignalCsvFormat.locationCells(partial))
        assertEquals(List(5) { "" }, SignalCsvFormat.locationCells(null))
    }

    @Test
    fun onlyRecentAccurateFixesAreWritten() {
        assertEquals(CsvLocation(31.0, 121.0, 5.0, 10.0, 1.5),
            SignalCsvFormat.usableLocation(31.0, 121.0, 5.0, 10.0, 1.5, ageMs = 900))
        // Too old, too coarse, no accuracy, or impossible coordinates: the row stays unlocated.
        assertNull(SignalCsvFormat.usableLocation(31.0, 121.0, null, 10.0, null, ageMs = 10_001))
        assertNull(SignalCsvFormat.usableLocation(31.0, 121.0, null, 10.0, null, ageMs = -1))
        assertNull(SignalCsvFormat.usableLocation(31.0, 121.0, null, 150.0, null, ageMs = 0))
        assertNull(SignalCsvFormat.usableLocation(31.0, 121.0, null, null, null, ageMs = 0))
        assertNull(SignalCsvFormat.usableLocation(91.0, 121.0, null, 5.0, null, ageMs = 0))
        assertNull(SignalCsvFormat.usableLocation(Double.NaN, 121.0, null, 5.0, null, ageMs = 0))
        // Non-finite extras are dropped, not written.
        assertEquals(CsvLocation(1.0, 2.0, null, 3.0, null),
            SignalCsvFormat.usableLocation(1.0, 2.0, Double.NaN, 3.0, -1.0, ageMs = 0))
    }

    @Test
    fun defaultFieldsSurviveASaveAndReload() {
        assertEquals(
            SignalCsvField.DEFAULTS,
            SignalCsvFormat.parseFields(SignalCsvFormat.serializeFields(SignalCsvField.DEFAULTS)),
        )
    }
}
