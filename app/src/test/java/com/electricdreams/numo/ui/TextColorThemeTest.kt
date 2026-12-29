package com.electricdreams.numo.ui

import android.util.TypedValue
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.children
import androidx.core.widget.NestedScrollView
import androidx.gridlayout.widget.GridLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.model.Item
import com.electricdreams.numo.core.util.BasketManager
import com.electricdreams.numo.feature.items.adapters.SelectionItemsAdapter
import com.electricdreams.numo.feature.pin.PinResetActivity
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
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

    @Test
    fun `a text field's helper line is the same gray as every other caption`() {
        val field = TextInputLayout(activity).apply {
            addView(TextInputEditText(context))
            helperText = "Lightning address"
        }

        assertEquals(
            activity.getColor(R.color.color_text_secondary),
            field.findViewById<TextView>(com.google.android.material.R.id.textinput_helper_text).currentTextColor
        )
    }

    @Test
    fun `an item's option in the item list is that gray too`() {
        val list = SelectionItemsAdapter(
            activity, BasketManager.getInstance(), NestedScrollView(activity), {}, {}
        )
        list.updateItems(listOf(Item(id = "tee", name = "T-shirt", variationName = "Large")))
        val row = list.onCreateViewHolder(FrameLayout(activity), 0)
        list.onBindViewHolder(row, 0)

        val option = row.itemView.findViewById<TextView>(R.id.item_variation)
        assertEquals("Large", option.text.toString())
        assertEquals(activity.getColor(R.color.color_text_secondary), option.currentTextColor)
    }

    @Test
    fun `the numbers beside the recovery words are that gray too`() {
        ActivityScenario.launch(PinResetActivity::class.java).use { scenario ->
            scenario.onActivity { screen ->
                val numbers = screen.findViewById<GridLayout>(R.id.seed_input_grid).children
                    .map { (it as ViewGroup).getChildAt(0) as TextView }
                    .toList()

                assertEquals((1..12).map { "$it" }, numbers.map { it.text.toString() })
                numbers.forEach {
                    assertEquals(screen.getColor(R.color.color_text_secondary), it.currentTextColor)
                }
            }
        }
    }
}
