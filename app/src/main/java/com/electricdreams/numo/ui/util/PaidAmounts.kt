package com.electricdreams.numo.ui.util

import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.payment.card.CardAmountResolver
import kotlin.math.round

/**
 * What the customer paid for a sale, tip included, and the tip in it. Activity and the transaction
 * details both show these, so that a row and the details it opens say the same amount.
 */
object PaidAmounts {

    /**
     * Everything the customer paid: in the currency the sale was entered in, unless it has a tip
     * and no rate to value that at, and then in the unit it was paid in. For a card, exactly what
     * Stripe charged.
     */
    fun total(entry: PaymentHistoryEntry): String {
        cardCharge(entry)?.let { return it.toString() }
        return when {
            !isPaidInSats(entry) -> inTokenUnit(entry, entry.amount)
            isValuedInFiat(entry) -> fiat(entry, entry.enteredAmount + tipMinorUnits(entry))
            else -> Amount(entry.amount, Amount.Currency.BTC).toString()
        }
    }

    fun tip(entry: PaymentHistoryEntry): String = when {
        !isPaidInSats(entry) -> inTokenUnit(entry, entry.tipAmountSats)
        isValuedInFiat(entry) -> fiat(entry, tipMinorUnits(entry))
        else -> Amount(entry.tipAmountSats, Amount.Currency.BTC).toString()
    }

    /** What Stripe charged, or null when it wasn't a card sale or the charge wasn't recorded */
    fun cardCharge(entry: PaymentHistoryEntry): Amount? {
        if (entry.paymentType != PaymentHistoryEntry.TYPE_CARD) return null
        val minorUnits = entry.cardAmountMinorUnits ?: return null
        val currency = entry.cardCurrency ?: return null
        return CardAmountResolver.toAmount(CardAmountResolver.CardAmount(minorUnits, currency))
    }

    /** An amount in a mint's own unit (e.g. "usd" ecash), which has no sats behind it */
    fun inTokenUnit(entry: PaymentHistoryEntry, value: Long): String {
        val unit = entry.getUnit().lowercase()
        val currency = Amount.Currency.fromCode(unit)
        return if (currency.symbol != unit.uppercase()) {
            Amount(if (currency.isZeroDecimal()) value * 100 else value, currency).toString()
        } else {
            "$value ${unit.uppercase()}"
        }
    }

    /** Whether the sale was entered in fiat, and any tip can be valued the same way */
    fun isValuedInFiat(entry: PaymentHistoryEntry): Boolean =
        isPaidInSats(entry) && !entry.getEntryUnit().equals("sat", ignoreCase = true) &&
            entry.enteredAmount > 0 && (!entry.hasTip() || (entry.bitcoinPrice ?: 0.0) > 0)

    private fun isPaidInSats(entry: PaymentHistoryEntry) = entry.getUnit().equals("sat", ignoreCase = true)

    /** The tip in hundredths of the sale's currency, at the sale's own rate */
    private fun tipMinorUnits(entry: PaymentHistoryEntry): Long =
        round(entry.tipAmountSats / 100_000_000.0 * (entry.bitcoinPrice ?: 0.0) * 100).toLong()

    private fun fiat(entry: PaymentHistoryEntry, minorUnits: Long): String =
        Amount(minorUnits, Amount.Currency.fromCode(entry.getEntryUnit())).toString()
}
