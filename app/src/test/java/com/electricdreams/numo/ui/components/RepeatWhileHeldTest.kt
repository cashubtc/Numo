package com.electricdreams.numo.ui.components

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RepeatWhileHeldTest {
    private lateinit var controller: ActivityController<Activity>
    private lateinit var parent: FrameLayout
    private lateinit var view: View
    private var presses = 0

    @Before
    fun setUp() {
        controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        parent = FrameLayout(activity)
        view = View(activity)
        parent.addView(view, FrameLayout.LayoutParams(100, 100))
        activity.setContentView(parent)
        view.layout(0, 0, 100, 100)
        view.repeatWhileHeld { presses++ }
    }

    @After
    fun tearDown() {
        controller.close()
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
        assertFalse(view.isPressed)
    }

    @Test
    fun `a disabled key does nothing`() {
        view.isEnabled = false
        touch(MotionEvent.ACTION_DOWN)
        advance(HOLD_REPEAT_INITIAL_DELAY_MS * 3)
        assertEquals(0, presses)
    }

    @Test
    fun `disabling a key mid-hold stops repeating`() {
        touch(MotionEvent.ACTION_DOWN)
        view.isEnabled = false
        // View.dispatchTouchEvent drops ACTION_UP once disabled, so repeat must stop itself.
        touch(MotionEvent.ACTION_UP)
        advance(HOLD_REPEAT_INITIAL_DELAY_MS * 3)
        assertEquals(1, presses)
        assertFalse(view.isPressed)
    }

    @Test
    fun `hiding a parent container mid-hold stops repeating`() {
        touch(MotionEvent.ACTION_DOWN)
        parent.visibility = View.GONE
        advance(HOLD_REPEAT_INITIAL_DELAY_MS * 3)
        assertEquals(1, presses)
        assertFalse(view.isPressed)
    }

    @Test
    fun `detaching from window mid-hold stops repeating`() {
        touch(MotionEvent.ACTION_DOWN)
        parent.removeView(view)
        advance(HOLD_REPEAT_INITIAL_DELAY_MS * 3)
        assertEquals(1, presses)
        assertFalse(view.isPressed)
    }

    @Test
    fun `moving inside the key keeps repeating`() {
        touch(MotionEvent.ACTION_DOWN, x = 50f, y = 50f)
        touch(MotionEvent.ACTION_MOVE, x = 60f, y = 60f)
        advance(HOLD_REPEAT_INITIAL_DELAY_MS)
        assertEquals(2, presses)
        assertTrue(view.isPressed)
        touch(MotionEvent.ACTION_UP, x = 60f, y = 60f)
    }

    @Test
    fun `sliding off the key stops repeating`() {
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
        val outsidePoints = listOf(
            -slop - 1f to 50f,
            50f to -slop - 1f,
            view.width + slop + 1f to 50f,
            50f to view.height + slop + 1f,
        )
        for ((index, point) in outsidePoints.withIndex()) {
            touch(MotionEvent.ACTION_DOWN, x = 50f, y = 50f)
            touch(MotionEvent.ACTION_MOVE, x = point.first, y = point.second)
            assertFalse(view.isPressed)
            // Moving back in without a new press does not resume repeating.
            touch(MotionEvent.ACTION_MOVE, x = 50f, y = 50f)
            advance(HOLD_REPEAT_INITIAL_DELAY_MS * 3)
            assertEquals(index + 1, presses)
            assertFalse(view.isPressed)
            touch(MotionEvent.ACTION_UP, x = 50f, y = 50f)
        }
    }

    @Test
    fun `clearing pressed state mid-hold stops repeating`() {
        touch(MotionEvent.ACTION_DOWN)
        view.isPressed = false
        advance(HOLD_REPEAT_INITIAL_DELAY_MS * 3)
        assertEquals(1, presses)
    }

    @Test
    fun `secondary pointer events do not interrupt holding`() {
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_POINTER_DOWN)
        advance(HOLD_REPEAT_INITIAL_DELAY_MS)
        assertEquals(2, presses)
        touch(MotionEvent.ACTION_UP)
    }

    @Test
    fun `accessibility clicks act once`() {
        view.performClick()
        assertEquals(1, presses)
    }

    private fun touch(action: Int, x: Float = 50f, y: Float = 50f) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        view.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }
}
