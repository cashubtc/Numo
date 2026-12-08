package com.electricdreams.numo.ui.components

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View

/** How long a key has to be held before it starts repeating. */
const val HOLD_REPEAT_INITIAL_DELAY_MS = 500L

/** Time between repeats once a held key is repeating. */
const val HOLD_REPEAT_INTERVAL_MS = 150L

/**
 * Makes a key act as soon as it is pressed and keep acting while it is held, like the backspace
 * on a phone keyboard. A quick tap still acts once.
 *
 * Accessibility clicks (TalkBack, switch access) don't produce touches, so they still go through
 * the click listener and act once.
 */
@SuppressLint("ClickableViewAccessibility")
fun View.repeatWhileHeld(action: () -> Unit) {
    val handler = Handler(Looper.getMainLooper())
    val repeat = object : Runnable {
        override fun run() {
            action()
            handler.postDelayed(this, HOLD_REPEAT_INTERVAL_MS)
        }
    }
    setOnClickListener { action() }
    // Stop if the screen goes away mid-hold.
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = handler.removeCallbacks(repeat)
    })
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!view.isEnabled) return@setOnTouchListener false
                view.drawableHotspotChanged(event.x, event.y)
                view.isPressed = true
                action()
                handler.postDelayed(repeat, HOLD_REPEAT_INITIAL_DELAY_MS)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(repeat)
                view.isPressed = false
            }
        }
        true
    }
}
