package com.electricdreams.numo.feature.history

import android.content.Context
import android.net.Uri
import android.util.Log
import android.widget.Toast
import com.electricdreams.numo.R
import com.electricdreams.numo.core.data.model.HistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.util.CurrencyManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.autowithdraw.WithdrawHistoryEntry
import com.electricdreams.numo.payment.card.CardAmountResolver
import com.electricdreams.numo.payment.card.CardSale
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Helper for exporting activity/transaction history to a CSV file.
 */
object ActivityCsvExportHelper {

    private const val TAG = "ActivityCsvExport"

    /** How a withdrawal saves that it was made as an ecash token */
    private const val TOKEN_DESTINATION = "manual_token"

    /**
     * Export activity history to a CSV [uri].
     *
     * @param context Activity or application context used for IO and toasts.
     * @param uri     The URI returned by the system file picker (CreateDocument).
     */
    fun exportActivityToCsvUri(context: Context, uri: Uri) {
        try {
            val outputStream = context.contentResolver.openOutputStream(uri)
            if (outputStream == null) {
                Toast.makeText(
                    context,
                    context.getString(R.string.history_export_error),
                    Toast.LENGTH_SHORT
                ).show()
                return
            }

            outputStream.use { stream ->
                val success = exportActivityToCsv(context, stream)
                if (success) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.history_export_success),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(
                        context,
                        context.getString(R.string.history_export_error),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error exporting activity CSV: ${e.message}", e)
            Toast.makeText(
                context,
                context.getString(R.string.history_export_error),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    internal fun exportActivityToCsv(context: Context, outputStream: OutputStream): Boolean {
        try {
            val writer = BufferedWriter(OutputStreamWriter(outputStream))

            // Write header row
            val header = arrayOf(
                "Date",
                "Payment Direction",
                "Payment Method",
                "Status",
                "Raw Amount",
                "Unit",
                "Amount (Formatted)",
                "Fiat Equivalent",
                "Exchange Rate",
                "Mint",
                "Invoice/Cashu Request",
                "Sent To",
                "Label",
                "Items",
                "Transaction ID",
                "Date (UTC)",
                "Raw Tip",
                "Raw Fee",
                "BTCPay Invoice ID",
            )
            writer.write(header.joinToString(",") { formatCsvField(it) })
            writer.write("\n")

            // Load all transactions (same merge logic as PaymentsHistoryActivity.loadHistory)
            val allEntries = loadAllTransactions(context)

            val mintManager = MintManager.getInstance(context)
            val currencyManager = CurrencyManager.getInstance(context)
            val defaultCurrencyCode = currencyManager.getCurrentCurrency()
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            val utcDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }

            for (entry in allEntries) {
                val isWithdrawal = entry.amount < 0
                val isCardSale = entry is PaymentHistoryEntry &&
                    entry.paymentType == PaymentHistoryEntry.TYPE_CARD
                val cardSale = (entry as? PaymentHistoryEntry)?.let { CardSale.of(it) }

                // Date
                val date = dateFormat.format(entry.date)

                // Payment Direction
                val direction = if (isWithdrawal) "Withdrawal" else "Received"

                // Payment Method
                val method = when (entry) {
                    is PaymentHistoryEntry -> when (entry.paymentType) {
                        PaymentHistoryEntry.TYPE_ARKOOR -> "Arkoor"
                        PaymentHistoryEntry.TYPE_LIGHTNING -> "Lightning"
                        PaymentHistoryEntry.TYPE_CASHU -> "Cashu"
                        PaymentHistoryEntry.TYPE_CARD -> "Card"
                        else -> "Cashu"
                    }
                    is WithdrawHistoryEntry ->
                        if (entry.destinationType == TOKEN_DESTINATION || entry.token != null) {
                            "Cashu"
                        } else {
                            "Lightning"
                        }
                    else -> "Cashu"
                }

                // Status
                val status = when (entry.status) {
                    PaymentHistoryEntry.STATUS_COMPLETED -> "Completed"
                    PaymentHistoryEntry.STATUS_PENDING -> "Pending"
                    PaymentHistoryEntry.STATUS_EXPIRED -> "Expired"
                    PaymentHistoryEntry.STATUS_FAILED -> "Failed"
                    PaymentHistoryEntry.STATUS_CANCELLED -> "Cancelled"
                    else -> entry.status
                }

                // Amount in the smallest unit of what was paid: sats, or cents for a card. A card
                // sale brings in no sats, so an older one without its charge has no amount here.
                val rawAmount = when {
                    cardSale != null -> cardSale.charged.minorUnits.toString()
                    isCardSale -> ""
                    else -> kotlin.math.abs(entry.amount).toString()
                }

                // Unit and Formatted Amount
                val entryUnit = when {
                    cardSale != null -> cardSale.charged.currency
                    isCardSale -> ""
                    entry is PaymentHistoryEntry -> entry.getUnit()
                    else -> "sat"
                }
                val lowerEntryUnit = entryUnit.lowercase(Locale.US)
                val isCustomUnit = lowerEntryUnit != "sat" && lowerEntryUnit != "sats" && lowerEntryUnit != "btc"

                val formattedAmount = if (cardSale != null) {
                    CardAmountResolver.toAmount(cardSale.beforeTip)?.toString() ?: ""
                } else if (isCardSale) {
                    ""
                } else if (isCustomUnit) {
                    val currency = Amount.Currency.fromCode(lowerEntryUnit)
                    if (currency.symbol != lowerEntryUnit.uppercase(Locale.US)) {
                        val valueToFormat = if (currency.isZeroDecimal()) {
                            kotlin.math.abs(entry.getBaseAmountSats()) * 100
                        } else {
                            kotlin.math.abs(entry.getBaseAmountSats())
                        }
                        Amount(valueToFormat, currency).toString()
                    } else {
                        "${kotlin.math.abs(entry.getBaseAmountSats())} ${entryUnit.uppercase(Locale.US)}"
                    }
                } else {
                    val baseAmountSats = kotlin.math.abs(entry.getBaseAmountSats())
                    val satAmount = Amount(baseAmountSats, Amount.Currency.BTC)
                    satAmount.toString()
                }

                // Determine the fiat currency to use
                val fiatCurrencyCode = if (entry.getEntryUnit() != "sat" &&
                    entry.getEntryUnit() != "BTC" &&
                    entry.getEntryUnit() != "sats"
                ) {
                    entry.getEntryUnit()
                } else {
                    // Sales saved before the rate's currency was recorded fall back to today's
                    savedPriceCurrency(entry) ?: defaultCurrencyCode
                }
                val fiatCurrency = Amount.Currency.fromCode(fiatCurrencyCode)

                // Amount (Fiat)
                val amountFiat = if (cardSale != null) {
                    formattedAmount
                } else {
                    computeFiatAmount(entry, fiatCurrency)
                }

                // Exchange Rate
                val bitcoinPrice = savedPrice(entry)
                val exchangeRate = if (bitcoinPrice != null && bitcoinPrice > 0) {
                    val priceMinorUnits = kotlin.math.round(bitcoinPrice * 100).toLong()
                    Amount(priceMinorUnits, fiatCurrency).toString()
                } else {
                    ""
                }

                // Mint
                val mintUrl = when (entry) {
                    is PaymentHistoryEntry -> entry.mintUrl ?: entry.lightningMintUrl
                    is WithdrawHistoryEntry -> entry.mintUrl
                    else -> entry.mintUrl
                }
                val mint = if (!mintUrl.isNullOrEmpty()) {
                    mintManager.getMintDisplayName(mintUrl)
                } else {
                    ""
                }

                // Invoice/Cashu Request (full, non-truncated). Never a token: whoever holds one can
                // spend it, and this file is meant to be passed on.
                val paymentReference =
                    (entry as? PaymentHistoryEntry)?.getPaymentReference() ?: ""

                // Sent To (withdrawals only)
                val sentTo = when (entry) {
                    is PaymentHistoryEntry -> if (isWithdrawal) entry.paymentRequest ?: "" else ""
                    is WithdrawHistoryEntry -> entry.destination.ifBlank { entry.lightningAddress ?: "" }
                    else -> ""
                }

                // Label
                val label = entry.label ?: ""

                // Items
                val itemsStr = if (entry is PaymentHistoryEntry && entry.hasCheckoutBasket()) {
                    val basket = entry.getCheckoutBasket()
                    basket?.items?.joinToString("; ") { item ->
                        "${item.displayName} (x${item.quantity})"
                    } ?: ""
                } else {
                    ""
                }

                // Transaction ID
                val transactionId = entry.id

                // Raw Tip, part of Raw Amount and in the same unit
                val rawTip = when {
                    cardSale != null -> cardSale.tip.minorUnits.toString()
                    entry !is PaymentHistoryEntry || isCardSale -> ""
                    else -> entry.tipAmountSats.toString()
                }

                // Raw Fee, on top of Raw Amount and in the same unit
                // Only a completed withdrawal has one: until then Numo holds the most it could be.
                val rawFee = (entry as? WithdrawHistoryEntry)
                    ?.takeIf { it.isCompleted() }?.feeSats?.toString() ?: ""

                val btcPayInvoiceId = (entry as? PaymentHistoryEntry)?.btcPayInvoiceId ?: ""

                val row = arrayOf(
                    date,
                    direction,
                    method,
                    status,
                    rawAmount,
                    entryUnit,
                    formattedAmount,
                    amountFiat,
                    exchangeRate,
                    mint,
                    paymentReference,
                    sentTo,
                    label,
                    itemsStr,
                    transactionId,
                    utcDateFormat.format(entry.date),
                    rawTip,
                    rawFee,
                    btcPayInvoiceId,
                )
                writer.write(row.joinToString(",") { formatCsvField(it) })
                writer.write("\n")
            }

            writer.flush()
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error generating activity CSV: ${e.message}", e)
            return false
        }
    }

    /**
     * Load all transactions (payments + withdrawals), merged and sorted by date descending.
     * Same logic as PaymentsHistoryActivity.loadHistory().
     */
    private fun loadAllTransactions(context: Context): List<HistoryEntry> {
        val paymentHistory: List<HistoryEntry> = PaymentsHistoryActivity.getPaymentHistory(context)
        val withdrawHistory: List<HistoryEntry> = AutoWithdrawManager.getInstance(context)
            .getHistory()
            .filter { it.status != WithdrawHistoryEntry.STATUS_FAILED }

        return (paymentHistory + withdrawHistory)
            .sortedByDescending { it.date.time }
    }

    /**
     * Compute the fiat amount string for a transaction, before any tip, using the stored
     * exchange rate.
     */
    private fun computeFiatAmount(entry: HistoryEntry, fiatCurrency: Amount.Currency): String {
        // If the entry was made in fiat, use the entered amount directly
        val entryUnit = entry.getEntryUnit()
        if (entryUnit != "sat" && entryUnit != "BTC" && entryUnit != "sats" && entry.enteredAmount > 0) {
            val entryCurrency = Amount.Currency.fromCode(entryUnit)
            return Amount(entry.enteredAmount, entryCurrency).toString()
        }

        // Otherwise, calculate from sats using stored bitcoin price
        val btcPrice = savedPrice(entry)
        if (btcPrice != null && btcPrice > 0) {
            val absSats = kotlin.math.abs(entry.getBaseAmountSats())
            val fiatValue = (absSats.toDouble() / 100_000_000.0) * btcPrice
            val fiatMinorUnits = kotlin.math.round(fiatValue * 100).toLong()
            return Amount(fiatMinorUnits, fiatCurrency).toString()
        }

        return ""
    }

    private fun savedPrice(entry: HistoryEntry): Double? = when (entry) {
        is PaymentHistoryEntry -> entry.bitcoinPrice
        is WithdrawHistoryEntry -> entry.bitcoinPrice
        else -> null
    }

    /** The currency of the rate saved with [entry], or null when it wasn't recorded. */
    private fun savedPriceCurrency(entry: HistoryEntry): String? = when (entry) {
        is PaymentHistoryEntry -> entry.bitcoinPriceCurrency
        is WithdrawHistoryEntry -> entry.bitcoinPriceCurrency
        else -> null
    }

    /**
     * Format a field for CSV output, escaping quotes and wrapping if needed.
     */
    private fun formatCsvField(field: String): String {
        var result = field
        if (result.contains("\"")) {
            result = result.replace("\"", "\"\"")
        }
        if (result.contains(",") || result.contains("\"") || result.contains("\n")) {
            result = "\"$result\""
        }
        return result
    }
}
