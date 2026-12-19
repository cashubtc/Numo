package com.electricdreams.numo.core.payment.impl

import com.electricdreams.numo.core.payment.BTCPayConfig
import com.electricdreams.numo.core.wallet.WalletResult
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
    fun `redeemPaymentRequestPayload posts to explicit postUrl and preserves existing id`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))

        val customUrl = server.url("/custom/cashu/pay-invoice-pr").toString()
        val payload = """{"id":"payer-id","mint":"https://mint.example.com","unit":"sat","proofs":[]}"""
        val result = service.redeemPaymentRequestPayload(payload, postUrl = customUrl, requestId = "fallback-id")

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
        assertTrue(fallback.path!!.startsWith("/cashu/pay-invoice?"))
        assertTrue(fallback.path!!.contains("token=cashuBo2F0gaJhaUg0"))
        assertTrue(fallback.path!!.contains("invoiceId=inv-7"))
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
