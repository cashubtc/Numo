package com.electricdreams.numo.ui.components

import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.graphics.drawable.InsetDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.graphics.ColorUtils
import com.electricdreams.numo.R
import com.google.android.material.shape.MaterialShapeDrawable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnitLayoutTest {
    private lateinit var controller: ActivityController<Activity>
    private lateinit var activity: Activity
    private var previousNightMode = AppCompatDelegate.MODE_NIGHT_UNSPECIFIED

    @Before
    fun setUp() {
        previousNightMode = AppCompatDelegate.getDefaultNightMode()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        controller = Robolectric.buildActivity(Activity::class.java).setup()
        activity = controller.get().apply { setTheme(R.style.Theme_Numo) }
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
        AppCompatDelegate.setDefaultNightMode(previousNightMode)
    }

    private fun layoutAtWidth(view: View, dp: Int) {
        val width = (dp * activity.resources.displayMetrics.density).toInt()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        view.layout(0, 0, width, view.measuredHeight)
    }

    @Test
    fun `standard basket and picker retain light mode styling and contrast`() {
        verifyStandardBasketLayout()
        verifyPicker()
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-night")
    fun `standard basket and picker retain dark mode styling and contrast`() {
        verifyStandardBasketLayout()
        verifyPicker()
    }

    private fun verifyStandardBasketLayout() {
        val row = LayoutInflater.from(activity).inflate(R.layout.item_basket_compact, null)
        val name = row.findViewById<TextView>(R.id.item_name).apply { text = "Cappuccino" }
        val price = row.findViewById<TextView>(R.id.item_total).apply { text = "€2.50" }
        val body = TextView(activity, Robolectric.buildAttributeSet().addAttribute(android.R.attr.textAppearance, "@style/Text.Body").build())
        assertEquals(body.textSize, price.textSize)
        assertEquals(body.currentTextColor, price.currentTextColor)
        assertEquals(row, price.parent)
        val density = activity.resources.displayMetrics.density
        layoutAtWidth(row, 360)
        assertEquals(0, name.layout.getEllipsisCount(0))
        assertEquals(1, price.lineCount)
        assertTrue(price.left > row.findViewById<View>(R.id.text_content).right)
        assertEquals(row.findViewById<View>(R.id.remove_button).left, price.right)
        assertTrue(kotlin.math.abs(price.top + price.height / 2 - row.height / 2) <= 1)
        assertEquals((72 * density).toInt(), row.height)

        val header = LayoutInflater.from(activity).inflate(R.layout.activity_item_selection, null).findViewById<View>(R.id.basket_header)
        (header.parent as ViewGroup).removeView(header)
        header.findViewById<TextView>(R.id.basket_item_count).text = "1 item"
        header.findViewById<TextView>(R.id.basket_total).text = "€2.50"
        layoutAtWidth(header, 360)
        assertEquals(activity.resources.getDimensionPixelSize(R.dimen.top_bar_height), header.measuredHeight)
    }

    private fun verifyPicker() {
        var selected = -1
        val dialog = UnitPickerDialog.show(
            activity, R.string.pos_charge_unit_dialog_title, listOf("sat", "USD"), 1,
            description = R.string.unit_picker_mints_description,
        ) { selected = it }
        try {
            val surface = (requireNotNull(dialog.window).decorView.background as InsetDrawable).drawable as MaterialShapeDrawable
            val surfaceColor = requireNotNull(surface.fillColor).defaultColor
            assertEquals(255, Color.alpha(surfaceColor))
            val row = dialog.listView.adapter.getView(0, null, dialog.listView) as TextView
            assertTrue(ColorUtils.calculateContrast(row.currentTextColor, surfaceColor) >= 4.5)
            assertTrue(ColorUtils.calculateContrast(requireNotNull(dialog.findViewById<TextView>(R.id.unit_picker_title)).currentTextColor, surfaceColor) >= 4.5)
            val description = requireNotNull(dialog.findViewById<TextView>(R.id.unit_picker_description))
            assertEquals(activity.getString(R.string.unit_picker_mints_description), description.text)
            assertTrue(description.isShown && ColorUtils.calculateContrast(description.currentTextColor, surfaceColor) >= 4.5)
            assertTrue(dialog.listView.isShown)
            assertEquals(2, dialog.listView.adapter.count)
            assertEquals(1, dialog.listView.checkedItemPosition)
            dialog.listView.performItemClick(row, 0, 0)
            assertEquals(0, selected)
            assertFalse(dialog.isShowing)
        } finally {
            dialog.dismiss()
        }
    }

    @Test
    fun `long custom amounts wrap cleanly across rows headers and picker and short history titles fit`() {
        val density = activity.resources.displayMetrics.density
        listOf(
            Triple(R.layout.item_product, R.id.item_name, R.id.item_price),
            Triple(R.layout.item_basket_compact, R.id.item_name, R.id.item_total),
            Triple(R.layout.item_receipt_line, R.id.item_name, R.id.item_total),
            Triple(R.layout.item_saved_basket, R.id.basket_name, R.id.basket_total),
            Triple(R.layout.item_payment_history, R.id.title_text, R.id.amount_text),
        ).forEach { (layout, nameId, amountId) ->
            val row = LayoutInflater.from(activity).inflate(layout, null)
            val name = row.findViewById<TextView>(nameId).apply { text = "Cappuccino" }
            val amount = row.findViewById<TextView>(amountId).apply { text = "25,000 POINTS · merchant-loyalty-rewards.example" }
            layoutAtWidth(row, 360)
            val label = activity.resources.getResourceEntryName(layout)
            assertTrue("$label name space", (name.parent as View).width >= 80 * density)
            assertEquals("$label name visible", 0, name.layout.getEllipsisCount(0))
            assertTrue("$label wraps", amount.lineCount > 1)
            assertTrue("$label untruncated", (0 until amount.lineCount).all { amount.layout.getEllipsisCount(it) == 0 })
        }

        val historyRow = LayoutInflater.from(activity).inflate(R.layout.item_payment_history, null)
        val title = historyRow.findViewById<TextView>(R.id.title_text).apply { text = "Payment received" }
        historyRow.findViewById<TextView>(R.id.amount_text).text = "+€2.50"
        layoutAtWidth(historyRow, 360)
        assertEquals(0, title.layout.getEllipsisCount(0))

        val header = LayoutInflater.from(activity).inflate(R.layout.activity_item_selection, null).findViewById<View>(R.id.basket_header)
        (header.parent as ViewGroup).removeView(header)
        val count = header.findViewById<TextView>(R.id.basket_item_count).apply { text = "3 items" }
        val total = header.findViewById<TextView>(R.id.basket_total).apply {
            text = "25,000 POINTS · merchant-loyalty-rewards.example + €2.50 + 500 sat"
            textSize = 24f
        }
        layoutAtWidth(header, 320)
        assertTrue(total.left > count.right && total.lineCount > 1 && total.height >= total.layout.height)
        assertTrue(header.height >= total.height + header.paddingTop + header.paddingBottom)

        val label = "25,000 MERCHANT_POINTS · merchant-loyalty-rewards.example"
        var selected = 1
        val dialog = UnitPickerDialog.show(activity, R.string.pos_charge_unit_dialog_title, listOf(label, "USD"), selected) { selected = it }
        try {
            val row = (dialog.listView.adapter.getView(0, null, dialog.listView) as TextView).apply { textSize = 24f }
            layoutAtWidth(row, 280)
            assertTrue(row.lineCount > 1)
            assertEquals(label.length, row.layout.getLineEnd(row.lineCount - 1))
            assertTrue((0 until row.lineCount).all { row.layout.getEllipsisCount(it) == 0 })
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertEquals(1, selected)
        } finally {
            dialog.dismiss()
        }
    }
}
