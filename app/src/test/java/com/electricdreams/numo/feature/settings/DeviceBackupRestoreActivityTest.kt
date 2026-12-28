package com.electricdreams.numo.feature.settings

import android.app.Activity
import android.content.Context
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.R
import com.electricdreams.numo.core.backup.DeviceRecoveryBackup
import com.electricdreams.numo.core.backup.TestAndroidKeyStoreProvider
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.prefs.PreferenceStore
import com.electricdreams.numo.core.util.MintManager
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.security.Security
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceBackupRestoreActivityTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        resetPreferenceStore()
        resetMintManagerSingleton()
        MintManager.getInstance(context).resetToDefaults()

        if (Security.getProvider("AndroidKeyStore") == null) {
            Security.addProvider(TestAndroidKeyStoreProvider())
        }
        TestAndroidKeyStoreProvider.keysByAlias.clear()

        context.getSharedPreferences("cashu_wallet_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("wallet_mnemonic", TEST_MNEMONIC)
            .commit()
        setCashuWalletManagerAppContext(context)

        DeviceRecoveryBackup.disable(context)
        DeviceRecoveryBackup.enable(context, TEST_PASSWORD.toCharArray())
    }

    @After
    fun tearDown() {
        DeviceRecoveryBackup.disable(context)
        setCashuWalletManagerAppContext(null)
        context.getSharedPreferences("numo_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("cashu_wallet_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        resetPreferenceStore()
        resetMintManagerSingleton()
    }

    @Test
    fun `hardware Enter key press unlocks once without flashing an invalid password error`() {
        ActivityScenario.launch(DeviceBackupRestoreActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val passwordLayout = activity.findViewById<TextInputLayout>(R.id.password_layout)
                val passwordInput = activity.findViewById<TextInputEditText>(R.id.password_input)
                passwordInput.requestFocus()
                passwordInput.setText(TEST_PASSWORD)

                // A hardware Enter press dispatches ACTION_DOWN followed by ACTION_UP.
                passwordInput.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                assertFalse("ACTION_DOWN alone should not unlock yet", activity.isFinishing)
                assertNull(passwordLayout.error)

                passwordInput.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))

                assertTrue("ACTION_UP should unlock and finish the activity", activity.isFinishing)
                assertNull(
                    "Unlocking via Enter must not flash an invalid password error",
                    passwordLayout.error,
                )
                val shadowActivity = shadowOf(activity)
                assertEquals(Activity.RESULT_OK, shadowActivity.resultCode)
                assertEquals(
                    TEST_MNEMONIC,
                    shadowActivity.resultIntent?.getStringExtra(DeviceBackupRestoreActivity.EXTRA_MNEMONIC),
                )
            }
        }
    }

    @Test
    fun `IME action done unlocks without flashing an error`() {
        ActivityScenario.launch(DeviceBackupRestoreActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val passwordLayout = activity.findViewById<TextInputLayout>(R.id.password_layout)
                val passwordInput = activity.findViewById<TextInputEditText>(R.id.password_input)
                passwordInput.setText(TEST_PASSWORD)

                passwordInput.onEditorAction(EditorInfo.IME_ACTION_DONE)

                assertTrue(activity.isFinishing)
                assertNull(passwordLayout.error)
                assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
            }
        }
    }

    @Test
    fun `hardware Enter with wrong password shows invalid password error`() {
        ActivityScenario.launch(DeviceBackupRestoreActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val passwordLayout = activity.findViewById<TextInputLayout>(R.id.password_layout)
                val passwordInput = activity.findViewById<TextInputEditText>(R.id.password_input)
                passwordInput.requestFocus()
                passwordInput.setText("wrong_recovery_password")

                passwordInput.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                assertNull("ACTION_DOWN alone should not run decryption", passwordLayout.error)

                passwordInput.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))

                assertFalse(activity.isFinishing)
                assertEquals(
                    activity.getString(R.string.restore_device_backup_invalid_password),
                    passwordLayout.error?.toString(),
                )
            }
        }
    }

    private fun resetPreferenceStore() {
        val field = PreferenceStore::class.java.getDeclaredField("stores")
        field.isAccessible = true
        (field.get(null) as? MutableMap<*, *>)?.clear()
    }

    private fun resetMintManagerSingleton() {
        val field = MintManager::class.java.getDeclaredField("instance")
        field.isAccessible = true
        field.set(null, null)
    }

    private fun setCashuWalletManagerAppContext(value: Context?) {
        val field = CashuWalletManager::class.java.getDeclaredField("appContext")
        field.isAccessible = true
        field.set(CashuWalletManager, value)
    }

    companion object {
        private const val TEST_MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        private const val TEST_PASSWORD = "correct_recovery_password_123"
    }
}
