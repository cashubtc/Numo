package com.electricdreams.numo.core.data

import com.google.gson.Gson
import com.google.gson.JsonPrimitive
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Saves a [Date] as UTC, so it stays the same moment when the phone changes time zone. Gson alone
 * saves the phone's local text, which it can misread, or fail to read, once the phone switches
 * between a 12 and 24-hour clock. ISO 8601 text, because earlier versions of the app read it too.
 */
internal class SavedDateAdapter : TypeAdapter<Date>() {

    private val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /**
     * What earlier versions saved: "Dec 23, 2025 2:26:40 PM", or "Dec 23, 2025 14:26:40" on a
     * 24-hour phone, with a comma after the year on some systems. The text itself says which
     * clock it used, whatever the phone's setting is now.
     */
    private val localFormats = listOf("MMM d yyyy h:mm:ss a", "MMM d yyyy HH:mm:ss")
        .map { SimpleDateFormat(it, Locale.US) }

    /** Newer systems put one of these before AM and PM */
    private val nonBreakingSpace = Regex("[\\u00A0\\u202F]")

    /** Any other date Gson itself understands */
    private val gsonDates = Gson().getAdapter(Date::class.java)

    override fun write(writer: JsonWriter, value: Date?) {
        if (value == null) {
            writer.nullValue()
        } else {
            writer.value(synchronized(this) { utc.format(value) })
        }
    }

    override fun read(reader: JsonReader): Date? {
        if (reader.peek() == JsonToken.NULL) {
            reader.nextNull()
            return null
        }
        val text = reader.nextString()
        return synchronized(this) { utc.parseWhole(text) ?: parseLocal(text) }
            ?: gsonDates.fromJsonTree(JsonPrimitive(text))
    }

    /** The zone was never saved, so the phone's own is the best guess there is */
    private fun parseLocal(text: String): Date? {
        val plain = text.replace(",", "").replace(nonBreakingSpace, " ")
        return localFormats.firstNotNullOfOrNull { format ->
            format.timeZone = TimeZone.getDefault()
            format.parseWhole(plain)
        }
    }

    /** Null unless all of [text] fits, so "2:26:40 PM" is never read as 2:26 in the morning */
    private fun SimpleDateFormat.parseWhole(text: String): Date? {
        val position = ParsePosition(0)
        return parse(text, position)?.takeIf { position.index == text.length }
    }
}
