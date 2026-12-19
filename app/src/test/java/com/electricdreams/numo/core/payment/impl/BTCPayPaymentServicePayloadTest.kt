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
}
