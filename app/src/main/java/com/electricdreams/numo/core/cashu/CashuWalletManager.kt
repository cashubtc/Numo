package com.electricdreams.numo.core.cashu

import android.content.Context
import android.util.Log
import com.electricdreams.numo.core.util.BalanceRefreshBroadcast
import com.electricdreams.numo.core.backup.DeviceRecoveryBackup
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.prefs.PreferenceStore
import com.electricdreams.numo.core.dev.WalletLogger
import com.electricdreams.numo.core.wallet.TemporaryMintWalletFactory
import com.electricdreams.numo.core.wallet.WalletProvider
import com.electricdreams.numo.core.wallet.impl.CdkWalletProvider
import com.electricdreams.numo.ui.seed.Bip39Wordlist
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.MintUrl
import org.cashudevkit.Wallet
import org.cashudevkit.WalletConfig
import org.cashudevkit.WalletRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.cashudevkit.WalletSqliteDatabase
import org.cashudevkit.WalletStore
import org.cashudevkit.generateMnemonic

import com.electricdreams.numo.core.update.launchPaymentOperation

/**
 * Global owner of the CDK WalletRepository and its backing SQLite database.
 *
 * - Initialized from ModernPOSActivity.onCreate().
 * - Re-initialized whenever the allowed mint list changes.
 *
 * The wallet's mnemonic (seed phrase) and SQLite database are both
 * persisted so that balances survive app restarts.
 */
enum class WalletState {
    UNINITIALIZED, LOADING, READY, ERROR
}

object CashuWalletManager : MintManager.MintChangeListener {

    private const val TAG = "CashuWalletManager"
    private const val KEY_MNEMONIC = "wallet_mnemonic"
    private const val DB_FILE_NAME = "cashu_wallet.db"
    private const val KEY_DATABASE_FILE = "wallet_database_file"
    private val walletMutex = Mutex()
    internal var repositoryFactory: (String, WalletStore) -> WalletRepository = ::WalletRepository

    private fun databaseFileName(context: Context): String =
        PreferenceStore.wallet(context).getString(KEY_DATABASE_FILE) ?: DB_FILE_NAME

    fun getCurrencyUnit(unit: String): CurrencyUnit {
        return when (unit.lowercase()) {
            "sat" -> CurrencyUnit.Sat
            "msat" -> CurrencyUnit.Msat
            "usd" -> CurrencyUnit.Usd
            "eur" -> CurrencyUnit.Eur
            else -> CurrencyUnit.Custom(unit)
        }
    }

    fun CurrencyUnit.toUnitString(): String {
        return when (this) {
            is CurrencyUnit.Sat -> "sat"
            is CurrencyUnit.Msat -> "msat"
            is CurrencyUnit.Usd -> "usd"
            is CurrencyUnit.Eur -> "eur"
            is CurrencyUnit.Custom -> this.unit
            else -> "sat"
        }
    }

    lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var database: WalletStore? = null

    @Volatile
    private var wallet: WalletRepository? = null

    private val _walletState = MutableStateFlow(WalletState.UNINITIALIZED)
    val walletState: StateFlow<WalletState> = _walletState.asStateFlow()

    /** Initialize from ModernPOSActivity. Safe to call multiple times. */
    fun init(context: Context) {
        if (this::appContext.isInitialized && wallet != null) return

        appContext = context.applicationContext
        val mintManager = MintManager.getInstance(appContext)

        // Listen for changes
        mintManager.setMintChangeListener(this)

        // Build initial wallet
        val initialMints = mintManager.getAllowedMints()
        scope.launchPaymentOperation {
            rebuildWallet(initialMints, onlyIfMissing = true)
        }
    }

