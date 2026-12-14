package com.herald.geofence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HeraldGeofenceTest {
    private val store = GeofenceItem("g1", "Store 12", 40.7, -74.0, 200f)

    @Test
    fun parsesTheServerBodyAndTheCachedCopy() {
        val body = """{"data":{"enabled":true,"geofences":[{"id":"g1","name":"Store 12","latitude":40.7,"longitude":-74,"radiusMeters":200}]}}"""
        val list = GeofenceList.parse(body)
        assertEquals(GeofenceList(true, listOf(store)), list)
        assertEquals(false, GeofenceList.parse("""{"data":{"enabled":false,"geofences":[]}}""")?.enabled)
        assertNull(GeofenceList.parse("nope"))
    }

    @Test
    fun cacheInstancesShareOneLock() {
        // PR #380 review S2: each broadcast thread made its own cache, so concurrent updates dropped times.
        val file = File(Files.createTempDirectory("geo").toFile(), "herald/herald_geofences.json")
        val threads = (0 until 4).map { t ->
            Thread { repeat(50) { i -> GeofenceCache(file).update("pk_a") { it.put("k$t-$i", 1) } } }
        }
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
        assertEquals(201, GeofenceCache(file).read("pk_a").length()) // 200 keys + appKey
    }

    @Test
    fun theCacheIsKeptPerAppKeyAndDeletedOnForget() {
        val file = File(Files.createTempDirectory("geo").toFile(), "herald/herald_geofences.json")
        val cache = GeofenceCache(file)
        cache.update("pk_a") { it.put("etag", "\"e1\"").put("lastEvents", org.json.JSONObject().put("g1:\$geofence_enter", 5L)) }
        assertEquals("\"e1\"", cache.read("pk_a").getString("etag"))
        assertEquals(5L, cache.read("pk_a").getJSONObject("lastEvents").getLong("g1:\$geofence_enter"))
        // Another app key starts empty, so one key's list and history never leak into another's.
        assertFalse(cache.read("pk_b").has("etag"))
        cache.delete()
        assertFalse(file.exists())
        assertFalse(cache.read("pk_a").has("lastEvents"))
    }

    @Test
    fun rateLimitsEachTransitionForFiveMinutes() {
        val t = 1_000_000L
        val last = mapOf("g1:\$geofence_enter" to t)
        assertFalse(GeofenceRateLimit.allows("g1:\$geofence_enter", t + 299_000, last))
        assertTrue(GeofenceRateLimit.allows("g1:\$geofence_enter", t + 300_000, last))
        assertTrue(GeofenceRateLimit.allows("g1:\$geofence_exit", t, last))
        assertTrue(GeofenceRateLimit.allows("g2:\$geofence_enter", t, last))
    }
}
