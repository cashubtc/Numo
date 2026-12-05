package com.electricdreams.numo.ui.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.electricdreams.numo.R
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The checkout QR is drawn with rounded modules. These check that the rounding keeps a dense,
 * full-length unified payment request readable, and that the corners really are round.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class QrCodeGeneratorTest {

    /** Shaped like the unified checkout request: a Lightning invoice and a Cashu request. */
    private val unifiedRequest = "bitcoin:?lightning=lnbc1u1p" + "qpzry9x8gf2tvdw0s3jn54khce6mua7l".repeat(10) +
        "&creq=creqA" + "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".repeat(5)

    @Test
    fun `rounded modules keep a dense unified request readable`() {
        val bitmap = QrCodeGenerator.generate(
            unifiedRequest,
            1024,
            style = QrCodeGenerator.ModuleStyle.ROUNDED,
        )

        assertEquals(unifiedRequest, decode(bitmap))
    }

    @Test
    fun `rounded modules stay readable at the size a phone shows them`() {
        val full = QrCodeGenerator.generate(
            unifiedRequest,
            1024,
            style = QrCodeGenerator.ModuleStyle.ROUNDED,
        )
        // About 235dp at 420dpi: the QR on a compact 360 x 720dp terminal.
        val small = Bitmap.createScaledBitmap(full, 620, 620, true)

        assertEquals(unifiedRequest, decode(small))
    }

    @Test
    fun `the finder eyes have round outer corners and a square-edged middle`() {
        val bitmap = QrCodeGenerator.generate("numo", 1024, style = QrCodeGenerator.ModuleStyle.ROUNDED)
        // The quiet zone is one module, so the top-left eye starts one module in.
        val module = firstInkedRow(bitmap)
        val eye = module

        // Its outermost corner pixel is cut away by the rounding...
        assertEquals(Color.WHITE, bitmap.getPixel(eye + 1, eye + 1))
        // ...while the middle of its top edge is solid.
        assertEquals(Color.BLACK, bitmap.getPixel(eye + module * 7 / 2, eye + module / 2))
    }

    @Test
    @Config(qualifiers = "night")
    fun `on a dark screen the white plate keeps the standard quiet zone at the largest size`() {
        val resources = RuntimeEnvironment.getApplication().resources
        val plate = resources.getDimension(R.dimen.payment_qr_max_size)
        val padding = resources.getDimension(R.dimen.payment_qr_surface_padding)
        val bitmap = QrCodeGenerator.generate(
            unifiedRequest,
            1024,
            style = QrCodeGenerator.ModuleStyle.ROUNDED,
        )
        // The bitmap's own margin is one module, so its first inked row is one module down.
        val modulePx = firstInkedRow(bitmap)
        val moduleOnPlate = (plate - padding * 2) / (bitmap.width / modulePx)

        // Light mode needs no plate: the white screen around the QR is its quiet zone.
        val quietZone = padding / moduleOnPlate + 1
        assertTrue("quiet zone is $quietZone modules", quietZone >= STANDARD_QUIET_ZONE)
    }

    @Test
    fun `square modules still read`() {
        val bitmap = QrCodeGenerator.generate("numo", 512, style = QrCodeGenerator.ModuleStyle.SQUARES)

        assertEquals("numo", decode(bitmap))
    }

    private fun firstInkedRow(bitmap: Bitmap): Int =
        (0 until bitmap.height).first { y ->
            (0 until bitmap.width).any { x -> bitmap.getPixel(x, y) != Color.WHITE }
        }

    /** Reads the code as a camera would see it on screen, where white surrounds the bitmap. */
    private fun decode(qr: Bitmap): String {
        val margin = qr.width / 8
        val bitmap = Bitmap.createBitmap(qr.width + margin * 2, qr.height + margin * 2, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            drawBitmap(qr, margin.toFloat(), margin.toFloat(), null)
        }
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        return QRCodeReader()
            .decode(BinaryBitmap(HybridBinarizer(source)))
            .text
    }

    private companion object {
        /** The light margin, in modules, that the QR standard asks for around a code. */
        const val STANDARD_QUIET_ZONE = 4f
    }
}
