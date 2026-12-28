package com.electricdreams.numo.feature.settings

import android.content.BroadcastReceiver
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Paint
import android.os.Bundle
import android.util.Log
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.update.holdPaymentScreen
import com.electricdreams.numo.core.util.BalanceRefreshBroadcast
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.databinding.ActivityWithdrawBinding
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawSettingsActivity
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawSettingsManager
import com.electricdreams.numo.feature.scanner.QRScannerActivity
import com.electricdreams.numo.ui.util.applySettingsWindowInsets
import com.electricdreams.numo.ui.util.isAnimationEnabled

/** A mint the merchant can withdraw from, with its current balance in sats. */
data class WithdrawSource(val mintUrl: String, val balance: Long)

/**
 * Withdraw: the amount first, on the POS's keys, with the balance above it and auto-withdraw's
 * state under it. Next asks where it goes (the saved Lightning address filled in, another
 * address or invoice, or an ecash token), then Confirm. A scanned invoice goes straight to
 * Confirm, at once if it names its amount.
 */
class WithdrawActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWithdrawBinding
    private lateinit var keypad: WithdrawKeypad
    private lateinit var lightningAddressManager: LightningAddressManager

    private var funded: List<WithdrawSource> = emptyList()
    private var source: WithdrawSource? = null

    /** Where this withdrawal goes when it isn't the saved address: scanned, pasted or typed. */
    private var destination: WithdrawDestination? = null

    private val scanLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val raw = result.data?.getStringExtra(QRScannerActivity.EXTRA_QR_VALUE)
            if (result.resultCode == RESULT_OK && !raw.isNullOrBlank()) onScanned(raw)
        }

    /** Set between launching To or Confirm and coming back, so a double tap opens one. */
    private var opening = false

    /**
     * To and Confirm both answer here: To with where to send, when it was opened without an
     * amount to carry on with, or passing on Confirm's answer once a withdrawal ended; Confirm,
     * opened from here, with where the money went and whether the withdrawal ended.
     */
    private val sendLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            opening = false
            if (result.resultCode == RESULT_OK) result.data?.let(::takeAnswer)
        }

    private val balanceRefreshReceiver: BroadcastReceiver =
        BalanceRefreshBroadcast.createReceiver { reason ->
            Log.d(TAG, "Balance refresh broadcast received: $reason")
            loadBalances()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!holdPaymentScreen()) return
        // Android can restore this screen without the POS having started the wallet.
        CashuWalletManager.init(this)
        binding = ActivityWithdrawBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)

        lightningAddressManager = LightningAddressManager.getInstance(this)
        keypad = WithdrawKeypad(
            this,
            binding.keypad,
            onChanged = { onAmountTyped() },
            maxProvider = { maxSendable() },
            onMax = { revealAmount() },
        )

        binding.topBar.onNavClick { finish() }
        binding.topBar.onActionClick { scanLauncher.launch(scanIntent()) }
        binding.availableText.setOnClickListener { chooseSource() }
        binding.autoWithdrawStatus.setOnClickListener {
            startActivity(Intent(this, AutoWithdrawSettingsActivity::class.java))
        }
        binding.toText.setOnClickListener { openToScreen() }
        binding.nextButton.setOnClickListener { onNext() }

        savedInstanceState?.let { state ->
            state.getString(STATE_DESTINATION)?.let { destination = parse(it).takeIf(::isPayable) }
            keypad.set(state.getLong(STATE_AMOUNT))
        }
        render()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_AMOUNT, keypad.value)
        destination?.let { outState.putString(STATE_DESTINATION, raw(it)) }
    }

    override fun onStart() {
        super.onStart()
        BalanceRefreshBroadcast.register(this, balanceRefreshReceiver)
    }

    override fun onStop() {
        super.onStop()
        BalanceRefreshBroadcast.unregister(this, balanceRefreshReceiver)
    }

    override fun onResume() {
        super.onResume()
        opening = false
        if (isFinishing) return
        bindAutoWithdraw()
        loadBalances()
    }

    // ── Balance ────────────────────────────────────────────────────────────────

    private fun loadBalances() {
        // Until the wallet is up there is no balance to show, and "0 sat" would be wrong.
        if (CashuWalletManager.getWallet() == null) return
        lifecycleScope.launch {
            val balances = try {
                withContext(Dispatchers.IO) { CashuWalletManager.getAllMintBalances() }
            } catch (e: Exception) {
                Log.e(TAG, "Unable to load balances", e)
                return@launch
            }
            funded = balances.filterValues { it > 0 }
                .map { (url, balance) -> WithdrawSource(url, balance) }
                .sortedByDescending { it.balance }
            source = funded.firstOrNull { it.mintUrl == source?.mintUrl } ?: funded.firstOrNull()
            render()
        }
    }

    private fun chooseSource() {
        if (funded.size < 2) return
        val mintManager = MintManager.getInstance(this)
        val labels = funded.map {
            getString(R.string.withdraw_source_option, sourceName(it.mintUrl), WithdrawUi.sats(it.balance))
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.withdraw_from_label)
            .setSingleChoiceItems(labels, funded.indexOf(source)) { dialog, which ->
                source = funded[which]
                render()
                dialog.dismiss()
            }
            .show()
    }

    /** A mint's name, with its host when another funded mint goes by the same name. */
    private fun sourceName(mintUrl: String): String {
        val mintManager = MintManager.getInstance(this)
        val name = mintManager.getMintDisplayName(mintUrl)
        val shared = funded.any { it.mintUrl != mintUrl && mintManager.getMintDisplayName(it.mintUrl) == name }
        if (!shared) return name
        val host = mintUrl.removePrefix("https://").removePrefix("http://").removeSuffix("/")
        return getString(R.string.withdraw_source_name_host, name, host)
    }

    /** Leaves room for Lightning routing fees, which the mint reserves up front. */
    private fun maxSendable(): Long = ((source?.balance ?: 0L) * (1 - FEE_BUFFER_PERCENT)).toLong()

    // ── Amount and destination ────────────────────────────────────────────────

    private fun onAmountTyped() {
        // A key typed while Max's amount is still arriving lands at once: typing never waits.
        WithdrawUi.settle(binding.amountText, binding.fiatText)
        // An invoice fixes its own amount; typing a different one means a new destination.
        val invoiceAmount = (destination as? WithdrawDestination.Invoice)?.amountSats
        if (invoiceAmount != null && invoiceAmount != keypad.value) destination = null
        render()
    }

    /**
     * Max swaps the whole amount at once, which would otherwise just blink to a new number.
     * It settles down into place instead, from the balance it came from, the fiat a beat
     * behind. Typed digits stay instant: they come tens at a time and must keep up.
     */
    private fun revealAmount() {
        if (!isAnimationEnabled()) return
        WithdrawUi.settleIn(listOf(binding.amountText, binding.fiatText), resources.getDimension(R.dimen.space_s))
    }

    private fun onScanned(raw: String) {
        val parsed = parse(raw)
        if (!isPayable(parsed)) {
            WithdrawUi.snackbar(binding.nextButton, getString(R.string.withdraw_scan_unusable))
            return
        }
        // An invoice with no amount is paid the amount typed, which this mint has said it won't
        // do: said here, where it was scanned, rather than on Confirm a step later.
        if (parsed is WithdrawDestination.Invoice && parsed.amountSats == null &&
            WithdrawMelt.paysAmountlessInvoices(this, source?.mintUrl) == false
        ) {
            WithdrawUi.snackbar(binding.nextButton, getString(R.string.withdraw_amountless_unsupported))
            return
        }
        useDestination(parsed)
        // An invoice that names its amount has nothing left to type.
        if (parsed is WithdrawDestination.Invoice && parsed.amountSats != null) openConfirm()
    }

    private fun useDestination(parsed: WithdrawDestination) {
        destination = parsed
        if (parsed is WithdrawDestination.Invoice) parsed.amountSats?.let { keypad.set(it) }
        // The saved address is also where auto-withdraw sends, so a one-off payment never
        // replaces it; it only fills it in when none is set yet.
        if (parsed is WithdrawDestination.LightningAddress && !lightningAddressManager.hasLightningAddress()) {
            lightningAddressManager.setLightningAddress(parsed.address)
        }
        render()
    }

    private fun savedAddress(): WithdrawDestination.LightningAddress? =
        lightningAddressManager.getLightningAddress()
            .takeIf { lightningAddressManager.isValidLightningAddress(it) }
            ?.let { WithdrawDestination.LightningAddress(it) }

    /**
     * Next asks where it goes, with the saved address filled in, so an ecash token is always
     * on offer and an address is looked up before Confirm. Only a scanned invoice, which
     * already says everything about where it goes, goes straight to Confirm.
     */
    private fun onNext() {
        if (destination is WithdrawDestination.Invoice) openConfirm() else openToScreen()
    }

    /** With an amount ready to send, To's Next carries on to Confirm; otherwise it comes back. */
    private fun openToScreen() {
        if (opening) return
        opening = true
        sendLauncher.launch(
            Intent(this, WithdrawLightningActivity::class.java)
                .putExtra(WithdrawLightningActivity.EXTRA_AMOUNT, keypad.value)
                .putExtra(WithdrawLightningActivity.EXTRA_CURRENT, destination?.let(::raw) ?: savedAddress()?.address)
                .apply { confirmArgs()?.let { putExtra(WithdrawLightningActivity.EXTRA_CONFIRM_ARGS, it) } }
        )
    }

    private fun openConfirm() {
        val target = destination ?: savedAddress() ?: return
        val args = confirmArgs(target) ?: return
        if (opening) return
        opening = true
        sendLauncher.launch(WithdrawConfirmActivity.intent(this, args, raw(target)))
    }

    /** What Confirm needs besides the destination, or null when there is nothing to send. */
    private fun confirmArgs(target: WithdrawDestination? = null): Bundle? {
        val from = source ?: return null
        val amount = (target as? WithdrawDestination.Invoice)?.amountSats ?: keypad.value
        if (amount <= 0 || amount > from.balance) return null
        return WithdrawConfirmActivity.args(from.mintUrl, keypad.value, from.balance, showFrom = funded.size > 1)
    }

    // ── After a withdrawal ────────────────────────────────────────────────────

    /**
     * Sent comes straight back here and closes To on the way, before To can pass Confirm's
     * answer on, so Sent brings that answer itself.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!isFinishing) takeAnswer(intent)
    }

    private fun takeAnswer(answer: Intent) {
        answer.getStringExtra(WithdrawConfirmActivity.EXTRA_DESTINATION)
            ?.let(::parse)
            ?.takeIf(::isPayable)
            // The saved address is where Next goes anyway; only something else is shown.
            ?.takeIf { it != (destination ?: savedAddress()) }
            ?.let(::useDestination)
        if (answer.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, false)) onWithdrawalFinished()
    }

    /** Sent, refused or on its way: the keypad starts over, and the balance has changed. */
    private fun onWithdrawalFinished() {
        destination = null
        keypad.set(0)
        loadBalances()
    }

    // ── Rendering ─────────────────────────────────────────────────────────────

    private fun render() {
        val from = source
        val amount = keypad.value
        val loaded = CashuWalletManager.getWallet() != null && (from != null || funded.isEmpty())

        // The balance line, or why the amount is too much; with two funded mints it picks one.
        val tooMuch = from != null && amount > from.balance
        binding.availableText.visibility = if (loaded) View.VISIBLE else View.INVISIBLE
        binding.availableText.text = when {
            from == null -> getString(R.string.withdraw_hub_empty)
            tooMuch -> getString(R.string.withdraw_amount_too_large, WithdrawUi.sats(from.balance))
            funded.size > 1 -> getString(R.string.withdraw_available_in, WithdrawUi.sats(from.balance), sourceName(from.mintUrl))
            else -> getString(R.string.withdraw_available, WithdrawUi.sats(from.balance))
        }
        binding.availableText.setTextColor(getColor(if (tooMuch) R.color.color_error else R.color.color_text_secondary))
        binding.availableText.isClickable = funded.size > 1
        // Picking a mint makes the line a link: underlined, as links are, rather than a chevron.
        val flags = binding.availableText.paintFlags
        binding.availableText.paintFlags = if (funded.size > 1 && !tooMuch) {
            flags or Paint.UNDERLINE_TEXT_FLAG
        } else {
            flags and Paint.UNDERLINE_TEXT_FLAG.inv()
        }

        val target = destination
        binding.toText.visibility = if (target != null) View.VISIBLE else View.INVISIBLE
        if (target != null) {
            binding.toText.text = when (target) {
                is WithdrawDestination.LightningAddress -> getString(R.string.withdraw_to_value, target.address)
                else -> getString(R.string.withdraw_to_value, getString(R.string.withdraw_recent_invoice))
            }
        }

        binding.amountText.text = WithdrawUi.sats(amount)
        binding.amountText.setTextColor(
            getColor(if (amount == 0L) R.color.color_text_tertiary else R.color.color_text_primary)
        )
        // Without a price yet, no fiat line: "$0.00" under a real amount would be wrong.
        // INVISIBLE keeps its height, so the price arriving moves nothing.
        val priceWorker = BitcoinPriceWorker.getInstance(this)
        val hasPrice = priceWorker.getCurrentPrice() > 0
        binding.fiatText.visibility = if (hasPrice) View.VISIBLE else View.INVISIBLE
        if (hasPrice) binding.fiatText.text = priceWorker.formatFiatAmount(priceWorker.satoshisToFiat(amount))
        keypad.setMaxEnabled(maxSendable() > 0)

        val sendable = from != null && amount in 1..from.balance
        binding.nextButton.isEnabled = sendable
    }

    private fun bindAutoWithdraw() {
        val settings = AutoWithdrawSettingsManager.getInstance(this)
        val hasAddress = lightningAddressManager.isValidLightningAddress(settings.getDefaultLightningAddress())
        // The dot shows the state at a glance; the words say it too, for TalkBack and color blindness.
        val (status, dot) = when {
            !settings.isGloballyEnabled() -> getString(R.string.withdraw_auto_status_off) to R.color.color_text_tertiary
            // Switched on but with nowhere to send, the rule never runs; say so.
            !hasAddress -> getString(R.string.withdraw_auto_status_needs_address) to R.color.color_error
            else -> getString(R.string.withdraw_auto_status_on, WithdrawUi.sats(settings.getDefaultThreshold())) to
                R.color.color_primary
        }
        binding.autoWithdrawStatus.text = status
        binding.autoWithdrawStatus.chipIconTint = ColorStateList.valueOf(getColor(dot))
    }

    private fun scanIntent() = Intent(this, QRScannerActivity::class.java)
        .putExtra(QRScannerActivity.EXTRA_TITLE, getString(R.string.withdraw_scan_qr))

    private fun parse(raw: String): WithdrawDestination =
        WithdrawDestination.parse(raw) { lightningAddressManager.isValidLightningAddress(it) }

    private fun isPayable(d: WithdrawDestination) =
        d is WithdrawDestination.Invoice || d is WithdrawDestination.LightningAddress

    private fun raw(d: WithdrawDestination): String = when (d) {
        is WithdrawDestination.Invoice -> d.invoice
        is WithdrawDestination.LightningAddress -> d.address
        is WithdrawDestination.Invalid -> d.raw
        WithdrawDestination.Empty -> ""
    }

    companion object {
        private const val TAG = "WithdrawActivity"
        private const val FEE_BUFFER_PERCENT = 0.02
        private const val STATE_AMOUNT = "amount"
        private const val STATE_DESTINATION = "destination"
    }
}
