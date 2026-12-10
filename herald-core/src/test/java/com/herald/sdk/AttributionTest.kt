package com.herald.sdk

import com.herald.sdk.internal.HttpResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Install attribution to Adivo (`adivoKey` + `adivoURL`). Same cases as iOS `AttributionTests`. */
class AttributionTest {
    private val referrer = "utm_source=google&utm_medium=cpc&gclid=TeSter-123"
    private val configured = HeraldOptions(trackLifecycleEvents = false, adivoKey = "ak_pub_test", adivoURL = "https://adivo.test/")
    private val h = CoreHarness(options = configured)

    private fun core(referrer: String? = this.referrer) = h.newCore(installReferrer = { referrer })
    private fun body(i: Int) = JSONObject(h.transport.attributions[i].body!!)

    @Test
    fun notConfiguredSendsNothingAndNeverReadsTheReferrer() {
        var read = false
        val plain = CoreHarness()
        val c = plain.newCore(installReferrer = { read = true; referrer })
        c.sendAttribution()
        c.identify("u1", emptyMap())
        assertTrue(plain.transport.attributions.isEmpty())
        val keyOnly = CoreHarness(options = HeraldOptions(adivoKey = "ak_pub_test")) // no adivoURL
        keyOnly.newCore(installReferrer = { read = true; referrer }).sendAttribution()
        assertTrue(keyOnly.transport.attributions.isEmpty())
        assertFalse(read)
    }

    @Test
    fun bodyMatchesTheSharedFixture() {
        val c = core()
        c.identify("user_123", emptyMap())
        c.sendAttribution()
        val request = h.transport.attributions.single()
        assertEquals("https://adivo.test/v1/attribution", request.url)
        assertEquals("POST", request.method)
        assertEquals("Bearer ak_pub_test", request.headers["Authorization"])
        val expected = JSONObject(fixture("attribution.json")).getJSONObject("android").put("deviceId", c.deviceId)
        assertEquals(expected.toMap(), body(0).toMap())
    }

    @Test
    fun consentDefaultsToFalseAndFollowsTheSetter() {
        core().sendAttribution()
        assertEquals(false, body(0).getBoolean("trackingConsent"))
        val h2 = CoreHarness(options = configured)
        val c2 = h2.newCore(installReferrer = { referrer })
        c2.setAdTrackingConsent(true)
        c2.sendAttribution()
        assertEquals(true, JSONObject(h2.transport.attributions.single().body!!).getBoolean("trackingConsent"))
    }

    @Test
    fun sentOncePerInstall() {
        core().sendAttribution()
        core().sendAttribution() // next launch
        assertEquals(1, h.transport.attributions.size)
        assertFalse(body(0).has("userId"))
    }

    @Test
    fun noReferrerMeansNoRequest() {
        core(referrer = null).sendAttribution()
        assertTrue(h.transport.attributions.isEmpty())
        core().sendAttribution() // a later launch with the library
        assertEquals(1, h.transport.attributions.size)
    }

    @Test
    fun clientErrorGivesUp() {
        h.transport.attributionResponse = { HttpResponse(401, emptyMap(), "") }
        core().sendAttribution()
        h.transport.attributionResponse = { HttpResponse(201, emptyMap(), "") }
        core().sendAttribution()
        assertEquals(1, h.transport.attributions.size)
    }

    @Test
    fun rateLimitServerErrorAndNetworkRetryNextLaunchForSevenDays() {
        h.transport.attributionResponse = { HttpResponse(429, emptyMap(), "") }
        core().sendAttribution()
        h.transport.attributionResponse = { HttpResponse(503, emptyMap(), "") }
        h.clock.advance(86_400_000)
        core().sendAttribution()
        h.transport.attributionResponse = { throw IOException("offline") }
        h.clock.advance(86_400_000)
        core().sendAttribution()
        assertEquals(3, h.transport.attributions.size)
        h.clock.advance(5 * 86_400_000L + 1) // over 7 days since the first request
        h.transport.attributionResponse = { HttpResponse(201, emptyMap(), "") }
        core().sendAttribution()
        core().sendAttribution()
        assertEquals(3, h.transport.attributions.size)
    }

    @Test
    fun identifyResendsOnceWithTheUserId() {
        val c = core()
        c.sendAttribution()
        c.identify("u1", emptyMap())
        c.identify("u1", emptyMap())
        c.identify("u2", emptyMap())
        core().sendAttribution() // next launch
        assertEquals(2, h.transport.attributions.size)
        assertEquals("u1", body(1).getString("userId"))
        assertEquals(body(0).getString("deviceId"), body(1).getString("deviceId"))
        assertEquals(referrer, body(1).getString("installReferrer"))
    }

    @Test
    fun noResendWhenTheSentRequestHadTheUser() {
        val c = core()
        c.identify("u1", emptyMap())
        c.sendAttribution()
        c.identify("u1", emptyMap())
        assertEquals(1, h.transport.attributions.size)
    }

    @Test
    fun failedResendRetriesAtTheNextLaunch() {
        val c = core()
        c.sendAttribution()
        h.transport.attributionResponse = { HttpResponse(500, emptyMap(), "") }
        c.identify("u1", emptyMap())
        h.transport.attributionResponse = { HttpResponse(201, emptyMap(), "") }
        core().sendAttribution()
        core().sendAttribution()
        assertEquals(3, h.transport.attributions.size)
        assertEquals("u1", body(2).getString("userId"))
    }

    @Test
    fun disabledSdkSendsNothing() {
        val c = core()
        c.setEnabled(false)
        c.sendAttribution()
        assertTrue(h.transport.attributions.isEmpty())
    }

    private fun JSONObject.toMap(): Map<String, Any?> = keys().asSequence().associateWith { get(it) }
}
