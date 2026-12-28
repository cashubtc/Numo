package com.electricdreams.numo.ndef

import android.content.Context
import android.util.Base64
import android.util.Log
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.dev.WalletLogger
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.payment.EcashRedeemer
import com.electricdreams.numo.payment.SwapToLightningMintManager
import com.google.gson.*
import org.json.JSONObject

import kotlinx.coroutines.Dispatchers
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.MintUrl
import org.cashudevkit.ReceiveOptions
import org.cashudevkit.SplitTarget
import org.cashudevkit.Token as CdkToken
import java.math.BigInteger

import com.electricdreams.numo.core.update.withPaymentOperation

/**
 * Helper class for Cashu payment-related operations.
 *
 * Payment request creation is handled via cashu-jdk. Token-level validation
 * and redemption are implemented using the CDK (Cashu Development Kit)
 * MultiMintWallet and Token types.
 */
object CashuPaymentHelper {

    private const val TAG = "CashuPaymentHelper"

    /**
     * Structured result of validating a Cashu token against an expected
     * amount and the merchant's allowed mint list.
     */
    data class GeneratedPaymentRequest(
        val original: String,
        val bech32: String,
        val id: String? = null,
    )

    private val LEGACY_PAYLOAD_FIELDS = listOf("mint", "unit", "proofs", "memo")

    /**
     * Parsed representation of a NUT-18 PaymentRequestPayload JSON object.
     *
     * Supports both the NUT-18 serialized-token payload format (`{"id"?, "token"}`)
     * and the legacy pre-v3 proofs payload format (`{"id"?, "memo"?, "mint", "unit", "proofs"}`),
     * while explicitly flagging spec-violating payloads (e.g. mixing `token` with legacy fields)
     * so receivers reject them instead of falling back to naked-token extraction.
     */
    sealed class ParsedPaymentRequestPayload {
        /**
         * Modern NUT-18 payload carrying a NUT-00 V4+ serialized token (`cashuB...` or newer).
         */
        data class TokenPayload(
            val id: String?,
            val token: String,
            val rawJson: String,
        ) : ParsedPaymentRequestPayload()

        /**
         * Legacy NUT-18 payload carrying raw JSON proofs (`mint`, `unit`, `proofs`).
         */
        data class LegacyProofsPayload(
            val id: String?,
            val memo: String?,
            val mint: String,
            val unit: String,
            val rawJson: String,
        ) : ParsedPaymentRequestPayload()

        /**
         * A PaymentRequestPayload that violates NUT-18 rules and MUST be rejected by receivers.
         */
        data class Invalid(val reason: String) : ParsedPaymentRequestPayload()
    }

    sealed class TokenValidationResult {
        /** The provided string was not a valid Cashu token. */
        object InvalidFormat : TokenValidationResult()

        /**
         * The token is structurally valid, from a mint that is in the
         * allowed-mints list, and has sufficient amount.
         */
        data class ValidKnownMint(val token: CdkToken) : TokenValidationResult()

        /**
         * The token is structurally valid and has sufficient amount, but the
         * mint URL is not in the allowed-mints list. This is the entry point
         * for SwapToLightningMint flows.
         */
        data class ValidUnknownMint(
            val token: CdkToken,
            val mintUrl: String
        ) : TokenValidationResult()

        /** The token is valid but does not contain enough value for this payment. */
        data class InsufficientAmount(val required: Long, val actual: Long) : TokenValidationResult()
    }

    // === Payment request creation (cashu-jdk) ===============================

