package com.electricdreams.numo.ui.components

import android.app.Activity
import android.os.Looper
import android.view.ContextThemeWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class CopyIconViewTest {

    private lateinit var icon: CopyIconView
    private val copy get() = icon.getChildAt(0)
    private val check get() = icon.getChildAt(1)

    /** On a screen, as a view's delayed work only runs once it is in a window */
    @Before
    fun setUp() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        icon = CopyIconView(ContextThemeWrapper(activity, R.style.Theme_Numo))
        activity.setContentView(icon)
        shadowOf(Looper.getMainLooper()).idle()
        // Or each frame moves the clock itself, and a fade is over the moment it starts
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(FRAME_MS))
    }

    /** Frame by frame, as a single jump in time would draw only one */
    private fun passTime(millis: Long) = repeat((millis / FRAME_MS).toInt()) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MS))
    }

    @Test
    fun `the check shows for two seconds, then the copy icon is back`() {
        assertFalse(icon.isConfirming)

        icon.confirm()
        assertTrue(icon.isConfirming)

        passTime(1_900)
        assertTrue(icon.isConfirming)

        passTime(200)
        assertFalse(icon.isConfirming)
    }

    @Test
    fun `copying again keeps the check for the full time once more`() {
        icon.confirm()
        passTime(1_500)
        icon.confirm()

        passTime(1_500)
        assertTrue(icon.isConfirming)

        passTime(600)
        assertFalse(icon.isConfirming)
    }

    @Test
    fun `one icon fades out as the other fades in`() {
        icon.confirm()
        val steps = List(20) {
            passTime(FRAME_MS)
            assertEquals("together they are always one icon", 1f, copy.alpha + check.alpha, .01f)
            check.alpha
        }
        assertTrue("fades through $steps", steps.count { it > .1f && it < .9f } >= 5)
        assertEquals(0f, copy.alpha)
        assertEquals(1f, check.alpha)

        passTime(2_100)
        assertEquals(1f, copy.alpha)
        assertEquals(0f, check.alpha)
    }

    @Test
    fun `copying again while the check fades out turns it around without a jump`() {
        icon.confirm()
        passTime(2_080)
        val partWay = check.alpha
        assertTrue("fading out, at $partWay", partWay > .1f && partWay < .9f)

        icon.confirm()
        passTime(FRAME_MS)
        assertEquals(partWay, check.alpha, .1f)

        passTime(200)
        assertEquals(1f, check.alpha)
    }

    companion object {
        private const val FRAME_MS = 10L
    }
}
