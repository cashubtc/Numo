package com.electricdreams.numo.feature.pin

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PinManagerBiometricTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences("pin_prefs", Context.MODE_PRIVATE)
    private lateinit var manager: PinManager

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        PinManager::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
        manager = PinManager.getInstance(context)
    }

    /** Android Keystore is unavailable under Robolectric, so store a PIN record directly. */
    private fun storePin() {
        prefs.edit().putBoolean("pin_enabled", true).putString("encrypted_pin", "stored").commit()
    }

    @Test
    fun `fingerprint is off by default`() {
        storePin()
        assertFalse(manager.isBiometricEnabled())
    }

    @Test
    fun `fingerprint can be turned on and off while a PIN is set`() {
        storePin()
        manager.setBiometricEnabled(true)
        assertTrue(manager.isBiometricEnabled())
        manager.setBiometricEnabled(false)
        assertFalse(manager.isBiometricEnabled())
    }

    @Test
    fun `fingerprint never applies without a PIN`() {
        manager.setBiometricEnabled(true)
        assertFalse(manager.isBiometricEnabled())
    }

    @Test
    fun `removing the PIN turns fingerprint off`() {
        storePin()
        manager.setBiometricEnabled(true)
        manager.removePin()
        storePin()
        assertFalse(manager.isBiometricEnabled())
    }
}
