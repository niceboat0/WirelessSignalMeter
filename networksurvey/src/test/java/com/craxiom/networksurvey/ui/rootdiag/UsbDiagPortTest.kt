package com.craxiom.networksurvey.ui.rootdiag

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbDiagPortTest {
    private fun report(config: String, state: String, uid: Int = 0, persist: String = "mtp,adb") =
        "uid=$uid\nconfig=$config\npersist=$persist\nstate=$state\nhardware=qcom\nplatform=kalama\nsoc=QTI\ndevdiag=0\n"

    @Test
    fun parsesProbeReport() {
        val probe = UsbDiagPort.parse(
            "noise line\nuid=0\nconfig=mtp,adb\npersist=mtp,adb\nstate=mtp,adb\n" +
                "hardware=qcom\nplatform=kalama\nsoc=QTI\ndevdiag=1\n",
        )
        assertEquals(0, probe.uid)
        assertTrue(probe.rooted)
        assertEquals("mtp,adb", probe.config)
        assertEquals("mtp,adb", probe.persistConfig)
        assertEquals("kalama", probe.platform)
        assertTrue(probe.devDiag)
        assertFalse(probe.diagActive)
        assertFalse(UsbDiagPort.parse("").rooted)
        assertFalse(UsbDiagPort.parse("uid=2000").rooted)
    }

    @Test
    fun detectsDiagFunction() {
        assertTrue(UsbDiagPort.hasDiag(UsbDiagPort.PRIMARY_CONFIG))
        assertTrue(UsbDiagPort.hasDiag("adb,diag"))
        assertTrue(UsbDiagPort.hasDiag("diag_mdm,adb"))
        assertFalse(UsbDiagPort.hasDiag("mtp,adb"))
        assertFalse(UsbDiagPort.hasDiag("diagnostics,adb"))
        assertFalse(UsbDiagPort.hasDiag(""))
        assertTrue(UsbDiagPort.sameFunctions("diag,adb", "adb,diag"))
        assertFalse(UsbDiagPort.sameFunctions("", ""))
    }

    @Test
    fun onlyPlainConfigsReachTheShell() {
        assertTrue(UsbDiagPort.isSafeConfig(UsbDiagPort.PRIMARY_CONFIG))
        assertTrue(UsbDiagPort.isSafeConfig("none"))
        assertFalse(UsbDiagPort.isSafeConfig("adb'; reboot; '"))
        assertFalse(UsbDiagPort.isSafeConfig("adb,"))
        assertFalse(UsbDiagPort.isSafeConfig(""))
        assertFalse(UsbDiagPort.isSafeConfig("mtp adb"))
    }

    @Test
    fun restoreTargetSkipsDiagAndUnsafeValues() {
        assertEquals("mtp,adb", UsbDiagPort.restoreTarget("mtp,adb", "adb"))
        assertEquals("adb", UsbDiagPort.restoreTarget(UsbDiagPort.PRIMARY_CONFIG, "adb"))
        assertEquals("mtp", UsbDiagPort.restoreTarget("diag,adb", "mtp"))
        assertEquals("none", UsbDiagPort.restoreTarget("none", "adb"))
        assertEquals(UsbDiagPort.DEFAULT_RESTORE_CONFIG, UsbDiagPort.restoreTarget("diag,adb", "diag,adb"))
        assertEquals(UsbDiagPort.DEFAULT_RESTORE_CONFIG, UsbDiagPort.restoreTarget(null, ""))
        assertEquals(UsbDiagPort.DEFAULT_RESTORE_CONFIG, UsbDiagPort.restoreTarget("x;y", null))
    }

    @Test
    fun recognisesQualcommSignals() {
        val blank = UsbDiagProbe(0, "adb", "adb", "adb")
        assertFalse(UsbDiagPort.isQualcomm(blank))
        assertTrue(UsbDiagPort.isQualcomm(blank, "QTI"))
        assertTrue(UsbDiagPort.isQualcomm(blank.copy(socManufacturer = "Qualcomm")))
        assertTrue(UsbDiagPort.isQualcomm(blank.copy(hardware = "qcom")))
        assertTrue(UsbDiagPort.isQualcomm(blank.copy(platform = "sm8550")))
        assertTrue(UsbDiagPort.isQualcomm(blank.copy(platform = "lahaina")))
        assertTrue(UsbDiagPort.isQualcomm(blank.copy(devDiag = true)))
        assertFalse(UsbDiagPort.isQualcomm(blank.copy(platform = "mt6895", hardware = "mt6895", socManufacturer = "Mediatek")))
        assertFalse(UsbDiagPort.isQualcomm(blank.copy(platform = "smdk4x12")))
        assertFalse(UsbDiagPort.isQualcomm(blank.copy(platform = "exynos2100")))
    }

    @Test
    fun switchScriptSetsAndWaitsForState() {
        val enable = UsbDiagPort.switchScript(UsbDiagPort.PRIMARY_CONFIG, enable = true)
        assertTrue(enable.contains("setprop sys.usb.config 'diag,serial_cdev,rmnet,adb'"))
        assertTrue(enable.contains("getprop sys.usb.state"))
        assertTrue(enable.contains("*,diag,*"))
        assertTrue(enable.contains("echo \"state=\$(getprop sys.usb.state)\""))
        val disable = UsbDiagPort.switchScript("mtp,adb", enable = false)
        assertTrue(disable.contains("setprop sys.usb.config 'mtp,adb'"))
        assertTrue(disable.contains("[ \"\$s\" = 'mtp,adb' ] && break"))
        assertTrue(UsbDiagPort.probeScript().contains("getprop persist.sys.usb.config"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun switchScriptRejectsUnsafeConfig() {
        UsbDiagPort.switchScript("adb'; reboot", enable = true)
    }

    @Test
    fun appliedChecksTheBoundState() {
        val on = UsbDiagPort.parse(report(UsbDiagPort.PRIMARY_CONFIG, UsbDiagPort.PRIMARY_CONFIG))
        assertTrue(UsbDiagPort.enableApplied(on))
        assertFalse(UsbDiagPort.disableApplied(on))
        val ignored = UsbDiagPort.parse(report(UsbDiagPort.PRIMARY_CONFIG, "mtp,adb"))
        assertFalse(UsbDiagPort.enableApplied(ignored))
        val off = UsbDiagPort.parse(report("mtp,adb", "mtp,adb"))
        assertTrue(UsbDiagPort.disableApplied(off))
        assertFalse(UsbDiagPort.disableApplied(UsbDiagPort.parse(report("adb", ""))))
    }

    @Test
    fun holdIsScopedToOneBoot() {
        assertTrue(UsbDiagPort.sameBoot(12, 12, 0, 0))
        assertFalse(UsbDiagPort.sameBoot(12, 13, 1_000, 1_000))
        assertTrue(UsbDiagPort.sameBoot(-1, -1, 1_000_000, 1_060_000))
        assertFalse(UsbDiagPort.sameBoot(-1, -1, 1_000_000, 2_000_000))
        assertFalse(UsbDiagPort.sameBoot(-1, 5, 0, 1_000))
    }

    private class FakeExecutor(private val outputs: List<RootScriptOutput?>) : RootScriptExecutor {
        val scripts = mutableListOf<String>()
        override suspend fun run(script: String, timeoutMs: Long): RootScriptOutput? {
            scripts += script
            return outputs.getOrNull(scripts.size - 1)
        }
    }

    @Test
    fun xiaomi14UsesOneSessionAndTemporaryConfig() = runBlocking<Unit> {
        assertTrue(UsbDiagPort.isXiaomi14("Xiaomi", "houji"))
        assertFalse(UsbDiagPort.isXiaomi14("Xiaomi", "fuxi"))
        assertFalse(UsbDiagPort.isXiaomi14("other", "houji"))
        val config = UsbDiagPort.XIAOMI_CONFIG
        val fake = FakeExecutor(listOf(RootScriptOutput(0, report(config, config)),
            RootScriptOutput(0, report("mtp,adb", "mtp,adb"))))
        val controller = UsbDiagPortController(fake, true)
        assertTrue(controller.enable("mtp,adb") is UsbDiagSwitch.Applied)
        val script = fake.scripts.single()
        assertTrue(script.contains("for target in $config ${UsbDiagPort.PRIMARY_CONFIG} diag,adb"))
        assertTrue(script.contains("-ge 5"))
        assertTrue(script.contains("setprop sys.usb.config 'mtp,adb'"))
        assertTrue(controller.disable("mtp,adb") is UsbDiagSwitch.Applied)
        assertTrue(fake.scripts.none { it.contains("setprop persist.") })
    }

    @Test
    fun xiaomiTransientBindingIsNotSuccess() = runBlocking<Unit> {
        val stale = report("diag,adb", "mtp,adb")
        assertFalse(UsbDiagPort.parse(stale).diagActive)
        val fake = FakeExecutor(listOf(RootScriptOutput(2, stale)))
        assertTrue(UsbDiagPortController(fake, true).enable("adb") is UsbDiagSwitch.NotApplied)
        assertEquals(1, fake.scripts.size)
    }

    @Test
    fun xiaomiTimeoutAttemptsRestore() = runBlocking<Unit> {
        val fake = FakeExecutor(listOf(RootScriptOutput(null, ""), RootScriptOutput(0, report("adb", "adb"))))
        assertTrue(UsbDiagPortController(fake, true).enable("adb") is UsbDiagSwitch.NotApplied)
        assertTrue(fake.scripts.last().contains("setprop sys.usb.config 'adb'"))
    }

    @Test
    fun enableUsesPrimaryConfigWhenItBinds() = runBlocking<Unit> {
        val fake = FakeExecutor(listOf(RootScriptOutput(0, report(UsbDiagPort.PRIMARY_CONFIG, UsbDiagPort.PRIMARY_CONFIG))))
        val result = UsbDiagPortController(fake).enable("mtp,adb")
        assertTrue(result is UsbDiagSwitch.Applied)
        assertEquals(UsbDiagPort.PRIMARY_CONFIG, (result as UsbDiagSwitch.Applied).config)
        assertEquals(1, fake.scripts.size)
    }

    @Test
    fun enableFallsBackToDiagAdb() = runBlocking<Unit> {
        val fake = FakeExecutor(listOf(
            RootScriptOutput(0, report(UsbDiagPort.PRIMARY_CONFIG, "mtp,adb")),
            RootScriptOutput(0, report(UsbDiagPort.FALLBACK_CONFIG, "diag,adb")),
        ))
        val result = UsbDiagPortController(fake).enable("mtp,adb")
        assertEquals(UsbDiagPort.FALLBACK_CONFIG, (result as UsbDiagSwitch.Applied).config)
        assertTrue(fake.scripts[1].contains("setprop sys.usb.config 'diag,adb'"))
    }

    @Test
    fun enableRestoresPreviousConfigWhenNothingBinds() = runBlocking<Unit> {
        val fake = FakeExecutor(listOf(
            RootScriptOutput(0, report(UsbDiagPort.PRIMARY_CONFIG, "mtp,adb")),
            RootScriptOutput(0, report(UsbDiagPort.FALLBACK_CONFIG, "mtp,adb")),
            RootScriptOutput(0, report("mtp,adb", "mtp,adb")),
        ))
        val result = UsbDiagPortController(fake).enable("mtp,adb")
        assertTrue(result is UsbDiagSwitch.NotApplied)
        assertEquals(3, fake.scripts.size)
        assertTrue(fake.scripts[2].contains("setprop sys.usb.config 'mtp,adb'"))
    }

    @Test
    fun enableReportsMissingOrDeniedRoot() = runBlocking<Unit> {
        assertEquals(UsbDiagSwitch.NoRoot, UsbDiagPortController(FakeExecutor(listOf(null))).enable("adb"))
        assertEquals(UsbDiagSwitch.NoRoot,
            UsbDiagPortController(FakeExecutor(listOf(RootScriptOutput(1, "uid=2000\n")))).enable("adb"))
        assertEquals(UsbDiagSwitch.NoRoot,
            UsbDiagPortController(FakeExecutor(listOf(RootScriptOutput(1, "")))).enable("adb"))
    }

    @Test
    fun disableRestoresSavedConfig() = runBlocking<Unit> {
        val fake = FakeExecutor(listOf(RootScriptOutput(0, report("mtp,adb", "mtp,adb"))))
        val result = UsbDiagPortController(fake).disable("mtp,adb")
        assertEquals("mtp,adb", (result as UsbDiagSwitch.Applied).config)
        val stuck = UsbDiagPortController(FakeExecutor(listOf(RootScriptOutput(0, report("adb", "diag,adb")))))
            .disable("adb")
        assertTrue(stuck is UsbDiagSwitch.NotApplied)
    }
}
