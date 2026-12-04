package com.electricdreams.numo.payment.card

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.nfc.NfcAdapter
import android.os.Build
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import com.electricdreams.numo.R
import com.electricdreams.numo.feature.settings.DeveloperPrefs
import com.stripe.stripeterminal.Terminal
import com.stripe.stripeterminal.TerminalApplicationDelegate
import com.stripe.stripeterminal.external.callable.Callback
import com.stripe.stripeterminal.external.callable.Cancelable
import com.stripe.stripeterminal.external.callable.ConnectionTokenCallback
import com.stripe.stripeterminal.external.callable.ConnectionTokenProvider
import com.stripe.stripeterminal.external.callable.DiscoveryListener
import com.stripe.stripeterminal.external.callable.PaymentIntentCallback
import com.stripe.stripeterminal.external.callable.ReaderCallback
import com.stripe.stripeterminal.external.callable.TapToPayReaderListener
import com.stripe.stripeterminal.external.callable.TerminalListener
import com.stripe.stripeterminal.external.models.CaptureMethod
import com.stripe.stripeterminal.external.models.ConnectionConfiguration.TapToPayConnectionConfiguration
import com.stripe.stripeterminal.external.models.ConnectionTokenException
import com.stripe.stripeterminal.external.models.DiscoveryConfiguration.TapToPayDiscoveryConfiguration
import com.stripe.stripeterminal.external.models.LocaleConfig
import com.stripe.stripeterminal.external.models.PaymentIntent
import com.stripe.stripeterminal.external.models.PaymentIntentParameters
import com.stripe.stripeterminal.external.models.PaymentIntentStatus
import com.stripe.stripeterminal.external.models.Reader
import com.stripe.stripeterminal.external.models.TapToPayUxConfiguration
import com.stripe.stripeterminal.external.models.TapUseCase
import com.stripe.stripeterminal.external.models.TerminalErrorCode
import com.stripe.stripeterminal.external.models.TerminalException
import com.stripe.stripeterminal.log.LogLevel
import com.stripe.stripeterminal.taptopay.TapToPay
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Thin wrapper around the Stripe Terminal SDK for Tap to Pay on Android.
 *
 * Numo talks to Stripe directly with the merchant's restricted key (see
 * [StripeConnectionTokenClient]); there is no Numo backend. PaymentIntents are created
 * by the SDK on the merchant's account and captured automatically.
 *
 * All SDK calls must happen on the main thread. Stripe requires Android 13+ for
 * Tap to Pay, so every entry point is guarded by [isDeviceSupported].
 */
object StripeTerminalManager {

    /**
     * Outcome of a card collection attempt that did not succeed.
     *
     * @property paymentIntent the PaymentIntent of this attempt, if one was created. Persist its
     *   ID and client secret, then pass a [CardPaymentReference] when retrying.
     * @property isUnresolved true when Stripe may have charged the card but Numo could not
     *   confirm the outcome, e.g. after a network failure. A retry checks the status first.
     */
    class CardPaymentException(
        message: String,
        val isCancellation: Boolean,
        cause: Throwable? = null,
        val paymentIntent: PaymentIntent? = null,
        val isUnresolved: Boolean = false,
        val reason: FailureReason = FailureReason.OTHER,
    ) : Exception(message, cause)

    /** Serializable reference used to retrieve an unfinished attempt after process recreation. */
    data class CardPaymentReference(
        val paymentIntentId: String?,
        val clientSecret: String,
    )

    /** Failures the merchant can fix in their setup, so a retry would fail the same way. */
    enum class FailureReason {
        /** The amount is below Stripe's minimum charge for the currency. */
        AMOUNT_TOO_SMALL,

        /** The Stripe account cannot take card payments in Numo's currency. */
        CURRENCY_NOT_SUPPORTED,

        /** The Stripe location is in a country where the account cannot take card payments. */
        LOCATION_NOT_SUPPORTED,

        SIMULATION_REQUIRES_TEST_KEY,

