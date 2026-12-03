package com.craxiom.networksurvey.ui.main

import android.os.Bundle
import android.view.View
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentContainerView
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.craxiom.networksurvey.fragments.MainCellularFragment
import com.craxiom.networksurvey.ui.fragmentManagerFrom

@Composable
internal fun SignalCellularHost(
    detailsVisible: Boolean,
    scrollConnection: NestedScrollConnection,
    onFragmentChanged: (MainCellularFragment?) -> Unit,
) {
    val parentView = LocalView.current
    val manager = remember(parentView) {
        val parent = try {
            FragmentManager.findFragment<Fragment>(parentView)
        } catch (_: IllegalStateException) {
            null
        }
        parent?.childFragmentManager ?: checkNotNull(fragmentManagerFrom(parentView.context))
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val containerId = rememberSaveable { View.generateViewId() }
    val onChanged by rememberUpdatedState(onFragmentChanged)
    val host = remember(manager, lifecycle, containerId) {
        SignalCellularBinding(manager, lifecycle) { onChanged(it) }
    }
    DisposableEffect(host) {
        onDispose { host.release() }
    }
    AndroidView(
        factory = { context ->
            FragmentContainerView(context).apply {
                id = containerId
                host.attach(this)
            }
        },
        modifier = Modifier.fillMaxSize(),
        onRelease = { host.release() },
        update = { host.update(detailsVisible, scrollConnection) },
    )
}

/** Owns one container; only publishes a fragment after its view has been created. */
internal class SignalCellularBinding(
    private val manager: FragmentManager,
    private val lifecycle: Lifecycle,
    private val onChanged: (MainCellularFragment?) -> Unit,
) {
    private var container: FragmentContainerView? = null
    private var owned: MainCellularFragment? = null
    private var bound: MainCellularFragment? = null
    private var detailsVisible = false
    private var scrollConnection: NestedScrollConnection? = null
    private var released = false
    private var scheduled = false
    private val initialize = Runnable {
        scheduled = false
        val view = container
        if (!released && view != null && view.isAttachedToWindow &&
            !manager.isDestroyed && !manager.isStateSaved) {
            val restored = manager.findFragmentById(view.id) as? MainCellularFragment
            // A restored fragment can still belong to the previous native container.
            val reusable = restored?.takeIf { it.isAdded && it.view?.parent === view }
            owned = reusable ?: (manager.fragmentFactory.instantiate(
                view.context.classLoader, MainCellularFragment::class.java.name,
            ) as MainCellularFragment)
            if (reusable == null) {
                manager.beginTransaction().setReorderingAllowed(true)
                    .replace(view.id, checkNotNull(owned), "signal-cellular:${view.id}").commitNow()
            }
            owned?.takeIf { it.isAdded && it.view?.parent === view }?.let(::bind)
        }
    }
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_START || event == Lifecycle.Event.ON_RESUME) ensureFragment()
    }
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = ensureFragment()
        override fun onViewDetachedFromWindow(v: View) = Unit
    }
    private val fragmentObserver = object : FragmentManager.FragmentLifecycleCallbacks() {
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, state: Bundle?) {
            if (!released && f === owned && v.parent === container) bind(owned)
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (f === bound) bind(null)
        }
    }

    fun attach(view: FragmentContainerView) {
        check(container == null && !released)
        container = view
        manager.registerFragmentLifecycleCallbacks(fragmentObserver, false)
        view.addOnAttachStateChangeListener(attachListener)
        lifecycle.addObserver(lifecycleObserver)
        ensureFragment()
    }

    fun update(visible: Boolean, connection: NestedScrollConnection) {
        if (released) return
        detailsVisible = visible
        scrollConnection = connection
        container?.visibility = if (visible) View.VISIBLE else View.GONE
        bound?.let {
            it.topBarScroll.connection = connection
            it.setDetailsVisible(visible)
        }
    }

    private fun ensureFragment() {
        val view = container ?: return
        if (released || !view.isAttachedToWindow || manager.isDestroyed || manager.isStateSaved) return
        if (owned == null && !scheduled) {
            // Run outside inflation/lifecycle dispatch; release can cancel this before creation.
            scheduled = true
            view.post(initialize)
        }
    }

    private fun bind(fragment: MainCellularFragment?) {
        if (bound === fragment) return
        bound?.let {
            it.setSimSwitchCallback(null)
            it.topBarScroll.connection = null
            it.setDetailsVisible(false)
        }
        bound = fragment
        fragment?.let {
            it.topBarScroll.connection = scrollConnection
            it.setDetailsVisible(detailsVisible)
        }
        onChanged(fragment)
    }

    fun release() {
        if (released) return
        released = true
        lifecycle.removeObserver(lifecycleObserver)
        manager.unregisterFragmentLifecycleCallbacks(fragmentObserver)
        container?.removeOnAttachStateChangeListener(attachListener)
        container?.removeCallbacks(initialize)
        scheduled = false
        bind(null)
        // Remove this instance, never a different page's fragment found by a shared layout ID.
        owned?.let {
            if (!manager.isDestroyed) manager.beginTransaction().setReorderingAllowed(true)
                .remove(it).commitAllowingStateLoss()
        }
        owned = null
        container = null
        scrollConnection = null
    }
}
