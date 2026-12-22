package com.herald.sdk

import com.herald.sdk.internal.Backoff
import com.herald.sdk.internal.HttpResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test
import java.io.IOException

class HeraldCoreTest {
    private val h = CoreHarness()
    private val core = h.newCore()

    private fun status(code: Int, headers: Map<String, String> = emptyMap()) = { HttpResponse(code, headers, if (code == 200) """{"data":{}}""" else """{"error":"x"}""") }

    @Test
    fun successRemovesSentEvents() {
        core.track("a", emptyMap())
        core.flush()
        assertEquals(0, core.queue.size)
        val req = h.transport.requests.single { it.method == "POST" }
        assertEquals("https://herald.test/api/v1/sdk/batch", req.url)
        assertEquals("pk_test", req.headers["x-herald-app-key"])
        assertFalse(req.headers.containsKey("x-herald-user-token"))
    }

    @Test
    fun trackSendsSchemaVersionOnlyWhenGiven() {
        core.track("signup", mapOf("plan" to "pro"), schemaVersion = "1-0-0")
        core.track("signup", emptyMap())
        core.track("signup", emptyMap(), schemaVersion = "v1")
        core.flush()
        val all = h.transport.batches.single().getJSONArray("events")
        val tracks = (0 until all.length()).map { all.getJSONObject(it) }.filter { it.getString("type") == "track" }
        assertEquals("1-0-0", tracks[0].getString("schemaVersion"))
        assertFalse(tracks[1].has("schemaVersion"))
        assertEquals("a malformed version is dropped, the event kept", 3, tracks.size)
        assertFalse(tracks[2].has("schemaVersion"))
    }

    @Test
    fun dropsBatchOn400_401_413() {
        for (code in listOf(400, 401, 413, 422)) {
            h.transport.batchResponse = status(code)
            core.track("a", emptyMap())
            core.flush()
            assertEquals("status $code", 0, core.queue.size)
            assertEquals(0L, core.nextAttemptAt)
        }
    }

    // Audit 2026-12-22: a Wi-Fi sign-in page (200 with HTML) or a proxy's 403 emptied the queue.
    @Test
    fun keepsTheBatchWhenTheAnswerIsNotHeralds() {
        for (answer in listOf(HttpResponse(200, emptyMap(), "<html>Sign in</html>"), HttpResponse(204, emptyMap(), ""), HttpResponse(403, emptyMap(), "x"), HttpResponse(404, emptyMap(), "x"))) {
            val h = CoreHarness()
            val core = h.newCore()
            h.transport.batchResponse = { answer }
            core.track("a", emptyMap())
            val queued = core.queue.size
            core.flush()
            assertEquals("status ${answer.status}", queued, core.queue.size)
            assertTrue(core.nextAttemptAt > 0)
        }
    }

    @Test
    fun acceptedBatchWithRejectedEventsIsClearedAndNotRetried() {
        val body = fixture("batch-rejected.json")
        h.transport.batchResponse = { HttpResponse(200, emptyMap(), body) }
        core.track("a", emptyMap())
        core.track("b", emptyMap())
        core.flush()
        assertEquals("the whole batch leaves the queue", 0, core.queue.size)
        assertEquals(0L, core.nextAttemptAt)
        core.flush()
        assertEquals("nothing is resent", 1, h.transport.batches.size)
        assertEquals(listOf("e2: too_old (timestamp is more than 30 days old)"), Backoff.rejectedEvents(body))
        assertEquals(emptyList<String>(), Backoff.rejectedEvents("""{"data":{"accepted":2,"duplicates":0}}"""))
    }

