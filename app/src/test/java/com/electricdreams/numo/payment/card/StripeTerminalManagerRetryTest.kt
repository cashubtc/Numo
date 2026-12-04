package com.electricdreams.numo.payment.card

import com.electricdreams.numo.payment.card.StripeTerminalManager.CardPaymentException
import com.electricdreams.numo.payment.card.StripeTerminalManager.CardPaymentReference
import com.electricdreams.numo.payment.card.StripeTerminalManager.FailureReason
import com.electricdreams.numo.payment.card.StripeTerminalManager.PreviousPaymentOutcome
import com.electricdreams.numo.payment.card.StripeTerminalManager.RetryStep
import com.stripe.stripeterminal.external.models.PaymentIntent
import com.stripe.stripeterminal.external.models.PaymentIntentStatus
import com.stripe.stripeterminal.external.models.TerminalErrorCode
import com.stripe.stripeterminal.external.models.TerminalException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StripeTerminalManagerRetryTest {

    @Test
    fun `retry of an already charged intent records it instead of charging again`() {
        assertEquals(RetryStep.ALREADY_PAID, StripeTerminalManager.retryStepFor(PaymentIntentStatus.SUCCEEDED))
    }

    @Test
    fun `retry after a failed or unconfirmed intent never reuses it`() {
        assertEquals(
            RetryStep.REPLACE,
            StripeTerminalManager.retryStepFor(PaymentIntentStatus.REQUIRES_PAYMENT_METHOD),
        )
        assertEquals(
            RetryStep.REPLACE,
            StripeTerminalManager.retryStepFor(PaymentIntentStatus.REQUIRES_CONFIRMATION),
        )
    }

    @Test
    fun `retry of a cancelled intent starts a new one`() {
        assertEquals(RetryStep.NEW_INTENT, StripeTerminalManager.retryStepFor(PaymentIntentStatus.CANCELED))
    }

    @Test
    fun `retry refuses to charge while processing or when the outcome is unclear`() {
        listOf(
            PaymentIntentStatus.PROCESSING,
            PaymentIntentStatus.REQUIRES_CAPTURE,
            PaymentIntentStatus.REQUIRES_ACTION,
            PaymentIntentStatus.REQUIRES_REAUTHORIZATION,
            null,
        ).forEach { status ->
            assertEquals("status=$status", RetryStep.UNRESOLVED, StripeTerminalManager.retryStepFor(status))
        }
    }

    @Test
    fun `confirmation, status retrieval, and collected-intent cancel failures require review`() {
        assertEquals(true, StripeTerminalManager.isUnresolvedFailure(true, false))
        assertEquals(true, StripeTerminalManager.isUnresolvedFailure(false, true))
        assertEquals(
            true,
            StripeTerminalManager.isUnresolvedFailure(false, false, cancellingCollectedIntent = true),
        )
    }

    @Test
    fun `collection failures and definitive declines are not unresolved`() {
        assertEquals(false, StripeTerminalManager.isUnresolvedFailure(false, false))
        assertEquals(
            false,
            StripeTerminalManager.isUnresolvedFailure(
                confirmationStarted = true,
                retrievalPending = false,
                errorCode = TerminalErrorCode.DECLINED_BY_STRIPE_API,
            ),
        )
        assertEquals(
            false,
            StripeTerminalManager.isUnresolvedFailure(
                confirmationStarted = true,
                retrievalPending = false,
                errorCode = TerminalErrorCode.DECLINED_BY_READER,
            ),
        )
    }

    @Test
    fun `amount below Stripe's minimum is reported as a setup problem`() {
        assertEquals(
            FailureReason.AMOUNT_TOO_SMALL,
            StripeTerminalManager.failureReasonFor("amount_too_small", "amount"),
        )
    }

    @Test
    fun `currency the account cannot charge is reported as a setup problem`() {
        assertEquals(
            FailureReason.CURRENCY_NOT_SUPPORTED,
            StripeTerminalManager.failureReasonFor(null, "currency"),
        )
        assertEquals(
            FailureReason.CURRENCY_NOT_SUPPORTED,
            StripeTerminalManager.failureReasonFor("payment_method_currency_mismatch", null),
        )
    }

    @Test
    fun `location in a country the account cannot charge from is reported as a setup problem`() {
        assertEquals(
            FailureReason.LOCATION_NOT_SUPPORTED,
            StripeTerminalManager.failureReasonFor(
                "terminal_reader_invalid_location_for_payment",
                null,
            ),
        )
    }

    @Test
    fun `other Stripe errors stay retryable`() {
        assertEquals(FailureReason.OTHER, StripeTerminalManager.failureReasonFor("card_declined", null))
        assertEquals(FailureReason.OTHER, StripeTerminalManager.failureReasonFor(null, null))
    }

    @Test
    fun `checking a succeeded previous intent returns Paid without cancelling or clearing`() = runTest {
        val paid = fakeIntent("pi_paid", PaymentIntentStatus.SUCCEEDED, amount = 1_250L, currency = "usd")
        var cancelled = false
        var cleared = false

        val outcome = StripeTerminalManager.resolvePreviousPayment(
            previous = CardPaymentReference("pi_paid", "pi_paid_secret"),
            retrieve = { paid },
            isReaderConnected = { false },
            connectReader = null,
            cancel = { cancelled = true; it },
            onPaymentIntentCleared = { cleared = true },
        )

        assertTrue(outcome is PreviousPaymentOutcome.Paid)
        assertSame(paid, (outcome as PreviousPaymentOutcome.Paid).paymentIntent)
        assertFalse(cancelled)
        assertFalse(cleared)
    }

    @Test
    fun `checking a processing previous intent refuses to charge and preserves it`() = runTest {
        val processing = fakeIntent("pi_proc", PaymentIntentStatus.PROCESSING)
        var cancelled = false
        var cleared = false

        val outcome = StripeTerminalManager.resolvePreviousPayment(
            previous = CardPaymentReference("pi_proc", "pi_proc_secret"),
            retrieve = { processing },
            isReaderConnected = { true },
            connectReader = null,
            cancel = { cancelled = true; it },
            onPaymentIntentCleared = { cleared = true },
        )

        assertTrue(outcome is PreviousPaymentOutcome.Processing)
        assertSame(processing, (outcome as PreviousPaymentOutcome.Processing).paymentIntent)
        assertFalse(cancelled)
        assertFalse(cleared)
    }

    @Test
    fun `checking a failed previous intent cancels when connected and discards it`() = runTest {
        val failed = fakeIntent("pi_failed", PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
        val cancelledIds = mutableListOf<String?>()
        var cleared = false

        val outcome = StripeTerminalManager.resolvePreviousPayment(
            previous = CardPaymentReference("pi_failed", "pi_failed_secret"),
            retrieve = { failed },
            isReaderConnected = { true },
            connectReader = null,
            cancel = { cancelledIds += it.id; it },
            onPaymentIntentCleared = { cleared = true },
        )

        assertSame(PreviousPaymentOutcome.FailedAndDiscarded, outcome)
        assertEquals(listOf("pi_failed"), cancelledIds)
        assertTrue(cleared)
    }

    @Test
    fun `checking an uncharged previous intent still discards it when reader is offline or cancel fails`() = runTest {
        val failed = fakeIntent("pi_failed", PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
        var cleared = false

        val outcome = StripeTerminalManager.resolvePreviousPayment(
            previous = CardPaymentReference("pi_failed", "pi_failed_secret"),
            retrieve = { failed },
            isReaderConnected = { true },
            connectReader = null,
            cancel = { throw TerminalException(TerminalErrorCode.STRIPE_API_CONNECTION_ERROR, "offline") },
            onPaymentIntentCleared = { cleared = true },
        )

        assertSame(PreviousPaymentOutcome.FailedAndDiscarded, outcome)
        assertTrue(cleared)
    }

    @Test
    fun `checking an unconfirmed collected intent connects reader and cancels before discarding`() = runTest {
        val unconfirmed = fakeIntent("pi_unconf", PaymentIntentStatus.REQUIRES_CONFIRMATION)
        var connected = false
        var cancelled = false
        var cleared = false

        val outcome = StripeTerminalManager.resolvePreviousPayment(
            previous = CardPaymentReference("pi_unconf", "pi_unconf_secret"),
            retrieve = { unconfirmed },
            isReaderConnected = { connected },
            connectReader = { connected = true },
            cancel = { cancelled = true; it },
            onPaymentIntentCleared = { cleared = true },
        )

        assertSame(PreviousPaymentOutcome.FailedAndDiscarded, outcome)
        assertTrue(connected)
        assertTrue(cancelled)
        assertTrue(cleared)
    }

    @Test
    fun `failing to cancel an unconfirmed collected intent keeps it unresolved`() = runTest {
        val unconfirmed = fakeIntent("pi_unconf", PaymentIntentStatus.REQUIRES_CONFIRMATION)
        var cleared = false

        try {
            StripeTerminalManager.resolvePreviousPayment(
                previous = CardPaymentReference("pi_unconf", "pi_unconf_secret"),
                retrieve = { unconfirmed },
                isReaderConnected = { true },
                connectReader = null,
                cancel = { throw TerminalException(TerminalErrorCode.STRIPE_API_ERROR, "already processing") },
                onPaymentIntentCleared = { cleared = true },
            )
            fail("Expected unresolved CardPaymentException")
        } catch (e: CardPaymentException) {
            assertTrue(e.isUnresolved)
            assertFalse(cleared)
        }
    }

    @Test
    fun `reopened charge never reuses a previous failed intent and creates a fresh one`() = runTest {
        val oldFailed = fakeIntent("pi_old", PaymentIntentStatus.REQUIRES_PAYMENT_METHOD, amount = 43_510L, currency = "huf")
        val freshCreated = fakeIntent("pi_new", PaymentIntentStatus.REQUIRES_PAYMENT_METHOD, amount = 118L, currency = "eur")
        val freshCollected = fakeIntent("pi_new", PaymentIntentStatus.REQUIRES_CONFIRMATION, amount = 118L, currency = "eur")
        val freshSucceeded = fakeIntent("pi_new", PaymentIntentStatus.SUCCEEDED, amount = 118L, currency = "eur")
        val events = mutableListOf<String>()

        val result = StripeTerminalManager.runCardPaymentAttempt(
            previous = CardPaymentReference("pi_old", "pi_old_secret"),
            retrieve = { events += "retrieve:$it"; oldFailed },
            isReaderConnected = { true },
            connectReader = null,
            cancel = { events += "cancel:${it.id}"; it },
            create = { events += "create"; freshCreated },
            collect = { events += "collect:${it.id}"; freshCollected },
            confirm = { events += "confirm:${it.id}"; freshSucceeded },
            onPaymentIntent = { events += "persist:${it.id}" },
            onPaymentIntentCleared = { events += "clear" },
            onCollectionStarting = { events += "collectionStarting" },
            onCharging = { events += "charging" },
        )

        assertSame(freshSucceeded, result)
        assertEquals(
            listOf(
                "retrieve:pi_old_secret",
                "cancel:pi_old",
                "clear",
                "create",
                "persist:pi_new",
                "collectionStarting",
                "collect:pi_new",
                "charging",
                "confirm:pi_new",
            ),
            events,
        )
    }

    @Test
    fun `reopened charge returns paid previous intent without charging again`() = runTest {
        val paid = fakeIntent("pi_paid", PaymentIntentStatus.SUCCEEDED, amount = 1_250L, currency = "usd")
        var created = false
        var collected = false

        val result = StripeTerminalManager.runCardPaymentAttempt(
            previous = CardPaymentReference("pi_paid", "pi_paid_secret"),
            retrieve = { paid },
            isReaderConnected = { true },
            connectReader = null,
            cancel = { error("Should not cancel succeeded intent") },
            create = { created = true; error("Should not create new intent") },
            collect = { collected = true; error("Should not collect again") },
            confirm = { error("Should not confirm again") },
            onPaymentIntent = {},
            onPaymentIntentCleared = { error("Should not clear succeeded intent") },
            onCollectionStarting = {},
            onCharging = {},
        )

        assertSame(paid, result)
        assertFalse(created)
        assertFalse(collected)
    }

    @Test
    fun `reopened charge refuses to charge again when previous intent is still processing`() = runTest {
        val processing = fakeIntent("pi_proc", PaymentIntentStatus.PROCESSING)
        var created = false
        var cleared = false

        try {
            StripeTerminalManager.runCardPaymentAttempt(
                previous = CardPaymentReference("pi_proc", "pi_proc_secret"),
                retrieve = { processing },
                isReaderConnected = { true },
                connectReader = null,
                cancel = { error("Should not cancel processing intent") },
                create = { created = true; error("Should not create new intent") },
                collect = { error("Should not collect") },
                confirm = { error("Should not confirm") },
                onPaymentIntent = {},
                onPaymentIntentCleared = { cleared = true },
                onCollectionStarting = {},
                onCharging = {},
            )
            fail("Expected unresolved CardPaymentException")
        } catch (e: CardPaymentException) {
            assertTrue(e.isUnresolved)
            assertSame(processing, e.paymentIntent)
            assertFalse(created)
            assertFalse(cleared)
        }
    }

    @Test
    fun `cancelled tap attempt cancels and clears the PaymentIntent`() = runTest {
        val created = fakeIntent("pi_cancel", PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
        val cancelledIds = mutableListOf<String?>()
        var cleared = false

        try {
            StripeTerminalManager.runCardPaymentAttempt(
                previous = null,
                retrieve = { error("No previous intent") },
                isReaderConnected = { true },
                connectReader = null,
                cancel = { cancelledIds += it.id; it },
                create = { created },
                collect = { throw TerminalException(TerminalErrorCode.CANCELED_BY_READER, "cancelled") },
                confirm = { error("Should not confirm") },
                onPaymentIntent = {},
                onPaymentIntentCleared = { cleared = true },
                onCollectionStarting = {},
                onCharging = {},
            )
            fail("Expected cancellation CardPaymentException")
        } catch (e: CardPaymentException) {
            assertTrue(e.isCancellation)
            assertFalse(e.isUnresolved)
            assertEquals(listOf("pi_cancel"), cancelledIds)
            assertTrue(cleared)
        }
    }

    @Test
    fun `declined card charge cancels and clears the PaymentIntent`() = runTest {
        val created = fakeIntent("pi_decline", PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
        val collected = fakeIntent("pi_decline", PaymentIntentStatus.REQUIRES_CONFIRMATION)
        val cancelledIds = mutableListOf<String?>()
        var cleared = false

        try {
            StripeTerminalManager.runCardPaymentAttempt(
                previous = null,
                retrieve = { error("No previous intent") },
                isReaderConnected = { true },
                connectReader = null,
                cancel = { cancelledIds += it.id; it },
                create = { created },
                collect = { collected },
                confirm = { throw TerminalException(TerminalErrorCode.DECLINED_BY_STRIPE_API, "card declined") },
                onPaymentIntent = {},
                onPaymentIntentCleared = { cleared = true },
                onCollectionStarting = {},
                onCharging = {},
            )
            fail("Expected declined CardPaymentException")
        } catch (e: CardPaymentException) {
            assertFalse(e.isCancellation)
            assertFalse(e.isUnresolved)
            assertEquals(listOf("pi_decline"), cancelledIds)
            assertTrue(cleared)
        }
    }

    @Test
    fun `network timeout during confirmation preserves the PaymentIntent for review`() = runTest {
        val created = fakeIntent("pi_timeout", PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
        val collected = fakeIntent("pi_timeout", PaymentIntentStatus.REQUIRES_CONFIRMATION)
        var cancelled = false
        var cleared = false

        try {
            StripeTerminalManager.runCardPaymentAttempt(
                previous = null,
                retrieve = { error("No previous intent") },
                isReaderConnected = { true },
                connectReader = null,
                cancel = { cancelled = true; it },
                create = { created },
                collect = { collected },
                confirm = { throw TerminalException(TerminalErrorCode.REQUEST_TIMED_OUT, "timed out") },
                onPaymentIntent = {},
                onPaymentIntentCleared = { cleared = true },
                onCollectionStarting = {},
                onCharging = {},
            )
            fail("Expected unresolved CardPaymentException")
        } catch (e: CardPaymentException) {
            assertTrue(e.isUnresolved)
            assertFalse(cancelled)
            assertFalse(cleared)
        }
    }

    @Test
    fun `processing confirmation response preserves the PaymentIntent and refuses to charge again`() = runTest {
        val created = fakeIntent("pi_proc", PaymentIntentStatus.REQUIRES_PAYMENT_METHOD)
        val collected = fakeIntent("pi_proc", PaymentIntentStatus.REQUIRES_CONFIRMATION)
        val processing = fakeIntent("pi_proc", PaymentIntentStatus.PROCESSING)
        var cancelled = false
        var cleared = false

        try {
            StripeTerminalManager.runCardPaymentAttempt(
                previous = null,
                retrieve = { error("No previous intent") },
                isReaderConnected = { true },
                connectReader = null,
                cancel = { cancelled = true; it },
                create = { created },
                collect = { collected },
                confirm = { processing },
                onPaymentIntent = {},
                onPaymentIntentCleared = { cleared = true },
                onCollectionStarting = {},
                onCharging = {},
            )
            fail("Expected unresolved CardPaymentException")
        } catch (e: CardPaymentException) {
            assertTrue(e.isUnresolved)
            assertSame(processing, e.paymentIntent)
            assertFalse(cancelled)
            assertFalse(cleared)
        }
    }

    private fun fakeIntent(
        id: String,
        status: PaymentIntentStatus?,
        amount: Long = 1_250L,
        currency: String? = "usd",
    ): PaymentIntent = mock<PaymentIntent>().also {
        whenever(it.id).thenReturn(id)
        whenever(it.status).thenReturn(status)
        whenever(it.amount).thenReturn(amount)
        whenever(it.currency).thenReturn(currency)
        whenever(it.clientSecret).thenReturn("${id}_secret")
    }
}