        OTHER,
    }

    /** Classifies a Stripe API error by its `code` and `param` fields. */
    fun failureReasonFor(code: String?, param: String?): FailureReason = when {
        code == "amount_too_small" -> FailureReason.AMOUNT_TOO_SMALL
        param == "currency" || code == "payment_method_currency_mismatch" ->
            FailureReason.CURRENCY_NOT_SUPPORTED
        code == "terminal_reader_invalid_location_for_payment" ->
            FailureReason.LOCATION_NOT_SUPPORTED
        else -> FailureReason.OTHER
    }

    /** What to do with an earlier PaymentIntent after checking its status at Stripe. */
    enum class RetryStep {
        /** The card was already charged; record the payment and charge nothing. */
        ALREADY_PAID,

        /** The earlier intent was already cancelled; discard it and start a fresh one. */
        NEW_INTENT,

        /** The earlier intent was not charged; cancel and discard it, then start a fresh one. */
        REPLACE,

        /** The charge may still be in flight or settling; refuse to charge again. */
        UNRESOLVED,
    }

    /** Outcome of checking a saved PaymentIntent at Stripe without creating a new charge. */
    sealed class PreviousPaymentOutcome {
        /** The previous attempt charged the card; record it and show the success screen. */
        data class Paid(val paymentIntent: PaymentIntent) : PreviousPaymentOutcome()

        /** The previous attempt did not charge the card and has been discarded. */
        object FailedAndDiscarded : PreviousPaymentOutcome()

        /** The previous attempt is still processing or has an uncertain status; refuse to charge again. */
        data class Processing(val paymentIntent: PaymentIntent) : PreviousPaymentOutcome()
    }

    /**
     * Maps a retrieved PaymentIntent status to the safe next step.
     *
     * A saved PaymentIntent is never reused for another charge: succeeded intents settle the sale,
     * uncharged intents are cancelled and discarded so a fresh intent can be created at the current
     * amount and currency, and processing or unknown states refuse to charge again.
     */
    fun retryStepFor(status: PaymentIntentStatus?): RetryStep = when (status) {
        PaymentIntentStatus.SUCCEEDED -> RetryStep.ALREADY_PAID
        PaymentIntentStatus.CANCELED -> RetryStep.NEW_INTENT
        PaymentIntentStatus.REQUIRES_PAYMENT_METHOD,
        PaymentIntentStatus.REQUIRES_CONFIRMATION,
        -> RetryStep.REPLACE
        PaymentIntentStatus.PROCESSING,
        PaymentIntentStatus.REQUIRES_CAPTURE,
        PaymentIntentStatus.REQUIRES_ACTION,
        PaymentIntentStatus.REQUIRES_REAUTHORIZATION,
        null,
        -> RetryStep.UNRESOLVED
    }

    internal fun isUnresolvedFailure(
        confirmationStarted: Boolean,
        retrievalPending: Boolean,
        errorCode: TerminalErrorCode? = null,
        cancellingCollectedIntent: Boolean = false,
    ): Boolean {
        if (retrievalPending || cancellingCollectedIntent) return true
        if (!confirmationStarted) return false
        return errorCode != TerminalErrorCode.DECLINED_BY_STRIPE_API &&
            errorCode != TerminalErrorCode.DECLINED_BY_READER
    }

    private const val TAG = "StripeTerminalManager"

    private val tokenClient = StripeConnectionTokenClient()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var appContext: Context? = null

    /**
     * Scope for card collection. It outlives the checkout screen so that a charge Stripe is
     * already confirming still reports back and gets recorded.
     */
    val paymentScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * True while Stripe is charging a collected card. Cancelling then would not stop the charge,
     * only Numo's view of it, so callers must let the collection finish.
     */
    @Volatile
    var isCharging = false
        private set

    /** Location the connected reader was registered to; a settings change forces a reconnect. */
    private var connectedLocationId: String? = null

