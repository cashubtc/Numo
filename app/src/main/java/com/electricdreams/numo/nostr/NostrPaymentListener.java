package com.electricdreams.numo.nostr;

import android.util.Log;

import com.electricdreams.numo.AppGlobals;
import com.electricdreams.numo.core.update.UpdateOperationGate;
import com.electricdreams.numo.ndef.CashuPaymentHelper;
import com.electricdreams.numo.payment.SwapToLightningMintManager;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-level Nostr listener for a single payment.
 *
 * Responsibilities:
 *  - Use an ephemeral nostr keypair (secret key) to listen for NIP-17 DMs
 *    delivered as NIP-59 giftwraps (kind 1059) on configured relays.
 *  - For each relevant event, unwrap (NIP-59) and decrypt (NIP-44) to a
 *    kind 14 rumor and treat its content as a NUT-18 PaymentRequestPayload JSON
 *    (supporting both the serialized-token format `{"id"?, "token"}` and the
 *    legacy proofs format `{"id"?, "memo"?, "mint", "unit", "proofs"}`).
 *  - Attempt redemption via CashuPaymentHelper.redeemFromPRPayloadWithSwap.
 *  - On first successful redemption, stop listening and invoke success callback.
 */
public final class NostrPaymentListener {

    private static final String TAG = "NostrPaymentListener";

    private final byte[] secretKey32;
    private final String pubkeyHex;
    private final long expectedAmount;
    private final String paymentUnit;
    private final String expectedRequestId;
    private final String paymentId;
    private final String paymentRequest;
    private final List<String> allowedMints;
    private final List<String> relays;
    private final SuccessHandler successHandler;
    private final ErrorHandler errorHandler;

    private NostrWebSocketClient client;
    private volatile boolean stopped = false;

    // Track processed giftwrap event IDs so we don't handle the same payment
    // multiple times when it arrives from different relays.
    private final Set<String> seenEventIds = ConcurrentHashMap.newKeySet();

    public interface SuccessHandler {
        void onSuccess(String encodedToken);
    }

    public interface ErrorHandler {
        void onPaymentFailure(String message, Throwable t);
    }

    public NostrPaymentListener(byte[] secretKey32,
                                String pubkeyHex,
                                long expectedAmount,
                                List<String> allowedMints,
                                List<String> relays,
                                SuccessHandler successHandler,
                                ErrorHandler errorHandler,
                                String paymentUnit) {
        this(
                secretKey32,
                pubkeyHex,
                expectedAmount,
                allowedMints,
                relays,
                successHandler,
                errorHandler,
                paymentUnit,
                null,
                null,
                null
        );
    }

    /**
     * @param paymentId The sale this payment is for, so that the customer's ecash is recorded on
     *                  it before it is sent; null when there is none.
     * @param paymentRequest The Cashu request the customer pays, for the sale's records.
     */
    public NostrPaymentListener(byte[] secretKey32,
                                String pubkeyHex,
                                long expectedAmount,
                                List<String> allowedMints,
                                List<String> relays,
                                SuccessHandler successHandler,
                                ErrorHandler errorHandler,
                                String paymentUnit,
                                String expectedRequestId,
                                String paymentId,
                                String paymentRequest) {
        if (secretKey32 == null || secretKey32.length != 32) {
            throw new IllegalArgumentException("secretKey32 must be 32 bytes");
        }
        this.secretKey32 = secretKey32;
        this.pubkeyHex = pubkeyHex;
        this.expectedAmount = expectedAmount;
        this.paymentUnit = paymentUnit;
        this.expectedRequestId = expectedRequestId;
        this.paymentId = paymentId;
        this.paymentRequest = paymentRequest;
        this.allowedMints = allowedMints;
        this.relays = relays;
        this.successHandler = successHandler;
        this.errorHandler = errorHandler;
    }

    public synchronized void start() {
        if (client != null || stopped) return;
        Log.d(TAG, "Starting NostrPaymentListener for pubkey=" + pubkeyHex
                + " amount=" + expectedAmount + " relays=" + relays);

        client = new NostrWebSocketClient(relays, pubkeyHex, new NostrWebSocketClient.EventHandler() {
            @Override
            public void onEvent(String relayUrl, NostrEvent event) {
                handleEvent(relayUrl, event);
            }
        });
        client.start();
    }

    public synchronized void stop() {
        stopped = true;
        if (client != null) {
            Log.d(TAG, "Stopping NostrPaymentListener");
            client.stop();
            client = null;
        }
    }

