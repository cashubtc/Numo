package com.electricdreams.numo.feature.items.handlers

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.ImageView
import androidx.activity.result.ActivityResultLauncher
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.util.ItemManager
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageHandlerTest {

    @Test
    fun `gallery and camera previews do not double-rotate EXIF-rotated photos`() {
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        val imageView = ImageView(activity)
        val placeholder = ImageView(activity)
        val addButton = Button(activity)
        val removeButton = Button(activity)
        val itemManager = mock<ItemManager>()
        val galleryLauncher = mock<ActivityResultLauncher<String>>()
        val cameraLauncher = mock<ActivityResultLauncher<Uri>>()

        // Simulate ImageDecoder on API 28+: the JPEG file still carries ORIENTATION_ROTATE_90,
        // and the decoder already applied it to return an upright 20x40 portrait bitmap.
        val jpegFile = File(activity.cacheDir, "portrait_exif_90.jpg")
        try {
            val rawLandscape = Bitmap.createBitmap(40, 20, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.GREEN)
            }
            FileOutputStream(jpegFile).use { out ->
                rawLandscape.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            ExifInterface(jpegFile.absolutePath).apply {
                setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_ROTATE_90.toString(),
                )
                saveAttributes()
            }
            val alreadyUprightPortrait = Bitmap.createBitmap(20, 40, Bitmap.Config.ARGB_8888)
            val uri = Uri.fromFile(jpegFile)

            val handler = ImageHandler(
                activity = activity,
                itemImageView = imageView,
                imagePlaceholder = placeholder,
                addImageButton = addButton,
                removeImageButton = removeButton,
                itemManager = itemManager,
                selectGalleryLauncher = galleryLauncher,
                takePictureLauncher = cameraLauncher,
                bitmapDecoder = { _, _ -> alreadyUprightPortrait },
            )

            handler.handleGalleryResult(uri)

            assertSame(alreadyUprightPortrait, handler.correctedBitmap)
            assertEquals(20, handler.correctedBitmap?.width)
            assertEquals(40, handler.correctedBitmap?.height)
            assertEquals(View.VISIBLE, imageView.visibility)
            assertEquals(View.GONE, placeholder.visibility)

            // Camera result path should likewise preserve the already-upright bitmap.
            handler.handleCameraResult(success = true)
            assertSame(alreadyUprightPortrait, handler.correctedBitmap)
            assertEquals(20, handler.correctedBitmap?.width)
            assertEquals(40, handler.correctedBitmap?.height)
        } finally {
            jpegFile.delete()
        }
    }

    @Test
    fun `removeImage clears both selected URI and decoded bitmap`() {
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
        val upright = Bitmap.createBitmap(20, 40, Bitmap.Config.ARGB_8888)
        val handler = ImageHandler(
            activity = activity,
            itemImageView = ImageView(activity),
            imagePlaceholder = ImageView(activity),
            addImageButton = Button(activity),
            removeImageButton = Button(activity),
            itemManager = mock(),
            selectGalleryLauncher = mock(),
            takePictureLauncher = mock(),
            bitmapDecoder = { _, _ -> upright },
        )

        handler.handleGalleryResult(Uri.parse("content://example/photo.jpg"))
        assertNotNull(handler.correctedBitmap)
        assertNotNull(handler.selectedImageUri)

        handler.removeImage()
        assertNull(handler.correctedBitmap)
        assertNull(handler.selectedImageUri)
    }

    @Test
    fun `TakePictureWithUriGrants sets explicit read and write URI permission flags`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val outputUri = Uri.parse("content://com.electricdreams.numo.fileprovider/pictures/test.jpg")

        val intent = TakePictureWithUriGrants().createIntent(context, outputUri)

        assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, intent.action)
        assertEquals(
            outputUri,
            IntentCompat.getParcelableExtra(intent, MediaStore.EXTRA_OUTPUT, Uri::class.java),
        )
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
        assertNotNull(intent.clipData)
        assertEquals(outputUri, intent.clipData?.getItemAt(0)?.uri)
    }
}
