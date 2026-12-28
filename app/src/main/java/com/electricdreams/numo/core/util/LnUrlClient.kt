package com.electricdreams.numo.core.util

import android.util.Log
import androidx.annotation.VisibleForTesting
import com.google.gson.Gson
import java.io.IOException
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

object LnUrlClient {
    private const val TAG = "LnUrlClient"

    @VisibleForTesting
    internal var client = OkHttpClient()
    private val gson = Gson()

    /** What looking a Lightning address up found, told apart so a screen can say which. */
    sealed class AddressLookup {
        /** A wallet that takes payments from [minSats] to [maxSats]. */
        data class Found(val minSats: Long, val maxSats: Long) : AddressLookup()

        /** The server answered, but no wallet goes by this name there. */
        object NotFound : AddressLookup()

        /** Nothing answered: a mistyped domain, or a server that is down. */
        object Unreachable : AddressLookup()
    }

    data class LnUrlPayResponse(
        val callback: String,
        val maxSendable: Long,
        val minSendable: Long,
        val metadata: String,
        val tag: String
    )

    fun fetchLnUrlDetails(address: String): LnUrlPayResponse? = fetchLnUrlDetails(address, client)

    internal fun fetchLnUrlDetails(address: String, httpClient: OkHttpClient): LnUrlPayResponse? {
        try {
            val url = convertAddressToUrl(address) ?: return null
            val request = Request.Builder().url(url).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val json = response.body?.string() ?: return null
                return gson.fromJson(json, LnUrlPayResponse::class.java)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Unable to fetch Lightning address details", e)
            return null
        }
    }

    /** Looks [address] up, as a wallet paying it would first. Blocking: call off the main thread. */
    fun lookUp(address: String): AddressLookup = lookUp(address, client)

    internal fun lookUp(address: String, httpClient: OkHttpClient): AddressLookup {
        val url = convertAddressToUrl(address) ?: return AddressLookup.NotFound
        return try {
            httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                when {
                    // A server error says nothing about the name; anything else from it is a no.
                    response.code >= 500 -> AddressLookup.Unreachable
                    !response.isSuccessful -> AddressLookup.NotFound
                    else -> found(response.body?.string().orEmpty())
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "Lightning address didn't answer", e)
            AddressLookup.Unreachable
        }
    }

    /** A pay request (LUD-06), in whole sats; an error object or anything else is a no. */
    private fun found(json: String): AddressLookup {
        val details = try {
            gson.fromJson(json, LnUrlPayResponse::class.java)
        } catch (e: RuntimeException) {
            null
        }
        @Suppress("SENSELESS_COMPARISON") // Gson leaves missing fields null.
        if (details == null || details.tag != "payRequest" || details.callback == null) return AddressLookup.NotFound
        val min = (details.minSendable + MSAT_PER_SAT - 1) / MSAT_PER_SAT
        val max = if (details.maxSendable > 0) details.maxSendable / MSAT_PER_SAT else Long.MAX_VALUE
        return AddressLookup.Found(min, max)
    }

    private const val MSAT_PER_SAT = 1_000L

    /** Shared format validation and URL construction; incomplete editor input returns null. */
    internal fun convertAddressToUrl(address: String): String? {
        val parts = address.trim().split("@")
        if (parts.size != 2) return null
        val username = parts[0]
        val domain = parts[1]
        if (username.isBlank() || username.any { it.isWhitespace() }) return null

        if (!domain.contains(".") || domain.split('.').any { it.isBlank() } ||
            domain.any { it.isWhitespace() || it in "/#?" }
        ) {
            return null
        }

        return try {
            HttpUrl.Builder()
                .scheme("https")
                .host(domain)
                .addPathSegment(".well-known")
                .addPathSegment("lnurlp")
                .addPathSegment(username)
                .build()
                .toString()
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "Invalid Lightning address host", e)
            null
        }
    }
}