    /** I1: a 401 on an identified batch keeps it until setUserToken, which sends it with the token. */
    @Test
    fun unauthorizedIdentifiedBatchWaitsForToken() {
        core.identify("u1", mapOf("plan" to "free"))
        core.track("after_login", emptyMap())
        val queued = core.queue.size
        h.transport.batchResponse = status(401)
        core.flush()
        assertEquals("the batch stays on disk", queued, core.queue.size)
        core.flush()
        assertEquals("no retry before setUserToken", 1, h.transport.batches.size)

        h.transport.batchResponse = { HttpResponse(200, emptyMap(), """{"data":{"accepted":1,"duplicates":0}}""") }
        core.setUserToken("tok1")
        assertEquals(2, h.transport.batches.size)
        val sent = h.transport.requests.last { it.method == "POST" }
        assertEquals("tok1", sent.headers["x-herald-user-token"])
        val events = h.transport.batches.last().getJSONArray("events")
        assertTrue((0 until events.length()).any { events.getJSONObject(it).getString("type") == "identify" })
        assertEquals(0, core.queue.size)
    }

    /** Fix round 2: a 401 for a wrong app key keeps every event (identified or anonymous) and stops sending. */
    @Test
    fun invalidAppKeyKeepsEventsAndStopsSending() {
        for (user in listOf(null, "u1")) {
            val h = CoreHarness()
            val core = h.newCore()
            if (user != null) core.identify(user, emptyMap()) else core.track("a", emptyMap())
            val queued = core.queue.size
            h.transport.batchResponse = { HttpResponse(401, emptyMap(), """{"error":"Invalid app key"}""") }
            core.flush()
            assertEquals("user ${user ?: "anonymous"}: nothing dropped", queued, core.queue.size)
            h.transport.batchResponse = { HttpResponse(200, emptyMap(), """{"data":{"accepted":1,"duplicates":0}}""") }
            core.setUserToken("tok1")
            core.flush()
            assertEquals("no more sends until the next launch", 1, h.transport.batches.size)
        }
    }

    @Test
    fun anonymousEventsStillFlushWhileAUserWaitsForToken() {
        core.identify("u1", emptyMap())
        h.transport.batchResponse = status(401)
        core.flush()
        val held = core.queue.size
        h.transport.batchResponse = { HttpResponse(200, emptyMap(), """{"data":{"accepted":1,"duplicates":0}}""") }
        core.reset()
        core.track("anon", emptyMap())
        core.flush()
        assertEquals(2, h.transport.batches.size)
        assertTrue(h.transport.batches.last().isNull("userId"))
        assertTrue("u1's events and its session_end stay queued", core.queue.size >= held)
        assertTrue(core.queue.peekBatch(1000).all { it.userId == "u1" })
    }

    /** I3: disabling sends one push unsubscribe for this device and hides cached cards until re-enabled. */
    @Test
    fun disableSendsPushUnsubscribeAndHidesCards() {
        core.identify("u1", emptyMap())
        core.setUserToken("tok1")
        core.setPushToken("fcm-token")
        core.flush()
        assertTrue(h.cards.value.isNotEmpty())
        val before = h.transport.batches.size

        core.setEnabled(false)
        assertEquals("one best-effort batch", before + 1, h.transport.batches.size)
        val request = h.transport.requests.last { it.method == "POST" }
        assertEquals("tok1", request.headers["x-herald-user-token"])
        val batch = h.transport.batches.last()
        assertEquals("u1", batch.getString("userId"))
        val event = batch.getJSONArray("events").getJSONObject(0)
        assertEquals(1, batch.getJSONArray("events").length())
        assertEquals("subscription", event.getString("type"))
        assertEquals("push", event.getString("channel"))
        assertEquals("unsubscribed", event.getString("state"))
        assertTrue("cards are hidden while disabled", h.cards.value.isEmpty())
        assertEquals("the unsubscribe is never queued", 0, core.queue.size)
        assertTrue(com.herald.sdk.internal.StateStore.isDisabled(h.dir))

        core.setEnabled(false)
        assertEquals("already disabled: nothing more", before + 1, h.transport.batches.size)

        core.setEnabled(true)
        assertTrue("cards come back on re-enable", h.cards.value.isNotEmpty())
        assertFalse(com.herald.sdk.internal.StateStore.isDisabled(h.dir))
    }

