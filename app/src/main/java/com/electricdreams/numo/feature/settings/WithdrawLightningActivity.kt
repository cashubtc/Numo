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
import androidx.core.view.HapticFeedbackConstantsCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import com.electricdreams.numo.R
import com.electricdreams.numo.core.network.ConnectivityMonitor
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.util.LnUrlClient
import com.electricdreams.numo.core.util.LnUrlClient.AddressLookup
import com.electricdreams.numo.databinding.ActivityWithdrawLightningBinding
import com.electricdreams.numo.feature.scanner.QRScannerActivity
import com.electricdreams.numo.ui.util.DialogHelper
import com.electricdreams.numo.ui.util.applySettingsWindowInsets

/**
 * Where a withdrawal goes: one field for a Lightning address or an invoice, with Paste and Scan
 * under it, or an ecash token instead. From the keypad, with an amount ready to send, either
 * carries on to the confirm screen in this screen's place, so Back from there returns to the
 * keypad. From To on the confirm screen it hands the choice back.
 *
 * An address is looked up here, as it is typed or as soon as it is filled in, so one with no
 * wallet behind it, or one that won't take this amount, says so on its field rather than on
 * the confirm screen.
 */
class WithdrawLightningActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWithdrawLightningBinding
    private lateinit var lightningAddressManager: LightningAddressManager
    private var destination: WithdrawDestination = WithdrawDestination.Empty
    private var typedAmount = 0L

    /** The mint paying, so an invoice it can't pay is caught here rather than on Confirm. */
    private val mintUrl: String? by lazy {
        intent.getBundleExtra(EXTRA_CONFIRM_ARGS)?.getString(WithdrawConfirmActivity.EXTRA_MINT_URL)
            ?: intent.getStringExtra(EXTRA_MINT_URL)
    }

    /** The address being looked up or last looked up, and what was found. */
    private var lookupAddress: String? = null
    private var lookup: AddressLookup? = null
    private var lookupJob: Job? = null

    /** Next was tapped while the lookup was out: carry on once it passes. */
    private var continueAfterLookup = false

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                result.data?.getStringExtra(QRScannerActivity.EXTRA_QR_VALUE)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { setDestinationText(it) }
            }
        }

    /**
     * Confirm, opened from here with the amount to send. This screen stays under it, so Back
     * from Confirm comes back here, as Back returns to the screen before. A withdrawal that
     * ended (sent, a token made, or one that may have left) is passed on to the keypad, which
     * starts over; finishing before this screen shows again, it never flashes on the way.
     */
    private val confirmLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            openingConfirm = false
            val data = result.data ?: return@registerForActivityResult
            if (result.resultCode == RESULT_OK && data.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, false)) {
                setResult(RESULT_OK, data)
                finish()
            }
        }

    /** Confirm is on its way: a second tap doesn't open another. */
    private var openingConfirm = false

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
        val address = (destination as? WithdrawDestination.LightningAddress)?.address
        if (address != lookupAddress) {
            // Something else now: an answer for the old text no longer counts.
            lookupJob?.cancel()
            lookupAddress = null
            lookup = null
            stopWaiting()
        }
        when (val d = destination) {
            WithdrawDestination.Empty -> showToStatus(helper = getString(R.string.withdraw_to_helper))
            is WithdrawDestination.LightningAddress -> {
                // Typing waits for a pause; a pasted, scanned or finished address goes at once.
                lookUp(d.address, if (showInvalid) 0L else LOOKUP_PAUSE_MS)
                showLookup()
            }
            is WithdrawDestination.Invoice -> if (mintCantPay(d)) {
                showToStatus(error = getString(R.string.withdraw_amountless_unsupported))
            } else {
                showToStatus(
                    helper = d.amountSats?.let {
                        getString(R.string.withdraw_to_detected_invoice_amount, WithdrawUi.sats(it))
                    } ?: getString(R.string.withdraw_to_detected_invoice)
                )
            }
            is WithdrawDestination.Invalid -> if (showInvalid) {
                showToStatus(error = getString(R.string.withdraw_to_invalid))
            } else {
                showToStatus(helper = getString(R.string.withdraw_to_helper))
            }
        }
        binding.nextButton.isEnabled = when (val d = destination) {
            is WithdrawDestination.Invoice -> !mintCantPay(d)
            is WithdrawDestination.LightningAddress -> true
            else -> false
        }
        // An invoice that names its own amount is paid for that amount, so the header says so
        // before the confirm screen does.
        showAmount((destination as? WithdrawDestination.Invoice)?.amountSats ?: typedAmount)
    }

    /**
     * An invoice with no amount is paid the amount typed, which a mint does only if it says it
     * pays such invoices (NUT-05). Not knowing yet, Confirm asks the mint itself.
     */
    private fun mintCantPay(invoice: WithdrawDestination.Invoice): Boolean =
        invoice.amountSats == null && WithdrawMelt.paysAmountlessInvoices(this, mintUrl) == false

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

    // ── Address lookup ────────────────────────────────────────────────────────

    private fun lookUp(address: String, afterMs: Long) {
        if (address == lookupAddress && (lookup != null || lookupJob?.isActive == true)) return
        lookupJob?.cancel()
        lookupAddress = address
        lookup = null
        // Offline, nothing can be asked; Confirm says so if it comes to that.
        if (!ConnectivityMonitor.getInstance(this).isOnlineNow()) return
        lookupJob = lifecycleScope.launch {
            delay(afterMs)
            val found = withContext(Dispatchers.IO) { LnUrlClient.lookUp(address) }
            if (address != lookupAddress) return@launch
            lookup = found
            showLookup()
            if (continueAfterLookup) {
                stopWaiting()
                if (lookupProblem() == null) {
                    returnDestination()
                } else {
                    ViewCompat.performHapticFeedback(binding.nextButton, HapticFeedbackConstantsCompat.REJECT)
                }
            }
        }
    }

    /** What the field says about the address: being checked, fine, or what is wrong. */
    private fun showLookup() {
        val problem = lookupProblem()
        when {
            problem != null -> showToStatus(error = problem)
            lookup == null && lookupJob?.isActive == true ->
                showToStatus(helper = getString(R.string.withdraw_to_checking))
            else -> showToStatus(helper = getString(R.string.withdraw_to_detected_address))
        }
    }

    /** Why the looked-up address can't take this payment, or null if it can (or isn't known). */
    private fun lookupProblem(): String? = when (val found = lookup) {
        AddressLookup.NotFound -> getString(R.string.withdraw_to_not_found)
        AddressLookup.Unreachable -> getString(R.string.withdraw_to_unreachable)
        is AddressLookup.Found -> when {
            typedAmount <= 0 -> null
            typedAmount < found.minSats -> getString(R.string.withdraw_to_min, WithdrawUi.sats(found.minSats))
            typedAmount > found.maxSats -> getString(R.string.withdraw_to_max, WithdrawUi.sats(found.maxSats))
            else -> null
        }
        null -> null
    }

    /** Next waits on a lookup still out, or asks again after one that failed. */
    private fun waitForLookup(address: String): Boolean {
        if (!ConnectivityMonitor.getInstance(this).isOnlineNow()) return false
        if (address == lookupAddress && lookup != null && lookupProblem() == null) return false
        continueAfterLookup = true
        WithdrawUi.setButtonBusy(binding.nextButton, true, getString(R.string.withdraw_next))
        if (lookup != null || lookupJob?.isActive != true) {
            lookupAddress = null
            lookUp(address, 0L)
            showLookup()
        }
        return true
    }

    private fun stopWaiting() {
        if (!continueAfterLookup) return
        continueAfterLookup = false
        WithdrawUi.setButtonBusy(binding.nextButton, false, getString(R.string.withdraw_next))
    }

    private fun returnDestination() {
        if (continueAfterLookup) return
        if ((destination as? WithdrawDestination.Invoice)?.let(::mintCantPay) == true) return
        (destination as? WithdrawDestination.LightningAddress)?.let { if (waitForLookup(it.address)) return }
        val value = when (val d = destination) {
            is WithdrawDestination.Invoice -> d.invoice
            is WithdrawDestination.LightningAddress -> d.address
            else -> return
        }
        val confirm = intent.getBundleExtra(EXTRA_CONFIRM_ARGS)
        if (confirm != null) {
            openConfirm(WithdrawConfirmActivity.intent(this, confirm, value, fromTo = true))
            return
        }
        setResult(RESULT_OK, Intent().putExtra(EXTRA_DESTINATION, value))
        finish()
    }

    /**
     * A token needs no fee or route, so there is no Confirm screen to review: one sheet asks,
     * saying what a token means before any money leaves, as Cash App asks before money goes.
     */
    private fun chooseEcash() {
        DialogHelper.showConfirmation(
            this,
            DialogHelper.ConfirmationConfig(
                title = getString(R.string.withdraw_ecash_sheet_title),
                message = getString(R.string.withdraw_ecash_sheet_message, WithdrawUi.sats(typedAmount)),
                confirmText = getString(R.string.withdraw_ecash_create),
                onConfirm = { createToken() },
            )
        )
    }

    /**
     * The token screen makes the token, saves it and shows it, and the keypad starts over. From
     * Confirm, Confirm makes it, as it knows the mint.
     */
    private fun createToken() {
        val confirm = intent.getBundleExtra(EXTRA_CONFIRM_ARGS)
        if (confirm == null) {
            setResult(RESULT_OK, Intent().putExtra(EXTRA_ECASH, true))
            finish()
            return
        }
        startActivity(
            Intent(this, WithdrawEcashActivity::class.java)
                .putExtra(WithdrawEcashActivity.EXTRA_MINT_URL, confirm.getString(WithdrawConfirmActivity.EXTRA_MINT_URL))
                .putExtra(WithdrawEcashActivity.EXTRA_AMOUNT, confirm.getLong(WithdrawConfirmActivity.EXTRA_AMOUNT))
        )
        // A token has no destination for the keypad to show.
        setResult(
            RESULT_OK,
            Intent().putExtra(EXTRA_DESTINATION, "").putExtra(WithdrawConfirmActivity.EXTRA_ENDED, true)
        )
        finish()
    }

    private fun openConfirm(intent: Intent) {
        if (openingConfirm) return
        openingConfirm = true
        confirmLauncher.launch(intent)
    }

    private fun parse(raw: String): WithdrawDestination =
        WithdrawDestination.parse(raw) { lightningAddressManager.isValidLightningAddress(it) }

    companion object {
        private const val TO_FIELD_MAX_LINES = 3

        // A pause in typing long enough to mean the address is finished.
        private const val LOOKUP_PAUSE_MS = 500L
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_CURRENT = "current_destination"
        const val EXTRA_DESTINATION = "destination"

        /** The confirm screen's arguments: when set, Next goes on to it instead of back. */
        const val EXTRA_CONFIRM_ARGS = "confirm_args"

        /** In: the mint paying, when there are no [EXTRA_CONFIRM_ARGS] (from Confirm). */
        const val EXTRA_MINT_URL = "mint_url"

        /** In: offer an ecash token even without [EXTRA_CONFIRM_ARGS] (from Confirm). */
        const val EXTRA_OFFER_ECASH = "offer_ecash"

        /** Out, to Confirm: an ecash token was chosen and confirmed instead. */
        const val EXTRA_ECASH = "ecash"
    }
}
