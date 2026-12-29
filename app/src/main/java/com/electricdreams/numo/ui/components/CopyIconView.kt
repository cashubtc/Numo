package com.electricdreams.numo.ui.components

import android.content.Context
import android.util.AttributeSet
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.interpolator.view.animation.LinearOutSlowInInterpolator
import com.electricdreams.numo.R

/**
 * The copy icon of a row that copies when tapped anywhere. [confirm] turns it into a check for a
 * moment, so the tap is answered where it landed.
 */
class CopyIconView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val copyIcon = addIcon(R.drawable.ic_copy)
    private val checkIcon = addIcon(R.drawable.ic_check).apply { alpha = 0f }

    /** Whether the check is showing in place of the copy icon */
    var isConfirming = false
        private set

    private val endConfirmation = Runnable { setConfirming(false) }

    private fun addIcon(@DrawableRes icon: Int): ImageView {
        val view = ImageView(context)
        view.setImageResource(icon)
        view.imageTintList = ContextCompat.getColorStateList(context, R.color.color_text_secondary)
        addView(view)
        return view
    }

    /** Shows the check. Called again while it shows, it stays for the full time once more. */
    fun confirm() {
        removeCallbacks(endConfirmation)
        setConfirming(true)
        postDelayed(endConfirmation, SHOWN_MS)
    }

    /**
     * One icon leaves before the other arrives: crossfaded, their outlines would show through each
     * other halfway. Two views rather than the drawables of a TransitionDrawable, which Android 17
     * shows on top of each other at full strength. Each fade starts where the last one stopped, so
     * a tap while the check fades out doesn't jump.
     */
    private fun setConfirming(confirming: Boolean) {
        if (confirming == isConfirming) return
        isConfirming = confirming
        val (arriving, leaving) = if (confirming) checkIcon to copyIcon else copyIcon to checkIcon

        leaving.animate().alpha(0f).setStartDelay(0).setDuration(LEAVE_MS).interpolator = LinearInterpolator()
        if (arriving.alpha == 0f) {
            arriving.scaleX = ARRIVING_SCALE
            arriving.scaleY = ARRIVING_SCALE
        }
        // Only what is left of the other icon has to go first
        arriving.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setStartDelay((LEAVE_MS * leaving.alpha).toLong()).setDuration(ARRIVE_MS)
            .interpolator = LinearOutSlowInInterpolator()
    }

    companion object {
        private const val LEAVE_MS = 90L
        private const val ARRIVE_MS = 150L
        private const val ARRIVING_SCALE = 0.92f
        private const val SHOWN_MS = 2_000L
    }
}
