package com.electricdreams.numo.feature.accounting

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.electricdreams.numo.core.accounting.LedgerBuilder
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.databinding.ActivityLeftOutSalesBinding
import com.electricdreams.numo.databinding.ItemLeftOutSaleBinding
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.ui.util.applySettingsWindowInsets
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Every paid sale that isn't in the export, each with its reason. */
class LeftOutSalesActivity : AppCompatActivity() {

    private data class Row(val time: String, val amount: String, val reason: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityLeftOutSalesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)
        binding.topBar.onNavClick { onBackPressedDispatcher.onBackPressed() }
        binding.salesList.layoutManager = LinearLayoutManager(this)

        val firstDay = intent.getIntArrayExtra(EXTRA_FIRST_DAY)?.toLedgerDay()
        val lastDay = intent.getIntArrayExtra(EXTRA_LAST_DAY)?.toLedgerDay()
        if (firstDay == null || lastDay == null) {
            finish()
            return
        }
        lifecycleScope.launch {
            val rows = withContext(AccountingExportActivity.ioDispatcher) { rows(firstDay..lastDay) }
            binding.salesList.adapter = RowAdapter(rows)
        }
    }

    private fun rows(days: ClosedRange<LedgerDay>): List<Row> {
        val sales = PaymentsHistoryActivity.getPaymentHistory(applicationContext)
        val byId = sales.associateBy { it.id }
        val timeFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        return LedgerBuilder.build(sales, days, intent.getStringExtra(EXTRA_CURRENCY)).leftOut.map {
            Row(
                time = timeFormat.format(Date(it.millis)),
                amount = byId[it.id]?.let(::amountOf).orEmpty(),
                reason = AccountingText.reason(this, it),
            )
        }
    }

    /** The total as checkout showed it, which is all some of these sales have. */
    private fun amountOf(sale: PaymentHistoryEntry): String =
        sale.formattedAmount?.takeIf { it.isNotBlank() }
            ?: Amount(sale.amount, Amount.Currency.fromCode(sale.getUnit())).toString()

    private class RowAdapter(private val rows: List<Row>) : RecyclerView.Adapter<RowHolder>() {
        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder = RowHolder(
            ItemLeftOutSaleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )

        override fun onBindViewHolder(holder: RowHolder, position: Int) = with(holder.binding) {
            val row = rows[position]
            time.text = row.time
            amount.text = row.amount
            reason.text = row.reason
        }
    }

    private class RowHolder(val binding: ItemLeftOutSaleBinding) :
        RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val EXTRA_FIRST_DAY = "first_day"
        private const val EXTRA_LAST_DAY = "last_day"
        private const val EXTRA_CURRENCY = "currency"

        fun intent(
            context: Context,
            firstDay: LedgerDay,
            lastDay: LedgerDay,
            currency: String?,
        ): Intent = Intent(context, LeftOutSalesActivity::class.java)
            .putExtra(EXTRA_FIRST_DAY, firstDay.toIntArray())
            .putExtra(EXTRA_LAST_DAY, lastDay.toIntArray())
            .putExtra(EXTRA_CURRENCY, currency)
    }
}
