package com.electricdreams.numo.ui

import android.graphics.Typeface
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.widget.TextViewCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The base Text style sets AppCompat's fontFamily to medium, and AppCompat reads that before
 * android:fontFamily, so a style that only sets android:fontFamily rendered medium however it
 * was named. These hold each style to the weight its name and comment promise.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class TextStyleWeightTest {

    private val activity: AppCompatActivity = Robolectric.buildActivity(AppCompatActivity::class.java).also {
        it.get().setTheme(R.style.Theme_Numo)
    }.setup().get()

    private fun styled(style: Int) = AppCompatTextView(activity).apply {
        TextViewCompat.setTextAppearance(this, style)
    }

    @Test
    fun `body, caption, helper and subtitle text are regular weight`() {
        mapOf(
            "Text.Body" to R.style.Text_Body,
            "Text.SheetBody" to R.style.Text_SheetBody,
            "Text.Caption" to R.style.Text_Caption,
            "Text.RowSubtitle" to R.style.Text_RowSubtitle,
            "Text.Helper" to R.style.Text_Helper,
            "Text.DialogSubtitle" to R.style.Text_DialogSubtitle,
            "Text.OfflineIntro" to R.style.Text_OfflineIntro,
            "Text.OfflineRowStatus" to R.style.Text_OfflineRowStatus,
            "Text.SettingsBody" to R.style.Text_SettingsBody,
            "Text.SettingsCaption" to R.style.Text_SettingsCaption,
        ).forEach { (name, style) ->
            assertEquals(name, REGULAR, styled(style).typeface.weight)
        }
    }

    @Test
    fun `titles stay medium`() {
        mapOf(
            "Text.Title" to R.style.Text_Title,
            "Text.RowTitle" to R.style.Text_RowTitle,
            "Text.DialogTitle" to R.style.Text_DialogTitle,
        ).forEach { (name, style) ->
            assertEquals(name, MEDIUM, styled(style).typeface.weight)
        }
    }

    @Test
    fun `mono is monospace`() {
        assertEquals(Typeface.create("monospace", Typeface.NORMAL), styled(R.style.Text_Mono).typeface)
    }

    private companion object {
        const val REGULAR = 400
        const val MEDIUM = 500
    }
}
