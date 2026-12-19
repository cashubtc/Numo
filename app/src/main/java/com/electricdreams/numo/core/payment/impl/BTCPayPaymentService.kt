package com.electricdreams.numo.core.payment.impl

import android.util.Log
import com.electricdreams.numo.core.payment.BTCPayConfig
import com.electricdreams.numo.core.payment.PaymentData
import com.electricdreams.numo.core.payment.IPaymentService
import com.electricdreams.numo.core.payment.PaymentState
import com.electricdreams.numo.core.payment.RedeemResult
import com.electricdreams.numo.core.wallet.Satoshis
import com.electricdreams.numo.core.wallet.WalletError
import com.electricdreams.numo.core.wallet.WalletResult
import com.electricdreams.numo.ndef.CashuPaymentHelper

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.google.gson.JsonArray
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * [IPaymentService] backed by a BTCPay Server (Greenfield API) + BTCNutServer.
 *
 * Flow:
 * 1. `createPayment()` creates an invoice via BTCPay, then fetches payment methods
 *    to obtain the BOLT11 invoice and Cashu payment request (`creq…`).
 * 2. `checkPaymentStatus()` polls the invoice status.
 * 3. `redeemToken()` posts the Cashu token to BTCNutServer to settle the invoice.
 */
class BTCPayPaymentService(
    private val config: BTCPayConfig
) : IPaymentService {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    // -------------------------------------------------------------------
    // PaymentService
    // -------------------------------------------------------------------

    override suspend fun createPayment(
        amountSats: Long,
        description: String?,
        posCartJson: String?,
    ): WalletResult<PaymentData> = withContext(Dispatchers.IO) {
        WalletResult.runCatching {
            // 1. Create invoice — use POS endpoint when a POS app is configured and
            //    the caller supplied cart data, so BTCPay can track inventory.
            val invoiceId = if (config.posAppId != null && posCartJson != null) {
                createPosInvoice(config.posAppId, amountSats, posCartJson)
            } else {
                createInvoice(amountSats, description, posCartJson)
            }

            // 2. Fetch payment methods to get bolt11 + cashu PR.
            //    BTCPay may return null destinations on the first call while
            //    it generates the lightning invoice, so retry a few times.
            var bolt11: String? = null
            var cashuPR: String? = null

            // Cashu is almost always faster than Lightning — break as soon as cashuPR
            // is available. bolt11 is fetched in the background by the caller if needed.
            for (attempt in 1..3) {
                val (b, c) = fetchPaymentMethods(invoiceId)
                if (b != null) bolt11 = b
                if (c != null) cashuPR = c
                if (cashuPR != null) break
                Log.d(TAG, "Payment methods attempt $attempt: bolt11=${bolt11 != null}, cashuPR=${cashuPR != null}")
                delay(1000)
            }

            PaymentData(
                paymentId = invoiceId,
                bolt11 = bolt11,
                cashuPR = cashuPR,
                mintUrl = null,
                expiresAt = null
            )
        }
    }

    override suspend fun checkPaymentStatus(paymentId: String): WalletResult<PaymentState> =
        withContext(Dispatchers.IO) {
            WalletResult.runCatching {
                val url = "${baseUrl()}/api/v1/stores/${config.storeId}/invoices/$paymentId"
                val request = authorizedGet(url)
                val body = executeForBody(request)
                val json = try {
                    JsonParser.parseString(body).asJsonObject
                } catch (e: Exception) {
                    throw WalletError.NetworkError("BTCPay returned unexpected response format: ${body.take(100)}")
                }
                val status = json.get("status")?.takeIf { !it.isJsonNull }?.asString ?: "Invalid"
                Log.d(TAG, "Invoice $paymentId status: $status")
                mapInvoiceStatus(status)
            }
        }

    override suspend fun redeemToken(
        token: String,
        paymentId: String?
    ): WalletResult<RedeemResult> = withContext(Dispatchers.IO) {
        WalletResult.runCatching {
            val url = "${baseUrl()}/cashu/pay-invoice".toHttpUrl().newBuilder()
                .addQueryParameter("token", token)
                .apply { if (!paymentId.isNullOrBlank()) addQueryParameter("invoiceId", paymentId) }
                .build()
            val request = Request.Builder()
                .url(url)
                .post("".toRequestBody(jsonMediaType))
                .addHeader("Authorization", "token ${config.apiKey}")
                .build()

            val body = executeForBody(request)
            Log.d(TAG, "redeemToken response: ${body.take(200)}")

            // 200 means the token was accepted for processing; the invoice may
            // still be in "Processing" state until BTCPay settles it.
            RedeemResult(amount = Satoshis(0), proofsCount = 0)
        }
    }

    suspend fun redeemTokenToPostEndpoint(
        token: String,
        requestId: String,
        postUrl: String
    ): WalletResult<RedeemResult> = withContext(Dispatchers.IO) {
        WalletResult.runCatching {
            // Simplified payload: send ID and the raw token string
            val payload = JsonObject()
            payload.addProperty("id", requestId)
            payload.addProperty("token", token)
            val payloadJson = payload.toString()
            
            val request = Request.Builder()
                .url(postUrl)
                .post(payloadJson.toRequestBody(jsonMediaType))
                .addHeader("Authorization", "token ${config.apiKey}")
                .build()

            executeForBody(request)

            RedeemResult(amount = Satoshis(0), proofsCount = 0)
        }
    }

    /**
     * Submit a NUT-18 PaymentRequestPayload JSON (modern `{"id"?, "token"}` or legacy
     * `{"id"?, "memo"?, "mint", "unit", "proofs"}`) directly to BTCNutServer's
     * payment request endpoint (`/cashu/pay-invoice-pr` or the POST transport URL
     * from the invoice's Cashu payment request).
     *
     * For the modern token payload format, if the server rejects `/cashu/pay-invoice-pr`
     * (e.g., an older BTCNutServer version) and [invoiceId] is provided, falls back to
     * `/cashu/pay-invoice` using the unwrapped serialized token.
     */
    suspend fun redeemPaymentRequestPayload(
        payloadJson: String,
        postUrl: String? = null,
        requestId: String? = null,
        invoiceId: String? = null,
    ): WalletResult<RedeemResult> = withContext(Dispatchers.IO) {
        val parsed = CashuPaymentHelper.parsePaymentRequestPayload(payloadJson)
        if (parsed is CashuPaymentHelper.ParsedPaymentRequestPayload.Invalid) {
            return@withContext WalletResult.Failure(WalletError.Unknown(parsed.reason))
        }
        if (parsed == null) {
            return@withContext WalletResult.Failure(
                WalletError.Unknown("Invalid PaymentRequestPayload JSON format"),
            )
        }

        val postResult = WalletResult.runCatching {
            val sanitized = CashuPaymentHelper.sanitizePaymentRequestPayloadJson(payloadJson)
            val jsonObject = org.json.JSONObject(sanitized)
            if (!requestId.isNullOrBlank() && jsonObject.optString("id").isBlank()) {
                jsonObject.put("id", requestId)
            }

            val targetUrl = postUrl?.takeIf { it.isNotBlank() }
                ?: "${baseUrl()}/cashu/pay-invoice-pr"

            val request = Request.Builder()
                .url(targetUrl)
                .post(jsonObject.toString().toRequestBody(jsonMediaType))
                .addHeader("Authorization", "token ${config.apiKey}")
                .build()

            val body = executeForBody(request)
            Log.d(TAG, "redeemPaymentRequestPayload response: ${body.take(200)}")

            RedeemResult(amount = Satoshis(0), proofsCount = 0)
        }

        if (postResult is WalletResult.Failure &&
            parsed is CashuPaymentHelper.ParsedPaymentRequestPayload.TokenPayload &&
            !invoiceId.isNullOrBlank()
        ) {
            Log.w(
                TAG,
                "BTCPay /cashu/pay-invoice-pr rejected token PaymentRequestPayload; falling back to /cashu/pay-invoice",
            )
            return@withContext redeemToken(parsed.token, invoiceId)
        }

        postResult
    }

    /**
     * Fetch the Lightning bolt11 invoice for an already-created invoice.
     * Used when [createPayment] returned before bolt11 was ready.
     */
    suspend fun fetchLightningInvoice(invoiceId: String): String? = withContext(Dispatchers.IO) {
        fetchPaymentMethods(invoiceId).first
    }

    /**
     * Fetch payment data for an existing BTCPay invoice without creating a new one.
     * Used when resuming a payment that already has a BTCPay invoice.
     */
    suspend fun fetchExistingPaymentData(invoiceId: String): WalletResult<PaymentData> =
        withContext(Dispatchers.IO) {
            WalletResult.runCatching {
                val (bolt11, cashuPR) = fetchPaymentMethods(invoiceId)
                PaymentData(
                    paymentId = invoiceId,
                    bolt11 = bolt11,
                    cashuPR = cashuPR,
                    mintUrl = null,
                    expiresAt = null
                )
            }
        }

    override fun isReady(): Boolean {
        return config.serverUrl.isNotBlank()
                && config.apiKey.isNotBlank()
                && config.storeId.isNotBlank()
    }

    // -------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------

    private fun baseUrl(): String = config.serverUrl.trimEnd('/')

    private fun authorizedGet(url: String): Request = Request.Builder()
        .url(url)
        .get()
        .addHeader("Authorization", "token ${config.apiKey}")
        .build()

    /**
     * Create a BTCPay invoice through the POS web endpoint so BTCPay can link
     * the invoice to specific items and decrement inventory on payment.
     *
     * Endpoint: POST /apps/{appId}/pos  (web UI, not Greenfield)
     * Request:  form-encoded, cartData = JSON array of {id, count}
     * Response: 302 redirect to /i/{invoiceId} or /invoice?id={invoiceId}
     *
     * Falls back to [createInvoice] if the cart is empty or the endpoint fails.
     */
    private fun createPosInvoice(posAppId: String, amountSats: Long, posCartJson: String): String {
        val cartItems = try {
            JsonParser.parseString(posCartJson).asJsonObject
                .getAsJsonArray("items")
                ?.filter { it.isJsonObject }
                ?.mapNotNull { el ->
                    val obj = el.asJsonObject
                    val id = obj.get("itemId")?.takeIf { !it.isJsonNull }?.asString
                        ?: return@mapNotNull null
                    val count = obj.get("quantity")?.asInt ?: 1
                    JsonObject().apply {
                        addProperty("id", id)
                        addProperty("count", count)
                    }
                } ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "createPosInvoice: cart parse failed, falling back: ${e.message}")
            return createInvoice(amountSats, null)
        }

        if (cartItems.isEmpty()) {
            Log.w(TAG, "createPosInvoice: empty cart, falling back to simple invoice")
            return createInvoice(amountSats, null)
        }

        val cartJson = JsonArray().apply { cartItems.forEach { add(it) } }.toString()
        val formBody = FormBody.Builder()
            .add("cartData", cartJson)
            .build()

        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        val request = Request.Builder()
            .url("${baseUrl()}/apps/$posAppId/pos")
            .post(formBody)
            .addHeader("Authorization", "token ${config.apiKey}")
            .build()

        val (code, location, body) = noRedirectClient.newCall(request).execute().use { r ->
            Triple(r.code, r.header("Location"), r.body?.string() ?: "")
        }
        Log.d(TAG, "createPosInvoice: HTTP $code, Location=$location")

        // 302 redirect → extract invoice ID from Location header
        if (code in 300..399 && !location.isNullOrBlank()) {
            val invoiceId = extractInvoiceIdFromUrl(location)
            if (!invoiceId.isNullOrBlank()) {
                Log.d(TAG, "createPosInvoice: invoice $invoiceId (from redirect $location)")
                return invoiceId
            }
            Log.w(TAG, "createPosInvoice: could not parse invoice ID from Location=$location")
        }

        // Some BTCPay versions return 200 + JSON instead of redirect
        if (code in 200..299) {
            val invoiceId = runCatching {
                JsonParser.parseString(body).asJsonObject.get("id")?.asString
            }.getOrNull()
            if (!invoiceId.isNullOrBlank()) {
                Log.d(TAG, "createPosInvoice: invoice $invoiceId (from JSON body)")
                return invoiceId
            }
        }

        Log.w(TAG, "createPosInvoice: unexpected response HTTP $code, falling back. Body: ${body.take(120)}")
        return createInvoice(amountSats, null)
    }

    /** Extract invoice ID from BTCPay redirect URLs.
     *  Handles: /i/XXXX, /invoice/XXXX, /invoice?id=XXXX, ?id=XXXX */
    private fun extractInvoiceIdFromUrl(url: String): String? {
        Regex("[?&]id=([A-Za-z0-9]+)").find(url)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }?.let { return it }
        Regex("/(?:i|invoice)/([A-Za-z0-9]+)").find(url)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    /**
     * Create a BTCPay invoice via the standard Greenfield endpoint.
     * If [posCartJson] is provided (CheckoutBasket JSON), the cart is attached
     * as metadata.posData so BTCPay displays line items on the receipt.
     */
    private fun createInvoice(amountSats: Long, description: String?, posCartJson: String? = null): String {
        val payload = JsonObject().apply {
            addProperty("amount", amountSats.toString())
            addProperty("currency", "SATS")
            val metadata = JsonObject()
            if (!description.isNullOrBlank()) metadata.addProperty("itemDesc", description)
            if (posCartJson != null) metadata.addProperty("posData", posCartJson)
            if (metadata.size() > 0) add("metadata", metadata)
        }

        val request = Request.Builder()
            .url("${baseUrl()}/api/v1/stores/${config.storeId}/invoices")
            .post(gson.toJson(payload).toRequestBody(jsonMediaType))
            .addHeader("Authorization", "token ${config.apiKey}")
            .build()

        val body = executeForBody(request)
        val json = try {
            JsonParser.parseString(body).asJsonObject
        } catch (e: Exception) {
            throw WalletError.NetworkError("BTCPay returned unexpected response format: ${body.take(100)}")
        }
        return json.get("id")?.asString
            ?: throw WalletError.Unknown("BTCPay invoice response missing 'id'")
    }

    /**
     * Fetch payment methods for an invoice.
     * Returns (bolt11, cashuPR) – either may be null if the method is not available.
     */
    private fun fetchPaymentMethods(invoiceId: String): Pair<String?, String?> {
        val url = "${baseUrl()}/api/v1/stores/${config.storeId}/invoices/$invoiceId/payment-methods"
        val request = authorizedGet(url)
        val body = executeForBody(request)
        Log.d(TAG, "Payment methods response: $body")
        val array = try {
            JsonParser.parseString(body).asJsonArray
        } catch (e: Exception) {
            throw WalletError.NetworkError("BTCPay returned unexpected response format: ${body.take(100)}")
        }

        var bolt11: String? = null
        var cashuPR: String? = null

        for (element in array) {
            val obj = element.asJsonObject
            val paymentMethod = obj.get("paymentMethodId")?.takeIf { !it.isJsonNull }?.asString
                ?: obj.get("paymentMethod")?.takeIf { !it.isJsonNull }?.asString
                ?: ""
            val destination = obj.get("destination")?.takeIf { !it.isJsonNull }?.asString

            Log.d(TAG, "Payment method: '$paymentMethod', destination: ${if (destination != null) "'${destination.take(30)}...'" else "null"}")

            when {
                paymentMethod.equals("BTC-LN", ignoreCase = true)
                        || paymentMethod.contains("LightningNetwork", ignoreCase = true) -> {
                    if (destination != null) bolt11 = destination
                }
                paymentMethod.contains("Cashu", ignoreCase = true) -> {
                    if (destination != null) cashuPR = destination
                }
            }
        }

        Log.d(TAG, "Resolved bolt11=${bolt11 != null}, cashuPR=${cashuPR != null}")
        return Pair(bolt11, cashuPR)
    }

    private fun executeForBody(request: Request): String {
        val response = client.newCall(request).execute()
        val body = response.body?.string()
        if (!response.isSuccessful) {
            Log.e(TAG, "BTCPay request failed: ${response.code} ${response.message} body=$body")
            throw WalletError.NetworkError(
                "BTCPay request failed (${response.code}): ${body?.take(200) ?: response.message}"
            )
        }
        return body ?: throw WalletError.NetworkError("Empty response body from BTCPay")
    }

    private fun mapInvoiceStatus(status: String): PaymentState = when (status) {
        "New" -> PaymentState.PENDING
        "Processing" -> PaymentState.PENDING
        "Settled" -> PaymentState.PAID
        "Expired" -> PaymentState.EXPIRED
        "Invalid" -> PaymentState.FAILED
        else -> {
            Log.w(TAG, "Unknown BTCPay invoice status: $status")
            PaymentState.FAILED
        }
    }

    companion object {
        private const val TAG = "BtcPayPaymentService"
    }
}
