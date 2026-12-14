package com.herald.fcm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.DrawableRes
import com.google.firebase.messaging.RemoteMessage
import com.herald.sdk.Herald
import com.herald.sdk.push.HeraldPushPayload
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Timer
import kotlin.concurrent.timerTask
import kotlin.math.roundToInt

/** One action button on a Herald notification. */
data class HeraldNotificationAction(val id: String, val title: String, val deeplink: String?)

/** One page of a Herald push story. */
data class HeraldStoryPage(val imageUrl: String, val title: String, val subtitle: String, val deeplink: String?)

/**
 * Shows Herald pushes as system notifications. Taps open the app's launch activity with the Herald
 * extras, where `Herald.handleNotificationIntent(intent)` logs the open and opens the deep link.
 */
object HeraldNotifications {
    const val DEFAULT_CHANNEL_ID = "herald_default"

    /** Data key with up to 3 action buttons: a JSON array of `{"id", "title", "deeplink"?}`. */
    const val KEY_ACTIONS = "herald_actions"

    /** Data key for the notification channel id; the FCM `android.notification.channel_id` also works. */
    const val KEY_CHANNEL_ID = "herald_channel_id"

    /**
     * Data key with a push story's pages: a JSON array of `{"image_url", "title", "subtitle", "deeplink"?}`. A tap
     * opens the page shown, logged as a button tap with the id `herald_story_page_<index>` (from 0).
     */
    const val KEY_STORY = "herald_story"
    const val STORY_PAGE_ACTION_PREFIX = "herald_story_page_"
    internal const val EXTRA_STORY_DATA = "herald_story_data"
    internal const val EXTRA_STORY_PAGE = "herald_story_page"

    private const val MAX_ACTIONS = 3
    private const val MAX_STORY_PAGES = 10
    private const val IMAGE_TIMEOUT_MS = 5_000
    /** Whole download, so a slow-drip server cannot hold onMessageReceived past FCM's window. */
    private const val IMAGE_DEADLINE_MS = 8_000L
    private const val IMAGE_MAX_BYTES = 5 * 1024 * 1024
    private const val IMAGE_MAX_WIDTH_PX = 1024
    private const val IMAGE_MAX_HEIGHT_PX = 1024
    private const val IMAGE_MAX_PIXELS = 1024 * 1024

    /**
     * Small icon for Herald notifications: a monochrome drawable resource (white on transparent).
     * 0 (default) uses the `com.google.firebase.messaging.default_notification_icon` meta-data, then
     * herald-fcm's own bell icon. The app's launcher icon is never used: an adaptive icon as the small
     * icon crashes the app on Android 8.0.
     */
    @JvmStatic
    @DrawableRes
    var smallIcon: Int = 0

