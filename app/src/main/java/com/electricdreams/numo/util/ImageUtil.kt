package com.electricdreams.numo.util

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.exifinterface.media.ExifInterface

private const val TAG = "ImageUtil"

/**
 * Decodes [uri] into an upright, software-backed [Bitmap].
 *
 * On API 28+, [ImageDecoder] applies EXIF orientation automatically during decode, so no
 * secondary rotation is performed (which would rotate portrait photos a second time).
 * On API < 28, [MediaStore.Images.Media.getBitmap] ignores EXIF orientation, so we apply it once.
 */
@Suppress("DEPRECATION")
fun getBitmapCompat(contentResolver: ContentResolver, uri: Uri): Bitmap {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val source = ImageDecoder.createSource(contentResolver, uri)
        ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } else {
        val bitmap = MediaStore.Images.Media.getBitmap(contentResolver, uri)
        applyExifOrientation(contentResolver, uri, bitmap)
    }
}

internal fun applyExifOrientation(
    contentResolver: ContentResolver,
    uri: Uri,
    bitmap: Bitmap,
): Bitmap {
    return try {
        val orientation = contentResolver.openInputStream(uri)?.use { inputStream ->
            ExifInterface(inputStream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        } ?: return bitmap

        transformBitmapForExifOrientation(bitmap, orientation)
    } catch (e: Exception) {
        Log.w(TAG, "Failed to read EXIF orientation for $uri", e)
        bitmap
    }
}

internal fun transformBitmapForExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.postRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.postRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        else -> return bitmap
    }

    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}
