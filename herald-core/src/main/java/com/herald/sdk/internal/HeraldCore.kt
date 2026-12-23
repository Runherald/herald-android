package com.herald.sdk.internal

import com.herald.sdk.Banner
import com.herald.sdk.ConsentBasis
import com.herald.sdk.ContentCard
import com.herald.sdk.ExternalPushCategory
import com.herald.sdk.DeviceDataCollection
import com.herald.sdk.HeraldOptions
import com.herald.sdk.HeraldPreferences
import com.herald.sdk.HeraldPreferencesException
import com.herald.sdk.InAppDisplayDecision
import com.herald.sdk.InAppMessage
import com.herald.sdk.InAppMessageDelegate
import com.herald.sdk.InAppMessageType
import com.herald.sdk.SubscriptionChannel
import com.herald.sdk.SubscriptionState
import com.herald.sdk.TriggerType
import com.herald.sdk.push.ExternalPush
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * All SDK state and rules. Not thread-safe by design: the [com.herald.sdk.Herald] facade calls it
 * from one serial dispatcher, and tests call it directly. Network requests run in [background] and hand their
 * answers back through [runOnSdkThread], so recording never waits on the network.
 */
internal class HeraldCore(
    dir: File,
    private val appKey: String,
    endpoint: String,
    options: HeraldOptions,
    private val transport: Transport,
    private val contextProvider: () -> DeviceContext,
    private val sdkVersion: String,
    private val bundleId: String? = null,
    private val contentCards: MutableStateFlow<List<ContentCard>> = MutableStateFlow(emptyList()),
    /** One per placement, unexpired; empty while the SDK is disabled. */
    private val banners: MutableStateFlow<List<Banner>> = MutableStateFlow(emptyList()),
    /** Mirrors the persisted User ID for `Herald.heraldId`. */
    private val heraldId: MutableStateFlow<String?> = MutableStateFlow(null),
    /** Mirrors the synced experiences for `Herald.experience`. */
    private val experiences: MutableStateFlow<Map<String, ExperienceVariant>> = MutableStateFlow(emptyMap()),
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    /** Where the in-app delegate is called (the main thread in the app); null calls it inline. */
    private val mainDispatcher: CoroutineDispatcher? = null,
    /** Runs network requests off the SDK thread (answers come back through [runOnSdkThread]); tests run it inline. */
    private val background: (() -> Unit) -> Unit = { work -> thread(isDaemon = true, name = "herald-network") { work() } },
    /** Told the remote config version whenever it changes (cached at launch, then fetched): `Herald.remoteConfigVersion`. */
    private val onRemoteConfigVersion: (String?) -> Unit = {},
    /** The Play install referrer, or null without the Install Referrer library; blocking, called via [background]. */
    private val installReferrer: () -> String? = { null },
) {
    private val endpoint = endpoint.trimEnd('/')
    private val state = StateStore(File(dir, StateStore.FILE_NAME))
    private val localOptions = options
    private val remoteConfigFile = File(dir, "herald_remote_config.json")

    /** A push unsubscribe not yet answered; [wipeData] keeps it until it is sent. */
    private val pendingUnsubscribeFile = File(dir, "herald_push_unsubscribe.json")

    /** herald-geofence's list and crossing times, deleted by [wipeData]. */
    private val geofencesFile = File(dir, "herald_geofences.json")

    /** The cached or fetched remote settings, applied before anything is recorded. `enabled: false` is the kill switch. */
    private var remote: RemoteConfig? = runCatching { remoteConfigFile.readText() }.getOrNull()?.let { RemoteConfig.parse(it, appKey) }

    /** What the app configured with the remote settings laid over. */
    var options: HeraldOptions = remote?.applyTo(options) ?: options
        private set
    private val remoteCollects: Boolean get() = remote?.collects ?: true

    /** The last config fetch: at launch, then on a foreground at most once an hour. */
    private var configFetchedAt: Long? = null

    /** Runs a block on the SDK thread (the facade posts it); tests run it inline. The config response comes back here. */
    var runOnSdkThread: ((() -> Unit) -> Unit) = { it() }
    val queue = EventQueue(File(dir, "herald_queue.json"), QUEUE_CAP)
    val engine = InAppEngine(clock, options.inAppMinimumIntervalSeconds * 1000, state.lastShown) {
        state.userId ?: InAppEngine.ANONYMOUS
    }.also { it.lastDisplayAt = state.lastDisplayAt }

    /**
     * Hands a message to the presenter. Returns false when nothing can draw it right now; otherwise the
     * facade later reports [presentAccepted] or [presentFailed]. Set by the facade.
     */
    var display: ((InAppMessage) -> Boolean)? = null

    /** Asks the presenter to take down the message on screen (user switch). Set by the facade. */
    var dismissDisplay: (() -> Unit)? = null
    var delegate: () -> InAppMessageDelegate? = { null }

    /** Asks the facade to call [showPendingIfPossible] after this many ms (the minimum interval's rest). */
    var scheduleShowRetry: ((Long) -> Unit)? = null

    /** Asks the facade to call [refreshCards] after this many ms (when the soonest card expires); null cancels. */
    var scheduleCardRefresh: ((Long?) -> Unit)? = null

    /** Asks for the current push token again (herald-fcm fetches it and calls [setPushToken]). Set by the facade. */
    var requestPushToken: (() -> Unit)? = null
    private var clickedOnScreen = false

    /** The message on screen whose impression is logged: a re-presentation after [presenterGone] (rotation) logs none. */
    private var impressedId: String? = null

    /**
     * Tooltips the presenter refused (their anchor isn't on screen): skipped so other pending messages can show, and
     * offered again on [showNext] (which `registerAnchor` calls) or the next foreground.
     */
    internal val waitingTooltipIds = mutableSetOf<String>()
    private var foreground = false
    private var sessionTriggerDue = false
    private var pushOpenTriggerDue = false

    /** `$app_opened` waits for this launch's first foreground; a push tap seen before it sets `from_push`. */
    private var appOpenPending = true
    private var openedFromPush = false
    private var failures = 0

    /** A batch is in flight: its answer sends the next one, so a [flush] meanwhile has nothing to do. */
    private var flushing = false

    /** A message sync is in flight; one asked for meanwhile runs once it answers (as on iOS). */
    private var syncing = false
    private var resyncRequested = false

    /** Users whose batch got 401: their events stay queued and unsent until [setUserToken]. */
    private val usersAwaitingToken = mutableSetOf<String>()

    /** The server refused the app key: nothing is sent (and nothing dropped) until the next launch. */
    private var appKeyRejected = false
    private var activityPersistedAt = 0L

    /** The synced banners, before the expiry and enabled filters. */
    private var allBanners: List<Banner> = emptyList()

    /** The last message sync that got an answer; a foreground or flush tick syncs again after [BANNER_SYNC_INTERVAL_MS]. */
    private var lastSyncAt: Long? = null

    /** Experience keys already reported as viewed in [viewedSession]: `experience_viewed` goes once per session. */
    private var viewedSession: String? = null
    private val viewedKeys = mutableSetOf<String>()

    /** When the last sync push refreshed; one within [SYNC_PUSH_DEBOUNCE_MS] of it is skipped. */
    private var lastSyncPushAt: Long? = null
    var nextAttemptAt = 0L
        private set

    val userId: String? get() = state.userId
    /** Set whenever the SDK is enabled; null only after [wipeData] until [setEnabled] (true). */
    val deviceId: String get() = state.deviceId!!
    val enabled: Boolean get() = state.enabled

    init {
        onRemoteConfigVersion(remote?.version)
        val freshInstall = state.deviceId == null && state.enabled
        // Install attribution is for new installs: a new install starts its 7-day window now (even while off), so older
        // state (and a wiped install) without it is marked settled without sending. Same rule as iOS.
        if (freshInstall) {
            state.attributionFirstAttemptAt = clock()
        } else if (state.attributionStatus == null && state.attributionFirstAttemptAt == 0L) {
            state.attributionStatus = ATTRIBUTION_GAVE_UP
        }
        ensureDeviceId()
        heraldId.value = state.heraldId
        state.messagesBody?.let(MessageParser::parse)?.let(::apply)
        experiences.value = state.experiencesJson?.let { runCatching { MessageParser.parseExperiences(JSONObject(it)) }.getOrNull() } ?: emptyMap()
        if (state.enabled && this.options.trackLifecycleEvents) recordAppVersion(freshInstall) // the remote-applied options
    }

    /**
     * `$app_installed` on this install's first launch, `$app_updated` when the version or build changed. State
     * from an SDK before 0.6.0 has no stored version: that launch only stores it. Same rule as iOS.
     */
    private fun recordAppVersion(freshInstall: Boolean) {
        val context = contextProvider()
        val version = context.appVersion.take(64)
        val build = context.appBuild.take(64)
        val previous = state.appVersion
        if (freshInstall) {
            recordLifecycle("${'$'}app_installed", session = false) { put("version", version).put("build", build) }
        } else if (previous != null && (previous != version || state.appBuild != build)) {
            recordLifecycle("${'$'}app_updated", session = false) {
                put("version", version).put("build", build)
                    .put("previous_version", previous).put("previous_build", state.appBuild ?: "")
            }
        }
        // Under the kill switch the event was dropped, so the version isn't stored: the update reports once it resumes.
        if (!remoteCollects || (previous == version && state.appBuild == build)) return
        state.appVersion = version
        state.appBuild = build
        state.save()
    }

    /** [session] false queues the event without starting or ending a session (going to the background, launch). */
    private fun recordLifecycle(name: String, session: Boolean = true, properties: JSONObject.() -> Unit = {}) {
        if (!state.enabled || !options.trackLifecycleEvents) return
        val fields: JSONObject.() -> Unit = { put("name", name).put("properties", JSONObject().apply(properties)) }
        if (session) enqueue("track", fields = fields) else enqueueRaw("track", clock(), fields)
    }

    /**
     * `$deep_link_opened` for a deep link the SDK routes ([source] `push` or `link`). No query or fragment unless
     * `trackDeepLinkQuery`; scheme and host only in minimal data collection. Same rule as iOS.
     */
    fun deepLinkOpened(url: String, source: String) {
        if (!state.enabled || !options.trackDeepLinks) return
        val scheme = SCHEME.find(url)?.groupValues?.get(1) ?: return
        // An unparseable URL (unencoded spaces) sends its scheme only. URI drops hosts with "_"; its authority keeps them.
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val host = uri?.let { it.host ?: it.rawAuthority?.substringAfterLast('@')?.substringBefore(':') }?.takeIf { it.isNotEmpty() }
        val max = Validation.MAX_NAME
        val props = JSONObject().put("scheme", scheme.take(max)).put("source", source)
        // No host (mailto:, tel:): scheme only, so an address or number never reaches the event log. Same rule as iOS.
        if (host != null) {
            props.put("host", host.take(max))
            if (options.deviceDataCollection == DeviceDataCollection.STANDARD) {
                props.put("path", (uri.path ?: "").substringBefore(';').take(max)) // `;params` (session ids) are cut
                if (options.trackDeepLinkQuery) uri.query?.let { props.put("query", it.take(max)) }
            }
        }
        enqueue("track") { put("name", "${'$'}deep_link_opened").put("properties", props) }
    }

    // region lifecycle

    /** [lifecycle] false (re-enabled while in the foreground) sends no lifecycle events. */
    fun onForeground(lifecycle: Boolean = true) {
        if (configFetchedAt.let { it == null || clock() - it >= CONFIG_FETCH_INTERVAL_MS }) fetchConfig()
        val opened = appOpenPending
        appOpenPending = false
        ensureSession(clock()) // uses the background timeout when coming back from the background
        if (state.inBackground) {
            state.inBackground = false
            state.save()
        }
        foreground = true
        waitingTooltipIds.clear()
        if (lifecycle) {
            if (opened) recordLifecycle("${'$'}app_opened") { put("from_push", openedFromPush) }
            recordLifecycle("${'$'}app_foreground")
        }
        if (pushOpenTriggerDue) {
            pushOpenTriggerDue = false
            trigger(TriggerEvent(TriggerType.PUSH_OPEN))
        }
        if (sessionTriggerDue) {
            sessionTriggerDue = false
            trigger(TriggerEvent(TriggerType.SESSION_START))
        }
        syncIfStale()
        // The refresh delay does not count deep sleep: drop cards that expired meanwhile and reschedule.
        refreshCards()
        showPendingIfPossible()
    }

    fun onBackground() {
        foreground = false
        // Persisted: a cold start after a kill in the background decides continuation with the background timeout.
        state.inBackground = true
        if (!state.enabled) return
        // Never starts or ends a session: going to the background isn't activity.
        recordLifecycle("${'$'}app_background", session = false)
        state.lastActivity = clock()
        state.save()
        flush()
    }

    /**
     * Continues the current session or, after the foreground (or, once backgrounded, the background) timeout without
     * activity (any recorded call or foreground), ends it and starts a new one. A session persisted by an earlier
     * launch continues the same way. Same rule as iOS.
     */
    private fun ensureSession(now: Long) {
        if (!state.enabled) return
        val timeoutMinutes = if (state.inBackground) options.backgroundTimeoutMinutes else options.foregroundTimeoutMinutes
        if (state.sessionId != null) {
            if (now - state.lastActivity < timeoutMinutes * 60_000) {
                state.lastActivity = now
                // Activity is persisted at most once a minute (and on background), as on iOS.
                if (now - activityPersistedAt >= 60_000) {
                    activityPersistedAt = now
                    state.save()
                }
                return
            }
            enqueueSessionEnd()
        }
        activityPersistedAt = now
        val previousId = state.sessionId ?: state.lastSessionId
        state.sessionId = now.toString()
        state.sessionIndex++
        state.lastSessionId = state.sessionId
        state.sessionStart = now
        state.lastActivity = now
        state.impressedCardIds.clear()
        state.save()
        enqueueRaw("session_start", now) {
            put("properties", JSONObject().put("session_index", state.sessionIndex).put("previous_session_id", previousId ?: JSONObject.NULL))
        }
        syncMessages()
        if (foreground) trigger(TriggerEvent(TriggerType.SESSION_START)) else sessionTriggerDue = true
    }

    /** Queues session_end for the current session, stamped at its last activity. */
    private fun enqueueSessionEnd() {
        val duration = (state.lastActivity - state.sessionStart).coerceAtLeast(0) / 1000
        enqueueRaw("session_end", state.lastActivity) { put("durationSeconds", duration) }
    }

    // endregion

    // region identity

    fun identify(userId: String, traits: Map<String, Any?>) {
        if (userId.isBlank()) return reject("identify", "userId must not be blank")
        Validation.length("userId", userId, 1, Validation.MAX_USER_ID)?.let { return reject("identify", it) }
        Validation.attributes("traits", traits)?.let { return reject("identify", it) }
        val traitsJson = jsonOrNull(traits, "identify traits") ?: return
        val previous = state.userId
        val changed = previous != userId
        if (changed && previous != null) clearUserState()
        state.userId = userId
        state.save()
        // Stored even while disabled, as the user token is: turned on again, nothing is recorded for the previous user.
        if (!state.enabled) return
        enqueue("identify") { put("userId", userId).put("traits", traitsJson) }
        if (changed) state.pushToken?.let(::enqueuePushToken)
        // Same session, now identified: fetch this user's messages. A switch starts a session, which syncs.
        if (previous == null) syncMessages()
        sendAttribution() // the one re-send with the user id, when attribution went out without it
    }

    /** Binds [token] to the current user. Call it after [identify]: identifying a different user clears it. */
    fun setUserToken(input: String?) {
        // Stored even while disabled, and "" means no token (as on iOS); only sending waits for setEnabled(true).
        val token = input?.takeIf { it.isNotEmpty() }
        val changed = state.userToken != token
        state.userToken = token
        state.save()
        if (!state.enabled) return
        // Events this user queued before the token arrived would otherwise be sent without it.
        val uid = state.userId
        if (token != null && uid != null) {
            queue.assignToken(uid, token)
            // identify() already synced without the token, which a server requiring verification refuses.
            if (changed) syncMessages()
        }
        if (usersAwaitingToken.isNotEmpty()) {
            usersAwaitingToken.clear()
            flush()
        }
    }

    /** Back to an anonymous user on the same device, with a new session; the push token is sent again. */
    fun reset() {
        clearUserState()
        state.save()
        if (!state.enabled) return
        ensureSession(clock())
        state.pushToken?.let(::enqueuePushToken)
    }

    /** Ends the session (so the next event starts a new one) and forgets the current user. */
    private fun clearUserState() {
        if (state.sessionId != null) {
            // Queued before the user id is cleared, so it belongs to the user whose session it ends.
            if (state.enabled) enqueueSessionEnd()
            state.sessionId = null
        }
        state.deferredPushSubscription = null
        state.userId = null
        state.userToken = null
        setHeraldId(null)
        state.etag = null
        state.messagesBody = null
        state.dismissedCardIds.clear()
        // lastShown stays: display history is keyed per user and only wipeData clears it.
        state.undeliveredIds.clear()
        engine.messages = emptyList()
        state.experiencesJson = null
        experiences.value = emptyMap()
        state.impressedCardIds.clear()
        allBanners = emptyList()
        publishCards(emptyList())
        if (engine.onScreen != null) {
            engine.markDismissed()
            impressedId = null
            dismissDisplay?.invoke()
        }
    }

    fun setEnabled(enabled: Boolean) {
        val wasEnabled = state.enabled
        if (!enabled) sendPushUnsubscribe()
        state.enabled = enabled
        state.save()
        if (!enabled) {
            publishCards(emptyList()) // hidden until enabled again
            return
        }
        ensureDeviceId()
        state.messagesBody?.let(MessageParser::parse)?.let(::apply)
        if (foreground) onForeground(lifecycle = false) // start the session now, as iOS does
        if (!wasEnabled) {
            // This device's unsent unsubscribe would undo the re-subscribe; an old device's (before wipeData) still goes out.
            val pendingDevice = runCatching { JSONObject(pendingUnsubscribeFile.readText()).optString("deviceId") }.getOrNull()
            if (pendingDevice == state.deviceId) pendingUnsubscribeFile.delete()
            restorePushIfAuthorized()
            sendAttribution() // a new install that was off at launch (consent not given yet), as on iOS
        }
    }

    /**
     * Undoes the unsubscribe sent when the SDK was turned off: when notifications are enabled, queues the push
     * token and a `subscription push subscribed` for the next batch. With no stored token (after [wipeData]) it
     * asks for the token again; the subscription waits for it, as any push opt-in does. Same rule as iOS.
     */
    private fun restorePushIfAuthorized() {
        if (contextProvider().pushAuthorization != "authorized") return
        val token = state.pushToken
        if (token != null) enqueuePushToken(token)
        setSubscription(SubscriptionChannel.PUSH, SubscriptionState.SUBSCRIBED)
        if (token == null) requestPushToken?.invoke()
    }

    /**
     * Before the SDK goes quiet, tells Herald to stop pushing to this device: one `subscription push
     * unsubscribed` batch, kept in its own file (which [wipeData] leaves) and sent by [retryPushUnsubscribe].
     */
    private fun sendPushUnsubscribe() {
        if (!state.enabled || state.pushToken == null) return
        val now = clock()
        val event = JSONObject()
            .put("id", newId())
            .put("type", "subscription")
            .put("timestamp", isoTimestamp(now))
            .put("sessionId", state.sessionId)
            .put("channel", SubscriptionChannel.PUSH.wire)
            .put("state", SubscriptionState.UNSUBSCRIBED.wire)
        val uid = state.userId
        // Built now: wipeData() forgets the device id and token right after this returns.
        val body = encodeBatch(listOf(QueuedEvent(uid, state.userToken, event)), 0)
        val headers = buildMap {
            put("Content-Type", "application/json")
            put("x-herald-app-key", appKey)
            if (uid != null) state.userToken?.let { put("x-herald-user-token", it) }
        }
        try {
            pendingUnsubscribeFile.writeAtomically(JSONObject().put("deviceId", state.deviceId).put("body", body).put("headers", JSONObject(headers)).toString())
        } catch (e: Exception) {
            HeraldLog.error("Could not persist the push unsubscribe", e)
        }
        retryPushUnsubscribe()
    }

    private var unsubscribeInFlight = false

    /**
     * Sends the stored push unsubscribe off the SDK thread, if there is one: when it is made, at launch and on flush
     * ticks, until Herald accepts it (2xx) or refuses it for good (a 4xx but 429).
     */
    fun retryPushUnsubscribe() {
        if (unsubscribeInFlight || !pendingUnsubscribeFile.exists()) return // every flush checks: a stat, not a read
        val text = runCatching { pendingUnsubscribeFile.readText() }.getOrNull() ?: return
        val request = runCatching {
            val saved = JSONObject(text)
            val headers = saved.getJSONObject("headers").let { h -> h.keys().asSequence().associateWith { h.getString(it) } }
            HttpRequest("POST", "$endpoint/api/v1/sdk/batch", headers, saved.getString("body"))
        }.getOrNull()
        if (request == null) {
            pendingUnsubscribeFile.delete() // unreadable: it can never be sent
            return
        }
        unsubscribeInFlight = true
        background {
            val status = try {
                transport.execute(request).status
            } catch (e: Exception) {
                HeraldLog.info("Push unsubscribe not sent (${e.javaClass.simpleName}); will retry")
                null
            }
            runOnSdkThread {
                unsubscribeInFlight = false
                val settled = status != null && status in 200..499 && status != 429
                // Only this request: a newer unsubscribe written meanwhile goes out now.
                val current = runCatching { pendingUnsubscribeFile.readText() }.getOrNull()
                if (current != null && current != text) retryPushUnsubscribe()
                else if (settled && current == text) pendingUnsubscribeFile.delete()
            }
        }
    }

    /** A disabled SDK after [wipeData] keeps no device id on disk; a new one is made when it is enabled again. */
    private fun ensureDeviceId() {
        if (state.deviceId != null || !state.enabled) return
        state.deviceId = newId()
        state.save()
    }

    /**
     * Deletes every file and in-memory record and leaves the SDK disabled until `setEnabled(true)` (a wipe
     * usually means consent was withdrawn), as on iOS. Re-enabling starts with a new device id.
     */
    fun wipeData() {
        sendPushUnsubscribe()
        state.sessionId = null // no session_end: everything is being deleted
        queue.clear()
        clearUserState()
        state.lastShown.clear()
        state.lastDisplayAt = null
        engine.lastDisplayAt = null
        state.recentPushOpens.clear()
        state.deviceId = null
        state.pushToken = null
        state.sessionStart = 0
        state.lastActivity = 0
        state.userTokenRequired = false
        state.inBackground = false
        state.appVersion = null
        state.appBuild = null
        state.sessionIndex = 0
        state.lastSessionId = null
        state.consent = null
        state.attributionStatus = ATTRIBUTION_GAVE_UP // a later setEnabled(true) is not a new install
        state.attributionFirstAttemptAt = 0
        state.attributionUserId = null
        state.attributionResent = false
        state.attributionConsentSent = false
        state.adTrackingConsent = false
        state.enabled = false
        state.delete()
        geofencesFile.delete()
        failures = 0
        nextAttemptAt = 0
        usersAwaitingToken.clear()
    }

    // endregion

    // region events

    fun track(
        name: String,
        properties: Map<String, Any?>,
        schemaVersion: String? = null,
        session: Boolean = name !in GEOFENCE_EVENTS,
    ) {
        Validation.length("event name", name, 1, Validation.MAX_NAME)?.let { return reject("track", it) }
        Validation.properties("properties", properties)?.let { return reject("track", it) }
        val props = jsonOrNull(properties, "track properties") ?: return
        // SchemaVer MODEL-REVISION-ADDITION; a malformed one is dropped, not the event.
        val version = schemaVersion?.takeIf { SCHEMA_VERSION.matches(it) }
        if (schemaVersion != null && version == null) {
            HeraldLog.debug("Ignoring schemaVersion \"$schemaVersion\" on $name: expected a version such as 1-0-0")
        }
        enqueue("track", session) { put("name", name).put("properties", props).putOpt("schemaVersion", version) }
        trigger(TriggerEvent(TriggerType.EVENT, name, properties))
    }

    /**
     * `experience_viewed { key, variant }`, once per session per key: Herald credits a variant's goal only to people
     * who saw it. Same rule as iOS.
     */
    fun experienceViewed(key: String, variant: String) {
        if (!state.enabled) return
        ensureSession(clock())
        if (viewedSession != state.sessionId) {
            viewedSession = state.sessionId
            viewedKeys.clear()
        }
        if (!viewedKeys.add(key)) return
        enqueue("track") { put("name", "experience_viewed").put("properties", JSONObject().put("key", key).put("variant", variant)) }
    }

    /** [automatic]: recorded by the SDK itself, only with `trackExternalPushes` on. */
    fun trackExternalPush(messageId: String?, category: ExternalPushCategory, source: String?, automatic: Boolean) {
        if (automatic && !options.trackExternalPushes) return
        val props = ExternalPush.properties(messageId, category, source) ?: return reject("trackExternalPush", ExternalPush.TOO_LONG)
        track(ExternalPush.EVENT, props, session = !automatic)
    }

    fun screen(name: String, properties: Map<String, Any?>) {
        Validation.length("screen name", name, 1, Validation.MAX_NAME)?.let { return reject("screen", it) }
        Validation.properties("properties", properties)?.let { return reject("screen", it) }
        val props = jsonOrNull(properties, "screen properties") ?: return
        enqueue("screen") { put("name", name).put("properties", props) }
    }

    fun trackPurchase(productId: String, price: Double, currency: String, quantity: Int, properties: Map<String, Any?>) {
        Validation.length("productId", productId, 1, Validation.MAX_NAME)?.let { return reject("trackPurchase", it) }
        val code = currency.uppercase(java.util.Locale.ROOT)
        // The server's limits (rust/herald-api domain/sdk.rs), as on iOS.
        if (!Regex("[A-Z]{3}").matches(code)) return reject("trackPurchase", "currency must be a 3-letter ISO 4217 code")
        if (quantity !in 1..10_000) return reject("trackPurchase", "quantity must be 1 to 10,000")
        if (!price.isFinite() || kotlin.math.abs(price) > 1e9) return reject("trackPurchase", "price must be finite and at most 1,000,000,000")
        Validation.properties("properties", properties)?.let { return reject("trackPurchase", it) }
        val props = jsonOrNull(properties, "purchase properties") ?: return
        enqueue("purchase") {
            put("productId", productId).put("price", price).put("currency", code)
                .put("quantity", quantity).put("properties", props)
        }
    }

    fun setAttributes(input: Map<String, Any?>) {
        if (!state.enabled) return
        val attributes = Validation.droppingInvalidContacts(input)
        if (attributes.isEmpty()) return
        Validation.attributes("attribute", attributes)?.let { return reject("setAttributes", it) }
        val json = jsonOrNull(attributes, "attributes") ?: return
        enqueue("attributes") { put("attributes", json) }
    }

    /**
     * A push opt-in made before any push token exists waits for the token, so the server sees the device's
     * push_token first. An opt-out is sent at once (a denied permission never yields a token) and cancels
     * any deferred opt-in. Same rule as iOS.
     */
    fun setSubscription(channel: SubscriptionChannel, subscriptionState: SubscriptionState) {
        if (!state.enabled) return
        if (channel == SubscriptionChannel.PUSH) {
            if (subscriptionState != SubscriptionState.UNSUBSCRIBED && state.pushToken == null) {
                state.deferredPushSubscription = subscriptionState.wire
                state.save()
                return
            }
            if (state.deferredPushSubscription != null) {
                state.deferredPushSubscription = null
                state.save()
            }
        }
        enqueue("subscription") { put("channel", channel.wire).put("state", subscriptionState.wire) }
    }

    fun setPushToken(token: String) {
        if (token.isBlank()) return reject("setPushToken", "token must not be blank")
        Validation.length("token", token, 1, Validation.MAX_PUSH_TOKEN)?.let { return reject("setPushToken", it) }
        state.pushToken = token
        state.save()
        if (!state.enabled) return
        enqueuePushToken(token)
        val deferred = SubscriptionState.entries.firstOrNull { it.wire == state.deferredPushSubscription } ?: return
        setSubscription(SubscriptionChannel.PUSH, deferred)
    }

    /** Result of the notification permission prompt: opted_in when granted, unsubscribed when denied. */
    fun recordPushAuthorization(granted: Boolean) =
        setSubscription(SubscriptionChannel.PUSH, if (granted) SubscriptionState.OPTED_IN else SubscriptionState.UNSUBSCRIBED)

    private fun enqueuePushToken(token: String) {
        enqueue("push_token", session = false) { put("platform", "fcm").put("token", token).putOpt("bundleId", bundleId) }
    }

    /**
     * [session] false for what happens in the background by nature (push tokens, geofence crossings):
     * the person isn't there, so it starts no session and no message sync. Same rule as iOS.
     */
    private fun enqueue(type: String, session: Boolean = true, fields: JSONObject.() -> Unit) {
        if (!state.enabled) return
        val now = clock()
        if (session) ensureSession(now)
        enqueueRaw(type, now, fields)
    }

    private fun enqueueRaw(type: String, now: Long, fields: JSONObject.() -> Unit) {
        // Push tokens and subscriptions are queued under the kill switch (and sent once it lifts), so a device that
        // registered or unsubscribed meanwhile isn't lost; nothing is sent while it is on. Same rule as iOS.
        if (!remoteCollects && type !in DELIVERY_TYPES) return
        val event = JSONObject()
            .put("id", newId())
            .put("type", type)
            .put("timestamp", isoTimestamp(now))
            .put("sessionId", state.sessionId)
        event.fields()
        if (event.toString().toByteArray().size > MAX_EVENT_BYTES) {
            // Herald rejects a single event over 32 KB of JSON, so it is dropped here and counted in `dropped`.
            HeraldLog.debug("Dropping a $type event larger than ${MAX_EVENT_BYTES / 1024} KB")
            queue.countDropped()
            return
        }
        queue.add(QueuedEvent(state.userId, state.userToken, event))
        if (queue.size >= options.flushAt) flush()
    }

    private fun jsonOrNull(map: Map<String, Any?>, what: String): JSONObject? = try {
        toJsonValue(map) as JSONObject
    } catch (e: IllegalArgumentException) {
        HeraldLog.warn("$what contain an unsupported value (${e.message}); call ignored")
        null
    }

    private fun reject(call: String, problem: String) = HeraldLog.warn("$call ignored: $problem")

    // endregion

    // region delivery

    fun flush() {
        retryPushUnsubscribe()
        if (flushing || !state.enabled || !remoteCollects || appKeyRejected) return
        if (clock() < nextAttemptAt) return
        val expired = queue.dropOlderThan(clock() - options.maxQueuedEventAgeDays * 86_400_000)
        if (expired > 0) HeraldLog.debug("Dropped $expired queued event(s) older than ${options.maxQueuedEventAgeDays} days")
        sendNextBatch()
    }

    /**
     * Sends the oldest batch off the SDK thread; its answer is handled back on the SDK thread, which sends the next
     * one. Events recorded meanwhile are already on disk; they go in a later batch.
     */
    private fun sendNextBatch() {
        while (true) {
            if (!state.enabled || !remoteCollects || appKeyRejected || clock() < nextAttemptAt) return
            var batch = queue.peekBatch(MAX_BATCH_EVENTS, usersAwaitingToken)
            if (batch.isEmpty()) return
            val dropped = queue.dropped
            var body = encodeBatch(batch, dropped)
            while (body.toByteArray().size > MAX_BATCH_BYTES && batch.size > 1) {
                batch = batch.take(batch.size / 2)
                body = encodeBatch(batch, dropped)
            }
            if (body.toByteArray().size > MAX_BATCH_BYTES) {
                // One event too large to ever send: drop it rather than block the queue (no 413 round trip).
                HeraldLog.warn("Dropping an event larger than ${MAX_BATCH_BYTES / 1024} KB")
                queue.remove(batch.take(1), 0)
                continue
            }
            val batchUser = batch.first().userId
            val token = if (batchUser != null && batchUser == state.userId) {
                state.userToken ?: batch.lastOrNull { it.userToken != null }?.userToken
            } else {
                batch.lastOrNull { it.userToken != null }?.userToken
            }
            val headers = buildMap {
                put("Content-Type", "application/json")
                put("x-herald-app-key", appKey)
                if (batchUser != null && token != null) put("x-herald-user-token", token)
            }
            val request = HttpRequest("POST", "$endpoint/api/v1/sdk/batch", headers, body)
            val sentDevice = state.deviceId
            flushing = true
            background {
                val response = try {
                    transport.execute(request)
                } catch (e: Throwable) {
                    // An Error too (out of memory): uncaught, `flushing` would stay on and nothing would send again.
                    HeraldLog.info("Batch send failed (${e.javaClass.simpleName}); will retry")
                    null
                }
                runOnSdkThread {
                    flushing = false
                    // wipeData() ran meanwhile: the answer belongs to the deleted device.
                    if (state.deviceId == sentDevice && handleBatchResponse(batch, dropped, batchUser, token, response)) sendNextBatch()
                }
            }
            return
        }
    }

    /** Applies one batch's answer (null: network error); true when the next batch may go now. */
    private fun handleBatchResponse(batch: List<QueuedEvent>, dropped: Int, batchUser: String?, token: String?, response: HttpResponse?): Boolean {
        if (response == null) {
            scheduleRetry(null)
            return false
        }
        // Only Herald's own answer takes events off the queue, not a Wi-Fi sign-in page's 200.
        val foreign = response.status in 200..299 && !Backoff.isHeraldAnswer(response.body)
        when (if (foreign) 0 else response.status) {
            in 200..299 -> {
                // A signed-in batch accepted without a token: verification is off, so identified syncs resume.
                if (batchUser != null && token == null && state.userTokenRequired) {
                    state.userTokenRequired = false
                    state.save()
                }
                // Only the current user's: a batch from before a sign-out or switch names the previous person.
                val id = if (batchUser != null && batchUser == state.userId) heraldIdIn(response.body) else null
                if (id != null && id != state.heraldId) {
                    setHeraldId(id)
                    state.save()
                }
                failures = 0
                nextAttemptAt = 0
                queue.remove(batch, dropped)
                HeraldLog.debug("Sent ${batch.size} events")
                Backoff.rejectedEvents(response.body).forEach { HeraldLog.debug("Herald rejected event $it") }
            }
            400, 401, 413, 422 -> if (response.status == 401 && isAppKeyRejection(response.body)) {
                // Retrying cannot help, but dropping would lose the events to a configuration mistake.
                HeraldLog.error("Herald rejected the app key: check the publishable key in configure")
                appKeyRejected = true
                return false
            } else if (response.status == 401 && batchUser != null) {
                // A token set while the batch was in flight is tried on the next pass (as on iOS).
                if (batchUser == state.userId && state.userToken != null && state.userToken != token) return true
                // Most likely identify() ran and setUserToken() has not yet: keep the events for the token.
                if (usersAwaitingToken.isEmpty()) HeraldLog.warn("Herald needs a user token: call setUserToken")
                usersAwaitingToken.add(batchUser)
                state.userTokenRequired = true
                state.save()
                failures = 0
                nextAttemptAt = 0
            } else {
                // Herald refused the batch itself: it never succeeds on retry.
                HeraldLog.error("Herald rejected a batch (${response.status}): ${response.body.take(300)}. Dropping ${batch.size} events.")
                // The server records `dropped` only from accepted batches: keep it for the next one (as on iOS).
                queue.remove(batch, 0)
            }
            // Everything else (408, 429, 5xx, a proxy's 403 or 404) can pass: keep the events.
            else -> {
                HeraldLog.info("Batch send got ${response.status}; will retry")
                scheduleRetry(Backoff.retryAfterSeconds(response, clock()))
                return false
            }
        }
        return true
    }

    /** A new person (sign-out, another user) has no User ID until their first accepted batch. */
    private fun setHeraldId(id: String?) {
        state.heraldId = id
        heraldId.value = id
    }

    /** `data.heraldId` of an accepted batch response, when the server sent one. */
    private fun heraldIdIn(body: String): String? =
        runCatching {
            // A JSON null or a missing key is no value, never the string "null".
            val data = JSONObject(body).optJSONObject("data")
            if (data == null || data.isNull("heraldId")) null else data.optString("heraldId").takeIf { it.isNotEmpty() }
        }.getOrNull()

    /** A 401 whose body is the server's `{"error":"Invalid app key"}` (src/lib/sdk/auth.ts). */
    private fun isAppKeyRejection(body: String): Boolean =
        runCatching { JSONObject(body).optString("error") == "Invalid app key" }.getOrDefault(false)

    private fun scheduleRetry(retryAfterSeconds: Long?) {
        failures++
        nextAttemptAt = clock() + Backoff.delayMs(failures, retryAfterSeconds, random)
    }

    fun encodeBatch(batch: List<QueuedEvent>, dropped: Int): String = JSONObject()
        .put("sdk", JSONObject().put("name", SDK_NAME).put("version", sdkVersion))
        .put("deviceId", deviceId)
        .put("userId", batch.firstOrNull()?.userId ?: JSONObject.NULL)
        .put("sentAt", isoTimestamp(clock()))
        .put("dropped", dropped)
        .put("context", contextProvider().toJson(options.deviceDataCollection).putOpt("consent", state.consent))
        .put("events", JSONArray(orderForWire(batch.map { it.event })))
        .toString()

    /**
     * Wire rule: within a batch, push_token comes before any push subscription event, so the server
     * has the token when it applies the opt-in. Moves later push_tokens to just before the first one.
     */
    private fun orderForWire(events: List<JSONObject>): List<JSONObject> {
        val firstSubscription = events.indexOfFirst { it.optString("type") == "subscription" && it.optString("channel") == "push" }
        if (firstSubscription < 0) return events
        val (lateTokens, rest) = events.withIndex().partition { (i, e) -> i > firstSubscription && e.optString("type") == "push_token" }
        if (lateTokens.isEmpty()) return events
        val result = rest.map { it.value }.toMutableList()
        result.addAll(firstSubscription, lateTokens.map { it.value })
        return result
    }

    // endregion

    // region remote config and consent

    /**
     * Fetches the remote settings (with the cached version as If-None-Match) off the SDK thread, so sessions and events
     * never wait on it, and applies a 200 back on the SDK thread. A network or parse error, or any status but 200 / 304,
     * keeps what is applied. Skipped while the app turned the SDK off. Same rule as iOS.
     */
    fun fetchConfig() {
        if (!state.enabled) return
        configFetchedAt = clock()
        val headers = buildMap {
            put("x-herald-app-key", appKey)
            remote?.let { put("If-None-Match", "\"${it.version}\"") }
        }
        val request = HttpRequest("GET", "$endpoint/api/v1/sdk/config", headers)
        background {
            val response = try {
                transport.execute(request)
            } catch (e: Exception) {
                return@background HeraldLog.info("Config fetch failed (${e.javaClass.simpleName}); keeping the current config")
            }
            if (response.status != 200) return@background
            val config = RemoteConfig.parse(response.body) ?: return@background HeraldLog.warn("Config fetch returned an unreadable body")
            runOnSdkThread {
                try {
                    remoteConfigFile.writeAtomically(JSONObject(response.body).put("appKey", appKey).toString())
                } catch (e: Exception) {
                    HeraldLog.error("Could not cache the remote config", e)
                }
                applyRemote(config)
            }
        }
    }

    fun applyRemote(config: RemoteConfig) {
        val wasCollecting = remoteCollects
        remote = config
        options = config.applyTo(localOptions)
        onRemoteConfigVersion(config.version)
        if (!config.collects) {
            // The kill switch: queued events are never sent, except push tokens and subscriptions.
            queue.removeWhere { it.event.optString("type") !in DELIVERY_TYPES }
            HeraldLog.info("Collection is turned off remotely")
        } else if (!wasCollecting && state.enabled) {
            state.pushToken?.let(::enqueuePushToken)
            flush()
        }
    }

    fun setConsent(basis: ConsentBasis, documentId: String?, documentVersion: String?) {
        val id = documentId?.takeIf { it.isNotEmpty() }
        val version = documentVersion?.takeIf { it.isNotEmpty() }
        Validation.length("documentId", id ?: "", 0, 100)?.let { return reject("setConsent", it) }
        Validation.length("documentVersion", version ?: "", 0, 100)?.let { return reject("setConsent", it) }
        state.consent = JSONObject().put("basis", basis.wire).putOpt("documentId", id).putOpt("documentVersion", version)
            .put("recordedAt", isoTimestamp(clock()))
        state.save()
    }

    fun clearConsent() {
        state.consent = null
        state.save()
    }

    // endregion

    // region install attribution (Adivo)

    private var attributionInFlight = false

    /** A change to true after the request went out with false sends it once more (see [sendAttribution]). */
    fun setAdTrackingConsent(consent: Boolean) {
        state.adTrackingConsent = consent
        state.save()
        if (consent) sendAttribution()
    }

    /**
     * With `adivoKey` and an https `adivoURL`: posts a new install's Play install referrer to Adivo once, then once
     * more with the user id when a user not in the accepted request is identified, and once more when
     * [setAdTrackingConsent] turns true after a request went out with false. No referrer, no request. 2xx settles it,
     * a 4xx (not 429) gives up, anything else retries at the next launch for 7 days from install. The read and the
     * request run off the SDK thread. Same rules as iOS.
     */
    fun sendAttribution() {
        val key = options.adivoKey?.takeIf { it.isNotEmpty() } ?: return
        val url = options.adivoURL?.takeIf { it.isNotEmpty() }?.trimEnd('/')
            ?: return HeraldLog.warn("adivoKey is set without adivoURL; install attribution is off")
        // The request carries the Adivo key and the device id: never in cleartext.
        if (!url.startsWith("https://", ignoreCase = true)) return HeraldLog.warn("adivoURL must be https; install attribution is off")
        if (!state.enabled || !remoteCollects || attributionInFlight) return
        val resend = when (state.attributionStatus) {
            null -> false
            ATTRIBUTION_SENT -> {
                val newUser = !state.attributionResent && state.userId !in setOf(null, state.attributionUserId)
                val newConsent = state.adTrackingConsent && !state.attributionConsentSent
                if (newUser || newConsent) true else return
            }
            else -> return
        }
        if (!resend && clock() - state.attributionFirstAttemptAt > ATTRIBUTION_WINDOW_MS) {
            state.attributionStatus = ATTRIBUTION_GAVE_UP
            return state.save()
        }
        attributionInFlight = true
        val device = deviceId
        background {
            val referrer = try {
                installReferrer()
            } catch (e: Exception) {
                null
            }
            runOnSdkThread { postAttribution(key, url, referrer, device, resend) }
        }
    }

    /** On the SDK thread, after the referrer read: builds the body from the current state and posts it off the thread. */
    private fun postAttribution(key: String, url: String, referrer: String?, device: String, resend: Boolean) {
        // Wiped (or turned off) during the read: nothing goes out, under either device id.
        if (referrer == null || !state.enabled || state.deviceId != device) {
            attributionInFlight = false
            return
        }
        val userId = state.userId
        val consent = state.adTrackingConsent
        val body = JSONObject().put("deviceId", device).putOpt("userId", userId).put("platform", "android")
            .put("installReferrer", referrer).put("trackingConsent", consent)
            .put("appVersion", contextProvider().appVersion.take(32)).toString() // Adivo caps appVersion at 32
        val request = HttpRequest("POST", "$url/v1/attribution", mapOf("Content-Type" to "application/json", "Authorization" to "Bearer $key"), body)
        background {
            val status = try {
                transport.execute(request).status
            } catch (e: Exception) {
                HeraldLog.info("Install attribution not sent (${e.javaClass.simpleName}); will retry next launch")
                null
            }
            runOnSdkThread { attributionAnswered(status, device, userId, consent, resend) }
        }
    }

    private fun attributionAnswered(status: Int?, device: String, userId: String?, consent: Boolean, resend: Boolean) {
        attributionInFlight = false
        if (!state.enabled || state.deviceId != device) return // wiped meanwhile: don't mark the new install as sent
        val settled = status != null && status in 200..499 && status != 429
        if (!settled) return
        if (status !in 200..299) HeraldLog.warn("Adivo refused the install attribution ($status); not retrying")
        if (!resend) {
            state.attributionStatus = if (status in 200..299) ATTRIBUTION_SENT else ATTRIBUTION_GAVE_UP
            state.attributionUserId = userId
        } else if (userId != null && userId != state.attributionUserId) {
            state.attributionResent = true
        }
        if (consent) state.attributionConsentSent = true
        state.save()
        // Identified, or consent given, while this request was in flight: the re-send goes now.
        sendAttribution()
    }

    // endregion

    // region messages

    /**
     * A Herald sync push: refreshes (with the usual ETag) unless another sync push did within
     * [SYNC_PUSH_DEBOUNCE_MS]. Never shows anything or logs a push interaction.
     */
    fun syncFromPush(done: () -> Unit = {}) {
        if (!state.enabled) return done()
        val now = clock()
        val last = lastSyncPushAt
        if (last != null && now >= last && now - last < SYNC_PUSH_DEBOUNCE_MS) {
            HeraldLog.debug("Sync push skipped: another one refreshed less than 30 s ago")
            return done()
        }
        lastSyncPushAt = now
        syncMessages(done)
    }

    /**
     * GET (no [change]) or PUT one change on `/api/v1/sdk/preferences` for the current user, off the SDK thread.
     * [done] gets the response body, or a [HeraldPreferencesException]: NotConfigured while the SDK is off,
     * NotIdentified, Http for a non-2xx answer, Network when the request didn't complete.
     */
    fun preferences(change: HeraldPreferences.OptOut?, enabled: Boolean = false, done: (Result<String>) -> Unit) {
        if (!state.enabled) return done(Result.failure(HeraldPreferencesException.NotConfigured()))
        val uid = state.userId ?: return done(Result.failure(HeraldPreferencesException.NotIdentified()))
        val headers = buildMap {
            put("x-herald-app-key", appKey)
            state.userToken?.let { put("x-herald-user-token", it) }
            if (change != null) put("Content-Type", "application/json")
        }
        val request = if (change == null) {
            HttpRequest("GET", "$endpoint/api/v1/sdk/preferences?userId=${encode(uid)}", headers)
        } else {
            val item = JSONObject().put("category", change.category).put("channel", change.channel).put("enabled", enabled)
            val body = JSONObject().put("userId", uid).put("preferences", JSONArray().put(item))
            HttpRequest("PUT", "$endpoint/api/v1/sdk/preferences", headers, body.toString())
        }
        background {
            val result = try {
                val response = transport.execute(request)
                if (response.status in 200..299) Result.success(response.body) else Result.failure(HeraldPreferencesException.Http(response.status))
            } catch (e: Exception) {
                Result.failure(HeraldPreferencesException.Network(e))
            }
            done(result)
        }
    }

    /**
     * Anonymous users sync too (as on iOS); the server returns empty lists for them. Identified without a token
     * on a server known to require one, it waits for [setUserToken] (which syncs) instead of collecting a 401.
     * The request runs off the SDK thread; [done] runs on the SDK thread once this sync (and any asked for while it
     * was in flight) has answered, or at once when there is nothing to do.
     */
    fun syncMessages(done: () -> Unit = {}) {
        if (!state.enabled || !remoteCollects) return done()
        if (syncing) {
            // A sync for a possibly different user is in flight: run once more when it answers.
            resyncRequested = true
            return done()
        }
        resyncRequested = false
        val uid = state.userId
        val sentToken = if (uid != null) state.userToken else null
        if (uid != null && sentToken == null && state.userTokenRequired) {
            HeraldLog.debug("Message sync waits for setUserToken")
            return done()
        }
        val device = deviceId
        val url = "$endpoint/api/v1/sdk/messages?deviceId=${encode(device)}" + (uid?.let { "&userId=${encode(it)}" } ?: "")
        val headers = buildMap {
            put("x-herald-app-key", appKey)
            sentToken?.let { put("x-herald-user-token", it) }
            state.etag?.let { put("If-None-Match", it) }
        }
        val request = HttpRequest("GET", url, headers)
        syncing = true
        background {
            val response = try {
                transport.execute(request)
            } catch (e: Exception) {
                HeraldLog.info("Message sync failed (${e.javaClass.simpleName}); using cached messages")
                null
            }
            runOnSdkThread {
                syncing = false
                // The user or device changed (identify, reset, wipeData) or the SDK was turned off meanwhile: not theirs.
                if (response != null && state.enabled && state.userId == uid && state.deviceId == device) {
                    handleSyncResponse(response, uid, sentToken)
                }
                if (resyncRequested) syncMessages(done) else done()
            }
        }
    }

    private fun handleSyncResponse(response: HttpResponse, uid: String?, sentToken: String?) {
        if (response.status == 200 || response.status == 304) lastSyncAt = clock()
        when (response.status) {
            304 -> HeraldLog.debug("Messages unchanged")
            200 -> {
                val payload = MessageParser.parse(response.body)
                    ?: return HeraldLog.warn("Message sync returned an unreadable body")
                state.etag = response.header("ETag")
                state.messagesBody = response.body
                // Accepted without a token: verification is not required (any more).
                if (uid != null && sentToken == null) state.userTokenRequired = false
                state.save()
                apply(payload)
            }
            401 -> if (uid != null && !isAppKeyRejection(response.body)) {
                state.userTokenRequired = true
                state.save()
                // Expected before the first setUserToken, which syncs again: not an error then.
                if (sentToken == null) {
                    HeraldLog.debug("Message sync needs a user token; waiting for setUserToken")
                } else {
                    HeraldLog.warn("Message sync got 401: Herald refused the user token")
                }
            } else {
                HeraldLog.warn("Message sync got 401: ${response.body.take(300)}")
            }
            else -> HeraldLog.warn("Message sync got ${response.status}: ${response.body.take(300)}")
        }
    }

    private fun apply(payload: MessagesPayload) {
        allBanners = payload.banners
        // Cached cards stay hidden while the SDK is disabled.
        publishCards(if (!state.enabled) emptyList() else payload.contentCards.filter { !it.dismissed && it.id !in state.dismissedCardIds })
        engine.messages = payload.inAppMessages
        // Only a body that carries `experiences` replaces them; one without (older server) keeps the cached values.
        payload.experiences?.takeIf { it != experiences.value }?.let { e ->
            experiences.value = e
            state.experiencesJson = toJsonValue(e.mapValues { (_, v) -> mapOf("variant" to v.variant, "value" to v.value) }).toString()
        }
        val ids = payload.inAppMessages.map { it.id }.toSet()
        if (state.undeliveredIds.retainAll(ids)) state.save()
    }

    /**
     * Every card list goes out through here: expired cards are dropped, and a refresh is scheduled for when the
     * soonest remaining one expires, so an open feed loses it without a sync. Same rule as iOS.
     */
    private fun publishCards(cards: List<ContentCard>) {
        val now = clock()
        val live = cards.filter { it.expiresAt == null || it.expiresAt > now }
        contentCards.value = live
        // Banners follow every card publish, so they get the same enable, user and expiry changes. Same rule as iOS.
        banners.value = if (!state.enabled) emptyList() else allBanners.filter { it.expiresAt == null || it.expiresAt > now }
        scheduleCardRefresh?.invoke(live.mapNotNull { it.expiresAt }.minOrNull()?.let { it - now })
    }

    /** Drops cards that expired since the last publish (the facade calls it at the scheduled time). */
    fun refreshCards() = publishCards(contentCards.value)

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

    // endregion

    // region content cards

    /** Logged once per card per session, however many feeds show it (persisted with the session), as on iOS. */
    fun logCardImpression(cardId: String) {
        if (!state.enabled) return
        val card = updateCard(cardId) { it.copy(viewed = true) } ?: return
        ensureSession(clock()) // a timed-out session ends first, clearing the set
        if (cardId in state.impressedCardIds) return
        logInteraction(card.id, "content_card", "impression", card.decisionId)
        state.impressedCardIds.add(cardId)
        state.save()
    }

    fun logCardClick(cardId: String) {
        val card = updateCard(cardId) { it.copy(clicked = true) } ?: return
        logInteraction(card.id, "content_card", "click", card.decisionId)
    }

    fun logCardDismissal(cardId: String) {
        val card = contentCards.value.firstOrNull { it.id == cardId } ?: return
        state.dismissedCardIds.add(cardId)
        state.save()
        publishCards(contentCards.value.filterNot { it.id == cardId })
        logInteraction(card.id, "content_card", "dismiss", card.decisionId)
    }

    /** `video_play` when a card's video starts, `video_complete` when it reaches the end. */
    fun logCardVideo(cardId: String, completed: Boolean) {
        val card = contentCards.value.firstOrNull { it.id == cardId } ?: return
        logInteraction(card.id, "content_card", if (completed) "video_complete" else "video_play", card.decisionId)
    }

    private fun updateCard(cardId: String, change: (ContentCard) -> ContentCard): ContentCard? {
        val card = contentCards.value.firstOrNull { it.id == cardId }
            ?: return null.also { HeraldLog.warn("Unknown content card $cardId") }
        publishCards(contentCards.value.map { if (it.id == cardId) change(it) else it })
        return card
    }

    /** Queues an interaction; false when the ids break server limits (nothing is queued). Same rule as iOS. */
    private fun logInteraction(messageId: String, kind: String, action: String, decisionId: String?, buttonId: String? = null): Boolean {
        val decision = decisionId?.takeIf { it.isNotEmpty() }
        val problem = Validation.length("messageId", messageId, 1, Validation.MAX_MESSAGE_ID)
            ?: buttonId?.let { Validation.length("buttonId", it, 1, Validation.MAX_MESSAGE_ID) }
            ?: decision?.let { Validation.length("decisionId", it, 1, Validation.MAX_MESSAGE_ID) }
        if (problem != null) {
            reject("interaction", problem)
            return false
        }
        enqueue("interaction") {
            put("messageId", messageId).put("kind", kind).put("action", action)
                .putOpt("decisionId", decision).putOpt("buttonId", buttonId)
        }
        return true
    }

    // endregion

    // region banners

    /** Logged once per banner per session, however many views show it (the card set: both are Herald message ids). */
    fun logBannerImpression(banner: Banner) {
        if (!state.enabled) return
        ensureSession(clock())
        if (banner.id in state.impressedCardIds || !logInteraction(banner.id, "banner", "impression", banner.decisionId)) return
        state.impressedCardIds.add(banner.id)
        state.save()
    }

    fun logBannerClick(banner: Banner) {
        if (!state.enabled) return
        logInteraction(banner.id, "banner", "click", banner.decisionId)
    }

    /** Banners stay fresh while the app is open: a sync when the last one is [BANNER_SYNC_INTERVAL_MS] old. */
    fun syncIfStale() {
        val last = lastSyncAt ?: return
        if (state.enabled && clock() - last >= BANNER_SYNC_INTERVAL_MS) syncMessages()
    }

    // endregion

    // region in-app

    /**
     * Evaluates a trigger, as on iOS: the winning message joins the pending list and shows as soon as nothing
     * else is on screen, the minimum interval has passed and the app is in the foreground.
     */
    fun trigger(event: TriggerEvent) {
        if (!state.enabled) return
        val message = engine.candidate(event) ?: return
        if (message.id !in state.undeliveredIds) {
            state.undeliveredIds.add(message.id)
            state.save()
        }
        showPendingIfPossible()
    }

    /** Shows the highest-priority pending message now, ignoring the minimum interval (the delegate is still asked). */
    fun showNext(): Boolean {
        waitingTooltipIds.clear()
        return showPendingIfPossible(ignoringInterval = true)
    }

    /**
     * Offers the highest-priority pending message (ties: the oldest) when one may show now; otherwise it stays
     * pending. Called on triggers, foreground, every activity resume, after a message closes, and when the
     * minimum interval runs out. The delegate is asked here, at display time: LATER keeps the message pending
     * for the next of these, DISCARD drops it. Returns true when the message was handed to the presenter.
     */
    fun showPendingIfPossible(ignoringInterval: Boolean = false): Boolean {
        if (!state.enabled || !foreground || engine.onScreen != null) return false
        val pending = state.undeliveredIds.mapNotNull { id -> engine.messages.firstOrNull { it.id == id } }
            .filter { engine.isLive(it) && engine.isEligible(it) }
        if (pending.size != state.undeliveredIds.size) {
            state.undeliveredIds.retainAll(pending.map { it.id }.toSet())
            state.save()
        }
        val message = engine.best(pending.filter { it.id !in waitingTooltipIds }) ?: return false
        if (!ignoringInterval && !engine.intervalElapsed()) {
            scheduleShowRetry?.invoke(engine.intervalRemainingMs())
            return false
        }
        val decision = try {
            val ask = { delegate()?.shouldDisplay(message) ?: InAppDisplayDecision.DISPLAY }
            // Blocks the SDK thread while the main thread answers, as the delegate is MainActor on iOS.
            if (mainDispatcher == null) ask() else runBlocking(mainDispatcher) { ask() }
        } catch (e: Exception) {
            HeraldLog.error("InAppMessageDelegate threw; displaying", e)
            InAppDisplayDecision.DISPLAY
        }
        return when (decision) {
            InAppDisplayDecision.DISPLAY -> {
                present(message)
                true
            }
            InAppDisplayDecision.LATER -> false
            InAppDisplayDecision.DISCARD -> {
                HeraldLog.debug("In-app message ${message.id} discarded by delegate")
                state.undeliveredIds.remove(message.id)
                state.save()
                false
            }
        }
    }

    private fun present(message: InAppMessage) {
        engine.beginPresenting(message)
        clickedOnScreen = false
        val handedOver = try {
            display?.invoke(message) ?: false
        } catch (e: Exception) {
            HeraldLog.error("In-app display failed", e)
            false
        }
        if (!handedOver) presentFailed(message)
    }

    /** The presenter showed the message: only now is it marked shown and the interval started. */
    fun presentAccepted(message: InAppMessage) {
        // Stale confirmation (reset or user switch since the hand-off): ignore.
        if (engine.onScreen?.id != message.id) return
        engine.recordShown(message)
        state.lastDisplayAt = engine.lastDisplayAt
        state.undeliveredIds.remove(message.id)
        state.save()
    }

    /** Nothing could draw the message: free the screen and keep it for the next activity resume. */
    fun presentFailed(message: InAppMessage) {
        if (engine.onScreen?.id != message.id) return
        engine.markDismissed()
        if (message.id !in state.undeliveredIds) {
            state.undeliveredIds.add(message.id)
            state.save()
        }
        if (message.type == InAppMessageType.TOOLTIP) {
            waitingTooltipIds.add(message.id)
            showPendingIfPossible()
        }
    }

    /**
     * The activity showing the message was destroyed before the user dismissed it (rotation, finish):
     * free the screen, log nothing, undo the display and keep the message for the next activity resume.
     */
    fun presenterGone(message: InAppMessage) {
        if (engine.onScreen?.id != message.id) return
        engine.markDismissed()
        engine.revertShown(message)
        state.lastDisplayAt = engine.lastDisplayAt
        if (message.id !in state.undeliveredIds) state.undeliveredIds.add(message.id)
        state.save()
    }

    /** Debug and preview only: replaces the cards and in-app messages in memory, without persisting. */
    fun debugLoadMessages(body: String): Boolean {
        val payload = MessageParser.parse(body) ?: return false
        apply(payload)
        return true
    }

    /** Debug and preview only: presents a loaded in-app message now, skipping triggers, eligibility and interval. */
    fun debugShowInAppMessage(messageId: String): Boolean {
        if (engine.onScreen != null) return false
        val message = engine.messages.firstOrNull { it.id == messageId } ?: return false
        present(message)
        return true
    }

    fun onInAppImpression(message: InAppMessage) {
        if (impressedId == message.id) return
        impressedId = message.id
        logInteraction(message.id, "in_app", "impression", message.decisionId)
    }

    fun onInAppVideo(message: InAppMessage, completed: Boolean) =
        logInteraction(message.id, "in_app", if (completed) "video_complete" else "video_play", message.decisionId)

    fun onInAppClick(message: InAppMessage, buttonId: String?) {
        clickedOnScreen = true
        if (buttonId != null) {
            logInteraction(message.id, "in_app", "button", message.decisionId, buttonId)
        } else {
            logInteraction(message.id, "in_app", "click", message.decisionId)
        }
    }

    /** [byPerson] is false when the message couldn't be drawn: it leaves the screen and no dismissal is logged. */
    fun onInAppDismiss(message: InAppMessage, byPerson: Boolean = true) {
        if (engine.onScreen?.id != message.id) return
        engine.markDismissed()
        impressedId = null
        if (byPerson && !clickedOnScreen) logInteraction(message.id, "in_app", "dismiss", message.decisionId)
        showPendingIfPossible()
    }

    val pendingIds: List<String> get() = state.undeliveredIds.toList()

    // endregion

    // region push

    /** [buttonId] is the notification action the user tapped; it logs a `button` interaction after the open. */
    fun onPushOpened(messageId: String, decisionId: String?, buttonId: String? = null) {
        if (!state.enabled) return
        // The system redelivers the original intent extras after recreation; count each decision's open once.
        // Without a decisionId there is no per-send key (a messageId can repeat across sends), so no dedupe.
        if (decisionId != null) {
            if (decisionId in state.recentPushOpens) return
            state.recentPushOpens.add(decisionId)
            while (state.recentPushOpens.size > MAX_RECENT_OPENS) state.recentPushOpens.removeAt(0)
            state.save()
        }
        openedFromPush = true // after the dedupe: a redelivered intent (restored task) isn't a launch from a push
        logInteraction(messageId, "push", "open", decisionId)
        if (buttonId != null) logInteraction(messageId, "push", "button", decisionId, buttonId)
        if (foreground) trigger(TriggerEvent(TriggerType.PUSH_OPEN)) else pushOpenTriggerDue = true
    }

    fun setLocation(latitude: Double, longitude: Double) {
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return HeraldLog.warn("setLocation ignored: out of range")
        setAttributes(mapOf("\$latitude" to latitude, "\$longitude" to longitude))
    }

    // endregion

    companion object {
        private val SCHEMA_VERSION = Regex("^[1-9][0-9]*-(0|[1-9][0-9]*)-(0|[1-9][0-9]*)$")
        const val SDK_NAME = "herald-android"
        const val QUEUE_CAP = 1000
        const val MAX_BATCH_EVENTS = 100
        const val MAX_BATCH_BYTES = 512 * 1024
        const val MAX_EVENT_BYTES = 32 * 1024
        const val MAX_RECENT_OPENS = 50
        const val SYNC_PUSH_DEBOUNCE_MS = 30_000L
        const val BANNER_SYNC_INTERVAL_MS = 30 * 60_000L
        const val CONFIG_FETCH_INTERVAL_MS = 3_600_000L
        val DELIVERY_TYPES = setOf("push_token", "subscription")
        val GEOFENCE_EVENTS = setOf("${'$'}geofence_enter", "${'$'}geofence_exit")
        const val ATTRIBUTION_SENT = "sent"
        const val ATTRIBUTION_GAVE_UP = "gave_up"
        const val ATTRIBUTION_WINDOW_MS = 7 * 86_400_000L
        private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
    }
}
