package app.dirhamrub.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.Window
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

private val LocalFrameRate = staticCompositionLocalOf<FrameRateController?> { null }

/** One owner per real Window (Activity or full-screen Dialog), shared by all its animations. */
@Composable
fun AdaptiveFrameRate(content: @Composable () -> Unit) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: view.context.activity()?.window
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reduce = LocalReduceMotion.current
    // Compose updates its own AndroidComposeView on draw. Request the window's app vote on its host.
    val voteView = (view.parent as? View) ?: view
    val controller = remember(view, voteView, window) { FrameRateController(view, voteView, window) }
    val scroll = remember(controller) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (consumed != Offset.Zero) controller.interaction()
                return Offset.Zero
            }
        }
    }
    SideEffect { controller.reduced(reduce) }
    DisposableEffect(controller, lifecycle) {
        val stopObservingDisplay = controller.observeLegacyDisplay()
        controller.foreground(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        val observer = LifecycleEventObserver { _, _ ->
            controller.foreground(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        }
        val attachment = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                controller.invalidate()
                controller.foreground(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            }
            override fun onViewDetachedFromWindow(v: View) { controller.foreground(false) }
        }
        view.addOnAttachStateChangeListener(attachment)
        lifecycle.addObserver(observer)
        onDispose {
            stopObservingDisplay()
            view.removeOnAttachStateChangeListener(attachment)
            lifecycle.removeObserver(observer)
            controller.foreground(false)
            controller.restore()
        }
    }
    LaunchedEffect(controller) {
        try { controller.observe() } finally { controller.restore() }
    }
    CompositionLocalProvider(LocalFrameRate provides controller) {
        Box(Modifier.fillMaxSize().nestedScroll(scroll).pointerInput(controller) {
            // Observe only; taps, long presses, multi-touch and scrolling keep their original handlers.
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.any { it.requestsHighFrameRate() }) controller.interaction()
                }
            }
        }) { content() }
    }
}

internal fun PointerInputChange.requestsHighFrameRate(): Boolean =
    pressed != previousPressed || (pressed && position != previousPosition)

/** Independent animation leases cannot cancel each other's high refresh request. */
@Composable
fun HighFrameRate(active: Boolean) {
    val controller = LocalFrameRate.current
    val owner = remember { Any() }
    DisposableEffect(controller, owner, active) {
        controller?.animation(owner, active)
        onDispose { controller?.animation(owner, false) }
    }
}

private class FrameRateController(
    private val view: View,
    private val voteView: View,
    private val window: Window?,
) {
    private data class DisplayResolution(val id: Int, val width: Int, val height: Int)

    private val policy = FrameRatePolicy(touchBoostMs = 450L)
    private val events = Channel<Unit>(Channel.CONFLATED)
    private var appliedCategory: Boolean? = null
    private var legacyResolution: DisplayResolution? = null
    private var legacyBoostRate: Float? = null
    private val originalWindowRate = window?.attributes?.preferredRefreshRate ?: 0f
    private val originalViewRate = if (Build.VERSION.SDK_INT >= 35) voteView.requestedFrameRate else 0f

    fun observeLegacyDisplay(): () -> Unit {
        if (Build.VERSION.SDK_INT >= 35 || window == null) return {}
        val manager = view.context.getSystemService(DisplayManager::class.java)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = updateLegacyDisplay()
            override fun onDisplayRemoved(displayId: Int) = updateLegacyDisplay()
            override fun onDisplayChanged(displayId: Int) = updateLegacyDisplay(force = view.display?.displayId == displayId)
        }
        val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateLegacyDisplay() }
        manager?.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        view.addOnLayoutChangeListener(layout)
        updateLegacyDisplay(force = true)
        return {
            manager?.unregisterDisplayListener(listener)
            view.removeOnLayoutChangeListener(layout)
        }
    }

    private fun updateLegacyDisplay(force: Boolean = false) {
        val display = view.display
        val current = display?.mode
        val resolution = current?.let { DisplayResolution(display.displayId, it.physicalWidth, it.physicalHeight) }
        if (!force && resolution == legacyResolution) return
        legacyResolution = resolution
        val rate = if (resolution == null) null else higherRefreshRate(
            display.supportedModes.asSequence()
                .filter { it.physicalWidth == resolution.width && it.physicalHeight == resolution.height }
                .map { it.refreshRate },
        )
        if (legacyBoostRate != rate) {
            legacyBoostRate = rate
            events.trySend(Unit)
        }
    }

    fun invalidate() {
        appliedCategory = null
        if (Build.VERSION.SDK_INT < 35 && window != null) updateLegacyDisplay(force = true)
        events.trySend(Unit)
    }
    fun foreground(value: Boolean) { policy.foreground(value); events.trySend(Unit) }
    fun reduced(value: Boolean) { policy.reduced(value); events.trySend(Unit) }
    fun animation(owner: Any, active: Boolean) { policy.animation(owner, active); events.trySend(Unit) }
    fun interaction() {
        if (policy.interaction(SystemClock.uptimeMillis())) events.trySend(Unit)
    }

    suspend fun observe() {
        while (true) {
            val now = SystemClock.uptimeMillis()
            apply(policy.boost(now))
            val expiry = policy.expiryDelay(now)
            if (expiry != null) withTimeoutOrNull(expiry) { events.receive() } else events.receive()
        }
    }

    private fun apply(high: Boolean) {
        if (Build.VERSION.SDK_INT >= 35) {
            if (appliedCategory == high) return
            appliedCategory = high
            // NO_PREFERENCE relinquishes our vote, allowing the system/panel to choose its idle rate.
            category(voteView, if (high) View.REQUESTED_FRAME_RATE_CATEGORY_HIGH else View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE)
        } else {
            val boost = legacyBoostRate.takeIf { high }
            setWindowRate(boost ?: originalWindowRate)
        }
    }

    fun restore() {
        if (Build.VERSION.SDK_INT >= 35) category(voteView, originalViewRate)
        else setWindowRate(originalWindowRate)
        appliedCategory = null
    }

    private fun setWindowRate(rate: Float) {
        window?.let { w ->
            val attributes = w.attributes
            if (attributes.preferredRefreshRate != rate) {
                attributes.preferredRefreshRate = rate
                w.attributes = attributes
            }
        }
    }
}

@RequiresApi(35)
private fun category(view: View, rate: Float) { view.requestedFrameRate = rate }

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> if (baseContext === this) null else baseContext.activity()
    else -> null
}
