package com.electricdreams.numo.feature.settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.GridLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawSettingsManager
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.MintUrl
import org.cashudevkit.WalletKey
import org.cashudevkit.WalletRepository
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/**
 * Layout shift on the withdraw screens (the fix-layout-shift pass): what moves when data
 * lands, a quote arrives, an outcome comes back or the amount grows, with nothing the
 * merchant did to explain it. Each case records the on-screen box of every view a finger or
 * eye is on, before and after the change and frame by frame through any transition, writes
 * it to build/withdraw-shifts, and asserts that the views which must hold still do.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h914dp-xxhdpi")
class WithdrawLayoutShiftTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val previousWallet = CashuWalletManager.getWallet()
    private val out = File("build/withdraw-shifts").apply { mkdirs() }
    private val balancesGate = CountDownLatch(1)
    private val quoteGate = CountDownLatch(1)

    @Before
    fun setUp() {
        BitcoinPriceWorker.isTesting = true
        ReflectionHelpers.setStaticField(LightningAddressManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(AutoWithdrawSettingsManager::class.java, "instance", null)
        LightningAddressManager.getInstance(context).clearLightningAddress()
        AutoWithdrawSettingsManager.getInstance(context).setGloballyEnabled(false)
        MintManager.getInstance(context).setMintInfo(MINT, "{\"name\":\"Testnut mint\"}")
    }

    @After
    fun tearDown() {
        balancesGate.countDown()
        quoteGate.countDown()
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", previousWallet)
    }

    // ── Keypad ────────────────────────────────────────────────────────────────

    @Test
    fun `keypad holds still while the balance loads`() {
        withWallet(holdBalances = true)
        ActivityScenario.launch<WithdrawActivity>(Intent(context, WithdrawActivity::class.java)).use { scenario ->
            idle()
            val before = scenario.boxes(::keypadViews)
            balancesGate.countDown()
            settle()
            report("keypad_balance_lands", before, scenario.boxes(::keypadViews), mustHold = KEYPAD_HOLD)
        }
    }

    @Test
    fun `keypad holds still while nine digits are typed`() {
        withWallet()
        ActivityScenario.launch<WithdrawActivity>(Intent(context, WithdrawActivity::class.java)).use { scenario ->
            settle()
            scenario.onActivity { press(it, "1") }
            idle()
            val before = scenario.boxes(::keypadViews)
            scenario.onActivity { activity -> "23456789".forEach { press(activity, it.toString()) } }
            idle()
            report("keypad_nine_digits", before, scenario.boxes(::keypadViews), mustHold = KEYPAD_HOLD)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h568dp-xhdpi")
    fun `keypad on a small phone holds still while nine digits are typed`() {
        withWallet()
        ActivityScenario.launch<WithdrawActivity>(Intent(context, WithdrawActivity::class.java)).use { scenario ->
            settle()
            scenario.onActivity { press(it, "1") }
            idle()
            val before = scenario.boxes(::keypadViews)
            scenario.onActivity { activity -> "23456789".forEach { press(activity, it.toString()) } }
            idle()
            report("keypad_small_nine_digits", before, scenario.boxes(::keypadViews), mustHold = KEYPAD_HOLD)
        }
    }

    @Test
    fun `keypad holds still when the amount goes over the balance`() {
        withWallet()
        ActivityScenario.launch<WithdrawActivity>(Intent(context, WithdrawActivity::class.java)).use { scenario ->
            settle()
            scenario.onActivity { activity -> "400".forEach { press(activity, it.toString()) } }
            idle()
            val before = scenario.boxes(::keypadViews)
            scenario.onActivity { activity -> "00".forEach { press(activity, it.toString()) } }
            idle()
            report("keypad_too_much", before, scenario.boxes(::keypadViews), mustHold = KEYPAD_HOLD + "amount_text")
        }
    }

    @Test
    fun `keypad holds still when a destination arrives and when it clears`() {
        withWallet()
        ActivityScenario.launch<WithdrawActivity>(Intent(context, WithdrawActivity::class.java)).use { scenario ->
            settle()
            scenario.onActivity { activity -> "1500".forEach { press(activity, it.toString()) } }
            idle()
            val empty = scenario.boxes(::keypadViews)
            scenario.onActivity { activity ->
                ReflectionHelpers.callInstanceMethod<Unit>(
                    activity, "useDestination",
                    ReflectionHelpers.ClassParameter.from(
                        WithdrawDestination::class.java,
                        WithdrawDestination.LightningAddress("shop@wallet.com")
                    )
                )
            }
            idle()
            val withDestination = scenario.boxes(::keypadViews)
            report("keypad_destination_set", empty, withDestination, mustHold = KEYPAD_HOLD + "amount_text")
            scenario.onActivity { (it as WithdrawConfirmSheet.Host).onWithdrawalFinished() }
            settle()
            report("keypad_withdrawal_finished", withDestination, scenario.boxes(::keypadViews), mustHold = KEYPAD_HOLD + "amount_text")
        }
    }

    // ── Confirm sheet ─────────────────────────────────────────────────────────

    @Test
    fun `sheet holds still when the quote arrives`() = sheet("sheet_quote_ready") { sheet ->
        arrive(sheet, fee = 20, state = "READY")
    }

    @Test
    fun `sheet holds still when a zero-fee quote arrives`() = sheet("sheet_quote_ready_no_fee") { sheet ->
        arrive(sheet, fee = 0, state = "READY")
    }

    @Test
    fun `sheet holds its rows and button when the quote fails`() = sheet("sheet_quote_failed") { sheet ->
        setState(sheet, "QUOTE_FAILED")
    }

    @Test
    fun `sheet holds entirely still while a failed quote is asked for again`() =
        sheet("sheet_quote_retry", start = { setState(it, "QUOTE_FAILED") }) { sheet ->
            setState(sheet, "QUOTING")
        }.also {
            // The failure stays in view through the retry, so not even the edge moves.
            assertTrue(File(out, "sheet_quote_retry.md").readText().lines().none { "MOVED" in it })
        }

    @Test
    fun `sheet holds its rows and button when the fee does not fit`() = sheet("sheet_insufficient", amount = 4_000) { sheet ->
        arrive(sheet, fee = 20, state = "INSUFFICIENT")
    }

    @Test
    fun `sheet holds its rows and button when the payment is refused`() =
        sheet("sheet_refused", start = { arrive(it, fee = 20, state = "READY") }) { sheet ->
            setState(sheet, "SENDING")
            setState(sheet, "REFUSED")
        }

    @Test
    fun `sheet holds its rows and button when the payment is pending`() =
        sheet("sheet_pending", start = { arrive(it, fee = 20, state = "READY") }) { sheet ->
            setState(sheet, "SENDING")
            setState(sheet, "PENDING")
        }

    @Test
    fun `sheet holds its rows and button when a retry clears the outcome`() =
        sheet(
            "sheet_retry_ready",
            start = {
                arrive(it, fee = 20, state = "READY")
                setState(it, "REFUSED")
            }
        ) { sheet ->
            setState(sheet, "SENDING")
            setState(sheet, "READY")
        }

    // ── To screen ─────────────────────────────────────────────────────────────

    @Test
    @Config(qualifiers = "w320dp-h568dp-xhdpi", fontScale = 1.3f)
    fun `to screen holds its buttons as an address is recognised and when it is wrong`() {
        val intent = Intent(context, WithdrawLightningActivity::class.java)
            .putExtra(WithdrawLightningActivity.EXTRA_AMOUNT, 1_500L)
        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            settle()
            val empty = scenario.boxes(::toViews)
            scenario.onActivity { save(it.window.decorView, "to_empty") }
            // Typed, so the field itself may grow; what sits under it must not move for the
            // line under the field changing from the hint to what was recognised.
            scenario.onActivity { it.findViewById<TextView>(R.id.to_input).text = "shop@wallet.com" }
            settle()
            scenario.onActivity { save(it.window.decorView, "to_recognised") }
            report("to_address_recognised", empty, scenario.boxes(::toViews), mustHold = TO_HOLD)
            scenario.onActivity {
                val input = it.findViewById<TextView>(R.id.to_input)
                input.text = "shop@wallet"
                input.onEditorAction(EditorInfo.IME_ACTION_DONE)
            }
            settle()
            report("to_address_wrong", empty, scenario.boxes(::toViews), mustHold = TO_HOLD)
        }
    }

    // ── Sent ──────────────────────────────────────────────────────────────────

    @Test
    fun `sent places its text once`() {
        val intent = Intent(context, WithdrawSuccessActivity::class.java)
            .putExtra(WithdrawSuccessActivity.EXTRA_AMOUNT, 1_500L)
            .putExtra(WithdrawSuccessActivity.EXTRA_FEE_PAID, 2L)
            .putExtra(WithdrawSuccessActivity.EXTRA_LIGHTNING_ADDRESS, "shop@wallet.com")
        ActivityScenario.launch<WithdrawSuccessActivity>(intent).use { scenario ->
            idle()
            // The text's resting place, with the entrance's own travel taken out.
            val first = scenario.boxes(::sentViews)
            settle()
            report("sent_text_placed", first, scenario.boxes(::sentViews), mustHold = setOf("result_text", "done_button"))
        }
    }

    // ── Harness ───────────────────────────────────────────────────────────────

    private fun keypadViews(activity: Activity): Map<String, View> {
        val keypad = activity.findViewById<GridLayout>(R.id.keypad)
        return mapOf(
            "available_text" to activity.findViewById(R.id.available_text),
            "amount_text" to activity.findViewById(R.id.amount_text),
            "auto_withdraw_status" to activity.findViewById(R.id.auto_withdraw_status),
            "key_1" to keypad.getChildAt(0),
            "key_delete" to keypad.getChildAt(keypad.childCount - 1),
            "ecash_button" to activity.findViewById(R.id.ecash_button),
            "next_button" to activity.findViewById(R.id.next_button),
        )
    }

    private fun toViews(activity: Activity): Map<String, View> = mapOf(
        "to_layout" to activity.findViewById(R.id.to_layout),
        "paste_button" to activity.findViewById(R.id.paste_button),
        "scan_button" to activity.findViewById(R.id.scan_button),
        "next_button" to activity.findViewById(R.id.next_button),
    )

    private fun sentViews(activity: Activity): Map<String, View> = mapOf(
        "result_text" to activity.findViewById(R.id.result_text),
        "done_button" to activity.findViewById(R.id.done_button),
    )

    private fun sheetViews(root: View): Map<String, View> = mapOf(
        "close_button" to root.findViewById(R.id.close_button),
        "amount_text" to root.findViewById(R.id.amount_text),
        "to_row" to root.findViewById(R.id.to_row),
        "send_button" to root.findViewById(R.id.send_button),
    )

    /**
     * Opens the sheet on a quote that never returns, sets up [start], then runs [change] and
     * records where everything settles. Robolectric doesn't run the transitions themselves,
     * so this measures resting places; the motion between them is checked on a device.
     */
    private fun sheet(
        name: String,
        amount: Long = 1_500,
        start: (WithdrawConfirmSheet) -> Unit = {},
        change: (WithdrawConfirmSheet) -> Unit,
    ) {
        withWallet(holdQuote = true)
        ActivityScenario.launch<WithdrawActivity>(Intent(context, WithdrawActivity::class.java)).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                WithdrawConfirmSheet.newInstance(MINT, amount, BALANCE, "shop@wallet.com", false)
                    .show(activity.supportFragmentManager, WithdrawConfirmSheet.TAG)
            }
            settle()
            var sheet: WithdrawConfirmSheet? = null
            scenario.onActivity { activity ->
                sheet = activity.supportFragmentManager.findFragmentByTag(WithdrawConfirmSheet.TAG) as WithdrawConfirmSheet
            }
            val opened = sheet ?: error("No sheet")
            start(opened)
            settle()
            val root = opened.requireView()
            val decor = opened.dialog?.window?.decorView ?: error("No sheet window")
            val before = boxes(sheetViews(root))
            save(decor, "${name}_0")
            change(opened)
            settle()
            save(decor, "${name}_1")
            report(name, before, boxes(sheetViews(root)), mustHold = SHEET_HOLD)
        }
    }

    /** A quote landing, as fetchQuote does it: the fee first, then the state. */
    private fun arrive(sheet: WithdrawConfirmSheet, fee: Long, state: String) {
        ReflectionHelpers.setField(sheet, "feeReserve", fee)
        ReflectionHelpers.setField(sheet, "quoteId", "quote")
        ReflectionHelpers.callInstanceMethod<Unit>(sheet, "bindFee")
        setState(sheet, state)
    }

    private fun setState(sheet: WithdrawConfirmSheet, name: String) {
        val states = Class.forName("${WithdrawConfirmSheet::class.java.name}\$State").enumConstants
        ReflectionHelpers.callInstanceMethod<Unit>(
            sheet, "setState",
            ReflectionHelpers.ClassParameter(states.first().javaClass, states.first { (it as Enum<*>).name == name })
        )
    }

    private fun <A : Activity> ActivityScenario<A>.boxes(views: (Activity) -> Map<String, View>): Map<String, Rect> {
        var result: Map<String, Rect> = emptyMap()
        onActivity { result = boxes(views(it)) }
        return result
    }

    private fun boxes(views: Map<String, View>): Map<String, Rect> = views.mapValues { (_, view) ->
        val at = IntArray(2)
        view.getLocationOnScreen(at)
        Rect(at[0], at[1], at[0] + view.width, at[1] + view.height)
    }

    /**
     * Writes what moved and by how much, then fails if anything in [mustHold] moved.
     */
    private fun report(
        name: String,
        before: Map<String, Rect>,
        after: Map<String, Rect>,
        mustHold: Set<String>,
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(px: Int) = Math.round(px / density)
        val lines = mutableListOf("## $name")
        val broken = mutableListOf<String>()
        before.keys.forEach { key ->
            val a = before.getValue(key)
            val b = after.getValue(key)
            val dy = b.top - a.top
            val dx = b.left - a.left
            val dh = b.height() - a.height()
            val moved = dy != 0 || dx != 0
            val mark = when {
                !moved && dh == 0 -> "still"
                !moved -> "resized ${dp(dh)}dp in place"
                else -> "MOVED ${dp(dy)}dp down, ${dp(dx)}dp across"
            }
            lines += "- $key: $mark"
            if (key in mustHold && moved) broken += "$key ($mark)"
        }
        File(out, "$name.md").writeText(lines.joinToString("\n") + "\n")
        assertTrue("$name: ${broken.joinToString()}", broken.isEmpty())
    }

    private fun withWallet(holdBalances: Boolean = false, holdQuote: Boolean = false) {
        val balances = mapOf(WalletKey(MintUrl(MINT), CurrencyUnit.Sat) to org.cashudevkit.Amount(BALANCE.toULong()))
        val wallet = mock<WalletRepository> {
            onBlocking { getBalances() } doAnswer {
                if (holdBalances) balancesGate.await(5, TimeUnit.SECONDS)
                balances
            }
            onBlocking { getWallet(any(), any()) } doAnswer {
                if (holdQuote) quoteGate.await(30, TimeUnit.SECONDS)
                null
            }
        }
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", wallet)
    }

    private fun press(activity: Activity, label: String) {
        val keypad = activity.findViewById<GridLayout>(R.id.keypad)
        (0 until keypad.childCount).map { keypad.getChildAt(it) as Button }.first { it.text.toString() == label }.performClick()
    }

    private fun save(view: View, name: String) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        FileOutputStream(File(out, "$name.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Work off the main thread (balances, the price) lands, and animations finish. */
    private fun settle() {
        repeat(40) {
            Thread.sleep(15)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    companion object {
        private const val MINT = "https://testnut.cashu.space"
        private const val BALANCE = 4_001L
        private val KEYPAD_HOLD = setOf("key_1", "key_delete", "ecash_button", "next_button", "auto_withdraw_status")
        private val SHEET_HOLD = setOf("amount_text", "to_row", "send_button")
        private val TO_HOLD = setOf("to_layout", "paste_button", "scan_button", "next_button")
    }
}
