package com.electricdreams.numo.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class ImageUtilTest {

    @Test
    @Config(sdk = [34])
    fun `normal EXIF orientation returns original bitmap without transformation`() {
        val source = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)

        val result = transformBitmapForExifOrientation(source, ExifInterface.ORIENTATION_NORMAL)

        assertSame(source, result)
    }

    @Test
    @Config(sdk = [34])
    fun `rotate 90 EXIF orientation swaps dimensions to portrait`() {
        val source = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            setPixel(0, 0, Color.RED)
        }

        val result = transformBitmapForExifOrientation(source, ExifInterface.ORIENTATION_ROTATE_90)

        assertEquals(20, result.width)
        assertEquals(40, result.height)
    }

    @Test
    @Config(sdk = [34])
    fun `rotate 180 and 270 and flip orientations produce expected dimensions`() {
        val source = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888)

        val rot180 = transformBitmapForExifOrientation(source, ExifInterface.ORIENTATION_ROTATE_180)
        assertEquals(40, rot180.width)
        assertEquals(20, rot180.height)

        val rot270 = transformBitmapForExifOrientation(source, ExifInterface.ORIENTATION_ROTATE_270)
        assertEquals(20, rot270.width)
        assertEquals(40, rot270.height)

        val flipH = transformBitmapForExifOrientation(source, ExifInterface.ORIENTATION_FLIP_HORIZONTAL)
        assertEquals(40, flipH.width)
        assertEquals(20, flipH.height)

        val flipV = transformBitmapForExifOrientation(source, ExifInterface.ORIENTATION_FLIP_VERTICAL)
        assertEquals(40, flipV.width)
        assertEquals(20, flipV.height)

        val transpose = transformBitmapForExifOrientation(source, ExifInterface.ORIENTATION_TRANSPOSE)
        assertEquals(20, transpose.width)
        assertEquals(40, transpose.height)

        val transverse = transformBitmapForExifOrientation(source, ExifInterface.ORIENTATION_TRANSVERSE)
        assertEquals(20, transverse.width)
        assertEquals(40, transverse.height)
    }

    @Test
    @Config(sdk = [34])
    fun `applyExifOrientation reads EXIF tag from URI and rotates once`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val jpegFile = File(context.cacheDir, "exif_rotate_90.jpg")
        try {
            val landscape = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.BLUE)
            }
            FileOutputStream(jpegFile).use { out ->
                landscape.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            ExifInterface(jpegFile.absolutePath).apply {
                setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_ROTATE_90.toString(),
                )
                saveAttributes()
            }

            val rotated = applyExifOrientation(
                context.contentResolver,
                Uri.fromFile(jpegFile),
                landscape,
            )

            assertEquals(20, rotated.width)
            assertEquals(40, rotated.height)
        } finally {
            jpegFile.delete()
        }
    }
}
