package com.electricdreams.numo.feature.settings

import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.view.HapticFeedbackConstantsCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.cashudevkit.MeltQuote

import com.electricdreams.numo.R
import com.electricdreams.numo.core.dev.WalletLogger
import com.electricdreams.numo.core.update.launchPaymentOperation
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.databinding.SheetWithdrawConfirmBinding
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.autowithdraw.WithdrawHistoryEntry
import com.electricdreams.numo.ui.util.isAnimationEnabled

/**
 * Confirms a withdrawal over the keypad, as Cash App confirms a cash-out. It fetches the fee as
 * it opens, sends in place, and keeps every outcome in the sheet: a refusal offers Try again, and
 * once a payment might have left (pending, or the mint stopped answering) nothing offers to send
 * again. A paid withdrawal goes on to checkout's result screen.
 */
class WithdrawConfirmSheet : BottomSheetDialogFragment() {

    /** The keypad screen, which owns the amount and the destination. */
    interface Host {
        fun onChangeDestination()
        fun onWithdrawalFinished()
    }

    private enum class State { QUOTING, QUOTE_FAILED, INSUFFICIENT, READY, SENDING, REFUSED, PENDING, UNCONFIRMED }

    private var _binding: SheetWithdrawConfirmBinding? = null
    private val binding get() = _binding!!

    private lateinit var mintUrl: String
    private lateinit var destination: WithdrawDestination
    private var amount = 0L
    private var balance = 0L

    private var quoteId: String? = null
    private var feeReserve: Long? = null
    private var historyEntryId: String? = null
    private var state = State.QUOTING
    private var quoteJob: Job? = null

    private val host: Host? get() = activity as? Host

    override fun getTheme(): Int = R.style.Theme_Numo_BottomSheet

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = SheetWithdrawConfirmBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = requireArguments()
        mintUrl = args.getString(ARG_MINT_URL).orEmpty()
        amount = args.getLong(ARG_AMOUNT)
        balance = args.getLong(ARG_BALANCE)
        val lightningAddressManager = LightningAddressManager.getInstance(requireContext())
        destination = WithdrawDestination.parse(args.getString(ARG_DESTINATION).orEmpty()) {
            lightningAddressManager.isValidLightningAddress(it)
        }

        bindStatic(args.getBoolean(ARG_SHOW_FROM))
        binding.closeButton.setOnClickListener { finish() }
        binding.toRow.setOnClickListener {
            dismiss()
            host?.onChangeDestination()
        }
        binding.sendButton.setOnClickListener { onPrimaryAction() }

