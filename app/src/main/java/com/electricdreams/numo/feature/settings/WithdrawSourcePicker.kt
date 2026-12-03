package com.electricdreams.numo.feature.settings

import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Filter
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.databinding.ComponentWithdrawSourceBinding
import com.electricdreams.numo.databinding.ItemWithdrawSourceOptionBinding

/** A mint the merchant can withdraw from, with its current balance in sats. */
data class WithdrawSource(val mintUrl: String, val balance: Long)

/**
 * Drives the shared "From" field. Defaults to the best-funded mint (or the one the caller
 * asked for). With more than one funded mint the field opens a dropdown of them; with one
 * it simply names it.
 */
class WithdrawSourcePicker(
    private val activity: AppCompatActivity,
    private val binding: ComponentWithdrawSourceBinding,
    private val onChanged: (WithdrawSource?) -> Unit,
) {

    var current: WithdrawSource? = null
        private set

    private var funded: List<WithdrawSource> = emptyList()
    private var enabled = true
    private val mintManager = MintManager.getInstance(activity)
    private val adapter = SourceAdapter()

    init {
        binding.sourceInput.setAdapter(adapter)
        binding.sourceInput.setOnItemClickListener { _, _, position, _ ->
            adapter.getItem(position)?.let { select(it) }
        }
    }

    /** Loads balances; keeps the current mint when it still holds money. */
    fun load(preferredMintUrl: String? = current?.mintUrl) {
        activity.lifecycleScope.launch {
            val balances = try {
                withContext(Dispatchers.IO) { CashuWalletManager.getAllMintBalances() }
            } catch (e: Exception) {
                Log.e(TAG, "Unable to load mint balances", e)
                emptyMap()
            }
            funded = balances.filterValues { it > 0 }
                .map { (url, balance) -> WithdrawSource(url, balance) }
                .sortedByDescending { it.balance }
            val preferred = preferredMintUrl?.removeSuffix("/")
            select(funded.firstOrNull { it.mintUrl == preferred } ?: funded.firstOrNull())
        }
    }

    /** Locks the field while the screen is busy with the mint. */
    fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
        binding.sourceLayout.isEnabled = enabled && current != null
    }

    private fun select(source: WithdrawSource?) {
        current = source
        adapter.setSources(funded)

        // A dropdown with a single choice is noise, so one funded mint is just named.
        val canChoose = funded.size > 1
        binding.sourceLayout.endIconMode = if (canChoose) {
            TextInputLayout.END_ICON_DROPDOWN_MENU
        } else {
            TextInputLayout.END_ICON_NONE
        }
        binding.sourceInput.isFocusable = canChoose
        binding.sourceInput.isClickable = canChoose

        if (source == null) {
            binding.sourceInput.setText(activity.getString(R.string.withdraw_error_no_source), false)
            binding.sourceLayout.helperText = null
        } else {
            binding.sourceInput.setText(mintManager.getMintDisplayName(source.mintUrl), false)
            binding.sourceLayout.helperText = caption(source)
        }
        binding.sourceLayout.isEnabled = enabled && source != null
        onChanged(source)
    }

    private fun caption(source: WithdrawSource): String =
        WithdrawUi.sourceCaption(activity, source.mintUrl, source.balance, funded.map { it.mintUrl })

    /** Lists every funded mint; the field is not typed into, so nothing is filtered out. */
    private inner class SourceAdapter : ArrayAdapter<WithdrawSource>(activity, 0, mutableListOf()) {

        private var sources: List<WithdrawSource> = emptyList()

        private val showAll = object : Filter() {
            override fun performFiltering(constraint: CharSequence?) = FilterResults().apply {
                values = sources
                count = sources.size
            }

            override fun publishResults(constraint: CharSequence?, results: FilterResults?) =
                notifyDataSetChanged()
        }

        fun setSources(list: List<WithdrawSource>) {
            sources = list
            clear()
            addAll(list)
        }

        override fun getFilter(): Filter = showAll

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView?.let { ItemWithdrawSourceOptionBinding.bind(it) }
                ?: ItemWithdrawSourceOptionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            val source = getItem(position) ?: return row.root
            row.optionName.text = mintManager.getMintDisplayName(source.mintUrl)
            row.optionBalance.text = caption(source)
            return row.root
        }
    }

    companion object {
        private const val TAG = "WithdrawSourcePicker"
    }
}
