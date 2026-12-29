package com.electricdreams.numo.core.data.model

import com.electricdreams.numo.core.data.SavedDateAdapter
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import java.util.Date

/** How the payment history is saved. Every read and write goes through here, so they always agree. */
internal object PaymentHistoryJson {

    private val listType = object : TypeToken<List<PaymentHistoryEntry>>() {}.type
    private val gson = GsonBuilder()
        .registerTypeAdapter(Date::class.java, SavedDateAdapter())
        .create()

    fun write(history: List<PaymentHistoryEntry>): String = gson.toJson(history, listType)

    fun read(json: String?): List<PaymentHistoryEntry> =
        gson.fromJson<List<PaymentHistoryEntry>>(json, listType).orEmpty()
}
