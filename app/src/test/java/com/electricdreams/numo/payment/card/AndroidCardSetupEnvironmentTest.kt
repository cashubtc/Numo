package com.electricdreams.numo.payment.card

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidCardSetupEnvironmentTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val settings: StripeCardSettings
        get() = StripeCardSettings.getInstance(context)

    @After
    fun tearDown() {
        settings.clear()
    }

    @Test
    fun `the setup check sees a location Stripe refused`() = runTest {
        val environment = AndroidCardSetupEnvironment(context)
        settings.saveLocation("tml_shop", "Shop")
        assertFalse(environment.isLocationRefused())

        settings.recordLocationRefused("tml_shop")

        assertTrue(environment.isLocationRefused())
    }
}
