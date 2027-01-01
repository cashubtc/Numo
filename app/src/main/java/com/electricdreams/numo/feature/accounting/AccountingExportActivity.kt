package com.electricdreams.numo.feature.accounting

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.transition.TransitionManager
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.AccountMapping
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.FileDateFormat
import com.electricdreams.numo.core.accounting.JournalCsvWriter
import com.electricdreams.numo.core.accounting.Ledger
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerBuilder
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.accounting.LedgerMonth
import com.electricdreams.numo.core.accounting.MappingField
import com.electricdreams.numo.core.accounting.StandardAccounts
import com.electricdreams.numo.core.accounting.XeroCountry
import com.electricdreams.numo.databinding.ActivityAccountingExportBinding
import com.electricdreams.numo.databinding.ItemAccountingDetailBinding
import com.electricdreams.numo.databinding.ItemAccountingHeadingBinding
import com.electricdreams.numo.databinding.ItemAccountingLineBinding
import com.electricdreams.numo.databinding.ItemAccountingMonthBinding
import com.electricdreams.numo.databinding.ItemAccountingStepBinding
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.ui.util.applySettingsWindowInsets
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.transition.MaterialSharedAxis
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saves months of sales as a journal file for Xero or QuickBooks, in four steps: the months, the
 * program, a look at what the file holds, and what to do with it.
 */
class AccountingExportActivity : AppCompatActivity() {

    private enum class Step { MONTHS, PROGRAM, FILE, FINISH }

    private lateinit var binding: ActivityAccountingExportBinding
    private val settings by lazy { AccountingSettings(this) }

    private var step = Step.MONTHS
    private var currency: String? = null
    /** Null until the history was read, which decides what is ticked at first. */
    private var ticked: Set<LedgerMonth>? = null
    private var program = AccountingProgram.XERO
    private var savedFile: Uri? = null

