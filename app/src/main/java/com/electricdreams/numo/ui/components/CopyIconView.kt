package com.electricdreams.numo.ui.components

import android.content.Context
import android.graphics.drawable.TransitionDrawable
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView
import com.electricdreams.numo.R

/**
 * The copy icon of a row that copies when tapped anywhere. [confirm] turns it into a check for a
 * moment, so the tap is answered where it landed.
 */
class CopyIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AppCompatImageView(context, attrs, defStyleAttr) {

    /** Whether the check is showing in place of the copy icon */
    var isConfirming = false
        private set

    private val endConfirmation = Runnable { setConfirming(false) }

    init {
        setImageResource(R.drawable.ic_copy_to_check)
        (drawable as? TransitionDrawable)?.isCrossFadeEnabled = true
    }

    /** Shows the check. Called again while it shows, it stays for the full time once more. */
    fun confirm() {
        removeCallbacks(endConfirmation)
        setConfirming(true)
        postDelayed(endConfirmation, SHOWN_MS)
    }

    private fun setConfirming(confirming: Boolean) {
        if (confirming == isConfirming) return
        isConfirming = confirming
        // Turns around from wherever the fade is, so a tap while it fades back doesn't jump
        (drawable as? TransitionDrawable)?.reverseTransition(FADE_MS)
    }

    companion object {
        private const val FADE_MS = 150
        private const val SHOWN_MS = 2_000L
    }
}
