package com.craxiom.networksurvey.ui.bandlock

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.preference.PreferenceManager
import com.craxiom.networksurvey.ui.rootdiag.DiagRecord
import com.craxiom.networksurvey.ui.rootdiag.RootDiagStatus
import com.craxiom.networksurvey.ui.rootdiag.RootDiagViewModel
import com.craxiom.networksurvey.ui.rootdiag.RootSignalState
import com.craxiom.networksurvey.ui.theme.NsTheme
import com.craxiom.networksurvey.util.ThemePref
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockingDetails
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "zh-rCN-w360dp-h880dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class BandLockLayoutTest {
    @Test
    fun radioSelectionsStayIndependentAndBusyActionsAreDisabled() {
        checkLayout()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h760dp-xhdpi")
    fun compactScreenKeepsTheSameControls() {
        checkLayout(width = 640, height = 1520, suffix = "-compact")
    }

    @Test
    fun unavailableSystemRadioInfoShowsFallbackDialog() {
        checkLayout(openRadioInfo = { false }, expectRadioInfoFallback = true)
    }

    private fun checkLayout(
        width: Int = 720,
        height: Int = 1760,
        suffix: String = "",
        openRadioInfo: (android.content.Context) -> Boolean = { true },
        expectRadioInfoFallback: Boolean = false,
    ) {
        val context = RuntimeEnvironment.getApplication()
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.edit().clear().commit()
        ThemePref.set(context, ThemePref.MODE_LIGHT)
        ThemePref.setSeed(context, ThemePref.SEED_GREEN)
        ThemePref.setMonet(context, false)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val state = MutableStateFlow(BandLockState(availability = LockAvailability.Ready))
        val qmi = MutableStateFlow(QmiLockState(availability = LockAvailability.Ready))
        val signal = MutableStateFlow(RootSignalState(
            status = RootDiagStatus.Running,
            records = listOf(DiagRecord(1, SystemClock.elapsedRealtime(), JSONObject()
                .put("type", "serving").put("rat", "NR").put("band", 78)
                .put("arfcn", 627264).put("pci", 472).put("seen_age_ms", 0))),
        ))
        val model = mock<BandLockViewModel>()
        val rootDiag = mock<RootDiagViewModel>()
        whenever(model.state).thenReturn(state)
        whenever(model.qmi).thenReturn(qmi)
        whenever(model.device).thenReturn("Samsung SM-S9370 · SM8750")
        whenever(rootDiag.signal).thenReturn(signal)
        var systemPageLaunches = 0
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(Dispatchers.Main.immediate)
        val recomposition = CoroutineScope(Dispatchers.Main.immediate + clock)
            .launch(start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val view = ComposeView(activity).apply {
            setParentCompositionContext(recomposer)
            setContent {
                NsTheme {
                    BandLockScreen(rootDiag, {}, model, openRadioInfo = {
                        systemPageLaunches++
                        openRadioInfo(it)
                    })
                }
            }
        }
        activity.setContentView(view)
        fun settle() = settle(activity, clock, width, height)
        fun capture(name: String) = capture(activity, name + suffix, width, height)
        fun root() = (view.getChildAt(0) as RootForTest).semanticsOwner.unmergedRootSemanticsNode
        fun click(label: String) {
            val node = checkNotNull(root().findLabel(label)) { "Missing control: $label" }
            assertTrue(checkNotNull(node.clickAction()) { "Missing action: $label" }.invoke())
            settle()
        }
        fun bandInput() = root().allNodes().firstNotNullOf {
            it.config.getOrNull(SemanticsProperties.EditableText)?.text
        }
        fun scrollUntil(label: String) {
            repeat(12) {
                if (root().findLabel(label) != null) return
                val scroll = root().allNodes().firstNotNullOfOrNull {
                    it.config.getOrNull(SemanticsActions.ScrollBy)?.action
                }
                checkNotNull(scroll) { "Missing scroll action for $label" }.invoke(0f, 350f)
                settle()
            }
            assertTrue("Missing control after scrolling: $label", root().findLabel(label) != null)
        }
        try {
            settle()
            assertTrue(checkNotNull(root().findLabel("应用锁定")).disabled())
            click("B1")
            click("B3")
            assertEquals("1,3", bandInput())
            assertFalse(checkNotNull(root().findLabel("应用锁定")).disabled())
            capture("lock-lte-light")
            click("5G · NR")
            assertEquals("", bandInput())
            click("n78")
            assertEquals("78", bandInput())
            capture("lock-nr-light")
            click("4G · LTE")
            assertEquals("1,3", bandInput())
            click("B1")
            assertEquals("3", bandInput())
            qmi.value = qmi.value.copy(busy = true)
            settle()
            assertTrue(checkNotNull(root().findLabel("B3")).disabled())
            assertTrue(checkNotNull(root().findLabel("应用锁定")).disabled())
            assertTrue(checkNotNull(root().findLabel("恢复频段")).disabled())
            qmi.value = qmi.value.copy(busy = false)
            settle()
            click("5G · NR")
            click("小区")
            assertTrue(root().allNodes().any {
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text ->
                    "627264" in text.text && "472" in text.text
                }
            })
            click("填入当前小区")
            assertEquals(
                listOf("78", "472", "627264"),
                root().allNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text }.toList(),
            )
            capture("lock-nr-cell-light")
            ThemePref.set(context, ThemePref.MODE_DARK)
            ThemePref.apply(context)
            settle()
            capture("lock-nr-cell-dark")
            ThemePref.setAmoled(context, true)
            settle()
            click("高级")
            capture("lock-advanced-amoled")
            assertEquals(0, systemPageLaunches)
            assertTrue(root().findLabel("打开手机信息") != null)
            qmi.value = qmi.value.copy(busy = true)
            settle()
            assertTrue(checkNotNull(root().findLabel("打开手机信息")).disabled())
            qmi.value = qmi.value.copy(busy = false)
            settle()
            click("打开手机信息")
            assertEquals(1, systemPageLaunches)
            if (expectRadioInfoFallback) {
                assertTrue(ShadowToast.getTextOfLatestToast().contains("系统未开放此手机信息页"))
            }
            scrollUntil("命令控制台")
            assertTrue(
                root().allNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text) }
                    .joinToString("\n"),
                root().findLabel("命令控制台") != null,
            )
            scrollUntil("执行记录")
            assertTrue(root().findLabel("执行记录") != null)
            capture("lock-advanced-log-amoled")
            assertTrue(
                "Browsing and editing must not probe or write the modem",
                mockingDetails(model).invocations.none {
                    it.method.name in setOf("checkPreferred", "runPreferred", "retryPendingWithDiag")
                },
            )
        } finally {
            view.disposeComposition()
            recomposer.cancel()
            recomposition.cancel()
            prefs.edit().clear().commit()
            ThemePref.apply(context)
            controller.pause().stop().destroy()
        }
    }

    private fun SemanticsNode.allNodes(): Sequence<SemanticsNode> =
        sequenceOf(this) + children.asSequence().flatMap { it.allNodes() }

    private fun SemanticsNode.findLabel(label: String): SemanticsNode? = allNodes().firstOrNull {
        it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label } ||
            label in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }

    private fun SemanticsNode.clickAction(): (() -> Boolean)? =
        config.getOrNull(SemanticsActions.OnClick)?.action ?: parent?.clickAction()

    private fun SemanticsNode.disabled(): Boolean =
        config.contains(SemanticsProperties.Disabled) || parent?.disabled() == true

    private fun settle(activity: ComponentActivity, clock: BroadcastFrameClock, width: Int, height: Int) {
        val decor = activity.window.decorView
        repeat(20) {
            Snapshot.sendApplyNotifications()
            decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            decor.layout(0, 0, width, height)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(24))
            clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000)
        }
        // Lazy layout can defer work until draw; finish that traversal before reading semantics.
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            decor.draw(Canvas(bitmap))
        } finally {
            bitmap.recycle()
        }
    }

    private fun capture(activity: ComponentActivity, name: String, width: Int, height: Int) {
        val directory = System.getProperty("ui.preview.output", "build/reports/band-lock-rendering")
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            activity.window.decorView.draw(Canvas(bitmap))
            val output = File(directory, "$name.png")
            checkNotNull(output.parentFile).mkdirs()
            output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }
}
