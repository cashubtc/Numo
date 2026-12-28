package com.electricdreams.numo.feature.settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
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
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawSettingsManager
import com.electricdreams.numo.ui.components.ConfirmationBottomSheet
import java.io.File
import java.io.FileOutputStream
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.MintUrl
import org.cashudevkit.WalletKey
import org.cashudevkit.WalletRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/**
 * Worst-case data for the withdraw screens (the break-ui pass): the same screens with demo data,
 * the realistic worst case, an empty wallet and a single sat, at Pixel 7a size, at a 320dp phone
 * and at the largest font. Each renders to build/withdraw-renders for a look, and asserts what
 * must hold: amounts on one line, actions on screen and unclipped.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h914dp-xxhdpi")
class WithdrawWorstCaseRenderTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val previousWallet = CashuWalletManager.getWallet()
    private val out = File("build/withdraw-renders").apply { mkdirs() }

    @Before
    fun setUp() {
        BitcoinPriceWorker.isTesting = true
        ReflectionHelpers.setStaticField(LightningAddressManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(AutoWithdrawSettingsManager::class.java, "instance", null)
        LightningAddressManager.getInstance(context).clearLightningAddress()
        AutoWithdrawSettingsManager.getInstance(context).setGloballyEnabled(false)
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", previousWallet)
    }

    // ── Keypad ────────────────────────────────────────────────────────────────

    @Test
    fun `keypad with demo data`() = keypad("keypad_demo", mapOf(DEMO_MINT to 4_001L), type = "1500")

    @Test
    fun `keypad with the worst case`() {
        worstCaseSettings()
        keypad("keypad_worst", WORST_MINTS, type = "999999999", destination = LONG_ADDRESS)
    }

    @Test
    fun `keypad picking from a mint with a long name`() =
        keypad("keypad_long_mint", WORST_MINTS, type = "1500")

    @Test
    fun `keypad with two mints of the same name`() =
        keypad("keypad_same_name", mapOf(DEMO_MINT to 4_001L, SAME_NAME_MINT to 3_000L), type = "1500")

    @Test
    fun `keypad with an empty wallet`() = keypad("keypad_empty", emptyMap(), type = "")

    @Test
    fun `keypad with one sat`() = keypad("keypad_one", mapOf(DEMO_MINT to 1L), type = "1")

    @Test
    @Config(qualifiers = "w320dp-h568dp-xhdpi")
    fun `keypad on a small phone with the worst case`() {
        worstCaseSettings()
        keypad("keypad_small_worst", WORST_MINTS, type = "999999999", destination = LONG_ADDRESS)
    }

    @Test
    @Config(fontScale = 2.0f)
    fun `keypad at the largest font with the worst case`() {
        worstCaseSettings()
        keypad("keypad_font200_worst", WORST_MINTS, type = "123456789", destination = LONG_ADDRESS)
    }

    @Test
    @Config(qualifiers = "w411dp-h914dp-night-xxhdpi")
    fun `keypad in dark with the worst case`() {
        worstCaseSettings()
        keypad("keypad_dark_worst", WORST_MINTS, type = "999999999", destination = LONG_ADDRESS)
    }

    // ── Confirm ───────────────────────────────────────────────────────────────

    @Test
    fun `confirm with demo data`() = confirm("confirm_demo", 1_500, 4_001, DEMO_ADDRESS, showFrom = false, fee = 20)

    @Test
    fun `confirm with the worst case`() =
        confirm("confirm_worst", 123_456_789, 123_456_799, LONG_ADDRESS, showFrom = true, fee = 2_469_136, state = "INSUFFICIENT")

    @Test
    @Config(qualifiers = "w320dp-h568dp-xhdpi", fontScale = 1.3f)
    fun `confirm on a small phone at a large font, refused`() =
        confirm("confirm_small_refused", 999_999_999, 999_999_999, LONG_INVOICE, showFrom = true, fee = 9_999_999, state = "REFUSED")

    @Test
    @Config(qualifiers = "w411dp-h914dp-night-xxhdpi")
    fun `confirm in dark, still sending`() =
        confirm("confirm_dark_pending", 1_500, 4_001, DEMO_ADDRESS, showFrom = false, fee = 20, state = "PENDING")

    // ── To, Sent ──────────────────────────────────────────────────────────────

    @Test
    @Config(qualifiers = "w320dp-h568dp-xhdpi", fontScale = 1.3f)
    fun `to screen on a small phone at a large font`() {
        val intent = Intent(context, WithdrawLightningActivity::class.java)
            .putExtra(WithdrawLightningActivity.EXTRA_AMOUNT, 999_999_999L)
            .putExtra(WithdrawLightningActivity.EXTRA_CURRENT, LONG_INVOICE)
            .putExtra(
                WithdrawLightningActivity.EXTRA_CONFIRM_ARGS,
                WithdrawConfirmActivity.args(LONG_NAME_MINT, 999_999_999L, 999_999_999L, showFrom = true)
            )
        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            idle()
            scenario.onActivity { activity ->
                save(activity, "to_small_worst")
                assertOnScreen(activity, activity.findViewById(R.id.next_button))
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.ecash_row).visibility)
            }
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h568dp-xhdpi", fontScale = 1.3f)
    fun `ecash sheet on a small phone at a large font`() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        val intent = Intent(context, WithdrawLightningActivity::class.java)
            .putExtra(WithdrawLightningActivity.EXTRA_AMOUNT, 999_999_999L)
            .putExtra(WithdrawLightningActivity.EXTRA_CURRENT, LONG_INVOICE)
            .putExtra(
                WithdrawLightningActivity.EXTRA_CONFIRM_ARGS,
                WithdrawConfirmActivity.args(LONG_NAME_MINT, 999_999_999L, 999_999_999L, showFrom = true)
            )
        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            idle()
            scenario.onActivity { it.findViewById<View>(R.id.ecash_row).performClick() }
            settle()
            scenario.onActivity { activity ->
                val sheet = activity.supportFragmentManager.fragments.filterIsInstance<ConfirmationBottomSheet>().single()
                val root = requireNotNull(sheet.requireDialog().window).decorView
                save(root, "ecash_sheet_small_worst")
                // The whole warning and its button fit, with nothing scrolled away.
                val button = root.findViewById<View>(R.id.confirm_button)
                val box = Rect()
                assertTrue("confirm_button is on screen", button.getGlobalVisibleRect(box) && box.height() == button.height)
            }
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h568dp-xhdpi", fontScale = 1.3f)
    fun `sent on a small phone at a large font`() {
        val intent = Intent(context, WithdrawSuccessActivity::class.java)
            .putExtra(WithdrawSuccessActivity.EXTRA_AMOUNT, 999_999_999L)
            .putExtra(WithdrawSuccessActivity.EXTRA_FEE_PAID, 9_999_999L)
            .putExtra(WithdrawSuccessActivity.EXTRA_LIGHTNING_ADDRESS, LONG_ADDRESS)
        ActivityScenario.launch<WithdrawSuccessActivity>(intent).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                save(activity, "sent_small_worst")
                assertEquals(1, activity.findViewById<TextView>(R.id.amount_text).lineCount)
                assertOnScreen(activity, activity.findViewById(R.id.done_button))
            }
        }
    }

    // ── Harness ───────────────────────────────────────────────────────────────

    private fun keypad(name: String, balances: Map<String, Long>, type: String, destination: String? = null) {
        withBalances(balances)
        ActivityScenario.launch<WithdrawActivity>(Intent(context, WithdrawActivity::class.java)).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                type.forEach { press(activity, it.toString()) }
                destination?.let { raw ->
                    ReflectionHelpers.callInstanceMethod<Unit>(
                        activity, "useDestination",
                        ReflectionHelpers.ClassParameter.from(
                            WithdrawDestination::class.java,
                            WithdrawDestination.parse(raw) { it.contains('@') }
                        )
                    )
                }
            }
            idle()
            scenario.onActivity { activity ->
                save(activity, name)
                val amount = activity.findViewById<TextView>(R.id.amount_text)
                assertEquals(name, 1, amount.lineCount)
                // Shrunk to fit, not cut off: the whole amount and its unit are inside the box.
                val room = amount.width - amount.totalPaddingLeft - amount.totalPaddingRight
                assertTrue("$name: amount fits", amount.paint.measureText(amount.text.toString()) <= room + 1)
                assertOnScreen(activity, activity.findViewById(R.id.next_button))
                val keypad = activity.findViewById<GridLayout>(R.id.keypad)
                (0 until keypad.childCount).forEach { assertOnScreen(activity, keypad.getChildAt(it)) }
            }
        }
    }

    private fun confirm(
        name: String,
        amount: Long,
        balance: Long,
        destination: String,
        showFrom: Boolean,
        fee: Long,
        state: String = "READY",
    ) {
        MintManager.getInstance(context).setMintInfo(LONG_NAME_MINT, "{\"name\":\"${NAMES[LONG_NAME_MINT]}\"}")
        // Animations off, so an outcome's line is drawn where it settles, not mid-fade.
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        // A mint that never answers: the quote this screen asks for is set by hand below.
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", mock<WalletRepository>())
        val intent = WithdrawConfirmActivity.intent(
            context, WithdrawConfirmActivity.args(LONG_NAME_MINT, amount, balance, showFrom), destination
        )
        ActivityScenario.launch<WithdrawConfirmActivity>(intent).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                ReflectionHelpers.setField(activity, "feeReserve", fee)
                val states = Class.forName("${WithdrawConfirmActivity::class.java.name}\$State").enumConstants
                ReflectionHelpers.callInstanceMethod<Unit>(
                    activity, "setState",
                    ReflectionHelpers.ClassParameter(states.first().javaClass, states.first { (it as Enum<*>).name == state })
                )
            }
            settle()
            scenario.onActivity { activity ->
                save(activity, name)
                val amountText = activity.findViewById<TextView>(R.id.amount_text)
                assertEquals(name, 1, amountText.lineCount)
                val room = amountText.width - amountText.totalPaddingLeft - amountText.totalPaddingRight
                assertTrue("$name: amount fits", amountText.paint.measureText(amountText.text.toString()) <= room + 1)
                assertOnScreen(activity, activity.findViewById(R.id.send_button))
                // An outcome, or a token's terms, sits over the button: never scrolled away.
                val footnote = activity.findViewById<View>(R.id.footnote)
                if (footnote.visibility == View.VISIBLE) assertOnScreen(activity, footnote)
                assertOnScreen(activity, activity.findViewById(R.id.to_row))
            }
        }
    }

    private fun worstCaseSettings() {
        AutoWithdrawSettingsManager.getInstance(context).apply {
            setGloballyEnabled(true)
            setDefaultLightningAddress("")
        }
    }

    private fun withBalances(balances: Map<String, Long>) {
        val mintManager = MintManager.getInstance(context)
        balances.keys.forEach { url -> NAMES[url]?.let { mintManager.setMintInfo(url, "{\"name\":\"$it\"}") } }
        val map = balances.map { (url, sats) -> WalletKey(MintUrl(url), CurrencyUnit.Sat) to org.cashudevkit.Amount(sats.toULong()) }.toMap()
        val wallet = mock<WalletRepository> { onBlocking { getBalances() } doReturn map }
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", wallet)
    }

    private fun press(activity: WithdrawActivity, label: String) {
        val keypad = activity.findViewById<GridLayout>(R.id.keypad)
        (0 until keypad.childCount).map { keypad.getChildAt(it) as Button }.first { it.text.toString() == label }.performClick()
    }

    private fun assertOnScreen(activity: Activity, view: View) {
        val screen = Rect()
        activity.window.decorView.getGlobalVisibleRect(screen)
        val box = Rect()
        val visible = view.getGlobalVisibleRect(box)
        val label = if (view.id != View.NO_ID) view.resources.getResourceEntryName(view.id) else (view as? TextView)?.text
        assertTrue("$label is on screen", visible && view.height > 0)
        assertTrue("$label is not clipped ($box vs ${view.width}x${view.height})", box.width() == view.width && box.height() == view.height)
    }

    private fun save(activity: Activity, name: String) = save(activity.window.decorView, name)

    private fun save(view: View, name: String) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        FileOutputStream(File(out, "$name.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Balances load off the main thread; let them land. */
    private fun settle() {
        repeat(40) {
            Thread.sleep(15)
            idle()
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    companion object {
        private const val DEMO_MINT = "https://testnut.cashu.space"
        private const val LONG_NAME_MINT = "https://ecash.northwind-industries-holdings.example.com/cooperative"
        private const val SAME_NAME_MINT = "https://testnut.cashu.exchange"
        private const val DEMO_ADDRESS = "shop@wallet.com"
        private const val LONG_ADDRESS = "bartholomew.fitzgerald@northwind-industries-holdings.example.com"
        private const val LONG_INVOICE =
            "lnbc2500u1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdq5xysxxatsyp3k7enxv4jsxqzpuaztrnwngzn3kdzw5hydlzf03qdgm2hdq27cqv3agm2awhz5se903vruatfhq77w3ls4evs3ch9zw97j25emudupq63nyw24cg27h2rspfj9srp"
        private val NAMES = mapOf(
            DEMO_MINT to "Testnut mint",
            SAME_NAME_MINT to "Testnut mint",
            LONG_NAME_MINT to "Northwind Industries Holdings Cooperative Ecash Mint",
        )
        private val WORST_MINTS = mapOf(LONG_NAME_MINT to 123_456_789L, DEMO_MINT to 1L, SAME_NAME_MINT to 4_001L)
    }
}