    @JvmStatic
    @JvmOverloads
    fun createPaymentRequest(
        amount: Long,
        description: String?,
        allowedMints: List<String>?,
        paymentUnit: String? = null,
        requestId: String? = null,
    ): GeneratedPaymentRequest? {
        return try {
            val unitStr = paymentUnit ?: MintManager.getInstance(CashuWalletManager.appContext).getPreferredUnit()
            val descUnit = if (unitStr == "sat") "sats" else unitStr
            val resolvedId = requestId?.takeIf { it.isNotBlank() }
                ?: java.util.UUID.randomUUID().toString().substring(0, 8)
            val map = com.upokecenter.cbor.CBORObject.NewMap()
            map.Add("i", resolvedId)
            map.Add("a", amount)
            map.Add("u", unitStr)
            map.Add("d", description ?: "Payment for $amount $descUnit")
            map.Add("s", true)
            if (!allowedMints.isNullOrEmpty()) {
                val mintsArray = com.upokecenter.cbor.CBORObject.NewArray()
                allowedMints.forEach { mintsArray.Add(it) }
                map.Add("m", mintsArray)
            }
            
            val cborBytes = map.EncodeToBytes()
            val encoded = "creqA" + android.util.Base64.encodeToString(cborBytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
            
            try {
                val cdkRequest = org.cashudevkit.PaymentRequest.fromString(encoded)
                val bech32 = cdkRequest.toBech32String()
                Log.d(TAG, "Converted to bech32: $bech32")
                GeneratedPaymentRequest(encoded, bech32, resolvedId)
            } catch (e: Throwable) {
                Log.w(TAG, "Fallback: could not convert to bech32 via CDK: ${e.message}")
                GeneratedPaymentRequest(encoded, encoded, resolvedId)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Failed to create PaymentRequest", e)
            null
        }
    }

    fun createPaymentRequest(amount: Long, description: String?): GeneratedPaymentRequest? =
        createPaymentRequest(amount, description, null)

    @JvmStatic
    @JvmOverloads
    fun createPaymentRequestWithNostr(
        amount: Long,
        description: String?,
        allowedMints: List<String>?,
        nprofile: String,
        paymentUnit: String? = null,
        requestId: String? = null,
    ): GeneratedPaymentRequest? {
        return try {
            val unitStr = paymentUnit ?: MintManager.getInstance(CashuWalletManager.appContext).getPreferredUnit()
            val descUnit = if (unitStr == "sat") "sats" else unitStr
            val resolvedId = requestId?.takeIf { it.isNotBlank() }
                ?: java.util.UUID.randomUUID().toString().substring(0, 8)
            val map = com.upokecenter.cbor.CBORObject.NewMap()
            map.Add("i", resolvedId)
            map.Add("a", amount)
            map.Add("u", unitStr)
            map.Add("d", description ?: "Payment for $amount $descUnit")
            map.Add("s", true)
            if (!allowedMints.isNullOrEmpty()) {
                val mintsArray = com.upokecenter.cbor.CBORObject.NewArray()
                allowedMints.forEach { mintsArray.Add(it) }
                map.Add("m", mintsArray)
            }
            
            val nostrTransport = com.upokecenter.cbor.CBORObject.NewMap()
            nostrTransport.Add("t", "nostr")
            nostrTransport.Add("a", nprofile)
            val gArrayOuter = com.upokecenter.cbor.CBORObject.NewArray()
            val gArrayInner = com.upokecenter.cbor.CBORObject.NewArray()
            gArrayInner.Add("n")
            gArrayInner.Add("17")
            gArrayOuter.Add(gArrayInner)
            nostrTransport.Add("g", gArrayOuter)
            
            val transportsArray = com.upokecenter.cbor.CBORObject.NewArray()
            transportsArray.Add(nostrTransport)
            map.Add("t", transportsArray)
            
            val cborBytes = map.EncodeToBytes()
            val encoded = "creqA" + android.util.Base64.encodeToString(cborBytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)

            try {
                val cdkRequest = org.cashudevkit.PaymentRequest.fromString(encoded)
                val bech32 = cdkRequest.toBech32String()
                Log.d(TAG, "Converted Nostr to bech32: $bech32")
                GeneratedPaymentRequest(encoded, bech32, resolvedId)
            } catch (e: Throwable) {
                Log.e(TAG, "Error converting to bech32, returning CREQA format: ${e.message}", e)
                GeneratedPaymentRequest(encoded, encoded, resolvedId)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error creating Nostr payment request: ${e.message}", e)
            null
        }
    }

    /**
     * Parse a NUT-18 Payment Request, remove any transport methods (making it suitable for NFC/HCE),
     * and return the re-encoded string.
     */
    @JvmStatic
    fun stripTransports(paymentRequest: String): String? {
        return try {
            val decoded = org.cashudevkit.PaymentRequest.fromString(paymentRequest)
            // Re-build CBOR without transports
            val map = com.upokecenter.cbor.CBORObject.NewMap()
            decoded.paymentId()?.let { map.Add("i", it) }
            decoded.amount()?.let { map.Add("a", it.value) }
            decoded.unit()?.let { u ->
                val unitStr = when (u) {
                    is CurrencyUnit.Sat -> "sat"
                    is CurrencyUnit.Msat -> "msat"
                    is CurrencyUnit.Eur -> "eur"
                    is CurrencyUnit.Usd -> "usd"
                    is CurrencyUnit.Custom -> u.unit
                    else -> "sat"
                }
                map.Add("u", unitStr)
            }
            decoded.description()?.let { map.Add("d", it) }
            decoded.singleUse()?.let { map.Add("s", it) }
            val mints = decoded.mints()
            if (mints.isNotEmpty()) {
                val mintsArray = com.upokecenter.cbor.CBORObject.NewArray()
                mints.forEach { mintsArray.Add(it) }
                map.Add("m", mintsArray)
            }
            // Omit transports
            val cborBytes = map.EncodeToBytes()
            "creqA" + android.util.Base64.encodeToString(cborBytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        } catch (e: Exception) {
            Log.e(TAG, "Error stripping transports from payment request: ${e.message}", e)
            null
        }
    }

    /**
     * Parse a NUT-18 Payment Request and extract the 'post' transport URL if available.
     */
    @JvmStatic
    fun getPostUrl(paymentRequest: String): String? {
        try {
            val decoded = org.cashudevkit.PaymentRequest.fromString(paymentRequest)
            for (t in decoded.transports()) {
                if (t.transportType == org.cashudevkit.TransportType.HTTP_POST) {
                    return t.target
                }
            }
            return null
        } catch (e: Throwable) {
            Log.w(TAG, "CDK getPostUrl failed, trying CBOR fallback: ${e.message}")
        }
        return extractCborPostUrl(paymentRequest)
    }

    private fun extractCborPostUrl(paymentRequest: String): String? {
        val trimmed = paymentRequest.trim()
        if (!trimmed.startsWith("creqA")) {
            return null
        }
        return try {
            val rawPayload = trimmed.removePrefix("creqA")
            val cborBytes = Base64.decode(
                rawPayload,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            )
            val cbor = com.upokecenter.cbor.CBORObject.DecodeFromBytes(cborBytes)
            val transports = cbor["t"]
            if (transports != null && transports.type == com.upokecenter.cbor.CBORType.Array) {
                for (i in 0 until transports.size()) {
                    val transport = transports[i]
                    val type = transport["t"]?.takeIf { !it.isNull && it.type == com.upokecenter.cbor.CBORType.TextString }?.AsString()
                    val target = transport["a"]?.takeIf { !it.isNull && it.type == com.upokecenter.cbor.CBORType.TextString }?.AsString()
                    if (type == "post" && !target.isNullOrBlank()) {
                        return target
                    }
                }
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "Error extracting CBOR POST URL from payment request: ${e.message}", e)
            null
        }
    }

    /**
     * Parse a NUT-18 Payment Request and extract the ID (`i`).
     */
    @JvmStatic
    fun getId(paymentRequest: String): String? {
        try {
            val decoded = org.cashudevkit.PaymentRequest.fromString(paymentRequest)
            return decoded.paymentId()
        } catch (e: Throwable) {
            Log.w(TAG, "CDK getId failed, trying CBOR fallback: ${e.message}")
        }
        return extractCborPaymentId(paymentRequest)
    }

    private fun extractCborPaymentId(paymentRequest: String): String? {
        val trimmed = paymentRequest.trim()
        if (!trimmed.startsWith("creqA")) {
            return null
        }
        return try {
            val rawPayload = trimmed.removePrefix("creqA")
            val cborBytes = Base64.decode(
                rawPayload,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            )
            val cbor = com.upokecenter.cbor.CBORObject.DecodeFromBytes(cborBytes)
            val idField = cbor["i"]
            if (idField != null && !idField.isNull && idField.type == com.upokecenter.cbor.CBORType.TextString) {
                idField.AsString().takeIf { it.isNotBlank() }
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error extracting CBOR ID from payment request: ${e.message}", e)
            null
        }
    }

    // === Token helpers =====================================================

    /**
     * Returns true if [text] is a NUT-00 serialized Cashu token using V4 (`cashuB`)
     * or a newer version (`cashuC`..`cashuZ`), without a `cashu:` URI prefix or whitespace.
     */
    @JvmStatic
    fun isSerializedCashuTokenV4OrNewer(text: String?): Boolean {
        if (text == null || text.length <= 6) {
            return false
        }
        return text.startsWith("cashu") &&
            text[5] in 'B'..'Z' &&
            !text.any { it.isWhitespace() }
    }

    @JvmStatic
    fun isCashuToken(text: String?): Boolean {
        if (text == null) {
            return false
        }

        return text.startsWith("cashuA") ||
            isSerializedCashuTokenV4OrNewer(text) ||
            // Binary-encoded Cashu tokens produced by CDK encode() after
            // Token.from_raw_bytes(...) use the crawB prefix. Treat them as
            // first-class Cashu tokens for validation and redemption.
            text.startsWith("crawB")
    }

    @JvmStatic
    fun extractCashuToken(text: String?): String? {
        if (text == null) {
            Log.i(TAG, "extractCashuToken: Input text is null")
            return null
        }

        if (isCashuToken(text)) {
            Log.i(TAG, "extractCashuToken: Input is already a Cashu token")
            return text
        }

        Log.i(TAG, "extractCashuToken: Analyzing text (${text.length} chars)")

        if (text.contains("#token=cashu")) {
            Log.i(TAG, "extractCashuToken: Found #token=cashu pattern")
            val tokenStart = text.indexOf("#token=cashu")
            val cashuStart = tokenStart + 7
            val cashuEnd = text.length

            val token = text.substring(cashuStart, cashuEnd)
            Log.i(TAG, "extractCashuToken: Extracted token from URL fragment (${token.length} chars)")
            return token
        }

        if (text.contains("token=cashu")) {
            Log.i(TAG, "extractCashuToken: Found token=cashu pattern")
            val tokenStart = text.indexOf("token=cashu")
            val cashuStart = tokenStart + 6
            var cashuEnd = text.length
            val ampIndex = text.indexOf('&', cashuStart)
            val hashIndex = text.indexOf('#', cashuStart)

            if (ampIndex > cashuStart && ampIndex < cashuEnd) cashuEnd = ampIndex
            if (hashIndex > cashuStart && hashIndex < cashuEnd) cashuEnd = hashIndex

            val token = text.substring(cashuStart, cashuEnd)
            Log.i(TAG, "extractCashuToken: Extracted token from URL parameter (${token.length} chars)")
            return token
        }

        val prefixes = arrayOf("cashuA", "cashuB", "crawB")
        for (prefix in prefixes) {
            val tokenIndex = text.indexOf(prefix)
            if (tokenIndex >= 0) {
                Log.i(TAG, "extractCashuToken: Found $prefix at position $tokenIndex")
                var endIndex = text.length
                for (i in tokenIndex + prefix.length until text.length) {
                    val c = text[i]
                    if (c.isWhitespace() || c == '"' || c == '\'' || c == '<' || c == '>' || c == '&' || c == '#') {
                        endIndex = i
                        break
                    }
                }
                val token = text.substring(tokenIndex, endIndex)
                Log.i(TAG, "extractCashuToken: Extracted token from text (${token.length} chars)")
                return token
            }
        }

        Log.i(TAG, "extractCashuToken: No Cashu token found in text")
        return null
    }

    @JvmStatic
    fun isCashuPaymentRequest(text: String?): Boolean =
        text != null && (text.startsWith("creqA") || text.lowercase().startsWith("creqb"))

    /**
     * Validate a PaymentRequestPayload's supplied `id` against the active NUT-18
     * PaymentRequest's `i` field.
     *
     * Rules:
     * - If both [suppliedId] and [expectedRequestId] are present and differ, returns an error message.
     * - If [suppliedId] is omitted (`null`, including JSON `null`) or [expectedRequestId] is null/blank,
     *   returns `null` (valid) to retain backwards compatibility with older wallets.
     */
    @JvmStatic
    fun validatePaymentRequestId(
        suppliedId: String?,
        expectedRequestId: String?,
    ): String? {
        if (suppliedId != null && !expectedRequestId.isNullOrBlank() && suppliedId != expectedRequestId) {
            return "PaymentRequestPayload 'id' ($suppliedId) does not match active request id ($expectedRequestId)"
        }
        return null
    }

    /**
     * Parse and validate a NUT-18 PaymentRequestPayload JSON object from [text].
     *
     * Rules (per NUT-18 / cashubtc/nuts#506):
     * - Primary format: `{"id": str <optional>, "token": str}` where `token` is a NUT-00
     *   serialized V4 (`cashuB`) or newer token without a `cashu:` URI prefix.
     * - Legacy backwards-compatible format: `{"id"?, "memo"?, "mint", "unit", "proofs"}`.
     * - JSON `null` for `id` (and `memo` in legacy format) is treated as omitted.
     * - Payloads MUST NOT combine `token` with any legacy payload field
     *   (`mint`, `unit`, `proofs`, `memo`); such payloads return [ParsedPaymentRequestPayload.Invalid].
     * - Any input that starts like a JSON object (`{`) but is malformed, truncated, or missing
     *   required payload fields returns [ParsedPaymentRequestPayload.Invalid] so NFC callers do
     *   not fall back to searching JSON objects for a raw token.
     * - Unstructured legacy inputs (not starting with `{`) return `null`.
     *
     * @return A [ParsedPaymentRequestPayload] if [text] is or attempts to be a JSON object
     *         PaymentRequestPayload (valid or invalid), or `null` for unstructured legacy input.
     */
    @JvmStatic
    fun parsePaymentRequestPayload(text: String?): ParsedPaymentRequestPayload? {
        if (text.isNullOrBlank()) {
            return null
        }

        val trimmed = text.trim()
        if (!trimmed.startsWith("{")) {
            return null
        }
        if (!trimmed.endsWith("}")) {
            return ParsedPaymentRequestPayload.Invalid(
                "Incomplete or malformed PaymentRequestPayload JSON object",
            )
        }

        val json = parseStrictJsonObject(trimmed)
            ?: return ParsedPaymentRequestPayload.Invalid(
                "Malformed PaymentRequestPayload JSON object",
            )

        val hasTokenKey = json.has("token")
        val presentLegacyFields = LEGACY_PAYLOAD_FIELDS.filter { json.has(it) }

        if (hasTokenKey) {
            if (presentLegacyFields.isNotEmpty()) {
                return ParsedPaymentRequestPayload.Invalid(
                    "PaymentRequestPayload must not combine 'token' with legacy fields: " +
                        presentLegacyFields.joinToString(", "),
                )
            }

            val id: String? = when {
                !json.has("id") || json.isNull("id") -> null
                json.opt("id") is String -> json.getString("id")
                else -> return ParsedPaymentRequestPayload.Invalid(
                    "PaymentRequestPayload 'id' must be a string or omitted",
                )
            }

            val rawToken = json.opt("token")
            if (rawToken !is String || rawToken.isBlank()) {
                return ParsedPaymentRequestPayload.Invalid(
                    "PaymentRequestPayload 'token' must be a non-empty string",
                )
            }
            if (rawToken.startsWith("cashu:", ignoreCase = true)) {
                return ParsedPaymentRequestPayload.Invalid(
                    "PaymentRequestPayload 'token' must not include a 'cashu:' URI prefix",
                )
            }
            if (!isSerializedCashuTokenV4OrNewer(rawToken)) {
                return ParsedPaymentRequestPayload.Invalid(
                    "PaymentRequestPayload 'token' must be a V4 (cashuB) or newer NUT-00 serialized token",
                )
            }

            return ParsedPaymentRequestPayload.TokenPayload(
                id = id,
                token = rawToken,
                rawJson = trimmed,
            )
        }

        val hasMint = json.has("mint") && !json.isNull("mint") &&
            json.opt("mint") is String && json.getString("mint").isNotBlank()
        val hasUnit = json.has("unit") && !json.isNull("unit") &&
            json.opt("unit") is String && json.getString("unit").isNotBlank()
        val hasProofs = json.has("proofs") && !json.isNull("proofs") &&
            json.opt("proofs") is org.json.JSONArray

        if (!hasMint || !hasUnit || !hasProofs) {
            return ParsedPaymentRequestPayload.Invalid(
                "PaymentRequestPayload must contain 'token' or legacy 'mint', 'unit', and 'proofs' fields",
            )
        }

        val id: String? = when {
            !json.has("id") || json.isNull("id") -> null
            json.opt("id") is String -> json.getString("id")
            else -> return ParsedPaymentRequestPayload.Invalid(
                "PaymentRequestPayload 'id' must be a string or omitted",
            )
        }

        val memo: String? = when {
            !json.has("memo") || json.isNull("memo") -> null
            json.opt("memo") is String -> json.getString("memo")
            else -> return ParsedPaymentRequestPayload.Invalid(
                "PaymentRequestPayload 'memo' must be a string or omitted",
            )
        }

        return ParsedPaymentRequestPayload.LegacyProofsPayload(
            id = id,
            memo = memo,
            mint = json.getString("mint"),
            unit = json.getString("unit"),
            rawJson = trimmed,
        )
    }

    private fun parseStrictJsonObject(trimmed: String): JSONObject? {
        return try {
            val reader = com.google.gson.stream.JsonReader(java.io.StringReader(trimmed))
            reader.isLenient = false
            if (reader.peek() != com.google.gson.stream.JsonToken.BEGIN_OBJECT) {
                return null
            }
            reader.skipValue()
            if (reader.peek() != com.google.gson.stream.JsonToken.END_DOCUMENT) {
                return null
            }
            JSONObject(trimmed)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Extract a valid NUT-18 PaymentRequestPayload JSON object (either modern `{"id"?, "token"}`
     * or legacy `{"mint", "unit", "proofs"}`) from [text] if present.
     *
     * @return The trimmed JSON string if [text] is a valid PaymentRequestPayload, or null otherwise.
     */
    @JvmStatic
    fun extractPaymentRequestPayload(text: String?): String? =
        when (val parsed = parsePaymentRequestPayload(text)) {
            is ParsedPaymentRequestPayload.TokenPayload -> parsed.rawJson
            is ParsedPaymentRequestPayload.LegacyProofsPayload -> parsed.rawJson
            is ParsedPaymentRequestPayload.Invalid, null -> null
        }

    @JvmStatic
    fun isPaymentRequestPayload(text: String?): Boolean =
        extractPaymentRequestPayload(text) != null

    /**
     * Normalize a NUT-18 PaymentRequestPayload JSON string prior to CDK parsing or forwarding:
     * - Rejects spec-violating payloads (such as combining `token` with legacy fields).
     * - Removes JSON `null` values for optional `id` (and `memo` on legacy payloads) so
     *   receivers treat them as omitted per NUT-18.
     * - Coerces string-encoded numeric `amount` values to integer longs on legacy payloads.
     */
    @JvmStatic
    fun sanitizePaymentRequestPayloadJson(payloadJson: String): String {
        val parsed = parsePaymentRequestPayload(payloadJson)
        if (parsed is ParsedPaymentRequestPayload.Invalid) {
            throw IllegalArgumentException(parsed.reason)
        }
        if (parsed == null) {
            throw IllegalArgumentException("Invalid PaymentRequestPayload JSON format")
        }

        val json = JSONObject(payloadJson.trim())

        if (json.isNull("id")) {
            json.remove("id")
        }

        if (parsed is ParsedPaymentRequestPayload.TokenPayload) {
            return json.toString()
        }

        if (json.isNull("memo")) {
            json.remove("memo")
        }

        fun sanitizeAmount(obj: Any?) {
            if (obj is JSONObject) {
                if (obj.has("amount") && obj.opt("amount") is String) {
                    try {
                        obj.put("amount", obj.getString("amount").toLong())
                        Log.d(TAG, "Fixed string amount to long in object")
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to fix amount: ${e.message}")
                    }
                }
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    sanitizeAmount(obj.opt(key))
                }
            } else if (obj is org.json.JSONArray) {
                for (i in 0 until obj.length()) {
                    sanitizeAmount(obj.opt(i))
                }
            }
        }

        sanitizeAmount(json)
        return json.toString()
    }

    /**
     * Extract the mint URL from either a NUT-18 PaymentRequestPayload JSON string
     * (modern token format or legacy proofs format) or an encoded Cashu token
     * (`cashuA` / `cashuB` / `crawB`).
     */
    @JvmStatic
    fun extractMintUrl(tokenOrPayload: String?): String? {
        if (tokenOrPayload.isNullOrBlank()) {
            return null
        }

        when (val parsed = parsePaymentRequestPayload(tokenOrPayload)) {
            is ParsedPaymentRequestPayload.LegacyProofsPayload -> return parsed.mint
            is ParsedPaymentRequestPayload.TokenPayload -> {
                return try {
                    CdkToken.decode(parsed.token).mintUrl().url
                } catch (_: Exception) {
                    null
                }
            }
            is ParsedPaymentRequestPayload.Invalid -> return null
            null -> { /* fall through to naked token check */ }
        }

        if (!isCashuToken(tokenOrPayload)) {
            return null
        }

        return try {
            CdkToken.decode(tokenOrPayload).mintUrl().url
        } catch (_: Exception) {
            null
        }
    }

    // === Validation using CDK Token ========================================

    /**
     * Legacy boolean validation API kept for backward compatibility.
     * Prefer [validateTokenDetailed] in new code.
     */
    @JvmStatic
    fun validateToken(
        tokenString: String?,
        expectedAmount: Long,
        allowedMints: List<String>?,
    ): Boolean {
        return when (val result = validateTokenDetailed(tokenString, expectedAmount, allowedMints)) {
            is TokenValidationResult.ValidKnownMint -> true
            else -> false
        }
    }

    @JvmStatic
    fun validateToken(tokenString: String?, expectedAmount: Long): Boolean =
        validateToken(tokenString, expectedAmount, null)

    /**
     * Structured validation that distinguishes known vs unknown mints and
     * insufficient amounts.
     */
    @JvmStatic
    fun validateTokenDetailed(
        tokenString: String?,
        expectedAmount: Long,
        allowedMints: List<String>?,
        paymentUnit: String? = null,
    ): TokenValidationResult {
        if (!isCashuToken(tokenString)) {
            Log.e(TAG, "Invalid token format (not a Cashu token)")
            return TokenValidationResult.InvalidFormat
        }

        return try {
            val token = CdkToken.decode(
                tokenString ?: error("tokenString is null"),
            )

            val expectedUnitStr = paymentUnit
                ?: MintManager.getInstance(CashuWalletManager.appContext).getPreferredUnit()
            val expectedUnit = CashuWalletManager.getCurrencyUnit(expectedUnitStr)
            if (token.unit() != expectedUnit) {
                Log.e(TAG, "Unsupported token unit: ${token.unit()}, expected: $expectedUnit")
                return TokenValidationResult.InvalidFormat
            }

            val mintUrl = token.mintUrl().url

            if (!allowedMints.isNullOrEmpty()) {
                if (!allowedMints.contains(mintUrl)) {
                    Log.w(TAG, "Token mint is not in allowed list: $mintUrl")
                    // We still validate amount so swap flow can decide whether to proceed
                    val tokenAmount = token.value().value.toLong()
                    if (tokenAmount < expectedAmount) {
                        Log.e(
                            TAG,
                            "Unknown-mint token has insufficient amount: required=$expectedAmount, actual=$tokenAmount",
                        )
                        return TokenValidationResult.InsufficientAmount(expectedAmount, tokenAmount)
                    }
                    return TokenValidationResult.ValidUnknownMint(token, mintUrl)
                } else {
                    Log.d(TAG, "Token mint validated as allowed: $mintUrl")
                }
            }

            val tokenAmount = token.value().value.toLong()

            if (tokenAmount < expectedAmount) {
                Log.e(
                    TAG,
                    "Amount was insufficient: $expectedAmount sats required but $tokenAmount sats provided",
                )
                return TokenValidationResult.InsufficientAmount(expectedAmount, tokenAmount)
            }

            Log.d(TAG, "Token format validation passed using CDK Token; amount=$tokenAmount sats")
            return TokenValidationResult.ValidKnownMint(token)
        } catch (e: Exception) {
            Log.e(TAG, "Token validation failed: ${e.message}", e)
            return TokenValidationResult.InvalidFormat
        }
    }

    // === Redemption using CDK MultiMintWallet ==============================

    @JvmStatic
    @Throws(RedemptionException::class)
    suspend fun redeemToken(tokenString: String?): String = withPaymentOperation(Dispatchers.IO) {
        if (!isCashuToken(tokenString)) {
            val errorMsg = "Cannot redeem: Invalid token format"
            Log.e(TAG, errorMsg)
            throw RedemptionException(errorMsg)
        }

        try {
            val cdkToken = CdkToken.decode(
                tokenString ?: error("tokenString is null"),
            )

            val mintUrl = cdkToken.mintUrl().url
            val unit = cdkToken.unit().let { tokenUnit ->
                when (tokenUnit) {
                    is CurrencyUnit.Sat -> "sat"
                    is CurrencyUnit.Msat -> "msat"
                    is CurrencyUnit.Eur -> "eur"
                    is CurrencyUnit.Usd -> "usd"
                    is CurrencyUnit.Custom -> tokenUnit.unit
                    else -> "sat"
                }
            }
            val expectedUnitStr = com.electricdreams.numo.core.util.MintManager.getInstance(CashuWalletManager.appContext).getPreferredUnit()
            if (unit != "sat" && !unit.equals(expectedUnitStr, ignoreCase = true)) {
                throw RedemptionException("Unsupported token unit: $unit, expected: $expectedUnitStr")
            }

            val wallet = CashuWalletManager.getWallet()
                ?: throw RedemptionException("CDK wallet not initialized")

            val expectedUnit = CashuWalletManager.getCurrencyUnit(expectedUnitStr)
            val mintWallet = wallet.getWallet(cdkToken.mintUrl(), cdkToken.unit() ?: expectedUnit)
                ?: throw RedemptionException("Failed to get wallet for mint: ${cdkToken.mintUrl().url}")

            mintWallet.receive(cdkToken, receiveOptions())

            val tokenAmount = cdkToken.value().value.toLong()
            WalletLogger.log("IN", tokenAmount, mintUrl, "Token redeemed")

            Log.d(TAG, "Token received via CDK successfully (mintUrl=$mintUrl)")
            // Return the original token instead of sending a new one
            tokenString
        } catch (e: RedemptionException) {
            throw e
        } catch (e: Exception) {
            val errorMsg = "Token redemption via CDK failed: ${e.message}"
            Log.e(TAG, errorMsg, e)
            throw RedemptionException(errorMsg, e)
        }
    }

    /** [token] is what the sale keeps as proof of payment. */
    @Throws(RedemptionException::class)
    private suspend fun redeemProofs(
        appContext: Context,
        proofs: List<org.cashudevkit.Proof>,
        mintUrl: String,
        expectedUnitStr: String,
        token: String,
        paymentContext: SwapToLightningMintManager.PaymentContext,
    ) {
        val wallet = CashuWalletManager.getWallet()
            ?: throw RedemptionException("CDK wallet not initialized")

        val expectedUnit = CashuWalletManager.getCurrencyUnit(expectedUnitStr)
        val mintWallet = wallet.getWallet(MintUrl(mintUrl), expectedUnit)
            ?: throw RedemptionException("Failed to get wallet for mint: $mintUrl")

        EcashRedeemer.redeem(
            appContext, paymentContext, mintWallet, mintUrl, token, proofs = { proofs },
        ) { metadata ->
            mintWallet.receiveProofs(proofs, receiveOptions(metadata), null, null)
        }
        val proofsAmount = proofs.map { it.amount.value.toLong() }.sum()
        WalletLogger.log("IN", proofsAmount, mintUrl, "Proofs redeemed")
    }

    private fun receiveOptions(metadata: Map<String, String> = emptyMap()) = ReceiveOptions(
        amountSplitTarget = SplitTarget.None,
        p2pkSigningKeys = emptyList(),
        preimages = emptyList(),
        metadata = metadata,
    )

    /** Takes the mint's [keysets], so CDK can map short keyset IDs to full ones. */
    private fun proofsOf(
        token: CdkToken,
        keysets: List<org.cashudevkit.KeySet>,
    ): List<org.cashudevkit.Proof> = token.proofs(
        keysets.map { keyset ->
            org.cashudevkit.KeySetInfo(
                id = keyset.id,
                unit = keyset.unit,
                active = keyset.active ?: false,
                inputFeePpk = keyset.inputFeePpk,
            )
        },
    )

    // === High-level redemption with optional swap-to-Lightning-mint ========

    /**
     * Common logic for redeeming a list of proofs, optionally swapping if the mint is unknown.
     * [token] is what the sale keeps as proof of payment.
     */
    @Throws(RedemptionException::class)
    suspend fun redeemProofsWithSwap(
        appContext: Context,
        proofs: List<org.cashudevkit.Proof>,
        mintUrl: String,
        unit: String,
        expectedAmount: Long,
        allowedMints: List<String>?,
        paymentContext: SwapToLightningMintManager.PaymentContext,
        token: String = "",
    ): String {
        val expectedUnitStr = paymentContext.unit ?: MintManager.getInstance(appContext).getPreferredUnit()
        if (!unit.equals(expectedUnitStr, ignoreCase = true)) {
            throw RedemptionException("Unsupported token unit: $unit, expected: $expectedUnitStr")
        }

        val tokenAmount = proofs.map { it.amount.value.toLong() }.sum()
        if (tokenAmount < expectedAmount) {
            throw RedemptionException(
                "Insufficient amount: required=$expectedAmount, got=$tokenAmount"
            )
        }

        val isAllowed = allowedMints.isNullOrEmpty() || allowedMints.contains(mintUrl)

        if (isAllowed) {
            Log.d(TAG, "Token mint validated as allowed: $mintUrl")
            // Standard Cashu redemption path
            try {
                redeemProofs(appContext, proofs, mintUrl, expectedUnitStr, token, paymentContext)
                return "SUCCESS_KNOWN" // Special marker to indicate known mint success
            } catch (e: RedemptionException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to redeem proofs for known mint", e)
                throw RedemptionException("Failed to redeem proofs: ${e.message}", e)
            }
        } else {
            Log.w(TAG, "Token mint is not in allowed list: $mintUrl")
            val mintManager = MintManager.getInstance(appContext)
            if (!mintManager.isSwapFromUnknownMintsEnabled()) {
                Log.w(TAG, "Token from unknown mint encountered but swap-to-Lightning-mint is disabled - rejecting payment")
                throw RedemptionException("Payments from unknown mints are disabled in Settings   Mints.")
            }

            Log.i(TAG, "Token from unknown mint detected - starting SwapToLightningMint flow")

            val swapResult = SwapToLightningMintManager.swapFromUnknownMint(
                appContext = appContext,
                proofs = proofs,
                expectedAmount = expectedAmount,
                unknownMintUrl = mintUrl,
                paymentContext = paymentContext,
            )

            return when (swapResult) {
                is SwapToLightningMintManager.SwapResult.Success -> {
                    Log.i(TAG, "SwapToLightningMint succeeded for unknown mint token")
                    // Lightning-style: no Cashu token is imported into our wallet
                    ""
                }
                is SwapToLightningMintManager.SwapResult.Failure -> {
                    throw RedemptionException("Swap to Lightning mint failed: ${swapResult.errorMessage}")
                }
                is SwapToLightningMintManager.SwapResult.Unconfirmed -> {
                    throw PaymentUnconfirmedException(swapResult.errorMessage)
                }
            }
        }
    }

    /**
     * High-level redemption entry point used by payment flows (NDEF, Nostr).
     *
     * Behavior:
     * - Validates the token structure and amount against expectedAmount.
     * - If mint is in allowedMints → normal Cashu redemption via WalletRepository.
     * - If mint is *not* in allowedMints but amount is sufficient →
     *   runs the SwapToLightningMint flow and treats Lightning receipt as
     *   payment success (returns empty string as token, Lightning-style).
     *
     * @param appContext Android application context.
     * @param tokenString Encoded Cashu token from payer.
     * @param expectedAmount Amount in sats the POS expects for this payment.
     * @param allowedMints Optional list of allowed mint URLs; if null/empty,
     *                     all mints are treated as allowed.
     * @param paymentContext Context tying this redemption to a payment
     *                       history entry (paymentId, amount).
     * @return Redeemed token string (for pure Cashu) or empty string when the
     *         payment was fulfilled via a Lightning swap.
     */
    @Throws(RedemptionException::class)
    suspend fun redeemTokenWithSwap(
        appContext: Context,
        tokenString: String?,
        expectedAmount: Long,
        allowedMints: List<String>?,
        paymentContext: SwapToLightningMintManager.PaymentContext
    ): String {
        val expectedUnitStr = paymentContext.unit ?: MintManager.getInstance(appContext).getPreferredUnit()
        val result = validateTokenDetailed(tokenString, expectedAmount, allowedMints, expectedUnitStr)

        return when (result) {
            is TokenValidationResult.InvalidFormat -> {
                throw RedemptionException("Invalid Cashu token")
            }

            is TokenValidationResult.InsufficientAmount -> {
                throw RedemptionException(
                    "Insufficient amount: required=${result.required}, got=${result.actual}"
                )
            }

            is TokenValidationResult.ValidKnownMint -> {
                val cdkToken = result.token
                val unit = cdkToken.unit().let { tokenUnit ->
                    when (tokenUnit) {
                        is CurrencyUnit.Sat -> "sat"
                        is CurrencyUnit.Msat -> "msat"
                        is CurrencyUnit.Eur -> "eur"
                        is CurrencyUnit.Usd -> "usd"
                        is CurrencyUnit.Custom -> tokenUnit.unit
                        else -> "sat"
                    }
                }
                if (!unit.equals(expectedUnitStr, ignoreCase = true)) {
                    throw RedemptionException("Unsupported token unit: $unit, expected: $expectedUnitStr")
                }

                val wallet = CashuWalletManager.getWallet()
                    ?: throw RedemptionException("CDK wallet not initialized")

                val expectedUnit = CashuWalletManager.getCurrencyUnit(expectedUnitStr)
                val mintWallet = wallet.getWallet(cdkToken.mintUrl(), cdkToken.unit() ?: expectedUnit)
                    ?: throw RedemptionException("Failed to get wallet for mint: ${cdkToken.mintUrl().url}")

                try {
                    EcashRedeemer.redeem(
                        appContext,
                        paymentContext,
                        mintWallet,
                        mintUrl = cdkToken.mintUrl().url,
                        token = tokenString.orEmpty(),
                        proofs = {
                            val keysets = mintWallet.keysets(org.cashudevkit.KeysetLoadPolicy.CACHE_ONLY)
                            proofsOf(cdkToken, keysets)
                        },
                    ) { metadata ->
                        mintWallet.receive(cdkToken, receiveOptions(metadata))
                    }

                    val tokenAmount = cdkToken.value().value.toLong()
                    WalletLogger.log("IN", tokenAmount, cdkToken.mintUrl().url, "Token redeemed (swap flow)")
                    
                    tokenString ?: "" // SUCCESS!
                } catch (e: RedemptionException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to redeem token for known mint", e)
                    throw RedemptionException("Failed to redeem token: ${e.message}", e)
                }
            }

            is TokenValidationResult.ValidUnknownMint -> {
                val cdkToken = result.token
                val unknownMintUrl = cdkToken.mintUrl().url

                Log.i(TAG, "Token from unknown mint detected - fetching keysets and extracting proofs")

                // We instantiate a temp wallet for the unknown mint
                val tempWallet = CashuWalletManager.getTemporaryWalletForMint(unknownMintUrl, expectedUnitStr)
                
                // Fetch keysets so CDK can map short Keyset IDs to full IDs
                val keysets = try {
                    tempWallet.keysets(org.cashudevkit.KeysetLoadPolicy.REFRESH)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load keysets for unknown mint", e)
                    throw RedemptionException("Failed to fetch keysets for unknown mint: ${e.message}", e)
                }

                // Now extract proofs using the keysets!
                val proofs = try {
                    proofsOf(cdkToken, keysets)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to extract mapped proofs from token", e)
                    throw RedemptionException("Invalid token: could not map keyset IDs", e)
                }
                
                val tokenAmount = proofs.map { it.amount.value.toLong() }.sum()
                if (tokenAmount < expectedAmount) {
                    throw RedemptionException(
                        "Insufficient amount: required=$expectedAmount, got=$tokenAmount"
                    )
                }

                val mintManager = MintManager.getInstance(appContext)
                if (!mintManager.isSwapFromUnknownMintsEnabled()) {
                    Log.w(TAG, "Token from unknown mint encountered but swap-to-Lightning-mint is disabled - rejecting payment")
                    throw RedemptionException("Payments from unknown mints are disabled in Settings   Mints.")
                }

                Log.i(TAG, "Token from unknown mint detected - starting SwapToLightningMint flow")

                val swapResult = SwapToLightningMintManager.swapFromUnknownMint(
                    appContext = appContext,
                    proofs = proofs,
                    expectedAmount = expectedAmount,
                    unknownMintUrl = unknownMintUrl,
                    paymentContext = paymentContext,
                )

                when (swapResult) {
                    is SwapToLightningMintManager.SwapResult.Success -> {
                        Log.i(TAG, "SwapToLightningMint succeeded for unknown mint token")
                        // Lightning-style: no Cashu token is imported into our wallet
                        ""
                    }
                    is SwapToLightningMintManager.SwapResult.Failure -> {
                        throw RedemptionException("Swap to Lightning mint failed: ${swapResult.errorMessage}")
                    }
                    is SwapToLightningMintManager.SwapResult.Unconfirmed -> {
                        throw PaymentUnconfirmedException(swapResult.errorMessage)
                    }
                }
            }
        }
    }

    // === Redemption from PaymentRequestPayload =============================

    @JvmStatic
    @Throws(RedemptionException::class)
    suspend fun redeemFromPRPayloadWithSwap(
        appContext: Context,
        payloadJson: String?,
        expectedAmount: Long,
        allowedMints: List<String>?,
        paymentContext: SwapToLightningMintManager.PaymentContext,
        expectedRequestId: String? = null,
    ): String {
        if (payloadJson == null) {
            throw RedemptionException("PaymentRequestPayload JSON is null")
        }
        try {
            Log.d(TAG, "Redeeming PaymentRequestPayload (${payloadJson.length} chars)")
            when (val parsed = parsePaymentRequestPayload(payloadJson)) {
                is ParsedPaymentRequestPayload.Invalid -> {
                    throw RedemptionException("Invalid PaymentRequestPayload: ${parsed.reason}")
                }
                is ParsedPaymentRequestPayload.TokenPayload -> {
                    validatePaymentRequestId(parsed.id, expectedRequestId)?.let { idError ->
                        throw RedemptionException(idError)
                    }
                    Log.d(
                        TAG,
                        "Redeeming NUT-18 token PaymentRequestPayload (id=${parsed.id ?: "<omitted>"})",
                    )
                    // Validates unit/amount/mint, resolves short keyset IDs, and redeems or swaps
                    return redeemTokenWithSwap(
                        appContext = appContext,
                        tokenString = parsed.token,
                        expectedAmount = expectedAmount,
                        allowedMints = allowedMints,
                        paymentContext = paymentContext,
                    )
                }
                is ParsedPaymentRequestPayload.LegacyProofsPayload -> {
                    validatePaymentRequestId(parsed.id, expectedRequestId)?.let { idError ->
                        throw RedemptionException(idError)
                    }
                    val correctedJson = sanitizePaymentRequestPayloadJson(parsed.rawJson)
                    val payload = org.cashudevkit.PaymentRequestPayload.fromString(correctedJson)

                    val mintUrl = payload.mint().url
                    val unit = payload.unit().let { tokenUnit ->
                        when (tokenUnit) {
                            is CurrencyUnit.Sat -> "sat"
                            is CurrencyUnit.Msat -> "msat"
                            is CurrencyUnit.Eur -> "eur"
                            is CurrencyUnit.Usd -> "usd"
                            is CurrencyUnit.Custom -> tokenUnit.unit
                            else -> "sat"
                        }
                    }

                    val expectedUnitStr = paymentContext.unit ?: MintManager.getInstance(appContext).getPreferredUnit()
                    if (!unit.equals(expectedUnitStr, ignoreCase = true)) {
                        throw RedemptionException("Unsupported unit in PaymentRequestPayload: $unit, expected: $expectedUnitStr")
                    }

                    val proofs = payload.proofs()

                    val swapResult = redeemProofsWithSwap(
                        appContext = appContext,
                        proofs = proofs,
                        mintUrl = mintUrl,
                        unit = unit,
                        expectedAmount = expectedAmount,
                        allowedMints = allowedMints,
                        paymentContext = paymentContext,
                        token = payloadJson,
                    )

                    // Return the payload JSON so it can be saved in history
                    return if (swapResult == "SUCCESS_KNOWN") payloadJson else swapResult
                }
                null -> {
                    throw RedemptionException("Invalid PaymentRequestPayload JSON format")
                }
            }
        } catch (e: Exception) {
            if (e is RedemptionException) throw e
            val errorMsg = "PaymentRequestPayload redemption failed: ${e.message}"
            Log.e(TAG, errorMsg, e)
            throw RedemptionException(errorMsg, e)
        }
    }

    // === Exception type ====================================================

    open class RedemptionException : Exception {
        constructor(message: String) : super(message)
        constructor(message: String, cause: Throwable) : super(message, cause)
    }

    /**
     * The customer's ecash may have been sent, but hasn't arrived. Asking for the payment again
     * could charge them twice; [com.electricdreams.numo.payment.UnconfirmedEcash] finds out first.
     */
    class PaymentUnconfirmedException(message: String) : RedemptionException(message)
}