    /** Fix round 1: re-enabling with a stored token and notifications enabled undoes the unsubscribe. */
    @Test
    fun reEnableResendsPushTokenAndSubscribed() {
        core.identify("u1", emptyMap())
        core.setUserToken("tok1")
        core.setPushToken("fcm-token")
        core.flush()
        core.setEnabled(false)
        val before = h.transport.batches.size

        core.setEnabled(true)
        core.flush()
        assertEquals(before + 1, h.transport.batches.size)
        val events = h.transport.batches.last().getJSONArray("events").let { a -> (0 until a.length()).map(a::getJSONObject) }
        val token = events.indexOfFirst { it.getString("type") == "push_token" }
        val subscription = events.indexOfFirst { it.getString("type") == "subscription" }
        assertTrue("push_token first", token in 0 until subscription)
        assertEquals("fcm-token", events[token].getString("token"))
        assertEquals("push", events[subscription].getString("channel"))
        assertEquals("subscribed", events[subscription].getString("state"))

        core.setEnabled(true)
        assertEquals("already enabled: nothing re-sent", 0, core.queue.size)
    }

    @Test
    fun reEnableDoesNotRestorePushWithNotificationsOff() {
        val denied = CoreHarness()
        val core = denied.newCore(fixtureContext.copy(pushAuthorization = "denied"))
        core.setPushToken("fcm-token")
        core.flush()
        core.setEnabled(false)
        core.setEnabled(true)
        core.flush()
        val states = denied.transport.batches.flatMap { b ->
            val a = b.getJSONArray("events"); (0 until a.length()).map { a.getJSONObject(it).optString("state") }
        }
        assertFalse(states.contains("subscribed"))
    }

    @Test
    fun isEnabledFollowsCallsThenTheMarkerOnDisk() {
        val dir = h.dir
        try {
            Herald.enabledState = null
            assertTrue(Herald.isEnabled { dir })
            core.setEnabled(false)
            assertFalse("the marker on disk answers before any call", Herald.isEnabled { dir })
            Herald.enabledState = true
            assertTrue("the latest call wins", Herald.isEnabled { dir })
        } finally {
            Herald.enabledState = null
        }
    }

    @Test
    fun wipeDataSendsPushUnsubscribeUnderTheOldDeviceId() {
        core.setPushToken("fcm-token")
        core.flush()
        val oldDevice = core.deviceId
        core.wipeData()
        val batch = h.transport.batches.last()
        assertEquals(oldDevice, batch.getString("deviceId"))
        assertEquals("unsubscribed", batch.getJSONArray("events").getJSONObject(0).getString("state"))
        assertTrue(h.cards.value.isEmpty())
    }

    @Test
    fun aLostPushUnsubscribeIsRetriedAfterWipeUntilHeraldAnswers() {
        // SDK audit 2026-12-14 AND-2: a one-shot unsubscribe lost offline left the device subscribed for good.
        core.setPushToken("fcm-token")
        core.flush()
        val unsubscribes = { h.transport.batches.count { it.getJSONArray("events").getJSONObject(0).optString("state") == "unsubscribed" } }
        h.transport.batchResponse = { throw IOException("offline") }
        core.wipeData()
        assertEquals(1, unsubscribes())
        h.transport.batchResponse = status(503)
        val nextLaunch = h.newCore()
        nextLaunch.retryPushUnsubscribe()
        assertEquals(2, unsubscribes())
        h.transport.batchResponse = status(200)
        nextLaunch.flush() // a flush tick retries even while the SDK is off
        assertEquals(3, unsubscribes())
        nextLaunch.retryPushUnsubscribe()
        h.newCore().retryPushUnsubscribe()
        assertEquals("accepted: never sent again", 3, unsubscribes())
    }

