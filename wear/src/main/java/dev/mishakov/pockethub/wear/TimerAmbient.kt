package dev.mishakov.pockethub.wear

import android.app.Activity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.wear.ambient.AmbientLifecycleObserver

internal data class Dim(val lowBit: Boolean, val burnIn: Boolean)

/**
 * Only attach Wear's ambient controller to an open timer. A wallet, menu or preset
 * must never inherit always-on behaviour. Android manages the wrist gesture and AOD.
 */
internal class TimerAmbient(
    private val activity: Activity,
    private val change: (Dim?) -> Unit
) {
    private class Screen : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    private var screen: Screen? = null
    private var foreground = Lifecycle.State.CREATED
    private var supported = true
    private var dim: Dim? = null

    fun moveTo(state: Lifecycle.State) {
        foreground = state
        screen?.lifecycle?.currentState = state
    }

    fun follow(timerShown: Boolean) {
        if (!timerShown) {
            val old = screen ?: return
            screen = null
            dim = null
            old.lifecycle.currentState = Lifecycle.State.DESTROYED
            return
        }
        if (!supported || screen != null) return
        val owner = Screen()
        screen = owner
        // The shared library is optional. A missing controller must never block timer use.
        try {
            val callback = object : AmbientLifecycleObserver.AmbientLifecycleCallback {
                override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
                    if (screen !== owner) return
                    dim = Dim(ambientDetails.deviceHasLowBitAmbient, ambientDetails.burnInProtectionRequired)
                    change(dim)
                }

                override fun onUpdateAmbient() {
                    if (screen === owner && dim != null) change(dim)
                }

                override fun onExitAmbient() {
                    if (screen !== owner) return
                    dim = null
                    change(null)
                }
            }
            owner.lifecycle.addObserver(AmbientLifecycleObserver(activity, callback))
            owner.lifecycle.currentState = foreground
        } catch (_: IllegalStateException) {
            unavailable()
        } catch (_: LinkageError) {
            unavailable()
        }
    }

    private fun unavailable() {
        screen = null
        supported = false
    }
}
