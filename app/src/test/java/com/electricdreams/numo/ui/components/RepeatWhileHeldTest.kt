package com.electricdreams.numo.ui.components

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RepeatWhileHeldTest {
    private lateinit var view: View
    private var presses = 0

    @Before
    fun setUp() {
        view = View(ApplicationProvider.getApplicationContext())
        view.repeatWhileHeld { presses++ }
    }

    @Test
    fun `a tap acts once`() {
        touch(MotionEvent.ACTION_DOWN)
        assertEquals(1, presses)
        assertTrue(view.isPressed)
        touch(MotionEvent.ACTION_UP)
        advance(HOLD_REPEAT_INITIAL_DELAY_MS * 3)
        assertEquals(1, presses)
        assertFalse(view.isPressed)
    }

    @Test
    fun `holding keeps acting until released`() {
        touch(MotionEvent.ACTION_DOWN)
        advance(HOLD_REPEAT_INITIAL_DELAY_MS - 1)
        assertEquals(1, presses)

        advance(1)
        assertEquals(2, presses)
        advance(HOLD_REPEAT_INTERVAL_MS * 3)
        assertEquals(5, presses)

        touch(MotionEvent.ACTION_UP)
        advance(HOLD_REPEAT_INTERVAL_MS * 5)
        assertEquals(5, presses)
    }

    @Test
    fun `a cancelled touch stops repeating`() {
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_CANCEL)
        advance(HOLD_REPEAT_INITIAL_DELAY_MS * 3)
        assertEquals(1, presses)
    }

    @Test
    fun `a disabled key does nothing`() {
        view.isEnabled = false
        touch(MotionEvent.ACTION_DOWN)
        advance(HOLD_REPEAT_INITIAL_DELAY_MS * 3)
        assertEquals(0, presses)
    }

    @Test
    fun `accessibility clicks act once`() {
        view.performClick()
        assertEquals(1, presses)
    }

    private fun touch(action: Int) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, 0f, 0f, 0)
        view.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }
}
