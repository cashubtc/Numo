package com.electricdreams.numo.feature.items.handlers

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.electricdreams.numo.PaymentRequestActivity
import com.electricdreams.numo.R
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.Item
import com.electricdreams.numo.core.model.UnitId
import com.electricdreams.numo.core.util.BasketManager
import com.electricdreams.numo.core.util.CurrencyManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.feature.tips.TipSelectionActivity
import com.electricdreams.numo.feature.tips.TipsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class CheckoutHandlerTest {
    private lateinit var activity: Activity
    private lateinit var basket: BasketManager
    private lateinit var mints: MintManager
    private lateinit var handler: CheckoutHandler

    @Before
    fun setUp() {
        initHandler()
    }

    private fun initHandler() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get().apply { setTheme(R.style.Theme_Numo) }
        mints = MintManager.getInstance(activity)
        mints.setMintChangeListener(null)
        mints.getAllowedMints().forEach { mints.removeMint(it) }
        mints.addMint("https://mint.example")
        mints.setMintUnits("https://mint.example", listOf("sat", "usd"))
        mints.setPreferredUnit("sat")
        val currency = CurrencyManager.getInstance(activity).apply { setPreferredCurrency("USD") }
        val priceWorker = mock<BitcoinPriceWorker> {
            on { getCurrentPrice() } doReturn 100_000.0
            on { getPriceUpdatedAt() } doReturn System.currentTimeMillis()
        }
        basket = BasketManager.getInstance().apply {
            clearBasket()
            addItem(Item(id = "coffee", priceUnit = "usd", priceAtomic = 100), 1)
        }
        handler = CheckoutHandler(activity, basket, currency, priceWorker).apply { savedBasketId = "saved-basket" }
    }

    private fun snapshot(intent: Intent): CheckoutBasket =
        requireNotNull(CheckoutBasket.fromJson(intent.getStringExtra(PaymentRequestActivity.EXTRA_CHECKOUT_BASKET_JSON)))

    private fun prepareCustomBasket(issuer: String? = null): Item {
        mints.setMintUnits("https://mint.example", listOf("bux"))
        basket.clearBasket()
        return Item(id = "espresso", name = "Espresso", priceUnit = "bux", priceAtomic = 2500, priceIssuerScope = issuer)
            .also { basket.addItem(it, 1) }
    }

    private fun addSecondBuxMint() {
        mints.addMint("https://second.example")
        mints.setMintUnits("https://second.example", listOf("bux"))
    }

    private fun assertCheckoutUnavailable(expectedCount: Int = 1) {
        assertEquals(activity.getString(R.string.checkout_unit_conversion_unavailable), ShadowToast.getTextOfLatestToast())
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(expectedCount, basket.getTotalItemCount())
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `visible currency choices launch payment or tips with selected unit and snapshot`() {
        for (tipsEnabled in listOf(false, true)) {
            initHandler()
            TipsManager.getInstance(activity).tipsEnabled = tipsEnabled
            handler.proceedToCheckout()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(activity.getString(R.string.pos_charge_unit_dialog_title),
                dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text.toString())
            assertNotNull(dialog.listView.parent)
            assertEquals(2, dialog.listView.adapter.count)
            assertEquals(1, basket.getTotalItemCount())
            dialog.listView.performItemClick(null, 1, 1)
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(if (tipsEnabled) TipSelectionActivity::class.java.name else PaymentRequestActivity::class.java.name, intent.component?.className)
            assertEquals("usd", intent.getStringExtra(PaymentRequestActivity.EXTRA_PAYMENT_UNIT))
            assertEquals(100L, intent.getLongExtra(PaymentRequestActivity.EXTRA_PAYMENT_AMOUNT, 0))
            assertEquals("saved-basket", intent.getStringExtra(PaymentRequestActivity.EXTRA_SAVED_BASKET_ID))
            val snap = snapshot(intent)
            assertEquals(UnitId.of("usd"), snap.getChargeAmount().unit)
            assertEquals(100L, snap.getChargeAmount().value)
            assertEquals(0, basket.getTotalItemCount())
            assertTrue(activity.isFinishing)
        }
    }

    @Test
    fun `cancelling unit or custom issuer choices leaves basket unchanged`() {
        handler.proceedToCheckout()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertEquals(1, basket.getTotalItemCount())
        assertFalse(activity.isFinishing)

        val item = prepareCustomBasket()
        addSecondBuxMint()
        handler.proceedToCheckout()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        assertEquals(1, basket.getTotalItemCount())
        assertEquals(2500L, basket.getPriceLines("USD").single().value)
        assertNull(item.priceIssuerScope)
        assertNull(shadowOf(activity).nextStartedActivity)
        assertFalse(activity.isFinishing)
    }

    @Test
    fun `single custom charge proceeds directly without mutating catalog item`() {
        for (tipsEnabled in listOf(false, true)) {
            initHandler()
            val item = prepareCustomBasket()
            TipsManager.getInstance(activity).tipsEnabled = tipsEnabled
            handler.proceedToCheckout()
            assertNull(ShadowDialog.getLatestDialog())
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(if (tipsEnabled) TipSelectionActivity::class.java.name else PaymentRequestActivity::class.java.name, intent.component?.className)
            assertEquals("bux", intent.getStringExtra(PaymentRequestActivity.EXTRA_PAYMENT_UNIT))
            assertEquals(2500L, intent.getLongExtra(PaymentRequestActivity.EXTRA_PAYMENT_AMOUNT, 0))
            assertEquals("https://mint.example", intent.getStringExtra(PaymentRequestActivity.EXTRA_PAYMENT_ISSUER_SCOPE))
            val snap = snapshot(intent)
            assertEquals(snap.getChargeAmount(), snap.items.single().getGrossLineAtomicAmount())
            assertNull(item.priceIssuerScope)
            assertEquals(2500L, item.priceAtomic)
            assertEquals(0, basket.getTotalItemCount())
            assertTrue(activity.isFinishing)
        }
    }

    @Test
    fun `nonconvertible custom basket skips choice and pre-scoped custom skips mint picker`() {
        prepareCustomBasket()
        basket.addItem(Item(id = "other", priceUnit = "bux", priceAtomic = 50), 2)
        mints.setMintUnits("https://mint.example", listOf("bux", "sat", "usd"))
        handler.proceedToCheckout()
        assertNull(ShadowDialog.getLatestDialog())
        val snap = snapshot(shadowOf(activity).nextStartedActivity)
        assertEquals("bux", snap.getChargeAmount().unit.value)
        assertEquals(2600L, snap.getChargeAmount().value)
        assertEquals(2, snap.items.size)
        assertTrue(snap.items.all { it.priceIssuerScope == "https://mint.example" })

        initHandler()
        prepareCustomBasket(issuer = "https://mint.example")
        addSecondBuxMint()
        handler.proceedToCheckout()
        assertNull(ShadowDialog.getLatestDialog())
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals("https://mint.example", intent.getStringExtra(PaymentRequestActivity.EXTRA_PAYMENT_ISSUER_SCOPE))
        assertEquals(2500L, intent.getLongExtra(PaymentRequestActivity.EXTRA_PAYMENT_AMOUNT, 0))
    }

    @Test
    fun `two mints with same custom unit prompt selection and record chosen issuer`() {
        prepareCustomBasket()
        addSecondBuxMint()
        TipsManager.getInstance(activity).tipsEnabled = false
        handler.proceedToCheckout()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(2, dialog.listView.adapter.count)
        assertEquals(activity.getString(R.string.mint_selection_title),
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text.toString())
        assertTrue(dialog.listView.adapter.getItem(1).toString().contains("second.example"))
        dialog.listView.performItemClick(null, 1, 1)
        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(PaymentRequestActivity::class.java.name, intent.component?.className)
        assertEquals("https://second.example", intent.getStringExtra(PaymentRequestActivity.EXTRA_PAYMENT_ISSUER_SCOPE))
        assertEquals("https://second.example", snapshot(intent).items.single().priceIssuerScope)
    }

    @Test
    fun `incompatible custom baskets fail closed without fallback`() {
        prepareCustomBasket(issuer = "https://unavailable.example")
        handler.proceedToCheckout()
        assertCheckoutUnavailable()

        prepareCustomBasket(issuer = "https://mint.example")
        addSecondBuxMint()
        basket.addItem(Item(id = "other", priceUnit = "bux", priceAtomic = 50, priceIssuerScope = "https://second.example"), 1)
        handler.proceedToCheckout()
        assertCheckoutUnavailable(expectedCount = 2)

        initHandler()
        prepareCustomBasket()
        basket.addItem(Item(id = "dollars", priceUnit = "usd", priceAtomic = 100), 1)
        handler.proceedToCheckout()
        assertCheckoutUnavailable(expectedCount = 2)

        prepareCustomBasket()
        mints.setMintUnits("https://mint.example", listOf("points"))
        handler.proceedToCheckout()
        assertCheckoutUnavailable()
    }

    @Test
    fun `assigning custom issuer preserves VAT rounding quantity and overflow reporting`() {
        val item = prepareCustomBasket().apply {
            priceAtomic = 101; vatEnabled = true; vatRate = 20; grossPriceAtomic = 122
        }
        basket.updateItemQuantity("espresso", 3)
        handler.proceedToCheckout()
        assertNull(ShadowDialog.getLatestDialog())
        val snap = snapshot(shadowOf(activity).nextStartedActivity)
        val line = snap.items.single()
        assertEquals(101L, line.getNetAtomicAmount().value)
        assertEquals(122L, line.getGrossAtomicAmount().value)
        assertEquals(3, line.quantity)
        assertEquals(366L, snap.getChargeAmount().value)
        assertEquals(snap.getChargeAmount(), line.getGrossLineAtomicAmount())
        assertNull(item.priceIssuerScope)

        initHandler()
        prepareCustomBasket().priceAtomic = Long.MAX_VALUE
        basket.addItem(Item(id = "extra", priceUnit = "bux", priceAtomic = 1), 1)
        handler.proceedToCheckout()
        assertEquals(activity.getString(R.string.checkout_unit_amount_too_large), ShadowToast.getTextOfLatestToast())
        assertNull(shadowOf(activity).nextStartedActivity)
        assertEquals(2, basket.getTotalItemCount())
    }
}