        if (savedInstanceState != null) {
            quoteId = savedInstanceState.getString(STATE_QUOTE_ID)
            feeReserve = savedInstanceState.getLong(STATE_FEE_RESERVE, -1).takeIf { it >= 0 }
            historyEntryId = savedInstanceState.getString(STATE_HISTORY_ID)
            val saved = State.valueOf(savedInstanceState.getString(STATE_NAME, State.QUOTING.name))
            // Recreated mid-send: the melt finishes in the background, but this sheet can no
            // longer know how, so it must not offer to send again.
            state = when (saved) {
                State.SENDING -> State.UNCONFIRMED
                State.QUOTING -> State.QUOTING
                else -> saved
            }
            bindFee()
            render()
            if (state == State.QUOTING) fetchQuote()
        } else {
            render()
            fetchQuote()
        }
    }

    override fun onStart() {
        super.onStart()
        // Opens fully, with no half-open stop, like the app's other sheets.
        (dialog as? BottomSheetDialog)?.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            ?.let { sheet ->
                BottomSheetBehavior.from(sheet).apply {
                    skipCollapsed = true
                    state = BottomSheetBehavior.STATE_EXPANDED
                }
            }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_QUOTE_ID, quoteId)
        outState.putLong(STATE_FEE_RESERVE, feeReserve ?: -1)
        outState.putString(STATE_HISTORY_ID, historyEntryId)
        outState.putString(STATE_NAME, state.name)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        // Swiped or tapped away after a payment may have left: the keypad starts over.
        if (state == State.PENDING || state == State.UNCONFIRMED) host?.onWithdrawalFinished()
    }

    private fun bindStatic(showFrom: Boolean) {
        binding.amountText.text = WithdrawUi.sats(amount)
        val priceWorker = BitcoinPriceWorker.getInstance(requireContext())
        val fiat = priceWorker.satoshisToFiat(amount)
        binding.fiatText.text = priceWorker.formatFiatAmount(fiat)
        binding.fiatText.visibility = if (fiat > 0) View.VISIBLE else View.GONE
        binding.toValue.text = destinationLabel()
        binding.fromRow.visibility = if (showFrom) View.VISIBLE else View.GONE
        binding.fromValue.text = MintManager.getInstance(requireContext()).getMintDisplayName(mintUrl)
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

    // ── Quote ─────────────────────────────────────────────────────────────────

    /** Asks the mint for a quote; [thenSend] carries on to the melt when the fee hasn't grown. */
    private fun fetchQuote(thenSend: Boolean = false) {
        val previousFee = feeReserve
        quoteJob?.cancel()
        setState(if (thenSend) State.SENDING else State.QUOTING)
        quoteJob = viewLifecycleOwner.lifecycleScope.launchPaymentOperation {
            val quote: MeltQuote = try {
                WithdrawMelt.quote(requireContext(), mintUrl, destination, amount)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to get melt quote", e)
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

    // ── Melt ──────────────────────────────────────────────────────────────────

    private fun onPrimaryAction() {
        when (state) {
            State.READY -> melt()
            State.REFUSED -> fetchQuote(thenSend = true)
            State.QUOTE_FAILED -> fetchQuote()
            State.INSUFFICIENT, State.PENDING, State.UNCONFIRMED -> finish()
            State.QUOTING, State.SENDING -> Unit
        }
    }

    private fun melt() {
        val quote = quoteId ?: return
        setState(State.SENDING)
        val entryId = ensureHistoryEntry(quote)
        val running = WithdrawMelt.start(requireContext(), mintUrl, quote, amount, destinationLabel(), entryId)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withTimeoutOrNull(UI_WAIT_MS) { running.await() }
            if (result != null) {
                onMeltResult(result)
                return@launch
            }
            // Lightning can take minutes to settle. Free the merchant now, and keep
            // listening while the sheet is open in case it resolves.
            setState(State.PENDING)
            onMeltResult(running.await())
        }
    }

    private fun ensureHistoryEntry(quote: String): String {
        val manager = AutoWithdrawManager.getInstance(requireContext())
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
                    Intent(requireContext(), WithdrawSuccessActivity::class.java)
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

    /** Closes the sheet; once a withdrawal ended or may have left, the keypad starts over. */
    private fun finish() {
        val ended = state == State.PENDING || state == State.UNCONFIRMED || historyEntryId != null
        dismiss()
        if (ended) host?.onWithdrawalFinished()
    }

    // ── Rendering ─────────────────────────────────────────────────────────────

    private fun setState(newState: State) {
        val wasSending = state == State.SENDING
        val wasRetrying = _binding != null && isRetryingQuote()
        state = newState
        if (_binding == null) return
        // A send the mint turned down, or a retry that failed again, answers the tap that
        // started it, as Sent's confirm does.
        if ((wasSending && newState == State.REFUSED) || (wasRetrying && newState == State.QUOTE_FAILED)) {
            ViewCompat.performHapticFeedback(binding.sendButton, HapticFeedbackConstantsCompat.REJECT)
        }
        bindFee()
        render()
        keepSheetFitted()
    }

    private fun isRetryingQuote() = state == State.QUOTING && binding.statusCard.visibility == View.VISIBLE

    /**
     * A state that lands while the sheet is still sliding open (a quote that fails at once
     * offline) changes its height under a slide aimed at the old height, which would leave
     * the button below the screen. Re-aiming the slide lands it on the new height.
     */
    private fun keepSheetFitted() {
        val behavior = (dialog as? BottomSheetDialog)?.behavior ?: return
        binding.root.post {
            if (behavior.state == BottomSheetBehavior.STATE_SETTLING) {
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
    }

    private fun render() {
        val busy = state == State.SENDING || state == State.QUOTING
        // A payment in flight can't be swiped away, and nothing in the sheet can change it.
        isCancelable = state != State.SENDING
        binding.closeButton.isEnabled = state != State.SENDING
        binding.closeButton.alpha = if (state == State.SENDING) DISABLED_ALPHA else 1f
        val canChangeDestination = state == State.READY || state == State.REFUSED ||
            state == State.QUOTE_FAILED || state == State.INSUFFICIENT
        binding.toRow.isEnabled = canChangeDestination

        // Asking again after a failed quote keeps the failure in view and works in the button,
        // so the sheet doesn't shrink and grow back for a retry that may fail the same way.
        val retrying = isRetryingQuote()
        val label = when (state) {
            State.QUOTING -> if (retrying) {
                getString(R.string.withdraw_try_again)
            } else {
                getString(R.string.withdraw_send_amount, WithdrawUi.sats(amount))
            }
            State.READY -> getString(R.string.withdraw_send_amount, WithdrawUi.sats(amount))
            State.SENDING -> getString(R.string.withdraw_sending)
            State.REFUSED, State.QUOTE_FAILED -> getString(R.string.withdraw_try_again)
            State.INSUFFICIENT -> getString(R.string.withdraw_change_amount)
            State.PENDING, State.UNCONFIRMED -> getString(R.string.withdraw_done)
        }
        WithdrawUi.setButtonBusy(binding.sendButton, state == State.SENDING || retrying, label)
        binding.sendButton.isEnabled = state != State.QUOTING || retrying
        if (state == State.SENDING) binding.sendButton.isEnabled = true
        binding.sendButton.isClickable = !busy

        when (state) {
            State.REFUSED -> showStatus(
                R.drawable.ic_warning, R.color.color_error,
                getString(R.string.withdraw_failed_title), getString(R.string.withdraw_failed_body_sheet)
            )
            State.QUOTE_FAILED -> showStatus(
                R.drawable.ic_warning, R.color.color_error,
                getString(R.string.withdraw_quote_failed_title), getString(R.string.withdraw_quote_failed_body)
            )
            State.INSUFFICIENT -> showStatus(
                R.drawable.ic_warning, R.color.color_warning,
                getString(R.string.withdraw_insufficient_title),
                getString(R.string.withdraw_error_insufficient, WithdrawUi.sats((balance - (feeReserve ?: 0L)).coerceAtLeast(0)))
            )
            State.PENDING -> showStatus(
                R.drawable.ic_pending, R.color.color_warning,
                getString(R.string.withdraw_pending_title), getString(R.string.withdraw_pending_body)
            )
            State.UNCONFIRMED -> showStatus(
                R.drawable.ic_warning, R.color.color_warning,
                getString(R.string.withdraw_unconfirmed_title), getString(R.string.withdraw_unconfirmed_body)
            )
            // Keep an outcome visible while retrying; clear it only once ready again.
            State.SENDING, State.QUOTING -> Unit
            State.READY -> {
                binding.statusCard.animate().cancel()
                binding.statusCard.alpha = 1f
                binding.statusCard.visibility = View.GONE
            }
        }
    }

    /**
     * The card leads the sheet, which grows upward from its bottom edge to make room, so the
     * amount, rows and button never move. The layout changes at once: a transition would
     * have to move the sheet's edge, which is the sheet behaviour's to move, and the two
     * fight. Only the card itself eases in, as checkout's QR does.
     */
    private fun showStatus(@DrawableRes icon: Int, @ColorRes tint: Int, title: String, body: String) {
        binding.statusIcon.setImageResource(icon)
        binding.statusIcon.imageTintList = ContextCompat.getColorStateList(requireContext(), tint)
        binding.statusTitle.text = title
        binding.statusBody.text = body
        val card = binding.statusCard
        if (card.visibility == View.VISIBLE) return
        card.visibility = View.VISIBLE
        if (!requireContext().isAnimationEnabled()) return
        card.alpha = 0f
        card.animate().alpha(1f).setDuration(STATUS_REVEAL_MS).setInterpolator(enterInterpolator).start()
    }

    private fun destinationLabel(): String = when (val d = destination) {
        is WithdrawDestination.LightningAddress -> d.address
        is WithdrawDestination.Invoice -> d.invoice
        else -> ""
    }

    companion object {
        const val TAG = "WithdrawConfirmSheet"
        private const val UI_WAIT_MS = 20_000L
        private const val DISABLED_ALPHA = 0.38f
        // Checkout's QR reveal: 180ms on Material 3's emphasized decelerate.
        private const val STATUS_REVEAL_MS = 180L
        private val enterInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
        private const val ARG_MINT_URL = "mint_url"
        private const val ARG_AMOUNT = "amount"
        private const val ARG_BALANCE = "balance"
        private const val ARG_DESTINATION = "destination"
        private const val ARG_SHOW_FROM = "show_from"
        private const val STATE_QUOTE_ID = "quote_id"
        private const val STATE_FEE_RESERVE = "fee_reserve"
        private const val STATE_HISTORY_ID = "history_entry_id"
        private const val STATE_NAME = "state"

        fun newInstance(mintUrl: String, amount: Long, balance: Long, destination: String, showFrom: Boolean) =
            WithdrawConfirmSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_MINT_URL, mintUrl)
                    putLong(ARG_AMOUNT, amount)
                    putLong(ARG_BALANCE, balance)
                    putString(ARG_DESTINATION, destination)
                    putBoolean(ARG_SHOW_FROM, showFrom)
                }
            }
    }
}