    /**
     * Wipes the wallet database completely.
     * Caution: This deletes all existing eCash proofs.
     */
    fun wipeDatabase(context: Context) {
        closeResources()
        val appCtx = context.applicationContext
        val deleted = appCtx.deleteDatabase(databaseFileName(appCtx))
        if (deleted) {
            Log.d(TAG, "Deleted existing wallet database via deleteDatabase")
        } else {
            val dbFile = appCtx.getDatabasePath(databaseFileName(appCtx))
            if (dbFile.exists()) {
                dbFile.delete()
                Log.d(TAG, "Deleted existing wallet database via file deletion")
            }
        }
    }

    /**
     * Get the current wallet's mnemonic (seed phrase).
     * Returns null if wallet hasn't been initialized.
     */

    fun getMnemonic(): String? {
        if (!this::appContext.isInitialized) return null
        val prefs = PreferenceStore.wallet(appContext)
        return prefs.getString(KEY_MNEMONIC, null)
    }

    /**
     * Restore wallet with a new mnemonic.
     * This will replace the current wallet with one derived from the provided seed phrase.
     * @param newMnemonic The 12-word seed phrase to restore from
     * @param context Optional context to initialize the manager if not already initialized
     * @param selectedMintUrls Mints to restore; defaults to all configured mints
     * @param preferredMintUrl Preferred Lightning mint after a successful restore
     * @param onMintProgress Callback for progress updates: (mintUrl, status, balanceBefore, balanceAfter)
     * @return Map of mint URLs to their balance changes (newBalance - oldBalance)
     */
    suspend fun restoreFromMnemonic(
        newMnemonic: String,
        context: Context? = null,
        selectedMintUrls: List<String>? = null,
        preferredMintUrl: String? = null,
        onMintProgress: suspend (mintUrl: String, status: String, balanceBefore: Long, balanceAfter: Long) -> Unit
    ): Map<String, Pair<Long, Long>> = walletMutex.withLock {
        val mnemonic = newMnemonic.trim().lowercase(Locale.ROOT)
            .split(Regex("\\s+")).joinToString(" ")
        require(Bip39Wordlist.isValidMnemonic(mnemonic)) { "Invalid recovery phrase" }
        if (!this::appContext.isInitialized) {
            appContext = context?.applicationContext
                ?: throw IllegalStateException("CashuWalletManager not initialized")
            MintManager.getInstance(appContext).setMintChangeListener(this)
        }

        val mintManager = MintManager.getInstance(appContext)
        val mints = selectedMintUrls?.distinct() ?: mintManager.getAllowedMints()
        require(mints.isNotEmpty()) { "Select at least one mint to restore" }
        val balancesBefore = mints.associateWith { getBalanceForMint(it) }
        val balanceChanges = mutableMapOf<String, Pair<Long, Long>>()
        val stagedName = "cashu_wallet_restore_${UUID.randomUUID()}.db"
        val stagedFile = appContext.getDatabasePath(stagedName)
        check(stagedFile.parentFile?.let { it.isDirectory || it.mkdirs() } == true) {
            "Could not create wallet directory"
        }
        val stagedDatabase = WalletStore.Sqlite(stagedFile.absolutePath)
        var stagedWallet: WalletRepository? = null
        var committed = false
        try {
            val replacement = repositoryFactory(mnemonic, stagedDatabase)
            stagedWallet = replacement
            val unit = getCurrencyUnit(mintManager.getPreferredUnit())
            for (mintUrl in mints) {
                val oldBalance = balancesBefore[mintUrl] ?: 0L
                try {
                    onMintProgress(mintUrl, "Connecting...", oldBalance, 0L)
                    replacement.createWallet(MintUrl(mintUrl), unit, 10u)
                    onMintProgress(mintUrl, "Restoring proofs...", oldBalance, 0L)
                    val mintWallet = replacement.getWallet(MintUrl(mintUrl), unit)
                        ?: throw IllegalStateException("Restored mint wallet is unavailable")
                    val recovered = mintWallet.restore().unspent.value.toLong()
                    balanceChanges[mintUrl] = oldBalance to recovered
                    onMintProgress(mintUrl, "Complete", oldBalance, recovered)
                } catch (exception: Exception) {
                    coroutineContext.ensureActive()
                    Log.e(TAG, "Could not complete wallet restore", exception)
                    onMintProgress(mintUrl, "Failed: ${exception.message}", oldBalance, 0L)
                    throw exception
                }
            }
            coroutineContext.ensureActive()
            val prefs = PreferenceStore.wallet(appContext)
            val oldName = databaseFileName(appContext)
            val oldMnemonic = prefs.getString(KEY_MNEMONIC)
            val values = mutableMapOf(
                KEY_MNEMONIC to mnemonic,
                KEY_DATABASE_FILE to stagedName,
            )
            // Retain the previous wallet locally for recovery after an intentional replacement.
            oldMnemonic?.let { values["wallet_archive_$oldName"] = it }
            mintManager.commitRestoredMints(mints, preferredMintUrl) {
                check(prefs.commitStrings(values)) { "Could not save restored wallet" }
            }

            val oldWallet = wallet
            val oldDatabase = database
            wallet = replacement
            database = stagedDatabase
            committed = true
            _walletState.value = WalletState.READY
            try {
                oldWallet?.close()
                oldDatabase?.destroy()
            } catch (exception: Exception) {
                Log.w(TAG, "Could not close previous wallet resources", exception)
            }
            try {
                DeviceRecoveryBackup.updateIfEnabled(appContext)
            } catch (exception: Exception) {
                Log.e(TAG, "Could not refresh recovery backup", exception)
            }
            BalanceRefreshBroadcast.send(appContext, "wallet_restored")
            balanceChanges
        } finally {
            if (!committed) {
                try {
                    stagedWallet?.close()
                    stagedDatabase.destroy()
                } catch (exception: Exception) {
                    Log.w(TAG, "Could not close staged wallet resources", exception)
                }
                appContext.deleteDatabase(stagedName)
            }
        }
    }

