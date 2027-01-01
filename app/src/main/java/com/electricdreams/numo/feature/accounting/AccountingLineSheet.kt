package com.electricdreams.numo.feature.accounting

import android.content.DialogInterface
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.setFragmentResult
import com.electricdreams.numo.R
import com.electricdreams.numo.databinding.SheetAccountingLineBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

/** Changes the account, and for Xero the tax rate, that one line of the file goes to. */
class AccountingLineSheet : BottomSheetDialogFragment() {

    /** [suggestion] comes back when the field is left empty. */
    class Field(val key: String, val label: String, val value: String?, val suggestion: String?)

    override fun getTheme(): Int = R.style.Theme_Numo_SettingsInput

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val binding = SheetAccountingLineBinding.inflate(inflater, container, false)
        val args = requireArguments()
        val keys = args.getStringArray(ARG_KEYS).orEmpty()
        val labels = args.getStringArray(ARG_LABELS).orEmpty()
        val values = args.getStringArray(ARG_VALUES).orEmpty()
        val suggestions = args.getStringArray(ARG_SUGGESTIONS).orEmpty()

        binding.title.text = args.getString(ARG_TITLE)
        binding.help.text = args.getString(ARG_HELP)
        binding.help.isVisible = args.getString(ARG_HELP) != null

        val rows = listOf(binding.first, binding.second)
        rows.drop(keys.size).forEach { it.root.isVisible = false }
        val shown = rows.take(keys.size)
        fun done() {
            val changed = shown.mapIndexed { index, row ->
                row.input.text?.toString().orEmpty().trim().takeIf { it != suggestions[index] }.orEmpty()
            }
            setFragmentResult(
                REQUEST, bundleOf(RESULT_KEYS to keys, RESULT_VALUES to changed.toTypedArray()),
            )
            dismiss()
        }
        shown.forEachIndexed { index, row ->
            row.root.hint = labels[index]
            row.root.helperText = suggestions[index].takeIf { it.isNotEmpty() }
                ?.let { getString(R.string.accounting_field_suggestion, it) }
            // The fields share one ID, so Android would restore the last one's text into both
            row.input.isSaveEnabled = false
            row.input.setText(savedInstanceState?.getStringArray(ARG_VALUES)?.get(index) ?: values[index])
        }
        shown.last().input.apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, _, event ->
                // A physical Enter key comes twice, once for the press and once for the release
                if (event == null || event.action == KeyEvent.ACTION_DOWN) done()
                true
            }
        }
        binding.closeButton.setOnClickListener { dismiss() }
        binding.doneButton.setOnClickListener { done() }
        inputs = { shown.map { it.input.text?.toString().orEmpty() }.toTypedArray() }
        return binding.root
    }

    private var inputs: (() -> Array<String>)? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArray(ARG_VALUES, inputs?.invoke())
    }

    override fun onDismiss(dialog: DialogInterface) {
        inputs = null
        super.onDismiss(dialog)
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    companion object {
        const val REQUEST = "accounting_line"
        const val RESULT_KEYS = "keys"
        const val RESULT_VALUES = "values"

        private const val TAG = "AccountingLineSheet"
        private const val ARG_TITLE = "title"
        private const val ARG_HELP = "help"
        private const val ARG_KEYS = "keys"
        private const val ARG_LABELS = "labels"
        private const val ARG_VALUES = "values"
        private const val ARG_SUGGESTIONS = "suggestions"

        fun show(fragmentManager: FragmentManager, title: String, help: String?, fields: List<Field>) {
            fun each(text: (Field) -> String?) = fields.map { text(it).orEmpty() }.toTypedArray()
            AccountingLineSheet().apply {
                arguments = bundleOf(
                    ARG_TITLE to title,
                    ARG_HELP to help,
                    ARG_KEYS to each { it.key },
                    ARG_LABELS to each { it.label },
                    ARG_VALUES to each { it.value },
                    ARG_SUGGESTIONS to each { it.suggestion },
                )
            }.show(fragmentManager, TAG)
        }
    }
}
