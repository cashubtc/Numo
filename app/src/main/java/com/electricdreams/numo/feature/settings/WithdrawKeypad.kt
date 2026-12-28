package com.electricdreams.numo.feature.settings

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.util.TypedValue
import android.view.LayoutInflater
import android.widget.Button
import android.widget.GridLayout

import com.electricdreams.numo.R
import com.electricdreams.numo.util.getVibrator
import com.electricdreams.numo.util.vibrateCompat

/**
 * The POS keypad's keys and feel (keypad_button_green_screen, the same click), for a sat amount.
 * Max takes C's place; a long press on delete clears the amount, as on most phone keypads.
 */
class WithdrawKeypad(
    private val context: Context,
    keypad: GridLayout,
    private val onChanged: (Long) -> Unit,
    private val maxProvider: () -> Long,
    /** Max changed the amount: the whole number was replaced at once, not typed. */
    private val onMax: () -> Unit = {},
) {

    private val digits = StringBuilder()
    private val vibrator = context.getVibrator()
    private var maxKey: Button? = null

    /** Sats typed so far. */
    val value: Long get() = digits.toString().toLongOrNull() ?: 0L

    init {
        val inflater = LayoutInflater.from(context)
        KEYS.forEach { key ->
            val button = inflater.inflate(R.layout.keypad_button_green_screen, keypad, false) as Button
            button.text = if (key == KEY_MAX) context.getString(R.string.withdraw_amount_max) else key
            // The POS paints its keys in the till's theme; here they take the settings ink.
            button.setTextColor(context.getColor(R.color.color_text_primary))
            if (key == KEY_DELETE) button.contentDescription = context.getString(R.string.withdraw_keypad_delete)
            if (key == KEY_MAX) {
                // A word, not a digit: smaller, unpadded and on one line, so it fits a 320dp
                // phone and the largest font where the 28sp digits leave it no room.
                button.setTextSize(TypedValue.COMPLEX_UNIT_SP, MAX_KEY_TEXT_SP)
                button.setPadding(0, 0, 0, 0)
                button.isSingleLine = true
                maxKey = button
            }
            button.setOnClickListener {
                click()
                press(key)
            }
            if (key == KEY_DELETE) {
                // Returning true gives the system's own long-press haptic; no second click.
                button.setOnLongClickListener {
                    set(0)
                    true
                }
            }
            button.layoutParams = GridLayout.LayoutParams().apply {
                width = 0
                height = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                rowSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(4, 2, 4, 2)
            }
            keypad.addView(button)
        }
    }

    /** Max is off while nothing can be sent, so a tap never silently does nothing. */
    fun setMaxEnabled(enabled: Boolean) {
        maxKey?.isEnabled = enabled
        maxKey?.alpha = if (enabled) 1f else DISABLED_ALPHA
    }

    /** Replaces the amount, for Max and for an invoice that carries its own. */
    fun set(sats: Long) {
        digits.clear()
        if (sats > 0) digits.append(sats)
        onChanged(value)
    }

    private fun press(key: String) {
        when (key) {
            KEY_MAX -> {
                val before = value
                set(maxProvider())
                // Only a real change counts, so tapping Max again replays nothing.
                if (value != before) onMax()
            }
            KEY_DELETE -> {
                if (digits.isNotEmpty()) digits.setLength(digits.length - 1)
                onChanged(value)
            }
            else -> {
                // Nine digits, as on the POS: more than all the bitcoin there is in sats.
                if (digits.length < MAX_DIGITS && !(digits.isEmpty() && key == "0")) digits.append(key)
                onChanged(value)
            }
        }
    }

    /** The POS keypad's click. */
    private fun click() {
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        } else {
            v.vibrateCompat(VIBRATE_MS)
        }
    }

    companion object {
        private const val KEY_MAX = "max"
        private const val KEY_DELETE = "<"
        private const val MAX_DIGITS = 9
        private const val VIBRATE_MS = 20L
        private const val MAX_KEY_TEXT_SP = 18f
        private const val DISABLED_ALPHA = 0.38f
        private val KEYS = listOf(
            "1", "2", "3",
            "4", "5", "6",
            "7", "8", "9",
            KEY_MAX, "0", KEY_DELETE,
        )
    }
}
