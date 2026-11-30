package com.electricdreams.numo.ui.util

import android.app.Application
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import com.electricdreams.numo.PaymentRequestActivity
import com.electricdreams.numo.R
import com.electricdreams.numo.core.prefs.PreferenceStore
import com.electricdreams.numo.feature.settings.ThemeSettingsActivity
import com.electricdreams.numo.payment.PaymentTabManager
import com.electricdreams.numo.ui.animation.NfcPaymentAnimationView
import com.google.android.material.materialswitch.MaterialSwitch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class QrBrightnessBoostTest {

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        QrBrightnessBoost.setEnabled(app, true)
    }

    @Test
    fun `boost is on by default`() {
        PreferenceStore.app(app).remove(QrBrightnessBoost.PREF_KEY)
        assertTrue(QrBrightnessBoost.isEnabled(app))
    }

    @Test
    fun `given boost enabled, when screen resumes, then window goes to full brightness`() {
        launch().use { (controller, _) ->
            assertEquals(FULL, brightness(controller), 0f)
        }
    }

    @Test
    fun `given boosted screen, when it pauses or finishes, then brightness is handed back`() {
        val (controller, boost) = launch()
        controller.pause()
        assertEquals(NONE, brightness(controller), 0f)
        assertFalse(boost.isBoosting)

        controller.resume()
        assertEquals(FULL, brightness(controller), 0f)

        controller.pause().stop().destroy()
        assertEquals(NONE, brightness(controller), 0f)
    }

    @Test
    fun `given boost disabled in settings, when screen resumes, then brightness is untouched`() {
        QrBrightnessBoost.setEnabled(app, false)
        launch().use { (controller, boost) ->
            assertEquals(NONE, brightness(controller), 0f)
            assertFalse(boost.isBoosting)
        }
    }

    @Test
    fun `when the QR is covered, then brightness drops until it is shown again`() {
        launch().use { (controller, boost) ->
            boost.setQrVisible(false)
            assertEquals(NONE, brightness(controller), 0f)

            boost.setQrVisible(true)
            assertEquals(FULL, brightness(controller), 0f)
        }
    }

    @Test
    fun `given preference changed while paused, when screen resumes, then brightness reflects it`() {
        launch().use { (controller, boost) ->
            controller.pause()
            QrBrightnessBoost.setEnabled(app, false)
            controller.resume()
            assertEquals(NONE, brightness(controller), 0f)
            assertFalse(boost.isBoosting)

            controller.pause()
            QrBrightnessBoost.setEnabled(app, true)
            controller.resume()
            assertEquals(FULL, brightness(controller), 0f)
            assertTrue(boost.isBoosting)
        }
    }

    @Test
    fun `payment screen drops brightness when overlay or card review hides the QR`() {
        val activity = Robolectric.buildActivity(PaymentRequestActivity::class.java).get()
        val tabs = mock<PaymentTabManager>()
        whenever(tabs.getCurrentTab()).thenReturn(PaymentTabManager.PaymentTab.UNIFIED)
        val overlay = FrameLayout(activity).apply { visibility = View.GONE }
        mapOf(
            "tabManager" to tabs,
            "nfcAnimationContainer" to overlay,
            "nfcAnimationView" to mock<NfcPaymentAnimationView>(),
            "animationResultAmountText" to TextView(activity),
            "animationResultLabelText" to TextView(activity),
            "animationActionsContainer" to View(activity),
            "animationViewDetailsButton" to TextView(activity),
            "animationCloseButton" to TextView(activity),
        ).forEach { (field, value) -> ReflectionHelpers.setField(activity, field, value) }

        val lifecycle = LifecycleRegistry(activity)
        ReflectionHelpers.setField(activity, "qrBrightness", QrBrightnessBoost(activity, lifecycle))
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(FULL, activity.window.attributes.screenBrightness, 0f)

        ReflectionHelpers.callInstanceMethod<Any?>(
            activity,
            "revealOverlay",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
            ReflectionHelpers.ClassParameter.from(Function0::class.java, { }),
        )
        assertEquals(NONE, activity.window.attributes.screenBrightness, 0f)

        ReflectionHelpers.callInstanceMethod<Any?>(activity, "clearHiddenOverlay")
        assertEquals(FULL, activity.window.attributes.screenBrightness, 0f)

        ReflectionHelpers.callInstanceMethod<Any?>(
            activity,
            "setCardPaymentReviewRequired",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )
        assertEquals(NONE, activity.window.attributes.screenBrightness, 0f)

        ReflectionHelpers.callInstanceMethod<Any?>(
            activity,
            "setCardPaymentReviewRequired",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, false),
        )
        assertEquals(FULL, activity.window.attributes.screenBrightness, 0f)

        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        assertEquals(NONE, activity.window.attributes.screenBrightness, 0f)
    }

    @Test
    fun `theme settings switch reflects and saves the preference`() {
        QrBrightnessBoost.setEnabled(app, false)
        Robolectric.buildActivity(ThemeSettingsActivity::class.java).setup().use { controller ->
            val switch = controller.get().findViewById<MaterialSwitch>(R.id.qr_brightness_switch)
            assertFalse(switch.isChecked)

            switch.performClick()

            assertTrue(switch.isChecked)
            assertTrue(QrBrightnessBoost.isEnabled(app))
        }
    }

    private fun launch(): Launched {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java)
        val boost = QrBrightnessBoost(controller.get())
        controller.setup()
        return Launched(controller, boost)
    }

    private fun brightness(controller: ActivityController<ComponentActivity>): Float =
        controller.get().window.attributes.screenBrightness

    private data class Launched(
        val controller: ActivityController<ComponentActivity>,
        val boost: QrBrightnessBoost,
    ) : AutoCloseable {
        override fun close() = controller.close()
    }

    private companion object {
        const val FULL = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
        const val NONE = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    }
}
