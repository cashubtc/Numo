package com.electricdreams.numo.feature.insights

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryJson
import com.electricdreams.numo.feature.history.TransactionDetailActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class InsightsActivityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `tapping a sale opens its details`() {
        val now = Date().time
        val sales = listOf(sale("older", Date(now - 60_000)), sale("newer", Date(now)))
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", PaymentHistoryJson.write(sales)).commit()

        ActivityScenario.launch(InsightsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val list = activity.findViewById<RecyclerView>(R.id.transactions_recycler)
                val secondRow = waitFor {
                    list.measure(exactly(1080), exactly(2000))
                    list.layout(0, 0, 1080, 2000)
                    list.getChildAt(1)
                }
                secondRow.performClick()

                val opened: Intent = waitFor { shadowOf(activity).nextStartedActivity }
                assertEquals(TransactionDetailActivity::class.java.name, opened.component?.className)
                assertEquals("older", opened.getStringExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ID))
            }
        }
    }

    private fun sale(id: String, date: Date) = PaymentHistoryEntry(
        id = id, token = "", amount = 100, date = date, rawUnit = "sat", rawEntryUnit = "sat",
        enteredAmount = 100, rawStatus = PaymentHistoryEntry.STATUS_COMPLETED,
    )

    private fun exactly(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    /** Sales reads its history in the background, so its rows and what they open take a moment */
    private fun <T : Any> waitFor(find: () -> T?): T {
        repeat(250) {
            shadowOf(Looper.getMainLooper()).idle()
            find()?.let { return it }
            Thread.sleep(20)
        }
        throw AssertionError("Not there after five seconds")
    }
}
