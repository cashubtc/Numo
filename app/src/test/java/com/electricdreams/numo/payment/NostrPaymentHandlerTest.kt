package com.electricdreams.numo.payment

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.ndef.CashuPaymentHelper
import com.electricdreams.numo.nostr.NostrPaymentListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockConstruction
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NostrPaymentHandlerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val events = mutableListOf<String>()
    private val callback = object : NostrPaymentHandler.Callback {
        override fun onPaymentRequestReady(paymentRequest: String) = Unit
        override fun onTokenReceived(token: String) = Unit
        override fun onPaymentFailure(message: String) { events += "failed: $message" }
        override fun onPaymentUnconfirmed() { events += "unconfirmed" }
        override fun onError(message: String) { events += "error: $message" }
    }

    @Test
    fun `a payment over nostr belongs to its sale, new or resumed`() {
        val requests = mutableListOf<String?>()
        val sales = listenerArguments { handler ->
            handler.start(100, "new-sale", callback)
            requests += handler.paymentRequestBech32
            handler.resume(100, "resumed-sale", requireNotNull(handler.currentSecretHex), "nprofile", callback)
            requests += handler.paymentRequestBech32
        }.map { it.takeLast(2) }

        assertEquals(listOf("new-sale", "resumed-sale").zip(requests) { sale, request -> listOf(sale, request) }, sales)
        assertTrue(requests.none { it.isNullOrEmpty() })
    }

    @Test
    fun `ecash that may be gone is reported as unconfirmed, not as a failure to pay again`() {
        val arguments = listenerArguments { it.start(100, "sale", callback) }.single()
        val listener = arguments.filterIsInstance<NostrPaymentListener.ErrorHandler>().single()

        listener.onPaymentFailure("Refused", CashuPaymentHelper.RedemptionException("Refused"))
        listener.onPaymentFailure("Timed out", CashuPaymentHelper.PaymentUnconfirmedException("Timed out"))

        assertEquals(listOf("failed: Refused", "unconfirmed"), events)
    }

    private fun listenerArguments(use: (NostrPaymentHandler) -> Unit): List<List<Any?>> {
        val arguments = mutableListOf<List<Any?>>()
        mockConstruction(NostrPaymentListener::class.java) { _, construction ->
            arguments += construction.arguments()
        }.use { use(NostrPaymentHandler(context, listOf("https://our.mint"), "sat")) }
        return arguments
    }
}
