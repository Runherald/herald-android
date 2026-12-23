package com.herald.sdk

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.herald.sdk.internal.AndroidDeviceContext
import com.herald.sdk.internal.ExperienceVariant
import com.herald.sdk.internal.ForegroundTracker
import com.herald.sdk.internal.HandledTaps
import com.herald.sdk.internal.HeraldCore
import com.herald.sdk.internal.HeraldLog
import com.herald.sdk.internal.HttpUrlConnectionTransport
import com.herald.sdk.internal.InstallReferrer
import com.herald.sdk.internal.PendingCalls
import com.herald.sdk.internal.PushPermissionRequest
import com.herald.sdk.internal.StateStore
import com.herald.sdk.internal.TapToken
import com.herald.sdk.push.ExternalPush
import com.herald.sdk.push.HeraldPushPayload
import com.herald.sdk.push.PushTokenSource
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resumeWithException
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The Herald SDK entry point. Every call is safe from any thread, returns immediately, and never
 * throws: work runs in order on one background thread and errors are logged.
 */
object Herald {
    const val SDK_VERSION: String = BuildConfig.SDK_VERSION

    /** Request code used by [requestPushAuthorization]. */
    @Deprecated("The SDK reads the permission answer on resume; apps no longer forward results. Will be removed.")
    const val PUSH_PERMISSION_REQUEST_CODE: Int = 0x4E58

    private val _contentCards = MutableStateFlow<List<ContentCard>>(emptyList())

    /** The current user's content cards, unexpired and not dismissed, in server order. */
    val contentCards: StateFlow<List<ContentCard>> = _contentCards.asStateFlow()

    private val _banners = MutableStateFlow<List<Banner>>(emptyList())

    /** The current user's banners, one per placement, unexpired. */
    val banners: StateFlow<List<Banner>> = _banners.asStateFlow()

    private val _heraldId = MutableStateFlow<String?>(null)
    private val _experiences = MutableStateFlow<Map<String, ExperienceVariant>>(emptyMap())

    /**
     * The identified person's User ID (`XXXX-XXXX`), which support can search on People. Show it on a settings or
     * help screen labeled "Support ID". Null until the first batch after [identify] is accepted, and again after
     * [reset] or identifying another user. Cached across launches once [configure] has loaded it.
     */
    @JvmStatic
    val heraldId: String? get() = _heraldId.value

    /** Decides whether a triggered in-app message shows now, later or never. */
    @Volatile
    var inAppMessageDelegate: InAppMessageDelegate? = null

    /** Draws in-app messages. herald-ui installs its default; set your own to replace it. */
    @Volatile
    var inAppMessagePresenter: InAppMessagePresenter? = null
        set(value) {
            field = value
            if (value != null) submit { it.showPendingIfPossible() } // re-offer pending messages, as on iOS
        }

    /**
     * Opens Herald deep links: push taps, card clicks and in-app button and body clicks. Return true when the app
     * handled the link; when null or returning false, the SDK opens a link with a scheme with ACTION_VIEW. Links with
     * a blocked scheme (`file:`, `content:`, `javascript:`, `data:`, `about:`, `blob:`, `intent:`) never reach it;
     * a link without a scheme (`/plans/1`) reaches only this handler. Called on the thread that opens the link, the
     * main thread for taps and clicks.
     */
    @Volatile
    var deepLinkHandler: ((String) -> Boolean)? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile
    private var scope: CoroutineScope? = null

    /** Read and written only on the SDK thread. */
    private var core: HeraldCore? = null

    /** Calls made before [configure]; replayed in order once it runs. */
    private val pending = PendingCalls<(HeraldCore?) -> Unit>()

    /** Main thread only: the prompt [requestPushAuthorization] showed; its answer is read when it closes. */
    private val pushPermission = PushPermissionRequest()

    @Volatile
    private var appContext: Context? = null

    /** What [configure] was given, for Herald's own modules (herald-geofence); null before it runs. */
    @HeraldModuleApi
    @Volatile
    var moduleConfig: HeraldModuleConfig? = null
        private set

    @Volatile
    private var options = HeraldOptions()
    private var flushTicker: Job? = null

    /** SDK thread only: wakes the core when the in-app minimum interval runs out. */
    private var showRetry: Job? = null

    /** SDK thread only: drops content cards when the soonest one expires. */
    private var cardRefresh: Job? = null
    private val foregroundTracker = ForegroundTracker()

    @Volatile
    private var currentActivity: WeakReference<Activity>? = null

