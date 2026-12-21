package com.electricdreams.numo.ndef

import android.app.Application
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Tests for NUT-18 PaymentRequestPayload over NDEF tap-to-pay and backwards compatibility
 * with legacy naked Cashu tokens across parsing, APDU chunking, and HCE dispatch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class NdefPaymentRequestPayloadTest {

    private val tokenPayloadJson =
        """{"id":"a1b2c3d4","token":"cashuBo2FtcWh0dHBzOi8vbWludC50ZXN0YXVjc2F0YXSBomFpSAIlRqsKLe6fYXCBpGFhCGFzeEIwMjQwYzE4NmYzZTE5ZjZmOGNkMDBkYjgxYzUyNjZkNWM3NGRkY2E0OGZmODQ4ZWZkMGUzZTEyNWIyODQ2ZjMwZDlhY1gwoz3U3ibqlQBgrlxFvcQI1yqvUbqfTM3u5KBA3wZ8qHx5mkBv7IjCoyi3WykOJ_e2YnNpoWFrWCCTDIitnchTHBR4YtTvnAmBIA_x9RDAqeHAJNtyWh1Wxg"}"""

    private val shortPayloadJson =
        """{"id":"b7a90176","mint":"https://mint.example.com","unit":"sat","proofs":[{"amount":10,"id":"009a1f293253e41e","secret":"sec1","C":"02abcd"}]}"""

    private val largePayloadJson: String = buildString {
        append("""{"id":"b7a90176","memo":"Order #1042","mint":"https://mint.example.com","unit":"sat","proofs":[""")
        for (i in 0 until 6) {
            if (i > 0) append(',')
            append("""{"amount":100,"id":"009a1f293253e41e","secret":"secret_value_padding_$i","C":"02${"ab".repeat(32)}"}""")
        }
        append("]}")
    }

    // === NdefMessageParser tests ===========================================

    @Test
    fun `parser decodes PaymentRequestPayload JSON from short Text record`() {
        val received = AtomicReference<String?>()
        val parser = NdefMessageParser(callbackCapturing(received))

        val ndefFile = NdefMessageBuilder.createNdefMessage(shortPayloadJson)
        parser.processReceivedNdefMessage(ndefFile, true)

        assertEquals(shortPayloadJson, received.get())
    }

    @Test
    fun `parser decodes large PaymentRequestPayload JSON from normal Text record`() {
        assertTrue("Test payload must exceed short-record 255-byte threshold", largePayloadJson.length > 255)
        val received = AtomicReference<String?>()
        val parser = NdefMessageParser(callbackCapturing(received))

        val ndefFile = NdefMessageBuilder.createNdefMessage(largePayloadJson)
        // Verify normal record header (SR=0 -> 0xC1)
        assertEquals(0xC1.toByte(), ndefFile[2])

        parser.processReceivedNdefMessage(ndefFile, true)

        assertEquals(largePayloadJson, received.get())
    }

    @Test
    fun `parser decodes PaymentRequestPayload JSON from application-json MIME record`() {
        val received = AtomicReference<String?>()
        val parser = NdefMessageParser(callbackCapturing(received))

        val ndefFile = buildMimeNdefFile("application/json", largePayloadJson.toByteArray(StandardCharsets.UTF_8))
        parser.processReceivedNdefMessage(ndefFile, true)

        assertEquals(largePayloadJson, received.get())
    }

    @Test
    fun `parser decodes application-json MIME record with charset parameter`() {
        val received = AtomicReference<String?>()
        val parser = NdefMessageParser(callbackCapturing(received))

        val ndefFile = buildMimeNdefFile(
            "application/json; charset=utf-8",
            shortPayloadJson.toByteArray(StandardCharsets.UTF_8),
        )
        parser.processReceivedNdefMessage(ndefFile, true)

        assertEquals(shortPayloadJson, received.get())
    }

    @Test
    fun `parser handles NDEF record with ID length flag set`() {
        val received = AtomicReference<String?>()
        val parser = NdefMessageParser(callbackCapturing(received))

        val ndefFile = buildMimeNdefFile(
            mimeType = "application/json",
            payload = shortPayloadJson.toByteArray(StandardCharsets.UTF_8),
            recordId = "pr-1".toByteArray(StandardCharsets.US_ASCII),
        )
        parser.processReceivedNdefMessage(ndefFile, true)

        assertEquals(shortPayloadJson, received.get())
    }

    @Test
    fun `parser retains retrocompatibility for legacy Text and URI naked token records`() {
        val textReceived = AtomicReference<String?>()
        val textParser = NdefMessageParser(callbackCapturing(textReceived))
        val legacyToken = "cashuBo2F0gaJhaUg0"
        textParser.processReceivedNdefMessage(NdefMessageBuilder.createNdefMessage(legacyToken), true)
        assertEquals(legacyToken, textReceived.get())

        val uriReceived = AtomicReference<String?>()
        val uriParser = NdefMessageParser(callbackCapturing(uriReceived))
        val uriFile = buildUriNdefFile(0x04, "cashu.me/#token=$legacyToken")
        uriParser.processReceivedNdefMessage(uriFile, true)
        assertEquals("https://cashu.me/#token=$legacyToken", uriReceived.get())
    }

    @Test
    fun `parser ignores unsupported MIME types without invoking callback`() {
        val received = AtomicReference<String?>()
        val parser = NdefMessageParser(callbackCapturing(received))

        val ndefFile = buildMimeNdefFile("text/xml", "<xml/>".toByteArray(StandardCharsets.UTF_8))
        parser.processReceivedNdefMessage(ndefFile, true)

        assertNull(received.get())
    }

    // === NdefUpdateBinaryHandler chunking tests ============================

    @Test
    fun `chunked Pattern A write delivers complete large PaymentRequestPayload`() {
        val ndefFile = buildMimeNdefFile("application/json", largePayloadJson.toByteArray(StandardCharsets.UTF_8))
        val received = runProcessorWrite(ndefFile, WritePattern.PATTERN_A_NLEN_FIRST, chunkSize = 52)
        assertEquals(largePayloadJson, received)
    }

    @Test
    fun `chunked Pattern B write delivers complete large PaymentRequestPayload`() {
        val ndefFile = buildMimeNdefFile("application/json", largePayloadJson.toByteArray(StandardCharsets.UTF_8))
        val received = runProcessorWrite(ndefFile, WritePattern.PATTERN_B_ZERO_BODY_NLEN, chunkSize = 52)
        assertEquals(largePayloadJson, received)
    }

    @Test
    fun `chunked Pattern C write starting at offset 0 delivers complete large PaymentRequestPayload`() {
        val ndefFile = buildMimeNdefFile("application/json", largePayloadJson.toByteArray(StandardCharsets.UTF_8))
        val received = runProcessorWrite(ndefFile, WritePattern.PATTERN_C_COMBINED_CHUNKS, chunkSize = 52)
        assertEquals(largePayloadJson, received)
    }

    @Test
    fun `single-shot UPDATE BINARY delivers complete short PaymentRequestPayload`() {
        val ndefFile = buildMimeNdefFile("application/json", shortPayloadJson.toByteArray(StandardCharsets.UTF_8))
        val received = runProcessorWrite(ndefFile, WritePattern.PATTERN_C_COMBINED_CHUNKS, chunkSize = 250)
        assertEquals(shortPayloadJson, received)
    }

    @Test
    fun `oversized NLEN header does not throw out of bounds`() {
        val processor = NdefProcessor(object : NdefProcessor.NdefMessageCallback {
            override fun onNdefMessageReceived(message: String) {}
            override fun onMessageSent() {}
        })
        processor.setMessageToSend("creqAtest")
        processor.setWriteMode(true)
        assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, processor.processCommandApdu(selectNdefFileApdu()))

        val hugeNlen = updateBinaryApdu(0, byteArrayOf(0xFF.toByte(), 0xFF.toByte()))
        assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, processor.processCommandApdu(hugeNlen))
    }

    // === NdefHostCardEmulationService routing & E2E APDU tests =============

    @Test
    fun `HCE service routes PR 506 token PaymentRequestPayload to onPaymentRequestPayloadReceived`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val callback = mock<NdefHostCardEmulationService.CashuPaymentCallback>()
            service.paymentCallback = callback

            service.handleReceivedNdefMessage(tokenPayloadJson)

            verify(callback).onPaymentRequestPayloadReceived(tokenPayloadJson)
            verify(callback, never()).onCashuTokenReceived(org.mockito.kotlin.any())
            verify(callback, never()).onCashuPaymentError(org.mockito.kotlin.any())
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `HCE service rejects mixed token and legacy payload without falling back to naked token`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val callback = mock<NdefHostCardEmulationService.CashuPaymentCallback>()
            service.paymentCallback = callback

            val mixedPayload = """{"id":"a1","token":"cashuBo2F0gaJhaUg0","mint":"https://mint.example.com"}"""
            service.handleReceivedNdefMessage(mixedPayload)

            verify(callback).onCashuPaymentError(org.mockito.kotlin.any())
            verify(callback, never()).onPaymentRequestPayloadReceived(org.mockito.kotlin.any())
            verify(callback, never()).onCashuTokenReceived(org.mockito.kotlin.any())
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `HCE service rejects cashu URI prefix and V3 token inside PaymentRequestPayload without fallback`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val callback = mock<NdefHostCardEmulationService.CashuPaymentCallback>()
            service.paymentCallback = callback

            service.handleReceivedNdefMessage("""{"token":"cashu:cashuBo2F0gaJhaUg0"}""")
            service.handleReceivedNdefMessage("""{"token":"cashuAeyJ0b2tlbiI6W119"}""")

            verify(callback, org.mockito.kotlin.times(2)).onCashuPaymentError(org.mockito.kotlin.any())
            verify(callback, never()).onPaymentRequestPayloadReceived(org.mockito.kotlin.any())
            verify(callback, never()).onCashuTokenReceived(org.mockito.kotlin.any())
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `HCE service rejects malformed or incomplete JSON objects without falling back to raw token search`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val callback = mock<NdefHostCardEmulationService.CashuPaymentCallback>()
            service.paymentCallback = callback

            val malformedAndIncompleteJsonObjects = listOf(
                """{"id":"a1","token":"cashuBo2F0gaJhaUg0"""",
                """{"token":"cashuBo2F0gaJhaUg0",}""",
                """{"foo":"cashuBo2F0gaJhaUg0"}""",
                """{"id":"a1","memo":"cashuBo2F0gaJhaUg0","mint":"https://mint.example.com"}""",
                """{"a":1}{"token":"cashuBo2F0gaJhaUg0"}""",
            )

            malformedAndIncompleteJsonObjects.forEach { message ->
                service.handleReceivedNdefMessage(message)
            }

            verify(callback, org.mockito.kotlin.times(malformedAndIncompleteJsonObjects.size))
                .onCashuPaymentError(org.mockito.kotlin.any())
            verify(callback, never()).onPaymentRequestPayloadReceived(org.mockito.kotlin.any())
            verify(callback, never()).onCashuTokenReceived(org.mockito.kotlin.any())
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `HCE service routes PaymentRequestPayload to onPaymentRequestPayloadReceived`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val callback = mock<NdefHostCardEmulationService.CashuPaymentCallback>()
            service.paymentCallback = callback

            service.handleReceivedNdefMessage(shortPayloadJson)

            verify(callback).onPaymentRequestPayloadReceived(shortPayloadJson)
            verify(callback, never()).onCashuTokenReceived(org.mockito.kotlin.any())
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `HCE service prioritizes PaymentRequestPayload even when memo contains cashu token prefix`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val callback = mock<NdefHostCardEmulationService.CashuPaymentCallback>()
            service.paymentCallback = callback

            val payloadWithTokenLikeMemo =
                """{"id":"p1","memo":"ref cashuB123456","mint":"https://mint.example.com","unit":"sat","proofs":[]}"""
            service.handleReceivedNdefMessage(payloadWithTokenLikeMemo)

            verify(callback).onPaymentRequestPayloadReceived(payloadWithTokenLikeMemo)
            verify(callback, never()).onCashuTokenReceived(org.mockito.kotlin.any())
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `HCE service retains retrocompatibility for legacy naked tokens and token URLs`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val callback = mock<NdefHostCardEmulationService.CashuPaymentCallback>()
            service.paymentCallback = callback

            service.handleReceivedNdefMessage("cashuBlegacytoken123")
            service.handleReceivedNdefMessage("https://cashu.me/#token=cashuAurltoken456")

            verify(callback).onCashuTokenReceived("cashuBlegacytoken123")
            verify(callback).onCashuTokenReceived("cashuAurltoken456")
            verify(callback, never()).onPaymentRequestPayloadReceived(org.mockito.kotlin.any())
        } finally {
            service.onDestroy()
        }
    }

    @Test
    fun `end-to-end HCE APDU session accepts PR 506 token PaymentRequestPayload over Text and MIME`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val latch = CountDownLatch(1)
            val receivedPayload = AtomicReference<String?>()
            val receivedLegacyToken = AtomicReference<String?>()

            service.setPaymentRequest("creqAtestrequest", 8L)
            service.paymentCallback = object : NdefHostCardEmulationService.CashuPaymentCallback {
                override fun onPaymentRequestPayloadReceived(payloadJson: String) {
                    receivedPayload.set(payloadJson)
                    latch.countDown()
                }

                override fun onCashuTokenReceived(token: String) {
                    receivedLegacyToken.set(token)
                    latch.countDown()
                }

                override fun onCashuPaymentError(errorMessage: String) {}
                override fun onNfcReadingStarted() {}
                override fun onNfcReadingStopped(failedInMiddleOfTransaction: Boolean) {}
            }

            assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(NdefConstants.NDEF_SELECT_AID, null))
            assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(selectNdefFileApdu(), null))

            val ndefFile = NdefMessageBuilder.createNdefMessage(tokenPayloadJson)
            var pos = 0
            while (pos < ndefFile.size) {
                val end = minOf(pos + 52, ndefFile.size)
                val chunk = ndefFile.copyOfRange(pos, end)
                assertArrayEquals(
                    NdefConstants.NDEF_RESPONSE_OK,
                    service.processCommandApdu(updateBinaryApdu(pos, chunk), null),
                )
                pos = end
            }

            assertTrue("Timed out waiting for async PR 506 NDEF processing", latch.await(5, TimeUnit.SECONDS))
            assertEquals(tokenPayloadJson, receivedPayload.get())
            assertNull(receivedLegacyToken.get())
        } finally {
            service.onDeactivated(0)
            service.onDestroy()
        }
    }

    @Test
    fun `end-to-end HCE APDU session accepts PaymentRequestPayload over application-json MIME`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val latch = CountDownLatch(1)
            val receivedPayload = AtomicReference<String?>()
            val receivedLegacyToken = AtomicReference<String?>()

            service.setPaymentRequest("creqAtestrequest", 600L)
            service.paymentCallback = object : NdefHostCardEmulationService.CashuPaymentCallback {
                override fun onPaymentRequestPayloadReceived(payloadJson: String) {
                    receivedPayload.set(payloadJson)
                    latch.countDown()
                }

                override fun onCashuTokenReceived(token: String) {
                    receivedLegacyToken.set(token)
                    latch.countDown()
                }

                override fun onCashuPaymentError(errorMessage: String) {}
                override fun onNfcReadingStarted() {}
                override fun onNfcReadingStopped(failedInMiddleOfTransaction: Boolean) {}
            }

            // 1. Select AID & NDEF file
            assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(NdefConstants.NDEF_SELECT_AID, null))
            assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(selectNdefFileApdu(), null))

            // 2. Write PaymentRequestPayload using Pattern B (NLEN=0, chunks, final NLEN)
            val ndefFile = buildMimeNdefFile("application/json", largePayloadJson.toByteArray(StandardCharsets.UTF_8))
            val nlenHeader = ndefFile.copyOfRange(0, 2)
            val body = ndefFile.copyOfRange(2, ndefFile.size)

            assertArrayEquals(
                NdefConstants.NDEF_RESPONSE_OK,
                service.processCommandApdu(updateBinaryApdu(0, byteArrayOf(0x00, 0x00)), null),
            )
            var pos = 0
            while (pos < body.size) {
                val end = minOf(pos + 52, body.size)
                val chunk = body.copyOfRange(pos, end)
                assertArrayEquals(
                    NdefConstants.NDEF_RESPONSE_OK,
                    service.processCommandApdu(updateBinaryApdu(2 + pos, chunk), null),
                )
                pos = end
            }
            assertArrayEquals(
                NdefConstants.NDEF_RESPONSE_OK,
                service.processCommandApdu(updateBinaryApdu(0, nlenHeader), null),
            )

            assertTrue("Timed out waiting for async NDEF processing", latch.await(5, TimeUnit.SECONDS))
            assertEquals(largePayloadJson, receivedPayload.get())
            assertNull(receivedLegacyToken.get())
        } finally {
            service.onDeactivated(0)
            service.onDestroy()
        }
    }

    @Test
    fun `end-to-end HCE APDU session remains retrocompatible with legacy naked token`() {
        val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
        try {
            val latch = CountDownLatch(1)
            val receivedPayload = AtomicReference<String?>()
            val receivedLegacyToken = AtomicReference<String?>()

            service.setPaymentRequest("creqAtestrequest", 10L)
            service.paymentCallback = object : NdefHostCardEmulationService.CashuPaymentCallback {
                override fun onPaymentRequestPayloadReceived(payloadJson: String) {
                    receivedPayload.set(payloadJson)
                    latch.countDown()
                }

                override fun onCashuTokenReceived(token: String) {
                    receivedLegacyToken.set(token)
                    latch.countDown()
                }

                override fun onCashuPaymentError(errorMessage: String) {}
                override fun onNfcReadingStarted() {}
                override fun onNfcReadingStopped(failedInMiddleOfTransaction: Boolean) {}
            }

            val legacyToken = "cashuBo2F0gaJhaUg0legacytest"
            val ndefFile = NdefMessageBuilder.createNdefMessage(legacyToken)

            assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(NdefConstants.NDEF_SELECT_AID, null))
            assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(selectNdefFileApdu(), null))
            assertArrayEquals(
                NdefConstants.NDEF_RESPONSE_OK,
                service.processCommandApdu(updateBinaryApdu(0, ndefFile), null),
            )

            assertTrue("Timed out waiting for async legacy token processing", latch.await(5, TimeUnit.SECONDS))
            assertEquals(legacyToken, receivedLegacyToken.get())
            assertNull(receivedPayload.get())
        } finally {
            service.onDeactivated(0)
            service.onDestroy()
        }
    }

    @Test
    fun `end-to-end HCE APDU session keeps PaymentRequestPayload contents out of NFC logs`() {
        val sensitiveSecret = "sensitive_proof_secret_987654321"
        val sensitiveProofC = "02deadbeefcafebabe0123456789abcdef"
        val sensitiveMemo = "Private Table 7"
        val payloadJson =
            """{"id":"b7a90176","memo":"$sensitiveMemo","mint":"https://mint.example.com","unit":"sat","proofs":[{"amount":10,"id":"009a1f293253e41e","secret":"$sensitiveSecret","C":"$sensitiveProofC"}]}"""
        val secretHex = NdefUtils.bytesToHex(sensitiveSecret.toByteArray(StandardCharsets.UTF_8))

        val records = listOf(
            buildMimeNdefFile("application/json", payloadJson.toByteArray(StandardCharsets.UTF_8)),
            NdefMessageBuilder.createNdefMessage(payloadJson),
        )

        for (ndefFile in records) {
            ShadowLog.clear()
            val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
            try {
                val latch = CountDownLatch(1)
                val receivedPayload = AtomicReference<String?>()

                service.setPaymentRequest("creqAtestrequest", 10L)
                service.paymentCallback = object : NdefHostCardEmulationService.CashuPaymentCallback {
                    override fun onPaymentRequestPayloadReceived(payload: String) {
                        receivedPayload.set(payload)
                        latch.countDown()
                    }

                    override fun onCashuTokenReceived(token: String) {}
                    override fun onCashuPaymentError(errorMessage: String) {}
                    override fun onNfcReadingStarted() {}
                    override fun onNfcReadingStopped(failedInMiddleOfTransaction: Boolean) {}
                }

                assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(NdefConstants.NDEF_SELECT_AID, null))
                assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(selectNdefFileApdu(), null))
                assertArrayEquals(
                    NdefConstants.NDEF_RESPONSE_OK,
                    service.processCommandApdu(updateBinaryApdu(0, ndefFile), null),
                )

                assertTrue("Timed out waiting for async NDEF processing", latch.await(5, TimeUnit.SECONDS))
                assertEquals(payloadJson, receivedPayload.get())

                val allLogs = ShadowLog.getLogs().joinToString("\n") { "${it.tag}: ${it.msg}" }
                assertFalse("NFC logs must not contain full payload JSON", allLogs.contains(payloadJson))
                assertFalse("NFC logs must not contain proof secret", allLogs.contains(sensitiveSecret))
                assertFalse("NFC logs must not contain hex-encoded proof secret", allLogs.contains(secretHex, ignoreCase = true))
                assertFalse("NFC logs must not contain proof C value", allLogs.contains(sensitiveProofC))
                assertFalse("NFC logs must not contain payment memo", allLogs.contains(sensitiveMemo))
                assertTrue("NFC logs should retain record type diagnostics", allLogs.contains("Record type:"))
            } finally {
                service.onDeactivated(0)
                service.onDestroy()
            }
        }
    }

    @Test
    fun `end-to-end HCE APDU session keeps legacy Cashu token contents out of NFC logs`() {
        val legacyToken = "cashuBo2F0gaJhaUg0sensitiveLegacyTokenXYZ"
        val legacyTokenHex = NdefUtils.bytesToHex(legacyToken.toByteArray(StandardCharsets.UTF_8))

        val records = listOf(
            NdefMessageBuilder.createNdefMessage(legacyToken),
            buildUriNdefFile(0x04, "cashu.me/#token=$legacyToken"),
        )

        for (ndefFile in records) {
            ShadowLog.clear()
            val service = Robolectric.setupService(NdefHostCardEmulationService::class.java)
            try {
                val latch = CountDownLatch(1)
                val receivedLegacyToken = AtomicReference<String?>()

                service.setPaymentRequest("creqAtestrequest", 10L)
                service.paymentCallback = object : NdefHostCardEmulationService.CashuPaymentCallback {
                    override fun onPaymentRequestPayloadReceived(payloadJson: String) {}
                    override fun onCashuTokenReceived(token: String) {
                        receivedLegacyToken.set(token)
                        latch.countDown()
                    }

                    override fun onCashuPaymentError(errorMessage: String) {}
                    override fun onNfcReadingStarted() {}
                    override fun onNfcReadingStopped(failedInMiddleOfTransaction: Boolean) {}
                }

                assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(NdefConstants.NDEF_SELECT_AID, null))
                assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, service.processCommandApdu(selectNdefFileApdu(), null))
                assertArrayEquals(
                    NdefConstants.NDEF_RESPONSE_OK,
                    service.processCommandApdu(updateBinaryApdu(0, ndefFile), null),
                )

                assertTrue("Timed out waiting for async legacy token processing", latch.await(5, TimeUnit.SECONDS))
                assertEquals(legacyToken, receivedLegacyToken.get())

                val allLogs = ShadowLog.getLogs().joinToString("\n") { "${it.tag}: ${it.msg}" }
                assertFalse("NFC logs must not contain Cashu token", allLogs.contains(legacyToken))
                assertFalse("NFC logs must not contain hex-encoded Cashu token", allLogs.contains(legacyTokenHex, ignoreCase = true))
                assertTrue("NFC logs should retain record type diagnostics", allLogs.contains("Record type:"))
            } finally {
                service.onDeactivated(0)
                service.onDestroy()
            }
        }
    }

    // === Helpers ===========================================================

    private enum class WritePattern {
        PATTERN_A_NLEN_FIRST,
        PATTERN_B_ZERO_BODY_NLEN,
        PATTERN_C_COMBINED_CHUNKS,
    }

    private fun runProcessorWrite(ndefFile: ByteArray, pattern: WritePattern, chunkSize: Int): String {
        val latch = CountDownLatch(1)
        val received = AtomicReference<String?>()
        val processor = NdefProcessor(object : NdefProcessor.NdefMessageCallback {
            override fun onNdefMessageReceived(message: String) {
                received.set(message)
                latch.countDown()
            }

            override fun onMessageSent() {}
        })
        processor.setMessageToSend("creqAtest")
        processor.setWriteMode(true)
        assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, processor.processCommandApdu(selectNdefFileApdu()))

        val nlenHeader = ndefFile.copyOfRange(0, 2)
        val body = ndefFile.copyOfRange(2, ndefFile.size)

        when (pattern) {
            WritePattern.PATTERN_A_NLEN_FIRST -> {
                assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, processor.processCommandApdu(updateBinaryApdu(0, nlenHeader)))
                writeChunks(processor, startOffset = 2, data = body, chunkSize = chunkSize)
            }
            WritePattern.PATTERN_B_ZERO_BODY_NLEN -> {
                assertArrayEquals(
                    NdefConstants.NDEF_RESPONSE_OK,
                    processor.processCommandApdu(updateBinaryApdu(0, byteArrayOf(0x00, 0x00))),
                )
                writeChunks(processor, startOffset = 2, data = body, chunkSize = chunkSize)
                assertArrayEquals(NdefConstants.NDEF_RESPONSE_OK, processor.processCommandApdu(updateBinaryApdu(0, nlenHeader)))
            }
            WritePattern.PATTERN_C_COMBINED_CHUNKS -> {
                writeChunks(processor, startOffset = 0, data = ndefFile, chunkSize = chunkSize)
            }
        }

        assertTrue("Timed out waiting for NDEF message callback", latch.await(5, TimeUnit.SECONDS))
        val value = received.get()
        assertNotNull(value)
        return value!!
    }

    private fun writeChunks(processor: NdefProcessor, startOffset: Int, data: ByteArray, chunkSize: Int) {
        var pos = 0
        while (pos < data.size) {
            val end = minOf(pos + chunkSize, data.size)
            val chunk = data.copyOfRange(pos, end)
            assertArrayEquals(
                NdefConstants.NDEF_RESPONSE_OK,
                processor.processCommandApdu(updateBinaryApdu(startOffset + pos, chunk)),
            )
            pos = end
        }
    }

    private fun callbackCapturing(target: AtomicReference<String?>) = object : NdefProcessor.NdefMessageCallback {
        override fun onNdefMessageReceived(message: String) {
            target.set(message)
        }

        override fun onMessageSent() {}
    }

    private fun selectNdefFileApdu(): ByteArray = byteArrayOf(
        0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x04,
    )

    private fun updateBinaryApdu(offset: Int, data: ByteArray): ByteArray {
        val out = ByteArray(5 + data.size)
        out[0] = 0x00
        out[1] = 0xD6.toByte()
        out[2] = ((offset shr 8) and 0xFF).toByte()
        out[3] = (offset and 0xFF).toByte()
        out[4] = (data.size and 0xFF).toByte()
        System.arraycopy(data, 0, out, 5, data.size)
        return out
    }

    private fun buildMimeNdefFile(
        mimeType: String,
        payload: ByteArray,
        recordId: ByteArray? = null,
    ): ByteArray {
        val typeBytes = mimeType.toByteArray(StandardCharsets.US_ASCII)
        val isShort = payload.size <= 255
        var header = 0xC2 // MB=1, ME=1, TNF=2 (MIME)
        if (isShort) header = header or 0x10
        if (recordId != null) header = header or 0x08

        val record = ByteArrayOutputStream()
        record.write(header)
        record.write(typeBytes.size)
        if (isShort) {
            record.write(payload.size)
        } else {
            record.write((payload.size shr 24) and 0xFF)
            record.write((payload.size shr 16) and 0xFF)
            record.write((payload.size shr 8) and 0xFF)
            record.write(payload.size and 0xFF)
        }
        if (recordId != null) {
            record.write(recordId.size)
        }
        record.write(typeBytes)
        if (recordId != null) {
            record.write(recordId)
        }
        record.write(payload)

        return wrapType4File(record.toByteArray())
    }

    private fun buildUriNdefFile(identifierCode: Byte, uriRemainder: String): ByteArray {
        val uriBytes = uriRemainder.toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArray(1 + uriBytes.size)
        payload[0] = identifierCode
        System.arraycopy(uriBytes, 0, payload, 1, uriBytes.size)

        val record = ByteArrayOutputStream()
        record.write(0xD1) // MB=1, ME=1, SR=1, TNF=1
        record.write(0x01)
        record.write(payload.size)
        record.write(0x55) // 'U'
        record.write(payload)
        return wrapType4File(record.toByteArray())
    }

    private fun wrapType4File(recordBytes: ByteArray): ByteArray {
        val full = ByteArray(2 + recordBytes.size)
        full[0] = ((recordBytes.size shr 8) and 0xFF).toByte()
        full[1] = (recordBytes.size and 0xFF).toByte()
        System.arraycopy(recordBytes, 0, full, 2, recordBytes.size)
        return full
    }
}
