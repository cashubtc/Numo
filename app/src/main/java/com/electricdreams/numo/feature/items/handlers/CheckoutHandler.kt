package com.electricdreams.numo.feature.items.handlers

import android.app.Activity
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.electricdreams.numo.PaymentRequestActivity
import com.electricdreams.numo.R
import com.electricdreams.numo.core.model.AssetId
import com.electricdreams.numo.core.model.AtomicAmount
import com.electricdreams.numo.core.model.BasketNormalizationFailureReason
import com.electricdreams.numo.core.model.BasketNormalizationResult
import com.electricdreams.numo.core.model.BasketPricingEngine
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.UnitAmountFormatter
import com.electricdreams.numo.core.model.UnitConversionRate
import com.electricdreams.numo.core.model.UnitDescriptor
import com.electricdreams.numo.core.model.UnitId
import com.electricdreams.numo.core.util.BasketManager
import com.electricdreams.numo.core.util.CurrencyManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.feature.tips.TipSelectionActivity
import com.electricdreams.numo.feature.tips.TipsManager
import com.electricdreams.numo.ui.components.UnitPickerDialog
import java.math.BigDecimal

/**
 * Handles checkout logic and navigation to payment screen.
 */
class CheckoutHandler(
    private val activity: Activity,
    private val basketManager: BasketManager,
    private val currencyManager: CurrencyManager,
    private val bitcoinPriceWorker: BitcoinPriceWorker
) {

    // Optional saved basket ID to associate with payment
    var savedBasketId: String? = null
    private var chargeUnitDialog: AlertDialog? = null

    fun proceedToCheckout() {
        if (basketManager.getTotalItemCount() == 0) {
            Toast.makeText(activity, R.string.pos_toast_basket_empty, Toast.LENGTH_SHORT).show()
            return
        }

        val legacyFiatUnit = currencyManager.getCurrentCurrency()
        val (basketSnapshot, lines) = try {
            val snapshot = CheckoutBasket.fromBasketManager(
                basketManager = basketManager,
                currency = legacyFiatUnit,
                bitcoinPrice = bitcoinPriceWorker.getCurrentPrice().takeIf { it > 0.0 && it.isFinite() },
                totalSatoshis = 0L,
            )
            snapshot to snapshot.items.map { it.getGrossLineAtomicAmount() }
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid unit-aware basket price", e)
            return showError(R.string.checkout_unit_invalid_item_price)
        } catch (e: ArithmeticException) {
            Log.e(TAG, "Basket price overflow", e)
            return showError(R.string.checkout_unit_amount_too_large)
        }

        val engine = BasketPricingEngine(createBitcoinRates(legacyFiatUnit))
        val mintManager = MintManager.getInstance(activity)
        val results = mintManager.getSupportedChargeAssets().map { target ->
            val scopedLines = lines.map { it.copy(asset = resolveUnscopedPriceAsset(it.asset, target)) }
            engine.normalize(scopedLines, target)
        }
        val preferred = mintManager.getPreferredUnit()
        val chargeable = results.filterIsInstance<BasketNormalizationResult.Chargeable>()
            .filter { it.amount.value > 0L }
            .sortedWith(
                compareBy<BasketNormalizationResult.Chargeable> { if (it.amount.unit.value == preferred) 0 else 1 }
                    .thenBy { it.amount.unit.value }.thenBy { it.amount.asset.issuerScope.orEmpty() },
            )

        when {
            chargeable.isEmpty() -> showNoChargeableUnit(results)
            chargeable.size == 1 -> continueCheckout(chargeable.single(), basketSnapshot)
            else -> showChargeUnitSelector(chargeable, basketSnapshot)
        }
    }

    private fun resolveUnscopedPriceAsset(source: AssetId, target: AssetId): AssetId =
        if (source.issuerScope == null && UnitDescriptor.defaultFor(source.unit).requiresIssuerScope &&
            source.unit == target.unit && target.issuerScope != null) target else source

    private fun createBitcoinRates(legacyFiatUnit: String): List<UnitConversionRate> {
        val btcPrice = bitcoinPriceWorker.getCurrentPrice()
        val fiatUnit = UnitId.ofOrNull(legacyFiatUnit) ?: return emptyList()
        if (btcPrice <= 0.0 || !btcPrice.isFinite()) return emptyList()
        val timestamp = bitcoinPriceWorker.getPriceUpdatedAt() ?: 0L
        val expiresAt = if (timestamp > 0L) runCatching { Math.addExact(timestamp, BITCOIN_QUOTE_MAX_AGE_MS) }.getOrNull() else 0L
        return runCatching { UnitConversionRate.fromBitcoinPrice(fiatUnit, BigDecimal.valueOf(btcPrice), expiresAt) }
            .onFailure { Log.e(TAG, "Could not build Bitcoin conversion quote", it) }.getOrDefault(emptyList())
    }

    private fun showChargeUnitSelector(options: List<BasketNormalizationResult.Chargeable>, basketSnapshot: CheckoutBasket) {
        if (activity.isFinishing || chargeUnitDialog?.isShowing == true) return
        val title = if (options.map { it.amount.unit }.distinct().size == 1) R.string.mint_selection_title
        else R.string.pos_charge_unit_dialog_title
        chargeUnitDialog = UnitPickerDialog.show(activity, title, options.map { UnitAmountFormatter.formatAsset(it.amount) }) {
            continueCheckout(options[it], basketSnapshot)
        }
        chargeUnitDialog?.setOnDismissListener { chargeUnitDialog = null }
    }

    private fun showNoChargeableUnit(results: List<BasketNormalizationResult>) {
        val message = when {
            results.any { it is BasketNormalizationResult.ArithmeticFailure } -> R.string.checkout_unit_amount_too_large
            results.filterIsInstance<BasketNormalizationResult.Unsupported>().flatMap { it.failures }
                .any { it.reason == BasketNormalizationFailureReason.STALE_CONVERSION } -> R.string.checkout_unit_conversion_stale
            else -> R.string.checkout_unit_conversion_unavailable
        }
        showError(message)
    }

    private fun continueCheckout(normalization: BasketNormalizationResult.Chargeable, basketSnapshot: CheckoutBasket) {
        val chargeAmount = normalization.amount
        if (chargeAmount.value <= 0L) return showError(R.string.pos_toast_invalid_amount)

        val formattedAmount = UnitAmountFormatter.format(chargeAmount)
        val checkoutBasket = basketSnapshot.copy(
            items = basketSnapshot.items.map {
                it.copy(priceIssuerScope = resolveUnscopedPriceAsset(it.getNetAtomicAmount().asset, chargeAmount.asset).issuerScope)
            },
            totalSatoshis = chargeAmount.value,
            chargeAmountAtomic = chargeAmount.value,
            chargeUnit = chargeAmount.unit.value,
            chargeIssuerScope = chargeAmount.asset.issuerScope,
        )
        val checkoutBasketJson = checkoutBasket.toJson()
        basketManager.clearBasket()

        val destination = if (TipsManager.getInstance(activity).tipsEnabled) TipSelectionActivity::class.java else PaymentRequestActivity::class.java
        activity.startActivity(Intent(activity, destination).apply {
            putExtra(PaymentRequestActivity.EXTRA_PAYMENT_AMOUNT, chargeAmount.value)
            putExtra(PaymentRequestActivity.EXTRA_PAYMENT_UNIT, chargeAmount.unit.value)
            chargeAmount.asset.issuerScope?.let { putExtra(PaymentRequestActivity.EXTRA_PAYMENT_ISSUER_SCOPE, it) }
            putExtra(PaymentRequestActivity.EXTRA_FORMATTED_AMOUNT, formattedAmount)
            putExtra(PaymentRequestActivity.EXTRA_CHECKOUT_BASKET_JSON, checkoutBasketJson)
            savedBasketId?.let { putExtra(PaymentRequestActivity.EXTRA_SAVED_BASKET_ID, it) }
        })
        activity.finish()
    }

    private fun showError(message: Int) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val TAG = "CheckoutHandler"
        private const val BITCOIN_QUOTE_MAX_AGE_MS = 5 * 60 * 1_000L
    }
}