    /**
     * Creates Herald's default channel (id [DEFAULT_CHANNEL_ID]) if it does not exist. The name comes from
     * the `herald_default_channel_name` string resource unless [name] is given.
     */
    @JvmStatic
    @JvmOverloads
    fun createDefaultChannel(
        context: Context,
        name: CharSequence = context.getString(R.string.herald_default_channel_name),
        importance: Int = NotificationManager.IMPORTANCE_DEFAULT,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(DEFAULT_CHANNEL_ID) != null) return
        manager.createNotificationChannel(NotificationChannel(DEFAULT_CHANNEL_ID, name, importance))
    }

    /**
     * Shows [message] when it is a Herald push, or refreshes silently when it is a Herald sync push (see
     * `Herald.handleRemoteMessage`). While the app has turned Herald off (`Herald.setEnabled(false)` or
     * `wipeData()`), Herald pushes are consumed and not shown. Returns false for other pushes, so a custom
     * FirebaseMessagingService can pass them on. Blocks while the image downloads (up to a few seconds);
     * FCM calls `onMessageReceived` off the main thread.
     */
    @JvmStatic
    fun handleRemoteMessage(context: Context, message: RemoteMessage): Boolean {
        if (Herald.handleRemoteMessage(message.data)) return true
        LiveUpdate.fromData(message.data)?.let { update ->
            // An end still clears a Live Update shown before the app turned Herald off.
            if (update.action == "end" || Herald.isEnabled(context)) {
                try {
                    showLiveUpdate(context, update)
                } catch (e: Exception) {
                    Log.w("Herald", "Could not show Herald Live Update", e)
                }
            }
            return true
        }
        val payload = payloadOf(message.data, message.notification) ?: return false
        // The app turned Herald off: its pushes are consumed but never shown.
        if (!Herald.isEnabled(context)) return true
        try {
            if (parseStory(message.data[KEY_STORY]).isNotEmpty()) {
                showStory(context, message.data, 0)
                return true
            }
            val channel = message.data[KEY_CHANNEL_ID] ?: message.notification?.channelId
            show(context, payload, parseActions(message.data[KEY_ACTIONS]), channel)
        } catch (e: Exception) {
            Log.w("Herald", "Could not show Herald notification", e)
        }
        return true
    }

    /** The Herald fields of a push, with title, body and image falling back to the FCM notification block. */
    internal fun payloadOf(data: Map<String, String>, notification: RemoteMessage.Notification?): HeraldPushPayload? {
        val payload = HeraldPushPayload.fromData(data) ?: return null
        return payload.copy(
            title = payload.title ?: notification?.title,
            body = payload.body ?: notification?.body,
            imageUrl = payload.imageUrl ?: notification?.imageUrl?.toString(),
        )
    }

    /** Parses [KEY_ACTIONS]; skips malformed entries and keeps at most 3. */
    internal fun parseActions(json: String?): List<HeraldNotificationAction> {
        if (json.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = item.optString("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val deeplink = if (item.isNull("deeplink")) null else item.optString("deeplink").takeIf { it.isNotBlank() }
            HeraldNotificationAction(id, title, deeplink)
        }.take(MAX_ACTIONS)
    }

    /**
     * Parses [KEY_STORY]: invalid pages (no https image, empty title or subtitle) dropped, then at most 10 kept; empty
     * unless at least 2 remain. The iOS SDK uses the same rules, so page indices match across platforms.
     */
    internal fun parseStory(json: String?): List<HeraldStoryPage> {
        if (json.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val pages = (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val image = item.optString("image_url").takeIf { it.startsWith("https://", ignoreCase = true) } ?: return@mapNotNull null
            val title = item.optString("title").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val subtitle = item.optString("subtitle").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val deeplink = if (item.isNull("deeplink")) null else item.optString("deeplink").takeIf { it.isNotBlank() }
            HeraldStoryPage(image, title, subtitle, deeplink)
        }.take(MAX_STORY_PAGES)
        return if (pages.size >= 2) pages else emptyList()
    }

    /**
     * Shows page [page] of the story in [data] (an FCM data map with [KEY_STORY]): its image, title and subtitle,
     * Previous and Next (which call this again through [HeraldStoryReceiver] under the same notification id), and
     * a tap that opens the page's link.
     */
    internal fun showStory(context: Context, data: Map<String, String>, page: Int) {
        val payload = payloadOf(data, null) ?: return
        val pages = parseStory(data[KEY_STORY]).takeIf { it.isNotEmpty() } ?: return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val channel = channelFor(context, manager, data[KEY_CHANNEL_ID])
        val notificationId = notificationIdOf(payload)
        val index = page.coerceIn(0, pages.size - 1)
        val current = pages[index]
        val image = downloadImage(current.imageUrl)

        val views = RemoteViews(context.packageName, R.layout.herald_story).apply {
            setTextViewText(R.id.herald_story_title, current.title)
            setTextViewText(R.id.herald_story_subtitle, current.subtitle)
            if (image != null) setImageViewBitmap(R.id.herald_story_image, image)
            setViewVisibility(R.id.herald_story_image, if (image != null) View.VISIBLE else View.GONE)
            for ((button, target, slot) in listOf(Triple(R.id.herald_story_previous, index - 1, 1), Triple(R.id.herald_story_next, index + 1, 2))) {
                if (target !in pages.indices) {
                    setViewVisibility(button, View.GONE)
                    continue
                }
                val turn = Intent(context, HeraldStoryReceiver::class.java)
                    .putExtra(EXTRA_STORY_DATA, Bundle().apply { data.forEach { (k, v) -> putString(k, v) } })
                    .putExtra(EXTRA_STORY_PAGE, target)
                val pending = PendingIntent.getBroadcast(
                    context,
                    notificationId * 4 + slot,
                    turn,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                setOnClickPendingIntent(button, pending)
            }
        }
        // A page without a link opens the app, not the first page's link (the push's own deeplink is page 1's).
        val open = payload.copy(deeplink = current.deeplink)
        val builder = Notification.Builder(context, channel)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(current.title)
            .setContentText(current.subtitle)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomBigContentView(views)
            .setContentIntent(openIntent(context, open, notificationId, 0, "$STORY_PAGE_ACTION_PREFIX$index") ?: return)
        image?.let(builder::setLargeIcon)
        manager.notify(TAG, notificationId, builder.build())
    }

    private fun channelFor(context: Context, manager: NotificationManager, channelId: String?): String =
        channelId?.takeIf { manager.getNotificationChannel(it) != null }
            ?: DEFAULT_CHANNEL_ID.also { createDefaultChannel(context) }

    private fun notificationIdOf(payload: HeraldPushPayload) = (payload.decisionId ?: payload.messageId ?: "").hashCode()

    private fun show(context: Context, payload: HeraldPushPayload, actions: List<HeraldNotificationAction>, channelId: String?) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val channel = channelFor(context, manager, channelId)
        val notificationId = notificationIdOf(payload)

        val builder = Notification.Builder(context, channel)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(payload.title)
            .setContentText(payload.body)
            .setAutoCancel(true)
            .setContentIntent(openIntent(context, payload, notificationId, 0) ?: return)
        val image = payload.imageUrl?.let(::downloadImage)
        if (image != null) {
            builder.setLargeIcon(image)
                .setStyle(Notification.BigPictureStyle().bigPicture(image).bigLargeIcon(null as Icon?).setSummaryText(payload.body))
        } else if (payload.body != null) {
            builder.setStyle(Notification.BigTextStyle().bigText(payload.body))
        }
        actions.forEachIndexed { index, action ->
            val actionPayload = payload.copy(deeplink = action.deeplink ?: payload.deeplink)
            val intent = openIntent(context, actionPayload, notificationId, index + 1, action.id) ?: return@forEachIndexed
            builder.addAction(Notification.Action.Builder(null as Icon?, action.title, intent).build())
        }
        manager.notify(TAG, notificationId, builder.build())
    }

    /** Tag for Herald notifications; `Herald.handleNotificationIntent` cancels by tag and id. */
    const val TAG = HeraldPushPayload.NOTIFICATION_TAG

    /** Tag for Live Updates; the id is the campaign id's hash, so an update or end finds its notification. */
    const val LIVE_UPDATE_TAG = "herald_live_update"

    /** Notification.EXTRA_REQUEST_PROMOTED_ONGOING (public from API 36.1); the key NotificationCompat writes. */
    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    /**
     * Posts, replaces or cancels a Live Update: an ongoing notification that asks to be promoted (Android 16's
     * status bar chip and top of the lock screen) and times out at its end. A progress bar uses ProgressStyle on
     * API 36+; a countdown counts down to the end. Google's promotion rules hold: ongoing, a title, no custom
     * views, not colorized, and Herald's default channel is not IMPORTANCE_MIN.
     */
    private fun showLiveUpdate(context: Context, update: LiveUpdate) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val id = update.campaignId.hashCode()
        val now = System.currentTimeMillis()
        val endsAt = update.endsAtMillis
        val seen = context.getSharedPreferences(LIVE_UPDATE_PREFS, Context.MODE_PRIVATE)
        if (update.isStale(seen.getLong(update.campaignId, -1L).takeIf { it >= 0 })) return
        if (update.action == "end" || (endsAt != null && endsAt <= now)) {
            // The end's time, not "forever": a newer start of the same campaign (a re-run) shows again.
            seen.edit().putLong(update.campaignId, update.seq ?: now).apply()
            manager.cancel(LIVE_UPDATE_TAG, id)
            return
        }
        // A Live Update the person dismissed is not reposted: an update only replaces one still showing.
        if (update.action == "update" && manager.activeNotifications.none { it.tag == LIVE_UPDATE_TAG && it.id == id }) return
        if (!manager.areNotificationsEnabled()) return
        createDefaultChannel(context)

        val builder = Notification.Builder(context, DEFAULT_CHANNEL_ID)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(update.title)
            .setContentText(update.body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addExtras(Bundle().apply { putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true) })
        liveUpdateIntent(context, update, id)?.let(builder::setContentIntent)
        if (endsAt != null) builder.setTimeoutAfter(endsAt - now)
        val progress = update.progress
        if (progress != null) {
            val percent = (progress * 100).roundToInt()
            if (Build.VERSION.SDK_INT >= 36) {
                builder.setStyle(Notification.ProgressStyle().setProgress(percent)).setShortCriticalText("$percent%")
            } else {
                builder.setProgress(100, percent, false)
            }
        } else if (endsAt != null) {
            builder.setWhen(endsAt).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
        }
        manager.notify(LIVE_UPDATE_TAG, id, builder.build())
        update.seq?.let { seen.edit().putLong(update.campaignId, it).apply() }
    }

    /** Per campaign, the `seq` of the last Live Update shown or of its end. */
    private const val LIVE_UPDATE_PREFS = "herald_live_updates"

    /**
     * A tap opens the campaign's deep link in the app, as the iPhone widget does, else the app (also when no activity
     * of the app handles the link).
     */
    private fun liveUpdateIntent(context: Context, update: LiveUpdate, id: Int): PendingIntent? {
        val intent = update.deeplink?.let { Intent(Intent.ACTION_VIEW, Uri.parse(it)).setPackage(context.packageName) }
            ?.takeIf { it.resolveActivity(context.packageManager) != null }
            ?: context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return null
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun openIntent(
        context: Context,
        payload: HeraldPushPayload,
        notificationId: Int,
        slot: Int,
        actionId: String? = null,
    ): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        payload.putInto(launch, context).putExtra(HeraldPushPayload.KEY_NOTIFICATION_ID, notificationId)
        actionId?.let { launch.putExtra(HeraldPushPayload.KEY_ACTION_ID, it) }
        return PendingIntent.getActivity(
            context,
            notificationId * 4 + slot,
            launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun smallIcon(context: Context): Int {
        if (smallIcon != 0) return smallIcon
        val meta = try {
            context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
        // Same meta-data key Firebase uses for its own notifications.
        return meta?.getInt("com.google.firebase.messaging.default_notification_icon", 0)?.takeIf { it != 0 }
            ?: R.drawable.herald_ic_notification
    }

    /** Smallest power of two that fits the decoded image in 1024 x 1024 px. */
    internal fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (
            width / sample > IMAGE_MAX_WIDTH_PX ||
            height / sample > IMAGE_MAX_HEIGHT_PX ||
            (width / sample).toLong() * (height / sample) > IMAGE_MAX_PIXELS
        ) sample *= 2
        return sample
    }

    private fun downloadImage(url: String): Bitmap? {
        // https only: an http image could be swapped by anyone on the network path.
        if (!url.startsWith("https://")) return null
        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return null
        }
        // Each read has its own timeout, so only cutting the connection bounds the whole download.
        val deadline = Timer(true).apply { schedule(timerTask { connection.disconnect() }, IMAGE_DEADLINE_MS) }
        return try {
            connection.connectTimeout = IMAGE_TIMEOUT_MS
            connection.readTimeout = IMAGE_TIMEOUT_MS
            if (connection.responseCode !in 200..299) return null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > IMAGE_MAX_BYTES) return null
                }
            }
            val bytes = out.toByteArray()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val sample = sampleSize(bounds.outWidth, bounds.outHeight)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (e: Exception) {
            Log.w("Herald", "Notification image failed (${e.javaClass.simpleName})")
            null
        } catch (e: OutOfMemoryError) {
            Log.w("Herald", "Notification image too large to decode")
            null
        } finally {
            deadline.cancel()
            connection.disconnect()
        }
    }
}