    private void handleEvent(String relayUrl, NostrEvent event) {
        if (stopped) return;
        if (event == null) return;
        if (event.kind != 1059) {
            // Should already be filtered by subscription, but double-check.
            return;
        }
        if (event.id == null || event.id.isEmpty()) {
            Log.w(TAG, "Received kind 1059 event without id from " + relayUrl + "; skipping");
            return;
        }
        // A relay callback can outlive its payment screen. Hold the gate until
        // redemption and its callback finish, including on exceptional exits.
        AutoCloseable operation = UpdateOperationGate.shared.tryBeginOperation();
        if (operation == null) return;
        try (AutoCloseable ignored = operation) {
            handlePaymentEvent(relayUrl, event);
        } catch (Exception e) {
            Log.e(TAG, "Unable to finish Nostr payment operation", e);
        }
    }

    private void handlePaymentEvent(String relayUrl, NostrEvent event) {
        // Deduplicate by event ID across all relays. Synchronize so only one
        // thread at a time can perform the check-and-add.
        synchronized (seenEventIds) {
            if (!seenEventIds.add(event.id)) {
                Log.d(TAG, "Ignoring duplicate event id=" + event.id + " from " + relayUrl);
                return;
            }
        }
        try {
            Log.d(TAG, "Received kind 1059 event from " + relayUrl + " id=" + event.id);
            Nip59.UnwrappedDm dm = Nip59.unwrapGiftWrappedDm(event, secretKey32);

            String payloadJson = dm.rumor.content;
            if (payloadJson == null || payloadJson.isEmpty()) {
                Log.w(TAG, "Rumor content is empty; skipping");
                return;
            }

            Log.d(TAG, "Attempting PaymentRequestPayload redemption (with swap) from relay=" + relayUrl);

            SwapToLightningMintManager.PaymentContext paymentContext =
                    new SwapToLightningMintManager.PaymentContext(
                            paymentId, expectedAmount, paymentUnit, () -> !stopped, paymentRequest);

            // Call the high-level, swap-aware redemption helper so that
            // incoming ecash from unknown mints can be swapped to the
            // merchant's configured Lightning mint.
            String token = (String) kotlinx.coroutines.BuildersKt.runBlocking(
                    kotlin.coroutines.EmptyCoroutineContext.INSTANCE,
                    (kotlinx.coroutines.CoroutineScope scope, kotlin.coroutines.Continuation<? super String> continuation) -> {
                        try {
                            return CashuPaymentHelper.INSTANCE.redeemFromPRPayloadWithSwap(
                                    AppGlobals.INSTANCE.getAppContext(),
                                    payloadJson,
                                    expectedAmount,
                                    allowedMints,
                                    paymentContext,
                                    expectedRequestId,
                                    continuation
                            );
                        } catch (CashuPaymentHelper.RedemptionException e) {
                            // Surface as a failure inside the coroutine; it will be
                            // rethrown by runBlocking and handled by the outer catch.
                            throw new RuntimeException(e);
                        }
                    }
            );

            // For swap-to-Lightning-mint flows, a successful redemption may
            // legitimately return an empty token string (Lightning-style
            // payment, no Cashu token imported). Treat both non-empty and
            // empty strings as success and let higher layers decide how to
            // handle the result.
            if (token != null) {
                Log.i(TAG, "Redemption (with possible swap) successful via nostr DM; stopping listener. tokenLength=" + token.length());
                stop();
                if (successHandler != null) {
                    successHandler.onSuccess(token);
                }
            } else {
                Log.w(TAG, "Redemption returned null token; ignoring");
            }
        } catch (RuntimeException re) {
            Throwable cause = re.getCause();
            if (cause instanceof CashuPaymentHelper.RedemptionException) {
                CashuPaymentHelper.RedemptionException e = (CashuPaymentHelper.RedemptionException) cause;
                String detail = e.getMessage() != null ? e.getMessage() : "Unknown redemption error";
                Log.e(TAG, "Redemption error for event from " + relayUrl + ": " + detail, e);
                stop();
                if (errorHandler != null) {
                    errorHandler.onPaymentFailure(detail, e);
                }
            } else {
                String detail = re.getMessage() != null ? re.getMessage() : "Unknown error";
                Log.e(TAG, "Unexpected runtime error during Nostr redemption from " + relayUrl + ": " + detail, re);
                stop();
                if (errorHandler != null) {
                    errorHandler.onPaymentFailure(detail, re);
                }
            }
        } catch (CashuPaymentHelper.RedemptionException e) {
            String detail = e.getMessage() != null ? e.getMessage() : "Unknown redemption error";
            Log.e(TAG, "Redemption error for event from " + relayUrl + ": " + detail, e);
            stop();
            if (errorHandler != null) {
                errorHandler.onPaymentFailure(detail, e);
            }
        } catch (Exception e) {
            String detail = e.getMessage() != null ? e.getMessage() : "Unknown error";
            Log.e(TAG, "Error handling nostr event from " + relayUrl + ": " + detail, e);
            stop();
            if (errorHandler != null) {
                errorHandler.onPaymentFailure(detail, e);
            }
        }
    }
}