    /**
     * Create a temporary, single-mint wallet instance for interacting with a
     * mint that is not part of the main WalletRepository's allowed-mints set.
     *
     * This is used for swap-to-Lightning flows where we want to:
     *  - keep our main wallet and balances untouched, and
     *  - treat the unknown payer mint purely as a transient liquidity source.
     *
     * The temporary wallet:
     *  - Uses the same global mnemonic (so any resulting proofs can be
     *    understood by CDK), but
     *  - Stores its state in an in-memory SQLite database ("file::memory:")
     *    so it does not interfere with the persistent wallet database.
     */
    suspend fun getTemporaryWalletForMint(
        unknownMintUrl: String,
        paymentUnit: String? = null,
    ): Wallet {
        if (!this::appContext.isInitialized) {
            throw IllegalStateException("CashuWalletManager not initialized")
        }

        // For the temporary wallet we deliberately use a fresh random mnemonic
        // so that it is completely isolated from the main POS wallet.
        val tempMnemonic = generateMnemonic()

        // Use an in-memory SQLite database for temporary operations so it does
        // not interfere with the persistent wallet database.
        val tempDb = WalletSqliteDatabase.newInMemory()
        val tempDbStore = WalletStore.Custom(tempDb)

        val config = WalletConfig(targetProofCount = 10u)
        val unitStr = paymentUnit ?: MintManager.getInstance(appContext).getPreferredUnit()
        val unit = getCurrencyUnit(unitStr)

        return Wallet(
            unknownMintUrl,
            unit,
            tempMnemonic,
            tempDbStore,
            config
        )
    }

    override fun onMintsChanged(newMints: List<String>) {
        Log.d(TAG, "Mint list changed, rebuilding wallet with ${'$'}{newMints.size} mints")
        scope.launchPaymentOperation {
            rebuildWallet(newMints)
        }
    }

