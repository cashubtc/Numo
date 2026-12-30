package com.electricdreams.numo.payment.card

import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.payment.card.CardAmountResolver.CardAmount
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * What Stripe charged for a sale, and the tip in it. The satoshi amounts on a card sale only say
 * what it would have cost in bitcoin, so bookkeeping uses these instead.
 */
data class CardSale(val charged: CardAmount, val tip: CardAmount) {

    val beforeTip: CardAmount
        get() = charged.copy(minorUnits = charged.minorUnits - tip.minorUnits)

    companion object {
        /** Null when [entry] wasn't paid by card, or was saved before Numo kept the charge. */
        fun of(entry: PaymentHistoryEntry): CardSale? {
            if (entry.paymentType != PaymentHistoryEntry.TYPE_CARD) return null
            val charged = CardAmount(
                minorUnits = entry.cardAmountMinorUnits ?: return null,
                currency = entry.cardCurrency ?: return null,
            )
            return CardSale(charged, charged.copy(minorUnits = tipMinorUnits(entry, charged)))
        }

        /**
         * The charge is always the total, tip included. A sale entered in the card's currency
         * leaves the tip as the difference; any other was converted as one satoshi total, so the
         * tip has the same share of the charge as it has of the satoshis.
         */
        private fun tipMinorUnits(entry: PaymentHistoryEntry, charged: CardAmount): Long {
            if (!entry.hasTip() || entry.amount <= 0) return 0
            val entered = CardAmountResolver.resolve(
                enteredAmount = Amount(
                    entry.enteredAmount,
                    Amount.Currency.fromCode(entry.getEntryUnit()),
                ),
                amountSats = 0,
                currencyCode = charged.currency,
                btcPrice = 0.0,
            )
            val tip = if (entered != null) {
                charged.minorUnits - entered.minorUnits
            } else {
                BigDecimal.valueOf(charged.minorUnits)
                    .multiply(BigDecimal.valueOf(entry.tipAmountSats))
                    .divide(BigDecimal.valueOf(entry.amount), 0, RoundingMode.HALF_UP)
                    .toLong()
            }
            return tip.coerceIn(0, charged.minorUnits)
        }
    }
}
