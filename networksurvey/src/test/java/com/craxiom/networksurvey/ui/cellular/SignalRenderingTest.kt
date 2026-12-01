package com.craxiom.networksurvey.ui.cellular

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.MutableLiveData
import androidx.preference.PreferenceManager
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.fragments.model.CellularViewModel
import com.craxiom.networksurvey.model.CellularProtocol
import com.craxiom.networksurvey.ui.bandlock.LockRadio
import com.craxiom.networksurvey.ui.bandlock.rememberBandLockServingCell
import com.craxiom.networksurvey.ui.common.collectAsStateWhenVisible
import com.craxiom.networksurvey.ui.rootdiag.DiagRecord
import com.craxiom.networksurvey.ui.rootdiag.RootDiagStatus
import com.craxiom.networksurvey.ui.rootdiag.RootSignalState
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
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "zh-rCN-w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class SignalRenderingTest {
    @Test
    fun lockFormSkipsUnchangedCellUpdatesAndSuspendsWhilePaused() {
        Fixture().use { ui ->
            var recordId = 0L
            fun reading(pci: Int, rat: String = "LTE"): RootSignalState {
                val now = SystemClock.elapsedRealtime()
                return RootSignalState(status = RootDiagStatus.Running, records = listOf(
                    DiagRecord(++recordId, now, JSONObject().put("type", "serving").put("rat", rat)
                        .put("pci", pci).put("arfcn", 1750).put("band", 3).put("seen_age_ms", 0)
                        .put("rsrp", -80 - recordId)),
                ))
            }
            val source = MutableStateFlow(reading(54))
            val radio = mutableStateOf(LockRadio.Lte)
            var renderedPci: Int? = null
            var compositions = 0
            ui.view.setContent {
                val serving by rememberBandLockServingCell(source, radio.value)
                SideEffect {
                    renderedPci = serving?.pci
                    compositions++
                }
                Text(serving?.pci.toString())
            }
            ui.settle()
            assertEquals(54, renderedPci)
            assertEquals(1, source.subscriptionCount.value)
            val initialCompositions = compositions
            repeat(5) {
                source.value = reading(54)
                ui.settle()
            }
            assertEquals(initialCompositions, compositions)

            source.value = reading(55)
            ui.settle()
            assertEquals(55, renderedPci)
            ui.controller.pause()
            ui.settle()
            assertEquals(0, source.subscriptionCount.value)
            source.value = reading(56)
            ui.settle()
            assertEquals(55, renderedPci)
            ui.controller.resume()
            ui.settle()
            assertEquals(56, renderedPci)

            radio.value = LockRadio.Nr
            ui.settle()
            assertEquals(null, renderedPci)
            source.value = reading(120, "NR")
            ui.settle()
            assertEquals(120, renderedPci)
        }
    }

    @Test
    fun retainedPageStopsCollectingUntilVisibleAndResumed() {
        Fixture().use { ui ->
            val source = MutableStateFlow(0)
            val visible = mutableStateOf(true)
            var rendered = -1
            var compositions = 0
            ui.view.setContent {
                val value by source.collectAsStateWhenVisible(visible.value)
                SideEffect {
                    rendered = value
                    compositions++
                }
                Text(value.toString())
            }
            ui.settle()
            assertEquals(1, source.subscriptionCount.value)
            source.value = 1
            ui.settle()
            assertEquals(1, rendered)

            visible.value = false
            ui.settle()
            val hiddenCompositions = compositions
            assertEquals(0, source.subscriptionCount.value)
            repeat(20) { source.value = it + 2 }
            ui.settle()
            assertEquals(1, rendered)
            assertEquals(hiddenCompositions, compositions)

            visible.value = true
            ui.settle()
            assertEquals(21, rendered)
            assertEquals(1, source.subscriptionCount.value)

            ui.controller.pause()
            ui.settle()
            assertEquals(0, source.subscriptionCount.value)
            source.value = 22
            ui.settle()
            assertEquals(21, rendered)
            ui.controller.resume()
            ui.settle()
            assertEquals(22, rendered)
        }
    }

    @Test
    fun hiddenAndroidFallbackRendersNothingAndRestoresItsScrollAndLatestReading() {
        Fixture().use { ui ->
            val cells = CellularViewModel().apply {
                setServingCellProtocol(CellularProtocol.LTE)
                setCarrier("Test operator")
                setMcc("460")
                setMnc("11")
                setPci("54")
                setChannelNumber("1750")
                setSignalOne(-85)
                setSignalTwo(-10)
                setSignalThree(15)
            }
            val history = MutableStateFlow(CellularSignalHistory())
            val chart = mock<CellularChartViewModel>()
            whenever(chart.history).thenReturn(history)
            val visible = MutableLiveData(false)
            CellularDetailsCompose.setContent(ui.view, cells, chart, Runnable {}, null, visible)
            ui.settle()
            assertFalse(ui.hasText("Test operator"))
            assertEquals(0, history.subscriptionCount.value)

            visible.value = true
            ui.settle()
            assertTrue(ui.hasText("Test operator"))
            assertTrue(ui.hasText("-85 dBm"))
            assertFalse(ui.hasText(ui.activity.getString(R.string.cellular_trend)))
            assertEquals("Offscreen charts must not subscribe during the first layout", 0, history.subscriptionCount.value)
            ui.capture("android-signal-light")

            val scroll = ui.nodes().first { it.config.getOrNull(SemanticsActions.ScrollBy) != null }
            assertTrue(checkNotNull(scroll.config.getOrNull(SemanticsActions.ScrollBy)?.action).invoke(0f, 400f))
            ui.settle()
            val position = ui.scrollPosition()
            assertTrue(position > 0f)
            visible.value = false
            ui.settle()
            cells.setSignalOne(-92)
            history.value = CellularSignalHistory("RSRP", listOf(CellularSignalSample(SystemClock.elapsedRealtime(), -92)))
            ui.settle()
            assertTrue(ui.nodes().none { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null })
            assertEquals(0, history.subscriptionCount.value)
            assertEquals(-92, cells.signalOne.value)

            visible.value = true
            ui.settle()
            assertEquals(position, ui.scrollPosition(), 0.01f)
            val restoredScroll = ui.nodes().first { it.config.getOrNull(SemanticsActions.ScrollBy) != null }
            assertTrue(checkNotNull(restoredScroll.config.getOrNull(SemanticsActions.ScrollBy)?.action).invoke(0f, -10_000f))
            ui.settle()
            assertTrue(ui.hasText("-92 dBm"))
            ThemePref.set(ui.activity, ThemePref.MODE_DARK)
            ThemePref.apply(ui.activity)
            ui.settle()
            ui.capture("android-signal-dark")
        }
    }

    private class Fixture : AutoCloseable {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        private val clock = BroadcastFrameClock()
        private val recomposer = Recomposer(Dispatchers.Main.immediate)
        private val job = CoroutineScope(Dispatchers.Main.immediate + clock)
            .launch(start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val view = ComposeView(activity).apply { setParentCompositionContext(recomposer) }

        init {
            PreferenceManager.getDefaultSharedPreferences(activity).edit().clear().commit()
            ThemePref.set(activity, ThemePref.MODE_LIGHT)
            ThemePref.apply(activity)
            activity.setContentView(view)
        }

        fun settle() {
            val decor = activity.window.decorView
            repeat(20) {
                Snapshot.sendApplyNotifications()
                decor.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY))
                decor.layout(0, 0, 720, 1280)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(24))
                clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000)
            }
        }

        fun nodes(): Sequence<SemanticsNode> {
            fun SemanticsNode.walk(): Sequence<SemanticsNode> =
                sequenceOf(this) + children.asSequence().flatMap { it.walk() }
            return (view.getChildAt(0) as RootForTest).semanticsOwner.unmergedRootSemanticsNode.walk()
        }

        fun hasText(text: String) = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
        }

        fun scrollPosition() = nodes().firstNotNullOf {
            it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
        }.value()

        fun capture(name: String) {
            val bitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
            try {
                activity.window.decorView.draw(Canvas(bitmap))
                val file = File("build/reports/signal-rendering/$name.png")
                checkNotNull(file.parentFile).mkdirs()
                file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bitmap.recycle()
            }
        }

        override fun close() {
            view.disposeComposition()
            recomposer.cancel()
            job.cancel()
            PreferenceManager.getDefaultSharedPreferences(activity).edit().clear().commit()
            ThemePref.apply(activity)
            controller.pause().stop().destroy()
        }
    }
}
