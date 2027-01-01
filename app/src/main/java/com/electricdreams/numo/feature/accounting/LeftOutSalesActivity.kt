package com.electricdreams.numo.feature.accounting

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.LedgerBuilder
import com.electricdreams.numo.core.accounting.LeftOutReason
import com.electricdreams.numo.core.accounting.LedgerMonth
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.databinding.ActivityLeftOutSalesBinding
import com.electricdreams.numo.databinding.ItemLeftOutSaleBinding
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.payment.PaymentIntentFactory
import com.electricdreams.numo.ui.util.applySettingsWindowInsets
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Every paid sale that isn't in the export, grouped by what to do about it. */
class LeftOutSalesActivity : AppCompatActivity() {

    private sealed interface Row {
        data class Title(val text: String) : Row
        data class Heading(val text: String) : Row
        data class Reason(val text: String) : Row
        data class Sale(val entry: PaymentHistoryEntry, val time: String, val amount: String) : Row
        data class SwitchCurrency(val currency: String) : Row
    }

    private lateinit var binding: ActivityLeftOutSalesBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLeftOutSalesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)
        binding.closeButton.setOnClickListener { finish() }
        binding.salesList.layoutManager = LinearLayoutManager(this)
    }

    // Again on the way back from a sale, which can be deleted there
    override fun onStart() {
        super.onStart()
        val months = intent.getStringArrayListExtra(EXTRA_MONTHS).orEmpty()
            .mapNotNullTo(mutableSetOf(), LedgerMonth::parse)
        lifecycleScope.launch {
            val rows = withContext(AccountingExportActivity.ioDispatcher) { rows(months) }
            val count = rows.count { it is Row.Sale }
            if (count == 0) return@launch finish()
            val title = resources.getQuantityString(R.plurals.accounting_left_out_count, count, count)
            val position = binding.salesList.layoutManager?.onSaveInstanceState()
            binding.salesList.adapter = RowAdapter(listOf(Row.Title(title)) + rows)
            binding.salesList.layoutManager?.onRestoreInstanceState(position)
        }
    }

    private fun rows(months: Set<LedgerMonth>): List<Row> {
        val sales = PaymentsHistoryActivity.getPaymentHistory(applicationContext)
        val byId = sales.associateBy { it.id }
        val timeFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        // Newest first, like Activity
        val leftOut = LedgerBuilder.build(sales, intent.getStringExtra(EXTRA_CURRENCY))
            .only(months).leftOut.reversed()
        fun saleRows(ids: List<String>) = ids.mapNotNull(byId::get).map {
            Row.Sale(it, timeFormat.format(Date(it.date.time)), amountOf(it))
        }

        val (separately, byHand) = leftOut.partition { it.reason == LeftOutReason.OTHER_CURRENCY }
        return buildList {
            if (byHand.isNotEmpty()) {
                add(Row.Heading(getString(R.string.accounting_left_out_by_hand)))
                byHand.groupBy { reasonText(it.reason) }.forEach { (reason, group) ->
                    add(Row.Reason(getString(reason)))
                    addAll(saleRows(group.map { it.id }))
                }
            }
            if (separately.isNotEmpty()) {
                add(Row.Heading(getString(R.string.accounting_left_out_separately)))
                add(Row.Reason(getString(R.string.accounting_left_out_other_currency)))
                separately.groupBy { it.currency.orEmpty() }.forEach { (currency, group) ->
                    addAll(saleRows(group.map { it.id }))
                    add(Row.SwitchCurrency(currency))
                }
            }
        }
    }

    /** Different causes with the same answer for the merchant share one text. */
    private fun reasonText(reason: LeftOutReason): Int = when (reason) {
        LeftOutReason.NO_PRICE,
        LeftOutReason.UNKNOWN_CURRENCY,
        LeftOutReason.NO_CARD_AMOUNT -> R.string.accounting_left_out_no_value
        LeftOutReason.CUSTOM_UNIT -> R.string.accounting_left_out_custom_unit
        LeftOutReason.SATS_ITEM_WITH_VAT -> R.string.accounting_left_out_sats_item_with_vat
        LeftOutReason.ITEMS_DONT_MATCH -> R.string.accounting_left_out_items_dont_match
        LeftOutReason.OTHER_CURRENCY -> R.string.accounting_left_out_other_currency
    }

    /** The total as checkout showed it, which is all some of these sales have. */
    private fun amountOf(sale: PaymentHistoryEntry): String {
        val amount = sale.formattedAmount?.takeIf { it.isNotBlank() }
            ?: Amount(sale.amount, Amount.Currency.fromCode(sale.getUnit())).toString()
        return if (sale.paymentType == PaymentHistoryEntry.TYPE_CARD) {
            getString(R.string.accounting_left_out_by_card, amount)
        } else {
            amount
        }
    }

    private fun openSale(entry: PaymentHistoryEntry) {
        startActivity(PaymentIntentFactory.createTransactionDetailIntent(this, entry))
    }

    private fun switchTo(currency: String) {
        setResult(RESULT_OK, Intent().putExtra(RESULT_CURRENCY, currency))
        finish()
    }

    private inner class RowAdapter(private val rows: List<Row>) :
        RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Title -> R.layout.item_left_out_title
            is Row.Heading -> R.layout.item_left_out_heading
            is Row.Reason -> R.layout.item_left_out_reason
            is Row.Sale -> R.layout.item_left_out_sale
            is Row.SwitchCurrency -> R.layout.item_left_out_switch
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            RowHolder(LayoutInflater.from(parent.context).inflate(viewType, parent, false))

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val view = holder.itemView
            when (val row = rows[position]) {
                is Row.Title -> view.findViewById<TextView>(R.id.title).text = row.text
                is Row.Heading -> (view as TextView).text = row.text
                is Row.Reason -> (view as TextView).text = row.text
                is Row.Sale -> ItemLeftOutSaleBinding.bind(view).run {
                    time.text = row.time
                    amount.text = row.amount
                    root.setOnClickListener { openSale(row.entry) }
                }
                is Row.SwitchCurrency -> (view as TextView).run {
                    text = getString(R.string.accounting_left_out_switch, row.currency)
                    setLink { switchTo(row.currency) }
                }
            }
        }
    }

    private class RowHolder(view: View) : RecyclerView.ViewHolder(view)

    companion object {
        /** The currency the merchant chose to export instead */
        const val RESULT_CURRENCY = "currency"
        private const val EXTRA_CURRENCY = "currency"
        private const val EXTRA_MONTHS = "months"

        fun intent(context: Context, months: Set<LedgerMonth>, currency: String?): Intent =
            Intent(context, LeftOutSalesActivity::class.java)
                .putStringArrayListExtra(EXTRA_MONTHS, months.mapTo(ArrayList()) { it.iso })
                .putExtra(EXTRA_CURRENCY, currency)
    }
}
