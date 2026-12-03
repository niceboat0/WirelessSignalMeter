package com.craxiom.networksurvey.ui.main

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.platform.ComposeView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentFactory
import com.craxiom.networksurvey.fragments.MainCellularFragment
import com.craxiom.networksurvey.R
import com.craxiom.networksurvey.services.NetworkSurveyService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 31, 33, 34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class SignalCellularHostTest {
    @Test
    fun firstFrameWaitsForTheFragmentAndAppliesTheLatestPresentation() {
        Fixture().use { ui ->
            val visible = mutableStateOf(false)
            val connection = object : NestedScrollConnection {}
            val changes = mutableListOf<MainCellularFragment?>()
            ui.view.setContent {
                SignalCellularHost(visible.value, connection, changes::add)
            }
            ui.frame()
            assertTrue("The initial update must tolerate an uncommitted fragment", changes.isEmpty())
            visible.value = true
            ui.settle()
            val fragment = changes.single()
            assertNotNull(fragment)
            assertSame(connection, fragment!!.topBarScroll.connection)
            assertEquals(true, fragment.detailsVisible.value)
            assertSame(fragment, ui.manager.fragments.single())
        }
    }

    @Test
    fun disposingBeforeCommitDoesNotPublishOrLeaveAFragmentBehind() {
        Fixture().use { ui ->
            val changes = mutableListOf<MainCellularFragment?>()
            ui.view.setContent {
                SignalCellularHost(true, object : NestedScrollConnection {}, changes::add)
            }
            ui.frame()
            ui.removeContent()
            ui.settle()
            assertTrue(changes.isEmpty())
            assertTrue(ui.manager.fragments.isEmpty())
        }
    }

    @Test
    fun releasingAnOutgoingPageDoesNotRemoveTheIncomingPagesFragment() {
        Fixture().use { ui ->
            val oldVisible = mutableStateOf(true)
            val newVisible = mutableStateOf(false)
            val connection = object : NestedScrollConnection {}
            val oldChanges = mutableListOf<MainCellularFragment?>()
            val newChanges = mutableListOf<MainCellularFragment?>()
            ui.view.setContent {
                Box {
                    if (oldVisible.value) key("old") {
                        SignalCellularHost(true, connection, oldChanges::add)
                    }
                    if (newVisible.value) key("new") {
                        SignalCellularHost(true, connection, newChanges::add)
                    }
                }
            }
            ui.settle()
            val old = checkNotNull(oldChanges.last())
            newVisible.value = true
            ui.settle()
            val incoming = checkNotNull(newChanges.last())
            assertEquals(2, ui.manager.fragments.size)
            assertTrue(old.id != incoming.id)
            oldVisible.value = false
            ui.settle()
            assertNull(oldChanges.last())
            assertNull(old.topBarScroll.connection)
            assertEquals(false, old.detailsVisible.value)
            assertSame(incoming, ui.manager.fragments.single())
            assertSame(connection, incoming.topBarScroll.connection)
            assertTrue(incoming.isAdded)
        }
    }

    @Test
    fun destroyedViewDisconnectsAndRecreatedViewReconnects() {
        Fixture().use { ui ->
            val connection = object : NestedScrollConnection {}
            val changes = mutableListOf<MainCellularFragment?>()
            ui.view.setContent {
                SignalCellularHost(true, connection, changes::add)
            }
            ui.settle()
            val fragment = checkNotNull(changes.last())
            var simCallbacks = 0
            fragment.setSimSwitchCallback { _, _, _ -> simCallbacks++ }
            assertEquals(1, simCallbacks)
            ui.manager.beginTransaction().detach(fragment).commitNow()
            assertNull(changes.last())
            assertNull(fragment.topBarScroll.connection)
            assertEquals(false, fragment.detailsVisible.value)
            fragment.switchToNextSim()
            assertEquals(1, simCallbacks)
            ui.manager.beginTransaction().attach(fragment).commitNow()
            assertSame(fragment, changes.last())
            assertSame(connection, fragment.topBarScroll.connection)
            assertEquals(true, fragment.detailsVisible.value)
            ui.removeContent()
            ui.settle()
            assertNull(changes.last())
            assertFalse(fragment.isAdded)
        }
    }

    @Test
    fun savedActivityStateRestoresIntoANewNativeContainer() {
        val state = Bundle()
        var containerId = 0
        Fixture().use { ui ->
            var fragment: MainCellularFragment? = null
            ui.showRestorableHost { fragment = it }
            ui.settle()
            containerId = checkNotNull(fragment).id
            ui.controller.saveInstanceState(state)
        }
        Fixture(state).use { ui ->
            var fragment: MainCellularFragment? = null
            ui.showRestorableHost { fragment = it }
            ui.settle()
            assertNotNull(fragment)
            assertEquals(containerId, fragment!!.id)
            assertTrue(checkNotNull(fragment!!.view).isAttachedToWindow)
            assertSame(fragment, ui.manager.fragments.single())
        }
    }

    @Test
    fun realCellularDetailsInitializeAndKeepTheirModelWhenHidden() {
        Fixture(realDetails = true).use { ui ->
            val visible = mutableStateOf(true)
            val connection = object : NestedScrollConnection {}
            var fragment: MainCellularFragment? = null
            ui.view.setContent {
                SignalCellularHost(visible.value, connection) { fragment = it }
            }
            ui.settle()
            val cellular = checkNotNull(fragment)
            val model = cellular.cellularModel.value
            assertNotNull(model)
            assertSame(connection, cellular.topBarScroll.connection)
            visible.value = false
            ui.settle()
            assertEquals(false, cellular.detailsVisible.value)
            assertSame(model, cellular.cellularModel.value)
            visible.value = true
            ui.settle()
            assertEquals(true, cellular.detailsVisible.value)
            assertSame(model, cellular.cellularModel.value)
        }
    }

    /** Use the real fragment lifecycle without starting its nested signal UI or services. */
    class HostFragment : MainCellularFragment() {
        override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
            FrameLayout(inflater.context)

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) = Unit

        override fun startAndBindToService() = Unit
    }

    private class Fixture(savedState: Bundle? = null, realDetails: Boolean = false) : AutoCloseable {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).apply {
            if (savedState == null) setup() else setup(savedState)
        }.visible()
        val activity = controller.get()
        val manager = activity.supportFragmentManager
        private val clock = BroadcastFrameClock()
        private val recomposer = Recomposer(Dispatchers.Main.immediate)
        private val job = CoroutineScope(Dispatchers.Main.immediate + clock)
            .launch(start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val view = ComposeView(activity).apply {
            id = R.id.cellular_fragment_container_view
            setParentCompositionContext(recomposer)
        }

        init {
            shadowOf(activity.application).declareComponentUnbindable(
                ComponentName(activity, NetworkSurveyService::class.java),
            )
            manager.fragmentFactory = object : FragmentFactory() {
                override fun instantiate(classLoader: ClassLoader, className: String): Fragment =
                    if (className == MainCellularFragment::class.java.name) {
                        if (realDetails) MainCellularFragment() else HostFragment()
                    }
                    else super.instantiate(classLoader, className)
            }
            activity.setContentView(view)
        }

        fun showRestorableHost(onChanged: (MainCellularFragment?) -> Unit) {
            view.setContent {
                SignalCellularHost(true, object : NestedScrollConnection {}, onChanged)
            }
        }

        fun frame() {
            Snapshot.sendApplyNotifications()
            activity.window.decorView.apply {
                measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY))
                layout(0, 0, 720, 1280)
            }
        }

        fun settle() {
            repeat(8) {
                frame()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(24))
                clock.sendFrame(SystemClock.uptimeMillis() * 1_000_000)
            }
        }

        fun removeContent() {
            view.disposeComposition()
            activity.setContentView(FrameLayout(activity))
        }

        override fun close() {
            removeContent()
            shadowOf(Looper.getMainLooper()).idle()
            recomposer.cancel()
            job.cancel()
            controller.pause().stop().destroy()
        }
    }
}
