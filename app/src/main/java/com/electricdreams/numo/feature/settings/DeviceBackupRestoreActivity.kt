package com.electricdreams.numo.feature.settings

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

import com.electricdreams.numo.R
import com.electricdreams.numo.core.backup.DeviceRecoveryBackup
import com.electricdreams.numo.databinding.ActivityDeviceBackupRestoreBinding
import com.electricdreams.numo.ui.util.applySettingsWindowInsets

import com.electricdreams.numo.core.update.holdPaymentScreen

/** Unlocks a recovery envelope that Android restored before Numo was launched. */
class DeviceBackupRestoreActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDeviceBackupRestoreBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!holdPaymentScreen()) return
        if (!DeviceRecoveryBackup.hasRestoredBackup(this)) {
            Toast.makeText(this, R.string.restore_device_backup_missing, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        binding = ActivityDeviceBackupRestoreBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)

        binding.topBar.onNavClick { finish() }
        binding.unlockBackupButton.setOnClickListener { unlockBackup() }
        binding.passwordInput.setOnEditorActionListener { _, actionId, event ->
            val isEnterKey = event != null && (
                event.keyCode == KeyEvent.KEYCODE_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                )
            when {
                event == null && actionId == EditorInfo.IME_ACTION_DONE -> {
                    unlockBackup()
                    true
                }
                isEnterKey && event.action == KeyEvent.ACTION_DOWN -> true
                isEnterKey && event.action == KeyEvent.ACTION_UP -> {
                    unlockBackup()
                    true
                }
                else -> false
            }
        }
    }

    private fun unlockBackup() {
        if (isFinishing) return
        binding.passwordLayout.error = null
        try {
            val data = DeviceRecoveryBackup.decrypt(
                this,
                binding.passwordInput.text?.toString().orEmpty().toCharArray(),
            )
            binding.passwordInput.text?.clear()
            setResult(
                Activity.RESULT_OK,
                Intent().apply {
                    putExtra(EXTRA_MNEMONIC, data.mnemonic)
                    putStringArrayListExtra(EXTRA_MINTS, ArrayList(data.mints))
                },
            )
            finish()
        } catch (_: Exception) {
            binding.passwordLayout.error = getString(R.string.restore_device_backup_invalid_password)
        }
    }

    companion object {
        const val EXTRA_MNEMONIC = "device_backup_mnemonic"
        const val EXTRA_MINTS = "device_backup_mints"
    }
}
