package com.electricdreams.numo.ui.util

import android.content.Context
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class WithdrawalRowsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val icon = ImageView(context)
    private val amount = TextView(context)
    private val status = TextView(context)

    @Test
    fun `a sent withdrawal is signed, shows the send arrow and no status`() {
        WithdrawalRows.bind(icon, amount, status, WithdrawalRows.state(isPending = false, isFailed = false), "1,200 sat")

        assertEquals("-1,200 sat", amount.text.toString())
        assertEquals(R.drawable.ic_arrow_up_send, shadowOf(icon.drawable).createdFromResId)
        assertEquals(View.GONE, status.visibility)
    }

    @Test
    fun `a pending withdrawal is still signed and says pending`() {
        WithdrawalRows.bind(icon, amount, status, WithdrawalRows.state(isPending = true, isFailed = false), "500 sat")

        assertEquals("-500 sat", amount.text.toString())
        assertEquals(R.drawable.ic_clock_small, shadowOf(icon.drawable).createdFromResId)
        assertEquals(context.getString(R.string.auto_withdraw_status_pending), status.text.toString())
        assertEquals(context.getColor(R.color.color_warning), status.currentTextColor)
    }

    @Test
    fun `a failed withdrawal moved nothing, so it is unsigned, muted and marked with an x`() {
        WithdrawalRows.bind(icon, amount, status, WithdrawalRows.state(isPending = false, isFailed = true), "1,000 sat")

        assertEquals("1,000 sat", amount.text.toString())
        assertEquals(context.getColor(R.color.color_text_tertiary), amount.currentTextColor)
        assertEquals(R.drawable.ic_close, shadowOf(icon.drawable).createdFromResId)
        assertEquals(context.getString(R.string.auto_withdraw_status_failed), status.text.toString())
        assertEquals(View.VISIBLE, status.visibility)
    }

    @Test
    fun `failure wins over pending`() {
        assertEquals(WithdrawalRows.State.FAILED, WithdrawalRows.state(isPending = true, isFailed = true))
    }
}