    @Test
    fun aRefusedPushUnsubscribeIsDroppedAndReEnablingCancelsAPendingOne() {
        core.setPushToken("fcm-token")
        core.flush()
        val unsubscribes = { h.transport.batches.count { it.getJSONArray("events").getJSONObject(0).optString("state") == "unsubscribed" } }
        h.transport.batchResponse = status(400)
        core.setEnabled(false)
        h.transport.batchResponse = status(200)
        core.retryPushUnsubscribe()
        assertEquals("a 4xx is final", 1, unsubscribes())

        core.setEnabled(true)
        h.transport.batchResponse = { throw IOException("offline") }
        core.setEnabled(false)
        core.setEnabled(true) // its re-subscribe would be undone by the late unsubscribe
        h.transport.batchResponse = status(200)
        core.retryPushUnsubscribe()
        assertEquals(2, unsubscribes())
    }

    @Test
    fun anOldDevicesUnsubscribeSurvivesWipeAndReEnableOffline() {
        // PR #380 review M1: wipeData() then setEnabled(true) deleted the old device's unsent unsubscribe.
        val queued = mutableListOf<() -> Unit>()
        val drain = { while (queued.isNotEmpty()) queued.removeAt(0)() }
        val c = h.newCore(background = { queued += it })
        c.setPushToken("fcm-token")
        c.flush()
        drain()
        val oldDevice = c.deviceId
        val unsubscribes = { h.transport.batches.filter { it.getJSONArray("events").getJSONObject(0).optString("state") == "unsubscribed" } }
        h.transport.batchResponse = { throw IOException("offline") }
        c.wipeData() // the unsubscribe is now in flight
        c.setEnabled(true) // a new device id
        drain()
        assertNotEquals(oldDevice, c.deviceId)
        h.transport.batchResponse = status(200)
        c.retryPushUnsubscribe()
        drain()
        assertEquals(2, unsubscribes().size)
        assertEquals(oldDevice, unsubscribes().last().getString("deviceId"))
        c.retryPushUnsubscribe()
        drain()
        assertEquals("accepted: never sent again", 2, unsubscribes().size)
    }

    @Test
    fun aNewerUnsubscribeWrittenInFlightIsSentRightAfter() {
        // PR #380 review S7: off, on, off within one request waited for the next launch or foreground tick.
        val queued = mutableListOf<() -> Unit>()
        val c = h.newCore(background = { queued += it })
        c.setPushToken("fcm-token")
        c.flush()
        while (queued.isNotEmpty()) queued.removeAt(0)()
        c.setEnabled(false) // first unsubscribe in flight
        c.setEnabled(true)
        c.setEnabled(false) // a newer one, written while the first is in flight
        while (queued.isNotEmpty()) queued.removeAt(0)()
        val unsubscribes = h.transport.batches.count { it.getJSONArray("events").getJSONObject(0).optString("state") == "unsubscribed" }
        assertEquals(2, unsubscribes)
        assertFalse(java.io.File(h.dir, "herald_push_unsubscribe.json").exists())
    }

    @Test
    fun dropsASingleOversizeEventLocallyWithoutSending() {
        core.track("big", mapOf("blob" to "x".repeat(520 * 1024)))
        core.flush()
        assertTrue(h.transport.requests.none { "big" in (it.body ?: "") })
        assertEquals(0, core.queue.size)
    }

    @Test
    fun dropsAnEventOver32KBBeforeQueueingAndCountsIt() {
        core.track("small", emptyMap())
        core.track("big", mapOf("blob" to "x".repeat(33 * 1024)))
        assertEquals("session_start + small; big never queued", 2, core.queue.size)
        assertEquals(1, core.queue.dropped)
        core.flush()
        assertEquals(1, h.transport.batches.first().getInt("dropped"))
    }

    @Test
    fun retries429WithRetryAfterAndKeepsEvents() {
        h.transport.batchResponse = status(429, mapOf("Retry-After" to "30"))
        core.track("a", emptyMap())
        core.flush()
        assertEquals(2, core.queue.size) // session_start + track
        assertEquals(FIXTURE_NOW + 30_000, core.nextAttemptAt)

        core.flush() // still backing off: no request
        assertEquals(1, h.transport.batches.size)

        h.clock.advance(30_000)
        h.transport.batchResponse = status(200)
        core.flush()
        assertEquals(0, core.queue.size)
        assertEquals(2, h.transport.batches.size)
        assertEquals(
            h.transport.batches[0].getJSONArray("events").getJSONObject(1).getString("id"),
            h.transport.batches[1].getJSONArray("events").getJSONObject(1).getString("id"),
        )
    }