    /** Current WalletRepository instance, or null if initialization failed or not complete. */
    @JvmStatic
    fun getWallet(): WalletRepository? = wallet

    /** Current database instance, mostly for debugging or future use. */
    fun getDatabase(): WalletStore? = database

    // Lazy-initialized WalletProvider backed by this manager's wallet
    private val walletProviderInstance: CdkWalletProvider by lazy {
        CdkWalletProvider { wallet }
    }

    /**
     * Get the WalletProvider interface for wallet operations.
     * This provides a CDK-agnostic interface that can be swapped for
     * alternative implementations (e.g., BTCPayServer + btcnutserver).
     */
    @JvmStatic
    fun getWalletProvider(): WalletProvider = walletProviderInstance

    /**
     * Get the TemporaryMintWalletFactory for creating temporary wallets.
     * Used for swap-to-Lightning-mint flows with unknown mints.
     */
    @JvmStatic
    fun getTemporaryMintWalletFactory(): TemporaryMintWalletFactory = walletProviderInstance

    /**
     * Get the balance for a specific mint in satoshis.
     */
    suspend fun getBalanceForMint(mintUrl: String): Long {
        val w = wallet ?: return 0L
        val unitStr = MintManager.getInstance(appContext).getPreferredUnit()
        val unit = getCurrencyUnit(unitStr)
        return try {
            val balances = w.getBalances()
            val normalizedInput = mintUrl.removeSuffix("/")
            for (entry in balances) {
                val cdkUrl = entry.key.mintUrl.url.removeSuffix("/")
                if (cdkUrl == normalizedInput && entry.key.unit == unit) {
                    return entry.value.value.toLong()
                }
            }
            0L
        } catch (e: Exception) {
            Log.e(TAG, "Error getting balance for mint $mintUrl: ${e.message}", e)
            0L
        }
    }

    /**
     * Get balances for all configured mints.
     * Returns a map of mint URL string to balance in satoshis.
     */
    suspend fun getAllMintBalances(): Map<String, Long> {
        val w = wallet ?: return emptyMap()
        val unitStr = MintManager.getInstance(appContext).getPreferredUnit()
        val unit = getCurrencyUnit(unitStr)
        return try {
            val balanceMap = w.getBalances()
            balanceMap
                .filter { it.key.unit == unit }
                .mapKeys { it.key.mintUrl.url.removeSuffix("/") }
                .mapValues { it.value.value.toLong() }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting mint balances: ${e.message}", e)
            emptyMap()
        }
    }

    /**
     * Fetch mint info from a mint URL using CDK.
     * Returns the MintInfo object, or null if it cannot be fetched.
     */
    suspend fun fetchMintInfo(mintUrl: String): org.cashudevkit.MintInfo? {
        val w = wallet ?: return null
        val unitStr = MintManager.getInstance(appContext).getPreferredUnit()
        val unit = getCurrencyUnit(unitStr)
        return try {
            val mintWallet = w.getWallet(MintUrl(mintUrl), unit)
            mintWallet?.fetchMintInfo()
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching mint info for $mintUrl: ${e.message}", e)
            null
        }
    }

