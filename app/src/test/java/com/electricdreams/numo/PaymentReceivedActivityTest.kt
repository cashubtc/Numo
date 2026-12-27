package com.electricdreams.numo

import android.content.Context
import android.content.Intent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.feature.history.TransactionDetailActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaymentReceivedActivityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `view details opens the sale just paid, not a newer one`() {
        val paid = pendingSale(amount = 100)
        pendingSale(amount = 200)
        PaymentsHistoryActivity.completePendingPayment(
            context, paid, token = "", paymentType = PaymentHistoryEntry.TYPE_LIGHTNING, mintUrl = null,
        )

        val opened = viewDetails(PaymentReceivedActivity.intent(context, token = "", amount = 100, paymentId = paid))

        assertEquals(TransactionDetailActivity::class.java.name, opened?.component?.className)
        assertEquals(paid, opened?.getStringExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ID))
    }

    @Test
    fun `without its sale it says so, rather than opening another one`() {
        pendingSale(amount = 200)

        val opened = viewDetails(PaymentReceivedActivity.intent(context, token = "", amount = 100, paymentId = "deleted"))

        assertNull(opened)
        assertEquals(context.getString(R.string.payment_received_error_no_details), ShadowToast.getTextOfLatestToast())
    }

    private fun viewDetails(intent: Intent): Intent? {
        val activity = Robolectric.buildActivity(PaymentReceivedActivity::class.java, intent).setup().get()
        activity.findViewById<View>(R.id.view_details_button).performClick()
        return shadowOf(activity).nextStartedActivity
    }

    private fun pendingSale(amount: Long): String = PaymentsHistoryActivity.addPendingPayment(
        context = context, amount = amount, entryUnit = "sat", enteredAmount = amount,
        bitcoinPrice = null, paymentRequest = null, formattedAmount = null,
    )
}
