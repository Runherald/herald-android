package com.herald.sdk

import org.json.JSONException
import org.json.JSONObject

/**
 * The signed-in person's message preferences ([Herald.getPreferences]): the categories the app shows on its
 * preference page, the channels the app sends on, and what the person turned off. Build your own preference screen
 * from it and change a switch with [Herald.setPreference].
 */
data class HeraldPreferences(
    val categories: List<Category>,
    /** The app's channels: "push", "email" and "sms". */
    val channels: List<String>,
    val optOuts: List<OptOut>,
) {
    /** [key] is what [Herald.setPreference] takes; [name] and [description] are what the person sees. */
    data class Category(val key: String, val name: String, val description: String?)

    /** [category] is a key or "*" (every category); [channel] is "push", "email", "sms" or "*" (every channel). */
    data class OptOut(val category: String, val channel: String)

    /**
     * False when the person turned off this category on this channel, the category everywhere, or the channel.
     * Pass "*" as the category or channel for a whole-channel or whole-category switch.
     */
    fun isEnabled(category: String, channel: String): Boolean =
        optOuts.none { (it.category == category || it.category == "*") && (it.channel == channel || it.channel == "*") }

    internal companion object {
        /** Throws [HeraldPreferencesException.Invalid] for a body it can't read. */
        fun parse(body: String): HeraldPreferences = try {
            read(body)
        } catch (e: JSONException) {
            throw HeraldPreferencesException.Invalid(e)
        }

        private fun read(body: String): HeraldPreferences {
            val data = JSONObject(body).getJSONObject("data")
            val categories = data.getJSONArray("categories")
            val channels = data.getJSONArray("channels")
            val optOuts = data.getJSONArray("optOuts")
            return HeraldPreferences(
                categories = (0 until categories.length()).map { i ->
                    val c = categories.getJSONObject(i)
                    Category(c.getString("key"), c.getString("name"), if (c.isNull("description")) null else c.getString("description"))
                },
                channels = (0 until channels.length()).map { channels.getString(it) },
                optOuts = (0 until optOuts.length()).map { i ->
                    val o = optOuts.getJSONObject(i)
                    OptOut(o.getString("category"), o.getString("channel"))
                },
            )
        }
    }
}

/** Why [Herald.getPreferences] or [Herald.setPreference] failed. */
sealed class HeraldPreferencesException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** [Herald.configure] hasn't run or failed, too many calls are waiting, or the app turned the SDK off. */
    class NotConfigured : HeraldPreferencesException("Herald is not configured")

    /** No user. Call identify and setUserToken first; the app must use identity verification. */
    class NotIdentified : HeraldPreferencesException("No user: call identify first")

    /** Herald answered with this HTTP status (400: unknown category or channel; 401: missing or wrong user token, or identity verification is off). */
    class Http(val status: Int) : HeraldPreferencesException("Herald answered HTTP $status")

    /** The request didn't complete: no connection or a timeout. [cause] has the details. */
    class Network(cause: Throwable) : HeraldPreferencesException("Network error: ${cause.javaClass.simpleName}", cause)

    /** Herald's answer couldn't be read. */
    class Invalid(cause: Throwable) : HeraldPreferencesException("Unreadable preferences answer", cause)
}
