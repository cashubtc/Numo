package com.electricdreams.numo.feature.history

import android.content.*
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.electricdreams.numo.core.util.CurrencyManager
import com.electricdreams.numo.R
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.CheckoutBasketItem
import com.electricdreams.numo.core.model.SavedBasket
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.ui.util.DialogHelper
import com.electricdreams.numo.core.util.MintProfileService
import com.electricdreams.numo.core.util.SavedBasketManager
import com.electricdreams.numo.feature.enableEdgeToEdgeWithPill
import com.electricdreams.numo.payment.card.CardAmountResolver
import com.electricdreams.numo.ui.components.CopyIconView
import com.electricdreams.numo.ui.util.TransactionDates
import com.electricdreams.numo.ui.util.TransactionTransitions
import androidx.lifecycle.lifecycleScope
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import kotlinx.coroutines.launch
import java.util.Date

/**
 * Full-screen activity to display detailed transaction information.
 */
class TransactionDetailActivity : AppCompatActivity() {

    private lateinit var entry: PaymentHistoryEntry
    private var paymentType: String? = null
    private var lightningInvoice: String? = null
    private var checkoutBasketJson: String? = null
    private var basketId: String? = null
    private var savedBasket: SavedBasket? = null
    private var tipAmountSats: Long = 0
    private var tipPercentage: Int = 0
    private var paymentId: String? = null
    private var currentLabel: String? = null
    private var status: String = PaymentHistoryEntry.STATUS_COMPLETED
    private var btcPayInvoiceId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        TransactionTransitions.prepareDetail(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdgeWithPill(this)
        setContentView(R.layout.activity_transaction_detail)
        TransactionTransitions.attachDetail(this)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { v, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, insets.top, 0, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }

        // Get transaction data from intent
        val intent = intent
        val token = intent.getStringExtra(EXTRA_TRANSACTION_TOKEN)
        val amount = intent.getLongExtra(EXTRA_TRANSACTION_AMOUNT, 0L)
        val dateMillis = intent.getLongExtra(EXTRA_TRANSACTION_DATE, System.currentTimeMillis())
        val unit = intent.getStringExtra(EXTRA_TRANSACTION_UNIT)
        val entryUnit = intent.getStringExtra(EXTRA_TRANSACTION_ENTRY_UNIT)
        val enteredAmount = intent.getLongExtra(EXTRA_TRANSACTION_ENTERED_AMOUNT, amount)
        val bitcoinPriceValue = intent.getDoubleExtra(EXTRA_TRANSACTION_BITCOIN_PRICE, -1.0)
        val bitcoinPrice = if (bitcoinPriceValue > 0) bitcoinPriceValue else null
        val mintUrl = intent.getStringExtra(EXTRA_TRANSACTION_MINT_URL)
        val paymentRequest = intent.getStringExtra(EXTRA_TRANSACTION_PAYMENT_REQUEST)
        paymentType = intent.getStringExtra(EXTRA_TRANSACTION_PAYMENT_TYPE)
        lightningInvoice = intent.getStringExtra(EXTRA_TRANSACTION_LIGHTNING_INVOICE)
        checkoutBasketJson = intent.getStringExtra(EXTRA_CHECKOUT_BASKET_JSON)
        basketId = intent.getStringExtra(EXTRA_BASKET_ID)
        tipAmountSats = intent.getLongExtra(EXTRA_TRANSACTION_TIP_AMOUNT, 0)
        tipPercentage = intent.getIntExtra(EXTRA_TRANSACTION_TIP_PERCENTAGE, 0)
        paymentId = intent.getStringExtra(EXTRA_TRANSACTION_ID)
        currentLabel = intent.getStringExtra(EXTRA_TRANSACTION_LABEL)
        status = intent.getStringExtra(EXTRA_TRANSACTION_STATUS) ?: PaymentHistoryEntry.STATUS_COMPLETED
        btcPayInvoiceId = intent.getStringExtra(EXTRA_BTCPAY_INVOICE_ID)
        val cardAmountMinorUnits = if (intent.hasExtra(EXTRA_TRANSACTION_CARD_AMOUNT_MINOR_UNITS)) {
            intent.getLongExtra(EXTRA_TRANSACTION_CARD_AMOUNT_MINOR_UNITS, 0L)
        } else {
            null
        }
        val cardCurrency = intent.getStringExtra(EXTRA_TRANSACTION_CARD_CURRENCY)

        // Load saved basket if basketId is available
        basketId?.let { id ->
            savedBasket = SavedBasketManager.getInstance(this).getBasket(id)
        }

        // Create entry object
        entry = PaymentHistoryEntry(
            token = token ?: "",
            amount = amount,
            date = Date(dateMillis),
            rawUnit = unit,
            rawEntryUnit = entryUnit,
            enteredAmount = enteredAmount,
            bitcoinPrice = bitcoinPrice,
            mintUrl = mintUrl,
            paymentRequest = paymentRequest,
            tipAmountSats = tipAmountSats,
            tipPercentage = tipPercentage,
            cardAmountMinorUnits = cardAmountMinorUnits,
            cardCurrency = cardCurrency,
        )

        setupViews()
    }

