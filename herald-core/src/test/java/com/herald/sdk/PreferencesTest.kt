package com.herald.sdk

import com.herald.sdk.internal.HttpResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PreferencesTest {
    private val h = CoreHarness()
    private val core = h.newCore()

    /** The core answers through a callback; the harness runs the request inline. */
    private fun call(change: HeraldPreferences.OptOut? = null, enabled: Boolean = false): Result<String> {
        var result: Result<String>? = null
        core.preferences(change, enabled) { result = it }
        return result!!
    }

    @Test
    fun needsAUser() {
        assertTrue(call().exceptionOrNull() is HeraldPreferencesException.NotIdentified)
    }

    @Test
    fun getsAndSetsTheSignedInPersonsPreferences() {
        val body = """{"data":{"categories":[{"key":"promotions","name":"Deals","description":null}],"channels":["push","email"],"optOuts":[{"category":"promotions","channel":"*"}]}}"""
        h.transport.messagesResponse = { HttpResponse(200, emptyMap(), body) }
        core.identify("u_1", emptyMap())

        val prefs = HeraldPreferences.parse(call().getOrThrow())
        assertEquals(listOf(HeraldPreferences.Category("promotions", "Deals", null)), prefs.categories)
        assertEquals(listOf("push", "email"), prefs.channels)
        assertFalse(prefs.isEnabled("promotions", "push"))
        assertTrue(prefs.isEnabled("engagement", "push"))
        val get = h.transport.requests.last()
        assertEquals("GET", get.method)
        assertEquals("https://herald.test/api/v1/sdk/preferences?userId=u_1", get.url)
        assertEquals("pk_test", get.headers["x-herald-app-key"])

        call(HeraldPreferences.OptOut("promotions", "push"), enabled = true).getOrThrow()
        val put = h.transport.requests.last()
        assertEquals("PUT", put.method)
        val sent = JSONObject(put.body!!)
        assertEquals("u_1", sent.getString("userId"))
        val item = sent.getJSONArray("preferences").getJSONObject(0)
        assertEquals(listOf("promotions", "push", true), listOf(item.getString("category"), item.getString("channel"), item.getBoolean("enabled")))

        h.transport.messagesResponse = { HttpResponse(400, emptyMap(), """{"error":"Unknown channel: fax"}""") }
        assertEquals(400, (call(HeraldPreferences.OptOut("promotions", "fax")).exceptionOrNull() as HeraldPreferencesException.Http).status)
    }

    @Test
    fun errorsAreOnlyPreferencesExceptions() {
        // SDK audit 2026-12-14 AND-4: offline and malformed answers escaped the documented exception type.
        core.identify("u_1", emptyMap())
        h.transport.messagesResponse = { throw IOException("offline") }
        val offline = call().exceptionOrNull()
        assertTrue(offline is HeraldPreferencesException.Network)
        assertTrue(offline!!.cause is IOException)
        core.setEnabled(false)
        val before = h.transport.requests.size
        assertTrue(call().exceptionOrNull() is HeraldPreferencesException.NotConfigured)
        assertEquals("nothing is sent while the SDK is off", before, h.transport.requests.size)
    }

    @Test
    fun aMalformedAnswerIsInvalid() {
        listOf("<html>", "{}", """{"data":{"categories":[{"key":"k"}],"channels":[],"optOuts":[]}}""").forEach { body ->
            try {
                HeraldPreferences.parse(body)
                throw AssertionError("expected Invalid for $body")
            } catch (e: HeraldPreferencesException.Invalid) {
                // expected
            }
        }
    }
}