    private val tokenProvider = object : ConnectionTokenProvider {
        override fun fetchConnectionToken(callback: ConnectionTokenCallback) {
            val context = appContext
            if (context == null) {
                callback.onFailure(ConnectionTokenException("Card payments are not initialised"))
                return
            }
            ioScope.launch {
                val config = StripeCardSettings.getInstance(context).loadConfig()
                if (config == null) {
                    callback.onFailure(ConnectionTokenException("Card payments are not configured"))
                    return@launch
                }
                try {
                    callback.onSuccess(tokenClient.createConnectionToken(config))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to fetch Stripe connection token", e)
                    callback.onFailure(
                        ConnectionTokenException(e.message ?: "Failed to fetch connection token", e)
                    )
                }
            }
        }
    }

    /** Stripe Tap to Pay requires Android 13 and an NFC reader. */
    fun isDeviceSupported(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            NfcAdapter.getDefaultAdapter(context) != null

    /** True inside Stripe's dedicated Tap to Pay process, where app initialisation must be skipped. */
    fun isInTapToPayProcess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && TapToPay.isInTapToPayProcess()

    /** Forwards Application.onCreate to the SDK, as Stripe requires. */
    fun onApplicationCreate(application: Application) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        try {
            TerminalApplicationDelegate.onCreate(application)
        } catch (e: Exception) {
            Log.e(TAG, "Stripe Terminal application delegate failed", e)
        }
    }

    @MainThread
    private fun ensureInitialized(context: Context): Terminal {
        appContext = context.applicationContext
        if (!Terminal.isInitialized()) {
            Terminal.init(
                context.applicationContext,
                LogLevel.WARNING,
                tokenProvider,
                object : TerminalListener {},
                null,
                LocaleConfig.CardLanguagePreferenceIfAvailable,
            )
        }
        return Terminal.getInstance()
    }

    internal fun readerDiscoveryConfig(
        context: Context,
        config: StripeCardConfig,
    ): TapToPayDiscoveryConfiguration {
        val simulated = DeveloperPrefs.isStripeReaderSimulated(context)
        if (simulated && !config.isTestMode) {
            throw CardPaymentException(
                "The simulated reader requires a Stripe test key",
                isCancellation = false,
                reason = FailureReason.SIMULATION_REQUIRES_TEST_KEY,
            )
        }
        return TapToPayDiscoveryConfiguration(isSimulated = simulated)
    }