    private val isWithdrawal: Boolean
        get() = entry.amount < 0

    private val isSettled: Boolean
        get() = status == PaymentHistoryEntry.STATUS_COMPLETED

    /** Priced in fiat and paid by card: no bitcoin was involved, so there are no sats and no rate to show */
    private val isFiatCardSale: Boolean
        get() = paymentType == PaymentHistoryEntry.TYPE_CARD && !entry.getEntryUnit().equals("sat", ignoreCase = true)

    private fun setupViews() {
        val topBar = findViewById<com.electricdreams.numo.ui.components.NumoTopBar>(R.id.top_bar)
        // Back shrinks the details into their row, as system Back does
        topBar.onNavClick { finishAfterTransition() }
        topBar.onActionClick { showOverflowMenu(topBar.actionView) }

        // Display transaction details
        displayTransactionDetails()

        // Print Receipt button - only for settled incoming payments, not withdrawals
        val printReceiptBtn = findViewById<View>(R.id.btn_print_receipt)
        if (isWithdrawal || !isSettled) {
            printReceiptBtn.visibility = View.GONE
        } else {
            printReceiptBtn.setOnClickListener { printReceipt() }
            showDividerWhileScrollable()
        }
    }

    /** A line above the pinned button, while part of the sale is still hidden behind it */
    private fun showDividerWhileScrollable() {
        val scroll: ScrollView = findViewById(R.id.detail_scroll)
        val divider: View = findViewById(R.id.bottom_divider)
        val update = { divider.visibility = if (scroll.canScrollVertically(1)) View.VISIBLE else View.INVISIBLE }
        scroll.viewTreeObserver.addOnScrollChangedListener { update() }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
        // Its content can grow, as when a label is added, without the scroll view itself changing
        scroll.getChildAt(0).addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
    }

    private fun showOverflowMenu(anchor: View) {
        val popup = PopupMenu(this, anchor, android.view.Gravity.END)
        popup.menuInflater.inflate(R.menu.menu_transaction_detail, popup.menu)

        // Style the delete item red to signal destructive action
        popup.menu.findItem(R.id.menu_delete_transaction)?.let { deleteItem ->
            val spannable = android.text.SpannableString(deleteItem.title)
            spannable.setSpan(
                android.text.style.ForegroundColorSpan(getColor(R.color.color_error)),
                0, spannable.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            deleteItem.title = spannable
        }

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_label_transaction -> {
                    showLabelDialog()
                    true
                }
                R.id.menu_delete_transaction -> {
                    showDeleteConfirmation()
                    true
                }
                else -> false
            }
        }

