package com.herald.fcm

import com.herald.sdk.push.HeraldPushPayload

/**
 * A Live Update: a Herald Live Activity campaign on Android, sent as an FCM data message
 * (`herald_type` = `live_update`). [action] is start, update or end; times are epoch milliseconds.
 */
internal data class LiveUpdate(
    val action: String,
    val campaignId: String,
    val title: String?,
    val body: String?,
    /** 0 to 1 for a progress bar; null for a countdown to [endsAtMillis]. */
    val progress: Float?,
    val endsAtMillis: Long?,
    val deeplink: String?,
    /** When the server wrote this content (epoch ms); FCM may deliver updates out of order. */
    val seq: Long? = null,
) {
    /** A tap's extras. No decision id: the open is logged against the campaign without crediting a send. */
    fun tapPayload() = HeraldPushPayload(null, campaignId, deeplink, title, body, null)

    /** A start or update older than the last one shown, or than the campaign's end, is dropped. */
    fun isStale(lastShown: Long?): Boolean = action != "end" && seq != null && lastShown != null && seq < lastShown

    companion object {
        private val ACTIONS = setOf("start", "update", "end")

        /** Parses an FCM data map; null when it is not a well-formed Live Update. */
        fun fromData(data: Map<String, String>): LiveUpdate? {
            if (data["herald_type"] != "live_update") return null
            val action = data["action"]?.takeIf { it in ACTIONS } ?: return null
            val campaignId = data["campaign_id"]?.takeIf { it.isNotBlank() } ?: return null
            return LiveUpdate(
                action = action,
                campaignId = campaignId,
                title = data["title"],
                body = data["body"],
                progress = data["progress"]?.toFloatOrNull()?.coerceIn(0f, 1f),
                endsAtMillis = data["ends_at"]?.toLongOrNull()?.times(1000),
                deeplink = data["deeplink"]?.takeIf { it.isNotBlank() },
                seq = data["seq"]?.toLongOrNull(),
            )
        }
    }
}
