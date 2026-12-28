package com.electricdreams.numo.ui.util

import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat

import com.electricdreams.numo.R

/**
 * How a withdrawal reads in a list, in Activity and on the Withdraw hub alike. Its own icon
 * says whether the money went, is still going, or didn't go, so no corner badge is needed;
 * and only money that has left, or may still leave, is signed.
 */
object WithdrawalRows {

    enum class State(
        @DrawableRes val icon: Int,
        @ColorRes val iconTint: Int,
        @StringRes val label: Int?,
        @ColorRes val labelColor: Int,
    ) {
        SENT(R.drawable.ic_arrow_up_send, R.color.color_text_primary, null, R.color.color_text_primary),
        PENDING(R.drawable.ic_clock_small, R.color.color_warning, R.string.auto_withdraw_status_pending, R.color.color_warning),
        FAILED(R.drawable.ic_close, R.color.color_error, R.string.auto_withdraw_status_failed, R.color.color_error),
    }

    fun state(isPending: Boolean, isFailed: Boolean): State = when {
        isFailed -> State.FAILED
        isPending -> State.PENDING
        else -> State.SENT
    }

    /** Binds the icon, the amount ([formattedAmount] unsigned) and the status line under it. */
    fun bind(icon: ImageView, amount: TextView, status: TextView, state: State, formattedAmount: String) {
        val context = icon.context
        icon.setImageResource(state.icon)
        icon.imageTintList = ContextCompat.getColorStateList(context, state.iconTint)

        // A failed withdrawal moved nothing: no minus sign, and the amount steps back.
        if (state == State.FAILED) {
            amount.text = formattedAmount
            amount.setTextColor(context.getColor(R.color.color_text_tertiary))
        } else {
            amount.text = context.getString(R.string.withdraw_recent_amount, formattedAmount)
            amount.setTextColor(context.getColor(R.color.color_text_primary))
        }

        val label = state.label
        if (label == null) {
            status.visibility = View.GONE
        } else {
            status.text = context.getString(label)
            status.setTextColor(context.getColor(state.labelColor))
            status.visibility = View.VISIBLE
        }
    }
}