        popup.show()
    }

    private fun displayTransactionDetails() {
        val amountText: TextView = findViewById(R.id.detail_amount)
        val amountSubtitleText: TextView = findViewById(R.id.detail_amount_subtitle)
        val fiatEquivalentText: TextView = findViewById(R.id.detail_fiat_equivalent)

        // Use BASE amount (excluding tip) for display; use absolute value for withdrawals
        val entryUnit = entry.getEntryUnit()
        val tokenUnit = entry.getUnit()
        val lowerTokenUnit = tokenUnit.lowercase()
        val isCustomUnit = lowerTokenUnit != "sat"
        val baseAmountSats = kotlin.math.abs(entry.getBaseAmountSats())
        val charged: ChargedAmount

        if (isCustomUnit) {
            charged = ChargedAmount(formatInTokenUnit(baseAmountSats))
            amountText.text = charged.primary
            amountSubtitleText.visibility = View.GONE
            fiatEquivalentText.visibility = View.GONE
        } else {
            val baseSatAmount = Amount(baseAmountSats, Amount.Currency.BTC)
            // Determine what to show as primary vs secondary amount
            if (entry.enteredAmount > 0 && entry.getEntryUnit() != "sat") {
                // Fiat entry: show fiat large, sats subtitle, no fiat equivalent (already primary)
                val entryCurrency = Amount.Currency.fromCode(entry.getEntryUnit())
                val fiatAmount = Amount(entry.enteredAmount, entryCurrency)
                charged = ChargedAmount(fiatAmount.toString(), sats = baseSatAmount.toString())
                amountText.text = charged.primary
                amountSubtitleText.text = charged.sats
                amountSubtitleText.isVisible = !isFiatCardSale
                fiatEquivalentText.visibility = View.GONE
            } else {
                // Sat entry: show sats large, calculate fiat equivalent if exchange rate available
                charged = ChargedAmount(baseSatAmount.toString())
                amountText.text = charged.primary
                amountSubtitleText.visibility = View.GONE

                val btcPriceForFiat = entry.bitcoinPrice
                if (btcPriceForFiat != null && btcPriceForFiat > 0) {
                    val fiatValue = (baseAmountSats.toDouble() / 100_000_000.0) * btcPriceForFiat
                    val currencyCode = CurrencyManager.getInstance(this).getCurrentCurrency()
                    val fiatCurrency = Amount.Currency.fromCode(currencyCode)
                    val fiatMinorUnits = kotlin.math.round(fiatValue * 100).toLong()
                    val fiatAmount = Amount(fiatMinorUnits, fiatCurrency)
                    fiatEquivalentText.text = "$fiatAmount"
                    fiatEquivalentText.visibility = View.VISIBLE
                } else {
                    fiatEquivalentText.visibility = View.GONE
                }
            }
        }

        // Money that never arrived doesn't look like money that did
        if (status == PaymentHistoryEntry.STATUS_EXPIRED || status == PaymentHistoryEntry.STATUS_FAILED) {
            amountText.setTextColor(getColor(R.color.color_text_secondary))
        }

        // Date, in the device's own format and 12/24-hour setting
        val dateText: TextView = findViewById(R.id.detail_date)
        dateText.text = TransactionDates.full(this, entry.date)

        // Status, only while the payment isn't settled
        val statusText: TextView = findViewById(R.id.detail_status)
        val (statusRes, statusColor) = when (status) {
            PaymentHistoryEntry.STATUS_PENDING -> R.string.payment_history_status_pending to R.color.color_warning
            PaymentHistoryEntry.STATUS_EXPIRED -> R.string.history_row_status_expired to R.color.color_error
            PaymentHistoryEntry.STATUS_FAILED -> R.string.history_row_status_failed to R.color.color_error
            else -> null to null
        }
        if (statusRes != null && statusColor != null) {
            statusText.setText(statusRes)
            statusText.setTextColor(getColor(statusColor))
            statusText.visibility = View.VISIBLE
        } else {
            statusText.visibility = View.GONE
        }

        // Payment Type: only for a settled payment. One that never went through has no type, and
        // "Payment received" under "Expired" would contradict it.
        val paymentTypeText: TextView = findViewById(R.id.detail_payment_type)
        paymentTypeText.text = when {
            isWithdrawal -> getString(R.string.transaction_detail_type_withdrawal)
            paymentType == PaymentHistoryEntry.TYPE_ARKOOR -> getString(R.string.payment_request_arkoor)
            paymentType == PaymentHistoryEntry.TYPE_LIGHTNING -> getString(R.string.transaction_detail_payment_type_lightning_value)
            paymentType == PaymentHistoryEntry.TYPE_CASHU -> getString(R.string.transaction_detail_payment_type_cashu_value)
            paymentType == PaymentHistoryEntry.TYPE_CARD -> getString(R.string.transaction_detail_payment_type_card_value)
            else -> getString(R.string.transaction_detail_type_payment_received)
        }
        val hasType = isWithdrawal || paymentType == PaymentHistoryEntry.TYPE_LIGHTNING ||
            paymentType == PaymentHistoryEntry.TYPE_CASHU || paymentType == PaymentHistoryEntry.TYPE_CARD
        findViewById<View>(R.id.row_transaction_type).visibility =
            if (hasType || isSettled) View.VISIBLE else View.GONE

        // Exchange Rate, once something was exchanged at it
        val exchangeRateRow: View = findViewById(R.id.row_exchange_rate)
        val exchangeRateText: TextView = findViewById(R.id.detail_exchange_rate)

        val btcPrice = entry.bitcoinPrice
        if (btcPrice != null && btcPrice > 0 && isSettled && !isFiatCardSale) {
            val currencyCode = if (entry.getEntryUnit() != "sat" && entry.getEntryUnit() != "BTC") {
                entry.getEntryUnit()
            } else {
                val basket = CheckoutBasket.fromJson(checkoutBasketJson)
                basket?.currency ?: CurrencyManager.getInstance(this).getCurrentCurrency()
            }

            val currency = Amount.Currency.fromCode(currencyCode)
            val priceCurrency = if (currency == Amount.Currency.BTC) {
                Amount.Currency.fromCode(CurrencyManager.getInstance(this).getCurrentCurrency())
            } else {
                currency
            }

            val priceMinorUnits = kotlin.math.round(btcPrice * 100).toLong()
            val formattedPrice = Amount(priceMinorUnits, priceCurrency).toString()

            exchangeRateText.text = formattedPrice
            exchangeRateRow.visibility = View.VISIBLE
        } else {
            exchangeRateRow.visibility = View.GONE
        }

        val isCashu = paymentType == PaymentHistoryEntry.TYPE_CASHU
        val isCard = paymentType == PaymentHistoryEntry.TYPE_CARD

        // Mint display name (falls back to URL host if no name stored).
        // Card payments settle via Stripe and BTCPay sales on the merchant's server: neither
        // touches a mint here, so hide the Mint row.
        val mintRow: View = findViewById(R.id.row_mint)
        val mintUrlText: TextView = findViewById(R.id.detail_mint_url)
        val primaryMintUrl = entry.mintUrl ?: entry.lightningMintUrl

        if (isCard || !btcPayInvoiceId.isNullOrEmpty()) {
            mintRow.visibility = View.GONE
        } else {
            if (!primaryMintUrl.isNullOrEmpty()) {
                val displayName = getMintDisplayName(primaryMintUrl)
                mintUrlText.text = displayName

                // If no cached mint info, try fetching it in the background and update
                val mintManager = MintManager.getInstance(this)
                if (mintManager.getMintInfo(primaryMintUrl) == null) {
                    lifecycleScope.launch {
                        try {
                            MintProfileService.getInstance(this@TransactionDetailActivity)
                                .fetchAndStoreMintProfile(primaryMintUrl)
                            // Re-read display name after fetch
                            val updatedName = getMintDisplayName(primaryMintUrl)
                            if (updatedName != displayName) {
                                mintUrlText.text = updatedName
                            }
                        } catch (_: Exception) {
                            // Keep the URL-based fallback
                        }
                    }
                }
            } else {
                mintUrlText.text = getString(R.string.transaction_detail_mint_unknown)
            }
            // No mint yet is expected until a payment settles; "Unknown" is only worth saying after
            mintRow.visibility =
                if (!primaryMintUrl.isNullOrEmpty() || isSettled) View.VISIBLE else View.GONE
        }

        // Sent To row (withdrawals only)
        val sentToRow: View = findViewById(R.id.row_sent_to)
        val sentToText: TextView = findViewById(R.id.detail_sent_to)

        val destination = entry.paymentRequest
        if (isWithdrawal && !destination.isNullOrEmpty()) {
            // An invoice is only ever compared by its ends; an address is read
            sentToText.text = if ('@' in destination) destination else shortenId(destination)
            setUpCopy(sentToRow, R.id.icon_copy_destination) { copyDestination(destination) }
            sentToRow.visibility = View.VISIBLE
        } else {
            sentToRow.visibility = View.GONE
        }

        // BTCPay invoice row, to find the sale in the merchant's BTCPay Server
        val btcPayInvoice = btcPayInvoiceId
        val btcPayInvoiceRow: View = findViewById(R.id.row_btcpay_invoice)
        btcPayInvoiceRow.visibility = if (btcPayInvoice.isNullOrEmpty()) View.GONE else View.VISIBLE
        if (!btcPayInvoice.isNullOrEmpty()) {
            findViewById<TextView>(R.id.detail_btcpay_invoice).text = btcPayInvoice
            setUpCopy(btcPayInvoiceRow, R.id.icon_copy_btcpay_invoice) {
                copyToClipboard("BTCPay invoice", btcPayInvoice, R.string.history_toast_invoice_copied)
            }
        }

        // Invoice / Transaction ID row
        val invoiceRow: View = findViewById(R.id.row_invoice)
        val invoiceLabel: TextView = findViewById(R.id.detail_invoice_label)
        val invoiceValue: TextView = findViewById(R.id.detail_invoice_value)

        val invoice = lightningInvoice
        if (!invoice.isNullOrEmpty()) {
            invoiceLabel.text = when {
                paymentType == PaymentHistoryEntry.TYPE_ARKOOR ->
                    getString(R.string.payment_request_arkoor_address)
                isCashu -> getString(R.string.transaction_detail_cashu_request_label)
                isCard -> getString(R.string.transaction_detail_transaction_id_label)
                else -> getString(R.string.transaction_detail_invoice_label)
            }
            invoiceValue.text = shortenId(invoice)
            setUpCopy(invoiceRow, R.id.icon_copy_invoice) {
                if (isCard) {
                    copyToClipboard(
                        "Stripe PaymentIntent",
                        invoice,
                        R.string.transaction_detail_toast_id_copied,
                    )
                } else {
                    copyLightningInvoice()
                }
            }
            invoiceRow.visibility = View.VISIBLE
        } else if (entry.token.isNotEmpty()) {
            invoiceLabel.text = if (isCashu) {
                getString(R.string.transaction_detail_cashu_request_label)
            } else {
                getString(R.string.transaction_detail_transaction_id_label)
            }
            invoiceValue.text = shortenId(entry.token)
            setUpCopy(invoiceRow, R.id.icon_copy_invoice) { copyToken() }
            invoiceRow.visibility = View.VISIBLE
        } else {
            invoiceRow.visibility = View.GONE
        }

        updateLabel()

        findViewById<View>(R.id.payment_header).isVisible = PAYMENT_ROWS.any { findViewById<View>(it).isVisible }

        // What was sold and how it adds up
        displaySale(charged)
    }

    /** The sale before tip as the headline shows it, with its sats when it was charged in fiat */
    private data class ChargedAmount(val primary: String, val sats: String? = null)

    /** An amount in a mint's own unit (e.g. "usd" ecash), which has no sats behind it */
    private fun formatInTokenUnit(value: Long): String {
        val tokenUnit = entry.getUnit().lowercase()
        val currency = Amount.Currency.fromCode(tokenUnit)
        return if (currency.symbol != tokenUnit.uppercase()) {
            Amount(if (currency.isZeroDecimal()) value * 100 else value, currency).toString()
        } else {
            "$value ${tokenUnit.uppercase()}"
        }
    }

    /** Whether the headline is in fiat and there is a rate to value the tip the same way */
    private fun isValuedInFiat(): Boolean =
        entry.getUnit().equals("sat", ignoreCase = true) &&
            !entry.getEntryUnit().equals("sat", ignoreCase = true) &&
            entry.enteredAmount > 0 && (entry.bitcoinPrice ?: 0.0) > 0

    /** The tip in hundredths of the sale's currency, at the sale's own rate */
    private fun tipMinorUnits(): Long =
        kotlin.math.round(entry.tipAmountSats / 100_000_000.0 * (entry.bitcoinPrice ?: 0.0) * 100).toLong()

    private fun formatTip(): String = when {
        !entry.getUnit().equals("sat", ignoreCase = true) -> formatInTokenUnit(entry.tipAmountSats)
        isValuedInFiat() -> Amount(tipMinorUnits(), Amount.Currency.fromCode(entry.getEntryUnit())).toString()
        else -> Amount(entry.tipAmountSats, Amount.Currency.BTC).toString()
    }

    /** Everything the customer paid, tip included. For a card, exactly what Stripe charged. */
    private fun formatTotalWithTip(): String {
        val cardMinorUnits = entry.cardAmountMinorUnits
        val cardCurrency = entry.cardCurrency
        if (paymentType == PaymentHistoryEntry.TYPE_CARD && cardMinorUnits != null && cardCurrency != null) {
            CardAmountResolver.toAmount(CardAmountResolver.CardAmount(cardMinorUnits, cardCurrency))
                ?.let { return it.toString() }
        }
        return when {
            !entry.getUnit().equals("sat", ignoreCase = true) -> formatInTokenUnit(entry.amount)
            isValuedInFiat() -> Amount(
                entry.enteredAmount + tipMinorUnits(), Amount.Currency.fromCode(entry.getEntryUnit()),
            ).toString()
            else -> Amount(entry.amount, Amount.Currency.BTC).toString()
        }
    }

    /**
     * What was sold and how it adds up, in plain lines as on a receipt: the items, the tip and the
     * total, then the VAT in it. A single line with no tip gets no total; the headline already is it.
     */
    private fun displaySale(charged: ChargedAmount) {
        // Use saved basket data if available, otherwise fall back to checkoutBasketJson
        val basket = (savedBasket?.let(::convertSavedBasketToCheckoutBasket)
            ?: CheckoutBasket.fromJson(checkoutBasketJson))
            ?.takeIf { it.items.isNotEmpty() }
        val hasTip = !isWithdrawal && entry.tipAmountSats > 0
        if (basket == null && !hasTip) return

        val header: TextView = findViewById(R.id.items_header)
        val items: LinearLayout = findViewById(R.id.sale_items)
        val sums: LinearLayout = findViewById(R.id.sale_sums)
        items.removeAllViews()
        sums.removeAllViews()

        if (basket != null) {
            header.setText(R.string.basket_receipt_items_header)
            addItems(items, basket)
        } else {
            header.setText(R.string.transaction_detail_amount_label)
            addLine(items, name = getString(R.string.insights_quick_charge), amount = charged.primary)
        }
        header.visibility = View.VISIBLE
        items.visibility = View.VISIBLE

        if (hasTip) {
            val label = if (entry.tipPercentage > 0) {
                getString(R.string.basket_receipt_tip_label_with_percentage, entry.tipPercentage)
            } else {
                getString(R.string.basket_receipt_tip_label)
            }
            addSum(sums, label, formatTip())
        }
        if (hasTip || items.childCount > 1) {
            val isPaid = status == PaymentHistoryEntry.STATUS_COMPLETED
            val label = getString(
                if (hasTip && isPaid) R.string.transaction_detail_total_paid_label
                else R.string.basket_receipt_total_label,
            )
            addSum(sums, label, if (hasTip) formatTotalWithTip() else charged.primary, SumStyle.TOTAL)
        }
        // Prices include VAT, so it comes after the total: before it, the lines wouldn't add up
        basket?.getVatBreakdown()?.forEach { (rate, cents) ->
            val vat = Amount(cents, currencyOf(basket)).toString()
            addSum(sums, getString(R.string.basket_receipt_vat_label, rate), vat, SumStyle.NOTE)
        }

        if (sums.childCount > 0) {
            findViewById<View>(R.id.sale_divider).visibility = View.VISIBLE
            sums.visibility = View.VISIBLE
        }
    }

    /** Read from JSON, so a basket saved without its currency has none despite the type */
    private fun currencyOf(basket: CheckoutBasket): Amount.Currency =
        Amount.Currency.fromCode(basket.currency ?: entry.getEntryUnit())

    private fun addItems(parent: LinearLayout, basket: CheckoutBasket) {
        val currency = currencyOf(basket)
        val satsCharged = satsChargedForFiatItems(basket)
        basket.items.forEachIndexed { index, item ->
            val (unitPrice, total) = if (item.isFiatPrice()) {
                Amount(item.getGrossPricePerUnitCents(), currency) to
                    Amount(item.getGrossTotalCents(), currency)
            } else {
                Amount(item.priceSats, Amount.Currency.BTC) to
                    Amount(item.getNetTotalSats(), Amount.Currency.BTC)
            }
            val inSats = satsCharged[index]?.let { Amount(it, Amount.Currency.BTC) }
            val price = when {
                item.quantity > 1 -> getString(R.string.basket_receipt_item_each, unitPrice)
                inSats != null -> unitPrice.toString()
                else -> null
            }
            addLine(
                parent,
                quantity = getString(R.string.transaction_detail_item_quantity, item.quantity),
                name = item.name,
                note = listOfNotNull(item.variationName?.takeIf { it.isNotBlank() }, price)
                    .joinToString(", "),
                amount = (inSats ?: total).toString(),
            )
        }
    }

    /**
     * What each item with a fiat price came to in sats, by its place in the basket, when the sale
     * was charged in sats: checkout does that for a basket priced both ways. Shared out from the
     * amount charged, so that the lines add up to the total to the sat. Empty for any other sale.
     */
    private fun satsChargedForFiatItems(basket: CheckoutBasket): Map<Int, Long> {
        val isInSats = entry.getUnit().equals("sat", ignoreCase = true) &&
            entry.getEntryUnit().equals("sat", ignoreCase = true)
        val sats = entry.getBaseAmountSats() - basket.getSatsDirectTotal()
        val cents = basket.getFiatGrossTotalCents()
        if (!isInSats || sats <= 0 || cents <= 0) return emptyMap()

        var centsSoFar = 0L
        var satsSoFar = 0L
        return basket.items.withIndex().filter { it.value.isFiatPrice() }.associate { (index, item) ->
            centsSoFar += item.getGrossTotalCents()
            val upToHere = kotlin.math.round(sats.toDouble() * centsSoFar / cents).toLong()
            index to (upToHere - satsSoFar).also { satsSoFar = upToHere }
        }
    }

    private fun addLine(
        parent: LinearLayout,
        name: String,
        amount: String,
        quantity: String? = null,
        note: String = "",
    ) {
        val line = layoutInflater.inflate(R.layout.item_receipt_line, parent, false)
        line.findViewById<TextView>(R.id.line_quantity).text = quantity
        line.findViewById<TextView>(R.id.line_name).text = name
        line.findViewById<TextView>(R.id.line_amount).text = amount
        line.findViewById<TextView>(R.id.line_note).apply {
            text = note
            visibility = if (note.isEmpty()) View.GONE else View.VISIBLE
        }
        parent.addView(line)
    }

    /** A NOTE belongs to the total above it, so it is smaller and closer than a line that adds to it */
    private enum class SumStyle { LINE, TOTAL, NOTE }

    private fun addSum(parent: LinearLayout, label: String, amount: String, style: SumStyle = SumStyle.LINE) {
        val sum = layoutInflater.inflate(R.layout.item_receipt_sum, parent, false)
        val texts = listOf(R.id.sum_label to label, R.id.sum_amount to amount)
        texts.forEach { (id, value) ->
            sum.findViewById<TextView>(id).apply {
                text = value
                when (style) {
                    SumStyle.LINE -> Unit
                    SumStyle.TOTAL -> setTextAppearance(R.style.Text_BodyBold)
                    SumStyle.NOTE -> {
                        setTextAppearance(R.style.Text_Caption)
                        setTextColor(getColor(R.color.color_text_secondary))
                    }
                }
                // As the lines around it, so that the digits stay in their columns
                letterSpacing = 0f
            }
        }
        if (style == SumStyle.NOTE) {
            sum.setPaddingRelative(
                sum.paddingStart, 0, sum.paddingEnd, resources.getDimensionPixelSize(R.dimen.space_xs),
            )
        }
        parent.addView(sum)
    }

    /**
     * The start and the end of a long ID, which is what one is compared by. Anything that fits is
     * left whole, such as a Stripe ID. Shortened here rather than by its view alone, so that
     * TalkBack doesn't read out hundreds of characters.
     */
    private fun shortenId(id: String): String =
        if (id.length <= MAX_ID_LENGTH) id else "${id.take(ID_END_LENGTH)}\u2026${id.takeLast(ID_END_LENGTH)}"

    private fun getMintDisplayName(mintUrl: String): String {
        return MintManager.getInstance(this).getMintDisplayName(mintUrl)
    }

    private fun printReceipt() {
        // Use saved basket data if available, otherwise fall back to checkoutBasketJson
        val basketJsonToUse = if (savedBasket != null) {
            convertSavedBasketToCheckoutBasket(savedBasket!!).toJson()
        } else {
            checkoutBasketJson
        }

        val basket = CheckoutBasket.fromJson(basketJsonToUse)
        val receiptPrinter = com.electricdreams.numo.core.util.ReceiptPrinter(this)
        
        val txId = if (paymentType == PaymentHistoryEntry.TYPE_CARD) {
            entry.paymentRequest
        } else {
            entry.token.takeIf { it.isNotEmpty() } ?: lightningInvoice
        }
        val enteredCurrency = entry.getEntryUnit() ?: com.electricdreams.numo.core.util.CurrencyManager.getInstance(this).getCurrentCurrency()

        val receiptData = com.electricdreams.numo.core.util.ReceiptPrinter.ReceiptData(
            basket = basket,
            paymentType = paymentType,
            paymentDate = entry.date,
            transactionId = txId,
            mintUrl = entry.mintUrl,
            bitcoinPrice = entry.bitcoinPrice,
            totalSatoshis = entry.amount,
            enteredAmount = entry.enteredAmount,
            enteredCurrency = enteredCurrency,
            tipAmountSats = entry.tipAmountSats,
            tipPercentage = entry.tipPercentage,
            cardAmountMinorUnits = entry.cardAmountMinorUnits,
            cardCurrency = entry.cardCurrency,
        )
        receiptPrinter.printReceipt(receiptData)
    }

    private fun convertSavedBasketToCheckoutBasket(savedBasket: SavedBasket): CheckoutBasket {
        val checkoutItems = savedBasket.items.map { basketItem ->
            CheckoutBasketItem.fromBasketItem(
                basketItem = basketItem,
                currencyCode = CurrencyManager.getInstance(this).getCurrentCurrency(),
            )
        }

        val currency = CurrencyManager
            .getInstance(this)
            .getCurrentCurrency()

        return CheckoutBasket(
            id = savedBasket.id,
            checkoutTimestamp = savedBasket.paidAt ?: savedBasket.updatedAt,
            items = checkoutItems,
            currency = currency,
            bitcoinPrice = entry.bitcoinPrice,
            totalSatoshis = entry.amount,
        )
    }

    private fun copyToken() {
        copyToClipboard("Cashu Token", entry.token, R.string.history_toast_token_copied)
    }

    private fun copyLightningInvoice() {
        val invoice = lightningInvoice ?: return
        copyToClipboard("Lightning Invoice", invoice, R.string.history_toast_invoice_copied)
    }

    private fun copyDestination(destination: String) {
        copyToClipboard("Destination", destination, R.string.transaction_detail_destination_copied)
    }

    /** Makes all of [row] copy when tapped, and its icon show that it did */
    private fun setUpCopy(row: View, iconId: Int, copy: () -> Unit) {
        val icon: CopyIconView = row.findViewById(iconId)
        row.setOnClickListener {
            copy()
            icon.confirm()
        }
        // TalkBack reads the row's own label and value, then says what a double tap does
        ViewCompat.replaceAccessibilityAction(
            row, AccessibilityActionCompat.ACTION_CLICK, getString(R.string.transaction_row_copy), null,
        )
    }

    // Android 13+ confirms every copy itself; a toast on top would say it twice
    private fun copyToClipboard(label: String, text: String, toastRes: Int) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, getString(toastRes), Toast.LENGTH_SHORT).show()
        }
    }

    private fun showLabelDialog() {
        DialogHelper.showInput(this, DialogHelper.InputConfig(
            title = getString(R.string.transaction_detail_label_dialog_title),
            hint = getString(R.string.transaction_detail_label_dialog_hint),
            initialValue = currentLabel ?: "",
            saveText = getString(R.string.transaction_detail_label_dialog_save),
            onSave = { label ->
                currentLabel = label.ifBlank { null }
                paymentId?.let { id ->
                    PaymentsHistoryActivity.updateLabel(this, id, currentLabel)
                    AutoWithdrawManager.getInstance(this).updateWithdrawalLabel(id, currentLabel)
                }
                updateLabel()
            }
        ))
    }

    /** Right under the date, where a label just saved is seen. Underlined, as tapping it changes it. */
    private fun updateLabel() {
        val label: TextView = findViewById(R.id.detail_label_value)
        label.text = currentLabel
        label.isVisible = !currentLabel.isNullOrBlank()
        label.paintFlags = label.paintFlags or Paint.UNDERLINE_TEXT_FLAG
        label.setOnClickListener { showLabelDialog() }
        ViewCompat.replaceAccessibilityAction(
            label, AccessibilityActionCompat.ACTION_CLICK, getString(R.string.transaction_detail_menu_label), null,
        )
    }

    private fun showDeleteConfirmation() {
        DialogHelper.showConfirmation(this, DialogHelper.ConfirmationConfig(
            title = getString(R.string.history_dialog_delete_title),
            message = getString(R.string.history_dialog_delete_message),
            confirmText = getString(R.string.history_dialog_delete_positive),
            isDestructive = true,
            onConfirm = { deleteTransaction() }
        ))
    }

    // By id, so a delete works wherever the details were opened from (Activity, Sales, a receipt)
    private fun deleteTransaction() {
        paymentId?.let { id ->
            PaymentsHistoryActivity.deletePayment(this, id)
            AutoWithdrawManager.getInstance(this).deleteHistoryEntry(id)
        }
        finish()
    }

    companion object {
        /** About what fits beside the copy icon at the default text size */
        private const val MAX_ID_LENGTH = 32
        private const val ID_END_LENGTH = 14

        /** What can be under the payment header */
        private val PAYMENT_ROWS = listOf(
            R.id.row_transaction_type, R.id.row_exchange_rate, R.id.row_mint,
            R.id.row_sent_to, R.id.row_btcpay_invoice, R.id.row_invoice,
        )

        const val EXTRA_TRANSACTION_TOKEN = "transaction_token"
        const val EXTRA_TRANSACTION_AMOUNT = "transaction_amount"
        const val EXTRA_TRANSACTION_DATE = "transaction_date"
        const val EXTRA_TRANSACTION_UNIT = "transaction_unit"
        const val EXTRA_TRANSACTION_ENTRY_UNIT = "transaction_entry_unit"
        const val EXTRA_TRANSACTION_ENTERED_AMOUNT = "transaction_entered_amount"
        const val EXTRA_TRANSACTION_BITCOIN_PRICE = "transaction_bitcoin_price"
        const val EXTRA_TRANSACTION_MINT_URL = "transaction_mint_url"
        const val EXTRA_TRANSACTION_PAYMENT_REQUEST = "transaction_payment_request"
        const val EXTRA_TRANSACTION_PAYMENT_TYPE = "transaction_payment_type"
        const val EXTRA_TRANSACTION_LIGHTNING_INVOICE = "transaction_lightning_invoice"
        const val EXTRA_CHECKOUT_BASKET_JSON = "checkout_basket_json"
        const val EXTRA_BASKET_ID = "basket_id"
        const val EXTRA_TRANSACTION_TIP_AMOUNT = "transaction_tip_amount"
        const val EXTRA_TRANSACTION_TIP_PERCENTAGE = "transaction_tip_percentage"
        const val EXTRA_TRANSACTION_CARD_AMOUNT_MINOR_UNITS = "transaction_card_amount_minor_units"
        const val EXTRA_TRANSACTION_CARD_CURRENCY = "transaction_card_currency"
        const val EXTRA_TRANSACTION_ID = "transaction_id"
        const val EXTRA_TRANSACTION_LABEL = "transaction_label"
        const val EXTRA_TRANSACTION_STATUS = "transaction_status"
        const val EXTRA_BTCPAY_INVOICE_ID = "btcpay_invoice_id"
    }
}
