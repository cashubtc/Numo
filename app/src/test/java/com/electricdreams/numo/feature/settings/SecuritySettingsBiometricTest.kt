package com.electricdreams.numo.feature.settings

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.R
import com.electricdreams.numo.feature.pin.BiometricUnlock
import com.electricdreams.numo.feature.pin.FakeBiometricUnlock
import com.electricdreams.numo.feature.pin.PinEntryActivity
import com.electricdreams.numo.feature.pin.PinManager
import com.google.android.material.materialswitch.MaterialSwitch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecuritySettingsBiometricTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences("pin_prefs", Context.MODE_PRIVATE)
    private val biometric = FakeBiometricUnlock()
    private lateinit var realBiometric: BiometricUnlock

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        resetPinManager()
        realBiometric = BiometricUnlock.instance
        BiometricUnlock.instance = biometric
    }

    @After
    fun tearDown() {
        BiometricUnlock.instance = realBiometric
        resetPinManager()
    }

    @Test
    fun `fingerprint row is hidden until a PIN is set`() = withScreen { activity ->
        assertEquals(View.GONE, activity.findViewById<View>(R.id.biometric_item).visibility)
    }

    @Test
    fun `fingerprint row is hidden on phones without a strong sensor`() {
        storePin()
        biometric.status = BiometricUnlock.Status.UNSUPPORTED
        withScreen { activity ->
            assertEquals(View.GONE, activity.findViewById<View>(R.id.biometric_item).visibility)
        }
    }

    @Test
    fun `turning fingerprint on needs the PIN and then a matching fingerprint`() {
        storePin()
        withScreen { activity ->
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.biometric_item).visibility)
            assertFalse(switch(activity).isChecked)

            activity.findViewById<View>(R.id.biometric_item).performClick()
            val pinRequest = shadowOf(activity).nextStartedActivityForResult
            assertEquals(PinEntryActivity::class.java.name, pinRequest.intent.component?.className)
            assertEquals(0, biometric.prompts)

            shadowOf(activity).receiveResult(pinRequest.intent, Activity.RESULT_OK, null)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, biometric.prompts)
            assertFalse(PinManager.getInstance(activity).isBiometricEnabled())

            biometric.succeed()
            assertTrue(PinManager.getInstance(activity).isBiometricEnabled())
            assertTrue(switch(activity).isChecked)
        }
    }

    @Test
    fun `a wrong or cancelled PIN leaves fingerprint off`() {
        storePin()
        withScreen { activity ->
            activity.findViewById<View>(R.id.biometric_item).performClick()
            val pinRequest = shadowOf(activity).nextStartedActivityForResult
            shadowOf(activity).receiveResult(pinRequest.intent, Activity.RESULT_CANCELED, null)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, biometric.prompts)
            assertFalse(PinManager.getInstance(activity).isBiometricEnabled())
        }
    }

    @Test
    fun `dismissing the fingerprint check leaves it off`() {
        storePin()
        withScreen { activity ->
            activity.findViewById<View>(R.id.biometric_item).performClick()
            val pinRequest = shadowOf(activity).nextStartedActivityForResult
            shadowOf(activity).receiveResult(pinRequest.intent, Activity.RESULT_OK, null)
            shadowOf(Looper.getMainLooper()).idle()
            biometric.dismiss()
            assertFalse(PinManager.getInstance(activity).isBiometricEnabled())
            assertFalse(switch(activity).isChecked)
        }
    }

    @Test
    fun `turning fingerprint off needs no PIN`() {
        storePin()
        PinManager.getInstance(context).setBiometricEnabled(true)
        withScreen { activity ->
            assertTrue(switch(activity).isChecked)
            activity.findViewById<View>(R.id.biometric_item).performClick()
            assertNull(shadowOf(activity).nextStartedActivity)
            assertFalse(PinManager.getInstance(activity).isBiometricEnabled())
            assertFalse(switch(activity).isChecked)
        }
    }

    @Test
    fun `without an enrolled fingerprint it explains what to do instead of asking for the PIN`() {
        storePin()
        biometric.status = BiometricUnlock.Status.NOT_ENROLLED
        withScreen { activity ->
            activity.findViewById<View>(R.id.biometric_item).performClick()
            assertNull(shadowOf(activity).nextStartedActivity)
            assertEquals(
                activity.getString(R.string.security_settings_biometric_not_enrolled),
                ShadowToast.getTextOfLatestToast(),
            )
            assertFalse(PinManager.getInstance(activity).isBiometricEnabled())
        }
    }

    private fun withScreen(block: (SecuritySettingsActivity) -> Unit) {
        val controller: ActivityController<SecuritySettingsActivity> =
            Robolectric.buildActivity(SecuritySettingsActivity::class.java).setup()
        controller.use { block(it.get()) }
    }

    private fun switch(activity: Activity) =
        activity.findViewById<MaterialSwitch>(R.id.biometric_switch)

    /** Android Keystore is unavailable under Robolectric, so store a PIN record directly. */
    private fun storePin() {
        prefs.edit().putBoolean("pin_enabled", true).putString("encrypted_pin", "stored").commit()
    }

    private fun resetPinManager() {
        PinManager::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
    }
}
