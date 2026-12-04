package com.electricdreams.numo.feature.settings

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged

import com.electricdreams.numo.R
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.databinding.ActivityWithdrawLightningBinding
import com.electricdreams.numo.feature.scanner.QRScannerActivity
import com.electricdreams.numo.ui.util.applySettingsWindowInsets

/**
 * Where a withdrawal goes: one field for a Lightning address or an invoice, with Paste and Scan
 * under it, or an ecash token instead. From the keypad, with an amount ready to send, either
 * carries on to the confirm screen in this screen's place, so Back from there returns to the
 * keypad. From To on the confirm screen it hands the choice back.
 */
class WithdrawLightningActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWithdrawLightningBinding
    private lateinit var lightningAddressManager: LightningAddressManager
    private var destination: WithdrawDestination = WithdrawDestination.Empty
    private var typedAmount = 0L

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                result.data?.getStringExtra(QRScannerActivity.EXTRA_QR_VALUE)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { setDestinationText(it) }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWithdrawLightningBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)
        lightningAddressManager = LightningAddressManager.getInstance(this)

        typedAmount = intent.getLongExtra(EXTRA_AMOUNT, 0)
        showAmount(typedAmount)

        binding.topBar.onNavClick { onBackPressedDispatcher.onBackPressed() }
        setupDestinationField()
        binding.pasteButton.setOnClickListener { pasteFromClipboard() }
        binding.scanButton.setOnClickListener {
            scanLauncher.launch(
                Intent(this, QRScannerActivity::class.java)
                    .putExtra(QRScannerActivity.EXTRA_TITLE, getString(R.string.withdraw_scan_qr))
            )
        }
        binding.nextButton.setOnClickListener { returnDestination() }
        // A token needs an amount to be made for: offered on the way to Confirm, or from it.
        val offerEcash = intent.hasExtra(EXTRA_CONFIRM_ARGS) || intent.getBooleanExtra(EXTRA_OFFER_ECASH, false)
        binding.ecashRow.visibility = if (offerEcash) View.VISIBLE else View.GONE
        binding.ecashRow.setOnClickListener { chooseEcash() }

        if (savedInstanceState == null) {
            val current = intent.getStringExtra(EXTRA_CURRENT)?.takeIf { it.isNotBlank() }
            if (current != null) setDestinationText(current) else openKeyboard()
        }
        onDestinationChanged(showInvalid = false)
    }

    /**
     * Opened empty, this screen is one field, so it arrives ready to type, as a native To step
     * does; Paste and Scan sit right under the field, above the keyboard. The window shows the
     * keyboard once it has focus, which a direct show() from onCreate can't rely on.
     */
    private fun openKeyboard() {
        binding.toInput.requestFocus()
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
    }

    private fun setupDestinationField() {
        // Single-line input semantics (so the keyboard's Done works) that still wrap a long
        // invoice over a few lines instead of scrolling it sideways.
        binding.toInput.setHorizontallyScrolling(false)
        binding.toInput.maxLines = TO_FIELD_MAX_LINES
        binding.toInput.doAfterTextChanged { onDestinationChanged(showInvalid = false) }
        binding.toInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                onDestinationChanged(showInvalid = true)
                showInvoiceStart()
            }
        }
        binding.toInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            onDestinationChanged(showInvalid = true)
            // Leaving the field settles a long invoice back on its start. The keyboard is
            // closed first: once the field has no focus, Done no longer closes it.
            WindowCompat.getInsetsController(window, binding.toInput).hide(WindowInsetsCompat.Type.ime())
            binding.toInput.clearFocus()
            true
        }
    }

    private fun setDestinationText(raw: String) {
        // Show the cleaned value (no "lightning:" prefix or line breaks) so what the
        // merchant sees is exactly what will be paid.
        val text = when (val parsed = parse(raw)) {
            is WithdrawDestination.Invoice -> parsed.invoice
            is WithdrawDestination.LightningAddress -> parsed.address
            else -> raw.trim()
        }
        binding.toInput.setText(text)
        binding.toInput.setSelection(text.length)
        onDestinationChanged(showInvalid = true)
        showInvoiceStart()
    }

    /** A wrapped invoice reads from its recognisable "lnbc…" start, never a clipped middle. */
    private fun showInvoiceStart() {
        if (destination is WithdrawDestination.Invoice) {
            binding.toInput.setSelection(0)
            binding.toInput.scrollTo(0, 0)
        }
    }

    private fun onDestinationChanged(showInvalid: Boolean) {
        destination = parse(binding.toInput.text?.toString().orEmpty())
        when (val d = destination) {
            WithdrawDestination.Empty -> showToStatus(helper = getString(R.string.withdraw_to_helper))
            is WithdrawDestination.LightningAddress ->
                showToStatus(helper = getString(R.string.withdraw_to_detected_address))
            is WithdrawDestination.Invoice -> showToStatus(
                helper = d.amountSats?.let {
                    getString(R.string.withdraw_to_detected_invoice_amount, WithdrawUi.sats(it))
                } ?: getString(R.string.withdraw_to_detected_invoice)
            )
            is WithdrawDestination.Invalid -> if (showInvalid) {
                showToStatus(error = getString(R.string.withdraw_to_invalid))
            } else {
                showToStatus(helper = getString(R.string.withdraw_to_helper))
            }
        }
        binding.nextButton.isEnabled =
            destination is WithdrawDestination.Invoice || destination is WithdrawDestination.LightningAddress
        // An invoice that names its own amount is paid for that amount, so the header says so
        // before the confirm screen does.
        showAmount((destination as? WithdrawDestination.Invoice)?.amountSats ?: typedAmount)
    }

    private fun showAmount(sats: Long) {
        binding.amountText.text = getString(R.string.withdraw_to_amount_header, WithdrawUi.sats(sats))
    }

    /**
     * The line under the field shows either what was detected or what is wrong. Moving
     * between the two can change its height, so the content below glides instead of jumping.
     */
    private fun showToStatus(helper: String? = null, error: String? = null) {
        val layout = binding.toLayout
        if ((layout.error != null) != (error != null)) WithdrawUi.animateLayoutChange(binding.root)
        layout.error = error
        if (error == null) layout.helperText = helper
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(this)
            ?.toString()
        if (text.isNullOrBlank()) {
            WithdrawUi.snackbar(binding.nextButton, getString(R.string.withdraw_paste_empty))
        } else {
            setDestinationText(text)
        }
    }

    private fun returnDestination() {
        val value = when (val d = destination) {
            is WithdrawDestination.Invoice -> d.invoice
            is WithdrawDestination.LightningAddress -> d.address
            else -> return
        }
        val confirm = intent.getBundleExtra(EXTRA_CONFIRM_ARGS)
        if (confirm != null) {
            // The confirm screen answers the keypad directly, as if the keypad had opened it.
            startActivity(
                WithdrawConfirmActivity.intent(this, confirm, value)
                    .addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)
            )
        } else {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_DESTINATION, value))
        }
        finish()
    }

    private fun chooseEcash() {
        val confirm = intent.getBundleExtra(EXTRA_CONFIRM_ARGS)
        if (confirm != null) {
            startActivity(
                WithdrawConfirmActivity.intent(this, confirm, destination = "", ecash = true)
                    .addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)
            )
        } else {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_ECASH, true))
        }
        finish()
    }

    private fun parse(raw: String): WithdrawDestination =
        WithdrawDestination.parse(raw) { lightningAddressManager.isValidLightningAddress(it) }

    companion object {
        private const val TO_FIELD_MAX_LINES = 3
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_CURRENT = "current_destination"
        const val EXTRA_DESTINATION = "destination"

        /** The confirm screen's arguments: when set, Next goes on to it instead of back. */
        const val EXTRA_CONFIRM_ARGS = "confirm_args"

        /** In: offer an ecash token even without [EXTRA_CONFIRM_ARGS] (from Confirm). */
        const val EXTRA_OFFER_ECASH = "offer_ecash"

        /** Out: an ecash token was chosen instead of a Lightning destination. */
        const val EXTRA_ECASH = "ecash"
    }
}
