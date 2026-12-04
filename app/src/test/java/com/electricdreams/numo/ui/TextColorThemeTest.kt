package com.electricdreams.numo.ui

import android.util.TypedValue
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

/**
 * A theme's android:textColor overrides the colour of every textAppearance, which turned
 * Numo's gray captions and helpers black wherever a layout used textAppearance. The theme
 * sets the default ink through textColorPrimary instead, and each style keeps its colour.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TextColorThemeTest {

    private val activity: AppCompatActivity = Robolectric.buildActivity(AppCompatActivity::class.java).also {
        it.get().setTheme(R.style.Theme_Numo)
    }.setup().get()

    @Test
    fun `the app theme leaves text colour to each style`() {
        assertFalse(activity.theme.resolveAttribute(android.R.attr.textColor, TypedValue(), true))
    }

    @Test
    fun `a helper set through textAppearance shows its own gray, not the theme's ink`() {
        val sheet = activity.layoutInflater.inflate(R.layout.dialog_input, FrameLayout(activity), false)

        assertEquals(
            activity.getColor(R.color.color_text_secondary),
            sheet.findViewById<TextView>(R.id.dialog_helper).currentTextColor
        )
    }

    @Test
    fun `text with no colour of its own still gets the primary ink`() {
        assertEquals(activity.getColor(R.color.color_text_primary), TextView(activity).currentTextColor)
    }
}
