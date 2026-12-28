package com.electricdreams.numo.feature.settings

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.GridLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawSettingsManager
import com.google.android.material.chip.Chip
import java.util.concurrent.TimeUnit
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.MintUrl
import org.cashudevkit.WalletKey
import org.cashudevkit.WalletRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class WithdrawActivityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val previousWallet = CashuWalletManager.getWallet()

    @Before
    fun setUp() {
        BitcoinPriceWorker.isTesting = true
        ReflectionHelpers.setStaticField(LightningAddressManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(AutoWithdrawSettingsManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(MintManager::class.java, "instance", null)
        LightningAddressManager.getInstance(context).clearLightningAddress()
        AutoWithdrawSettingsManager.getInstance(context).setGloballyEnabled(false)
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", previousWallet)
    }

    @Test
    fun `without a wallet yet the balance waits instead of claiming zero`() {
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", null)

        launch { activity ->
            assertEquals(View.INVISIBLE, activity.findViewById<View>(R.id.available_text).visibility)
            assertFalse(button(activity, R.id.next_button).isEnabled)
        }
    }

    @Test
    fun `the keys build the amount and Next waits for one`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            assertEquals(activity.getString(R.string.withdraw_available, sats(4_001)), text(activity, R.id.available_text))
            assertEquals(sats(0), text(activity, R.id.amount_text))
            assertFalse(button(activity, R.id.next_button).isEnabled)

            press(activity, "1", "5", "0", "0")

            assertEquals(sats(1_500), text(activity, R.id.amount_text))
            assertTrue(button(activity, R.id.next_button).isEnabled)
        }
    }

    @Test
    fun `Max leaves room for routing fees`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            press(activity, activity.getString(R.string.withdraw_amount_max))

            assertEquals(sats(3_920), text(activity, R.id.amount_text))
        }
    }

    @Test
    fun `Max eases the amount in, and a key typed over it lands at once`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            val amount = activity.findViewById<TextView>(R.id.amount_text)
            val fiat = activity.findViewById<TextView>(R.id.fiat_text)

            press(activity, activity.getString(R.string.withdraw_amount_max))

            // Arriving: faded, and above the place it settles into.
            assertTrue(amount.alpha < 1f)
            assertTrue(amount.translationY < 0f)
            assertTrue(fiat.translationY < 0f)

            press(activity, "<")

            assertEquals(sats(392), text(activity, R.id.amount_text))
            listOf(amount, fiat).forEach {
                assertEquals(1f, it.alpha)
                assertEquals(0f, it.translationY)
            }
        }
    }

    @Test
    fun `with Remove animations on, Max fills the amount in place`() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            val amount = activity.findViewById<TextView>(R.id.amount_text)

            press(activity, activity.getString(R.string.withdraw_amount_max))

            assertEquals(sats(3_920), text(activity, R.id.amount_text))
            assertEquals(1f, amount.alpha)
            assertEquals(0f, amount.translationY)
        }
    }

    @Test
    fun `more than the balance says so and holds the actions back`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            press(activity, "9", "9", "9", "9", "9")

            assertEquals(
                activity.getString(R.string.withdraw_amount_too_large, sats(4_001)),
                text(activity, R.id.available_text)
            )
            assertFalse(button(activity, R.id.next_button).isEnabled)
        }
    }

    @Test
    fun `the only way on is Next`() {
        launch { activity ->
            val actions = activity.findViewById<android.view.ViewGroup>(R.id.action_bar)
            assertEquals(1, actions.childCount)
            assertEquals(R.id.next_button, actions.getChildAt(0).id)
        }
    }

    @Test
    fun `Next without a saved address asks where to send`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            press(activity, "1", "0", "0")
            button(activity, R.id.next_button).performClick()

            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawLightningActivity::class.java.name, started.component?.className)
            assertEquals(100L, started.getLongExtra(WithdrawLightningActivity.EXTRA_AMOUNT, 0))
        }
    }

    @Test
    fun `Next with a saved address still asks where, with it filled in`() {
        withBalance(4_001)
        LightningAddressManager.getInstance(context).setLightningAddress("shop@wallet.com")

        launch { activity ->
            awaitBalance(activity)
            press(activity, "1", "0", "0")
            button(activity, R.id.next_button).performClick()
            // A second tap before the screen opens doesn't open another.
            button(activity, R.id.next_button).performClick()

            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawLightningActivity::class.java.name, started.component?.className)
            assertEquals("shop@wallet.com", started.getStringExtra(WithdrawLightningActivity.EXTRA_CURRENT))
            assertEquals(4_001L, started.getBundleExtra(WithdrawLightningActivity.EXTRA_CONFIRM_ARGS)?.getLong(WithdrawConfirmActivity.EXTRA_BALANCE))
            assertEquals(null, shadowOf(activity).nextStartedActivity)
        }
    }

    @Test
    fun `Next with a scanned invoice goes straight to confirm`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity, "useDestination",
                ReflectionHelpers.ClassParameter.from(
                    WithdrawDestination::class.java,
                    WithdrawDestination.Invoice(INVOICE_1K, 1_000)
                )
            )
            button(activity, R.id.next_button).performClick()

            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawConfirmActivity::class.java.name, started.component?.className)
            assertEquals(INVOICE_1K, started.getStringExtra(WithdrawConfirmActivity.EXTRA_DESTINATION))
        }
    }

    @Test
    fun `a scanned invoice with no amount is turned away here when the mint can't pay one`() {
        withBalance(4_001)
        MintManager.getInstance(context).setMintInfo(MINT, mintInfo(amountless = false))

        launch { activity ->
            awaitBalance(activity)
            press(activity, "2", "1")
            scan(activity, INVOICE_NO_AMOUNT)

            assertEquals(activity.getString(R.string.withdraw_amountless_unsupported), snackbar(activity))
            // Nothing else changed: the amount stays typed and Next still asks where.
            assertEquals(View.INVISIBLE, activity.findViewById<View>(R.id.to_text).visibility)
            assertEquals(sats(21), text(activity, R.id.amount_text))
            button(activity, R.id.next_button).performClick()
            assertEquals(WithdrawLightningActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
        }
    }

    @Test
    fun `a scanned invoice with no amount is kept when the mint pays one, or when that isn't known yet`() {
        for (info in listOf(mintInfo(amountless = true), null)) {
            withBalance(4_001)
            ReflectionHelpers.setStaticField(MintManager::class.java, "instance", null)
            info?.let { MintManager.getInstance(context).setMintInfo(MINT, it) }

            launch { activity ->
                awaitBalance(activity)
                press(activity, "2", "1")
                scan(activity, INVOICE_NO_AMOUNT)

                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.to_text).visibility)
                button(activity, R.id.next_button).performClick()
                assertEquals(WithdrawConfirmActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
            }
        }
    }

    @Test
    fun `a scanned address is looked up on To before Confirm`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            ReflectionHelpers.callInstanceMethod<Unit>(
                activity, "useDestination",
                ReflectionHelpers.ClassParameter.from(
                    WithdrawDestination::class.java,
                    WithdrawDestination.LightningAddress("till@wallet.com")
                )
            )
            press(activity, "1", "0", "0")
            button(activity, R.id.next_button).performClick()

            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawLightningActivity::class.java.name, started.component?.className)
            assertEquals("till@wallet.com", started.getStringExtra(WithdrawLightningActivity.EXTRA_CURRENT))
        }
    }

    @Test
    fun `Next without an address asks where, then carries on to confirm`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            press(activity, "1", "0", "0")
            button(activity, R.id.next_button).performClick()

            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawLightningActivity::class.java.name, started.component?.className)
            val args = started.getBundleExtra(WithdrawLightningActivity.EXTRA_CONFIRM_ARGS)
            assertEquals(MINT, args?.getString(WithdrawConfirmActivity.EXTRA_MINT_URL))
            assertEquals(100L, args?.getLong(WithdrawConfirmActivity.EXTRA_AMOUNT))
        }
    }

    @Test
    fun `a withdrawal that ended starts the keypad over, showing nothing stale`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            press(activity, "1", "0", "0")
            button(activity, R.id.next_button).performClick()
            val started = shadowOf(activity).nextStartedActivity

            // Confirm (by way of To) answers with where the money went and that it's done.
            shadowOf(activity).receiveResult(
                started,
                android.app.Activity.RESULT_OK,
                Intent()
                    .putExtra(WithdrawConfirmActivity.EXTRA_DESTINATION, "shop@wallet.com")
                    .putExtra(WithdrawConfirmActivity.EXTRA_ENDED, true)
            )
            idle()

            assertEquals(sats(0), text(activity, R.id.amount_text))
            assertEquals(View.INVISIBLE, activity.findViewById<View>(R.id.to_text).visibility)
            // A first address is kept, so the next withdrawal goes straight to confirm.
            assertEquals("shop@wallet.com", LightningAddressManager.getInstance(context).getLightningAddress())
        }
    }

    @Test
    fun `leaving Sent starts the keypad over and keeps a first address`() {
        withBalance(4_001)
        val keypad = Robolectric.buildActivity(WithdrawActivity::class.java).setup()
        val activity = keypad.get()
        awaitBalance(activity)
        press(activity, "1", "0", "0")

        // To closes on the way back without passing anything on, so this is all that arrives.
        keypad.pause().newIntent(backFromSent("shop@wallet.com")).resume()
        idle()

        assertEquals(sats(0), text(activity, R.id.amount_text))
        assertEquals(View.INVISIBLE, activity.findViewById<View>(R.id.to_text).visibility)
        assertEquals("shop@wallet.com", LightningAddressManager.getInstance(context).getLightningAddress())
        keypad.pause().stop().destroy()
    }

    @Test
    fun `backing out of confirm keeps the amount and shows where it was going`() {
        withBalance(4_001)

        launch { activity ->
            awaitBalance(activity)
            press(activity, "1", "0", "0")
            button(activity, R.id.next_button).performClick()
            val started = shadowOf(activity).nextStartedActivity

            shadowOf(activity).receiveResult(
                started,
                android.app.Activity.RESULT_OK,
                Intent()
                    .putExtra(WithdrawConfirmActivity.EXTRA_DESTINATION, "shop@wallet.com")
                    .putExtra(WithdrawConfirmActivity.EXTRA_ENDED, false)
            )
            idle()

            assertEquals(sats(100), text(activity, R.id.amount_text))
            assertEquals(
                activity.getString(R.string.withdraw_to_value, "shop@wallet.com"),
                text(activity, R.id.to_text)
            )
        }
    }

    @Test
    fun `auto-withdraw's state stays in sight`() {
        val settings = AutoWithdrawSettingsManager.getInstance(context)

        launch { activity ->
            assertEquals(activity.getString(R.string.withdraw_auto_status_off), text(activity, R.id.auto_withdraw_status))
            assertEquals(activity.getColor(R.color.color_text_tertiary), dot(activity))
        }

        settings.setGloballyEnabled(true)
        settings.setDefaultLightningAddress("")
        launch { activity ->
            assertEquals(
                activity.getString(R.string.withdraw_auto_status_needs_address),
                text(activity, R.id.auto_withdraw_status)
            )
            assertEquals(activity.getColor(R.color.color_error), dot(activity))
        }

        settings.setDefaultLightningAddress("shop@wallet.com")
        settings.setDefaultThreshold(50_000)
        launch { activity ->
            assertEquals(
                activity.getString(R.string.withdraw_auto_status_on, sats(50_000)),
                text(activity, R.id.auto_withdraw_status)
            )
            assertEquals(activity.getColor(R.color.color_primary), dot(activity))
        }
    }

    /** What Sent opens the keypad with when Done is tapped. */
    private fun backFromSent(address: String): Intent {
        val sent = Intent(context, WithdrawSuccessActivity::class.java)
            .putExtra(WithdrawSuccessActivity.EXTRA_AMOUNT, 100L)
            .putExtra(WithdrawSuccessActivity.EXTRA_LIGHTNING_ADDRESS, address)
        lateinit var back: Intent
        ActivityScenario.launch<WithdrawSuccessActivity>(sent).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<View>(R.id.done_button).performClick()
                back = shadowOf(activity).nextStartedActivity
            }
        }
        return back
    }

    private fun withBalance(sats: Long) {
        val balances = mapOf(WalletKey(MintUrl(MINT), CurrencyUnit.Sat) to org.cashudevkit.Amount(sats.toULong()))
        val wallet = mock<WalletRepository> { onBlocking { getBalances() } doReturn balances }
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", wallet)
    }

    private fun launch(block: (WithdrawActivity) -> Unit) {
        ActivityScenario.launch<WithdrawActivity>(Intent(context, WithdrawActivity::class.java)).use { scenario ->
            idle()
            scenario.onActivity(block)
        }
    }

    /** Balances load off the main thread; wait for the balance line to fill in. */
    private fun awaitBalance(activity: WithdrawActivity) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!text(activity, R.id.available_text).contains(sats(4_001)) && System.nanoTime() < deadline) {
            Thread.sleep(10)
            idle()
        }
    }

    /** Taps keypad keys by their label. */
    private fun press(activity: WithdrawActivity, vararg labels: String) {
        val keypad = activity.findViewById<GridLayout>(R.id.keypad)
        labels.forEach { label ->
            (0 until keypad.childCount)
                .map { keypad.getChildAt(it) as Button }
                .first { it.text.toString() == label }
                .performClick()
        }
    }

    private fun sats(value: Long) = Amount(value, Amount.Currency.BTC).toString()

    /** What the scanner hands back, as the keypad receives it. */
    private fun scan(activity: WithdrawActivity, raw: String) {
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity, "onScanned", ReflectionHelpers.ClassParameter.from(String::class.java, raw)
        )
        idle()
    }

    private fun snackbar(activity: WithdrawActivity): String? =
        activity.window.decorView.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString()

    /** The mint's cached info, as Numo stores it, saying whether it pays invoices with no amount. */
    private fun mintInfo(amountless: Boolean) =
        """{"nuts":{"5":{"disabled":false,"methods":[{"method":"bolt11","unit":"sat","amountless":$amountless}]}}}"""

    private fun text(activity: WithdrawActivity, id: Int) = activity.findViewById<TextView>(id).text.toString()

    /** The auto-withdraw chip's dot color. */
    private fun dot(activity: WithdrawActivity) =
        activity.findViewById<Chip>(R.id.auto_withdraw_status).chipIconTint?.defaultColor

    private fun button(activity: WithdrawActivity, id: Int) = activity.findViewById<Button>(id)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    companion object {
        private const val MINT = "https://mint.example.com"

        /** BOLT11's own example of an invoice that names no amount. */
        private const val INVOICE_NO_AMOUNT =
            "lnbc1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdpl2pkx2ctnv5sxxmmwwd5kgetjypeh2ursdae8g6twvus8g6rfwvs8qun0dfjkxaq8rkx3yf5tcsyz3d73gafnh3cax9rn449d9p5uxz9ezhhypd0elx87sjle52x86fux2ypatgddc6k63n7erqz25le42c4u4ecky03ylcqca784w"

        /** A signed invoice for 1,000 sat (a throwaway key). */
        private const val INVOICE_1K =
            "lnbc10u1p439dcupp5p23th3he3ru6emeny7l9nanm8jldvtgfez64qajss346scsczpqssp564rcq5s5jtrtnh3xy9hcd4eq3m4pdsk5e6pa0ntj52fe9v3v5t6sdqade6k6meqwa5hg6rywfshwgr5v4ehgcqpjxqrrss9qrsgqymugw83urtsx2g7wdleucdxazsqesagek6ekzljspvylhaxyjzwkkxays42zdud82rkaqgm0a4f95cqthaysuy6334h5lu9c3cr3eysp8pp33g"
    }
}
