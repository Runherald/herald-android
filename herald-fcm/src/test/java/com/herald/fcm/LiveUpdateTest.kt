package com.herald.fcm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveUpdateTest {
    private val start = mapOf(
        "herald_type" to "live_update",
        "action" to "start",
        "campaign_id" to "c1",
        "title" to "Plan",
        "body" to "Day 3",
        "progress" to "0.4",
        "ends_at" to "1795201200",
        "deeplink" to "app://plan",
        "seq" to "1795190000000",
    )

    @Test
    fun readsTheServerPayload() {
        assertEquals(
            LiveUpdate("start", "c1", "Plan", "Day 3", 0.4f, 1_795_201_200_000L, "app://plan", 1_795_190_000_000L),
            LiveUpdate.fromData(start),
        )
    }

    @Test
    fun aTapCarriesTheSameExtrasAsAPushTap() {
        // PR #380 review S5: a Live Update tap skipped the link rule, deepLinkHandler and the open.
        val payload = LiveUpdate.fromData(start)!!.tapPayload()
        assertEquals("c1", payload.messageId)
        assertNull(payload.decisionId)
        assertEquals("app://plan", payload.deeplink)
    }

    @Test
    fun countdownAndEndCarryOnlyWhatTheyNeed() {
        val countdown = LiveUpdate.fromData(start - "progress")!!
        assertNull(countdown.progress)
        assertEquals(
            LiveUpdate("end", "c1", null, null, null, null, null),
            LiveUpdate.fromData(mapOf("herald_type" to "live_update", "action" to "end", "campaign_id" to "c1")),
        )
    }

    @Test
    fun anOlderStartOrUpdateIsStaleButAnEndNeverIs() {
        val update = LiveUpdate.fromData(start + ("action" to "update") + ("seq" to "200"))!!
        assertFalse(update.isStale(null))
        assertFalse(update.isStale(200))
        assertTrue(update.isStale(300))
        // After the end (stored as its seq), a late start or update stays away, but a newer start (a re-run) shows.
        // SDK audit 2026-12-14 AND-7: the end used to be stored as Long.MAX_VALUE, blocking re-runs forever.
        assertTrue(LiveUpdate.fromData(start + ("seq" to "100"))!!.isStale(150))
        assertFalse(LiveUpdate.fromData(start + ("seq" to "200"))!!.isStale(150))
        val end = LiveUpdate.fromData(mapOf("herald_type" to "live_update", "action" to "end", "campaign_id" to "c1", "seq" to "1"))!!
        assertFalse(end.isStale(300))
        // A message without seq (never sent by the server) is shown.
        assertFalse(LiveUpdate.fromData(start - "seq")!!.isStale(300))
    }

    @Test
    fun progressIsClampedAndBadMessagesAreIgnored() {
        assertEquals(1f, LiveUpdate.fromData(start + ("progress" to "1.5"))!!.progress)
        assertNull(LiveUpdate.fromData(start + ("action" to "pause")))
        assertNull(LiveUpdate.fromData(start - "campaign_id"))
        assertNull(LiveUpdate.fromData(start - "herald_type"))
        // A normal Herald push is not a Live Update.
        assertNull(LiveUpdate.fromData(mapOf("nexus_decision_id" to "d1", "title" to "Hi")))
    }
}
