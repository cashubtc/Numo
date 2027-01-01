package com.electricdreams.numo.feature.accounting

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.os.bundleOf
import androidx.fragment.app.FragmentManager
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.Ledger
import com.electricdreams.numo.databinding.ItemAccountingStepBinding
import com.electricdreams.numo.databinding.SheetAccountingSavedBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

/**
 * What to do with the file that was just saved. The import usually happens on a computer, often
 * the accountant's, so the file can be sent from here and the steps go with it.
 */
class AccountingSavedSheet : BottomSheetDialogFragment() {

    override fun getTheme(): Int = R.style.Theme_Numo_BottomSheet

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val binding = SheetAccountingSavedBinding.inflate(inflater, container, false)
        val steps = steps()
        steps.forEachIndexed { index, step ->
            ItemAccountingStepBinding.inflate(inflater, binding.steps, true).apply {
                number.text = (index + 1).toString()
                text.text = step
            }
        }
        binding.closeButton.setOnClickListener { dismiss() }
        binding.shareButton.setOnClickListener { share(steps) }
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    private fun steps(): List<String> {
        val args = requireArguments()
        if (args.getString(ARG_PROGRAM) == AccountingProgram.QUICKBOOKS.key) {
            return listOfNotNull(
                getString(R.string.accounting_step_quickbooks_numbers),
                getString(R.string.accounting_step_quickbooks_import),
                getString(R.string.accounting_step_quickbooks_vat).takeIf { args.getBoolean(ARG_HAS_VAT) },
            )
        }
        val journalTotal = args.getString(ARG_JOURNAL_TOTAL)
        return if (journalTotal != null) {
            listOf(
                getString(R.string.accounting_step_xero_import),
                getString(R.string.accounting_step_xero_accounts),
                getString(R.string.accounting_step_xero_check, journalTotal),
            )
        } else {
            listOf(
                getString(R.string.accounting_step_xero_import),
                getString(R.string.accounting_step_xero_accounts_each),
                getString(R.string.accounting_step_xero_post),
            )
        }
    }

    private fun share(steps: List<String>) {
        val args = requireArguments()
        val uri = Uri.parse(args.getString(ARG_URI))
        val name = args.getString(ARG_FILE_NAME)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, name)
            putExtra(
                Intent.EXTRA_TEXT,
                steps.withIndex().joinToString("\n") { (index, step) -> "${index + 1}. $step" },
            )
            clipData = ClipData.newRawUri(name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(send, null))
        } catch (e: SecurityException) {
            // The permission for the file ends with the app, but Android can bring this sheet back
            Log.e(TAG, "No access to the saved file any more", e)
            Toast.makeText(requireContext(), R.string.accounting_share_failed, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val TAG = "AccountingSavedSheet"
        private const val ARG_URI = "uri"
        private const val ARG_FILE_NAME = "file_name"
        private const val ARG_PROGRAM = "program"
        /** Only set when the file holds a single journal */
        private const val ARG_JOURNAL_TOTAL = "journal_total"
        private const val ARG_HAS_VAT = "has_vat"

        fun show(
            fragmentManager: FragmentManager,
            uri: Uri,
            fileName: String,
            program: AccountingProgram,
            ledger: Ledger,
        ) {
            // What the accounting program shows as the journal's total: all of one side
            val journalTotal = ledger.entries.singleOrNull()?.let { entry ->
                val debits = program.linesFor(entry).filter { it.amount > 0 }.sumOf { it.amount }
                AccountingText.amount(debits, entry.currency)
            }
            AccountingSavedSheet().apply {
                arguments = bundleOf(
                    ARG_URI to uri.toString(),
                    ARG_FILE_NAME to fileName,
                    ARG_PROGRAM to program.key,
                    ARG_JOURNAL_TOTAL to journalTotal,
                    ARG_HAS_VAT to (ledger.totalVat != 0L),
                )
            }.show(fragmentManager, TAG)
        }
    }
}