    @Test
    fun serverErrorsAndNetworkFailuresBackOffExponentially() {
        h.transport.batchResponse = status(503)
        core.track("a", emptyMap())
        core.flush()
        val first = core.nextAttemptAt - h.clock.now
        assertTrue(first in 500..1_000)
        h.clock.advance(first)
        h.transport.batchResponse = { throw IOException("offline") }
        core.flush()
        val second = core.nextAttemptAt - h.clock.now
        assertTrue(second in 1_000..2_000)
        assertEquals(2, core.queue.size)
    }

    @Test
    fun queueSurvivesRestartWithoutDuplicates() {
        h.transport.batchResponse = { throw IOException("offline") }
        core.track("a", emptyMap())
        core.flush()
        val restarted = h.newCore()
        assertEquals(2, restarted.queue.size)
        assertEquals(core.deviceId, restarted.deviceId)
        h.transport.batchResponse = status(200)
        restarted.flush()
        assertEquals(0, restarted.queue.size)
        val ids = h.transport.batches.last().getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
        assertEquals(ids.toSet().size, ids.size)
    }

    @Test
    fun droppedCountIsSentThenCleared() {
        h.transport.batchResponse = { throw IOException("offline") }
        repeat(1005) { core.screen("s$it", emptyMap()) }
        assertEquals(1000, core.queue.size)
        assertEquals(6, core.queue.dropped) // session_start + 5 oldest screens
        h.clock.advance(10 * 60_000)
        h.transport.batchResponse = status(200)
        core.flush()
        assertEquals(6, h.transport.batches.last { it.getInt("dropped") > 0 }.getInt("dropped"))
        assertEquals(0, core.queue.dropped)
        assertEquals(0, core.queue.size)
        assertTrue(h.transport.batches.all { it.getJSONArray("events").length() <= 100 })
    }

    @Test
    fun flushesAutomaticallyAtFlushAt() {
        repeat(19) { core.screen("s$it", emptyMap()) } // + session_start = 20
        assertEquals(1, h.transport.batches.size)
        assertEquals(20, h.transport.batches[0].getJSONArray("events").length())
    }

    @Test
    fun resetClearsUserStateAndNextBatchHasNoPreviousUser() {
        core.identify("u_1", emptyMap())
        core.setUserToken("tok_1")
        assertEquals(3, h.cards.value.size)
        core.track("before", emptyMap())
        core.reset()

        assertNull(core.userId)
        assertTrue(h.cards.value.isEmpty())
        assertTrue(core.engine.messages.isEmpty())

        core.track("after", emptyMap())
        core.flush()
        val (old, fresh) = h.transport.batches
        assertEquals("u_1", old.getString("userId"))
        assertEquals("tok_1", h.transport.requests.filter { it.method == "POST" }[0].headers["x-herald-user-token"])
        assertEquals(org.json.JSONObject.NULL, fresh.get("userId"))
        assertNull(h.transport.requests.filter { it.method == "POST" }[1].headers["x-herald-user-token"])
        val freshEvents = fresh.getJSONArray("events")
        assertEquals("after", freshEvents.getJSONObject(freshEvents.length() - 1).getString("name"))

        // A restart does not bring the old user back.
        val restarted = h.newCore()
        assertNull(restarted.userId)
        assertTrue(h.cards.value.isEmpty())
    }

    @Test
    fun identifyingAnotherUserDropsPreviousUsersMessages() {
        core.identify("u_1", emptyMap())
        core.logCardDismissal("msg_1")
        h.transport.messagesResponse = { HttpResponse(200, emptyMap(), fixture("messages-empty.json")) }
        core.identify("u_2", emptyMap())
        assertTrue(h.cards.value.isEmpty())
        assertNull(h.transport.gets.last().headers["If-None-Match"])
        assertTrue(h.transport.gets.last().url.contains("userId=u_2"))
    }

