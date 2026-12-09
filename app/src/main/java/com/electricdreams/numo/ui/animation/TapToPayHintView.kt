package com.electricdreams.numo.ui.animation

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import com.electricdreams.numo.R
import com.electricdreams.numo.ui.animation.NfcPaymentAnimationView.Companion.DISC_INNER
import com.electricdreams.numo.ui.animation.NfcPaymentAnimationView.Companion.DISC_SHADOW_ALPHA
import com.electricdreams.numo.ui.animation.NfcPaymentAnimationView.Companion.DISC_SHADOW_OFFSET
import com.electricdreams.numo.ui.animation.NfcPaymentAnimationView.Companion.PULSE_PERIOD_MS
import com.electricdreams.numo.ui.animation.NfcPaymentAnimationView.Companion.WAVE_COUNT
import com.electricdreams.numo.ui.animation.NfcPaymentAnimationView.Companion.WAVE_HALF_SWEEP
import com.electricdreams.numo.ui.util.isAnimationEnabled
import kotlin.math.ceil
import kotlin.math.cos

/**
 * The tap screen's symbol in small, under the checkout QR while a customer can tap to pay: a
 * faint rim, the disc with its soft shadow, and four contactless arcs, in the tones
 * [NfcPaymentAnimationView] uses on the same theme, so it looks like the screen a tap opens.
 *
 * The view fills the free space under the QR and centres the symbol in it. Without room for
 * the symbol and clear space above and below, it draws nothing.
 *
 * [pulseOnce] plays the tap screen's pulse for a few beats once the payment request is ready,
 * then the symbol rests. It plays once per view, so never again on resume, and not at all with
 * animations switched off.
 */
class TapToPayHintView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val ringRadius = resources.getDimension(R.dimen.tap_hint_size) / 2f
    private val clearance = resources.getDimension(R.dimen.tap_hint_clearance)
    private val discRadius = ringRadius * DISC_INNER
    private val foreground = ContextCompat.getColor(context, R.color.color_primary_green)

    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = foreground }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = foreground
        alpha = (RIM_ALPHA * 255).toInt()
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        color = Color.BLACK
        alpha = (DISC_SHADOW_ALPHA * 255).toInt()
    }
    private val discPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.color_tap_screen_bg)
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = ringRadius * ARC_STROKE
        color = ContextCompat.getColor(context, R.color.color_tap_symbol)
    }
    private val arcBounds = RectF()
    private val shadow: Bitmap = buildShadow()

    private var pulseAnimator: ValueAnimator? = null
    private var pulseElapsedMs = NOT_PULSING
    private var hasPulsed = false

    /** Whether the symbol has room to show, with clear space above and below it. */
    val fits: Boolean
        get() = height >= (ringRadius + clearance) * 2f

    /** Whether the pulse is playing. */
    internal val isPulsing: Boolean
        get() = pulseAnimator != null

    /** Plays the pulse once in this view's life; later calls do nothing. */
    fun pulseOnce() {
        if (hasPulsed) return
        hasPulsed = true
        // With animations switched off the pulses would freeze mid-flight, so they stay away.
        if (!context.isAnimationEnabled()) return

        val totalMs = PULSE_BEATS * PULSE_PERIOD_MS
        pulseAnimator = ValueAnimator.ofFloat(0f, totalMs.toFloat()).apply {
            duration = totalMs
            startDelay = PULSE_DELAY_MS
            interpolator = LinearInterpolator()
            addUpdateListener { animator ->
                pulseElapsedMs = animator.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    pulseAnimator = null
                    pulseElapsedMs = NOT_PULSING
                    invalidate()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        pulseAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!fits) return
        val centerX = width / 2f
        val centerY = height / 2f

        // Each beat is one burst of the tap screen's pulses, spreading from behind the rim.
        if (pulseElapsedMs >= 0f) {
            NfcPaymentAnimationView.drawPulseBurst(
                canvas,
                pulsePaint,
                centerX,
                centerY,
                ringRadius,
                pulseElapsedMs % PULSE_PERIOD_MS,
                1f,
            )
        }

        canvas.drawCircle(centerX, centerY, ringRadius, rimPaint)
        canvas.drawBitmap(
            shadow,
            centerX - shadow.width / 2f,
            centerY + ringRadius * DISC_SHADOW_OFFSET - shadow.height / 2f,
            shadowPaint,
        )
        canvas.drawCircle(centerX, centerY, discRadius, discPaint)
        drawArcs(canvas, centerX, centerY)
    }

    /** The contactless arcs, as a group centred on the disc. */
    private fun drawArcs(canvas: Canvas, centerX: Float, centerY: Float) {
        val first = ringRadius * ARC_FIRST_RADIUS
        val spacing = ringRadius * ARC_SPACING
        val last = first + spacing * (WAVE_COUNT - 1)
        val endX = cos(Math.toRadians(WAVE_HALF_SWEEP.toDouble())).toFloat() * first
        val originX = centerX - (endX + last) / 2f
        for (i in 0 until WAVE_COUNT) {
            val radius = first + spacing * i
            arcBounds.set(originX - radius, centerY - radius, originX + radius, centerY + radius)
            canvas.drawArc(arcBounds, -WAVE_HALF_SWEEP, WAVE_HALF_SWEEP * 2f, false, arcPaint)
        }
    }

    /** Blurs the disc once; it never changes size. */
    private fun buildShadow(): Bitmap {
        val blur = ringRadius * SHADOW_BLUR
        val size = ceil((discRadius + blur * 2f) * 2f).toInt()
        val bitmap = createBitmap(size, size, Bitmap.Config.ALPHA_8)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
        }
        Canvas(bitmap).drawCircle(size / 2f, size / 2f, discRadius, paint)
        return bitmap
    }

    companion object {
        /** Beats of the tap screen's pulse, each one [PULSE_PERIOD_MS] long, before resting. */
        private const val PULSE_BEATS = 3

        /** Lets the QR settle before the symbol moves. */
        private const val PULSE_DELAY_MS = 400L
        private const val NOT_PULSING = -1f

        // Multiples of the ring's radius. The tap screen's rim is 0.2; on a screen with a QR
        // and an amount it is lighter. At this size the arcs get heavier strokes and wider
        // spacing than the tap screen's, so they stay legible.
        private const val RIM_ALPHA = 0.12f
        private const val SHADOW_BLUR = 0.06f
        private const val ARC_FIRST_RADIUS = 0.18f
        private const val ARC_SPACING = 0.125f
        private const val ARC_STROKE = 0.072f
    }
}
