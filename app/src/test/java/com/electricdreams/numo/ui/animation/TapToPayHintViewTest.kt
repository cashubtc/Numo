package com.electricdreams.numo.ui.animation

import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import com.electricdreams.numo.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** The tap to pay symbol under the checkout QR: one pulse, then still; and only where it fits. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TapToPayHintViewTest {

    private val activity: AppCompatActivity = Robolectric.buildActivity(AppCompatActivity::class.java).also {
        it.get().setTheme(R.style.Theme_Numo)
    }.setup().get()

    private fun hint() = TapToPayHintView(activity).also { activity.setContentView(it) }

    @Test
    fun `pulses once and never again`() {
        val hint = hint()

        hint.pulseOnce()
        assertTrue(hint.isPulsing)

        shadowOf(activity.mainLooper).idleFor(Duration.ofSeconds(10))
        assertFalse(hint.isPulsing)

        // Coming back to the screen asks again; the symbol stays still.
        hint.pulseOnce()
        assertFalse(hint.isPulsing)
    }

    @Test
    fun `stays still with animations switched off`() {
        Settings.Global.putFloat(activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        val hint = hint()

        hint.pulseOnce()

        assertFalse(hint.isPulsing)
    }

    @Test
    fun `fits only with clear space above and below`() {
        val hint = hint()
        val size = activity.resources.getDimensionPixelSize(R.dimen.tap_hint_size)
        val clearance = activity.resources.getDimensionPixelSize(R.dimen.tap_hint_clearance)
        val needed = size + clearance * 2

        hint.layout(0, 0, 400, needed - 1)
        assertFalse(hint.fits)

        hint.layout(0, 0, 400, needed)
        assertTrue(hint.fits)
    }
}
