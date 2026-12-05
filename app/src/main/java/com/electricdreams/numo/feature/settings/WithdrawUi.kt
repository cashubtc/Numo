package com.electricdreams.numo.feature.settings

import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.Button
import androidx.transition.ChangeBounds
import androidx.transition.Fade
import androidx.transition.TransitionManager
import androidx.transition.TransitionSet
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicatorSpec
import com.google.android.material.progressindicator.IndeterminateDrawable
import com.google.android.material.snackbar.Snackbar

import com.electricdreams.numo.core.model.Amount

/** Shared presentation helpers for the withdraw screens. */
internal object WithdrawUi {

    private const val MOVE_MS = 220L
    private const val ENTER_MS = 220L
    private const val EXIT_MS = 120L
    private const val STAGGER_MS = 40L

    // Material 3's motion tokens: standard easing for what moves on screen, emphasized
    // decelerate for what arrives (checkout's result uses the same curve).
    private val standardInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    private val enterInterpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)

    fun sats(value: Long): String = Amount(value, Amount.Currency.BTC).toString()

    /**
     * A long code (a token, an invoice) as Cash App shows an address: its start and its end
     * around an ellipsis, short enough never to fill the line. The full code is what gets
     * copied, shared or scanned; this is only for recognising it.
     */
    fun shortCode(code: String, head: Int = SHORT_CODE_HEAD, tail: Int = SHORT_CODE_TAIL): String =
        if (code.length <= head + tail + 1) code else code.take(head) + "\u2026" + code.takeLast(tail)

    private const val SHORT_CODE_HEAD = 9
    private const val SHORT_CODE_TAIL = 8

    /**
     * Animates the next layout change under [root]: what it pushes moves at once, what
     * arrives eases in with it, and what leaves gets out of the way faster than the space
     * closes behind it. The system's animator scale applies, so Remove animations skips it.
     */
    fun animateLayoutChange(root: ViewGroup) {
        val transition = TransitionSet()
            .setOrdering(TransitionSet.ORDERING_TOGETHER)
            .addTransition(Fade(Fade.OUT).setDuration(EXIT_MS).setInterpolator(standardInterpolator))
            .addTransition(ChangeBounds().setDuration(MOVE_MS).setInterpolator(standardInterpolator))
            .addTransition(Fade(Fade.IN).setDuration(ENTER_MS).setInterpolator(enterInterpolator))
        TransitionManager.beginDelayedTransition(root, transition)
    }

    /**
     * Brings in values that replaced others all at once: each fades in as it settles
     * [distancePx] down into place, [STAGGER_MS] after the one before. Only transform and
     * alpha change, so nothing around them moves. The caller skips it under Remove animations.
     */
    fun settleIn(views: List<View>, distancePx: Float) {
        views.forEachIndexed { index, view ->
            view.animate().cancel()
            view.alpha = 0f
            view.translationY = -distancePx
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(index * STAGGER_MS)
                .setDuration(ENTER_MS)
                .setInterpolator(enterInterpolator)
                .start()
        }
    }

    /** Ends a [settleIn] where it would land, at once. */
    fun settle(vararg views: View) {
        views.forEach { view ->
            view.animate().cancel()
            view.alpha = 1f
            view.translationY = 0f
        }
    }

    /**
     * Shows work in progress inside the primary button itself: the label changes and
     * a small Material spinner appears, while the button keeps its size and colour so
     * nothing on the screen shifts.
     */
    fun setButtonBusy(button: Button, busy: Boolean, label: CharSequence) {
        button.text = label
        button.isClickable = !busy
        val materialButton = button as? MaterialButton ?: return
        if (busy) {
            val spec = CircularProgressIndicatorSpec(
                button.context,
                null,
                0,
                com.google.android.material.R.style.Widget_Material3_CircularProgressIndicator_ExtraSmall
            )
            spec.indicatorColors = intArrayOf(button.currentTextColor)
            materialButton.icon = IndeterminateDrawable.createCircularDrawable(button.context, spec)
            materialButton.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            materialButton.iconTint = null
        } else {
            materialButton.icon = null
        }
    }

    /** Transient confirmation that floats above the bottom action area. */
    fun snackbar(anchor: View, message: CharSequence) {
        Snackbar.make(anchor, message, Snackbar.LENGTH_SHORT)
            .setAnchorView(anchor)
            .show()
    }
}
