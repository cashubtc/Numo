package com.electricdreams.numo.ui.components

import android.app.Activity
import android.os.Looper
import android.view.ContextThemeWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class CopyIconViewTest {

    private lateinit var icon: CopyIconView

    /** On a screen, as a view's delayed work only runs once it is in a window */
    @Before
    fun setUp() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        icon = CopyIconView(ContextThemeWrapper(activity, R.style.Theme_Numo))
        activity.setContentView(icon)
        passTime(0)
    }

    private fun passTime(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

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
}
