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
import java.io.IOException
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
    private val config: BTCPayConfig,
    private val client: OkHttpClient = defaultClient(),
) : IPaymentService {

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
     * Validation & retry rules:
     * - Rejects malformed/invalid payloads and conflicting supplied `id` values before any HTTP call.
     * - Retries via the legacy `/cashu/pay-invoice` endpoint ONLY when the server explicitly rejects
     *   the new `{"id"?, "token"}` format (e.g., 400/422 missing legacy `proofs`/`mint`/`unit` or
     *   unsupported payload format, or 404/405/415 endpoint/media rejection).
     * - On timeouts or 5xx responses, NEVER submits a second time; checks invoice status first and
     *   leaves uncertain payments pending (`PaymentState.PENDING`) unless the invoice is already
     *   settled (`PaymentState.PAID`) or terminally expired/invalid.
     */
    suspend fun redeemPaymentRequestPayload(
        payloadJson: String,
        postUrl: String? = null,
        requestId: String? = null,
        invoiceId: String? = null,
    ): WalletResult<RedeemResult> = withContext(Dispatchers.IO) {
        val parsed = CashuPaymentHelper.parsePaymentRequestPayload(payloadJson)
        if (parsed is CashuPaymentHelper.ParsedPaymentRequestPayload.Invalid) {
            return@withContext WalletResult.Failure(WalletError.InvalidToken(parsed.reason))
        }
        if (parsed == null) {
            return@withContext WalletResult.Failure(
                WalletError.InvalidToken("Invalid PaymentRequestPayload JSON format"),
            )
        }

        val suppliedId = when (parsed) {
            is CashuPaymentHelper.ParsedPaymentRequestPayload.TokenPayload -> parsed.id
            is CashuPaymentHelper.ParsedPaymentRequestPayload.LegacyProofsPayload -> parsed.id
            is CashuPaymentHelper.ParsedPaymentRequestPayload.Invalid -> null
        }
        CashuPaymentHelper.validatePaymentRequestId(suppliedId, requestId)?.let { idError ->
            return@withContext WalletResult.Failure(WalletError.InvalidToken(idError))
        }

        val request = try {
            val sanitized = CashuPaymentHelper.sanitizePaymentRequestPayloadJson(payloadJson)
            val jsonObject = org.json.JSONObject(sanitized)
            if (!requestId.isNullOrBlank() && jsonObject.optString("id").isBlank()) {
                jsonObject.put("id", requestId)
            }

            val targetUrl = postUrl?.takeIf { it.isNotBlank() }
                ?: "${baseUrl()}/cashu/pay-invoice-pr"

            Request.Builder()
                .url(targetUrl)
                .post(jsonObject.toString().toRequestBody(jsonMediaType))
                .addHeader("Authorization", "token ${config.apiKey}")
                .build()
        } catch (e: Exception) {
            return@withContext WalletResult.Failure(
                WalletError.Unknown(e.message ?: "Failed to prepare PaymentRequestPayload", e),
            )
        }

        when (val outcome = executeSubmission(request, "redeemPaymentRequestPayload")) {
            is SubmissionOutcome.Accepted -> WalletResult.Success(
                RedeemResult(amount = Satoshis(0), proofsCount = 0, paymentState = PaymentState.PENDING),
            )
            is SubmissionOutcome.Uncertain -> {
                Log.w(
                    TAG,
                    "BTCPay /cashu/pay-invoice-pr had uncertain outcome (${outcome.reason}); " +
                        "checking invoice status without retrying submission",
                )
                resolveUncertainSubmission(invoiceId, outcome.reason)
            }
            is SubmissionOutcome.HttpRejected -> {
                if (parsed is CashuPaymentHelper.ParsedPaymentRequestPayload.TokenPayload &&
                    !invoiceId.isNullOrBlank() &&
                    isExplicitNewFormatRejection(outcome.statusCode, outcome.responseBody)
                ) {
                    Log.w(
                        TAG,
                        "BTCPay /cashu/pay-invoice-pr explicitly rejected token PaymentRequestPayload " +
                            "(HTTP ${outcome.statusCode}); falling back to /cashu/pay-invoice",
                    )
                    return@withContext submitLegacyToken(parsed.token, invoiceId)
                }

                WalletResult.Failure(
                    WalletError.NetworkError(
                        "BTCPay request failed (${outcome.statusCode}): " +
                            (outcome.responseBody?.take(200)?.ifBlank { null } ?: outcome.message),
                    ),
                )
            }
        }
    }

    private sealed class SubmissionOutcome {
        data class Accepted(val body: String) : SubmissionOutcome()
        data class Uncertain(val reason: String, val cause: Throwable? = null) : SubmissionOutcome()
        data class HttpRejected(
            val statusCode: Int,
            val message: String,
            val responseBody: String?,
        ) : SubmissionOutcome()
    }

    private fun executeSubmission(request: Request, operationName: String): SubmissionOutcome {
        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string()
                when {
                    response.isSuccessful -> {
                        Log.d(TAG, "$operationName response: ${body?.take(200)}")
                        SubmissionOutcome.Accepted(body.orEmpty())
                    }
                    response.code == 408 || response.code in 500..599 -> {
                        Log.e(
                            TAG,
                            "BTCPay $operationName uncertain HTTP ${response.code} ${response.message} body=$body",
                        )
                        SubmissionOutcome.Uncertain(
                            "BTCPay request failed (${response.code}): " +
                                (body?.take(200)?.ifBlank { null } ?: response.message),
                        )
                    }
                    else -> {
                        Log.e(
                            TAG,
                            "BTCPay $operationName rejected HTTP ${response.code} ${response.message} body=$body",
                        )
                        SubmissionOutcome.HttpRejected(response.code, response.message, body)
                    }
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "BTCPay $operationName network/timeout error: ${e.message}", e)
            SubmissionOutcome.Uncertain(e.message ?: "Network timeout", e)
        }
    }

    private suspend fun submitLegacyToken(
        token: String,
        invoiceId: String,
    ): WalletResult<RedeemResult> {
        val url = "${baseUrl()}/cashu/pay-invoice".toHttpUrl().newBuilder()
            .addQueryParameter("token", token)
            .apply { if (invoiceId.isNotBlank()) addQueryParameter("invoiceId", invoiceId) }
            .build()
        val request = Request.Builder()
            .url(url)
            .post("".toRequestBody(jsonMediaType))
            .addHeader("Authorization", "token ${config.apiKey}")
            .build()

        return when (val outcome = executeSubmission(request, "redeemToken fallback")) {
            is SubmissionOutcome.Accepted -> WalletResult.Success(
                RedeemResult(amount = Satoshis(0), proofsCount = 0, paymentState = PaymentState.PENDING),
            )
            is SubmissionOutcome.Uncertain -> resolveUncertainSubmission(invoiceId, outcome.reason)
            is SubmissionOutcome.HttpRejected -> WalletResult.Failure(
                WalletError.NetworkError(
                    "BTCPay request failed (${outcome.statusCode}): " +
                        (outcome.responseBody?.take(200)?.ifBlank { null } ?: outcome.message),
                ),
            )
        }
    }

    private suspend fun resolveUncertainSubmission(
        invoiceId: String?,
        reason: String,
    ): WalletResult<RedeemResult> {
        if (invoiceId.isNullOrBlank()) {
            Log.w(TAG, "No invoiceId available to check status after uncertain submission ($reason); leaving pending")
            return WalletResult.Success(
                RedeemResult(amount = Satoshis(0), proofsCount = 0, paymentState = PaymentState.PENDING),
            )
        }

        return when (val status = checkPaymentStatus(invoiceId)) {
            is WalletResult.Success -> when (status.value) {
                PaymentState.PAID -> {
                    Log.i(TAG, "BTCPay invoice $invoiceId confirmed PAID after uncertain submission")
                    WalletResult.Success(
                        RedeemResult(amount = Satoshis(0), proofsCount = 0, paymentState = PaymentState.PAID),
                    )
                }
                PaymentState.PENDING -> {
                    Log.w(TAG, "BTCPay invoice $invoiceId still PENDING after uncertain submission ($reason); leaving pending")
                    WalletResult.Success(
                        RedeemResult(amount = Satoshis(0), proofsCount = 0, paymentState = PaymentState.PENDING),
                    )
                }
                PaymentState.EXPIRED -> WalletResult.Failure(
                    WalletError.NetworkError("BTCPay invoice expired ($reason)"),
                )
                PaymentState.FAILED -> WalletResult.Failure(
                    WalletError.NetworkError("BTCPay invoice invalid ($reason)"),
                )
            }
            is WalletResult.Failure -> {
                Log.w(
                    TAG,
                    "BTCPay status check failed for invoice $invoiceId (${status.error.message}); " +
                        "leaving uncertain payment pending",
                )
                WalletResult.Success(
                    RedeemResult(amount = Satoshis(0), proofsCount = 0, paymentState = PaymentState.PENDING),
                )
            }
        }
    }

    private fun isExplicitNewFormatRejection(statusCode: Int, responseBody: String?): Boolean {
        if (statusCode == 405 || statusCode == 415) {
            return true
        }
        val normalized = responseBody?.lowercase().orEmpty()
        if (statusCode == 404) {
            return !normalized.contains("invoice")
        }
        if (statusCode != 400 && statusCode != 422) {
            return false
        }
        if (normalized.isBlank()) {
            return false
        }

        val mentionsMissingLegacySchema =
            normalized.contains("no proofs") ||
                ((normalized.contains("proofs") || normalized.contains("mint") || normalized.contains("unit")) &&
                    (normalized.contains("missing") ||
                        normalized.contains("required") ||
                        normalized.contains("cannot be null") ||
                        normalized.contains("must not be null") ||
                        normalized.contains("is null") ||
                        normalized.contains("must be provided") ||
                        normalized.contains("deserializ"))) ||
                (normalized.contains("proofs") && normalized.contains("empty"))

        val mentionsUnsupportedFormat =
            normalized.contains("unsupported payload") ||
                normalized.contains("unsupported format") ||
                normalized.contains("unsupported payment request payload") ||
                normalized.contains("payload format") ||
                normalized.contains("unknown field") ||
                normalized.contains("unknown property") ||
                normalized.contains("unexpected field") ||
                normalized.contains("unexpected property") ||
                normalized.contains("unrecognized field") ||
                normalized.contains("unrecognized property") ||
                normalized.contains("token field is not supported") ||
                normalized.contains("token field not supported") ||
                normalized.contains("token payload not supported") ||
                normalized.contains("token payload is not supported") ||
                normalized.contains("legacy payload") ||
                (normalized.contains("deserializ") && normalized.contains("payload"))

        return mentionsMissingLegacySchema || mentionsUnsupportedFormat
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

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
