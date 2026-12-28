package com.electricdreams.numo.core.payment.impl

import com.electricdreams.numo.core.payment.BTCPayConfig
import com.electricdreams.numo.core.payment.PaymentState
import com.electricdreams.numo.core.wallet.WalletError
import com.electricdreams.numo.core.wallet.WalletResult
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class BTCPayPaymentServicePayloadTest {

    private lateinit var server: MockWebServer
    private lateinit var service: BTCPayPaymentService

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        service = BTCPayPaymentService(
            BTCPayConfig(
                serverUrl = server.url("/").toString().trimEnd('/'),
                apiKey = "test-api-key",
                storeId = "store-1",
            ),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `redeemPaymentRequestPayload posts sanitized JSON to default endpoint and injects missing id`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

        val payload = """{"id":null,"memo":null,"mint":"https://mint.example.com","unit":"sat","proofs":[{"amount":"21","id":"009a","secret":"s","C":"02aa"}]}"""
        val result = service.redeemPaymentRequestPayload(payload, postUrl = null, requestId = "inv-123")

        assertTrue(result is WalletResult.Success)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/cashu/pay-invoice-pr", recorded.path)
        assertEquals("token test-api-key", recorded.getHeader("Authorization"))

        val sentJson = JSONObject(recorded.body.readUtf8())
        assertEquals("inv-123", sentJson.getString("id"))
        assertFalse(sentJson.has("memo"))
        assertEquals("https://mint.example.com", sentJson.getString("mint"))
        assertEquals(21L, sentJson.getJSONArray("proofs").getJSONObject(0).getLong("amount"))
    }

    @Test
    fun `redeemPaymentRequestPayload posts to explicit postUrl and preserves matching id`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

        val customUrl = server.url("/custom/cashu/pay-invoice-pr").toString()
        val payload = """{"id":"payer-id","mint":"https://mint.example.com","unit":"sat","proofs":[]}"""
        val result = service.redeemPaymentRequestPayload(payload, postUrl = customUrl, requestId = "payer-id")

        assertTrue(result is WalletResult.Success)
        val recorded = server.takeRequest()
        assertEquals("/custom/cashu/pay-invoice-pr", recorded.path)
        val sentJson = JSONObject(recorded.body.readUtf8())
        assertEquals("payer-id", sentJson.getString("id"))
    }

    @Test
    fun `redeemPaymentRequestPayload posts PR 506 token payload and strips null id`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

        val payload = """{"id":null,"token":"cashuBo2F0gaJhaUg0"}"""
        val result = service.redeemPaymentRequestPayload(
            payloadJson = payload,
            postUrl = null,
            requestId = "inv-456",
            invoiceId = "inv-456",
        )

        assertTrue(result is WalletResult.Success)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/cashu/pay-invoice-pr", recorded.path)
        val sentJson = JSONObject(recorded.body.readUtf8())
        assertEquals("inv-456", sentJson.getString("id"))
        assertEquals("cashuBo2F0gaJhaUg0", sentJson.getString("token"))
        assertFalse(sentJson.has("mint"))
    }

    @Test
    fun `redeemPaymentRequestPayload falls back to pay-invoice when older BTCPay rejects token payload`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"missing proofs"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

        val payload = """{"id":"req-7","token":"cashuBo2F0gaJhaUg0"}"""
        val result = service.redeemPaymentRequestPayload(
            payloadJson = payload,
            postUrl = null,
            requestId = "req-7",
            invoiceId = "inv-7",
        )

        assertTrue(result is WalletResult.Success)
        assertEquals(2, server.requestCount)
        val first = server.takeRequest()
        assertEquals("/cashu/pay-invoice-pr", first.path)
        val fallback = server.takeRequest()
        val fallbackPath = requireNotNull(fallback.path)
        assertTrue(fallbackPath.startsWith("/cashu/pay-invoice?"))
        assertTrue(fallbackPath.contains("token=cashuBo2F0gaJhaUg0"))
        assertTrue(fallbackPath.contains("invoiceId=inv-7"))
    }

    @Test
    fun `redeemPaymentRequestPayload falls back to pay-invoice on 422 schema validation rejection`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(422)
                .setBody("""{"errors":{"Proofs":["The Proofs field is required."],"Mint":["The Mint field is required."]}}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

        val payload = """{"id":"req-8","token":"cashuBo2F0gaJhaUg0"}"""
        val result = service.redeemPaymentRequestPayload(
            payloadJson = payload,
            postUrl = null,
            requestId = "req-8",
            invoiceId = "inv-8",
        )

        assertTrue(result is WalletResult.Success)
        assertEquals(2, server.requestCount)
        assertEquals("/cashu/pay-invoice-pr", server.takeRequest().path)
        assertTrue(requireNotNull(server.takeRequest().path).startsWith("/cashu/pay-invoice?"))
    }

    @Test
    fun `redeemPaymentRequestPayload does not retry legacy endpoint on non-format 4xx rejection`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"Token already spent"}"""))

        val payload = """{"id":"req-9","token":"cashuBo2F0gaJhaUg0"}"""
        val result = service.redeemPaymentRequestPayload(
            payloadJson = payload,
            postUrl = null,
            requestId = "req-9",
            invoiceId = "inv-9",
        )

        assertTrue(result is WalletResult.Failure)
        assertEquals(1, server.requestCount)
        assertEquals("/cashu/pay-invoice-pr", server.takeRequest().path)
    }

    @Test
    fun `redeemPaymentRequestPayload does not retry on 5xx, checks invoice status, and leaves pending`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("Service Unavailable"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"Processing"}"""))

        val payload = """{"id":"req-503","token":"cashuBo2F0gaJhaUg0"}"""
        val result = service.redeemPaymentRequestPayload(
            payloadJson = payload,
            postUrl = null,
            requestId = "req-503",
            invoiceId = "inv-503",
        )

        assertTrue(result is WalletResult.Success)
        assertEquals(PaymentState.PENDING, (result as WalletResult.Success).value.paymentState)
        assertEquals(2, server.requestCount)
        val first = server.takeRequest()
        assertEquals("POST", first.method)
        assertEquals("/cashu/pay-invoice-pr", first.path)
        val second = server.takeRequest()
        assertEquals("GET", second.method)
        assertEquals("/api/v1/stores/store-1/invoices/inv-503", second.path)
    }

    @Test
    fun `redeemPaymentRequestPayload confirms PAID on status check after 5xx without second submission`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("Internal Server Error"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"Settled"}"""))

        val payload = """{"id":"req-500","token":"cashuBo2F0gaJhaUg0"}"""
        val result = service.redeemPaymentRequestPayload(
            payloadJson = payload,
            postUrl = null,
            requestId = "req-500",
            invoiceId = "inv-500",
        )

        assertTrue(result is WalletResult.Success)
        assertEquals(PaymentState.PAID, (result as WalletResult.Success).value.paymentState)
        assertEquals(2, server.requestCount)
        assertEquals("/cashu/pay-invoice-pr", server.takeRequest().path)
        assertEquals("/api/v1/stores/store-1/invoices/inv-500", server.takeRequest().path)
    }

    @Test
    fun `redeemPaymentRequestPayload leaves payment pending when status check after 5xx also fails`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(502).setBody("Bad Gateway"))
        server.enqueue(MockResponse().setResponseCode(502).setBody("Bad Gateway"))

        val payload = """{"id":"req-502","token":"cashuBo2F0gaJhaUg0"}"""
        val result = service.redeemPaymentRequestPayload(
            payloadJson = payload,
            postUrl = null,
            requestId = "req-502",
            invoiceId = "inv-502",
        )

        assertTrue(result is WalletResult.Success)
        assertEquals(PaymentState.PENDING, (result as WalletResult.Success).value.paymentState)
        assertEquals(2, server.requestCount)
        assertEquals("/cashu/pay-invoice-pr", server.takeRequest().path)
        assertEquals("/api/v1/stores/store-1/invoices/inv-502", server.takeRequest().path)
    }

    @Test
    fun `redeemPaymentRequestPayload does not retry on timeout, checks invoice status, and leaves pending`() = runBlocking {
        val fastTimeoutClient = OkHttpClient.Builder()
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(200, TimeUnit.MILLISECONDS)
            .writeTimeout(500, TimeUnit.MILLISECONDS)
            .build()
        val fastService = BTCPayPaymentService(
            BTCPayConfig(
                serverUrl = server.url("/").toString().trimEnd('/'),
                apiKey = "test-api-key",
                storeId = "store-1",
            ),
            client = fastTimeoutClient,
        )

        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"New"}"""))

        val payload = """{"id":"req-timeout","token":"cashuBo2F0gaJhaUg0"}"""
        val result = fastService.redeemPaymentRequestPayload(
            payloadJson = payload,
            postUrl = null,
            requestId = "req-timeout",
            invoiceId = "inv-timeout",
        )

        assertTrue(result is WalletResult.Success)
        assertEquals(PaymentState.PENDING, (result as WalletResult.Success).value.paymentState)
        assertEquals(2, server.requestCount)
        val first = server.takeRequest()
        assertEquals("POST", first.method)
        assertEquals("/cashu/pay-invoice-pr", first.path)
        val second = server.takeRequest()
        assertEquals("GET", second.method)
        assertEquals("/api/v1/stores/store-1/invoices/inv-timeout", second.path)
    }

    @Test
    fun `redeemPaymentRequestPayload rejects conflicting supplied id before forwarding`() = runBlocking {
        val tokenPayload = """{"id":"wrong-id","token":"cashuBo2F0gaJhaUg0"}"""
        val tokenResult = service.redeemPaymentRequestPayload(
            payloadJson = tokenPayload,
            postUrl = null,
            requestId = "expected-id",
            invoiceId = "inv-1",
        )
        assertTrue(tokenResult is WalletResult.Failure)
        assertTrue((tokenResult as WalletResult.Failure).error is WalletError.InvalidToken)

        val legacyPayload = """{"id":"wrong-id","mint":"https://mint.example.com","unit":"sat","proofs":[]}"""
        val legacyResult = service.redeemPaymentRequestPayload(
            payloadJson = legacyPayload,
            postUrl = null,
            requestId = "expected-id",
            invoiceId = "inv-1",
        )
        assertTrue(legacyResult is WalletResult.Failure)
        assertTrue((legacyResult as WalletResult.Failure).error is WalletError.InvalidToken)

        assertEquals(0, server.requestCount)
    }

    @Test
    fun `redeemPaymentRequestPayload accepts omitted id and injects active request id`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

        val payload = """{"token":"cashuBo2F0gaJhaUg0"}"""
        val result = service.redeemPaymentRequestPayload(
            payloadJson = payload,
            postUrl = null,
            requestId = "expected-id",
            invoiceId = "inv-2",
        )

        assertTrue(result is WalletResult.Success)
        assertEquals(1, server.requestCount)
        val sentJson = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("expected-id", sentJson.getString("id"))
    }

    @Test
    fun `redeemPaymentRequestPayload rejects mixed token and legacy fields without making HTTP request`() = runBlocking {
        val mixed = """{"id":"req-1","token":"cashuBo2F0gaJhaUg0","mint":"https://mint.example.com"}"""
        val result = service.redeemPaymentRequestPayload(
            payloadJson = mixed,
            postUrl = null,
            requestId = "req-1",
            invoiceId = "inv-1",
        )

        assertTrue(result is WalletResult.Failure)
        assertEquals(0, server.requestCount)
    }
}
