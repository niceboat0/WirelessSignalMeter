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
        assertFalse(probe.gadgetDiagBound)
        val gadget = UsbDiagPort.parse(report("mtp,adb", "mtp,adb") + "cfs=ffs.diag,ffs.adb\nudc=a600000.dwc3\n")
        assertTrue(gadget.gadgetDiagBound)
        assertTrue(gadget.diagActive)
        assertFalse(UsbDiagPort.parse(report("mtp,adb", "mtp,adb") + "cfs=ffs.diag,ffs.adb\nudc=\n").diagActive)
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
        assertTrue(UsbDiagPort.hasGadgetDiag("ffs.mtp,ffs.diag,ffs.adb"))
        assertTrue(UsbDiagPort.hasGadgetDiag("diag.diag"))
        assertFalse(UsbDiagPort.hasGadgetDiag("ffs.mtp,ffs.adb"))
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
    fun appliedChecksTheBoundState() {
        val on = UsbDiagPort.parse(report(UsbDiagPort.PRIMARY_CONFIG, UsbDiagPort.PRIMARY_CONFIG))
        assertTrue(UsbDiagPort.enableApplied(on))
        assertFalse(UsbDiagPort.disableApplied(on))
        val ignored = UsbDiagPort.parse(report(UsbDiagPort.PRIMARY_CONFIG, "mtp,adb"))
        assertFalse(UsbDiagPort.enableApplied(ignored))
        val off = UsbDiagPort.parse(report("mtp,adb", "mtp,adb"))
        assertTrue(UsbDiagPort.disableApplied(off))
        assertFalse(UsbDiagPort.disableApplied(UsbDiagPort.parse(report("adb", ""))))
        assertFalse(UsbDiagPort.disableApplied(UsbDiagPort.parse(report("mtp,adb", "mtp,adb") + "cfs=ffs.diag\nudc=x\n")))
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
    fun xiaomi14RunsEveryCandidateInOneRootSession() = runBlocking<Unit> {
        assertTrue(UsbDiagPort.isXiaomi14("Xiaomi", "houji"))
        assertFalse(UsbDiagPort.isXiaomi14("Xiaomi", "fuxi"))
        assertFalse(UsbDiagPort.isXiaomi14("other", "houji"))
        val config = UsbDiagPort.XIAOMI_CONFIG
        val fake = FakeExecutor(listOf(RootScriptOutput(0, "applied=$config\n" + report(config, config)),
            RootScriptOutput(0, report("mtp,adb", "mtp,adb"))))
        val controller = UsbDiagPortController(fake, true)
        val result = controller.enable("mtp,adb")
        assertEquals(config, (result as UsbDiagSwitch.Applied).config)
        val script = fake.scripts.single()
        assertTrue(script.contains("for target in $config ${UsbDiagPort.PRIMARY_CONFIG} diag,adb; do"))
        assertTrue(script.contains("-lt ${UsbDiagPort.WATCH_SECONDS} ]"))
        assertTrue(script.contains("setprop sys.usb.config 'mtp,adb'"))
        assertTrue(controller.disable("mtp,adb") is UsbDiagSwitch.Applied)
        assertEquals(2, fake.scripts.size)
        assertTrue(fake.scripts.none { it.contains("setprop persist.") })
    }

    @Test
    fun otherDevicesKeepPersistentConfigAndTheirCandidates() = runBlocking<Unit> {
        val fake = FakeExecutor(listOf(RootScriptOutput(0, report(UsbDiagPort.PRIMARY_CONFIG, UsbDiagPort.PRIMARY_CONFIG))))
        val result = UsbDiagPortController(fake).enable("mtp,adb", "mtp,adb")
        assertEquals(UsbDiagPort.PRIMARY_CONFIG, (result as UsbDiagSwitch.Applied).config)
        val script = fake.scripts.single()
        assertTrue(script.contains("for target in ${UsbDiagPort.PRIMARY_CONFIG} diag,adb; do"))
        assertTrue(script.contains("setprop persist.sys.usb.config \"\$target\""))
        assertTrue(script.contains("setprop persist.sys.usb.config 'mtp,adb'"))
    }

    @Test
    fun diagThatDisappearsIsNotReportedAsOpen() = runBlocking<Unit> {
        // Exit 0 but the final report no longer shows diag: not open.
        val fake = FakeExecutor(listOf(RootScriptOutput(0, report(UsbDiagPort.PRIMARY_CONFIG, "mtp,adb"))))
        assertTrue(UsbDiagPortController(fake).enable("mtp,adb") is UsbDiagSwitch.NotApplied)
        assertEquals(1, fake.scripts.size)
    }

    @Test
    fun notAppliedRestoresInsideTheSameSession() = runBlocking<Unit> {
        val fake = FakeExecutor(listOf(RootScriptOutput(UsbDiagPort.EXIT_NOT_APPLIED,
            "try=diag,adb\nnever=diag,adb\nrestored=1\n" + report("mtp,adb", "mtp,adb"))))
        val controller = UsbDiagPortController(fake, true)
        assertTrue(controller.enable("mtp,adb") is UsbDiagSwitch.NotApplied)
        assertEquals(1, fake.scripts.size)
        assertEquals(listOf("try=diag,adb", "never=diag,adb", "restored=1"), controller.lastTrace?.events)
    }

    @Test
    fun systemRewriteIsReportedAndLeftAlone() = runBlocking<Unit> {
        val out = "try=${UsbDiagPort.XIAOMI_CONFIG}\nseen=${UsbDiagPort.XIAOMI_CONFIG}@1\n" +
            "lost=${UsbDiagPort.XIAOMI_CONFIG}@3\nrewritten=mtp,adb\n" + report("mtp,adb", "mtp,adb")
        val fake = FakeExecutor(listOf(RootScriptOutput(UsbDiagPort.EXIT_REVERTED, out)))
        val result = UsbDiagPortController(fake, true).enable("mtp,adb")
        assertEquals("mtp,adb", (result as UsbDiagSwitch.Reverted).rewrittenTo)
        assertEquals(1, fake.scripts.size)
        val script = fake.scripts.single()
        // The rewrite exits before the script would touch sys.usb.config again.
        assertTrue(script.indexOf("exit ${UsbDiagPort.EXIT_REVERTED}") < script.indexOf("setprop sys.usb.config 'mtp,adb'"))
    }

    @Test
    fun timeoutAttemptsRestoreInASecondSession() = runBlocking<Unit> {
        val fake = FakeExecutor(listOf(RootScriptOutput(null, ""), RootScriptOutput(0, report("adb", "adb"))))
        assertTrue(UsbDiagPortController(fake, true).enable("adb") is UsbDiagSwitch.NotApplied)
        assertEquals(2, fake.scripts.size)
        assertTrue(fake.scripts.last().contains("setprop sys.usb.config 'adb'"))
    }

    @Test
    fun configfsFallbackCountsWhenTheGadgetBindsDiag() = runBlocking<Unit> {
        val out = "cfs_try=1\ncfs_applied=1\n" + report("mtp,adb", "mtp,adb") +
            "cfs=ffs.diag,ffs.adb\nudc=a600000.dwc3\ncfs_fallback=1\n"
        val fake = FakeExecutor(listOf(RootScriptOutput(UsbDiagPort.EXIT_APPLIED_CONFIGFS, out)))
        val result = UsbDiagPortController(fake, true).enable("mtp,adb")
        assertEquals("ffs.diag,ffs.adb", (result as UsbDiagSwitch.Applied).config)
        assertTrue(result.probe.configfsFallback)
        assertTrue(result.probe.diagActive)
    }

    @Test
    fun enableScriptGuardsTheConfigfsFallback() {
        val script = UsbDiagPort.enableScript(UsbDiagPort.enableCandidates, "mtp,adb", persist = false)
        assertTrue(script.contains("[ \"\$(getprop vendor.usb.use_gadget_hal)\" = 1 ] && [ -d \"\$G/functions/ffs.diag\" ] && [ ! -f ${UsbDiagPort.CFS_BACKUP} ]"))
        assertTrue(script.contains("} > ${UsbDiagPort.CFS_BACKUP}"))
        assertTrue(script.contains("echo 0x05C6 > \"\$G/idVendor\"; echo 0x901D > \"\$G/idProduct\""))
        assertTrue(script.contains("G=/proc/1/root/config/usb_gadget/g1"))
        assertFalse(UsbDiagPort.enableScript(UsbDiagPort.enableCandidates, "mtp,adb", false, configfsFallback = false)
            .contains("cfs_try=1"))
        val disable = UsbDiagPort.disableScript("mtp,adb")
        assertTrue(disable.contains("if [ -f ${UsbDiagPort.CFS_BACKUP} ]; then"))
        assertTrue(disable.contains("cfs_restore"))
        assertTrue(disable.contains("setprop sys.usb.config 'mtp,adb'"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun enableScriptRejectsUnsafeCandidate() {
        UsbDiagPort.enableScript(listOf("adb'; reboot"), "adb", persist = false)
    }

    @Test(expected = IllegalArgumentException::class)
    fun enableScriptRejectsDiagRestore() {
        UsbDiagPort.enableScript(UsbDiagPort.enableCandidates, "diag,adb", persist = false)
    }

    @Test(expected = IllegalArgumentException::class)
    fun disableScriptRejectsUnsafeConfig() {
        UsbDiagPort.disableScript("adb'; reboot")
    }

    @Test
    fun traceKeepsEventsTimelineAndProperties() {
        val trace = UsbDiagPort.trace(
            "env_vendor.usb.use_gadget_hal=1\nenv_sys.usb.configfs=2\ntl=start|mtp,adb|mtp,adb|ffs.mtp,ffs.adb|a600000.dwc3\n" +
                "try=diag,adb\nseen=diag,adb@2\ntl=diag,adb#2|diag,adb|diag,adb|ffs.diag,ffs.adb|a600000.dwc3\n" +
                "lost=diag,adb@4\nrewritten=mtp,adb\nuid=0\nstate=mtp,adb\n",
            UsbDiagPort.EXIT_REVERTED,
        )
        assertEquals(UsbDiagPort.EXIT_REVERTED, trace.exitCode)
        assertEquals(listOf("try=diag,adb", "seen=diag,adb@2", "lost=diag,adb@4", "rewritten=mtp,adb"), trace.events)
        assertEquals(2, trace.timeline.size)
        assertEquals("1", trace.env["vendor.usb.use_gadget_hal"])
        assertEquals("mtp,adb", trace.rewrittenTo)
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
