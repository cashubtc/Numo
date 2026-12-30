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

/** One paid sale as ledger lines, or the reason it can't be booked. */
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
            val vatByRate = basket.getVatBreakdown()
            val lines = withVat.groupBy { it.vatRate }.flatMap { (rate, items) ->
                listOf(
                    LedgerLine(LedgerAccount.Sales(rate), -items.sumOf { it.getNetTotalCents() }),
                    LedgerLine(LedgerAccount.OutputVat(rate), -(vatByRate[rate] ?: 0L)),
                )
            }
            val plain = withoutVat.sumOf { it.getNetTotalCents() }
            val rest = value.beforeTip + lines.sumOf { it.amount } - plain

            if (basket.getSatsItems().isNotEmpty()) {
                // Fiat items have a fixed price, so items priced in sats made up the rest
                if (rest < 0) return null
                return lines + LedgerLine(LedgerAccount.SalesWithoutVatDetails, -(plain + rest))
            }

            // Checkout rounds the whole basket once, to a whole amount in currencies shown without
            // decimals. Its saved items round the price and the VAT of each piece down. Anything
            // beyond that isn't rounding.
            val basketRounding =
                if (Amount.Currency.fromCode(value.currency).isZeroDecimal()) 100L else 1L
            if (abs(rest) > 2L * basket.getTotalItemCount() + basketRounding) return null
            return lines + LedgerLine(LedgerAccount.SalesWithoutVatDetails, -plain) +
                LedgerLine(LedgerAccount.Rounding, -rest)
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
