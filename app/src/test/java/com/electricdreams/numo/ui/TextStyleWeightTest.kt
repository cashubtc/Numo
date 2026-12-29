package com.electricdreams.numo.ui

import android.graphics.Typeface
import android.util.TypedValue
import android.widget.FrameLayout
import android.widget.TextView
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
import kotlin.math.roundToInt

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

    /**
     * Material's BodyLarge, at the root of every Text style, sets AppCompat's lineHeight to 24sp,
     * and AppCompat applies it after android:lineHeight, so a style set with style= drew every
     * size at 24sp lines. Measured on a Pixel: 13sp captions at 24sp, sheet copy at 24sp, not 22.
     */
    @Test
    fun `text set with a style keeps that style's line height`() {
        val parent = FrameLayout(activity)
        val sheet = activity.layoutInflater.inflate(R.layout.dialog_confirmation, parent, false)
        val basketRow = activity.layoutInflater.inflate(R.layout.item_basket_compact, parent, false)

        assertEquals("Text.SheetBody", sp(22f), sheet.findViewById<TextView>(R.id.dialog_message).lineHeight)
        assertEquals("Text.RowSubtitle", sp(18f), basketRow.findViewById<TextView>(R.id.item_variation).lineHeight)
    }

    @Test
    fun `every style that sets android lineHeight sets AppCompat's lineHeight to match`() {
        val androidLineHeight = intArrayOf(android.R.attr.lineHeight)
        val appLineHeight = intArrayOf(androidx.appcompat.R.attr.lineHeight)
        R.style::class.java.fields.filter { it.name.startsWith("Text_") }.forEach { field ->
            val style = field.getInt(null)
            val platform = dimension(style, androidLineHeight)
            if (platform == -1) return@forEach
            assertEquals(field.name, platform, dimension(style, appLineHeight))
        }
    }

    private fun dimension(style: Int, attr: IntArray): Int {
        val values = activity.obtainStyledAttributes(style, attr)
        return values.getDimensionPixelSize(0, -1).also { values.recycle() }
    }

    private fun sp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, activity.resources.displayMetrics).roundToInt()

    private companion object {
        const val REGULAR = 400
        const val MEDIUM = 500
    }
}
