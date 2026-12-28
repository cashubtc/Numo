package com.electricdreams.numo.core.data.model

import com.electricdreams.numo.ndef.CashuPaymentHelper
import com.google.gson.annotations.SerializedName
import java.util.Date
import java.util.UUID

/**
 * Represents a payment transaction in the history.
 * Stores comprehensive information about received payments.
 */
data class PaymentHistoryEntry(
    /** Unique identifier for this entry (for updates) */
    @SerializedName("id")
    override val id: String = UUID.randomUUID().toString(),

    @SerializedName("token")
    val token: String,

    @SerializedName("amount")
    override val amount: Long,

    @SerializedName("date")
    override val date: Date,

    // Backing fields can be null (for safety with old/Java callers),
    // public getters always normalize to non-null with sensible defaults.
    @SerializedName("unit")
    private val rawUnit: String? = "sat", // Unit of the cashu token (e.g., "sat")

    @SerializedName("entryUnit")
    private val rawEntryUnit: String? = "sat", // Unit with which it was entered (e.g., "USD", "sat")

    @SerializedName("enteredAmount")
    override val enteredAmount: Long, // Amount as it was entered (cents for fiat, sats for BTC)

    @SerializedName("bitcoinPrice")
    val bitcoinPrice: Double? = null, // Bitcoin price at time of payment (can be null)

    @SerializedName("mintUrl")
    override val mintUrl: String? = null, // Mint from which it was received

    @SerializedName("paymentRequest")
    val paymentRequest: String? = null, // The payment request it was received with (optional)

    /** Payment status: "pending", "completed", or "cancelled" */
    @SerializedName("status")
    private val rawStatus: String? = "completed",

    /** Payment type: "cashu", "lightning", "arkoor", "card", or null for pending/unknown */
    @SerializedName("paymentType")
    val paymentType: String? = null,

    /** BOLT11 invoice for this checkout. */
    @SerializedName("lightningInvoice")
    val lightningInvoice: String? = null,

    /** Lightning mint quote ID for resuming pending payments. */
    @SerializedName("lightningQuoteId")
    val lightningQuoteId: String? = null,

    /** Mint URL for lightning payment - for resuming */
    @SerializedName("lightningMintUrl")
    val lightningMintUrl: String? = null,

    /** Independent Arkoor request and mint quote for the same checkout amount. */
    @SerializedName("arkoorAddress")
    val arkoorAddress: String? = null,

    @SerializedName("arkoorQuoteId")
    val arkoorQuoteId: String? = null,

    @SerializedName("arkoorMintUrl")
    val arkoorMintUrl: String? = null,

    /** Formatted amount string for display when resuming */
    @SerializedName("formattedAmount")
    val formattedAmount: String? = null,

    /** Nostr profile for resuming Cashu over Nostr payments */
    @SerializedName("nostrNprofile")
    val nostrNprofile: String? = null,

    /** Ephemeral nostr secret key (hex) for resuming NIP-17 listening */
    @SerializedName("nostrSecretHex")
    val nostrSecretHex: String? = null,

    /** Serialized checkout basket JSON (if payment originated from item checkout) - DEPRECATED, use basketId */
    @SerializedName("checkoutBasketJson")
    val checkoutBasketJson: String? = null,
    
    /** ID of the saved basket associated with this payment */
    @SerializedName("basketId")
    val basketId: String? = null,

    /** Tip amount in satoshis (separate from main amount for accounting) */
    @SerializedName("tipAmountSats")
    val tipAmountSats: Long = 0,

    /** Tip percentage selected (0 if custom amount, or preset like 5, 10, 15, 20) */
    @SerializedName("tipPercentage")
    val tipPercentage: Int = 0,

    /**
     * Optional metadata for swap-to-Lightning-mint flows.
     * Stores the unknown mint URL and the associated melt/mint quote IDs
     * so that the swap can be inspected or resumed from history.
     */
    @SerializedName("swapToLightningMintJson")
    val swapToLightningMintJson: String? = null,

    /** BTCPay Server invoice ID - for resuming BTCPay pending payments */
    @SerializedName("btcPayInvoiceId")
    val btcPayInvoiceId: String? = null,

    /** Stripe attempt to retrieve before retrying, including after process recreation. */
    @SerializedName("cardPaymentIntentId")
    val cardPaymentIntentId: String? = null,

    @SerializedName("cardPaymentClientSecret")
    val cardPaymentClientSecret: String? = null,

    /** Uncertain card outcome that must be checked before another payment method is offered. */
    @SerializedName("cardPaymentReviewRequired")
    val cardPaymentReviewRequired: Boolean = false,

    /** Exact amount and currency confirmed by Stripe, for receipts and reconciliation. */
    @SerializedName("cardAmountMinorUnits")
    val cardAmountMinorUnits: Long? = null,

    @SerializedName("cardCurrency")
    val cardCurrency: String? = null,

    /** User-assigned label for this transaction */
    @SerializedName("label")
    override val label: String? = null,

    /** Currency of [bitcoinPrice]; null on entries saved before it was recorded */
    @SerializedName("bitcoinPriceCurrency")
    val bitcoinPriceCurrency: String? = null,

    /**
     * When the payment arrived, while [date] is when the charge was opened. Null until it is paid,
     * and on entries saved before it was recorded.
     */
    @SerializedName("paidAt")
    val paidAt: Date? = null,

    /**
     * Ecash Numo has started to redeem for this sale, until it is known whether it arrived. A
     * [RedemptionFrame] serialized as JSON.
     */
    @SerializedName("redemptionJson")
    val redemptionJson: String? = null,
) : HistoryEntry {

    /** Migrate requests saved by the first Arkoor-only build. */
    fun withSeparateArkoorQuote(): PaymentHistoryEntry {
        val legacyAddress = lightningInvoice ?: return this
        if (paymentType != TYPE_ARKOOR || arkoorQuoteId != null ||
            !(legacyAddress.startsWith("ark1") || legacyAddress.startsWith("tark1"))) {
            return this
        }
        return copy(
            arkoorAddress = legacyAddress,
            arkoorQuoteId = lightningQuoteId,
            arkoorMintUrl = lightningMintUrl,
            lightningInvoice = null,
            lightningQuoteId = null,
            lightningMintUrl = null,
            paymentType = if (isPending()) null else paymentType,
        )
    }

    /**
     * Put back the BTCPay invoice ID that labelling a sale used to erase. A BTCPay sale also keeps
     * that ID as its quote, and unlike any other sale it has no mint beside the quote.
     */
    fun withRestoredBtcPayInvoiceId(): PaymentHistoryEntry {
        val isBtcPaySale = isCompleted() && paymentType != TYPE_CARD && lightningQuoteId != null &&
            mintUrl == null && lightningMintUrl == null &&
            arkoorQuoteId == null && nostrNprofile == null
        return if (btcPayInvoiceId == null && isBtcPaySale) {
            copy(btcPayInvoiceId = lightningQuoteId)
        } else {
            this
        }
    }

    /** Check if this payment includes a tip */
    fun hasTip(): Boolean = tipAmountSats > 0

    /** Get the base amount (excluding tip) in satoshis */
    override fun getBaseAmountSats(): Long = amount - tipAmountSats

    /** Get tip formatted for display (e.g., "₿500" or "5%") */
    fun getTipDisplayString(): String {
        return if (tipAmountSats > 0) {
            com.electricdreams.numo.core.model.Amount(tipAmountSats, com.electricdreams.numo.core.model.Amount.Currency.BTC).toString()
        } else {
            ""
        }
    }

    /**
     * Get the checkout basket if this payment originated from item checkout.
     * Returns null for manual amount entry payments.
     */
    fun getCheckoutBasket(): com.electricdreams.numo.core.model.CheckoutBasket? {
        return com.electricdreams.numo.core.model.CheckoutBasket.fromJson(checkoutBasketJson)
    }

    /**
     * Check if this payment has associated checkout basket data.
     */
    fun hasCheckoutBasket(): Boolean = !checkoutBasketJson.isNullOrEmpty()
    
    /**
     * Check if this payment has an associated saved basket.
     */
    fun hasSavedBasket(): Boolean = !basketId.isNullOrEmpty()

    /** Public, non-null view of the token unit. */
    fun getUnit(): String = rawUnit ?: "sat"

    /** Public, non-null view of the entry unit. */
    override fun getEntryUnit(): String = rawEntryUnit ?: "sat"

    /** Public, non-null view of the status. */
    override val status: String get() = rawStatus ?: "completed"

    /** Check if this payment is pending */
    override fun isPending(): Boolean = status == STATUS_PENDING

    /** Check if this payment is completed */
    override fun isCompleted(): Boolean = status == STATUS_COMPLETED

    /** Check if this payment expired (BTCPay invoice expired before payment) */
    override fun isExpired(): Boolean = status == STATUS_EXPIRED
    override fun isFailed(): Boolean = status == STATUS_FAILED

    /** Check if this payment was via Lightning */
    fun isLightning(): Boolean = paymentType == TYPE_LIGHTNING

    /** Check if this payment was via Cashu */
    fun isCashu(): Boolean = paymentType == TYPE_CASHU

    /** The request for the method that actually paid, for details and CSV export. */
    fun getPaymentReference(): String? = when (paymentType) {
        TYPE_ARKOOR -> arkoorAddress ?: lightningInvoice
        TYPE_CASHU, TYPE_CARD -> paymentRequest ?: lightningInvoice
        else -> lightningInvoice
    }

    /** Get abbreviated lightning invoice for display (first 10 + ... + last 10 chars) */
    fun getAbbreviatedInvoice(): String? {
        val invoice = lightningInvoice ?: return null
        return if (invoice.length > 24) {
            "${invoice.take(12)}...${invoice.takeLast(12)}"
        } else {
            invoice
        }
    }

    /**
     * Helper to retrieve the Lightning quote ID from the swapToLightningMintJson frame.
     */
    fun getSwapLightningQuoteId(): String? = swap()?.lightningQuoteId

    /** The customer may have paid already, so the sale can't ask for another payment yet. */
    fun isWaitingForEcash(): Boolean = unfinishedSwap() != null || unfinishedRedemption() != null

    /** The swap of ecash from an unknown mint that this sale is still waiting for. */
    fun unfinishedSwap(): SwapToLightningMintFrame? = if (isPending()) swap() else null

    /** The redemption of ecash from one of our own mints that this sale is still waiting for. */
    fun unfinishedRedemption(): RedemptionFrame? =
        if (isPending()) frame(redemptionJson, RedemptionFrame::class.java) else null

    private fun swap(): SwapToLightningMintFrame? =
        frame(swapToLightningMintJson, SwapToLightningMintFrame::class.java)

    private fun <T> frame(json: String?, type: Class<T>): T? = json?.let {
        try {
            com.google.gson.Gson().fromJson(it, type)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Legacy-like secondary constructor for backward compatibility.
     */
    constructor(token: String, amount: Long, date: Date) : this(
        id = UUID.randomUUID().toString(),
        token = token,
        amount = amount,
        date = date,
        rawUnit = "sat",
        rawEntryUnit = "sat",
        enteredAmount = amount,
        bitcoinPrice = null,
        mintUrl = extractMintFromToken(token),
        paymentRequest = null,
        rawStatus = STATUS_COMPLETED,
        paymentType = TYPE_CASHU,
    )

    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_CANCELLED = "cancelled"
        const val STATUS_EXPIRED = "expired"
        const val STATUS_FAILED = "failed"

        const val TYPE_CASHU = "cashu"
        const val TYPE_ARKOOR = "arkoor"
        const val TYPE_LIGHTNING = "lightning"

        /** Card payment collected with Stripe Tap to Pay; paymentRequest holds the PaymentIntent ID. */
        const val TYPE_CARD = "card"

        /**
         * Simple DTO for recording swap-to-Lightning-mint metadata on a
         * PaymentHistoryEntry. Serialized as JSON into swapToLightningMintJson.
         */
        data class SwapToLightningMintFrame(
            val unknownMintUrl: String,
            val meltQuoteId: String,
            val lightningMintUrl: String,
            val lightningQuoteId: String,
        )

        /**
         * Ecash from one of our own mints, with what the sale records once it has arrived. [id]
         * marks the wallet's own record of the redemption, which tells how it ended.
         */
        data class RedemptionFrame(
            val id: String,
            val mintUrl: String,
            val token: String,
            val paymentRequest: String? = null,
        )

        /**
         * Extract mint URL from a Cashu token or NUT-18 PaymentRequestPayload JSON.
         */
        @JvmStatic
        private fun extractMintFromToken(tokenString: String?): String? =
            CashuPaymentHelper.extractMintUrl(tokenString)

        /**
         * Create a pending payment entry when payment request is initiated.
         */
        @JvmStatic
        fun createPending(
            amount: Long,
            entryUnit: String,
            enteredAmount: Long,
            bitcoinPrice: Double?,
            paymentRequest: String?,
            formattedAmount: String?,
            checkoutBasketJson: String? = null,
            basketId: String? = null,
            tipAmountSats: Long = 0,
            tipPercentage: Int = 0,
            ecashUnit: String = "sat",
            bitcoinPriceCurrency: String? = null,
        ): PaymentHistoryEntry {
            return PaymentHistoryEntry(
                id = UUID.randomUUID().toString(),
                token = "",
                amount = amount,
                date = Date(),
                rawUnit = ecashUnit,
                rawEntryUnit = entryUnit,
                enteredAmount = enteredAmount,
                bitcoinPrice = bitcoinPrice,
                mintUrl = null,
                paymentRequest = paymentRequest,
                rawStatus = STATUS_PENDING,
                paymentType = null,
                formattedAmount = formattedAmount,
                checkoutBasketJson = checkoutBasketJson,
                basketId = basketId,
                tipAmountSats = tipAmountSats,
                tipPercentage = tipPercentage,
                swapToLightningMintJson = null,
                bitcoinPriceCurrency = bitcoinPriceCurrency,
            )
        }
    }
}