    /** Every month there is, in one currency */
    private var books: Ledger? = null
    private var loadJob: Job? = null

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
            if (uri != null) save(uri)
        }

    private val leftOutSales =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            result.data?.getStringExtra(LeftOutSalesActivity.RESULT_CURRENCY)?.let {
                currency = it
                ticked = null
                load()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAccountingExportBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)
        savedInstanceState?.let(::restore)

        binding.closeButton.setOnClickListener { finish() }
        onBackPressedDispatcher.addCallback(this) { goBack() }
        binding.monthsStep.leftOutLink.setLink {
            leftOutSales.launch(LeftOutSalesActivity.intent(this, ticked.orEmpty(), currency))
        }
        binding.monthsStep.nextButton.setOnClickListener { showStep(Step.PROGRAM) }
        listOf(
            binding.programStep.xeroButton to AccountingProgram.XERO,
            binding.programStep.quickbooksButton to AccountingProgram.QUICKBOOKS,
        ).forEach { (button, choice) ->
            button.text = choice.displayName
            button.setOnClickListener {
                program = choice
                showStep(Step.FILE)
            }
        }
        binding.finishStep.shareButton.setOnClickListener { share() }
        supportFragmentManager.setFragmentResultListener(AccountingLineSheet.REQUEST, this) { _, result ->
            val currency = currency ?: return@setFragmentResultListener
            val values = result.getStringArray(AccountingLineSheet.RESULT_VALUES).orEmpty()
            val keys = result.getStringArray(AccountingLineSheet.RESULT_KEYS).orEmpty()
            val mapping = settings.mapping(program, currency)
            val fields = chosen()?.entries.orEmpty().flatMap(program::linesFor)
                .flatMap { mapping.fieldsFor(it.account) }.associateBy { it.key }
            keys.zip(values).forEach { (key, value) ->
                fields[key]?.let { settings.setValue(program, currency, it, value) }
            }
            renderStep()
        }
    }

    // Again on the way back from a left-out sale, which can be deleted there
    override fun onStart() {
        super.onStart()
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_STEP, step.name)
        outState.putString(STATE_CURRENCY, currency)
        outState.putStringArrayList(STATE_MONTHS, ticked?.mapTo(ArrayList()) { it.iso })
        outState.putString(STATE_PROGRAM, program.name)
        outState.putString(STATE_FILE, savedFile?.toString())
    }

    private fun restore(state: Bundle) {
        step = Step.entries.firstOrNull { it.name == state.getString(STATE_STEP) } ?: Step.MONTHS
        currency = state.getString(STATE_CURRENCY)
        ticked = state.getStringArrayList(STATE_MONTHS)?.mapNotNullTo(mutableSetOf(), LedgerMonth::parse)
        program = AccountingProgram.entries.firstOrNull { it.name == state.getString(STATE_PROGRAM) }
            ?: AccountingProgram.XERO
        savedFile = state.getString(STATE_FILE)?.let(Uri::parse)
    }

    private fun load() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val loaded = withContext(ioDispatcher) { readBooks() }
            books = loaded
            currency = loaded.currency
            ticked = ticked?.intersect(loaded.months.toSet()) ?: newMonths(loaded)
            // The last of the ticked sales can have been deleted in the meantime
            if (chosen()?.saleCount == 0) step = Step.MONTHS
            showStep(step, animate = false)
        }
    }

    /**
     * The months after the last one that was saved. The first time only the latest: a shop with
     * older sales has most likely put those in its books some other way.
     */
    private fun newMonths(books: Ledger): Set<LedgerMonth> {
        val finished = books.entries.map { it.month }.filter { it < thisMonth() }
        val lastSaved = books.currency?.let(settings::savedMonths).orEmpty().maxOfOrNull { it.month }
            ?: return setOfNotNull(finished.maxOrNull())
        return finished.filterTo(mutableSetOf()) { it > lastSaved }
    }

    private fun readBooks(): Ledger =
        LedgerBuilder.build(PaymentsHistoryActivity.getPaymentHistory(applicationContext), currency)

    private fun thisMonth() = LedgerMonth.of(System.currentTimeMillis())

    /** The books of the ticked months */
    private fun chosen(): Ledger? = books?.only(ticked.orEmpty())

    // region Steps

    private fun goBack() {
        when (step) {
            Step.MONTHS, Step.FINISH -> finish()
            Step.PROGRAM -> showStep(Step.MONTHS)
            Step.FILE -> showStep(Step.PROGRAM)
        }
    }

    private fun showStep(target: Step, animate: Boolean = true) {
        val forward = target.ordinal >= step.ordinal
        step = target
        renderStep()
        if (animate) {
            TransitionManager.beginDelayedTransition(
                binding.steps, MaterialSharedAxis(MaterialSharedAxis.X, forward),
            )
        }
        binding.monthsStep.root.isVisible = target == Step.MONTHS
        binding.programStep.root.isVisible = target == Step.PROGRAM
        binding.fileStep.root.isVisible = target == Step.FILE
        binding.finishStep.root.isVisible = target == Step.FINISH

        val done = target.ordinal + 1
        listOf(binding.progress1, binding.progress2, binding.progress3, binding.progress4)
            .forEachIndexed { index, view -> view.isActivated = index < done }
        val position = getString(R.string.accounting_step_of, done, Step.entries.size)
        if (binding.progress.contentDescription != position) {
            binding.progress.contentDescription = position
            if (animate) ViewCompat.setAccessibilityPaneTitle(binding.steps, position)
        }
    }

    private fun renderStep() {
        val ledger = chosen() ?: return
        when (step) {
            Step.MONTHS -> renderMonths()
            Step.PROGRAM -> Unit
            Step.FILE -> ledger.currency?.let { renderFile(ledger, it) }
            Step.FINISH -> ledger.currency?.let { renderFinish(ledger, it) }
        }
    }

    // endregion

    // region Step 1, the months

    private fun renderMonths() = with(binding.monthsStep) {
        val books = books ?: return@with
        val saved = books.currency?.let(settings::savedMonths).orEmpty()
        months.removeAllViews()
        books.months.forEachIndexed { index, month ->
            val row = ItemAccountingMonthBinding.inflate(layoutInflater, months, true)
            val isOver = month < thisMonth()
            val savedLast = saved.filter { it.month == month }.maxByOrNull { it.savedAt }
            row.rule.isVisible = index > 0
            row.title.text = AccountingText.month(root.context, month)
            row.caption.text = when {
                !isOver -> getString(
                    R.string.accounting_month_ready,
                    AccountingText.day(root.context, month.next.firstDay),
                )
                savedLast != null -> getString(
                    R.string.accounting_month_saved, savedLast.program.displayName,
                    AccountingText.day(root.context, savedLast.savedAt),
                )
                else -> null
            }
            row.caption.isVisible = !row.caption.text.isNullOrEmpty()
            row.amount.text = books.currency?.let {
                AccountingText.amount(books.only(setOf(month)).totalReceived, it)
            }
            row.check.isInvisible = !isOver
            if (isOver) {
                row.check.isChecked = month in ticked.orEmpty()
                row.row.describeAsCheckBox { row.check.isChecked }
                row.row.setOnClickListener {
                    row.check.isChecked = !row.check.isChecked
                    ticked = if (row.check.isChecked) {
                        ticked.orEmpty() + month
                    } else {
                        ticked.orEmpty() - month
                    }
                    renderChoice(saved)
                }
            } else {
                row.row.background = null
                val gray = ContextCompat.getColor(root.context, R.color.color_text_secondary)
                row.title.setTextColor(gray)
                row.amount.setTextColor(gray)
            }
        }
        val isEmpty = books.months.isEmpty()
        monthsIntro.setText(if (isEmpty) R.string.accounting_nothing else R.string.accounting_months_intro)
        footer.isInvisible = isEmpty
        renderChoice(saved)
    }

    /** What the ticked months add up to */
    private fun renderChoice(saved: List<SavedMonth>) = with(binding.monthsStep) {
        val ledger = chosen() ?: return@with
        saleCount.text = resources.getQuantityString(
            R.plurals.accounting_sales_count, ledger.saleCount, ledger.saleCount,
        )
        val leftOut = ledger.leftOut.size
        // Keeps its place, so that ticking a month doesn't move the button
        leftOutLink.isInvisible = leftOut == 0
        leftOutLink.text =
            resources.getQuantityString(R.plurals.accounting_left_out_count, leftOut, leftOut)
        total.text = ledger.currency?.let { AccountingText.amount(ledger.totalReceived, it) }
        nextButton.isEnabled = ledger.saleCount > 0
        savedBefore.isVisible = saved.any { it.month in ticked.orEmpty() }
        note.isVisible = !savedBefore.isVisible
    }

    // endregion

    // region Step 3, what's in the file

    private fun renderFile(ledger: Ledger, currency: String) = with(binding.fileStep) {
        val mapping = settings.mapping(program, currency)
        val isXero = program == AccountingProgram.XERO
        val context = root.context
        val totals = ledger.entries.flatMap(program::linesFor).groupBy { it.account }
            .mapValues { (_, same) -> same.sumOf { it.amount } }
            .toSortedMap(compareBy(LedgerBuilder::order))
        val received = AccountingText.amount(ledger.totalReceived, currency)
        val single = ledger.entries.singleOrNull()

        fileIntro.text = if (single != null) {
            getString(R.string.accounting_file_intro, AccountingText.month(context, single.month))
        } else {
            getString(R.string.accounting_file_intro_each)
        }

        lines.removeAllViews()
        if (isXero) {
            addLine(
                getString(R.string.accounting_country), getString(R.string.accounting_country_help),
                AccountingText.country(context, settings.xeroCountry(currency)), isFirst = true,
            ) { pickCountry(currency) }
        }

        addHeading(getString(R.string.accounting_section_money), received)
        val (moneyIn, bookedAs) = totals.entries.partition {
            it.key == LedgerAccount.BitcoinReceived || it.key == LedgerAccount.CardClearing
        }
        moneyIn.forEach { (account, amount) -> addAccount(mapping, account, amount, currency) }

        addHeading(getString(R.string.accounting_booked_as), received)
        bookedAs.filter { it.key is LedgerAccount.Sales }
            .forEach { (account, amount) -> addAccount(mapping, account, -amount, currency) }
        // Only Xero's lines don't add up to zero: what is missing is the VAT it adds itself
        val vatToAdd = totals.values.sum()
        if (vatToAdd != 0L) {
            addLine(
                getString(R.string.accounting_vat_on_sales), getString(R.string.accounting_vat_added),
                AccountingText.amount(vatToAdd, currency),
            )
        }
        bookedAs.filter { it.key !is LedgerAccount.Sales }
            .forEach { (account, amount) -> addAccount(mapping, account, -amount, currency) }

        // Xero shows dates its own way. In the QuickBooks file they have to match the company.
        fun dated(day: LedgerDay) =
            if (isXero) AccountingText.day(context, day) else mapping.dateFormat.format(day)
        val pickDates = { pickDates(currency, ledger.entries.last().month.lastDay) }.takeUnless { isXero }
        if (single != null) {
            addHeading(getString(R.string.accounting_dated), dated(single.month.lastDay), pickDates)
        } else {
            addHeading(getString(R.string.accounting_each_month), null)
            ledger.entries.forEach {
                addLine(
                    AccountingText.month(context, it.month),
                    getString(R.string.accounting_dated_on, dated(it.month.lastDay)),
                    AccountingText.amount(it.totalReceived, currency), onClick = pickDates,
                )
            }
        }

        // The header, and one row per line
        val rowCount = 1 + ledger.entries.sumOf { program.linesFor(it).size }
        val isTooLong = rowCount > program.maxRows
        tooLong.isVisible = isTooLong
        tooLong.text =
            getString(R.string.accounting_too_long, rowCount, program.displayName, program.maxRows)

        val missing = mapping.missingFor(ledger)
        saveButton.isEnabled = !isTooLong
        saveButton.setText(
            if (missing.isEmpty()) R.string.accounting_save else R.string.accounting_fill_in
        )
        saveButton.setOnClickListener {
            val toFillIn = totals.keys.firstOrNull { mapping.fieldsFor(it).any(missing::contains) }
            if (toFillIn != null) edit(mapping, toFillIn, currency) else filePicker.launch(fileName())
        }
    }

    private fun addHeading(title: String, amount: String?, onClick: (() -> Unit)? = null) {
        val lines = binding.fileStep.lines
        val heading = ItemAccountingHeadingBinding.inflate(layoutInflater, lines, true)
        heading.title.text = title
        heading.amount.text = amount
        ViewCompat.setAccessibilityHeading(heading.root, onClick == null)
        if (onClick != null) {
            heading.root.setBackgroundResource(R.drawable.bg_row_ripple)
            heading.root.setButton(onClick)
        }
    }

    private fun addLine(
        title: String,
        caption: String,
        amount: String,
        isFirst: Boolean = false,
        isMissing: Boolean = false,
        onClick: (() -> Unit)? = null,
    ) {
        val line = ItemAccountingLineBinding.inflate(layoutInflater, binding.fileStep.lines, true)
        line.rule.isVisible = !isFirst
        line.title.text = title
        line.caption.text = caption
        if (isMissing) line.caption.setTextColor(ContextCompat.getColor(this, R.color.m3_error))
        line.amount.text = amount
        if (onClick != null) line.row.setButton(onClick) else line.row.background = null
    }

    private fun addAccount(
        mapping: AccountMapping,
        account: LedgerAccount,
        amount: Long,
        currency: String,
    ) {
        val values = mapping.fieldsFor(account).map { mapping[it] }
        val isMissing = values.any { it == null }
        addLine(
            title = lineName(account),
            caption = if (isMissing) {
                getString(R.string.accounting_line_missing)
            } else {
                values.joinToString(", ")
            },
            amount = AccountingText.amount(amount, currency),
            isMissing = isMissing,
        ) { edit(mapping, account, currency) }
    }

    private fun lineName(account: LedgerAccount): String = when (account) {
        LedgerAccount.BitcoinReceived -> getString(R.string.accounting_field_bitcoin)
        LedgerAccount.CardClearing -> getString(R.string.accounting_field_card)
        else -> AccountingText.account(this, account)
    }

    private fun isSuggested(mapping: AccountMapping, account: LedgerAccount, currency: String) =
        mapping.account(account) ==
            settings.suggestion(mapping.program, currency, MappingField.Account(account))

    private fun edit(mapping: AccountMapping, account: LedgerAccount, currency: String) {
        AccountingLineSheet.show(
            supportFragmentManager,
            title = lineName(account),
            help = getString(R.string.accounting_account_sales_other_help)
                .takeIf { account == LedgerAccount.SalesWithoutVatDetails },
            fields = mapping.fieldsFor(account).map { field ->
                AccountingLineSheet.Field(
                    key = field.key,
                    label = getString(
                        when {
                            field !is MappingField.Account -> R.string.accounting_field_tax_rate
                            program == AccountingProgram.XERO -> R.string.accounting_field_code
                            else -> R.string.accounting_field_account_name
                        }
                    ),
                    value = mapping[field],
                    suggestion = settings.suggestion(program, currency, field),
                )
            },
        )
    }

    private fun pickCountry(currency: String) {
        val countries = XeroCountry.entries
        pick(
            getString(R.string.accounting_country),
            countries.map { AccountingText.country(this, it) },
            countries.indexOf(settings.xeroCountry(currency)),
        ) { settings.setXeroCountry(currency, countries[it]) }
    }

    private fun pickDates(currency: String, example: LedgerDay) {
        val formats = FileDateFormat.entries
        pick(
            getString(R.string.accounting_dates_title, program.displayName),
            formats.map { it.format(example) },
            formats.indexOf(settings.dateFormat(currency)),
        ) { settings.setDateFormat(currency, formats[it]) }
    }

    private fun pick(title: String, options: List<String>, selected: Int, onPick: (Int) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(options.toTypedArray(), selected) { dialog, index ->
                onPick(index)
                dialog.dismiss()
                renderStep()
            }
            .show()
    }

    private fun fileName(): String {
        val months = chosen()?.entries.orEmpty().map { it.month.iso }
        val period = listOf(months.first(), months.last()).distinct().joinToString("-to-")
        return "numo-${program.key}-$period.csv"
    }

    private fun save(uri: Uri) {
        lifecycleScope.launch {
            val isSaved = withContext(ioDispatcher) { write(uri) }
            if (!isSaved) {
                Toast.makeText(
                    this@AccountingExportActivity, R.string.accounting_save_failed, Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            loadJob?.join()
            savedFile = uri
            showStep(Step.FINISH)
        }
    }

    /** Writes the file and remembers its months. */
    private fun write(uri: Uri): Boolean = try {
        // Read again: the app may have been closed while the file was being named
        val ledger = readBooks().only(ticked.orEmpty())
        val currency = ledger.currency ?: throw IOException("Nothing to save")
        val csv = JournalCsvWriter(settings.mapping(program, currency)) { AccountingText.account(this, it) }
            .write(ledger)
        contentResolver.openOutputStream(uri, "wt")
            ?.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
            ?: throw IOException("No stream for the chosen file")
        val now = System.currentTimeMillis()
        settings.addSavedMonths(ledger.entries.map { SavedMonth(program, it.month, currency, now) })
        true
    } catch (e: Exception) {
        Log.e(TAG, "Couldn't save the accounting export", e)
        false
    }

    // endregion

    // region Step 4, what to do with it

    /** [details] are for example accounts to add with their type, or months with their total. */
    private class Todo(val text: String, val details: List<Pair<String, String>> = emptyList())

    private fun renderFinish(ledger: Ledger, currency: String) = with(binding.finishStep) {
        finishIntro.text = getString(R.string.accounting_finish_in, program.displayName)
        todos.removeAllViews()
        todosFor(ledger, currency).forEachIndexed { index, todo ->
            val row = ItemAccountingStepBinding.inflate(layoutInflater, todos, true)
            row.number.text = (index + 1).toString()
            row.text.text = todo.text
            row.details.isVisible = todo.details.isNotEmpty()
            todo.details.forEach { (name, value) ->
                val detail = ItemAccountingDetailBinding.inflate(layoutInflater, row.details, true)
                detail.name.text = name
                detail.value.text = value
            }
        }
    }

    private fun todosFor(ledger: Ledger, currency: String): List<Todo> = buildList {
        val accounts = newAccounts(ledger, currency)
        if (accounts.isNotEmpty()) add(Todo(getString(R.string.accounting_step_accounts), accounts))
        if (program == AccountingProgram.QUICKBOOKS) {
            add(Todo(getString(R.string.accounting_step_quickbooks_numbers)))
            add(Todo(getString(R.string.accounting_step_quickbooks_import)))
            val hasVat = ledger.entries.any { entry ->
                entry.lines.any { it.account is LedgerAccount.OutputVat }
            }
            if (hasVat) add(Todo(getString(R.string.accounting_step_quickbooks_vat)))
            add(bankTodo(ledger, currency))
            return@buildList
        }
        add(Todo(getString(R.string.accounting_step_xero_import)))
        // What Xero shows as a journal's total: all of one side
        val totals = ledger.entries.map { entry ->
            val debits = program.linesFor(entry).filter { it.amount > 0 }.sumOf { it.amount }
            AccountingText.month(this@AccountingExportActivity, entry.month) to
                AccountingText.amount(debits, currency)
        }
        val total = totals.singleOrNull()?.second
        if (total != null) {
            add(Todo(getString(R.string.accounting_step_xero_accounts)))
            add(Todo(getString(R.string.accounting_step_xero_check, total)))
        } else {
            add(Todo(getString(R.string.accounting_step_xero_accounts_each)))
            add(Todo(getString(R.string.accounting_step_xero_post), totals))
        }
        add(bankTodo(ledger, currency))
    }

    /**
     * The import leaves the money in accounts where it waits for the bank. Programs can't match it
     * by themselves, as a payout has its fee taken off and sold bitcoin has another price.
     */
    private fun bankTodo(ledger: Ledger, currency: String): Todo {
        val mapping = settings.mapping(program, currency)
        return Todo(
            getString(R.string.accounting_step_bank),
            listOf(LedgerAccount.CardClearing, LedgerAccount.BitcoinReceived)
                .filter { ledger.totalOf(it) != 0L }
                .map { lineName(it) to mapping.account(it).orEmpty() },
        )
    }

    /** Numo's own accounts in the file, with their type. One the merchant chose exists already. */
    private fun newAccounts(ledger: Ledger, currency: String): List<Pair<String, String>> {
        val mapping = settings.mapping(program, currency)
        val isXero = program == AccountingProgram.XERO
        return ledger.entries.flatMap(program::linesFor).map { it.account }
            .filter { it !is LedgerAccount.OutputVat && isSuggested(mapping, it, currency) }
            .sortedBy(LedgerBuilder::order)
            .distinctBy { mapping.account(it) }
            .mapNotNull { account ->
                // In the words of the program, so that they can be found there
                val type = when (account) {
                    LedgerAccount.BitcoinReceived, LedgerAccount.CardClearing ->
                        if (isXero) "Current Asset" else "Current assets"
                    LedgerAccount.Rounding -> return@mapNotNull null
                    else -> if (isXero) "Revenue" else "Income"
                }
                val name = StandardAccounts.nameOf(account)
                (if (isXero) "${mapping.account(account)}, $name" else "$name") to type
            }
    }

    /** The import usually happens on a computer, so the steps go with the file. */
    private fun share() {
        val uri = savedFile ?: return
        val ledger = chosen() ?: return
        val name = fileName()
        val steps = todosFor(ledger, ledger.currency ?: return).withIndex().joinToString("\n") { (index, todo) ->
            val details = todo.details.joinToString("") { (name, value) -> "\n   $name, $value" }
            "${index + 1}. ${todo.text}$details"
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, name)
            putExtra(Intent.EXTRA_TEXT, steps)
            clipData = ClipData.newRawUri(name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(send, null))
        } catch (e: SecurityException) {
            // The permission for the file ends with the app, but Android can bring this step back
            Log.e(TAG, "No access to the saved file any more", e)
            Toast.makeText(this, R.string.accounting_share_failed, Toast.LENGTH_LONG).show()
        }
    }

    // endregion

    companion object {
        private const val TAG = "AccountingExport"
        private const val STATE_STEP = "step"
        private const val STATE_CURRENCY = "currency"
        private const val STATE_MONTHS = "months"
        private const val STATE_PROGRAM = "program"
        private const val STATE_FILE = "file"

        @Volatile
        var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

        fun intent(context: Context) =
            Intent(context, AccountingExportActivity::class.java)
    }
}
