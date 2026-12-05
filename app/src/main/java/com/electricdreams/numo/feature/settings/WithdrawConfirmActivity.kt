package com.electricdreams.numo.feature.settings

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.animation.PathInterpolator
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.HapticFeedbackConstantsCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.cashudevkit.FfiException
import org.cashudevkit.MeltQuote

import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.dev.WalletLogger
import com.electricdreams.numo.core.network.ConnectivityMonitor
import com.electricdreams.numo.core.update.holdPaymentScreen
import com.electricdreams.numo.core.update.launchPaymentOperation
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.databinding.ActivityWithdrawConfirmBinding
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.autowithdraw.WithdrawHistoryEntry
import com.electricdreams.numo.ui.util.applySettingsWindowInsets
import com.electricdreams.numo.ui.util.isAnimationEnabled

/**
 * Confirms a withdrawal on its own screen, the step after To. Over Lightning it fetches the fee
 * as it opens, the fee row's bolt a spinner until it lands, sends in place, and keeps every
 * outcome here: a refusal offers Try again, an invoice the mint won't pay offers somewhere
 * else, and once a payment might have left (pending, or the mint stopped answering) nothing
 * offers to send again. A paid withdrawal goes on to checkout's result
 * screen. An ecash token chosen on To (after its own sheet) goes straight on to the token.
 *
 * To only says where it goes: it was chosen on the step before, and Back changes it. Opened
 * from To, To stays behind this screen, so Back (or Send somewhere else) returns there; opened
 * from the keypad (a scanned invoice), Send somewhere else opens To on top.
 *
 * The keypad hears back where the money went, and whether the withdrawal ended, so it shows
 * the destination it ended on and starts over after a withdrawal.
 */
class WithdrawConfirmActivity : AppCompatActivity() {

    private enum class State { QUOTING, QUOTE_FAILED, INSUFFICIENT, READY, SENDING, REFUSED, PENDING, UNCONFIRMED }

    /** Why there is no fee to show, in the merchant's terms rather than the mint's. */
    private enum class QuoteProblem {
        /** The device has no internet. */
        OFFLINE,

        /** The Lightning address's own server didn't answer (a typo, or it is down). */
        ADDRESS,

        /** The mint answered and won't pay it (an expired or paid invoice, an amount limit). */
        DECLINED,

        /** The mint itself didn't answer. */
        MINT,
    }

    private lateinit var binding: ActivityWithdrawConfirmBinding
    private lateinit var lightningAddressManager: LightningAddressManager

    private lateinit var mintUrl: String
    private lateinit var destination: WithdrawDestination

    /** The token screen was opened: the money is leaving as a token. */
    private var tokenStarted = false

    /** Whether the fee row shows its spinner, or null before it first draws. */
    private var feeLoading: Boolean? = null
    private var typedAmount = 0L
    private var amount = 0L
    private var balance = 0L

    private var quoteId: String? = null
    private var feeReserve: Long? = null
    private var historyEntryId: String? = null
    private var state = State.QUOTING
    private var quoteProblem = QuoteProblem.MINT
    private var quoteJob: Job? = null

    /** An outcome or a token's terms is showing over the button. */
    private var footnoteShown = false

    /** The rows' own value color, which a row at fault leaves for red and returns to. */
    private lateinit var rowValueColors: ColorStateList