    @Test
    fun messageSyncUsesEtagAnd304KeepsCache() {
        core.identify("u_1", emptyMap())
        assertNull(h.transport.gets[0].headers["If-None-Match"])
        h.transport.messagesResponse = { HttpResponse(304, emptyMap(), "") }
        core.syncMessages()
        assertEquals("\"v1\"", h.transport.gets[1].headers["If-None-Match"])
        assertEquals(listOf("msg_1", "msg_3", "msg_4"), h.cards.value.map { it.id })

        // Cached messages load offline after a restart.
        h.cards.value = emptyList()
        val restarted = h.newCore()
        assertEquals(3, h.cards.value.size)
        assertEquals(3, restarted.engine.messages.size)
    }

    @Test
    fun setUserTokenAfterIdentifySyncsWithTheToken() {
        core.identify("u_1", emptyMap())
        assertNull(h.transport.gets.last().headers["x-herald-user-token"])
        core.setUserToken("tok_1")
        assertEquals("tok_1", h.transport.gets.last().headers["x-herald-user-token"])
        val gets = h.transport.gets.size
        core.setUserToken("tok_1") // unchanged: no extra request
        assertEquals(gets, h.transport.gets.size)
    }

    @Test
    fun anonymousUsersSyncWithoutUserId() {
        core.syncMessages()
        val get = h.transport.gets.single()
        assertEquals("https://herald.test/api/v1/sdk/messages?deviceId=${core.deviceId}", get.url)
        assertNull(get.headers["x-herald-user-token"])
    }

