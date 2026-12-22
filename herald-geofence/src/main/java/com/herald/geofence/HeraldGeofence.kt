@file:JvmName("HeraldGeofence")

package com.herald.geofence

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.herald.sdk.Herald
import com.herald.sdk.HeraldModuleApi
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Starts monitoring the app's geofences (Settings > Geofences in the console). Crossing one sends a `track` event
 * `$geofence_enter` or `$geofence_exit` with `geofence_id` and `geofence_name`.
 *
 * Call it at every launch, after [Herald.configure], once the app holds ACCESS_FINE_LOCATION and (Android 10+)
 * ACCESS_BACKGROUND_LOCATION. The SDK never asks for them and reads no location before this call. It downloads the
 * app's whole geofence list (no location is sent to choose regions) and registers all of them with Play Services:
 * an app has at most 100, which is Android's limit. Without the permissions it does nothing. The console's
 * "Geofences" SDK setting can turn monitoring off for every device.
 */
fun Herald.enableGeofences() = GeofenceMonitor.enable()

/** Stops monitoring Herald's geofences until [enableGeofences] is called again. */
fun Herald.disableGeofences() = GeofenceMonitor.disable()

internal data class GeofenceItem(val id: String, val name: String, val latitude: Double, val longitude: Double, val radiusMeters: Float)

/** The `data` of a `GET /api/v1/sdk/geofences` 200: the list, and whether the app's "Geofences" SDK setting is on. */
internal data class GeofenceList(val enabled: Boolean, val geofences: List<GeofenceItem>) {
    companion object {
        /** A 200 body `{ "data": { … } }` (cached as received); null when unreadable. */
        fun parse(body: String): GeofenceList? = runCatching {
            val data = JSONObject(body).getJSONObject("data")
            val items = data.getJSONArray("geofences")
            GeofenceList(
                data.getBoolean("enabled"),
                (0 until items.length()).map { i ->
                    val g = items.getJSONObject(i)
                    GeofenceItem(g.getString("id"), g.getString("name"), g.getDouble("latitude"), g.getDouble("longitude"), g.getDouble("radiusMeters").toFloat())
                },
            )
        }.getOrNull()
    }
}

/**
 * What the module keeps on the device, `{ appKey, etag, body, lastEvents }`: the last list as received (for offline
 * launches) and the rate limit's times. It lives in `noBackupFilesDir/herald` with the core's files, so Auto Backup
 * never copies the crossing history.
 */
internal class GeofenceCache(private val file: File) {
    /** The stored record for [appKey]; a record for another key counts as none. */
    fun read(appKey: String): JSONObject = synchronized(LOCK) {
        runCatching { JSONObject(file.readText()) }.getOrNull()
            ?.takeIf { it.optString("appKey") == appKey } ?: JSONObject().put("appKey", appKey)
    }

    fun update(appKey: String, change: (JSONObject) -> Unit) = synchronized(LOCK) {
        val json = read(appKey).also(change)
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json.toString())
        }.onFailure { Log.e("HeraldGeofence", "Could not save the geofence cache", it) }
    }

    fun delete() = synchronized(LOCK) {
        file.delete()
    }

    companion object {
        /** Process-wide: [of] makes a new instance per call, and each broadcast runs on its own thread. */
        val LOCK = Any()

        fun of(context: Context) = GeofenceCache(File(context.noBackupFilesDir, "herald/herald_geofences.json"))
    }
}

/** One event per geofence per transition per 5 minutes on the device. */
internal object GeofenceRateLimit {
    const val INTERVAL_MS = 5 * 60 * 1000L

    fun allows(key: String, now: Long, last: Map<String, Long>): Boolean = last[key]?.let { now - it >= INTERVAL_MS } ?: true
}

internal object GeofenceMonitor {
    const val PREFIX = "herald:"

    /** Play Services monitors at most 100 geofences per app; the console allows 100 per app. */
    const val LIMIT = 100
    private const val TAG = "HeraldGeofence"

    @OptIn(HeraldModuleApi::class)
    fun enable() {
        val config = Herald.moduleConfig
        if (config == null) {
            Log.e(TAG, "enableGeofences: call Herald.configure first")
            return
        }
        val context = config.context
        if (!Herald.isEnabled(context)) return forget(context)
        if (!hasPermission(context)) {
            Log.w(TAG, "enableGeofences: needs fine and background location permission, which the app must request")
            return
        }
        val cache = GeofenceCache.of(context)
        val stored = cache.read(config.appKey)
        stored.optString("body").takeIf { it.isNotEmpty() }?.let(GeofenceList::parse)?.let { apply(context, it) }
        thread(isDaemon = true, name = "herald-geofence") {
            // A network error or any status but 200 keeps the cached list.
            val connection = runCatching { URL("${config.endpoint}/api/v1/sdk/geofences").openConnection() as HttpURLConnection }.getOrNull()
                ?: return@thread
            try {
                connection.setRequestProperty("x-herald-app-key", config.appKey)
                stored.optString("etag").takeIf { it.isNotEmpty() }?.let { connection.setRequestProperty("If-None-Match", it) }
                connection.connectTimeout = 15_000
                connection.readTimeout = 15_000
                if (connection.responseCode != 200) return@thread
                val body = connection.inputStream.bufferedReader().readText()
                val list = GeofenceList.parse(body) ?: return@thread
                cache.update(config.appKey) { it.put("etag", connection.getHeaderField("ETag")).put("body", body) }
                apply(context, list)
            } catch (e: Exception) {
                Log.i(TAG, "Geofence fetch failed (${e.javaClass.simpleName}); keeping the cached list")
            } finally {
                connection.disconnect()
            }
        }
    }