    /**
     * Convert MintInfo to JSON string for storage.
     */
    fun mintInfoToJson(info: org.cashudevkit.MintInfo): String {
        val json = org.json.JSONObject()
        try {
            info.name?.let { json.put("name", it) }
            info.description?.let { json.put("description", it) }
            info.descriptionLong?.let { json.put("descriptionLong", it) }
            info.pubkey?.let { json.put("pubkey", it) }
            // Store version as object with name and version fields
            info.version?.let { version ->
                val versionObj = org.json.JSONObject()
                versionObj.put("name", version.name)
                versionObj.put("version", version.version)
                json.put("version", versionObj)
            }
            info.motd?.let { json.put("motd", it) }
            info.iconUrl?.let { json.put("iconUrl", it) }
            // Store contact info as array
            info.contact?.let { contacts ->
                val contactArray = org.json.JSONArray()
                for (contact in contacts) {
                    val contactObj = org.json.JSONObject()
                    contactObj.put("method", contact.method)
                    contactObj.put("info", contact.info)
                    contactArray.put(contactObj)
                }
                json.put("contact", contactArray)
            }
            // Store nuts (including mint limits from NUT-04 and NUT-05)
            try {
                val nutsObj = org.json.JSONObject()
                info.nuts.nut04?.let { nut04 ->
                    Log.d(TAG, "CDK nut04: disabled=${nut04.disabled}, methods count=${nut04.methods?.size ?: 0}")
                    nut04.methods?.forEach { method ->
                        Log.d(TAG, "CDK nut04 method: ${method.method}, unit=${method.unit}, minAmount=${method.minAmount}, maxAmount=${method.maxAmount}")
                    }
                    val nut04Obj = org.json.JSONObject()
                    nut04Obj.put("disabled", nut04.disabled)
                    val methodsArray = org.json.JSONArray()
                    nut04.methods?.forEach { method ->
                        val methodObj = org.json.JSONObject()
                        methodObj.put("method", method.method.toString())
                        methodObj.put("unit", method.unit.toUnitString())
                        // BigInteger preserves CDK's unsigned amount as a JSON number.
                        method.minAmount?.let {
                            methodObj.put("min_amount", it.value.toString().toBigInteger())
                        }
                        method.maxAmount?.let {
                            methodObj.put("max_amount", it.value.toString().toBigInteger())
                        }
                        method.description?.let { methodObj.put("description", it) }
                        methodsArray.put(methodObj)
                    }
                    nut04Obj.put("methods", methodsArray)
                    nutsObj.put("4", nut04Obj)
                }
                info.nuts.nut05?.let { nut05 ->
                    val nut05Obj = org.json.JSONObject()
                    nut05Obj.put("disabled", nut05.disabled)
                    val methodsArray = org.json.JSONArray()
                    nut05.methods?.forEach { method ->
                        val methodObj = org.json.JSONObject()
                        methodObj.put("method", method.method.toString())
                        methodObj.put("unit", method.unit.toUnitString())
                        method.minAmount?.let {
                            methodObj.put("min_amount", it.value.toString().toBigInteger())
                        }
                        method.maxAmount?.let {
                            methodObj.put("max_amount", it.value.toString().toBigInteger())
                        }
                        // NUT-05: a mint that doesn't say it pays amountless invoices doesn't.
                        methodObj.put("amountless", method.amountless == true)
                        methodsArray.put(methodObj)
                    }
                    nut05Obj.put("methods", methodsArray)
                    nutsObj.put("5", nut05Obj)
                }
                json.put("nuts", nutsObj)
            } catch (e: Exception) {
                Log.d(TAG, "Could not serialize nuts: ${e.message}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error converting mint info to JSON", e)
        }
        return json.toString()
    }

    /**
     * Parse MintInfo from cached JSON string.
     * Returns a simple data holder or null if parsing fails.
     */
    fun mintInfoFromJson(jsonString: String): CachedMintInfo? {
        return try {
            val json = org.json.JSONObject(jsonString)
            
            // Parse version object
            val versionInfo = if (json.has("version") && !json.isNull("version")) {
                try {
                    val versionObj = json.getJSONObject("version")
                    CachedVersionInfo(
                        name = if (versionObj.has("name") && !versionObj.isNull("name")) versionObj.getString("name") else null,
                        version = if (versionObj.has("version") && !versionObj.isNull("version")) versionObj.getString("version") else null
                    )
                } catch (e: Exception) {
                    // Legacy: version stored as string
                    null
                }
            } else null
            
            // Parse contact array
            val contacts = if (json.has("contact") && !json.isNull("contact")) {
                try {
                    val contactArray = json.getJSONArray("contact")
                    (0 until contactArray.length()).mapNotNull { i ->
                        val contactObj = contactArray.getJSONObject(i)
                        val method = if (contactObj.has("method")) contactObj.getString("method") else null
                        val info = if (contactObj.has("info")) contactObj.getString("info") else null
                        if (method != null && info != null) CachedContactInfo(method, info) else null
                    }
                } catch (e: Exception) {
                    emptyList()
                }
            } else emptyList()

            // Parse mint limits from nuts section (NUT-04 and NUT-05)
            val mintLimits: MintLimits? = try {
                if (json.has("nuts") && !json.isNull("nuts")) {
                    try {
                        val nutsObj = json.getJSONObject("nuts")
                        Log.d(TAG, "Parsing nuts: $nutsObj")
                        val mintMethods = mutableListOf<MintMethodSettings>()
                        val meltMethods = mutableListOf<MintMethodSettings>()

                        // Parse NUT-04 (minting)
                        if (nutsObj.has("4") && !nutsObj.isNull("4")) {
                            val nut04 = nutsObj.getJSONObject("4")
                            val disabled = nut04.optBoolean("disabled", false)
                            if (nut04.has("methods") && !nut04.isNull("methods")) {
                                val methodsArray = nut04.getJSONArray("methods")
                                for (i in 0 until methodsArray.length()) {
                                    val methodObj = methodsArray.getJSONObject(i)
                                    val minAmt = if (methodObj.has("min_amount")) methodObj.getLong("min_amount") else null
                                    val maxAmt = if (methodObj.has("max_amount")) methodObj.getLong("max_amount") else null
                                    Log.d(TAG, "Parsed method ${i}: method=${methodObj.optString("method")}, unit=${methodObj.optString("unit")}, min=$minAmt, max=$maxAmt")
                                    mintMethods.add(
                                        MintMethodSettings(
                                            method = methodObj.optString("method", ""),
                                            unit = methodObj.optString("unit", "").let { if (it.contains("CurrencyUnit$")) it.substringAfter("CurrencyUnit$").substringBefore("@").lowercase() else it },
                                            minAmount = minAmt,
                                            maxAmount = maxAmt,
                                            disabled = disabled
                                        )
                                    )
                                }
                            }
                        }

                        // Parse NUT-05 (melting)
                        if (nutsObj.has("5") && !nutsObj.isNull("5")) {
                            val nut05 = nutsObj.getJSONObject("5")
                            val disabled = nut05.optBoolean("disabled", false)
                            if (nut05.has("methods") && !nut05.isNull("methods")) {
                                val methodsArray = nut05.getJSONArray("methods")
                                for (i in 0 until methodsArray.length()) {
                                    val methodObj = methodsArray.getJSONObject(i)
                                    meltMethods.add(
                                        MintMethodSettings(
                                            method = methodObj.optString("method", ""),
                                            unit = methodObj.optString("unit", "").let { if (it.contains("CurrencyUnit$")) it.substringAfter("CurrencyUnit$").substringBefore("@").lowercase() else it },
                                            minAmount = if (methodObj.has("min_amount")) methodObj.getLong("min_amount") else null,
                                            maxAmount = if (methodObj.has("max_amount")) methodObj.getLong("max_amount") else null,
                                            disabled = disabled,
                                            amountless = if (methodObj.has("amountless")) methodObj.optBoolean("amountless") else null
                                        )
                                    )
                                }
                            }
                        }

                        if (mintMethods.isNotEmpty() || meltMethods.isNotEmpty()) {
                            MintLimits(mintMethods, meltMethods)
                        } else null
                    } catch (e: Exception) {
                        Log.e(TAG, "Error parsing nuts: ${e.message}")
                        null
                    }
                } else null
            } catch (e: Exception) {
                Log.e(TAG, "Error in mintLimits parsing: ${e.message}")
                null
            }
            
            CachedMintInfo(
                name = if (json.has("name") && !json.isNull("name")) json.getString("name") else null,
                description = if (json.has("description") && !json.isNull("description")) json.getString("description") else null,
                descriptionLong = if (json.has("descriptionLong") && !json.isNull("descriptionLong")) json.getString("descriptionLong") else null,
                versionInfo = versionInfo,
                motd = if (json.has("motd") && !json.isNull("motd")) json.getString("motd") else null,
                iconUrl = if (json.has("iconUrl") && !json.isNull("iconUrl")) json.getString("iconUrl") else null,
                contact = contacts,
                mintLimits = mintLimits
            )
        } catch (e: Exception) {
            Log.w(TAG, "Error parsing cached mint info", e)
            null
        }
    }

    /**
     * Simple data class to hold cached version info.
     */
    data class CachedVersionInfo(
        val name: String?,
        val version: String?
    )

    /**
     * Simple data class to hold cached contact info.
     */
    data class CachedContactInfo(
        val method: String,
        val info: String
    )

    /**
     * Data class to hold mint method settings (limits).
     */
    data class MintMethodSettings(
        val method: String,
        val unit: String,
        val minAmount: Long?,
        val maxAmount: Long?,
        val disabled: Boolean = false,
        /** Melting only: whether the mint pays invoices with no amount; null if not cached yet. */
        val amountless: Boolean? = null
    )

    /**
     * Data class to hold mint limits for minting (NUT-04) and melting (NUT-05).
     */
    data class MintLimits(
        val mintMethods: List<MintMethodSettings> = emptyList(),
        val meltMethods: List<MintMethodSettings> = emptyList()
    )

    /**
     * Simple data class to hold cached mint info.
     */
    data class CachedMintInfo(
        val name: String?,
        val description: String?,
        val descriptionLong: String?,
        val versionInfo: CachedVersionInfo?,
        val motd: String?,
        val iconUrl: String?,
        val contact: List<CachedContactInfo> = emptyList(),
        val mintLimits: MintLimits? = null
    )

    /**
     * Rebuild wallet + database using the provided mint URLs.
     * Runs on our IO coroutine scope.
     */
    private suspend fun rebuildWallet(
        mints: List<String>,
        onlyIfMissing: Boolean = false,
    ): Unit = walletMutex.withLock {
        if (onlyIfMissing && wallet != null) return@withLock
        _walletState.value = WalletState.LOADING
        try {
            // Close any previous instances
            closeResources()

            if (mints.isEmpty()) {
                Log.w(TAG, "No allowed mints configured, skipping wallet init")
                return
            }

            // 1) Open or create the on-disk SQLite database.
            val dbFile = appContext.getDatabasePath(databaseFileName(appContext)).apply {
                parentFile?.let { parent ->
                    if (!parent.exists()) {
                        parent.mkdirs()
                    }
                }
            }
            val db = WalletStore.Sqlite(dbFile.absolutePath)

            // 2) Load or create the mnemonic (seed phrase).
            val prefs = PreferenceStore.wallet(appContext)
            var mnemonic = prefs.getString(KEY_MNEMONIC, null)
            if (mnemonic.isNullOrBlank()) {
                mnemonic = generateMnemonic()
                // Persist immediately so the same seed is reused on future launches.
                prefs.putString(KEY_MNEMONIC, mnemonic)
                Log.i(TAG, "Generated and stored new wallet mnemonic")
            } else {
                Log.i(TAG, "Loaded existing wallet mnemonic from preferences")
            }

            // 3) Construct WalletRepository in sats.
            val newWallet = repositoryFactory(mnemonic, db)
            val unitStr = MintManager.getInstance(appContext).getPreferredUnit()
        val unit = getCurrencyUnit(unitStr)

            // 4) Register allowed mints.
            for (url in mints) {
                try {
                    newWallet.createWallet(MintUrl(url), unit, 10u)
                    
                    // Recover incomplete sagas (e.g. pending melts or mints)
                    val mintWallet = newWallet.getWallet(MintUrl(url), unit)
                    try {
                        Log.i(TAG, "Recovering incomplete sagas for mint: $url")
                        mintWallet.recoverIncompleteSagas()
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to recover incomplete sagas for mint: $url", e)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to add mint to wallet: $url", t)
                }
            }

            database = db
            wallet = newWallet
            _walletState.value = WalletState.READY

            Log.d(TAG, "Initialized WalletRepository with ${mints.size} mints; DB=${dbFile.absolutePath}")
            
            // Notify UI that wallet is ready
            BalanceRefreshBroadcast.send(appContext, "wallet_initialized")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize WalletRepository", t)
            _walletState.value = WalletState.ERROR
        }
    }

    private fun closeResources() {
        try {
            wallet?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing wallet", t)
        } finally {
            wallet = null
        }

        try {
            database?.destroy()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing database", t)
        } finally {
            database = null
        }
    }
    
    /**
     * Extract MintLimits directly from raw mint info JSON.
     */
    fun extractMintLimitsFromJson(rawJson: String): MintLimits? {
        return try {
            val json = org.json.JSONObject(rawJson)
            if (!json.has("nuts")) return null
            
            val nutsObj = json.getJSONObject("nuts")
            val mintMethods = mutableListOf<MintMethodSettings>()
            val meltMethods = mutableListOf<MintMethodSettings>()
            
            // Parse NUT-04 (minting)
            if (nutsObj.has("4") && !nutsObj.isNull("4")) {
                val nut04 = nutsObj.getJSONObject("4")
                val disabled = nut04.optBoolean("disabled", false)
                if (nut04.has("methods") && !nut04.isNull("methods")) {
                    val methodsArray = nut04.getJSONArray("methods")
                    for (i in 0 until methodsArray.length()) {
                        val methodObj = methodsArray.getJSONObject(i)
                        mintMethods.add(
                            MintMethodSettings(
                                method = methodObj.optString("method", ""),
                                unit = methodObj.optString("unit", "").let { if (it.contains("CurrencyUnit$")) it.substringAfter("CurrencyUnit$").substringBefore("@").lowercase() else it },
                                minAmount = if (methodObj.has("min_amount")) methodObj.getLong("min_amount") else null,
                                maxAmount = if (methodObj.has("max_amount")) methodObj.getLong("max_amount") else null,
                                disabled = disabled
                            )
                        )
                    }
                }
            }
            
            // Parse NUT-05 (melting)
            if (nutsObj.has("5") && !nutsObj.isNull("5")) {
                val nut05 = nutsObj.getJSONObject("5")
                val disabled = nut05.optBoolean("disabled", false)
                if (nut05.has("methods") && !nut05.isNull("methods")) {
                    val methodsArray = nut05.getJSONArray("methods")
                    for (i in 0 until methodsArray.length()) {
                        val methodObj = methodsArray.getJSONObject(i)
                        meltMethods.add(
                            MintMethodSettings(
                                method = methodObj.optString("method", ""),
                                unit = methodObj.optString("unit", "").let { if (it.contains("CurrencyUnit$")) it.substringAfter("CurrencyUnit$").substringBefore("@").lowercase() else it },
                                minAmount = if (methodObj.has("min_amount")) methodObj.getLong("min_amount") else null,
                                maxAmount = if (methodObj.has("max_amount")) methodObj.getLong("max_amount") else null,
                                disabled = disabled,
                                amountless = if (methodObj.has("amountless")) methodObj.optBoolean("amountless") else null
                            )
                        )
                    }
                }
            }
            
            if (mintMethods.isNotEmpty() || meltMethods.isNotEmpty()) {
                MintLimits(mintMethods, meltMethods)
            } else null
        } catch (e: Exception) {
            Log.e(TAG, "Error extracting limits: ${e.message}")
            null
        }
    }
}
