package com.electricdreams.numo.feature.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.view.isVisible
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.cashudevkit.FfiException
import org.cashudevkit.MintUrl
import org.cashudevkit.P2pkLockedProofSendMode
import org.cashudevkit.SendKind
import org.cashudevkit.SendOptions
import org.cashudevkit.SplitTarget
import org.cashudevkit.Token

import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.dev.WalletLogger
import com.electricdreams.numo.core.update.holdPaymentScreen
import com.electricdreams.numo.core.update.launchPaymentOperation
import com.electricdreams.numo.core.util.BalanceRefreshBroadcast
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.databinding.ActivityWithdrawEcashBinding
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.autowithdraw.WithdrawHistoryEntry
import com.electricdreams.numo.ui.util.QrCodeGenerator
import com.electricdreams.numo.ui.util.applySettingsWindowInsets
import com.electricdreams.numo.ui.util.isAnimationEnabled

/**
 * An ecash token for an amount typed and confirmed on the withdraw keypad: a bearer token the
 * merchant can hand to someone. Once started it always finishes and is saved, so a token can
 * never be lost.
 */
class WithdrawEcashActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWithdrawEcashBinding
    private lateinit var mintUrl: String
    private var amount: Long = 0

    private var token: String? = null
    private var isCreating = false

    private var animatedQrJob: Job? = null
    private var qrShown = false
    private var qrSpeedIndex = DEFAULT_SPEED_INDEX

    private val backHandler = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            // While the token is being created, stay put; afterwards Back closes the QR.
            if (!isCreating) setFullscreenQr(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!holdPaymentScreen()) return
        // Android can restore this screen without the POS having started the wallet.
        CashuWalletManager.init(this)
        binding = ActivityWithdrawEcashBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)

        mintUrl = intent.getStringExtra(EXTRA_MINT_URL).orEmpty()
        amount = intent.getLongExtra(EXTRA_AMOUNT, 0)
        binding.resultAmount.text = WithdrawUi.sats(amount)

        onBackPressedDispatcher.addCallback(this, backHandler)
        binding.topBar.onNavClick { onBackPressedDispatcher.onBackPressed() }
        binding.primaryButton.setOnClickListener { shareToken() }
        binding.tokenRow.setOnClickListener { copyToken() }
        // TalkBack says what the row does, not the shortened token.
        ViewCompat.replaceAccessibilityAction(
            binding.tokenRow, AccessibilityActionCompat.ACTION_CLICK,
            getString(R.string.withdraw_ecash_copy), null
        )
        binding.tokenQr.setOnClickListener { setFullscreenQr(true) }
        ViewCompat.replaceAccessibilityAction(
            binding.tokenQr,
            AccessibilityActionCompat.ACTION_CLICK,
            getString(R.string.withdraw_ecash_qr_enlarge),
            null
        )
        binding.fullscreenClose.setOnClickListener { setFullscreenQr(false) }
        binding.qrSpeedButton.setOnClickListener {
            qrSpeedIndex = (qrSpeedIndex + 1) % QR_SPEEDS.size
            updateSpeedLabel()
        }
        updateSpeedLabel()

        val restoredToken = savedInstanceState?.getString(STATE_TOKEN)
        when {
            restoredToken != null -> showResult(restoredToken)
            // Recreated while creating: the token finishes and is saved in the background,
            // so it is in Activity; starting again here would spend twice.
            savedInstanceState?.getBoolean(STATE_CREATING) == true -> finish()
            mintUrl.isNotEmpty() && amount > 0 -> createToken()
            else -> finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        token?.let { outState.putString(STATE_TOKEN, it) }
        outState.putBoolean(STATE_CREATING, isCreating)
    }

    /** Confirmed on the keypad, so the token is made as this screen opens. */
    private fun createToken() {
        setCreating(true)
        lifecycleScope.launchPaymentOperation {
            val encoded = try {
                // Spending and saving the token are one unit: once the mint has swapped the
                // proofs, the token must reach history even if this screen goes away.
                withContext(NonCancellable) { createAndSave() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error creating token", e)
                // Nothing was spent; back to the keypad with the reason.
                val reason = if (isInsufficientFunds(e)) R.string.withdraw_ecash_error_fee else R.string.withdraw_ecash_error
                Toast.makeText(this@WithdrawEcashActivity, reason, Toast.LENGTH_LONG).show()
                isCreating = false
                finish()
                return@launchPaymentOperation
            }
            // The spinner stays until the code is drawn, then hands over to it.
            setCreating(false, keepSpinner = true)
            showResult(encoded)
        }
    }

    private suspend fun createAndSave(): String {
        val wallet = CashuWalletManager.getWallet() ?: throw IllegalStateException("Wallet not initialized")
        val (encoded, feeSats) = withContext(Dispatchers.IO) {
            val unit = MintManager.getInstance(applicationContext).getPreferredUnit()
            val mintWallet = wallet.getWallet(MintUrl(mintUrl), CashuWalletManager.getCurrencyUnit(unit))
                ?: throw IllegalStateException("No wallet for mint $mintUrl")
            val prepared = mintWallet.prepareSend(org.cashudevkit.Amount(amount.toULong()), sendOptions())
            // Read before confirming, so nothing can go wrong between spending and saving.
            val fee = prepared.fee().value.toLong()
            prepared.confirm(null).encode() to fee
        }
        WalletLogger.log("OUT", amount, mintUrl, "Token created (export)")
        AutoWithdrawManager.getInstance(applicationContext).addManualWithdrawalEntry(
            mintUrl = mintUrl,
            amountSats = amount,
            feeSats = feeSats,
            destination = getString(R.string.withdraw_recent_token),
            destinationType = "manual_token",
            status = WithdrawHistoryEntry.STATUS_COMPLETED,
            token = encoded
        )
        BalanceRefreshBroadcast.send(applicationContext, BalanceRefreshBroadcast.REASON_WITHDRAWAL)
        return encoded
    }

    private fun sendOptions() = SendOptions(
        memo = null,
        conditions = null,
        amountSplitTarget = SplitTarget.None,
        sendKind = SendKind.OnlineTolerance(org.cashudevkit.Amount(0UL)),
        includeFee = true,
        maxProofs = null,
        metadata = emptyMap(),
        useP2bk = false,
        p2pkSigningKeys = emptyList(),
        p2pkLockedProofSendMode = P2pkLockedProofSendMode.SWAP,
    )

    private fun isInsufficientFunds(e: Exception): Boolean =
        e is FfiException.Cdk && e.errorMessage.contains("insufficient", ignoreCase = true)

    /** While the mint makes the token, checkout's spinner holds the QR's place. */
    private fun setCreating(creating: Boolean, keepSpinner: Boolean = false) {
        isCreating = creating
        backHandler.isEnabled = creating || binding.fullscreenOverlay.isVisible
        binding.topBar.setNavEnabled(!creating)
        if (creating || !keepSpinner) binding.qrLoading.visibility = if (creating) View.VISIBLE else View.GONE
        WithdrawUi.setButtonBusy(
            binding.primaryButton,
            creating,
            getString(if (creating) R.string.withdraw_ecash_creating else R.string.withdraw_ecash_share)
        )
        binding.primaryButton.isEnabled = true
    }

    private fun showResult(encoded: String) {
        token = encoded
        WithdrawUi.animateLayoutChange(binding.root)
        binding.tokenText.text = WithdrawUi.shortCode(encoded)
        binding.tokenRow.visibility = View.VISIBLE
        binding.savedNote.visibility = View.VISIBLE
        binding.primaryButton.isEnabled = true
        binding.primaryButton.text = getString(R.string.withdraw_ecash_share)
        renderQr(encoded)
    }

    /** Tokens too large for one code fall back to an animated QR. */
    private fun renderQr(encoded: String) {
        animatedQrJob?.cancel()
        lifecycleScope.launch {
            val bitmap: Bitmap? = withContext(Dispatchers.Default) {
                try {
                    drawQr(encoded, QR_SIZE_PX)
                } catch (e: Exception) {
                    Log.d(TAG, "Token too large for a single QR code; animating", e)
                    null
                }
            }
            if (bitmap != null) {
                showQrFrame(bitmap)
                binding.qrSpeedButton.visibility = View.GONE
            } else {
                startAnimatedQr(encoded)
            }
        }
    }

    /**
     * On checkout's plate, dark on white in both themes (an inverted code is rejected by many
     * scanners), but with square modules: a token is far denser than checkout's code.
     */
    private fun drawQr(text: String, size: Int): Bitmap = QrCodeGenerator.generate(
        text, size, Color.BLACK, Color.WHITE, style = QrCodeGenerator.ModuleStyle.SQUARES,
    )

    /** Shows a code; the first one is revealed as checkout reveals its QR. */
    private fun showQrFrame(frame: Bitmap) {
        binding.tokenQr.setImageBitmap(frame)
        binding.fullscreenQr.setImageBitmap(frame)
        if (qrShown) return
        qrShown = true
        val spinner = binding.qrLoading
        if (!isAnimationEnabled() || !binding.tokenQr.isAttachedToWindow) {
            spinner.visibility = View.GONE
            return
        }
        binding.tokenQr.alpha = 0f
        binding.tokenQr.animate()
            .alpha(1f)
            .setDuration(QR_REVEAL_MS)
            .setInterpolator(enterInterpolator)
            .start()
        spinner.animate()
            .alpha(0f)
            .setDuration(QR_SPINNER_FADE_MS)
            .withEndAction {
                spinner.visibility = View.GONE
                spinner.alpha = 1f
            }
            .start()
    }

    private fun startAnimatedQr(encoded: String) {
        val encoder = try {
            Token.decode(encoded).urEncoder(null)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to build animated QR", e)
            return
        }
        binding.qrSpeedButton.visibility = View.VISIBLE
        animatedQrJob = lifecycleScope.launch {
            // Only cycle frames while the screen is visible.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val frame = withContext(Dispatchers.Default) {
                        drawQr(encoder.nextPart(), ANIMATED_QR_SIZE_PX)
                    }
                    showQrFrame(frame)
                    delay(QR_SPEEDS[qrSpeedIndex].second)
                }
            }
        }
    }

    private fun updateSpeedLabel() {
        binding.qrSpeedButton.text =
            getString(R.string.withdraw_ecash_qr_speed, getString(QR_SPEEDS[qrSpeedIndex].first))
    }

    private fun setFullscreenQr(show: Boolean) {
        val overlay = binding.fullscreenOverlay
        backHandler.isEnabled = show || isCreating
        // The page underneath is out of reach while the QR fills the screen.
        binding.page.importantForAccessibility = if (show) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        // The code settles up from just under full size as the backdrop fades in; leaving is
        // quicker and only fades, since the merchant already knows where it goes. Both ease
        // out, so a tap on close answers at once.
        val code = binding.fullscreenQr
        if (show) {
            overlay.alpha = 0f
            overlay.visibility = View.VISIBLE
            overlay.animate().alpha(1f).setDuration(FADE_IN_MS)
                .setInterpolator(enterInterpolator).withEndAction(null).start()
            if (isAnimationEnabled()) {
                code.scaleX = FULLSCREEN_START_SCALE
                code.scaleY = FULLSCREEN_START_SCALE
                code.animate().scaleX(1f).scaleY(1f).setDuration(FADE_IN_MS)
                    .setInterpolator(enterInterpolator).start()
            }
            binding.fullscreenClose.requestFocus()
        } else {
            // A close mid-open lets the code finish settling while it fades: nothing snaps.
            overlay.animate().alpha(0f).setDuration(FADE_OUT_MS)
                .setInterpolator(exitInterpolator)
                .withEndAction { overlay.visibility = View.GONE }
                .start()
        }
    }

    private fun shareToken() {
        val value = token ?: return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, value)
        }
        startActivity(Intent.createChooser(send, getString(R.string.withdraw_ecash_share)))
    }

    /** Copies the whole token; the row's icon answers with a check, as Cash App's does. */
    private fun copyToken() {
        val value = token ?: return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.withdraw_recent_token), value))
        // Android 13+ confirms clipboard writes itself.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            WithdrawUi.snackbar(binding.primaryButton, getString(R.string.withdraw_cashu_copied))
        }
        val icon = binding.copyIcon
        icon.removeCallbacks(restoreCopyIcon)
        icon.setImageResource(R.drawable.ic_check)
        icon.postDelayed(restoreCopyIcon, COPIED_MS)
    }

    private val restoreCopyIcon = Runnable { binding.copyIcon.setImageResource(R.drawable.ic_copy) }

    companion object {
        private const val TAG = "WithdrawEcash"
        private const val STATE_TOKEN = "token"
        private const val STATE_CREATING = "creating"
        const val EXTRA_MINT_URL = "mint_url"
        const val EXTRA_AMOUNT = "amount"
        // As checkout's unified QR; animated frames are redrawn many times a second, so smaller.
        private const val QR_SIZE_PX = 1024
        private const val ANIMATED_QR_SIZE_PX = 512
        private const val FADE_IN_MS = 200L
        private const val FADE_OUT_MS = 150L
        private const val FULLSCREEN_START_SCALE = 0.96f
        // Checkout's QR reveal (PaymentRequestActivity), so a code lands the same way here.
        private const val QR_REVEAL_MS = 180L
        private const val QR_SPINNER_FADE_MS = 120L
        // How long the copy icon shows its check before it can be read as "copy" again.
        private const val COPIED_MS = 2_000L
        private val enterInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
        private val exitInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
        private const val DEFAULT_SPEED_INDEX = 1
        private val QR_SPEEDS = listOf(
            R.string.withdraw_animated_qr_speed_slow to 250L,
            R.string.withdraw_animated_qr_speed_normal to 100L,
            R.string.withdraw_animated_qr_speed_fast to 50L,
        )
    }
}