    @OptIn(HeraldModuleApi::class)
    fun disable() {
        Herald.moduleConfig?.context?.let(::removeAll)
    }

    private fun removeAll(context: Context) {
        LocationServices.getGeofencingClient(context).removeGeofences(pendingIntent(context))
    }

    /** The SDK is off (`setEnabled(false)` / `wipeData()`): stop watching and delete what the module stored. */
    private fun forget(context: Context) {
        removeAll(context)
        GeofenceCache.of(context).delete()
    }

    private fun hasPermission(context: Context): Boolean {
        val granted = { p: String -> context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED }
        return granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
    }

    /** Replaces Herald's registered geofences with the list (none while the setting is off). */
    @SuppressLint("MissingPermission") // checked in enable()
    private fun apply(context: Context, list: GeofenceList) {
        val client = LocationServices.getGeofencingClient(context)
        val intent = pendingIntent(context)
        client.removeGeofences(intent).addOnCompleteListener {
            if (!list.enabled) {
                Log.i(TAG, "Geofences are turned off remotely")
                return@addOnCompleteListener
            }
            val fences = list.geofences.take(LIMIT).mapNotNull {
                // Play Services throws on a value it doesn't take: skip that geofence, not the app.
                runCatching {
                    Geofence.Builder().setRequestId(PREFIX + it.id).setCircularRegion(it.latitude, it.longitude, it.radiusMeters)
                        .setExpirationDuration(Geofence.NEVER_EXPIRE)
                        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT).build()
                }.onFailure { e -> Log.w(TAG, "Skipped geofence ${it.id}", e) }.getOrNull()
            }
            if (fences.isEmpty()) return@addOnCompleteListener
            // No initial trigger: being inside one already when it is registered sends nothing, as on iOS.
            val request = GeofencingRequest.Builder().setInitialTrigger(0).addGeofences(fences).build()
            client.addGeofences(request, intent).addOnFailureListener { Log.e(TAG, "Could not register geofences", it) }
        }
    }

    private fun pendingIntent(context: Context): PendingIntent {
        // Play Services fills in the event, so the intent must be mutable from Android 12.
        val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, 0, Intent(context, GeofenceReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or mutable)
    }

    /** A transition Play Services reported: rate-limited, then tracked with the geofence's name from the cached list. */
    @OptIn(HeraldModuleApi::class)
    fun crossed(context: Context, requestId: String, event: String, now: Long = System.currentTimeMillis()) {
        if (!requestId.startsWith(PREFIX)) return
        if (!Herald.isEnabled(context)) return forget(context)
        val appKey = Herald.moduleConfig?.appKey ?: return
        val cache = GeofenceCache.of(context)
        val id = requestId.removePrefix(PREFIX)
        // Check and record under one lock, so two broadcasts at once can't both pass the rate limit or drop a time.
        val list = synchronized(GeofenceCache.LOCK) {
            val stored = cache.read(appKey)
            val list = GeofenceList.parse(stored.optString("body"))?.takeIf { it.enabled } ?: return
            val key = "$id:$event"
            val times = stored.optJSONObject("lastEvents") ?: JSONObject()
            val last = times.keys().asSequence().associateWith { times.getLong(it) }
            if (!GeofenceRateLimit.allows(key, now, last)) return
            val kept = last.filterValues { now - it < GeofenceRateLimit.INTERVAL_MS } + (key to now)
            cache.update(appKey) { it.put("lastEvents", JSONObject(kept)) }
            list
        }
        val name = list.geofences.firstOrNull { it.id == id }?.name ?: ""
        Herald.track(event, mapOf("geofence_id" to id, "geofence_name" to name))
        Herald.flush()
    }
}

/**
 * Receives Play Services geofence transitions. Declared in this module's manifest. The work runs off the main thread,
 * and the broadcast stays open (goAsync) until the event is on disk, so a process started just for it isn't killed first.
 */
class GeofenceReceiver : BroadcastReceiver() {
    @OptIn(HeraldModuleApi::class)
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) {
            Log.e("HeraldGeofence", "Geofence error: ${GeofenceStatusCodes.getStatusCodeString(event.errorCode)}")
            return
        }
        val name = when (event.geofenceTransition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> "\$geofence_enter"
            Geofence.GEOFENCE_TRANSITION_EXIT -> "\$geofence_exit"
            else -> return
        }
        val ids = event.triggeringGeofences?.map { it.requestId } ?: return
        val pending = goAsync()
        thread(name = "herald-geofence") {
            try {
                ids.forEach { GeofenceMonitor.crossed(context, it, name) }
                Herald.awaitCalls(PERSIST_WAIT_MS)
            } catch (e: Exception) {
                Log.e("HeraldGeofence", "Geofence crossing failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        /** A broadcast gets about 10 s; the wait for the SDK to store the event stops before that. */
        const val PERSIST_WAIT_MS = 8_000L
    }
}
