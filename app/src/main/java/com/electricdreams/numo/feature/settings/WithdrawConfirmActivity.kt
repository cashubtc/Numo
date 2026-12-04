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
 * as it opens, sends in place, and keeps every outcome here: a refusal offers Try again, To
 * sends it somewhere else, and once a payment might have left (pending, or the mint stopped
 * answering) nothing offers to send again. A paid withdrawal goes on to checkout's result
 * screen. As an ecash token it says what a token means, and Create token goes on to the token.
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

    /** An ecash token instead of [destination]; To can switch between the two. */
    private var ecash = false

    /** The token screen was opened: the money is leaving as a token. */
    private var tokenStarted = false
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
            if (data.getBooleanExtra(WithdrawLightningActivity.EXTRA_ECASH, false)) {
                changeToEcash()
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
        ecash = savedInstanceState?.getBoolean(STATE_ECASH) ?: intent.getBooleanExtra(EXTRA_ECASH, false)
        amount = amountFor(destination)

        binding.topBar.onNavClick { onBackPressedDispatcher.onBackPressed() }
        onBackPressedDispatcher.addCallback(this, holdWhileSending)
        binding.toRow.setOnClickListener { openToScreen() }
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
        outState.putBoolean(STATE_ECASH, ecash)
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
        binding.topBar.setTitle(getString(if (ecash) R.string.withdraw_ecash_title else R.string.withdraw_send_title))
        binding.amountText.text = WithdrawUi.sats(amount)
        // Without a price yet, no fiat line: "$0.00" under a real amount would be wrong.
        val priceWorker = BitcoinPriceWorker.getInstance(this)
        val hasPrice = priceWorker.getCurrentPrice() > 0
        binding.fiatText.visibility = if (hasPrice) View.VISIBLE else View.INVISIBLE
        if (hasPrice) binding.fiatText.text = priceWorker.formatFiatAmount(priceWorker.satoshisToFiat(amount))
        binding.toValue.text = if (ecash) getString(R.string.withdraw_ecash_result_caption) else destinationLabel()
        // A token goes over no network: no fee to fetch, so no fee or total rows. It is a
        // bearer note, which the line over Create token says on every screen size.
        binding.feeRow.isVisible = !ecash
        binding.totalRow.isVisible = !ecash
        bindFee()
    }

    /** The mint reserves the fee up front and refunds what routing didn't use: both are upper bounds. */
    private fun bindFee() {
        val fee = feeReserve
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
    }

    // ── Destination ───────────────────────────────────────────────────────────

    private fun openToScreen() {
        // From a token back to Lightning, the field starts on the saved address.
        val current = raw(destination).ifBlank { lightningAddressManager.getLightningAddress() }
        toLauncher.launch(
            Intent(this, WithdrawLightningActivity::class.java)
                .putExtra(WithdrawLightningActivity.EXTRA_AMOUNT, typedAmount)
                .putExtra(WithdrawLightningActivity.EXTRA_CURRENT, current)
                .putExtra(WithdrawLightningActivity.EXTRA_OFFER_ECASH, true)
        )
    }

    /** Somewhere else, from To: a new quote, and a new record if this one was already tried. */
    private fun changeDestination(parsed: WithdrawDestination) {
        if (parsed == destination && !ecash) return
        destination = parsed
        ecash = false
        startOver()
    }

    /** A token instead, from To. */
    private fun changeToEcash() {
        if (ecash) return
        ecash = true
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

    /** An invoice that names its own amount is paid for that amount; a token, the one typed. */
    private fun amountFor(d: WithdrawDestination): Long =
        (d as? WithdrawDestination.Invoice)?.amountSats?.takeUnless { ecash } ?: typedAmount

    // ── Quote ─────────────────────────────────────────────────────────────────

    /**
     * A quote for an amount the balance can't cover would only be refused, so it isn't asked
     * for. A token needs none: it is ready at once.
     */
    private fun startQuote() {
        when {
            amount > balance -> setState(State.INSUFFICIENT)
            ecash -> setState(State.READY)
            else -> fetchQuote()
        }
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
     * What went wrong, from the failure's own words. A Lightning address is looked up on its
     * own server before the mint is asked, and CDK names that step; a NUT code means the mint
     * answered and said no; anything else is the mint not answering. Offline trumps them all.
     */
    private fun problemFor(error: Exception): QuoteProblem {
        val code = (error as? FfiException.Cdk)?.code?.toInt()
        return when {
            !ConnectivityMonitor.getInstance(this).isOnlineNow() -> QuoteProblem.OFFLINE
            code != null && code in NUT_ERROR_CODES -> QuoteProblem.DECLINED
            destination is WithdrawDestination.LightningAddress &&
                error.message.orEmpty().contains(LIGHTNING_ADDRESS_STEP, ignoreCase = true) -> QuoteProblem.ADDRESS
            else -> QuoteProblem.MINT
        }
    }

    // ── Melt ──────────────────────────────────────────────────────────────────

    private fun onPrimaryAction() {
        when (state) {
            State.READY -> if (ecash) createToken() else melt()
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

    /** The token screen makes the token, saves it and shows it; the keypad starts over. */
    private fun createToken() {
        tokenStarted = true
        publishResult()
        startActivity(
            Intent(this, WithdrawEcashActivity::class.java)
                .putExtra(WithdrawEcashActivity.EXTRA_MINT_URL, mintUrl)
                .putExtra(WithdrawEcashActivity.EXTRA_AMOUNT, amount)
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
                .putExtra(EXTRA_DESTINATION, if (ecash) "" else raw(destination))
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
        // To works until a payment is on its way (a new destination just asks for a new quote).
        // Once one may have left, its chevron goes too, as nothing here can redirect it.
        val mayHaveLeft = state == State.PENDING || state == State.UNCONFIRMED
        binding.toRow.isEnabled = !sending && !mayHaveLeft
        binding.toChevron.visibility = if (mayHaveLeft) View.INVISIBLE else View.VISIBLE

        // Asking again after a failed quote keeps the failure in view and works in the button,
        // so its line doesn't vanish and come back for a retry that may fail the same way.
        val retrying = isRetryingQuote()
        val label = when (state) {
            State.QUOTING -> if (retrying) {
                getString(R.string.withdraw_try_again)
            } else {
                getString(R.string.withdraw_send_amount, WithdrawUi.sats(amount))
            }
            State.READY -> if (ecash) {
                getString(R.string.withdraw_ecash_create)
            } else {
                getString(R.string.withdraw_send_amount, WithdrawUi.sats(amount))
            }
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
            // A token is a bearer note: said right over Create token.
            State.READY -> if (ecash) {
                showFootnote(getString(R.string.withdraw_ecash_confirm_message), R.color.color_text_secondary, reveal = false)
            } else {
                hideFootnote()
            }
        }
    }

    private fun quoteProblemText(): Int = when (quoteProblem) {
        QuoteProblem.OFFLINE -> R.string.withdraw_outcome_offline
        QuoteProblem.ADDRESS -> R.string.withdraw_outcome_address
        QuoteProblem.DECLINED -> if (destination is WithdrawDestination.Invoice) {
            R.string.withdraw_outcome_invoice
        } else {
            R.string.withdraw_outcome_declined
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

        // NUT error codes: the mint answered and refused. CDK's own failures (a request that
        // never reached the mint, a Lightning address that didn't answer) are 50000 and up.
        private val NUT_ERROR_CODES = 10_000 until 50_000

        // How CDK names the Lightning address lookup when that step fails.
        private const val LIGHTNING_ADDRESS_STEP = "Lightning address"
        private val enterInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)

        const val EXTRA_MINT_URL = "mint_url"
        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_BALANCE = "balance"
        const val EXTRA_SHOW_FROM = "show_from"

        /** In: where to send. Out: where it ended up going, which To may have changed. */
        const val EXTRA_DESTINATION = WithdrawLightningActivity.EXTRA_DESTINATION

        /** Out: the withdrawal was sent, refused, or may have left, so the keypad starts over. */
        const val EXTRA_ENDED = "ended"

        /** In: an ecash token instead of a Lightning destination. */
        const val EXTRA_ECASH = "ecash"

        private const val STATE_DESTINATION = "destination"
        private const val STATE_ECASH = "ecash"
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

        fun intent(context: Context, args: Bundle, destination: String, ecash: Boolean = false): Intent =
            Intent(context, WithdrawConfirmActivity::class.java)
                .putExtras(args)
                .putExtra(EXTRA_DESTINATION, destination)
                .putExtra(EXTRA_ECASH, ecash)
    }
}
