package com.electricdreams.numo.feature.history

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.electricdreams.numo.PaymentRequestActivity
import com.electricdreams.numo.R
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryJson
import com.electricdreams.numo.core.network.ConnectivityMonitor
import com.electricdreams.numo.ui.adapter.PaymentsHistoryAdapter
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class PaymentsHistoryActivityTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        // Clear history before each test
        val prefs = context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        // Force synchronous coroutines for testing
        PaymentsHistoryActivity.ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
    }

    @Test
    fun `addPendingPayment creates pending entry`() {
        val paymentId = PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 1_000L,
            entryUnit = "sat",
            enteredAmount = 1_000L,
            bitcoinPrice = 50_000.0,
            paymentRequest = "lnbc1...",
            formattedAmount = "₿0.00001000",
        )

        val history = PaymentsHistoryActivity.getPaymentHistory(context)
        assertEquals(1, history.size)
        val entry = history.first()

        assertEquals(paymentId, entry.id)
        assertTrue(entry.isPending())
        assertEquals(1_000L, entry.amount)
        assertEquals("sat", entry.getEntryUnit())
        assertEquals(50_000.0, entry.bitcoinPrice!!, 0.0001)
    }

    @Test
    fun `completePendingPayment marks entry completed and sets token`() {
        val paymentId = PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 500L,
            entryUnit = "sat",
            enteredAmount = 500L,
            bitcoinPrice = null,
            paymentRequest = null,
            formattedAmount = null,
        )

        val token = "cashuA.token.example"
        val mintUrl = "https://mint.example.com"

        PaymentsHistoryActivity.completePendingPayment(
            context = context,
            paymentId = paymentId,
            token = token,
            paymentType = PaymentHistoryEntry.TYPE_CASHU,
            mintUrl = mintUrl,
        )

        val history = PaymentsHistoryActivity.getPaymentHistory(context)
        assertEquals(1, history.size)
        val entry = history.first()

        assertFalse(entry.isPending())
        assertTrue(entry.isCompleted())
        assertEquals(token, entry.token)
        assertEquals(mintUrl, entry.mintUrl)
    }

    @Test
    fun `card attempt and exact charge survive history updates and completion`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context, 1_000L, "sat", 1_000L, 50_000.0, null, "1,000 sat",
        )

        assertTrue(
            PaymentsHistoryActivity.updatePendingWithCardPaymentAttempt(
                context, id, "pi_recover", "pi_recover_secret_test",
            )
        )
        PaymentsHistoryActivity.updatePendingWithLightningInfo(
            context, id, "lnbc1unused", "ln-quote", "https://mint.example",
        )
        PaymentsHistoryActivity.updatePendingWithNostrInfo(context, id, "nprofile", "secret")

        val restored = PaymentsHistoryActivity.getPaymentEntryById(context, id)
        assertEquals("pi_recover", restored?.cardPaymentIntentId)
        assertEquals("pi_recover_secret_test", restored?.cardPaymentClientSecret)

        PaymentsHistoryActivity.completePendingPayment(
            context = context,
            paymentId = id,
            token = "",
            paymentType = PaymentHistoryEntry.TYPE_CARD,
            mintUrl = null,
            paymentRequest = "pi_recover",
            cardAmountMinorUnits = 1_250,
            cardCurrency = "usd",
        )

        val completed = PaymentsHistoryActivity.getPaymentEntryById(context, id)
        assertEquals("pi_recover", completed?.getPaymentReference())
        assertEquals(1_250L, completed?.cardAmountMinorUnits)
        assertEquals("usd", completed?.cardCurrency)
    }

    @Test
    fun `legacy arkoor request migrates into independent quote fields`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context, 1_000L, "sat", 1_000L, null, null, "1,000 sats",
        )
        PaymentsHistoryActivity.updatePendingWithLightningInfo(
            context, id, "ark1address", "ark-quote", "http://127.0.0.1:3339",
            paymentType = PaymentHistoryEntry.TYPE_ARKOOR,
        )
        val entry = PaymentsHistoryActivity.getPaymentHistory(context).single()
        assertNull(entry.paymentType)
        assertEquals("ark1address", entry.arkoorAddress)
        assertEquals("ark-quote", entry.arkoorQuoteId)
        assertEquals("http://127.0.0.1:3339", entry.arkoorMintUrl)
        assertNull(entry.lightningInvoice)
        assertNull(entry.lightningQuoteId)
        assertTrue(entry.isPending())
    }

    @Test
    fun `both quote callback orders preserve independent requests through completion`() {
        for (arkoorFirst in listOf(true, false)) {
            val id = PaymentsHistoryActivity.addPendingPayment(
                context, 1_000L, "sat", 1_000L, null, null, "1,000 sats",
            )
            val saveArk = {
                PaymentsHistoryActivity.updatePendingWithArkoorInfo(
                    context, id, "ark1address", "ark-quote", "https://mint.example",
                )
            }
            val saveLightning = {
                PaymentsHistoryActivity.updatePendingWithLightningInfo(
                    context, id, "lnbc1invoice", "ln-quote", "https://mint.example",
                )
            }
            if (arkoorFirst) { saveArk(); saveLightning() } else { saveLightning(); saveArk() }
            PaymentsHistoryActivity.updatePendingWithNostrInfo(context, id, "nprofile", "secret")
            val pending = PaymentsHistoryActivity.getPaymentEntryById(context, id)
                ?: error("Missing pending checkout")
            assertNull(pending.paymentType)
            assertEquals("ark-quote", pending.arkoorQuoteId)
            assertEquals("ln-quote", pending.lightningQuoteId)
            val intent = com.electricdreams.numo.payment.PaymentIntentFactory
                .createResumePaymentIntent(context, pending)
            assertEquals("ark-quote", intent.getStringExtra("arkoor_quote_id"))
            assertEquals("ln-quote", intent.getStringExtra("lightning_quote_id"))
            assertEquals("lnbc1invoice", intent.getStringExtra("lightning_invoice"))
            PaymentsHistoryActivity.completePendingPayment(
                context, id, "", PaymentHistoryEntry.TYPE_ARKOOR, "https://mint.example",
            )
            val completed = PaymentsHistoryActivity.getPaymentEntryById(context, id)
                ?: error("Missing completed checkout")
            assertTrue(completed.isCompleted())
            assertEquals(PaymentHistoryEntry.TYPE_ARKOOR, completed.paymentType)
            assertEquals("ark1address", completed.arkoorAddress)
            assertEquals("ark-quote", completed.arkoorQuoteId)
            assertEquals("lnbc1invoice", completed.lightningInvoice)
            assertEquals("ln-quote", completed.lightningQuoteId)
            // Late callbacks must not replace the method that completed the checkout.
            PaymentsHistoryActivity.completePendingPayment(
                context, id, "", PaymentHistoryEntry.TYPE_LIGHTNING, "https://mint.example",
            )
            assertEquals(PaymentHistoryEntry.TYPE_ARKOOR,
                PaymentsHistoryActivity.getPaymentEntryById(context, id)?.paymentType)
        }
    }

    @Test
    fun `cancelPendingPayment removes only pending entries`() {
        val id1 = PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 100L,
            entryUnit = "sat",
            enteredAmount = 100L,
            bitcoinPrice = null,
            paymentRequest = null,
            formattedAmount = null,
        )

        val id2 = PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 200L,
            entryUnit = "sat",
            enteredAmount = 200L,
            bitcoinPrice = null,
            paymentRequest = null,
            formattedAmount = null,
        )

        // Complete first payment so it should NOT be removed
        PaymentsHistoryActivity.completePendingPayment(
            context = context,
            paymentId = id1,
            token = "token1",
            paymentType = PaymentHistoryEntry.TYPE_CASHU,
            mintUrl = null,
        )

        PaymentsHistoryActivity.cancelPendingPayment(context, id2)

        val history = PaymentsHistoryActivity.getPaymentHistory(context)
        assertEquals(1, history.size)
        val remaining = history.first()
        assertEquals(id1, remaining.id)
        assertFalse(remaining.isPending())
    }

    @Test
    fun `updatePendingWithTipInfo updates amount and tip fields`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 1_000L,
            entryUnit = "sat",
            enteredAmount = 1_000L,
            bitcoinPrice = null,
            paymentRequest = null,
            formattedAmount = null,
        )

        PaymentsHistoryActivity.updatePendingWithTipInfo(
            context = context,
            paymentId = id,
            tipAmountSats = 200L,
            tipPercentage = 20,
            newTotalAmount = 1_200L,
        )

        val history = PaymentsHistoryActivity.getPaymentHistory(context)
        assertEquals(1, history.size)
        val entry = history.first()

        assertEquals(1_200L, entry.amount)
        assertEquals(200L, entry.tipAmountSats)
        assertEquals(20, entry.tipPercentage)
    }

    @Test
    fun `loadHistory shows all transactions by default`() {
        // Add one pending and one completed transaction
        val pendingId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )

        val completedId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 200L, entryUnit = "sat", enteredAmount = 200L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )
        PaymentsHistoryActivity.completePendingPayment(
            context = context, paymentId = completedId, token = "token",
            paymentType = PaymentHistoryEntry.TYPE_CASHU, mintUrl = null
        )

        // Launch the activity
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()
        val activity = controller.get()

        val recyclerView = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
        val adapter = recyclerView.adapter

        // Since all are shown by default, adapter should show both transactions (plus 1 for the month header)
        // Expected size = 3 (1 Header + 2 Transactions)
        assertNotNull("Adapter should not be null", adapter)
        assertEquals(3, adapter!!.itemCount)
    }

    @Test
    fun `loadHistory shows only completed transactions when FILTER_PAID is set`() {
        // Change preference to show only completed transactions
        val prefs = context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE)
        prefs.edit().putInt("filter_state", 1).apply() // 1 = FILTER_PAID

        // Add one pending and one completed transaction
        val pendingId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )

        val completedId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 200L, entryUnit = "sat", enteredAmount = 200L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )
        PaymentsHistoryActivity.completePendingPayment(
            context = context, paymentId = completedId, token = "token",
            paymentType = PaymentHistoryEntry.TYPE_CASHU, mintUrl = null
        )

        // Launch the activity
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()
        val activity = controller.get()

        val recyclerView = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
        val adapter = recyclerView.adapter

        // Expected size = 2 (1 Header + 1 Completed Transaction)
        assertNotNull("Adapter should not be null", adapter)
        assertEquals(2, adapter!!.itemCount)
    }

    @Test
    fun `loadHistory shows only pending transactions when FILTER_PENDING is set`() {
        // Change preference to show only pending transactions
        val prefs = context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE)
        prefs.edit().putInt("filter_state", 2).apply() // 2 = FILTER_PENDING

        // Add one pending and one completed transaction
        val pendingId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )

        val completedId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 200L, entryUnit = "sat", enteredAmount = 200L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )
        PaymentsHistoryActivity.completePendingPayment(
            context = context, paymentId = completedId, token = "token",
            paymentType = PaymentHistoryEntry.TYPE_CASHU, mintUrl = null
        )

        // Launch the activity
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()
        val activity = controller.get()

        val recyclerView = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
        val adapter = recyclerView.adapter

        // Expected size = 2 (1 Header + 1 Pending Transaction)
        assertNotNull("Adapter should not be null", adapter)
        assertEquals(2, adapter!!.itemCount)
    }

    @Test
    fun `loadHistory filters by date correctly`() {
        // Change preference to show all statuses, and filter between start/end dates
        val prefs = context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE)
        prefs.edit().putInt("filter_state", 0).apply() // 0 = FILTER_ALL
        
        // Let's set the date filter to epoch (1970) to ensure we get no recent transactions
        prefs.edit().putLong("filter_date_start", 1000L).apply()
        prefs.edit().putLong("filter_date_end", 2000L).apply()

        // Add transaction for today
        val todayId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )
        
        // Launch the activity
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()
        val activity = controller.get()

        val recyclerView = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
        val adapter = recyclerView.adapter

        // Expected size = 0 transactions matching (only the Header is left, or 0 if no header applies)
        // Wait, adapter always groups. If empty, items.size == 0
        assertNotNull("Adapter should not be null", adapter)
        assertEquals(0, adapter!!.itemCount)
    }

    @Test
    fun `expired payment opens its details`() {
        val paymentId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )
        PaymentsHistoryActivity.markPaymentExpired(context, paymentId)

        // Launch the activity
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()
        val activity = controller.get()

        val recyclerView = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
        val adapter = recyclerView.adapter as PaymentsHistoryAdapter

        val position = 1
        val item = adapter.getItemViewType(position)
        assertEquals(1, item) // 1 = VIEW_TYPE_ITEM

        val holder = adapter.createViewHolder(recyclerView, 1) as PaymentsHistoryAdapter.TransactionViewHolder
        adapter.bindViewHolder(holder, position)

        // Every row opens its details, where an expired payment says so and can be deleted
        holder.mainContent.performClick()

        val started = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
        assertEquals(TransactionDetailActivity::class.java.name, started?.component?.className)
        assertEquals(
            PaymentHistoryEntry.STATUS_EXPIRED,
            started?.getStringExtra(TransactionDetailActivity.EXTRA_TRANSACTION_STATUS),
        )
    }

    @Test
    fun `pending card attempt without bitcoin resume data reopens checkout`() {
        val paymentId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null,
        )
        PaymentsHistoryActivity.updatePendingWithCardPaymentAttempt(
            context, paymentId, "pi_resume", "pi_resume_secret_test",
        )
        val monitor = mock<ConnectivityMonitor>()
        whenever(monitor.isOnlineNow()).thenReturn(true)
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", monitor)
        val activity = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup().get()
        val recyclerView = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
        val adapter = recyclerView.adapter as PaymentsHistoryAdapter
        val holder = adapter.createViewHolder(recyclerView, 1)
            as PaymentsHistoryAdapter.TransactionViewHolder
        adapter.bindViewHolder(holder, 1)

        holder.mainContent.performClick()
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", null)

        val started = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
        assertEquals(
            com.electricdreams.numo.PaymentRequestActivity::class.java.name,
            started?.component?.className,
        )
        assertEquals(
            paymentId,
            started?.getStringExtra(
                com.electricdreams.numo.PaymentRequestActivity.EXTRA_RESUME_PAYMENT_ID,
            ),
        )
    }

    @Test
    fun `completed payment is tappable and shows details`() {
        val paymentId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )
        PaymentsHistoryActivity.completePendingPayment(
            context = context, paymentId = paymentId, token = "token",
            paymentType = PaymentHistoryEntry.TYPE_CASHU, mintUrl = null
        )

        // Launch the activity
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()
        val activity = controller.get()

        val recyclerView = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
        val adapter = recyclerView.adapter as PaymentsHistoryAdapter

        val position = 1

        val holder = adapter.createViewHolder(recyclerView, 1) as PaymentsHistoryAdapter.TransactionViewHolder
        adapter.bindViewHolder(holder, position)

        assertTrue(holder.mainContent.isClickable)

        holder.mainContent.performClick()

        val shadowActivity = org.robolectric.Shadows.shadowOf(activity)
        val nextStartedActivity = shadowActivity.nextStartedActivity
        assertNotNull(nextStartedActivity)
        assertEquals(TransactionDetailActivity::class.java.name, nextStartedActivity.component?.className)
    }

    @Test
    fun `a settled sale is named by what sold, as in Sales, with no badge or sign`() {
        val basket = com.electricdreams.numo.core.model.CheckoutBasket(
            items = listOf(
                com.electricdreams.numo.core.model.CheckoutBasketItem(
                    itemId = "bun", uuid = "bun-uuid", name = "Cinnamon Bun", quantity = 2,
                    priceType = "FIAT", netPriceCents = 425, priceSats = 0, priceCurrency = "USD",
                    vatEnabled = false, vatRate = 0,
                ),
            ),
            currency = "USD",
            totalSatoshis = 10_109,
        )
        val paymentId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 10_109L, entryUnit = "sat", enteredAmount = 10_109L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null,
            checkoutBasketJson = basket.toJson(),
        )
        PaymentsHistoryActivity.completePendingPayment(
            context = context, paymentId = paymentId, token = "token",
            paymentType = PaymentHistoryEntry.TYPE_CASHU, mintUrl = null
        )

        val activity = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup().get()
        val recyclerView = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
        val adapter = recyclerView.adapter as PaymentsHistoryAdapter
        val holder = adapter.createViewHolder(recyclerView, 1) as PaymentsHistoryAdapter.TransactionViewHolder
        adapter.bindViewHolder(holder, 1)

        assertEquals("2 × Cinnamon Bun", holder.titleText.text.toString())
        assertFalse(holder.amountText.text.startsWith("+"))
        assertEquals(View.GONE, holder.statusBadge.visibility)
    }

    @Test
    fun `custom zero decimal currency entry displays formatted amount with correct scale`() {
        val paymentId = PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 1000L,
            entryUnit = "point",
            enteredAmount = 1000L, // Representing 10 POINT since stored as cents internally
            bitcoinPrice = null,
            paymentRequest = null,
            formattedAmount = null
        )
        PaymentsHistoryActivity.completePendingPayment(
            context = context,
            paymentId = paymentId,
            token = "token",
            paymentType = PaymentHistoryEntry.TYPE_CASHU,
            mintUrl = null
        )

        // Launch the activity
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()
        val activity = controller.get()

        val recyclerView = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
        val adapter = recyclerView.adapter as PaymentsHistoryAdapter

        val position = 1 // 0 is Month Header, 1 is the completed item

        val holder = adapter.createViewHolder(recyclerView, 1) as PaymentsHistoryAdapter.TransactionViewHolder
        adapter.bindViewHolder(holder, position)

        // "10 POINT", not "1000 POINT" or a similar scaling bug; sales carry no "+" sign
        val amountDisplay = holder.amountText.text.toString()
        assertEquals("10 POINT", amountDisplay)
    }

    @Test
    fun `loadHistory automatically expires stale BTCPay entries`() {
        // Set btcpay_enabled to false
        val appPrefs = com.electricdreams.numo.core.prefs.PreferenceStore.app(context)
        appPrefs.putBoolean("btcpay_enabled", false)

        val id = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )

        // Make it a BTCPay entry (has lightningQuoteId but no lightningMintUrl/nostrNprofile)
        PaymentsHistoryActivity.updatePendingWithLightningInfo(
            context = context,
            paymentId = id,
            lightningQuoteId = "btcpay_invoice_id"
        )

        // Launch the activity
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()
        
        // Check that the entry is now expired
        val history = PaymentsHistoryActivity.getPaymentHistory(context)
        assertEquals(1, history.size)
        val entry = history.first()
        assertTrue(entry.isExpired())
    }

    @Test
    fun `old arkoor quotes stay resumable for late payments`() {
        val entry = PaymentHistoryEntry(
            token = "", amount = 330L, enteredAmount = 330L,
            date = java.util.Date(System.currentTimeMillis() - 3 * 60 * 60 * 1000L),
            rawStatus = PaymentHistoryEntry.STATUS_PENDING,
            paymentType = PaymentHistoryEntry.TYPE_ARKOOR,
            lightningInvoice = "ark1address", lightningQuoteId = "quote",
            lightningMintUrl = "http://127.0.0.1:3339",
        )
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", com.google.gson.Gson().toJson(listOf(entry))).apply()
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()
        assertTrue(PaymentsHistoryActivity.getPaymentHistory(context).single().isPending())
        controller.pause().stop().destroy()
    }

    @Test
    fun `clearPendingCardPaymentAttempt removes saved intent and review flag`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context, 1_000L, "sat", 1_000L, 50_000.0, null, "1,000 sat",
        )
        assertTrue(
            PaymentsHistoryActivity.updatePendingWithCardPaymentAttempt(
                context, id, "pi_discard", "pi_discard_secret_test",
            )
        )
        assertTrue(PaymentsHistoryActivity.updatePendingCardPaymentReview(context, id, true))

        assertTrue(PaymentsHistoryActivity.clearPendingCardPaymentAttempt(context, id))

        val cleared = PaymentsHistoryActivity.getPaymentEntryById(context, id)
        assertTrue(cleared?.isPending() == true)
        assertNull(cleared?.cardPaymentIntentId)
        assertNull(cleared?.cardPaymentClientSecret)
        assertFalse(cleared?.cardPaymentReviewRequired == true)

        PaymentsHistoryActivity.completePendingPayment(
            context = context,
            paymentId = id,
            token = "",
            paymentType = PaymentHistoryEntry.TYPE_CARD,
            mintUrl = null,
            paymentRequest = "pi_paid",
        )
        assertFalse(PaymentsHistoryActivity.clearPendingCardPaymentAttempt(context, id))
    }

    @Test
    fun `completePendingPayment clears card review flag`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context, 1_000L, "sat", 1_000L, 50_000.0, null, "1,000 sat",
        )
        assertTrue(
            PaymentsHistoryActivity.updatePendingWithCardPaymentAttempt(
                context, id, "pi_late", "pi_late_secret_test",
            )
        )
        assertTrue(PaymentsHistoryActivity.updatePendingCardPaymentReview(context, id, true))

        PaymentsHistoryActivity.completePendingPayment(
            context = context,
            paymentId = id,
            token = "",
            paymentType = PaymentHistoryEntry.TYPE_CARD,
            mintUrl = null,
            paymentRequest = "pi_late",
        )

        val completed = PaymentsHistoryActivity.getPaymentEntryById(context, id)
        assertTrue(completed?.isCompleted() == true)
        assertFalse(completed?.cardPaymentReviewRequired == true)
    }

    @Test
    fun `old card attempts expire like other sales`() {
        val entry = PaymentHistoryEntry(
            token = "", amount = 330L, enteredAmount = 330L,
            date = java.util.Date(System.currentTimeMillis() - 3 * 60 * 60 * 1000L),
            rawStatus = PaymentHistoryEntry.STATUS_PENDING,
            cardPaymentIntentId = "pi_cancelled",
            cardPaymentClientSecret = "pi_cancelled_secret_test",
        )
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", com.google.gson.Gson().toJson(listOf(entry))).apply()

        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()

        val restored = PaymentsHistoryActivity.getPaymentHistory(context).single()
        assertTrue(restored.isExpired())
        assertEquals("pi_cancelled", restored.cardPaymentIntentId)
        controller.pause().stop().destroy()
    }

    @Test
    fun `old card attempts under review stay pending`() {
        val entry = PaymentHistoryEntry(
            token = "", amount = 330L, enteredAmount = 330L,
            date = java.util.Date(System.currentTimeMillis() - 3 * 60 * 60 * 1000L),
            rawStatus = PaymentHistoryEntry.STATUS_PENDING,
            cardPaymentIntentId = "pi_resume",
            cardPaymentClientSecret = "pi_resume_secret_test",
            cardPaymentReviewRequired = true,
        )
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", com.google.gson.Gson().toJson(listOf(entry))).apply()

        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()

        val restored = PaymentsHistoryActivity.getPaymentHistory(context).single()
        assertTrue(restored.isPending())
        assertTrue(restored.cardPaymentReviewRequired)
        assertEquals("pi_resume_secret_test", restored.cardPaymentClientSecret)
        controller.pause().stop().destroy()
    }

    @Test
    fun `loadHistory automatically expires backdated stale entries`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = null
        )

        // Backdate the entry to be older than 2 hours ago
        val history = PaymentsHistoryActivity.getPaymentHistory(context).toMutableList()
        val index = history.indexOfFirst { it.id == id }
        val existing = history[index]
        val backdatedDate = java.util.Date(System.currentTimeMillis() - 3 * 60 * 60 * 1000L) // 3 hours ago
        val backdatedEntry = PaymentHistoryEntry(
            id = existing.id,
            token = existing.token,
            amount = existing.amount,
            date = backdatedDate,
            rawUnit = existing.getUnit(),
            rawEntryUnit = existing.getEntryUnit(),
            enteredAmount = existing.enteredAmount,
            bitcoinPrice = existing.bitcoinPrice,
            mintUrl = existing.mintUrl,
            paymentRequest = existing.paymentRequest,
            rawStatus = existing.status,
            paymentType = existing.paymentType,
            lightningInvoice = existing.lightningInvoice,
            lightningQuoteId = existing.lightningQuoteId,
            lightningMintUrl = existing.lightningMintUrl,
            formattedAmount = existing.formattedAmount,
            nostrNprofile = existing.nostrNprofile,
            nostrSecretHex = existing.nostrSecretHex,
            checkoutBasketJson = existing.checkoutBasketJson,
            basketId = existing.basketId,
            tipAmountSats = existing.tipAmountSats,
            tipPercentage = existing.tipPercentage,
            swapToLightningMintJson = existing.swapToLightningMintJson,
        )
        history[index] = backdatedEntry

        val prefs = context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE)
        prefs.edit().putString("history", com.google.gson.Gson().toJson(history)).apply()

        // Launch the activity
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()

        // Check that the entry is now expired
        val updatedHistory = PaymentsHistoryActivity.getPaymentHistory(context)
        assertEquals(1, updatedHistory.size)
        val entry = updatedHistory.first()
        assertTrue(entry.isExpired())
    }

    @Test
    fun `an old sale waiting for ecash stays pending, as it may be paid already`() {
        val waitingForSwap = pendingSale().also { PaymentsHistoryActivity.savePendingSwap(context, it, swap) }
        val redemption = PaymentHistoryEntry.Companion.RedemptionFrame("id", "https://our.mint", "cashuB")
        val waiting = pendingSale()
            .also { PaymentsHistoryActivity.savePendingRedemption(context, it, redemption) }
        val unpaid = pendingSale()
        val threeHoursAgo = java.util.Date(java.util.Date().time - 3 * 60 * 60 * 1000L)
        val aged = PaymentsHistoryActivity.getPaymentHistory(context).map { it.copy(date = threeHoursAgo) }
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", PaymentHistoryJson.write(aged)).commit()

        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()

        for (id in listOf(waitingForSwap, waiting)) {
            assertTrue(PaymentsHistoryActivity.getPaymentEntryById(context, id)?.isWaitingForEcash() == true)
        }
        assertTrue(PaymentsHistoryActivity.getPaymentEntryById(context, unpaid)?.isExpired() == true)
        controller.pause().stop().destroy()
    }

    @Test
    fun `a pending sale opens with what was saved since its row was drawn`() {
        val saleId = pendingSale()
        val monitor = mock<ConnectivityMonitor>()
        whenever(monitor.isOnlineNow()).thenReturn(true)
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", monitor)
        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java)
        try {
            val activity = controller.setup().get()
            val list = activity.findViewById<RecyclerView>(R.id.history_recycler_view)
            val row = (list.adapter as PaymentsHistoryAdapter)
                .createViewHolder(list, 1) as PaymentsHistoryAdapter.TransactionViewHolder
            list.adapter?.bindViewHolder(row, 1)

            // Checkout was opened and left: it made an invoice, and a customer's ecash was sent
            PaymentsHistoryActivity.updatePendingWithLightningInfo(
                context, saleId, lightningInvoice = "lnbc1", lightningQuoteId = "first-quote",
                lightningMintUrl = "https://our.mint",
            )
            PaymentsHistoryActivity.savePendingSwap(context, saleId, swap)
            row.mainContent.performClick()

            val opened = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
            assertEquals(PaymentRequestActivity::class.java.name, opened?.component?.className)
            assertEquals(saleId, opened?.getStringExtra(PaymentRequestActivity.EXTRA_RESUME_PAYMENT_ID))
            assertEquals("first-quote", opened?.getStringExtra(PaymentRequestActivity.EXTRA_LIGHTNING_QUOTE_ID))
        } finally {
            controller.pause().stop().destroy()
            ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", null)
        }
    }

    private val swap = PaymentHistoryEntry.Companion.SwapToLightningMintFrame(
        unknownMintUrl = "https://customer.mint", meltQuoteId = "melt",
        lightningMintUrl = "https://our.mint", lightningQuoteId = "swap-quote",
    )

    private fun pendingSale(): String = PaymentsHistoryActivity.addPendingPayment(
        context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
        bitcoinPrice = null, paymentRequest = null, formattedAmount = null,
    )
}
