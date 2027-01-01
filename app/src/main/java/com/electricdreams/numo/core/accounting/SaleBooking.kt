package com.electricdreams.numo.core.accounting

import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.payment.card.CardAmountResolver
import com.electricdreams.numo.payment.card.CardSale
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs

/**
 * One paid sale as ledger lines, or the reason it can't be booked. [LedgerAccount.Sales] still has
 * its VAT here: [LedgerBuilder] takes it out of a whole month at once, because pennies rounded on
 * every sale would add up.
 */
internal sealed interface SaleBooking {
    data class Booked(val currency: String, val lines: List<LedgerLine>) : SaleBooking
    data class LeftOut(val reason: LeftOutReason) : SaleBooking

    companion object {
        fun of(sale: PaymentHistoryEntry): SaleBooking {
            if (!sale.getUnit().isSats()) return LeftOut(LeftOutReason.CUSTOM_UNIT)

            val basket = sale.getCheckoutBasket()
            if (basket == null && sale.hasCheckoutBasket()) {
                return LeftOut(LeftOutReason.ITEMS_DONT_MATCH)
            }
            if (basket != null && basket.getSatsItems().any { it.vatEnabled && it.vatRate > 0 }) {
                return LeftOut(LeftOutReason.SATS_ITEM_WITH_VAT)
            }

            val isCard = sale.paymentType == PaymentHistoryEntry.TYPE_CARD
            val value = when (val valued = if (isCard) valueCard(sale) else valueBitcoin(sale, basket)) {
                is Valued.Known -> valued
                is Valued.Unknown -> return LeftOut(valued.reason)
            }
            val credits = salesLines(value, basket)
                ?: return LeftOut(LeftOutReason.ITEMS_DONT_MATCH)

            val received =
                if (isCard) LedgerAccount.CardClearing else LedgerAccount.BitcoinReceived
            val lines = listOf(LedgerLine(received, value.beforeTip + value.tip)) + credits +
                LedgerLine(LedgerAccount.Tips, -value.tip)
            return Booked(value.currency, lines.filter { it.amount != 0L })
        }

        private sealed interface Valued {
            data class Known(val currency: String, val beforeTip: Long, val tip: Long) : Valued
            data class Unknown(val reason: LeftOutReason) : Valued
        }

        private fun valueCard(sale: PaymentHistoryEntry): Valued {
            val card = CardSale.of(sale) ?: return Valued.Unknown(LeftOutReason.NO_CARD_AMOUNT)
            val charged = CardAmountResolver.toAmount(card.charged)
            val tip = CardAmountResolver.toAmount(card.tip)
            if (charged == null || tip == null) {
                return Valued.Unknown(LeftOutReason.UNKNOWN_CURRENCY)
            }
            return Valued.Known(charged.currency.name, charged.value - tip.value, tip.value)
        }

        /**
         * A sale entered in fiat is worth what was entered. One entered in sats is worth its sats
         * at the sale's own rate; for a basket that is the rate its items were converted at.
         */
        private fun valueBitcoin(sale: PaymentHistoryEntry, basket: CheckoutBasket?): Valued {
            val entryUnit = sale.getEntryUnit()
            if (!entryUnit.isSats()) {
                val currency = entryUnit.uppercase(Locale.US)
                if (!sale.hasTip()) return Valued.Known(currency, sale.enteredAmount, 0)
                val price = sale.bitcoinPrice.usable()
                    ?: return Valued.Unknown(LeftOutReason.NO_PRICE)
                val priceCurrency = sale.bitcoinPriceCurrency ?: currency
                if (!priceCurrency.equals(currency, ignoreCase = true)) {
                    return Valued.Unknown(LeftOutReason.UNKNOWN_CURRENCY)
                }
                return Valued.Known(currency, sale.enteredAmount, toFiat(sale.tipAmountSats, price))
            }

            val basketPrice = basket?.bitcoinPrice.usable()
            val price = basketPrice ?: sale.bitcoinPrice.usable()
                ?: return Valued.Unknown(LeftOutReason.NO_PRICE)
            val currency = (if (basketPrice != null) basket?.currency else sale.bitcoinPriceCurrency)
                ?: return Valued.Unknown(LeftOutReason.UNKNOWN_CURRENCY)
            val total = toFiat(sale.amount, price)
            val tip = toFiat(sale.tipAmountSats, price)
            return Valued.Known(currency.uppercase(Locale.US), total - tip, tip)
        }

        /** The credit side before the tip, or null when the items can't explain the amount. */
        private fun salesLines(value: Valued.Known, basket: CheckoutBasket?): List<LedgerLine>? {
            if (basket == null || basket.items.isEmpty()) {
                return listOf(LedgerLine(LedgerAccount.SalesWithoutVatDetails, -value.beforeTip))
            }
            val fiatItems = basket.getFiatItems()
            if (fiatItems.isNotEmpty() && !basket.currency.equals(value.currency, ignoreCase = true)) {
                return null
            }

            val (withVat, withoutVat) = fiatItems.partition { it.vatEnabled && it.vatRate > 0 }
            val saved = fiatItems.sumOf { it.getGrossTotalCents() }
            // Checkout rounds the whole basket once, to a whole amount in currencies shown without
            // decimals. Its saved items round the price and the VAT of each piece down. Anything
            // beyond that isn't rounding.
            val basketRounding =
                if (Amount.Currency.fromCode(value.currency).isZeroDecimal()) 100L else 1L
            val mostRounding = 2L * basket.getTotalItemCount() + basketRounding

            var inSats = 0L
            if (basket.getSatsItems().isNotEmpty()) {
                // A card can have been charged at a newer price than the basket's. Fiat items have
                // a fixed price, so then the items priced in sats made up the rest.
                inSats = basket.bitcoinPrice.usable()
                    ?.let { toFiat(basket.getSatsDirectTotal(), it) }
                    ?.takeIf { abs(value.beforeTip - saved - it) <= mostRounding }
                    ?: (value.beforeTip - saved)
                if (inSats < 0) return null
            }
            val rounding = value.beforeTip - saved - inSats
            if (abs(rounding) > mostRounding) return null

            val rates = withVat.groupBy { it.vatRate }
            val plain = withoutVat.sumOf { it.getGrossTotalCents() } + inSats
            if (rates.isEmpty()) {
                return listOf(LedgerLine(LedgerAccount.SalesWithoutVatDetails, -(plain + rounding)))
            }
            // What the saved items lost was paid for them, VAT included. Every piece loses about as
            // much whatever its price, so each rate gets its share by the number of pieces.
            val pieces = withVat.sumOf { it.quantity }.toLong()
            var counted = 0L
            return rates.map { (rate, items) ->
                val before = rounding * counted / pieces
                counted += items.sumOf { it.quantity }
                val share = rounding * counted / pieces - before
                LedgerLine(
                    LedgerAccount.Sales(rate), -(items.sumOf { it.getGrossTotalCents() } + share),
                )
            } + LedgerLine(LedgerAccount.SalesWithoutVatDetails, -plain)
        }

        private fun toFiat(sats: Long, price: Double): Long =
            BigDecimal.valueOf(sats)
                .multiply(BigDecimal.valueOf(price))
                .movePointLeft(SATS_DECIMALS)
                .movePointRight(FIAT_DECIMALS)
                .setScale(0, RoundingMode.HALF_UP)
                .toLong()

        private fun Double?.usable(): Double? = this?.takeIf { it > 0 && it.isFinite() }

        private fun String.isSats(): Boolean =
            equals("sat", ignoreCase = true) || equals("sats", ignoreCase = true) ||
                equals("btc", ignoreCase = true)

        private const val SATS_DECIMALS = 8
        private const val FIAT_DECIMALS = 2
    }
}