    /** While a payment is in flight Back waits: nothing on this screen can change it. */
    private val holdWhileSending = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = Unit
    }

    private val toLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode != RESULT_OK || data == null) return@registerForActivityResult
            // A token, already confirmed on To's sheet: made now, for the amount typed.
            if (data.getBooleanExtra(WithdrawLightningActivity.EXTRA_ECASH, false)) {
                createToken()
                return@registerForActivityResult
            }
            val parsed = parse(data.getStringExtra(WithdrawLightningActivity.EXTRA_DESTINATION).orEmpty())
            if (parsed is WithdrawDestination.Invoice || parsed is WithdrawDestination.LightningAddress) {
                changeDestination(parsed)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!holdPaymentScreen()) return
        // Android can restore this screen without the POS having started the wallet.
        CashuWalletManager.init(this)
        binding = ActivityWithdrawConfirmBinding.inflate(layoutInflater)
        setContentView(binding.root)
        rowValueColors = binding.toValue.textColors
        applySettingsWindowInsets(this, binding.root)
        lightningAddressManager = LightningAddressManager.getInstance(this)

        mintUrl = intent.getStringExtra(EXTRA_MINT_URL).orEmpty()
        typedAmount = intent.getLongExtra(EXTRA_AMOUNT, 0)
        balance = intent.getLongExtra(EXTRA_BALANCE, 0)
        val raw = savedInstanceState?.getString(STATE_DESTINATION) ?: intent.getStringExtra(EXTRA_DESTINATION)
        destination = parse(raw.orEmpty())
        amount = amountFor(destination)

        binding.topBar.onNavClick { onBackPressedDispatcher.onBackPressed() }
        onBackPressedDispatcher.addCallback(this, holdWhileSending)
        binding.sendButton.setOnClickListener { onPrimaryAction() }
        bindStatic(intent.getBooleanExtra(EXTRA_SHOW_FROM, false))

        if (savedInstanceState != null) {
            quoteId = savedInstanceState.getString(STATE_QUOTE_ID)
            feeReserve = savedInstanceState.getLong(STATE_FEE_RESERVE, -1).takeIf { it >= 0 }
            historyEntryId = savedInstanceState.getString(STATE_HISTORY_ID)
            val saved = State.valueOf(savedInstanceState.getString(STATE_NAME, State.QUOTING.name))
            // Recreated mid-send: the melt finishes in the background, but this screen can no
            // longer know how, so it must not offer to send again.
            state = if (saved == State.SENDING) State.UNCONFIRMED else saved
            quoteProblem = QuoteProblem.valueOf(savedInstanceState.getString(STATE_PROBLEM, QuoteProblem.MINT.name))
            bindFee()
            render()
            if (state == State.QUOTING) fetchQuote()
        } else {
            render()
            startQuote()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_DESTINATION, raw(destination))
        outState.putString(STATE_QUOTE_ID, quoteId)
        outState.putLong(STATE_FEE_RESERVE, feeReserve ?: -1)
        outState.putString(STATE_HISTORY_ID, historyEntryId)
        outState.putString(STATE_NAME, state.name)
        outState.putString(STATE_PROBLEM, quoteProblem.name)
    }

    private fun bindStatic(showFrom: Boolean) {
        binding.fromRow.visibility = if (showFrom) View.VISIBLE else View.GONE
        binding.fromValue.text = MintManager.getInstance(this).getMintDisplayName(mintUrl)
        bindDestination()
    }

    /** The amount, its price and where it goes: what To can change. */
    private fun bindDestination() {
        binding.topBar.setTitle(getString(R.string.withdraw_send_title))
        binding.amountText.text = WithdrawUi.sats(amount)
        // Without a price yet, no fiat line: "$0.00" under a real amount would be wrong.
        val priceWorker = BitcoinPriceWorker.getInstance(this)
        val hasPrice = priceWorker.getCurrentPrice() > 0
        binding.fiatText.visibility = if (hasPrice) View.VISIBLE else View.INVISIBLE
        if (hasPrice) binding.fiatText.text = priceWorker.formatFiatAmount(priceWorker.satoshisToFiat(amount))
        binding.toValue.text = destinationLabel()
        bindFee()
    }

    /** The mint reserves the fee up front and refunds what routing didn't use: both are upper bounds. */
    private fun bindFee() {
        val fee = feeReserve
        val loading = fee == null && state == State.QUOTING
        val landed = feeLoading == true && !loading
        showFeeLoading(loading)
        when {
            fee == null -> {
                binding.feeValue.text = getString(
                    if (state == State.QUOTE_FAILED) R.string.withdraw_fee_unknown else R.string.withdraw_fee_loading
                )
                binding.totalValue.text = WithdrawUi.sats(amount)
                // Its line is held while the quote is out, so the fee landing moves nothing.
                binding.feeNote.visibility = View.INVISIBLE
            }
            fee > 0 -> {
                binding.feeValue.text = getString(R.string.withdraw_row_fee_value, WithdrawUi.sats(fee))
                binding.totalValue.text = getString(R.string.withdraw_row_fee_value, WithdrawUi.sats(amount + fee))
                binding.feeNote.visibility = View.VISIBLE
            }
            else -> {
                binding.feeValue.text = WithdrawUi.sats(0)
                binding.totalValue.text = WithdrawUi.sats(amount)
                binding.feeNote.visibility = View.INVISIBLE
            }
        }
        // What the fee changes arrives together, fading in where it stands: these are numbers
        // to read, so they don't move.
        if (landed && isAnimationEnabled()) {
            WithdrawUi.settleIn(listOf(binding.feeValue, binding.feeNote, binding.totalValue), distancePx = 0f)
        }
    }

    /**
     * While the mint works out the fee, the fee row's bolt is a spinner. When the fee lands the
     * spinner draws its ring in toward the centre, Material's own hide, and the bolt grows out
     * of that centre; asking again turns it back. Remove animations swaps them at once.
     */
    private fun showFeeLoading(loading: Boolean) {
        if (feeLoading == loading) return
        val first = feeLoading == null
        feeLoading = loading
        val spinner = binding.feeSpinner
        val bolt = binding.feeIcon
        bolt.animate().cancel()
        if (first || !isAnimationEnabled() || !binding.root.isAttachedToWindow) {
            spinner.visibility = if (loading) View.VISIBLE else View.GONE
            bolt.alpha = if (loading) 0f else 1f
            bolt.scaleX = 1f
            bolt.scaleY = 1f
            return
        }
        if (loading) {
            spinner.show()
            bolt.animate().alpha(0f).scaleX(FEE_ICON_SCALE).scaleY(FEE_ICON_SCALE)
                .setDuration(FEE_ICON_EXIT_MS).setInterpolator(standardInterpolator).start()
        } else {
            spinner.hide()
            bolt.alpha = 0f
            bolt.scaleX = FEE_ICON_SCALE
            bolt.scaleY = FEE_ICON_SCALE
            bolt.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(FEE_REVEAL_MS).setInterpolator(enterInterpolator).start()
        }
    }

    // ── Destination ───────────────────────────────────────────────────────────

    private fun openToScreen() {
        if (intent.getBooleanExtra(EXTRA_FROM_TO, false)) {
            // To is right behind this screen, still showing where it goes: changing that is
            // going back to it. Only a refused invoice asks, before anything has left.
            setResult(RESULT_OK, Intent().putExtra(EXTRA_DESTINATION, raw(destination)).putExtra(EXTRA_ENDED, false))
            finish()
            return
        }
        val current = raw(destination).ifBlank { lightningAddressManager.getLightningAddress() }
        toLauncher.launch(
            Intent(this, WithdrawLightningActivity::class.java)
                .putExtra(WithdrawLightningActivity.EXTRA_AMOUNT, typedAmount)
                .putExtra(WithdrawLightningActivity.EXTRA_CURRENT, current)
                .putExtra(WithdrawLightningActivity.EXTRA_OFFER_ECASH, true)
                .putExtra(WithdrawLightningActivity.EXTRA_MINT_URL, mintUrl)
        )
    }

    /** Somewhere else, from To: a new quote, and a new record if this one was already tried. */
    private fun changeDestination(parsed: WithdrawDestination) {
        if (parsed == destination) return
        destination = parsed
        startOver()
    }

    private fun startOver() {
        quoteJob?.cancel()
        amount = amountFor(destination)
        quoteId = null
        feeReserve = null
        historyEntryId = null
        hideFootnote()
        bindDestination()
        startQuote()
    }

    /** An invoice that names its own amount is paid for that amount. */
    private fun amountFor(d: WithdrawDestination): Long =
        (d as? WithdrawDestination.Invoice)?.amountSats ?: typedAmount

    // ── Quote ─────────────────────────────────────────────────────────────────

    /**
     * A quote for an amount the balance can't cover would only be refused, so it isn't asked
     * for.
     */
    private fun startQuote() {
        if (amount > balance) setState(State.INSUFFICIENT) else fetchQuote()
    }

    /** Asks the mint for a quote; [thenSend] carries on to the melt when the fee hasn't grown. */
    private fun fetchQuote(thenSend: Boolean = false) {
        val previousFee = feeReserve
        quoteJob?.cancel()
        setState(if (thenSend) State.SENDING else State.QUOTING)
        quoteJob = lifecycleScope.launchPaymentOperation {
            val quote: MeltQuote = try {
                WithdrawMelt.quote(this@WithdrawConfirmActivity, mintUrl, destination, amount)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to get melt quote", e)
                quoteProblem = problemFor(e)
                setState(if (thenSend) State.REFUSED else State.QUOTE_FAILED)
                if (thenSend) WithdrawUi.snackbar(binding.sendButton, getString(R.string.withdraw_error_quote))
                return@launchPaymentOperation
            }
            WalletLogger.log("OUT", quote.amount.value.toLong(), mintUrl, "Melt quote requested")
            val fee = quote.feeReserve.value.toLong()
            quoteId = quote.id
            feeReserve = fee
            bindFee()
            when {
                amount + fee > balance -> setState(State.INSUFFICIENT)
                // A retry whose fee went up asks again before sending.
                thenSend && previousFee != null && fee > previousFee -> {
                    setState(State.READY)
                    WithdrawUi.snackbar(binding.sendButton, getString(R.string.withdraw_fee_changed))
                }
                thenSend -> melt()
                else -> setState(State.READY)
            }
        }
    }

    /**
     * What went wrong, from the failure's own words. A mint that says it can't pay an invoice
     * with no amount was always going to refuse one. A Lightning address is looked up on its own
     * server before the mint is asked, and CDK names that step. A NUT code, or an error response
     * CDK has no name for (a mint's Lightning backend failing answers that way), means the mint
     * answered and said no; anything else is the mint not answering. Offline trumps them all.
     */
    private fun problemFor(error: Exception): QuoteProblem {
        val code = (error as? FfiException.Cdk)?.code?.toInt()
        val message = error.message.orEmpty()
        return when {
            !ConnectivityMonitor.getInstance(this).isOnlineNow() -> QuoteProblem.OFFLINE
            isAmountless() && WithdrawMelt.paysAmountlessInvoices(this, mintUrl) == false -> QuoteProblem.DECLINED
            code != null && code in NUT_ERROR_CODES -> QuoteProblem.DECLINED
            destination is WithdrawDestination.LightningAddress &&
                message.contains(LIGHTNING_ADDRESS_STEP, ignoreCase = true) -> QuoteProblem.ADDRESS
            message.contains(UNKNOWN_ERROR_RESPONSE, ignoreCase = true) -> QuoteProblem.DECLINED
            else -> QuoteProblem.MINT
        }
    }

    private fun isAmountless() = (destination as? WithdrawDestination.Invoice)?.let { it.amountSats == null } == true

    // ── Melt ──────────────────────────────────────────────────────────────────

    private fun onPrimaryAction() {
        when (state) {
            State.READY -> melt()
            State.REFUSED -> fetchQuote(thenSend = true)
            State.QUOTE_FAILED -> if (quoteProblem == QuoteProblem.DECLINED) openToScreen() else fetchQuote()
            State.INSUFFICIENT, State.PENDING, State.UNCONFIRMED -> finish()
            State.QUOTING, State.SENDING -> Unit
        }
    }

    private fun melt() {
        val quote = quoteId ?: return
        setState(State.SENDING)
        val entryId = ensureHistoryEntry(quote)
        // From here the keypad starts over however this ends, even straight on to Sent.
        publishResult()
        val running = WithdrawMelt.start(this, mintUrl, quote, amount, destinationLabel(), entryId)
        lifecycleScope.launch {
            val result = withTimeoutOrNull(UI_WAIT_MS) { running.await() }
            if (result != null) {
                onMeltResult(result)
                return@launch
            }
            // Lightning can take minutes to settle. Free the merchant now, and keep
            // listening while this screen is open in case it resolves.
            setState(State.PENDING)
            onMeltResult(running.await())
        }
    }

    /**
     * The token screen makes the token, saves it and shows it; the keypad starts over. It is for
     * the amount typed, even when the invoice that was here named its own.
     */
    private fun createToken() {
        quoteJob?.cancel()
        tokenStarted = true
        publishResult()
        startActivity(
            Intent(this, WithdrawEcashActivity::class.java)
                .putExtra(WithdrawEcashActivity.EXTRA_MINT_URL, mintUrl)
                .putExtra(WithdrawEcashActivity.EXTRA_AMOUNT, typedAmount)
        )
        finish()
    }

    private fun ensureHistoryEntry(quote: String): String {
        val manager = AutoWithdrawManager.getInstance(this)
        historyEntryId?.let {
            manager.updateWithdrawalStatus(it, WithdrawHistoryEntry.STATUS_PENDING)
            return it
        }
        return manager.addManualWithdrawalEntry(
            mintUrl = mintUrl,
            amountSats = amount,
            feeSats = feeReserve ?: 0L,
            destination = destinationLabel(),
            destinationType = if (destination is WithdrawDestination.LightningAddress) "manual_address" else "manual_invoice",
            status = WithdrawHistoryEntry.STATUS_PENDING,
            quoteId = quote
        ).id.also { historyEntryId = it }
    }

    private fun onMeltResult(result: MeltResult) {
        when (result) {
            is MeltResult.Paid -> {
                startActivity(
                    Intent(this, WithdrawSuccessActivity::class.java)
                        .putExtra(WithdrawSuccessActivity.EXTRA_AMOUNT, amount)
                        .putExtra(WithdrawSuccessActivity.EXTRA_FEE_PAID, result.feePaid)
                        .putExtra(
                            WithdrawSuccessActivity.EXTRA_LIGHTNING_ADDRESS,
                            (destination as? WithdrawDestination.LightningAddress)?.address
                        )
                        .putExtra(WithdrawSuccessActivity.EXTRA_HISTORY_ID, historyEntryId)
                )
                finish()
            }
            MeltResult.Pending -> setState(State.PENDING)
            MeltResult.Refused -> setState(State.REFUSED)
            MeltResult.Unconfirmed -> setState(State.UNCONFIRMED)
            MeltResult.WalletUnavailable -> {
                setState(State.READY)
                WithdrawUi.snackbar(binding.sendButton, getString(R.string.withdraw_error_wallet))
            }
        }
    }

    /**
     * Keeps the keypad's answer current, so however this screen closes (Back, Done, or on to
     * Sent) the keypad shows where the money went and, once a withdrawal ended or may have
     * left, starts over.
     */
    private fun publishResult() {
        val ended = state == State.PENDING || state == State.UNCONFIRMED || historyEntryId != null || tokenStarted
        setResult(
            RESULT_OK,
            Intent()
                // A token has no destination for the keypad to show.
                .putExtra(EXTRA_DESTINATION, if (tokenStarted) "" else raw(destination))
                .putExtra(EXTRA_ENDED, ended)
        )
    }

    // ── Rendering ─────────────────────────────────────────────────────────────

    private fun setState(newState: State) {
        val wasSending = state == State.SENDING
        val wasRetrying = isRetryingQuote()
        state = newState
        // A send the mint turned down, or a retry that failed again, answers the tap that
        // started it, as Sent's confirm does.
        if ((wasSending && newState == State.REFUSED) || (wasRetrying && newState == State.QUOTE_FAILED)) {
            ViewCompat.performHapticFeedback(binding.sendButton, HapticFeedbackConstantsCompat.REJECT)
        }
        bindFee()
        render()
        publishResult()
    }

    private fun isRetryingQuote() = state == State.QUOTING && footnoteShown

    private fun render() {
        val sending = state == State.SENDING
        // A payment in flight can't be backed out of, and nothing on this screen can change it.
        holdWhileSending.isEnabled = sending
        binding.topBar.setNavEnabled(!sending)

        // Asking again after a failed quote keeps the failure in view and works in the button,
        // so its line doesn't vanish and come back for a retry that may fail the same way.
        val retrying = isRetryingQuote()
        val label = when (state) {
            State.QUOTING -> if (retrying) {
                getString(R.string.withdraw_try_again)
            } else {
                getString(R.string.withdraw_send_amount, WithdrawUi.sats(amount))
            }
            State.READY -> getString(R.string.withdraw_send_amount, WithdrawUi.sats(amount))
            State.SENDING -> getString(R.string.withdraw_sending)
            // Asking again can't change a no; the fix is somewhere else to send it.
            State.QUOTE_FAILED -> getString(
                if (quoteProblem == QuoteProblem.DECLINED) R.string.withdraw_send_elsewhere else R.string.withdraw_try_again
            )
            State.REFUSED -> getString(R.string.withdraw_try_again)
            State.INSUFFICIENT -> getString(R.string.withdraw_change_amount)
            State.PENDING, State.UNCONFIRMED -> getString(R.string.withdraw_done)
        }
        WithdrawUi.setButtonBusy(binding.sendButton, sending || retrying, label)
        binding.sendButton.isEnabled = state != State.QUOTING || retrying
        if (sending) binding.sendButton.isEnabled = true
        binding.sendButton.isClickable = !sending && state != State.QUOTING

        // The row at fault turns red, so the eye lands on what to fix.
        val destinationAtFault = state == State.QUOTE_FAILED &&
            (quoteProblem == QuoteProblem.ADDRESS || quoteProblem == QuoteProblem.DECLINED)
        binding.toValue.setTextColor(if (destinationAtFault) errorColor() else rowValueColors)
        binding.totalValue.setTextColor(if (state == State.INSUFFICIENT) errorColor() else rowValueColors)

        when (state) {
            State.QUOTE_FAILED -> showFootnote(getString(quoteProblemText()), R.color.color_error)
            State.REFUSED -> showFootnote(getString(R.string.withdraw_outcome_refused), R.color.color_error)
            State.INSUFFICIENT -> showFootnote(
                getString(R.string.withdraw_outcome_insufficient, WithdrawUi.sats((balance - (feeReserve ?: 0L)).coerceAtLeast(0))),
                R.color.color_error
            )
            // Not errors: the money may be on its way, which is said plainly, not in red.
            State.PENDING -> showFootnote(getString(R.string.withdraw_outcome_pending), R.color.color_text_primary)
            State.UNCONFIRMED -> showFootnote(getString(R.string.withdraw_outcome_unconfirmed), R.color.color_text_primary)
            // Keep an outcome visible while retrying; clear it only once ready again.
            State.SENDING, State.QUOTING -> Unit
            State.READY -> hideFootnote()
        }
    }

    private fun quoteProblemText(): Int = when (quoteProblem) {
        QuoteProblem.OFFLINE -> R.string.withdraw_outcome_offline
        QuoteProblem.ADDRESS -> R.string.withdraw_outcome_address
        QuoteProblem.DECLINED -> when {
            // Unless the mint says it pays them, the missing amount is the likeliest no.
            isAmountless() && WithdrawMelt.paysAmountlessInvoices(this, mintUrl) != true ->
                R.string.withdraw_amountless_unsupported
            destination is WithdrawDestination.Invoice -> R.string.withdraw_outcome_invoice
            else -> R.string.withdraw_outcome_declined
        }
        QuoteProblem.MINT -> R.string.withdraw_outcome_mint
    }

    private fun errorColor(): ColorStateList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.color_error))

    /**
     * One plain line over the button: no card, no icon. It grows the pinned bottom upward, so
     * nothing above it moves, and a new outcome eases in as checkout's QR does. [reveal] is
     * off for what is there from the start, such as a token's terms.
     */
    private fun showFootnote(text: String, @ColorRes color: Int, reveal: Boolean = true) {
        val footnote = binding.footnote
        footnote.text = text
        footnote.setTextColor(ContextCompat.getColor(this, color))
        footnoteShown = true
        if (footnote.isVisible) return
        footnote.isVisible = true
        if (!reveal || !isAnimationEnabled()) return
        footnote.alpha = 0f
        footnote.animate().alpha(1f).setDuration(FOOTNOTE_REVEAL_MS).setInterpolator(enterInterpolator).start()
    }

    private fun hideFootnote() {
        footnoteShown = false
        binding.footnote.animate().cancel()
        binding.footnote.alpha = 1f
        binding.footnote.visibility = View.GONE
    }

    private fun destinationLabel(): String = raw(destination)

    private fun parse(raw: String): WithdrawDestination =
        WithdrawDestination.parse(raw) { lightningAddressManager.isValidLightningAddress(it) }

    private fun raw(d: WithdrawDestination): String = when (d) {
        is WithdrawDestination.Invoice -> d.invoice
        is WithdrawDestination.LightningAddress -> d.address
        is WithdrawDestination.Invalid -> d.raw
        WithdrawDestination.Empty -> ""
    }

    companion object {
        private const val TAG = "WithdrawConfirm"
        private const val UI_WAIT_MS = 20_000L
        // Checkout's QR reveal: 180ms on Material 3's emphasized decelerate.
        private const val FOOTNOTE_REVEAL_MS = 180L

        // The fee row's bolt grows back from a little under its size, as its spinner closes.
        private const val FEE_REVEAL_MS = 180L
        private const val FEE_ICON_EXIT_MS = 120L
        private const val FEE_ICON_SCALE = 0.9f

        // NUT error codes: the mint answered and refused. CDK's own failures (a request that
        // never reached the mint, a Lightning address that didn't answer) are 50000 and up.
        private val NUT_ERROR_CODES = 10_000 until 50_000

        // How CDK names the Lightning address lookup when that step fails.
        private const val LIGHTNING_ADDRESS_STEP = "Lightning address"

        // How CDK words an error response from the mint whose code it doesn't know.
        private const val UNKNOWN_ERROR_RESPONSE = "Unknown error response"
        private val enterInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
        private val standardInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

        const val EXTRA_MINT_URL = "mint_url"
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_BALANCE = "balance"
        const val EXTRA_SHOW_FROM = "show_from"

        /** In: where to send. Out: where it ended up going, which To may have changed. */
        const val EXTRA_DESTINATION = WithdrawLightningActivity.EXTRA_DESTINATION

        /** Out: the withdrawal was sent, refused, or may have left, so the keypad starts over. */
        const val EXTRA_ENDED = "ended"

        /** In: opened from To, which stays behind this screen. */
        const val EXTRA_FROM_TO = "from_to"

        private const val STATE_DESTINATION = "destination"
        private const val STATE_PROBLEM = "quote_problem"
        private const val STATE_QUOTE_ID = "quote_id"
        private const val STATE_FEE_RESERVE = "fee_reserve"
        private const val STATE_HISTORY_ID = "history_entry_id"
        private const val STATE_NAME = "state"

        /** What this screen needs besides the destination, which the keypad or To adds. */
        fun args(mintUrl: String, amount: Long, balance: Long, showFrom: Boolean) = Bundle().apply {
            putString(EXTRA_MINT_URL, mintUrl)
            putLong(EXTRA_AMOUNT, amount)
            putLong(EXTRA_BALANCE, balance)
            putBoolean(EXTRA_SHOW_FROM, showFrom)
        }

        fun intent(
            context: Context,
            args: Bundle,
            destination: String,
            fromTo: Boolean = false,
        ): Intent =
            Intent(context, WithdrawConfirmActivity::class.java)
                .putExtras(args)
                .putExtra(EXTRA_DESTINATION, destination)
                .putExtra(EXTRA_FROM_TO, fromTo)
    }
}