    /**
     * Starts the SDK. Call once, from `Application.onCreate`. Later calls are ignored. Calls made before it
     * (up to 1,000) are kept and applied, in order, once it runs.
     * [endpoint] is your Herald base URL, for example `https://herald.example.com`.
     */
    @JvmStatic
    @JvmOverloads
    @OptIn(HeraldModuleApi::class)
    fun configure(context: Context, appKey: String, endpoint: String, options: HeraldOptions = HeraldOptions()) {
        guard("configure") {
            synchronized(this) {
                if (scope != null) return@guard HeraldLog.warn("Herald.configure called more than once; ignored")
                HeraldLog.level = options.logLevel
                this.options = options
                val app = context.applicationContext
                appContext = app
                moduleConfig = HeraldModuleConfig(app, appKey, endpoint.trimEnd('/'))
                val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "herald-sdk").apply { isDaemon = true } }
                    .asCoroutineDispatcher()
                val handler = CoroutineExceptionHandler { _, e -> HeraldLog.error("Herald internal error", e) }
                val newScope = CoroutineScope(SupervisorJob() + dispatcher + handler)
                scope = newScope
                // File reads happen here, off the caller's thread; later calls queue behind this one.
                // finally: buffered calls must never stay stuck, even if this launch fails.
                try {
                    newScope.launch {
                        val deviceContext = AndroidDeviceContext(app)
                        val dir = StateStore.storageDir(app)
                        // Read here, so a notification tap never reads the file on the main thread; a failure only affects taps.
                        try {
                            TapToken.get(dir)
                        } catch (e: Exception) {
                            HeraldLog.error("Could not read the notification tap token", e)
                        }
                        core = HeraldCore(
                            dir = dir,
                            appKey = appKey,
                            endpoint = endpoint,
                            options = options,
                            transport = HttpUrlConnectionTransport(),
                            contextProvider = deviceContext::snapshot,
                            sdkVersion = SDK_VERSION,
                            bundleId = app.packageName,
                            contentCards = _contentCards,
                            banners = _banners,
                            heraldId = _heraldId,
                            experiences = _experiences,
                            mainDispatcher = Dispatchers.Main.immediate,
                            onRemoteConfigVersion = { remoteConfigVersion = it },
                            installReferrer = { InstallReferrer.read(app) },
                        ).also {
                            it.display = ::display
                            it.dismissDisplay = ::dismissDisplay
                            it.delegate = { inAppMessageDelegate }
                            it.scheduleShowRetry = ::scheduleShowRetry
                            it.scheduleCardRefresh = ::scheduleCardRefresh
                            it.requestPushToken = { PushTokenSource.request?.invoke() }
                            it.runOnSdkThread = { block -> submit { block() } }
                        }
                    }
                } finally {
                    pending.start { block -> newScope.launch { runCall(block) } }
                }
                submit { it.fetchConfig() } // after the buffered calls, so none waits on the network
                submit { it.sendAttribution() }
                submit { it.retryPushUnsubscribe() }
                (app as? Application)?.registerActivityLifecycleCallbacks(lifecycle)
            }
        }
    }

    // Identity

    @JvmStatic
    @JvmOverloads
    fun identify(userId: String, traits: Map<String, Any?> = emptyMap()) = submit { it.identify(userId, traits) }

    /**
     * Identity verification token for the identified user (hex HMAC-SHA256 of the user id, from your server).
     * Call it after [identify]: identifying a different user clears the token.
     */
    @JvmStatic
    fun setUserToken(token: String?) = submit { it.setUserToken(token) }

    /**
     * Logs the user out: anonymous again on this device, with a new session. Clears the user id, token,
     * cards and in-app messages and sends the push token again. Device id stays.
     */
    @JvmStatic
    fun reset() = submit { it.reset() }

    // Experiences

    /**
     * The person's value for an experience set up in the Herald console (for example "onboarding_flow"),
     * from the last sync, so it works offline. Null before the first sync, for an unknown key, and for people who aren't
     * signed in (unless a winner was made the default): keep your app's own default then. Reading a value reports
     * `experience_viewed` once per session, so only people who saw a variant count toward its results.
     */
    @JvmStatic
    fun experience(key: String): Map<String, Any?>? {
        val entry = _experiences.value[key] ?: return null
        submit { it.experienceViewed(key, entry.variant) }
        return entry.value
    }

    // Events

    /** [schemaVersion] names the event schema version to check the event against (e.g. "1-0-0"); null means the latest. */
    @JvmStatic
    @JvmOverloads
    fun track(
        event: String,
        properties: Map<String, Any?> = emptyMap(),
        schemaVersion: String? = null,
    ) = submit { it.track(event, properties, schemaVersion) }

    /**
     * Reports a push your app sent itself (from its own backend, Firebase or another service) so Herald's push
     * limit counts it. Pass the same [messageId] your backend reports to `POST /api/v1/events`, so the push counts
     * once. Never include the push's title or body.
     */
    @JvmStatic
    @JvmOverloads
    fun trackExternalPush(messageId: String? = null, category: ExternalPushCategory = ExternalPushCategory.OTHER, source: String? = null) =
        submit { it.trackExternalPush(messageId, category, source, automatic = false) }

    /**
     * Records an FCM message that is not from Herald as `$external_push` when it carries a notification (with
     * `trackExternalPushes` on). herald-fcm's `HeraldMessagingService` calls this; call it from `onMessageReceived`
     * only in your own FirebaseMessagingService.
     */
    @JvmStatic
    fun handleExternalPush(data: Map<String, String>, hasNotification: Boolean, fcmMessageId: String?) {
        val (messageId, category) = ExternalPush.capture(data, hasNotification, fcmMessageId) ?: return
        submit { it.trackExternalPush(messageId, category, null, automatic = true) }
    }

    @JvmStatic
    @JvmOverloads
    fun screen(name: String, properties: Map<String, Any?> = emptyMap()) = submit { it.screen(name, properties) }

    @JvmStatic
    @JvmOverloads
    fun trackPurchase(
        productId: String,
        price: Double,
        currency: String,
        quantity: Int = 1,
        properties: Map<String, Any?> = emptyMap(),
    ) = submit { it.trackPurchase(productId, price, currency, quantity, properties) }

    /** Value: String, Number, Boolean, null, or a List of String. Keys up to 255 characters. */
    @JvmStatic
    fun setAttribute(key: String, value: Any?) = submit { it.setAttributes(mapOf(key to value)) }

    @JvmStatic
    fun setAttributes(attributes: Map<String, Any?>) = submit { it.setAttributes(attributes) }

    @JvmStatic
    fun setEmail(email: String?) = submit { it.setAttributes(mapOf("\$email" to email)) }

    @JvmStatic
    fun setPhone(phone: String?) = submit { it.setAttributes(mapOf("\$phone" to phone)) }

    @JvmStatic
    fun setSubscription(channel: SubscriptionChannel, state: SubscriptionState) = submit { it.setSubscription(channel, state) }

    /** Location the app chose to share. The SDK never reads location itself. */
    @JvmStatic
    fun setLocation(latitude: Double, longitude: Double) = submit { it.setLocation(latitude, longitude) }

    // Preferences

    /**
     * The signed-in person's message preferences, for an in-app preference screen. Throws only
     * [HeraldPreferencesException]: NotIdentified before [identify], Network offline, Invalid for a malformed reply.
     */
    @JvmStatic
    suspend fun getPreferences(): HeraldPreferences = HeraldPreferences.parse(preferences(null, false))

    /**
     * Turns a category on or off on a channel for the signed-in person. [category] is a key from [getPreferences]
     * or "*" (every category); [channel] is "push", "email", "sms" or "*" (every channel). Herald never sends a
     * category on a channel the person turned off (transactional messages always go).
     */
    @JvmStatic
    suspend fun setPreference(category: String, channel: String, enabled: Boolean) {
        preferences(HeraldPreferences.OptOut(category, channel), enabled)
    }

    private suspend fun preferences(change: HeraldPreferences.OptOut?, enabled: Boolean): String =
        suspendCancellableCoroutine { continuation ->
            // core is null when configure's launch failed: answer rather than leave the caller waiting.
            val sent = tryRun { core ->
                if (core == null) continuation.resumeWithException(HeraldPreferencesException.NotConfigured())
                else core.preferences(change, enabled) { continuation.resumeWith(it) }
            }
            if (!sent) continuation.resumeWithException(HeraldPreferencesException.NotConfigured())
        }

    // Delivery and privacy

    /** Sends queued events now (subject to retry backoff). */
    @JvmStatic
    fun flush() = submit { it.flush() }

    /**
     * The SDK's on/off state as of the latest `setEnabled` / `wipeData` call (calls apply in order, so that is
     * where the SDK ends up); null until one is made in this process, when the marker on disk answers.
     */
    @Volatile
    internal var enabledState: Boolean? = null

    /**
     * Whether the SDK is on: false after `setEnabled(false)` or `wipeData()` until `setEnabled(true)`. Reflects
     * those calls at once and otherwise reads the opt-out from disk, so it works before [configure] (herald-fcm
     * checks it before showing a Herald push). Cheap and safe from any thread.
     */
    @JvmStatic
    fun isEnabled(context: Context): Boolean = isEnabled { StateStore.storageDir(context) }

    internal fun isEnabled(dir: () -> File): Boolean = enabledState ?: !StateStore.isDisabled(dir())

    /**
     * Whether Android may show Live Updates (Live Activity campaigns on Android) as promoted notifications, with a
     * status bar chip and a place at the top of the lock screen: `NotificationManager.canPostPromotedNotifications()`.
     * False below Android 16 (API 36), before [configure], or when the user turned it off for the app. herald-fcm
     * still shows the Live Update as an ongoing notification then.
     */
    @JvmStatic
    fun canPostLiveUpdates(): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        val manager = appContext?.getSystemService(NotificationManager::class.java) ?: return false
        return manager.canPostPromotedNotifications()
    }

    /**
     * false stops all collection, sending and message display until set back to true. Persisted. Turning it off
     * first sends a push unsubscribe for this device (kept and retried at launch until Herald answers), so Herald
     * stops sending it pushes (herald-fcm also stops showing them), and hides cached content cards until it is
     * turned back on. Turning it back on
     * re-sends the stored push token and a push `subscribed` when notifications are enabled.
     */
    @JvmStatic
    fun setEnabled(enabled: Boolean) {
        if (trySubmit { it.setEnabled(enabled) }) enabledState = enabled
    }

    /**
     * Deletes every piece of SDK data on the device, including queued events and cached cards, and disables the
     * SDK. First sends a push unsubscribe for this device, as `setEnabled(false)` does; only that request is kept
     * until it is sent. Call `setEnabled(true)` to start again with a new device id.
     */
    @JvmStatic
    fun wipeData() {
        val wiping = trySubmit { core ->
            core.wipeData()
            // herald-fcm's Live Update state; the geofence cache sits with the core's files, which the core deletes.
            appContext?.getSharedPreferences("herald_live_updates", Context.MODE_PRIVATE)?.edit()?.clear()?.apply()
        }
        if (wiping) enabledState = false
    }

    /** The version of the remote SDK settings in use (cached or fetched), for debugging; null before any was fetched. */
    @Volatile
    var remoteConfigVersion: String? = null
        private set

    // Consent

    /**
     * Records the lawful basis your app collects data under, for your compliance records. Persisted and sent in each
     * batch until [clearConsent]. It doesn't change what the SDK collects. [documentId] and [documentVersion] (your
     * policy or terms) are at most 100 characters.
     */
    @JvmStatic
    @JvmOverloads
    fun setConsent(basis: ConsentBasis, documentId: String? = null, documentVersion: String? = null) =
        submit { it.setConsent(basis, documentId, documentVersion) }

    /** Stops sending the consent record. */
    @JvmStatic
    fun clearConsent() = submit { it.clearConsent() }

    /**
     * Whether the person agreed to ad tracking, sent as `trackingConsent` with install attribution (`adivoKey`).
     * False until your app passes true; persisted. The SDK never reads the advertising ID.
     */
    @JvmStatic
    fun setAdTrackingConsent(consent: Boolean) = submit { it.setAdTrackingConsent(consent) }

    // Push

    /**
     * Shows the Android 13+ notification permission prompt when it has not been granted, and records the push
     * subscription: opted_in when allowed (sent once the FCM token exists), unsubscribed when denied (sent at
     * once). Below Android 13, or when already granted, it records whether notifications are enabled.
     * Call from the main thread.
     */
    @JvmStatic
    fun requestPushAuthorization(activity: Activity) {
        guard("requestPushAuthorization") {
            if (Build.VERSION.SDK_INT < 33 ||
                activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            ) {
                return@guard submit { it.recordPushAuthorization(notificationsEnabled(activity)) }
            }
            // The prompt pauses this activity; its answer is read on the next resume (see lifecycle).
            pushPermission.requested()
            val app = activity.applicationContext
            submit {
                // From now on the device context reports denied (not not_determined) while it is not granted.
                AndroidDeviceContext.pushPermissionMarker(app).apply { parentFile?.mkdirs() }.createNewFile()
            }
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PUSH_PERMISSION_REQUEST_CODE)
        }
    }

    /** For Herald's own modules (herald-ui): this install has shown the notification permission prompt before. */
    @HeraldModuleApi
    fun pushPermissionRequested(context: Context): Boolean = AndroidDeviceContext.pushPermissionMarker(context).exists()

    /** The FCM registration token. */
    @JvmStatic
    fun setPushToken(token: String) = submit { it.setPushToken(token) }

    /**
     * Call from the activity that receives notification taps (`onCreate` and `onNewIntent`).
     * Logs the open, evaluates `push_open` in-app triggers and opens the deep link.
     * Returns true for an intent with Herald's message extras that also carries either this install's tap token
     * (herald-fcm and [HeraldPushPayload.putInto] add it) or a non-empty `google.message_id` extra (the system adds it
     * when it draws an FCM notification message while the app is in the background). Any other intent with Herald's
     * extras is ignored. The `google.message_id` path can be forged: another app on the device can send your exported
     * launcher activity such an intent, which logs a fake open and routes its link through [deepLinkHandler]. The
     * blocked schemes are still refused.
     */
    @JvmStatic
    fun handleNotificationIntent(intent: Intent?): Boolean = try {
        val payload = HeraldPushPayload.fromIntent(intent)
        if (payload == null) {
            false
        } else if (!isHeraldTap(intent?.getStringExtra(HeraldPushPayload.KEY_TAP_TOKEN), intent?.getStringExtra(FCM_MESSAGE_ID), appContext?.let(::tapTokenDir))) {
            HeraldLog.warn("Ignored a notification intent without this app's Herald tap token")
            false
        } else if (intent != null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
            // Reopened from Recents: Android hands back the task's original intent, extras and all. That tap was
            // already handled when it happened, so nothing is logged or opened again.
            true
        } else {
            intent?.removeExtra(HeraldPushPayload.KEY_TAP_TOKEN)
            // Remove the extras so a re-delivered intent (rotation, recreation) is not counted twice.
            intent?.removeExtra(HeraldPushPayload.KEY_DECISION_ID)
            intent?.removeExtra(HeraldPushPayload.KEY_MESSAGE_ID)
            intent?.removeExtra(HeraldPushPayload.KEY_DEEPLINK)
            val actionId = intent?.getStringExtra(HeraldPushPayload.KEY_ACTION_ID)?.takeIf { it.isNotEmpty() }
            intent?.removeExtra(HeraldPushPayload.KEY_ACTION_ID)
            cancelNotification(intent)
            val messageId = payload.messageId ?: payload.decisionId ?: return false
            // Not new when Android killed the app and restored its screen: the original intent is back, extras and all.
            val restored = payload.decisionId != null &&
                appContext?.let { HandledTaps.isNew(tapTokenDir(it), "${payload.decisionId}|${actionId.orEmpty()}") } == false
            if (!restored) {
                submit { it.onPushOpened(messageId, payload.decisionId, actionId) }
                payload.deeplink?.let { openUrl(it, "push") }
            }
            true
        }
    } catch (e: Exception) {
        HeraldLog.error("handleNotificationIntent failed", e)
        false
    }

    /**
     * Handles a Herald sync push: a data-only FCM message (`herald_sync` = "1") Herald sends after it writes
     * new cards or in-app messages for the user. Refreshes cards and in-app messages (with the usual ETag
     * check; nothing happens while the SDK is disabled) and returns true; returns false for other messages.
     * A sync push never shows a notification and is never logged as an open. One that arrives within 30 s of
     * the last refreshed one is skipped. Off the main thread (as in `onMessageReceived`) it returns only once
     * the refresh has finished, or after 8 s at most, so FCM does not stop the process
     * mid-refresh; on the main thread, or before [configure], it starts the refresh and returns at once.
     * herald-fcm's `HeraldMessagingService` calls this for you; call it from `onMessageReceived` only in
     * your own FirebaseMessagingService.
     */
    @JvmStatic
    fun handleRemoteMessage(data: Map<String, String>): Boolean {
        if (!HeraldPushPayload.isSync(data)) return false
        if (scope == null || Looper.getMainLooper()?.isCurrentThread == true) {
            submit { it.syncFromPush() }
            return true
        }
        val done = CountDownLatch(1)
        submit { core ->
            try {
                core.syncFromPush { done.countDown() }
            } catch (e: Exception) {
                done.countDown()
                throw e
            }
        }
        if (!done.await(SYNC_PUSH_WAIT_MS, TimeUnit.MILLISECONDS)) HeraldLog.info("Sync push refresh still running after ${SYNC_PUSH_WAIT_MS} ms")
        return true
    }

    /** FCM gives `onMessageReceived` about 10 s; [handleRemoteMessage] waits for the refresh at most this long. */
    private const val SYNC_PUSH_WAIT_MS = 8_000L

    /** The tap token lives with the SDK's other files, out of Auto Backup, so a restore never carries it to another device. */
    private fun tapTokenDir(context: Context) = StateStore.storageDir(context)

    /** This install's notification tap token, or null before [configure] when no [context] is given. */
    internal fun tapToken(context: Context? = null): String? {
        val ctx = context?.applicationContext ?: appContext ?: return null
        return TapToken.get(tapTokenDir(ctx))
    }

    /**
     * A tap herald-fcm drew carries the tap token. A background FCM notification message is drawn by the system,
     * which puts the message's extras plus [FCM_MESSAGE_ID] (never the token) on the launch intent.
     */
    internal fun isHeraldTap(presentedToken: String?, fcmMessageId: String?, dir: File?): Boolean =
        !fcmMessageId.isNullOrEmpty() || (dir != null && TapToken.matches(dir, presentedToken))

    /** The extra the system adds to the launch intent when the user taps a notification FCM drew itself. */
    private const val FCM_MESSAGE_ID = "google.message_id"

    /** Action-button taps do not auto-cancel a notification, so clear the one the tap came from. */
    private fun cancelNotification(intent: Intent?) {
        val id = intent?.getIntExtra(HeraldPushPayload.KEY_NOTIFICATION_ID, Int.MIN_VALUE) ?: return
        if (id == Int.MIN_VALUE) return
        intent.removeExtra(HeraldPushPayload.KEY_NOTIFICATION_ID)
        val manager = appContext?.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        manager?.cancel(HeraldPushPayload.NOTIFICATION_TAG, id)
    }

    // Content cards

    /** Fetches the latest cards and in-app messages now. Sync also happens at session start and on identify. */
    @JvmStatic
    fun refreshContentCards() = submit { it.syncMessages() }

    @JvmStatic
    fun logImpression(card: ContentCard) = submit { it.logCardImpression(card.id) }

    @JvmStatic
    fun logClick(card: ContentCard) = submit { it.logCardClick(card.id) }

    @JvmStatic
    fun logDismissal(card: ContentCard) = submit { it.logCardDismissal(card.id) }

    /** Only for custom displays (herald-ui logs these): the card's video started playing. */
    @JvmStatic
    fun logVideoPlay(card: ContentCard) = submit { it.logCardVideo(card.id, completed = false) }

    /** Only for custom displays (herald-ui logs these): the card's video played to the end. */
    @JvmStatic
    fun logVideoComplete(card: ContentCard) = submit { it.logCardVideo(card.id, completed = true) }

    // Banners

    /**
     * The banner for [placement] (such as `"home_top"`), or null when there is none for this person. Banners sync at
     * launch, when a session starts and every 30 minutes while the app is open.
     */
    @JvmStatic
    fun banner(placement: String): Banner? {
        val now = System.currentTimeMillis()
        return banners.value.firstOrNull { it.placement == placement && (it.expiresAt == null || it.expiresAt > now) }
    }

    /** Only for custom displays (`BannerView` logs these): the banner was shown. Logged once per banner per session. */
    @JvmStatic
    fun logImpression(banner: Banner) = submit { it.logBannerImpression(banner) }

    /** Only for custom displays (`BannerView` logs these): the banner was tapped. */
    @JvmStatic
    fun logClick(banner: Banner) = submit { it.logBannerClick(banner) }

    // In-app messages

    /**
     * Shows the highest-priority pending message now (for example one the delegate deferred with
     * [InAppDisplayDecision.LATER]), skipping the minimum interval. The delegate is asked again.
     * Does nothing while another message is on screen.
     */
    @JvmStatic
    fun showNext() = submit { it.showNext() }

    /**
     * Only for custom displays (herald-ui logs these): one answer to a survey message's question. Sends
     * `survey_answered` (`surveyId`, `questionId`, `answer`) and sets the person attribute
     * `survey.<survey key>.<questionId>` to the answer, plus `nps_score` for an NPS question. An app rating's feedback
     * goes under [SurveyQuestion.feedbackId].
     */
    @JvmStatic
    fun logSurveyAnswer(message: InAppMessage, questionId: String, answer: Any) {
        val (properties, attributes) = surveyAnswer(message, questionId, answer) ?: return
        track("survey_answered", properties)
        setAttributes(attributes)
    }

    /** The `survey_answered` properties and the attributes one answer sets; null for a message without a survey. */
    internal fun surveyAnswer(message: InAppMessage, questionId: String, answer: Any): Pair<Map<String, Any?>, Map<String, Any?>>? {
        val survey = message.content.survey ?: return null
        val nps = survey.questions.firstOrNull { it.key == questionId }?.type == SurveyQuestionType.NPS
        return mapOf("surveyId" to survey.id, "questionId" to questionId, "answer" to answer) to
            (mapOf("survey.${survey.key}.$questionId" to answer) + if (nps) mapOf("nps_score" to answer) else emptyMap())
    }

    /**
     * Debug and preview only, not for production use: replaces the current cards and in-app messages in
     * memory with a `GET /api/v1/sdk/messages` response body (for example the shared `messages.json`
     * fixture). Nothing is persisted; the next sync replaces them.
     */
    @JvmStatic
    fun debugLoadMessages(json: String) = submit { core ->
        if (!core.debugLoadMessages(json)) HeraldLog.warn("debugLoadMessages: unreadable body")
    }

    /**
     * Debug and preview only: shows a message loaded with [debugLoadMessages] (or synced) now, skipping its
     * trigger, re-eligibility and the minimum interval. Ignored while a message is on screen.
     */
    @JvmStatic
    fun debugShowInAppMessage(messageId: String) = submit { it.debugShowInAppMessage(messageId) }

    /**
     * Routes a deep link or URL through [deepLinkHandler], falling back to ACTION_VIEW. Presenters use it for
     * button and click actions. Sends `$deep_link_opened` (source `link`) unless `trackDeepLinks` is off.
     * file, content, javascript, data, about, blob and intent URLs are never opened. A link without a scheme
     * (`/plans/1`) goes only to [deepLinkHandler]; ACTION_VIEW never gets it.
     */
    @JvmStatic
    fun openUrl(url: String) = openUrl(url, "link")

    /** [source] is `push` for a notification tap, `link` otherwise; sent in `$deep_link_opened`. */
    internal fun openUrl(url: String, source: String) {
        val scheme = schemeOf(url)
        if (scheme in BLOCKED_SCHEMES) return HeraldLog.warn("Refused to open a $scheme: link")
        submit { it.deepLinkOpened(url, source) }
        guard("openUrl") {
            if (deepLinkHandler?.invoke(url) == true) return@guard
            if (scheme == null) return@guard HeraldLog.warn("A link without a scheme opens only through deepLinkHandler")
            val context = appContext ?: return@guard
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /**
     * For Herald's own modules: whether a link from a message may leave the SDK. Never file, content, javascript,
     * data, about, blob or intent URLs ([BLOCKED_SCHEMES]), or ones without a scheme.
     */
    @HeraldModuleApi
    fun opensOutside(url: String): Boolean = schemeOf(url).let { it != null && it !in BLOCKED_SCHEMES }

    private fun schemeOf(url: String) = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(url)?.groupValues?.get(1)?.lowercase()

    /** Could reach private data or launch arbitrary components. Same list as iOS, plus content and intent. */
    private val BLOCKED_SCHEMES = setOf("file", "content", "javascript", "data", "about", "blob", "intent")

    /** For Herald's own modules (herald-ui): offers pending in-app messages again, minimum interval included. */
    @HeraldModuleApi
    fun showPending() = submit { it.showPendingIfPossible() }

    /**
     * For Herald's own modules (herald-geofence): blocks until the calls made before it have run (so their events
     * are on disk), at most [timeoutMs]. Returns at once before [configure]. Never call it on the main thread.
     */
    @HeraldModuleApi
    fun awaitCalls(timeoutMs: Long) {
        if (scope == null) return
        val done = CountDownLatch(1)
        if (tryRun { done.countDown() }) done.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    // Internals

    /** Tests only: starts the SDK thread with [testCore] in place of the one [configure] builds. */
    internal fun startForTesting(testCore: HeraldCore) {
        synchronized(this) {
            val dispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "herald-sdk").apply { isDaemon = true } }
                .asCoroutineDispatcher()
            val newScope = CoroutineScope(SupervisorJob() + dispatcher)
            scope = newScope
            newScope.launch { core = testCore }
            pending.start { block -> newScope.launch { runCall(block) } }
        }
    }

    private fun submit(block: (HeraldCore) -> Unit) {
        trySubmit(block)
    }

    /** Returns false when the call was dropped (more than 1,000 calls before [configure]). */
    private fun trySubmit(block: (HeraldCore) -> Unit): Boolean = tryRun { core -> core?.let(block) }

    /** Like [trySubmit], but [block] also runs (with null) when the core could not be built. */
    private fun tryRun(block: (HeraldCore?) -> Unit): Boolean {
        when (pending.offer(block)) {
            PendingCalls.Offer.BUFFERED -> return true
            PendingCalls.Offer.DROPPED -> return false
            PendingCalls.Offer.STARTED -> scope?.launch { runCall(block) }
        }
        return true
    }

    private fun runCall(block: (HeraldCore?) -> Unit) {
        try {
            block(core)
        } catch (e: Exception) {
            HeraldLog.error("Herald call failed", e)
        }
    }

    /** One check for both permission paths: false also when the user blocked notifications in settings. */
    private fun notificationsEnabled(context: Context): Boolean {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        return manager?.areNotificationsEnabled() ?: true
    }

    private inline fun guard(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            HeraldLog.error("$name failed", e)
        }
    }

    /** Main thread only: the activity and message currently presented, to free the screen if the activity dies. */
    private var presented: Pair<WeakReference<Activity>, InAppMessage>? = null

    /** Called on the SDK thread. Returns false when no presenter or activity can take the message now. */
    private fun display(message: InAppMessage): Boolean {
        val presenter = inAppMessagePresenter ?: return false
        if (currentActivity?.get() == null) return false
        mainHandler.post {
            val activity = currentActivity?.get()
            val shown = try {
                activity != null && presenter.present(activity, message, Callbacks(message))
            } catch (e: Exception) {
                HeraldLog.error("InAppMessagePresenter threw", e)
                false
            }
            if (shown) {
                presented = WeakReference<Activity>(activity!!) to message
                submit { it.presentAccepted(message) }
            } else {
                submit { it.presentFailed(message) }
            }
        }
        return true
    }

    private fun scheduleShowRetry(delayMs: Long) {
        showRetry?.cancel()
        showRetry = scope?.launch {
            delay(delayMs.coerceAtLeast(100))
            try {
                core?.showPendingIfPossible()
            } catch (e: Exception) {
                HeraldLog.error("In-app retry failed", e)
            }
        }
    }

    private fun scheduleCardRefresh(delayMs: Long?) {
        cardRefresh?.cancel()
        if (delayMs == null) return
        cardRefresh = scope?.launch {
            delay(delayMs.coerceAtLeast(0))
            try {
                core?.refreshCards()
            } catch (e: Exception) {
                HeraldLog.error("Card refresh failed", e)
            }
        }
    }

    private fun dismissDisplay() {
        val presenter = inAppMessagePresenter ?: return
        mainHandler.post {
            presented = null
            guard("dismissCurrent") { presenter.dismissCurrent() }
        }
    }

    private class Callbacks(private val message: InAppMessage) : InAppMessageCallbacks {
        override fun onImpression() = submit { it.onInAppImpression(message) }
        override fun onClick(buttonId: String?) = submit { it.onInAppClick(message, buttonId) }
        override fun onVideoPlay() = submit { it.onInAppVideo(message, completed = false) }
        override fun onVideoComplete() = submit { it.onInAppVideo(message, completed = true) }
        override fun onDismiss() = closed(byPerson = true)

        @HeraldModuleApi
        override fun onFailed() = closed(byPerson = false)

        private fun closed(byPerson: Boolean) {
            mainHandler.post { if (presented?.second === message) presented = null }
            submit { it.onInAppDismiss(message, byPerson) }
        }
    }

    private val lifecycle = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            if (foregroundTracker.onStarted()) {
                submit { it.onForeground() }
                flushTicker = scope?.launch {
                    while (isActive) {
                        // Read each tick (on the SDK thread): a remote send interval applies from the next one.
                        delay((core?.options ?: options).flushIntervalSeconds.coerceAtLeast(1) * 1000)
                        try {
                            core?.flush()
                            core?.syncIfStale()
                        } catch (e: Exception) {
                            HeraldLog.error("Periodic flush failed", e)
                        }
                    }
                }
            }
        }

        override fun onActivityStopped(activity: Activity) {
            if (foregroundTracker.onStopped(activity.isChangingConfigurations)) {
                flushTicker?.cancel()
                flushTicker = null
                submit { it.onBackground() }
            }
        }

        override fun onActivityResumed(activity: Activity) {
            currentActivity = WeakReference(activity)
            if (pushPermission.onResumed()) {
                val enabled = notificationsEnabled(activity)
                submit { it.recordPushAuthorization(enabled) }
            }
            submit { it.showPendingIfPossible() }
        }

        override fun onActivityPaused(activity: Activity) {
            pushPermission.onPaused()
            if (currentActivity?.get() === activity) currentActivity = null
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            val (ref, message) = presented ?: return
            if (ref.get() === activity || ref.get() == null) {
                presented = null
                submit { it.presenterGone(message) }
            }
        }
    }
}