    @Test
    fun videoInteractionsAreLoggedAsInteractionEvents() {
        core.identify("u_1", emptyMap())
        val card = h.cards.value.first()
        core.logCardVideo(card.id, completed = false)
        core.logCardVideo(card.id, completed = true)
        core.flush()
        val interactions = h.transport.batches.flatMap { b -> b.getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it) } } }
            .filter { it.getString("type") == "interaction" }
        assertEquals(listOf("video_play", "video_complete"), interactions.map { it.getString("action") })
        assertTrue(interactions.all { it.getString("decisionId") == "dec_1" && it.getString("kind") == "content_card" && it.getString("messageId") == card.id })
    }

    @Test
    fun cardInteractionsCarryDecisionIdAndDismissalSticks() {
        core.identify("u_1", emptyMap())
        val card = h.cards.value.first()
        core.logCardImpression(card.id)
        core.logCardImpression(card.id) // once per session
        core.logCardClick(card.id)
        core.logCardDismissal(card.id)
        assertFalse(h.cards.value.any { it.id == card.id })

        core.syncMessages() // server still returns it: stays hidden
        assertFalse(h.cards.value.any { it.id == card.id })

        core.flush()
        val interactions = h.transport.batches.flatMap { b -> b.getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it) } } }
            .filter { it.getString("type") == "interaction" }
        assertEquals(listOf("impression", "click", "dismiss"), interactions.map { it.getString("action") })
        assertTrue(interactions.all { it.getString("decisionId") == "dec_1" && it.getString("kind") == "content_card" })
    }

    @Test
    fun sessionTimesOutAfterBackgroundGap() {
        core.onForeground()
        val firstSession = core.queue.peekBatch(100).first().event.getString("sessionId")
        core.onBackground()
        h.clock.advance(29 * 60_000)
        core.onForeground()
        core.track("same", emptyMap())
        core.onBackground()
        h.clock.advance(31 * 60_000)
        core.onForeground()
        val events = h.transport.batches.flatMap { b -> b.getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it) } } } +
            core.queue.peekBatch(100).map { it.event }
        assertEquals(listOf("session_start", "track", "session_end", "session_start"), events.map { it.getString("type") })
        assertEquals(firstSession, events[1].getString("sessionId"))
        assertEquals(29 * 60L, events[2].getLong("durationSeconds"))
        assertNotEquals(firstSession, events[3].getString("sessionId"))
    }

    @Test
    fun disabledSdkCollectsAndSendsNothing() {
        core.setEnabled(false)
        core.track("a", emptyMap())
        core.flush()
        assertEquals(0, core.queue.size)
        assertTrue(h.transport.requests.isEmpty())
    }

    @Test
    fun wipeDataDeletesEverythingAndDisablesUntilReEnabled() {
        h.transport.batchResponse = { throw IOException("offline") }
        core.setPushToken("fcm_tok")
        core.identify("u_1", emptyMap())
        val oldDevice = core.deviceId
        core.wipeData()
        assertEquals(0, core.queue.size)
        assertNull(core.userId)
        assertFalse(core.enabled)
        // Nothing is collected or stored while disabled, even across a restart.
        core.onForeground()
        core.track("after_wipe", emptyMap())
        core.setPushToken("fcm_tok_2") // HeraldMessagingService syncs the token on every launch
        core.identify("u_2", emptyMap())
        core.setUserToken("tok_2")
        core.setAttributes(mapOf("plan" to "pro"))
        core.onPushOpened("msg_1", "dec_1")
        core.reset()
        core.onBackground()
        core.flush()
        assertEquals(0, core.queue.size)
        assertNull(core.userId)
        assertFalse(java.io.File(h.dir, "herald_state.json").exists())
        assertFalse(java.io.File(h.dir, "herald_queue.json").exists())
        val restarted = h.newCore()
        assertFalse(restarted.enabled)
        assertFalse(java.io.File(h.dir, "herald_state.json").exists())

        restarted.setEnabled(true)
        assertNotEquals(oldDevice, restarted.deviceId)
        val reloaded = h.newCore()
        assertEquals(restarted.deviceId, reloaded.deviceId)
        assertNull(reloaded.userId) // nothing from the disabled period carried over
        restarted.track("back", emptyMap())
        val events = restarted.queue.peekBatch(100)
        assertEquals(listOf("session_start", "track"), events.map { it.event.getString("type") })
        assertTrue(events.all { it.userId == null })
        assertFalse(events.any { it.event.getString("type") == "push_token" })
    }

    @Test
    fun identifyResendsStoredPushToken() {
        h.transport.batchResponse = { throw IOException("offline") }
        core.setPushToken("fcm_tok")
        core.identify("u_1", emptyMap()) // anonymous -> identified
        core.identify("u_1", emptyMap()) // same user: no re-send
        core.identify("u_2", emptyMap()) // user switch
        val tokens = generateSequence { core.queue.peekBatch(100).takeIf { it.isNotEmpty() } }
            .flatMap { batch -> core.queue.remove(batch, 0); batch }
            .filter { it.event.getString("type") == "push_token" }
            .toList()
        assertEquals(listOf(null, "u_1", "u_2"), tokens.map { it.userId })
        assertTrue(tokens.all { it.event.getString("token") == "fcm_tok" })
    }

    @Test
    fun pushTokenPrecedesPushSubscriptionInABatch() {
        core.setSubscription(SubscriptionChannel.EMAIL, SubscriptionState.SUBSCRIBED)
        core.setSubscription(SubscriptionChannel.PUSH, SubscriptionState.OPTED_IN)
        core.track("between", emptyMap())
        core.setPushToken("fcm_tok")
        core.flush()
        val events = h.transport.batches.single().getJSONArray("events")
        val types = (0 until events.length()).map { events.getJSONObject(it).let { e -> e.getString("type") + ":" + e.optString("channel") } }
        // The push opt-in waits for the token (as on iOS); the email one does not.
        assertEquals(listOf("session_start:", "subscription:email", "track:", "push_token:", "subscription:push"), types)
    }

    @Test
    fun tokenSetAfterIdentifyCoversEarlierEventsOfThatUser() {
        core.identify("u_1", emptyMap())
        core.track("before_token", emptyMap())
        core.setUserToken("tok_1")
        core.identify("u_2", emptyMap()) // switch before any flush
        core.flush()
        val post = h.transport.requests.first { it.method == "POST" }
        assertEquals("u_1", JSONObject(post.body!!).getString("userId"))
        assertEquals("tok_1", post.headers["x-herald-user-token"])
    }

    @Test
    fun disabledFlagSurvivesCorruptStateFile() {
        core.setEnabled(false)
        java.io.File(h.dir, "herald_state.json").writeText("{corrupt")
        assertFalse(h.newCore().enabled)
    }

    // Audit K1-04: the message cache has its own file, so a state save (impression, dismissal, activity) never
    // rewrites it; state from older SDKs with the body inline is moved there once.
    @Test
    fun messageCacheLivesOutsideTheStateFile() {
        core.identify("u_1", emptyMap())
        val stateFile = java.io.File(h.dir, "herald_state.json")
        assertFalse(JSONObject(stateFile.readText()).has("messagesBody"))
        val body = java.io.File(h.dir, "herald_messages.json").readText()
        h.cards.value = emptyList()
        h.newCore()
        assertTrue(h.cards.value.isNotEmpty())

        java.io.File(h.dir, "herald_messages.json").delete()
        stateFile.writeText(JSONObject(stateFile.readText()).put("messagesBody", body).toString())
        h.cards.value = emptyList()
        h.newCore().track("x", emptyMap())
        assertTrue(h.cards.value.isNotEmpty())
        assertEquals(body, java.io.File(h.dir, "herald_messages.json").readText())
        assertFalse(JSONObject(stateFile.readText()).has("messagesBody"))
    }

    // Audit K1-01: requests run off the SDK thread. While the session's message sync and a batch are in flight,
    // every call is recorded and on disk at once, the session's first event included.
    @Test
    fun callsReachDiskWhileRequestsAreInFlight() {
        val inFlight = ArrayDeque<() -> Unit>()
        val hh = CoreHarness(options = HeraldOptions(trackLifecycleEvents = false, flushAt = 2))
        val c = hh.newCore(background = { inFlight.addLast(it) })
        val onDisk = { com.herald.sdk.internal.EventQueue(java.io.File(hh.dir, "herald_queue.json")).size }
        c.track("workout_completed", emptyMap()) // session_start (sync waits), the event, flushAt reached
        c.track("during_flush", emptyMap())
        assertEquals(3, onDisk())
        assertTrue(hh.transport.requests.isEmpty())
        assertEquals(2, inFlight.size) // the sync and one batch; another flush waits for the batch
        c.flush()
        assertEquals(2, inFlight.size)
        while (inFlight.isNotEmpty()) inFlight.removeFirst()()
        assertEquals(0, c.queue.size)
        assertEquals(2, hh.transport.batches.size)
        assertEquals(1, hh.transport.gets.size)
    }

    // Audit K1-10: a refused (4xx) batch is dropped whole, but its `dropped` count waits for the next accepted batch.
    @Test
    fun refusedBatchKeepsTheDroppedCount() {
        core.track("a", emptyMap())
        core.queue.countDropped()
        h.transport.batchResponse = status(400)
        core.flush()
        assertEquals(0, core.queue.size)
        assertEquals(1, core.queue.dropped)
    }

    // Audit K1-08: setUserToken is kept while the SDK is off, and "" means no token (as on iOS).
    @Test
    fun userTokenSetWhileDisabledIsUsedOnceEnabled() {
        core.setEnabled(false)
        core.setUserToken("tok_1")
        core.setEnabled(true)
        core.identify("u_1", emptyMap())
        core.flush()
        assertEquals("tok_1", h.transport.requests.last { it.method == "POST" }.headers["x-herald-user-token"])

        core.setUserToken("")
        core.track("b", emptyMap())
        core.flush()
        assertFalse(h.transport.requests.last { it.method == "POST" }.headers.containsKey("x-herald-user-token"))
    }
}
