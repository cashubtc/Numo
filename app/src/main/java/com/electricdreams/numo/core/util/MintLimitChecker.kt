package com.electricdreams.numo.core.util

import android.util.Log
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.model.UnitId
import java.util.Locale

enum class MintOperation { MINT, MELT }

/** One enabled payment route advertised by a particular mint. Amounts use its atomic unit. */
data class MintCapability(
    val mintUrl: String,
    val unit: UnitId,
    val operation: MintOperation,
    val method: String,
    val minAmount: Long?,
    val maxAmount: Long?,
) {
    fun allowsAmount(amount: Long): Boolean = amount >= 0 &&
        (minAmount == null || minAmount <= 0 || amount >= minAmount) &&
        (maxAmount == null || maxAmount <= 0 || amount <= maxAmount)
}

/** NUT-04 and NUT-05 capabilities. Unit display categories never imply method support. */
class MintCapabilities(
    private val mintUrl: String,
    private val limits: CashuWalletManager.MintLimits?,
) {
    fun find(unit: UnitId, operation: MintOperation, method: String): MintCapability? {
        if (unit.isReserved) return null
        val methodId = canonicalMethod(method)
        if (!METHOD_PATTERN.matches(methodId)) return null
        val methods = if (operation == MintOperation.MINT) limits?.mintMethods else limits?.meltMethods
        val settings = methods?.firstOrNull {
            !it.disabled && UnitId.ofOrNull(it.unit) == unit && canonicalMethod(it.method) == methodId
        } ?: return null
        return MintCapability(mintUrl, unit, operation, methodId, settings.minAmount, settings.maxAmount)
    }

    companion object {
        const val BOLT11 = "bolt11"
        private val METHOD_PATTERN = Regex("[a-z0-9_-]+")
        private val LEGACY_METHOD = Regex("org\\.cashudevkit\\.PaymentMethod[$](Bolt11|Bolt12)@[0-9a-fA-F]+")

        internal fun canonicalMethod(method: String): String =
            (LEGACY_METHOD.matchEntire(method)?.groupValues?.get(1) ?: method).lowercase(Locale.ROOT)
    }
}

object MintLimitChecker {

    private const val TAG = "MintLimitChecker"

    enum class LimitType {
        NONE,
        MIN,
        MAX,
        DISABLED
    }

    data class LimitCheckResult(
        val isValid: Boolean,
        val minAmount: Long?,
        val maxAmount: Long?,
        val limitType: LimitType = LimitType.NONE,
        val isBolt11Supported: Boolean = true
    )

    fun checkMintLimits(amount: Long, mintLimits: CashuWalletManager.MintLimits?, preferredUnit: String = "sat"): LimitCheckResult {
        return checkMintLimitsWithTip(amount, 0, mintLimits, preferredUnit)
    }
    
    /**
     * Check if amount + tip is within mint limits.
     * @param amount The base payment amount
     * @param tipAmount The tip amount
     * @param mintLimits The mint limits from the mint info
     * @param preferredUnit The unit to check against
     */
    fun checkMintLimitsWithTip(amount: Long, tipAmount: Long, mintLimits: CashuWalletManager.MintLimits?, preferredUnit: String = "sat"): LimitCheckResult {
        if (mintLimits == null) {
            return LimitCheckResult(
                isValid = true,
                minAmount = null,
                maxAmount = null,
                limitType = LimitType.NONE,
                isBolt11Supported = false
            )
        }

        val expectedUnit = UnitId.ofUsableOrNull(preferredUnit) ?: run {
            Log.e(TAG, "Cannot check mint limits for invalid unit: $preferredUnit")
            return LimitCheckResult(false, null, null, LimitType.DISABLED, false)
        }
        val bolt11Method = MintCapabilities("", mintLimits).find(expectedUnit, MintOperation.MINT, MintCapabilities.BOLT11)

        if (bolt11Method == null) {
            return LimitCheckResult(
                isValid = true,
                minAmount = null,
                maxAmount = null,
                limitType = LimitType.NONE,
                isBolt11Supported = false
            )
        }

        if (amount < 0L || tipAmount < 0L) {
            return LimitCheckResult(false, bolt11Method.minAmount, bolt11Method.maxAmount, LimitType.MIN)
        }
        val totalAmount = try {
            Math.addExact(amount, tipAmount)
        } catch (e: ArithmeticException) {
            Log.e(TAG, "Payment amount overflow for unit $expectedUnit", e)
            return LimitCheckResult(false, bolt11Method.minAmount, bolt11Method.maxAmount, LimitType.MAX)
        }

        val minLimit = bolt11Method.minAmount
        val maxLimit = bolt11Method.maxAmount
        
        if ((minLimit == null || minLimit == 0L) && (maxLimit == null || maxLimit == 0L)) {
            return LimitCheckResult(
                isValid = true,
                minAmount = null,
                maxAmount = null
            )
        }

        minLimit?.let { min ->
            if (min > 0 && totalAmount < min) {
                return LimitCheckResult(
                    isValid = false,
                    minAmount = min,
                    maxAmount = bolt11Method.maxAmount,
                    limitType = LimitType.MIN,
                    isBolt11Supported = true
                )
            }
        }

        maxLimit?.let { max ->
            if (max > 0 && totalAmount > max) {
                return LimitCheckResult(
                    isValid = false,
                    minAmount = bolt11Method.minAmount,
                    maxAmount = max,
                    limitType = LimitType.MAX,
                    isBolt11Supported = true
                )
            }
        }

        return LimitCheckResult(
            isValid = true,
            minAmount = bolt11Method.minAmount,
            maxAmount = bolt11Method.maxAmount,
            isBolt11Supported = true
        )
    }
}
