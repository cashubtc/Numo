package com.electricdreams.numo.ui.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Utility class for generating QR code bitmaps.
 */
object QrCodeGenerator {

    /** How the modules of a QR code are drawn. */
    enum class ModuleStyle {
        /** Each module is a round dot. */
        DOTS,

        /** Plain square modules, which scan most reliably for dense codes such as animated frames. */
        SQUARES,

        /**
         * Solid shapes with soft outer corners, like the rest of the app: a module rounds a
         * corner only where both neighbours on that corner are empty, so inside corners stay
         * square, and the three finder eyes get rounded corners.
         */
        ROUNDED,
    }

    /**
     * Generate a QR code bitmap for the given text.
     *
     * @param text The content to encode in the QR code
     * @param size The desired size of the output bitmap in pixels
     * @param foregroundColor The color of the QR modules
     * @param backgroundColor The color of the background
     * @param style How the modules are drawn
     * @return A bitmap containing the QR code
     * @throws Exception if encoding fails
     */
    @Throws(Exception::class)
    fun generate(
        text: String,
        size: Int,
        foregroundColor: Int = 0xFF000000.toInt(),
        backgroundColor: Int = 0xFFFFFFFF.toInt(),
        style: ModuleStyle = ModuleStyle.DOTS,
    ): Bitmap {
        val hints: MutableMap<EncodeHintType, Any> = mutableMapOf()
        hints[EncodeHintType.ERROR_CORRECTION] = ErrorCorrectionLevel.L
        hints[EncodeHintType.MARGIN] = QUIET_ZONE_MODULES // Small margin so dots aren't cut off

        val qrWriter = QRCodeWriter()
        val rawMatrix: BitMatrix = qrWriter.encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)

        val matrixWidth = rawMatrix.width
        val matrixHeight = rawMatrix.height

        val scale = size / matrixWidth
        val outputWidth = matrixWidth * scale
        val outputHeight = matrixHeight * scale

        val outputBitmap = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outputBitmap)
        canvas.drawColor(backgroundColor)

        val paint = Paint().apply {
            color = foregroundColor
            isAntiAlias = true
        }

        if (style == ModuleStyle.ROUNDED) {
            canvas.drawPath(roundedPath(rawMatrix, scale.toFloat()), paint)
            return outputBitmap
        }

        val radius = scale.toFloat() / 2f

        for (x in 0 until matrixWidth) {
            for (y in 0 until matrixHeight) {
                if (rawMatrix[x, y]) {
                    if (style == ModuleStyle.DOTS) {
                        val cx = x * scale + radius
                        val cy = y * scale + radius
                        canvas.drawCircle(cx, cy, radius, paint)
                    } else {
                        val left = (x * scale).toFloat()
                        val top = (y * scale).toFloat()
                        canvas.drawRect(left, top, left + scale, top + scale, paint)
                    }
                }
            }
        }

        return outputBitmap
    }

    /** One filled path for the whole code, so neighbouring modules join without seams. */
    private fun roundedPath(matrix: BitMatrix, scale: Float): Path {
        val last = matrix.width - QUIET_ZONE_MODULES - EYE_MODULES
        val eyes = listOf(
            QUIET_ZONE_MODULES to QUIET_ZONE_MODULES,
            last to QUIET_ZONE_MODULES,
            QUIET_ZONE_MODULES to last,
        )
        fun inEye(x: Int, y: Int) = eyes.any { (left, top) ->
            x - left in 0 until EYE_MODULES && y - top in 0 until EYE_MODULES
        }
        fun isModule(x: Int, y: Int) = x in 0 until matrix.width && y in 0 until matrix.height &&
            matrix[x, y] && !inEye(x, y)

        val path = Path()
        val rect = RectF()
        val radii = FloatArray(8)
        val corner = MODULE_CORNER * scale
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (!isModule(x, y)) continue
                val up = !isModule(x, y - 1)
                val down = !isModule(x, y + 1)
                val left = !isModule(x - 1, y)
                val right = !isModule(x + 1, y)
                rect.set(x * scale, y * scale, (x + 1) * scale, (y + 1) * scale)
                if (!((up || down) && (left || right))) {
                    path.addRect(rect, Path.Direction.CW)
                    continue
                }
                radii.fill(0f)
                if (up && left) radii.fillCorner(0, corner)
                if (up && right) radii.fillCorner(1, corner)
                if (down && right) radii.fillCorner(2, corner)
                if (down && left) radii.fillCorner(3, corner)
                path.addRoundRect(rect, radii, Path.Direction.CW)
            }
        }

        // Each eye: a ring (its hole wound the other way) around a solid centre.
        for ((left, top) in eyes) {
            path.addEye(left, top, 0, EYE_CORNER + 0.5f, scale, Path.Direction.CW)
            path.addEye(left, top, 1, EYE_CORNER - 0.5f, scale, Path.Direction.CCW)
            path.addEye(left, top, 2, EYE_CORNER / 2f, scale, Path.Direction.CW)
        }
        return path
    }

    private fun FloatArray.fillCorner(corner: Int, radius: Float) {
        this[corner * 2] = radius
        this[corner * 2 + 1] = radius
    }

    /** Adds the eye's square [inset] modules in from its edge, with corners of [corner] modules. */
    private fun Path.addEye(
        left: Int,
        top: Int,
        inset: Int,
        corner: Float,
        scale: Float,
        direction: Path.Direction,
    ) {
        val rect = RectF(
            (left + inset) * scale,
            (top + inset) * scale,
            (left + EYE_MODULES - inset) * scale,
            (top + EYE_MODULES - inset) * scale,
        )
        addRoundRect(rect, corner * scale, corner * scale, direction)
    }

    private const val QUIET_ZONE_MODULES = 1
    private const val EYE_MODULES = 7

    /** Corner radii in modules: a module's free outer corners, and the eye's ring at its centre line. */
    private const val MODULE_CORNER = 0.4f
    private const val EYE_CORNER = 1.8f
}
