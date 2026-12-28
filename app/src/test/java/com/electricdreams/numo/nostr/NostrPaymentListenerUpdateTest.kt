package com.electricdreams.numo.nostr

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.AppGlobals
import com.electricdreams.numo.core.update.UpdateOperationGate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class NostrPaymentListenerUpdateTest {
    private val secret = ByteArray(32)
    private val event = NostrEvent().apply {
        kind = 1059
        id = "payment-event"
    }

    @Test
    fun `relay processing and failure callback block installation after screen closes`() {
        var callbackCalled = false
        val listener = listener { _, _ ->
            callbackCalled = true
            assertFalse(UpdateOperationGate.shared.tryBeginInstall())
        }
        mockStatic(Nip59::class.java).use { nip59 ->
            nip59.`when`<Nip59.UnwrappedDm> {
                Nip59.unwrapGiftWrappedDm(event, secret)
            }.thenAnswer {
                assertFalse(UpdateOperationGate.shared.tryBeginInstall())
                throw IllegalArgumentException("Invalid giftwrap")
            }
            handleEvent(listener)
            assertTrue(callbackCalled)
            assertTrue(UpdateOperationGate.shared.tryBeginInstall())
            UpdateOperationGate.shared.finishInstall()
        }
    }

    @Test
    fun `event received during installation is not processed or marked as seen`() {
        val listener = listener { _, _ -> }
        mockStatic(Nip59::class.java).use { nip59 ->
            nip59.`when`<Nip59.UnwrappedDm> {
                Nip59.unwrapGiftWrappedDm(event, secret)
            }.thenThrow(IllegalArgumentException("Invalid giftwrap"))
            assertTrue(UpdateOperationGate.shared.tryBeginInstall())
            try {
                handleEvent(listener)
                nip59.verifyNoInteractions()
            } finally {
                UpdateOperationGate.shared.finishInstall()
            }
            handleEvent(listener)
            nip59.verify { Nip59.unwrapGiftWrappedDm(event, secret) }
            assertTrue(UpdateOperationGate.shared.tryBeginInstall())
            UpdateOperationGate.shared.finishInstall()
        }
    }

    @Test
    fun `nostr payment listener rejects payload whose id conflicts with active request i`() {
        AppGlobals.init(ApplicationProvider.getApplicationContext())
        val failureMessage = AtomicReference<String?>()
        val listener = NostrPaymentListener(
            secret,
            "pubkey",
            10L,
            emptyList(),
            emptyList(),
            {},
            { msg, _ -> failureMessage.set(msg) },
            "sat",
            "expected1",
            null,
            null,
        )
        val rumor = NostrEvent().apply {
            kind = 14
            content = """{"id":"wrong999","token":"cashuBo2F0gaJhaUg0"}"""
        }
        val seal = NostrEvent().apply { kind = 13 }
        val unwrapped = Nip59.UnwrappedDm(event, seal, rumor)

        mockStatic(Nip59::class.java).use { nip59 ->
            nip59.`when`<Nip59.UnwrappedDm> {
                Nip59.unwrapGiftWrappedDm(event, secret)
            }.thenReturn(unwrapped)

            handleEvent(listener)
        }

        val message = failureMessage.get()
        assertTrue("Expected failure on conflicting request id, got: $message", message?.contains("does not match active request id") == true)
    }

    private fun listener(onFailure: NostrPaymentListener.ErrorHandler) = NostrPaymentListener(
        secret, "pubkey", 10L, emptyList(), emptyList(), {}, onFailure, "sat",
    )

    private fun handleEvent(listener: NostrPaymentListener) {
        NostrPaymentListener::class.java.getDeclaredMethod(
            "handleEvent", String::class.java, NostrEvent::class.java,
        ).apply { isAccessible = true }.invoke(listener, "wss://relay.example", event)
    }
}
