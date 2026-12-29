package com.electricdreams.numo

import android.provider.Settings
import android.view.View
import android.widget.TextView
import com.electricdreams.numo.core.network.ConnectivityMonitor
import com.electricdreams.numo.core.payment.impl.BTCPayPaymentService
import com.electricdreams.numo.payment.PaymentTabManager
import com.electricdreams.numo.ui.offline.OfflineStripController
import com.electricdreams.numo.ui.offline.OfflineStripView
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PaymentRequestActivityOfflineStatusTest {
    private lateinit var activity: PaymentRequestActivity
    private lateinit var status: TextView
    private val monitor = mock<ConnectivityMonitor>()

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(PaymentRequestActivity::class.java).get()
        status = TextView(activity)
        val tabs = mock<PaymentTabManager>()
        whenever(tabs.getCurrentTab()).thenReturn(PaymentTabManager.PaymentTab.UNIFIED)
        whenever(monitor.isOnlineNow()).thenReturn(true)
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", monitor)
        ReflectionHelpers.setField(activity, "statusText", status)
        ReflectionHelpers.setField(activity, "tabManager", tabs)
        ReflectionHelpers.setField(activity, "isDualQuoteCheckout", true)
        ReflectionHelpers.setField(activity, "paymentAmount", 1_000L)
        ReflectionHelpers.setField(activity, "lightningInvoice", "lnbc1saved")
        ReflectionHelpers.setField(activity, "arkoorAddress", "ark1saved")
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", null)
    }

    @Test
    fun `unified payment hides protocol list while online and toggles offline reassurance`() {
        ReflectionHelpers.callInstanceMethod<Void>(activity, "updatePaymentMethodStatus")
        assertEquals(View.GONE, status.visibility)
        assertEquals("", status.text.toString())
        val request = ReflectionHelpers.callInstanceMethod<String>(activity, "unifiedPaymentRequest")

        whenever(monitor.isOnlineNow()).thenReturn(false)
        refreshStatus()
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals(activity.getString(R.string.payment_request_offline_note), status.text.toString())
        assertEquals(request, ReflectionHelpers.callInstanceMethod<String>(activity, "unifiedPaymentRequest"))

        whenever(monitor.isOnlineNow()).thenReturn(true)
        refreshStatus()
        assertEquals(View.GONE, status.visibility)
        assertEquals("", status.text.toString())
        assertEquals(request, ReflectionHelpers.callInstanceMethod<String>(activity, "unifiedPaymentRequest"))
    }

    @Test
    fun `connectivity change preserves error and result messages`() {
        whenever(monitor.isOnlineNow()).thenReturn(false)
        for (message in listOf("Payment failed", activity.getString(R.string.payment_request_status_success))) {
            status.text = message
            refreshStatus()
            assertEquals(message, status.text.toString())
        }
    }

    @Test
    fun `btcpay waiting status stays hidden without promising offline reconnect confirmation`() {
        ReflectionHelpers.setField(activity, "isDualQuoteCheckout", false)
        ReflectionHelpers.setField(activity, "paymentService", mock<BTCPayPaymentService>())
        whenever(monitor.isOnlineNow()).thenReturn(false)
        status.text = ""
        refreshStatus()
        assertEquals(View.GONE, status.visibility)
        assertEquals("", status.text.toString())
    }

    @Test
    fun `NFC changes hide the tap symbol, update the QR description, and the NFC pill opens settings`() {
        val online = MutableStateFlow(true)
        whenever(monitor.isOnline).thenReturn(online)
        val nfcOff = ReflectionHelpers.getStaticField<MutableStateFlow<Boolean>>(
            OfflineStripController::class.java, "_nfcOff"
        )
        val strip = ReflectionHelpers.getStaticField<MutableStateFlow<OfflineStripView.Mode?>>(
            OfflineStripController::class.java, "_stripMode"
        )
        val controller = Robolectric.buildActivity(PaymentRequestActivity::class.java).create().start()
        val checkout = controller.get()
        val qr = checkout.findViewById<View>(R.id.qr_card)
        val tapHint = checkout.findViewById<View>(R.id.tap_to_pay_hint)
        val pill = checkout.findViewById<View>(R.id.offline_pill)
        try {
            nfcOff.value = true
            strip.value = OfflineStripView.Mode.NFC_OFF
            shadowOf(checkout.mainLooper).idle()
            assertEquals(View.INVISIBLE, tapHint.visibility)
            assertEquals(activity.getString(R.string.payment_request_instruction_scan), qr.contentDescription)
            pill.performClick()
            assertEquals(Settings.ACTION_NFC_SETTINGS, shadowOf(checkout).nextStartedActivity.action)

            nfcOff.value = false
            strip.value = null
            shadowOf(checkout.mainLooper).idle()
            assertEquals(View.VISIBLE, tapHint.visibility)
            assertEquals(activity.getString(R.string.payment_request_instruction_scan_or_tap), qr.contentDescription)
        } finally {
            controller.stop().destroy()
            nfcOff.value = false
            strip.value = null
        }
    }

    @Test
    fun `header pill names an unreachable mint and its recovery`() {
        activity.setContentView(R.layout.activity_payment_request)
        val pill = activity.findViewById<View>(R.id.offline_pill)
        val text = activity.findViewById<TextView>(R.id.offline_pill_text)

        renderPill(OfflineStripView.Mode.MINT_UNREACHABLE)
        assertEquals(View.VISIBLE, pill.visibility)
        assertEquals(activity.getString(R.string.mint_strip_title), text.text.toString())
        assertTrue(pill.isClickable)

        renderPill(OfflineStripView.Mode.MINT_RECONNECTED)
        assertEquals(
            activity.getString(R.string.mint_strip_reconnected_title),
            text.text.toString()
        )
        assertFalse(pill.isClickable)
    }

    private fun renderPill(mode: OfflineStripView.Mode?) {
        ReflectionHelpers.callInstanceMethod<Void>(
            activity,
            "renderOfflinePill",
            ReflectionHelpers.ClassParameter.from(OfflineStripView.Mode::class.java, mode)
        )
    }

    private fun refreshStatus() {
        ReflectionHelpers.callInstanceMethod<Void>(activity, "refreshWaitingStatus")
    }
}
