package com.electricdreams.numo.feature.items.handlers

import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.method.DigitsKeyListener
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.electricdreams.numo.R
import com.electricdreams.numo.core.model.AssetId
import com.electricdreams.numo.core.model.AtomicAmount
import com.electricdreams.numo.core.model.PriceType
import com.electricdreams.numo.core.model.UnitAmountFormatter
import com.electricdreams.numo.core.model.UnitDescriptor
import com.electricdreams.numo.core.model.UnitId
import com.electricdreams.numo.core.util.CurrencyManager
import com.electricdreams.numo.core.util.MintManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout
import java.math.BigDecimal

/**
 * Handles all pricing-related UI and logic including:
 * - Price type toggle (Fiat vs Bitcoin)
 * - VAT section management
 * - Price breakdown calculations
 * - Input validation for prices
 */
class PricingHandler(
    private val priceTypeToggle: MaterialButtonToggleGroup,
    private val btnPriceFiat: MaterialButton,
    private val btnPriceBitcoin: MaterialButton,
    private val priceUnitLayout: TextInputLayout,
    private val priceUnitInput: MaterialAutoCompleteTextView,
    private val priceUnitWarning: TextView,
    private val fiatPriceLayout: TextInputLayout,
    private val satsPriceLayout: TextInputLayout,
    private val priceInput: EditText,
    private val satsInput: EditText,
    private val vatSectionCard: View,
    private val switchVatEnabled: MaterialSwitch,
    private val vatFieldsContainer: LinearLayout,
    private val switchPriceIncludesVat: MaterialSwitch,
    private val vatRateInput: EditText,
    private val priceBreakdownContainer: LinearLayout,
    private val textNetPrice: TextView,
    private val textVatLabel: TextView,
    private val textVatAmount: TextView,
    private val textGrossPrice: TextView,
    private val currencyManager: CurrencyManager
) {
    private data class PriceUnitOption(
        val asset: AssetId, val label: String, val directlyChargeable: Boolean, val convertibleToSat: Boolean = false,
    )

    private var currentPriceType: PriceType = PriceType.FIAT
    private var unitAwareMode: Boolean = false
    private val priceUnitOptions = mutableListOf<PriceUnitOption>()
    private var selectedPriceAsset = AssetId.global(UnitId.of(currencyManager.getCurrentCurrency()))

    /**
     * Initializes pricing controls with listeners and validation.
     */
    fun initialize() {
        setupUnitSelection()
        setupPriceTypeToggle()
        setupVatSection()
        setupInputValidation()
        updateCurrencyDisplay()
        updateVatSectionVisibility()
    }

    /**
     * Gets the current price type selection.
     */
    fun getCurrentPriceType(): PriceType = currentPriceType

    fun getSelectedUnitDescriptor(): UnitDescriptor = UnitDescriptor.defaultFor(selectedPriceAsset.unit)

    /**
     * Sets the current price type (used when loading existing item data).
     */
    fun setCurrentPriceType(priceType: PriceType) {
        val targetUnit = if (priceType == PriceType.FIAT) UnitId.of(currencyManager.getCurrentCurrency()) else UnitId.SAT
        if (unitAwareMode) {
            priceUnitOptions.firstOrNull { it.asset.unit == targetUnit }?.let { selectUnitOption(it); return }
        }
        currentPriceType = priceType
        selectedPriceAsset = AssetId.global(targetUnit)
        priceTypeToggle.check(if (priceType == PriceType.FIAT) R.id.btn_price_fiat else R.id.btn_price_bitcoin)
        updatePriceInputVisibility()
        updateCurrencyDisplay()
        updateVatSectionVisibility()
    }

    fun setSelectedPriceAsset(asset: AssetId) {
        if (!unitAwareMode && (asset == AssetId.global(UnitId.SAT) || asset == AssetId.global(UnitId.of(currencyManager.getCurrentCurrency())))) {
            setCurrentPriceType(if (asset.unit.isSat) PriceType.SATS else PriceType.FIAT)
            return
        }
        if (!unitAwareMode) {
            unitAwareMode = true
            priceTypeToggle.visibility = View.GONE
            priceUnitLayout.visibility = View.VISIBLE
        }
        val option = priceUnitOptions.firstOrNull { it.asset == asset }
            ?: PriceUnitOption(asset, unsupportedOptionLabel(asset), directlyChargeable = false).also {
                priceUnitOptions.add(it); refreshUnitAdapter()
            }
        selectUnitOption(option)
    }

    /**
     * Gets the VAT rate from the input field.
     */
    fun getVatRate(): Int = vatRateInput.text.toString().toIntOrNull() ?: 0

    /**
     * Gets whether VAT is enabled.
     */
    fun isVatEnabled(): Boolean = switchVatEnabled.isChecked

    /**
     * Gets whether the entered price includes VAT.
     */
    fun isPriceIncludesVat(): Boolean = switchPriceIncludesVat.isChecked

    /**
     * Gets the entered fiat price as a Double.
     * Normalizes comma decimal separator to period.
     */
    fun getEnteredFiatPrice(): Double {
        val priceStr = priceInput.text.toString().trim().replace(",", ".")
        return priceStr.toDoubleOrNull() ?: 0.0
    }

    /**
     * Gets the entered sats price as a Long.
     */
    fun getEnteredSatsPrice(): Long {
        val satsStr = satsInput.text.toString().trim()
        return satsStr.toLongOrNull() ?: 0L
    }

    fun getEnteredAtomicAmount(): AtomicAmount {
        val raw = (if (currentPriceType == PriceType.SATS) satsInput else priceInput).text.toString().trim().replace(",", ".")
        return AtomicAmount.fromMajorUnits(raw.toBigDecimalOrNull() ?: BigDecimal.ZERO, selectedPriceAsset, getSelectedUnitDescriptor())
    }

    /**
     * Sets VAT-related fields (used when loading existing item data).
     */
    fun setVatFields(vatEnabled: Boolean, vatRate: Int, priceIncludesVat: Boolean) {
        switchVatEnabled.isChecked = vatEnabled
        vatFieldsContainer.visibility = if (vatEnabled) View.VISIBLE else View.GONE
        priceBreakdownContainer.visibility = if (vatEnabled) View.VISIBLE else View.GONE
        vatRateInput.setText(vatRate.toString())
        switchPriceIncludesVat.isChecked = priceIncludesVat
        updateVatSectionVisibility()
        updatePriceBreakdown()
    }

    /**
     * Sets the fiat price input value (used when loading existing item data).
     */
    fun setFiatPrice(price: Double) {
        priceInput.setText(BigDecimal.valueOf(price).setScale(getSelectedUnitDescriptor().fractionDigits, java.math.RoundingMode.HALF_UP).toPlainString())
    }

    /**
     * Sets the sats price input value (used when loading existing item data).
     */
    fun setSatsPrice(sats: Long) {
        satsInput.setText(sats.toString())
    }

    fun setAtomicPrice(amount: AtomicAmount) {
        setSelectedPriceAsset(amount.asset)
        val descriptor = getSelectedUnitDescriptor()
        val display = amount.toMajorUnits(descriptor).setScale(descriptor.fractionDigits).toPlainString()
        (if (amount.unit.isSat) satsInput else priceInput).setText(display)
    }

    fun updateCurrencyDisplay() {
        val descriptor = getSelectedUnitDescriptor()
        if (!unitAwareMode && currentPriceType == PriceType.FIAT) {
            fiatPriceLayout.prefixText = currencyManager.getCurrentSymbol()
            fiatPriceLayout.suffixText = currencyManager.getCurrentCurrency()
            return
        }
        fiatPriceLayout.prefixText = descriptor.symbol.takeIf { it != descriptor.displayCode }
        fiatPriceLayout.suffixText = descriptor.displayCode
        fiatPriceLayout.hint = if (descriptor.fractionDigits == 0) "0" else "0." + "0".repeat(descriptor.fractionDigits)
    }

    /**
     * Validates the fiat price format (max 2 decimal places, accepts . or , as separator).
     */
    fun isValidFiatPrice(price: String): Boolean {
        val d = getSelectedUnitDescriptor().fractionDigits
        val pattern = (if (d == 0) "^\\d+$" else "^(?:\\d+(?:[.,]\\d{0,$d})?|[.,]\\d{1,$d})$").toRegex()
        return pattern.matches(price)
    }

    fun showPricePrecisionError() {
        (if (currentPriceType == PriceType.SATS) satsPriceLayout else fiatPriceLayout).error = getPricePrecisionError()
    }

    private fun getPricePrecisionError(): String {
        val d = getSelectedUnitDescriptor().fractionDigits
        return if (d == 0) priceInput.context.getString(R.string.item_entry_error_price_whole_number)
        else priceInput.context.getString(R.string.item_entry_error_price_decimals, d)
    }

    /**
     * Gets the fiat price input EditText for error handling.
     */
    fun getPriceInput(): EditText = priceInput

    /**
     * Gets the sats price input EditText for error handling.
     */
    fun getSatsInput(): EditText = satsInput

    private fun setupUnitSelection() {
        val context = priceInput.context
        val mintManager = MintManager.getInstance(context)
        val supportedAssets = mintManager.getSupportedChargeAssets()
        unitAwareMode = !(supportedAssets.size == 1 && supportedAssets.single().unit.isSat)
        if (!unitAwareMode) {
            priceUnitLayout.visibility = View.GONE
            priceUnitWarning.visibility = View.GONE
            return
        }
        supportedAssets.forEach { asset ->
            priceUnitOptions.add(PriceUnitOption(asset, UnitAmountFormatter.assetLabel(asset), directlyChargeable = true))
        }
        val currentFiat = UnitId.of(currencyManager.getCurrentCurrency())
        if (supportedAssets.any { it.unit.isSat } && priceUnitOptions.none { it.asset.unit == currentFiat }) {
            val code = UnitDescriptor.defaultFor(currentFiat).displayCode
            priceUnitOptions.add(PriceUnitOption(
                AssetId.global(currentFiat), context.getString(R.string.item_entry_local_currency_conversion_label, code),
                directlyChargeable = false, convertibleToSat = true,
            ))
        }
        if (priceUnitOptions.isEmpty()) {
            val fallback = AssetId.global(UnitId.ofOrNull(mintManager.getPreferredUnit()) ?: UnitId.SAT)
            priceUnitOptions.add(PriceUnitOption(fallback, unsupportedOptionLabel(fallback), directlyChargeable = false))
        }
        val preferredUnit = UnitId.ofOrNull(mintManager.getPreferredUnit())
        priceUnitOptions.sortWith(compareBy<PriceUnitOption> { if (it.asset.unit == preferredUnit) 0 else 1 }.thenBy { it.label })
        refreshUnitAdapter()
        priceUnitLayout.visibility = View.VISIBLE
        priceTypeToggle.visibility = View.GONE
        selectUnitOption(priceUnitOptions.first())
    }

    private fun refreshUnitAdapter() {
        priceUnitInput.setAdapter(ArrayAdapter(priceUnitInput.context, android.R.layout.simple_list_item_1, priceUnitOptions.map { it.label }))
        priceUnitInput.setOnItemClickListener { _, _, position, _ -> priceUnitOptions.getOrNull(position)?.let(::selectUnitOption) }
    }

    private fun selectUnitOption(option: PriceUnitOption) {
        selectedPriceAsset = option.asset
        currentPriceType = if (option.asset.unit.isSat) PriceType.SATS else PriceType.FIAT
        priceUnitInput.setText(option.label, false)
        updatePriceInputVisibility()
        updateCurrencyDisplay()
        val warning = when {
            !option.directlyChargeable && !option.convertibleToSat -> R.string.item_entry_unsupported_unit_warning
            UnitDescriptor.defaultFor(option.asset.unit).requiresIssuerScope -> R.string.item_entry_custom_unit_warning
            else -> null
        }
        priceUnitWarning.visibility = if (warning == null) View.GONE else View.VISIBLE
        warning?.let(priceUnitWarning::setText)
        updatePriceBreakdown()
    }

    private fun unsupportedOptionLabel(asset: AssetId): String =
        if (asset.issuerScope != null) UnitAmountFormatter.assetLabel(asset)
        else priceInput.context.getString(R.string.item_entry_unscoped_unit_label, UnitDescriptor.defaultFor(asset.unit).displayCode)

    private fun setupPriceTypeToggle() {
        if (!unitAwareMode) {
            priceTypeToggle.visibility = View.VISIBLE
            priceTypeToggle.check(R.id.btn_price_fiat)
            currentPriceType = PriceType.FIAT
            selectedPriceAsset = AssetId.global(UnitId.of(currencyManager.getCurrentCurrency()))
        }

        priceTypeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked && !unitAwareMode) {
                when (checkedId) {
                    R.id.btn_price_fiat -> {
                        currentPriceType = PriceType.FIAT
                        selectedPriceAsset = AssetId.global(UnitId.of(currencyManager.getCurrentCurrency()))
                    }
                    R.id.btn_price_bitcoin -> {
                        currentPriceType = PriceType.SATS
                        selectedPriceAsset = AssetId.global(UnitId.SAT)
                    }
                }
                updatePriceInputVisibility()
                updateCurrencyDisplay()
                updateVatSectionVisibility()
            }
        }
        updatePriceInputVisibility()
    }

    private fun updatePriceInputVisibility() {
        fiatPriceLayout.visibility = if (currentPriceType == PriceType.FIAT) View.VISIBLE else View.GONE
        satsPriceLayout.visibility = if (currentPriceType == PriceType.SATS) View.VISIBLE else View.GONE
        // Preserve pasted decimals for validation; request integer keypad for whole-number units.
        priceInput.keyListener = DigitsKeyListener.getInstance("0123456789.,")
        priceInput.setRawInputType(
            InputType.TYPE_CLASS_NUMBER or if (getSelectedUnitDescriptor().fractionDigits > 0) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0,
        )
        updateWholeNumberError()
    }

    private fun setupVatSection() {
        // VAT rate input - integers only (0-99)
        vatRateInput.filters = arrayOf(InputFilter.LengthFilter(2))
        vatRateInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updatePriceBreakdown()
            }
        })

        // VAT enabled toggle
        switchVatEnabled.setOnCheckedChangeListener { _, isChecked ->
            vatFieldsContainer.visibility = if (isChecked) View.VISIBLE else View.GONE
            priceBreakdownContainer.visibility = if (isChecked) View.VISIBLE else View.GONE
            updatePriceBreakdown()
        }

        // Price includes VAT toggle
        switchPriceIncludesVat.setOnCheckedChangeListener { _, _ ->
            updatePriceBreakdown()
        }
    }

    private fun updateVatSectionVisibility() {
        // VAT section is always visible for both fiat and Bitcoin prices
        vatSectionCard.visibility = View.VISIBLE

        // Show breakdown when VAT is enabled
        priceBreakdownContainer.visibility = if (switchVatEnabled.isChecked) View.VISIBLE else View.GONE
    }

    private fun updatePriceBreakdown() {
        val layout = if (currentPriceType == PriceType.SATS) satsPriceLayout else fiatPriceLayout
        val overflowError = priceInput.context.getString(R.string.item_entry_error_price_too_large)
        if (layout.error == overflowError) layout.error = null
        if (!switchVatEnabled.isChecked) {
            priceBreakdownContainer.visibility = View.GONE
            return
        }

        priceBreakdownContainer.visibility = View.VISIBLE

        val entered = runCatching { getEnteredAtomicAmount() }.getOrElse { AtomicAmount.zero(selectedPriceAsset) }
        val breakdown = try {
            VatCalculator.calculateAtomicBreakdown(entered, getSelectedUnitDescriptor(), getVatRate(), switchPriceIncludesVat.isChecked)
        } catch (e: ArithmeticException) {
            Log.w(TAG, "VAT preview exceeds the supported amount", e)
            layout.error = overflowError
            priceBreakdownContainer.visibility = View.GONE
            return
        }

        textNetPrice.text = breakdown.netPrice
        textVatLabel.text = breakdown.vatLabel
        textVatAmount.text = breakdown.vatAmount
        textGrossPrice.text = breakdown.grossPrice
    }

    private fun setupInputValidation() {
        // Fiat price input - allow both . and , as decimal separators, max 2 decimal places
        priceInput.addTextChangedListener(object : TextWatcher {
            private var current = ""

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

            override fun afterTextChanged(s: Editable?) {
                if (s.toString() != current) {
                    priceInput.removeTextChangedListener(this)
                    val original = s.toString()
                    val digits = getSelectedUnitDescriptor().fractionDigits
                    val sep = if (digits > 0) original.indexOfFirst { it == '.' || it == ',' } else -1
                    val sanitized = if (sep >= 0) original.substring(0, minOf(original.length, sep + digits + 1)) else original
                    if (sanitized != original) {
                        priceInput.setText(sanitized)
                        priceInput.setSelection(sanitized.length)
                    }
                    current = priceInput.text.toString()
                    priceInput.addTextChangedListener(this)
                    updateWholeNumberError()

                    // Update VAT breakdown in real-time
                    updatePriceBreakdown()
                }
            }
        })

        // Sats input - integers only (already set in XML with inputType="number")
        satsInput.filters = arrayOf(InputFilter { source, start, end, dest, dstart, dend ->
            // Only allow digits
            for (i in start until end) {
                if (!Character.isDigit(source[i])) {
                    return@InputFilter ""
                }
            }
            null
        })

        // Add text watcher for sats input to update VAT breakdown
        satsInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updatePriceBreakdown()
            }
        })
    }

    private fun updateWholeNumberError() {
        fiatPriceLayout.error = if (getSelectedUnitDescriptor().fractionDigits == 0 && priceInput.text.any { it == '.' || it == ',' }) {
            getPricePrecisionError()
        } else null
    }

    companion object {
        private const val TAG = "PricingHandler"
    }
}
