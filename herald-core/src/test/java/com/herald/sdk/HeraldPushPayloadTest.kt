package com.herald.sdk

import com.herald.sdk.push.HeraldPushPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeraldPushPayloadTest {
    @Test
    fun parsesHeraldDataAndIgnoresOthers() {
        val p = HeraldPushPayload.fromData(mapOf("nexus_decision_id" to "dec_9", "deeplink" to "lumen://plus", "image" to "https://x/y.png"))!!
        assertEquals("dec_9", p.decisionId)
        assertEquals("lumen://plus", p.deeplink)
        assertEquals("https://x/y.png", p.imageUrl)
        assertNull(HeraldPushPayload.fromData(mapOf("deeplink" to "other://")))
    }

    // Audit 2026-12-22: an empty message id was logged as the id, so the server refused the open.
    @Test
    fun anEmptyIdIsNoId() {
        assertEquals(null, HeraldPushPayload.fromData(mapOf("nexus_decision_id" to "dec_9", "herald_message_id" to ""))!!.messageId)
        assertEquals(null, HeraldPushPayload.fromData(mapOf("nexus_decision_id" to "", "herald_message_id" to "m1"))!!.decisionId)
        assertNull(HeraldPushPayload.fromData(mapOf("nexus_decision_id" to "", "herald_message_id" to "")))
    }
}
