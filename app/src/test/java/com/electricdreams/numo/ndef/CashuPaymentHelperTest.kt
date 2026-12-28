package com.electricdreams.numo.ndef

import com.electricdreams.numo.ndef.CashuPaymentHelper.extractCashuToken
import com.electricdreams.numo.ndef.CashuPaymentHelper.isCashuPaymentRequest
import com.electricdreams.numo.ndef.CashuPaymentHelper.isCashuToken

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.AppGlobals
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.payment.SwapToLightningMintManager
import kotlinx.coroutines.runBlocking
import org.cashudevkit.Amount
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.MintUrl
import org.cashudevkit.Proof
import org.cashudevkit.ReceiveOptions
import org.cashudevkit.Wallet
import org.cashudevkit.WalletRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * Tests for payment parsing and checkout unit handling in [CashuPaymentHelper].
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class CashuPaymentHelperTest {

    @Test
    fun `cashu proof redemption uses saved checkout unit after preference changes`(): Unit = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        AppGlobals.init(context)
        val manager = mock<MintManager>()
        whenever(manager.getPreferredUnit()).thenReturn("usd")
        val repository = mock<WalletRepository>()
        val wallet = mock<Wallet>()
        val mintUrl = "https://mint.test"
        whenever(repository.getWallet(MintUrl(mintUrl), CurrencyUnit.Sat)).thenReturn(wallet)
        val proof = mock<Proof>()
        whenever(proof.amount).thenReturn(Amount(1_000u))
        val proofs = listOf(proof)
        val previousWallet = CashuWalletManager.getWallet()
        ReflectionHelpers.setStaticField(MintManager::class.java, "instance", manager)
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", repository)

        try {
            val result = CashuPaymentHelper.redeemProofsWithSwap(
                context, proofs, mintUrl, "sat", 1_000L, listOf(mintUrl),
                SwapToLightningMintManager.PaymentContext("saved-payment", 1_000L, unit = "sat"),
            )

            assertEquals("SUCCESS_KNOWN", result)
            verify(repository).getWallet(MintUrl(mintUrl), CurrencyUnit.Sat)
            verify(wallet).receiveProofs(eq(proofs), any(), anyOrNull(), anyOrNull())
        } finally {
            ReflectionHelpers.setStaticField(MintManager::class.java, "instance", null)
            ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", previousWallet)
        }
    }

    @Test
    fun `the wallet marks its record with the redemption its sale is waiting for`(): Unit = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        AppGlobals.init(context)
        val mintUrl = "https://mint.test"
        val saleId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 1_000L, entryUnit = "sat", enteredAmount = 1_000L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null,
        )
        fun waitingFor() = PaymentsHistoryActivity.getPaymentEntryById(context, saleId)?.unfinishedRedemption()
        var marked: String? = null
        var saved: PaymentHistoryEntry.Companion.RedemptionFrame? = null
        val wallet = mock<Wallet>()
        whenever(wallet.receiveProofs(any(), any(), anyOrNull(), anyOrNull())).doSuspendableAnswer {
            marked = it.getArgument<ReceiveOptions>(1).metadata["numo_redemption"]
            saved = waitingFor()
            Amount(1_000u)
        }
        val repository = mock<WalletRepository>()
        whenever(repository.getWallet(MintUrl(mintUrl), CurrencyUnit.Sat)).thenReturn(wallet)
        val previousWallet = CashuWalletManager.getWallet()
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", repository)
        val payload = """{"mint":"$mintUrl","unit":"sat","proofs":[]}"""

        try {
            CashuPaymentHelper.redeemProofsWithSwap(
                context, emptyList(), mintUrl, "sat", 0L, listOf(mintUrl),
                SwapToLightningMintManager.PaymentContext(saleId, 1_000L, unit = "sat", paymentRequest = "creqA"),
                token = payload,
            )
        } finally {
            ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", previousWallet)
        }

        assertEquals(
            PaymentHistoryEntry.Companion.RedemptionFrame(marked.orEmpty(), mintUrl, payload, "creqA"), saved,
        )
        assertFalse(marked.isNullOrEmpty())
    }

    @Test(expected = CashuPaymentHelper.RedemptionException::class)
    fun `cashu redemption rejects proofs in a different checkout unit`(): Unit = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        CashuPaymentHelper.redeemProofsWithSwap(
            context, emptyList(), "https://mint.test", "usd", 100L, null,
            SwapToLightningMintManager.PaymentContext("saved-payment", 100L, unit = "sat"),
        )
    }

    @Test
    fun `isCashuToken recognizes cashuA prefix`() {
        assertTrue(isCashuToken("cashuA123"))
        // Implementation is case-sensitive (expects lower-case prefix)
        assertFalse(isCashuToken("CASHUaXYZ"))
        assertFalse(isCashuToken(null))
        assertFalse(isCashuToken("not-a-token"))
    }

    @Test
    fun `isCashuPaymentRequest recognizes creqA prefix`() {
        assertTrue(isCashuPaymentRequest("creqA123"))
        assertFalse(isCashuPaymentRequest(null))
        assertFalse(isCashuPaymentRequest("cashuA123"))
    }

    @Test
    fun `extractCashuToken returns full token when input is just the token`() {
        val tokenString = "cashuAabcdefg12345"
        // When the whole string is a token, helper returns it unchanged
        val token = extractCashuToken(tokenString)

        assertEquals(tokenString, token)
    }

    @Test
    fun `extractCashuToken stops at whitespace or delimiters`() {
        val variants = listOf(
            "before cashuAabc123 after",
            "json: \"cashuAabc123\" end",
            "html: <span>cashuAabc123</span>",
        )

        variants.forEach { text ->
            val token = extractCashuToken(text)
            assertEquals("cashuAabc123", token)
        }
    }

    @Test
    fun `extractCashuToken returns null when no token is present`() {
        val text = "there is no token here"

        val token = extractCashuToken(text)

        assertNull(token)
    }

    @Test
    fun `parsePaymentRequestPayload recognizes NUT-18 PR 506 token payload`() {
        val sampleToken =
            "cashuBo2FtcWh0dHBzOi8vbWludC50ZXN0YXVjc2F0YXSBomFpSAIlRqsKLe6fYXCBpGFhCGFzeEIwMjQwYzE4NmYzZTE5ZjZmOGNkMDBkYjgxYzUyNjZkNWM3NGRkY2E0OGZmODQ4ZWZkMGUzZTEyNWIyODQ2ZjMwZDlhY1gwoz3U3ibqlQBgrlxFvcQI1yqvUbqfTM3u5KBA3wZ8qHx5mkBv7IjCoyi3WykOJ_e2YnNpoWFrWCCTDIitnchTHBR4YtTvnAmBIA_x9RDAqeHAJNtyWh1Wxg"
        val payload = """{"id":"a1b2c3d4","token":"$sampleToken"}"""

        val parsed = CashuPaymentHelper.parsePaymentRequestPayload("  $payload\n")

        assertTrue(parsed is CashuPaymentHelper.ParsedPaymentRequestPayload.TokenPayload)
        val tokenPayload = parsed as CashuPaymentHelper.ParsedPaymentRequestPayload.TokenPayload
        assertEquals("a1b2c3d4", tokenPayload.id)
        assertEquals(sampleToken, tokenPayload.token)
        assertEquals(payload, CashuPaymentHelper.extractPaymentRequestPayload(payload))
        assertTrue(CashuPaymentHelper.isPaymentRequestPayload(payload))
    }

    @Test
    fun `parsePaymentRequestPayload treats omitted or null id as omitted and allows future V5+ token versions`() {
        val omittedId = """{"token":"cashuBo2F0gaJhaUg0"}"""
        val nullId = """{"id":null,"token":"cashuBo2F0gaJhaUg0"}"""
        val futureVersion = """{"id":"v5","token":"cashuCfuturetokenpayload"}"""

        val parsedOmitted = CashuPaymentHelper.parsePaymentRequestPayload(omittedId)
            as CashuPaymentHelper.ParsedPaymentRequestPayload.TokenPayload
        assertNull(parsedOmitted.id)
        assertEquals("cashuBo2F0gaJhaUg0", parsedOmitted.token)

        val parsedNull = CashuPaymentHelper.parsePaymentRequestPayload(nullId)
            as CashuPaymentHelper.ParsedPaymentRequestPayload.TokenPayload
        assertNull(parsedNull.id)
        assertEquals("cashuBo2F0gaJhaUg0", parsedNull.token)

        val parsedFuture = CashuPaymentHelper.parsePaymentRequestPayload(futureVersion)
            as CashuPaymentHelper.ParsedPaymentRequestPayload.TokenPayload
        assertEquals("v5", parsedFuture.id)
        assertEquals("cashuCfuturetokenpayload", parsedFuture.token)
    }

    @Test
    fun `parsePaymentRequestPayload rejects mixing token with any legacy payload field`() {
        val mixedPayloads = listOf(
            """{"token":"cashuBo2F0gaJhaUg0","mint":"https://mint.example.com"}""",
            """{"token":"cashuBo2F0gaJhaUg0","unit":"sat"}""",
            """{"token":"cashuBo2F0gaJhaUg0","proofs":[]}""",
            """{"token":"cashuBo2F0gaJhaUg0","memo":"Coffee"}""",
            """{"token":"cashuBo2F0gaJhaUg0","memo":null}""",
            """{"id":"a1","token":"cashuBo2F0gaJhaUg0","mint":"https://mint.example.com","unit":"sat","proofs":[]}""",
        )

        mixedPayloads.forEach { input ->
            val parsed = CashuPaymentHelper.parsePaymentRequestPayload(input)
            assertTrue("Expected Invalid for mixed payload: $input", parsed is CashuPaymentHelper.ParsedPaymentRequestPayload.Invalid)
            assertNull(CashuPaymentHelper.extractPaymentRequestPayload(input))
            assertFalse(CashuPaymentHelper.isPaymentRequestPayload(input))
        }
    }

    @Test
    fun `parsePaymentRequestPayload rejects cashu URI prefix and V3 cashuA in token field`() {
        val invalidTokenPayloads = listOf(
            """{"token":"cashu:cashuBo2F0gaJhaUg0"}""",
            """{"token":"CASHU:cashuBo2F0gaJhaUg0"}""",
            """{"token":"cashuAeyJ0b2tlbiI6W119"}""",
            """{"token":"crawB12345"}""",
            """{"token":""}""",
            """{"token":null}""",
            """{"token":123}""",
            """{"token":"cashuB"}""",
            """{"token":"cashuBo2F0 with space"}""",
            """{"id":123,"token":"cashuBo2F0gaJhaUg0"}""",
        )

        invalidTokenPayloads.forEach { input ->
            val parsed = CashuPaymentHelper.parsePaymentRequestPayload(input)
            assertTrue("Expected Invalid for: $input", parsed is CashuPaymentHelper.ParsedPaymentRequestPayload.Invalid)
            assertNull(CashuPaymentHelper.extractPaymentRequestPayload(input))
        }
    }

    @Test
    fun `extractPaymentRequestPayload recognizes legacy NUT-18 proofs payload JSON`() {
        val payload = """
            {
              "id": "b7a90176",
              "memo": "Coffee",
              "mint": "https://mint.example.com",
              "unit": "sat",
              "proofs": [
                {"amount": 100, "id": "009a1f293253e41e", "secret": "s1", "C": "02abcdef"}
              ]
            }
        """.trimIndent()

        val extracted = CashuPaymentHelper.extractPaymentRequestPayload("  $payload\n")

        assertEquals(payload, extracted)
        assertTrue(CashuPaymentHelper.parsePaymentRequestPayload(payload) is CashuPaymentHelper.ParsedPaymentRequestPayload.LegacyProofsPayload)
        assertTrue(CashuPaymentHelper.isPaymentRequestPayload(payload))
    }

    @Test
    fun `extractPaymentRequestPayload accepts legacy payload with omitted or null optional fields`() {
        val minimal = """{"mint":"https://mint.example.com","unit":"sat","proofs":[]}"""
        val withNulls = """{"id":null,"memo":null,"mint":"https://mint.example.com","unit":"sat","proofs":[]}"""

        assertEquals(minimal, CashuPaymentHelper.extractPaymentRequestPayload(minimal))
        assertEquals(withNulls, CashuPaymentHelper.extractPaymentRequestPayload(withNulls))
    }

    @Test
    fun `extractPaymentRequestPayload rejects naked tokens and non-payload JSON`() {
        val nonPayloads = listOf(
            null,
            "",
            "cashuAeyJ0b2tlbiI6W119",
            "cashuBo2F0",
            "crawB12345",
            "https://cashu.me/#token=cashuB12345",
            """{"foo":"bar"}""",
            """{"mint":"https://mint.example.com","unit":"sat"}""",
            """{"mint":"","unit":"sat","proofs":[]}""",
            """{"mint":"https://mint.example.com","proofs":[]}""",
            """{"mint":"https://mint.example.com","unit":"sat","proofs":"not-an-array"}""",
            """{"mint":"https://mint.example.com","unit":"sat","proofs":[""",
        )

        nonPayloads.forEach { input ->
            assertNull("Expected null for: $input", CashuPaymentHelper.extractPaymentRequestPayload(input))
            assertFalse("Expected false for: $input", CashuPaymentHelper.isPaymentRequestPayload(input))
        }
    }

    @Test
    fun `parsePaymentRequestPayload returns Invalid for malformed or incomplete JSON objects and null for unstructured legacy input`() {
        val invalidJsonObjects = listOf(
            """{"token":"cashuBo2F0gaJhaUg0"""",
            """{"token":"cashuBo2F0gaJhaUg0",}""",
            """{token:"cashuBo2F0gaJhaUg0"}""",
            """{"token":"cashuBo2F0gaJhaUg0"} trailing""",
            """{"a":1}{"token":"cashuBo2F0gaJhaUg0"}""",
            """{"foo":"bar"}""",
            """{"foo":"cashuBo2F0gaJhaUg0"}""",
            """{"id":"a1","memo":"cashuBo2F0gaJhaUg0"}""",
            """{"mint":"https://mint.example.com","unit":"sat"}""",
            """{"mint":"","unit":"sat","proofs":[]}""",
            """{"mint":"https://mint.example.com","proofs":[]}""",
            """{"mint":"https://mint.example.com","unit":"sat","proofs":"not-an-array"}""",
            """{"mint":"https://mint.example.com","unit":"sat","proofs":[""",
        )

        invalidJsonObjects.forEach { input ->
            val parsed = CashuPaymentHelper.parsePaymentRequestPayload(input)
            assertTrue(
                "Expected Invalid for malformed/incomplete JSON object: $input",
                parsed is CashuPaymentHelper.ParsedPaymentRequestPayload.Invalid,
            )
            assertNull(CashuPaymentHelper.extractPaymentRequestPayload(input))
        }

        val unstructuredLegacyInputs = listOf(
            null,
            "",
            "   ",
            "cashuAeyJ0b2tlbiI6W119",
            "cashuBo2F0gaJhaUg0",
            "crawB12345",
            "https://cashu.me/#token=cashuB12345",
            "pay cashuBo2F0gaJhaUg0",
        )

        unstructuredLegacyInputs.forEach { input ->
            assertNull(
                "Expected null for unstructured legacy input: $input",
                CashuPaymentHelper.parsePaymentRequestPayload(input),
            )
        }
    }

    @Test
    fun `validatePaymentRequestId rejects conflicting IDs and accepts matching or omitted IDs`() {
        assertNull(CashuPaymentHelper.validatePaymentRequestId("req-1", "req-1"))
        assertNull(CashuPaymentHelper.validatePaymentRequestId(null, "req-1"))
        assertNull(CashuPaymentHelper.validatePaymentRequestId("req-1", null))
        assertNull(CashuPaymentHelper.validatePaymentRequestId("req-1", ""))
        assertTrue(CashuPaymentHelper.validatePaymentRequestId("other-id", "req-1") != null)
        assertTrue(CashuPaymentHelper.validatePaymentRequestId("", "req-1") != null)
    }

    @Test
    fun `redeemFromPRPayloadWithSwap rejects conflicting id before local redemption`(): Unit = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val tokenPayload = """{"id":"wrong-id","token":"cashuBo2F0gaJhaUg0"}"""
        val legacyPayload =
            """{"id":"wrong-id","mint":"https://mint.example.com","unit":"sat","proofs":[{"amount":100,"id":"009a1f293253e41e","secret":"s","C":"02aa"}]}"""

        listOf(tokenPayload, legacyPayload).forEach { payload ->
            var thrown: CashuPaymentHelper.RedemptionException? = null
            try {
                CashuPaymentHelper.redeemFromPRPayloadWithSwap(
                    appContext = context,
                    payloadJson = payload,
                    expectedAmount = 100L,
                    allowedMints = null,
                    paymentContext = SwapToLightningMintManager.PaymentContext("p1", 100L, unit = "sat"),
                    expectedRequestId = "expected-id",
                )
            } catch (e: CashuPaymentHelper.RedemptionException) {
                thrown = e
            }
            assertTrue("Expected RedemptionException for conflicting id", thrown != null)
            assertTrue(
                "Expected mismatch error message, got: ${thrown?.message}",
                thrown?.message?.contains("does not match active request id") == true,
            )
        }
    }

    @Test
    fun `redeemFromPRPayloadWithSwap accepts omitted and matching ids when active request has an id`(): Unit = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val acceptedPayloads = listOf(
            """{"token":"cashuBo2F0gaJhaUg0"}""",
            """{"id":null,"token":"cashuBo2F0gaJhaUg0"}""",
            """{"id":"expected-id","token":"cashuBo2F0gaJhaUg0"}""",
        )

        acceptedPayloads.forEach { payload ->
            var thrown: Throwable? = null
            try {
                CashuPaymentHelper.redeemFromPRPayloadWithSwap(
                    appContext = context,
                    payloadJson = payload,
                    expectedAmount = 100L,
                    allowedMints = null,
                    paymentContext = SwapToLightningMintManager.PaymentContext("p1", 100L, unit = "sat"),
                    expectedRequestId = "expected-id",
                )
            } catch (t: Throwable) {
                thrown = t
            }
            // Must pass ID validation and proceed into token decoding (which fails on JVM without native CDK / stub token)
            assertTrue("Expected downstream decode error after passing ID validation for $payload", thrown != null)
            assertFalse(
                "Omitted or matching id must not fail ID validation: ${thrown?.message}",
                thrown?.message?.contains("does not match active request id") == true,
            )
        }
    }

    @Test
    fun `getId extracts explicit request id from creqA CBOR payment request`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        AppGlobals.init(context)
        val generated = CashuPaymentHelper.createPaymentRequest(
            amount = 100L,
            description = "Coffee",
            allowedMints = null,
            paymentUnit = "sat",
            requestId = "deadbeef",
        )
        assertTrue(generated != null)
        assertEquals("deadbeef", generated?.id)
        assertEquals("deadbeef", CashuPaymentHelper.getId(requireNotNull(generated?.original)))
    }

    @Test
    fun `sanitizePaymentRequestPayloadJson strips null id on token payload and preserves non-null id`() {
        val withNullId = """{"id":null,"token":"cashuBo2F0gaJhaUg0"}"""
        val sanitizedNull = org.json.JSONObject(CashuPaymentHelper.sanitizePaymentRequestPayloadJson(withNullId))
        assertFalse(sanitizedNull.has("id"))
        assertEquals("cashuBo2F0gaJhaUg0", sanitizedNull.getString("token"))

        val withId = """{"id":"a1b2c3d4","token":"cashuBo2F0gaJhaUg0"}"""
        val sanitizedWithId = org.json.JSONObject(CashuPaymentHelper.sanitizePaymentRequestPayloadJson(withId))
        assertEquals("a1b2c3d4", sanitizedWithId.getString("id"))
        assertEquals("cashuBo2F0gaJhaUg0", sanitizedWithId.getString("token"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `sanitizePaymentRequestPayloadJson rejects mixed token and legacy fields`() {
        CashuPaymentHelper.sanitizePaymentRequestPayloadJson(
            """{"token":"cashuBo2F0gaJhaUg0","mint":"https://mint.example.com"}""",
        )
    }

    @Test(expected = CashuPaymentHelper.RedemptionException::class)
    fun `redeemFromPRPayloadWithSwap rejects mixed token and legacy fields`(): Unit = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        CashuPaymentHelper.redeemFromPRPayloadWithSwap(
            appContext = context,
            payloadJson = """{"id":"a1","token":"cashuBo2F0gaJhaUg0","mint":"https://mint.example.com"}""",
            expectedAmount = 100L,
            allowedMints = null,
            paymentContext = SwapToLightningMintManager.PaymentContext("p1", 100L, unit = "sat"),
        )
    }

    @Test(expected = CashuPaymentHelper.RedemptionException::class)
    fun `redeemFromPRPayloadWithSwap rejects cashu URI prefix inside token payload`(): Unit = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        CashuPaymentHelper.redeemFromPRPayloadWithSwap(
            appContext = context,
            payloadJson = """{"id":"a1","token":"cashu:cashuBo2F0gaJhaUg0"}""",
            expectedAmount = 100L,
            allowedMints = null,
            paymentContext = SwapToLightningMintManager.PaymentContext("p1", 100L, unit = "sat"),
        )
    }

    @Test
    fun `sanitizePaymentRequestPayloadJson strips null id and memo and coerces string amounts`() {
        val raw = """
            {
              "id": null,
              "memo": null,
              "mint": "https://mint.example.com",
              "unit": "sat",
              "proofs": [
                {"amount": "64", "id": "009a1f293253e41e", "secret": "sec", "C": "02aa"}
              ]
            }
        """.trimIndent()

        val sanitized = org.json.JSONObject(CashuPaymentHelper.sanitizePaymentRequestPayloadJson(raw))

        assertFalse("NUT-18 requires null id to be treated as omitted", sanitized.has("id"))
        assertFalse("NUT-18 requires null memo to be treated as omitted", sanitized.has("memo"))
        assertEquals("https://mint.example.com", sanitized.getString("mint"))
        assertEquals("sat", sanitized.getString("unit"))
        val proof = sanitized.getJSONArray("proofs").getJSONObject(0)
        assertEquals(64L, proof.getLong("amount"))
        assertTrue(proof.get("amount") is Number)
    }

    @Test
    fun `sanitizePaymentRequestPayloadJson preserves non-null id and memo`() {
        val raw = """{"id":"req-42","memo":"Latte","mint":"https://mint.example.com","unit":"sat","proofs":[]}"""

        val sanitized = org.json.JSONObject(CashuPaymentHelper.sanitizePaymentRequestPayloadJson(raw))

        assertEquals("req-42", sanitized.getString("id"))
        assertEquals("Latte", sanitized.getString("memo"))
    }

    @Test
    fun `extractMintUrl returns mint from PaymentRequestPayload JSON`() {
        val payload = """{"id":"abc","mint":"https://mint.example.com","unit":"sat","proofs":[]}"""

        assertEquals("https://mint.example.com", CashuPaymentHelper.extractMintUrl(payload))
        assertNull(CashuPaymentHelper.extractMintUrl(""))
        assertNull(CashuPaymentHelper.extractMintUrl(null))
        assertNull(CashuPaymentHelper.extractMintUrl("not-a-token"))
    }

}