    /** Connects the phone's Tap to Pay reader, reusing a matching reader at the same location. */
    @MainThread
    suspend fun ensureReaderConnected(context: Context, config: StripeCardConfig): Reader {
        val discoveryConfig = readerDiscoveryConfig(context, config)
        val terminal = ensureInitialized(context)
        terminal.connectedReader?.let { reader ->
            if (connectedLocationId == config.locationId &&
                reader.isSimulated == discoveryConfig.isSimulated
            ) {
                return reader
            }
            suspendCancellableCoroutine<Unit> { continuation ->
                terminal.disconnectReader(object : Callback {
                    override fun onSuccess() {
                        if (continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onFailure(e: TerminalException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                })
            }
        }
        val reader = discoverTapToPayReader(context, terminal, discoveryConfig)
        val connected = connect(terminal, reader, config.locationId)
        connectedLocationId = config.locationId
        return connected
    }

    private suspend fun discoverTapToPayReader(
        context: Context,
        terminal: Terminal,
        config: TapToPayDiscoveryConfiguration,
    ): Reader {
        // Stripe disables Tap to Pay without location access; callers request it beforehand.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw CardPaymentException("Location permission is required", isCancellation = false)
        }
        return suspendCancellableCoroutine { continuation ->
            var discovery: Cancelable? = null
            discovery = terminal.discoverReaders(
                config,
                object : DiscoveryListener {
                    override fun onUpdateDiscoveredReaders(readers: List<Reader>) {
                        val reader = readers.firstOrNull() ?: return
                        if (continuation.isActive) continuation.resume(reader)
                    }
                },
                object : Callback {
                    override fun onSuccess() = Unit

                    override fun onFailure(e: TerminalException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                },
            )
            continuation.invokeOnCancellation { discovery?.cancel(NoOpCallback) }
        }
    }

    private suspend fun connect(terminal: Terminal, reader: Reader, locationId: String): Reader =
        suspendCancellableCoroutine { continuation ->
            terminal.connectReader(
                reader,
                TapToPayConnectionConfiguration(
                    TapUseCase.Pay(locationId),
                    true,
                    object : TapToPayReaderListener {},
                ),
                object : ReaderCallback {
                    override fun onSuccess(reader: Reader) {
                        if (continuation.isActive) continuation.resume(reader)
                    }

                    override fun onFailure(e: TerminalException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                },
            )
        }

    /** How Stripe's tap screen is styled: its theme and the three colours an app may set. */
    internal data class TapScreenStyle(
        val dark: Boolean,
        val primary: Int,
        val success: Int,
        val error: Int,
    )

    /**
     * Styles Stripe's tap screen after the screen that opened it. Stripe draws that screen
     * itself and only lets an app choose its light or dark theme and three colours, so it
     * follows Numo's theme and takes Numo's foreground, success and error colours.
     */
    internal fun tapScreenStyle(context: Context): TapScreenStyle {
        val nightMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        // Colours are resolved here because Stripe's screen runs in its own process.
        return TapScreenStyle(
            dark = nightMode == Configuration.UI_MODE_NIGHT_YES,
            primary = ContextCompat.getColor(context, R.color.color_primary_green),
            success = ContextCompat.getColor(context, R.color.color_nfc_success),
            error = ContextCompat.getColor(context, R.color.color_error),
        )
    }

    private fun TapScreenStyle.toUxConfiguration(): TapToPayUxConfiguration =
        TapToPayUxConfiguration.Builder()
            .theme(if (dark) TapToPayUxConfiguration.Theme.DARK else TapToPayUxConfiguration.Theme.LIGHT)
            .colorScheme(
                TapToPayUxConfiguration.ColorScheme.Builder()
                    .primary(TapToPayUxConfiguration.Color.Value(primary))
                    .success(TapToPayUxConfiguration.Color.Value(success))
                    .error(TapToPayUxConfiguration.Color.Value(error))
                    .build()
            )
            .build()

    /**
     * Checks the outcome of a saved PaymentIntent at Stripe without starting a new charge.
     *
     * - [PreviousPaymentOutcome.Paid]: the card was charged; record the sale and show success.
     * - [PreviousPaymentOutcome.FailedAndDiscarded]: the intent did not charge the card; it has
     *   been discarded (and cancelled at Stripe when required) and [onPaymentIntentCleared] ran.
     * - [PreviousPaymentOutcome.Processing]: the charge is still processing or in an uncertain
     *   state; callers must refuse to charge again.
     *
     * @throws CardPaymentException with [CardPaymentException.isUnresolved] = true if Stripe
     *   cannot be reached or an unconfirmed intent with a collected card cannot be cancelled.
     */
    @MainThread
    suspend fun checkPreviousPayment(
        context: Context,
        config: StripeCardConfig,
        previous: CardPaymentReference,
        onPaymentIntentCleared: () -> Unit = {},
    ): PreviousPaymentOutcome {
        val terminal = ensureInitialized(context)
        return resolvePreviousPayment(
            previous = previous,
            retrieve = { secret -> retrievePaymentIntent(terminal, secret) },
            isReaderConnected = { terminal.connectedReader != null },
            connectReader = { ensureReaderConnected(context, config) },
            cancel = { intent -> cancelPaymentIntent(terminal, intent) },
            onPaymentIntentCleared = onPaymentIntentCleared,
        )
    }

    /**
     * Charges [amount] with Stripe's Tap to Pay UI and returns the succeeded PaymentIntent.
     *
     * If a persisted reference from an earlier attempt is passed as [previous], its outcome is
     * checked at Stripe first and it is never reused: a succeeded intent settles the sale, a
     * processing or unknown intent refuses to charge again, and a failed or uncharged intent is
     * cancelled and discarded before creating a brand-new PaymentIntent at [amount].
     *
     * [onPaymentIntent] must persist each new intent before collection or confirmation starts.
     * [onPaymentIntentCleared] clears the persisted intent once it is definitively discarded.
     * Collection can be cancelled by cancelling the calling coroutine until the card has been
     * read; after that [isCharging] is true and the caller must let the charge finish.
     * [onCharging] runs at that point, as Stripe's tap screen closes and the charge is confirmed.
     *
     * @throws CardPaymentException when the payment fails, is cancelled or is unresolved.
     */
    @MainThread
    suspend fun collectPayment(
        context: Context,
        amount: CardAmountResolver.CardAmount,
        description: String?,
        metadata: Map<String, String>,
        previous: CardPaymentReference? = null,
        onPaymentIntent: (PaymentIntent) -> Unit = {},
        onPaymentIntentCleared: () -> Unit = {},
        onCollectionStarting: () -> Unit = {},
        onCharging: () -> Unit = {},
    ): PaymentIntent {
        val terminal = ensureInitialized(context)
        terminal.setTapToPayUxConfiguration(tapScreenStyle(context).toUxConfiguration())
        return runCardPaymentAttempt(
            previous = previous,
            retrieve = { secret -> retrievePaymentIntent(terminal, secret) },
            isReaderConnected = { terminal.connectedReader != null },
            connectReader = null, // Caller connects the reader via ensureReaderConnected first.
            cancel = { intent -> cancelPaymentIntent(terminal, intent) },
            create = { createPaymentIntent(terminal, amount, description, metadata) },
            collect = { intent -> collectPaymentMethod(terminal, intent) },
            confirm = { intent -> confirmPaymentIntent(terminal, intent) },
            onPaymentIntent = onPaymentIntent,
            onPaymentIntentCleared = onPaymentIntentCleared,
            onCollectionStarting = onCollectionStarting,
            onCharging = onCharging,
        )
    }

    internal suspend fun resolvePreviousPayment(
        previous: CardPaymentReference,
        retrieve: suspend (String) -> PaymentIntent,
        isReaderConnected: () -> Boolean,
        connectReader: (suspend () -> Unit)?,
        cancel: suspend (PaymentIntent) -> PaymentIntent,
        onPaymentIntentCleared: () -> Unit,
    ): PreviousPaymentOutcome {
        var intent: PaymentIntent? = null
        var retrievalPending = true
        var cancellingCollectedIntent = false
        try {
            val current = retrieve(previous.clientSecret)
            retrievalPending = false
            intent = current
            val step = retryStepFor(current.status)
            Log.d(TAG, "Checked previous card payment ${current.id}: status=${current.status}, step=$step")
            return when (step) {
                RetryStep.ALREADY_PAID -> PreviousPaymentOutcome.Paid(current)
                RetryStep.UNRESOLVED -> PreviousPaymentOutcome.Processing(current)
                RetryStep.NEW_INTENT -> {
                    onPaymentIntentCleared()
                    PreviousPaymentOutcome.FailedAndDiscarded
                }
                RetryStep.REPLACE -> {
                    if (current.status == PaymentIntentStatus.REQUIRES_CONFIRMATION) {
                        // A card was already collected on this intent; require Stripe to cancel it
                        // atomically before discarding so it can never be charged later.
                        cancellingCollectedIntent = true
                        try {
                            if (!isReaderConnected() && connectReader != null) {
                                connectReader()
                            }
                            cancel(current)
                        } catch (e: CardPaymentException) {
                            throw CardPaymentException(
                                message = e.message ?: "Could not cancel unconfirmed card payment",
                                isCancellation = false,
                                cause = e,
                                paymentIntent = current,
                                isUnresolved = true,
                                reason = e.reason,
                            )
                        }
                        cancellingCollectedIntent = false
                    } else if (isReaderConnected()) {
                        // No card is attached (REQUIRES_PAYMENT_METHOD), so Stripe cannot charge
                        // this intent unless Numo collects a card on it again. Cancel best-effort
                        // when the reader is already connected to keep Stripe's dashboard tidy.
                        try {
                            cancel(current)
                        } catch (e: TerminalException) {
                            Log.w(
                                TAG,
                                "Best-effort cancel of uncharged intent ${current.id} failed: ${e.errorMessage}",
                            )
                        }
                    }
                    onPaymentIntentCleared()
                    PreviousPaymentOutcome.FailedAndDiscarded
                }
            }
        } catch (e: TerminalException) {
            throw CardPaymentException(
                message = e.errorMessage,
                isCancellation = false,
                cause = e,
                paymentIntent = e.paymentIntent ?: intent,
                isUnresolved = isUnresolvedFailure(
                    confirmationStarted = false,
                    retrievalPending = retrievalPending,
                    errorCode = e.errorCode,
                    cancellingCollectedIntent = cancellingCollectedIntent,
                ),
                reason = failureReasonFor(e.apiError?.code, e.apiError?.param),
            )
        }
    }

    internal suspend fun runCardPaymentAttempt(
        previous: CardPaymentReference?,
        retrieve: suspend (String) -> PaymentIntent,
        isReaderConnected: () -> Boolean,
        connectReader: (suspend () -> Unit)?,
        cancel: suspend (PaymentIntent) -> PaymentIntent,
        create: suspend () -> PaymentIntent,
        collect: suspend (PaymentIntent) -> PaymentIntent,
        confirm: suspend (PaymentIntent) -> PaymentIntent,
        onPaymentIntent: (PaymentIntent) -> Unit,
        onPaymentIntentCleared: () -> Unit,
        onCollectionStarting: () -> Unit,
        onCharging: () -> Unit,
    ): PaymentIntent {
        if (previous != null) {
            when (
                val outcome = resolvePreviousPayment(
                    previous = previous,
                    retrieve = retrieve,
                    isReaderConnected = isReaderConnected,
                    connectReader = connectReader,
                    cancel = cancel,
                    onPaymentIntentCleared = onPaymentIntentCleared,
                )
            ) {
                is PreviousPaymentOutcome.Paid -> return outcome.paymentIntent
                is PreviousPaymentOutcome.Processing -> throw unresolved(outcome.paymentIntent)
                PreviousPaymentOutcome.FailedAndDiscarded -> Unit
            }
        }

        var intent: PaymentIntent? = null
        var confirmationStarted = false
        try {
            var current = create()
            intent = current
            onPaymentIntent(current)
            onCollectionStarting()
            current = collect(current)
            intent = current

            confirmationStarted = true
            isCharging = true
            onCharging()
            val confirmed = try {
                confirm(current)
            } finally {
                isCharging = false
            }
            intent = confirmed
            if (confirmed.status != PaymentIntentStatus.SUCCEEDED) throw unresolved(confirmed)
            return confirmed
        } catch (e: TerminalException) {
            val cancelled = e.errorCode == TerminalErrorCode.CANCELED ||
                e.errorCode == TerminalErrorCode.CANCELED_BY_READER
            val unresolved = isUnresolvedFailure(
                confirmationStarted = confirmationStarted,
                retrievalPending = false,
                errorCode = e.errorCode,
            )
            val failedIntent = e.paymentIntent ?: intent
            if (!unresolved && failedIntent != null) {
                if (isReaderConnected()) {
                    try {
                        cancel(failedIntent)
                    } catch (cancelError: TerminalException) {
                        Log.w(
                            TAG,
                            "Best-effort cancel of failed intent ${failedIntent.id} failed: ${cancelError.errorMessage}",
                        )
                    }
                }
                onPaymentIntentCleared()
            }
            throw CardPaymentException(
                message = e.errorMessage,
                isCancellation = cancelled,
                cause = e,
                paymentIntent = failedIntent,
                isUnresolved = unresolved,
                reason = failureReasonFor(e.apiError?.code, e.apiError?.param),
            )
        }
    }

    private fun unresolved(intent: PaymentIntent) = CardPaymentException(
        "Card payment did not complete (status: ${intent.status})",
        isCancellation = false,
        paymentIntent = intent,
        isUnresolved = true,
    )

    private suspend fun createPaymentIntent(
        terminal: Terminal,
        amount: CardAmountResolver.CardAmount,
        description: String?,
        metadata: Map<String, String>,
    ): PaymentIntent = suspendCancellableCoroutine { continuation ->
        val params = PaymentIntentParameters.Builder()
            .setAmount(amount.minorUnits)
            .setCurrency(amount.currency)
            .setCaptureMethod(CaptureMethod.Automatic)
            .setMetadata(metadata)
            .apply { description?.let { setDescription(it) } }
            .build()
        terminal.createPaymentIntent(params, continuation.asPaymentIntentCallback())
    }

    /** Fetches the current state of a persisted attempt from Stripe. */
    private suspend fun retrievePaymentIntent(
        terminal: Terminal,
        clientSecret: String,
    ): PaymentIntent = suspendCancellableCoroutine { continuation ->
        terminal.retrievePaymentIntent(clientSecret, continuation.asPaymentIntentCallback())
    }

    /** Cancels an uncharged PaymentIntent so it can never be charged later. */
    private suspend fun cancelPaymentIntent(
        terminal: Terminal,
        intent: PaymentIntent,
    ): PaymentIntent = suspendCancellableCoroutine { continuation ->
        terminal.cancelPaymentIntent(intent, continuation.asPaymentIntentCallback())
    }

    /** Shows Stripe's tap screen and reads a card. Cancelling the coroutine cancels it. */
    private suspend fun collectPaymentMethod(
        terminal: Terminal,
        intent: PaymentIntent,
    ): PaymentIntent = suspendCancellableCoroutine { continuation ->
        val cancelable = terminal.collectPaymentMethod(intent, continuation.asPaymentIntentCallback())
        continuation.invokeOnCancellation {
            if (!cancelable.isCompleted) cancelable.cancel(NoOpCallback)
        }
    }

    /** Charges the collected card. This is never cancelled: the charge may already be under way. */
    private suspend fun confirmPaymentIntent(
        terminal: Terminal,
        intent: PaymentIntent,
    ): PaymentIntent = suspendCancellableCoroutine { continuation ->
        terminal.confirmPaymentIntent(intent, continuation.asPaymentIntentCallback())
    }

    private fun kotlinx.coroutines.CancellableContinuation<PaymentIntent>.asPaymentIntentCallback() =
        object : PaymentIntentCallback {
            override fun onSuccess(paymentIntent: PaymentIntent) {
                if (isActive) resume(paymentIntent)
            }

            override fun onFailure(e: TerminalException) {
                if (isActive) resumeWithException(e)
            }
        }

    /**
     * Drops the reader connection and cached credentials, e.g. after the merchant changes
     * their key or location. Safe to call when the SDK was never initialised.
     */
    @MainThread
    fun reset() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!Terminal.isInitialized()) return
        val terminal = Terminal.getInstance()
        disconnect(terminal)
        try {
            terminal.clearCachedCredentials()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear Stripe credentials", e)
        }
    }

    private fun disconnect(terminal: Terminal) {
        connectedLocationId = null
        if (terminal.connectedReader == null) return
        terminal.disconnectReader(object : Callback {
            override fun onSuccess() = Unit

            override fun onFailure(e: TerminalException) {
                Log.w(TAG, "Failed to disconnect Tap to Pay reader: ${e.errorMessage}")
            }
        })
    }

    private object NoOpCallback : Callback {
        override fun onSuccess() = Unit

        override fun onFailure(e: TerminalException) {
            Log.w(TAG, "Stripe cancellation failed: ${e.errorMessage}")
        }
    }
}
