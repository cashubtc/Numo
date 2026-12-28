package com.electricdreams.numo.feature.settings

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import androidx.core.view.updateLayoutParams

import com.electricdreams.numo.R
import com.electricdreams.numo.core.util.BalanceRefreshBroadcast
import com.electricdreams.numo.databinding.ActivityWithdrawSuccessBinding
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.payment.PaymentIntentFactory
import com.electricdreams.numo.ui.util.isAnimationEnabled

/**
 * Sent: checkout's result screen, so money leaving lands the way a sale does. The green
 * floods out from the disc as the check draws, the amount and where it went rise in under
 * it, and the actions follow once the check has landed.
 */
class WithdrawSuccessActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWithdrawSuccessBinding
    private var historyEntryId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWithdrawSuccessBinding.inflate(layoutInflater)
        setContentView(binding.root)
        drawBehindLightBars()

        val amount = intent.getLongExtra(EXTRA_AMOUNT, 0)
        val feePaid = intent.getLongExtra(EXTRA_FEE_PAID, 0)
        val address = intent.getStringExtra(EXTRA_LIGHTNING_ADDRESS)
        historyEntryId = intent.getStringExtra(EXTRA_HISTORY_ID)

        binding.amountText.text = WithdrawUi.sats(amount)
        binding.destinationText.text = if (address.isNullOrBlank()) {
            getString(R.string.withdraw_sent_to_invoice)
        } else {
            getString(R.string.withdraw_sent_to, address)
        }
        binding.feeText.text = getString(R.string.withdraw_sent_fee, WithdrawUi.sats(feePaid))

        binding.doneButton.setOnClickListener { returnToWithdraw() }
        binding.viewDetailsButton.setOnClickListener { openDetails() }
        binding.viewDetailsButton.visibility = if (historyEntry() != null) View.VISIBLE else View.GONE
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = returnToWithdraw()
        })

        binding.resultView.setOnGeometryChangedListener { placeTextUnderDisc() }
        binding.resultView.setOnResultDisplayedListener { revealActions() }

        if (savedInstanceState == null) {
            BalanceRefreshBroadcast.send(this, BalanceRefreshBroadcast.REASON_WITHDRAWAL)
        }
        binding.root.doOnLayout {
            fitAmountToWidth()
            placeTextUnderDisc()
            binding.resultView.showSuccessDirect(binding.amountText.text.toString())
            revealText()
            binding.root.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.CONFIRM
                } else {
                    HapticFeedbackConstants.CONTEXT_CLICK
                }
            )
        }
    }

    /** The green runs edge to edge, so the bars draw over it with light icons. */
    private fun drawBehindLightBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        // As on checkout's result: no system scrim over the green behind the bars.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.actions.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = bars.bottom + resources.getDimensionPixelSize(R.dimen.space_xl)
            }
            insets
        }
    }

    /** The text stack hangs a fixed gap under the disc, wherever the view puts the disc. */
    private fun placeTextUnderDisc() {
        val discBottom = binding.resultView.discBottom
        if (discBottom <= 0f) return
        val top = (discBottom + dp(TEXT_GAP_DP)).toInt()
        binding.resultText.updateLayoutParams<ViewGroup.MarginLayoutParams> {
            if (topMargin != top) topMargin = top
        }
    }

    /** Steps the amount down from its full size until it fits on one line, as checkout does. */
    private fun fitAmountToWidth() {
        val available = binding.resultText.width
        if (available <= 0) return
        var sizeSp = AMOUNT_MAX_SP
        val text = binding.amountText.text.toString()
        binding.amountText.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        while (sizeSp > AMOUNT_MIN_SP && binding.amountText.paint.measureText(text) > available) {
            sizeSp -= AMOUNT_STEP_SP
            binding.amountText.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        }
    }

    private fun revealText() {
        val text = binding.resultText
        text.visibility = View.VISIBLE
        if (!isAnimationEnabled()) return
        val travel = dp(TEXT_TRAVEL_DP)
        text.alpha = 0f
        text.translationY = travel
        AnimatorSet().apply {
            startDelay = TEXT_DELAY_MS
            duration = TEXT_DURATION_MS
            interpolator = enterInterpolator
            playTogether(
                ObjectAnimator.ofFloat(text, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(text, View.TRANSLATION_Y, travel, 0f),
            )
            start()
        }
    }

    private fun revealActions() {
        val actions = binding.actions
        actions.visibility = View.VISIBLE
        if (!isAnimationEnabled()) return
        actions.alpha = 0f
        actions.translationY = dp(ACTIONS_TRAVEL_DP)
        actions.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(ACTIONS_DURATION_MS)
            .setInterpolator(enterInterpolator)
            .start()
    }

    private fun historyEntry() = historyEntryId?.let { id ->
        AutoWithdrawManager.getInstance(this).getHistory().firstOrNull { it.id == id }
    }

    private fun openDetails() {
        val entry = historyEntry() ?: return
        startActivity(PaymentIntentFactory.createTransactionDetailIntent(this, entry))
    }

    /** Back on the keypad, which starts over, with To cleared from the back stack. */
    private fun returnToWithdraw() {
        val address = intent.getStringExtra(EXTRA_LIGHTNING_ADDRESS).orEmpty()
        startActivity(
            Intent(this, WithdrawActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(WithdrawConfirmActivity.EXTRA_DESTINATION, address)
                .putExtra(WithdrawConfirmActivity.EXTRA_ENDED, true)
        )
        finish()
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    companion object {
        // Checkout's result timings and type (PaymentRequestActivity), so the two land alike.
        private val enterInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
        private const val TEXT_GAP_DP = 28f
        private const val TEXT_TRAVEL_DP = 12f
        private const val TEXT_DELAY_MS = 140L
        private const val TEXT_DURATION_MS = 260L
        private const val ACTIONS_TRAVEL_DP = 16f
        private const val ACTIONS_DURATION_MS = 300L
        private const val AMOUNT_MAX_SP = 56f
        // Lower than checkout's 36sp: a nine-digit withdrawal must still show its unit.
        private const val AMOUNT_MIN_SP = 24f
        private const val AMOUNT_STEP_SP = 2f

        const val EXTRA_AMOUNT = "amount"
        const val EXTRA_FEE_PAID = "fee_paid"
        const val EXTRA_LIGHTNING_ADDRESS = "lightning_address"
        const val EXTRA_HISTORY_ID = "history_entry_id"
    }
}
