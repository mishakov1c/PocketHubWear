package dev.mishakov.pockethub.wear

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.ImageButton
import android.widget.Toast

/** Only an uninterrupted press may discard a running or paused session. */
internal class TimerResetButton(context: Context, attrs: AttributeSet) : ImageButton(context, attrs) {
    private val handler = Handler(Looper.getMainLooper())
    private var armed = false
    private var confirmed = false
    private var needsHold = true
    private val complete = Runnable {
        if (!armed || !isShown || !isEnabled) {
            cancelHold()
            return@Runnable
        }
        cancelHold()
        confirmed = true
        try { performClick() } finally { confirmed = false }
    }

    fun display(finished: Boolean) {
        val hold = !finished
        if (needsHold != hold) cancelHold()
        needsHold = hold
        contentDescription = context.getString(if (finished) R.string.reset else R.string.hold_reset)
    }

    fun cancelHold() {
        handler.removeCallbacks(complete)
        armed = false
        isPressed = false
    }

    override fun onDetachedFromWindow() {
        cancelHold()
        super.onDetachedFromWindow()
    }

    override fun onCancelPendingInputEvents() {
        cancelHold()
        super.onCancelPendingInputEvents()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) {
            cancelHold()
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelHold()
                isPressed = true
                armed = true
                if (needsHold) handler.postDelayed(complete, 1_000L)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (!armed) return true
                if (event.x < 0 || event.y < 0 || event.x >= width || event.y >= height) {
                    cancelHold()
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    cancelHold()
                    performClick()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_OUTSIDE -> cancelHold()
        }
        return true
    }

    override fun performClick(): Boolean {
        if (needsHold && !confirmed) {
            Toast.makeText(context, R.string.hold_reset, Toast.LENGTH_SHORT).show()
            return true
        }
        return super.performClick()
    }
}
