package com.electricdreams.numo.feature.items

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.R
import com.electricdreams.numo.core.model.Item
import com.electricdreams.numo.core.model.PriceType
import com.electricdreams.numo.core.util.BasketManager
import com.electricdreams.numo.core.util.CurrencyManager
import com.electricdreams.numo.core.util.ItemManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ItemPriceDisplayTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var originalLocale: Locale

    @Before
    fun setUp() {
        originalLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
        BitcoinPriceWorker.isTesting = true

        context.getSharedPreferences("MintPreferences", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("CurrencyPreferences", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("ItemManagerPrefs", Context.MODE_PRIVATE)
            .edit().clear().commit()

        ReflectionHelpers.setStaticField(MintManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(CurrencyManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(ItemManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(BitcoinPriceWorker::class.java, "instance", null)
        BasketManager.getInstance().clearBasket()
    }

    @After
    fun tearDown() {
        BasketManager.getInstance().clearBasket()
        BitcoinPriceWorker.isTesting = false
        Locale.setDefault(originalLocale)
    }

    @Test
    fun `checkout item list shows sats prices in sats when GBP is selected`() {
        CurrencyManager.getInstance(context).setPreferredCurrency(CurrencyManager.CURRENCY_GBP)
        val itemManager = ItemManager.getInstance(context)
        itemManager.addItem(
            Item(
                id = "pint",
                name = "Pint",
                priceType = PriceType.SATS,
                priceSats = 2L,
            )
        )
        itemManager.addItem(
            Item(
                id = "coffee",
                name = "Coffee",
                priceType = PriceType.FIAT,
                price = 2.0,
            )
        )

        ActivityScenario.launch(ItemSelectionActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val recyclerView = activity.findViewById<RecyclerView>(R.id.items_recycler_view)
                layoutRecyclerView(recyclerView)

                val pintPrice = itemPriceTextAt(recyclerView, 0)
                val coffeePrice = itemPriceTextAt(recyclerView, 1)

                assertEquals("2 sat", pintPrice)
                assertEquals("£2.00", coffeePrice)
            }
        }
    }

    @Test
    fun `catalog item list shows sats prices in sats when GBP is selected`() {
        CurrencyManager.getInstance(context).setPreferredCurrency(CurrencyManager.CURRENCY_GBP)
        val itemManager = ItemManager.getInstance(context)
        itemManager.addItem(
            Item(
                id = "pint",
                name = "Pint",
                priceType = PriceType.SATS,
                priceSats = 2L,
            )
        )
        itemManager.addItem(
            Item(
                id = "coffee",
                name = "Coffee",
                priceType = PriceType.FIAT,
                price = 2.0,
            )
        )

        ActivityScenario.launch(ItemListActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val recyclerView = activity.findViewById<RecyclerView>(R.id.items_recycler_view)
                layoutRecyclerView(recyclerView)

                val pintPrice = itemPriceTextAt(recyclerView, 0)
                val coffeePrice = itemPriceTextAt(recyclerView, 1)

                assertEquals("2 sat", pintPrice)
                assertEquals("£2.00", coffeePrice)
            }
        }
    }

    @Test
    fun `checkout item list formats items in custom ecash unit when custom unit is active`() {
        MintManager.getInstance(context).setPreferredUnit("usd")
        val itemManager = ItemManager.getInstance(context)
        itemManager.addItem(
            Item(
                id = "pint",
                name = "Pint",
                priceType = PriceType.SATS,
                priceSats = 2L,
            )
        )

        ActivityScenario.launch(ItemSelectionActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val recyclerView = activity.findViewById<RecyclerView>(R.id.items_recycler_view)
                layoutRecyclerView(recyclerView)

                val pintPrice = itemPriceTextAt(recyclerView, 0)

                assertEquals("$2.00", pintPrice)
            }
        }
    }

    private fun itemPriceTextAt(recyclerView: RecyclerView, position: Int): String {
        val holder = requireNotNull(recyclerView.findViewHolderForAdapterPosition(position)) {
            "Expected ViewHolder at position $position"
        }
        return holder.itemView.findViewById<TextView>(R.id.item_price).text.toString()
    }

    private fun layoutRecyclerView(recyclerView: RecyclerView) {
        recyclerView.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        recyclerView.layout(0, 0, 1080, 1920)
    }
}
