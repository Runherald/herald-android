# Herald Android SDK

The Herald Android SDK connects an Android app to [Herald](https://runherald.com). It identifies users, records events and attributes, registers the device for push through Firebase Cloud Messaging, and shows content cards and in-app messages. `herald-core` holds the core calls, `herald-ui` adds the default Jetpack Compose views, and `herald-fcm` adds the FCM messaging service, token sync and notification display.

## Requirements

- Android 8.0 (API level 26) or later
- Android Gradle Plugin 8, compileSdk 35 and Kotlin 1.9 or later; the SDK is built with Android Gradle Plugin 9.5.3 and Kotlin 2.2.21, compiled for Kotlin 2.0 with Java 17 bytecode
- Jetpack Compose for `herald-ui`, and a Firebase project for `herald-fcm`

## Install

The modules are published through JitPack. Add the repository:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

Then the modules:

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("com.github.Runherald.herald-android:herald-core:0.7.0")
    implementation("com.github.Runherald.herald-android:herald-ui:0.7.0")
    implementation("com.github.Runherald.herald-android:herald-fcm:0.7.0")
}
```

## Quickstart

```kotlin
// In Application.onCreate
Herald.configure(this, appKey = "YOUR_APP_KEY", endpoint = "https://YOUR_HERALD_HOST")
HeraldInAppPresenter.install()

// After sign-in
Herald.identify("user-123", mapOf("plan" to "free"))
Herald.setUserToken(userTokenFromYourBackend)
Herald.track("workout_completed", mapOf("minutes" to 32))
// From 0.6.0, pin an event schema version (Settings, Event schemas in the console); null checks against the latest.
Herald.track("signup", mapOf("plan" to "pro"), schemaVersion = "1-0-0")

// In a composable: ContentCardFeed()
```

Herald checks each event on its own: an event it can't accept is left out of an otherwise accepted batch, logged at debug level with its reason (`Herald rejected event <id>: <reason> (<detail>)`) and never retried. An event over 32 KB is dropped on the device and counted in `dropped`. The console lists rejected events on the connection's page. Event times are corrected for the device's clock on the server.

From 0.6.0 the SDK sends lifecycle events on its own (`$app_installed`, `$app_updated`, `$app_opened`, `$app_foreground`, `$app_background`; turn off with `HeraldOptions(trackLifecycleEvents = false)`) and `$deep_link_opened` for links that go through `Herald.openUrl` or a notification tap (`trackDeepLinks`; no query unless `trackDeepLinkQuery`). Sessions have separate `foregroundSessionTimeoutMinutes` and `backgroundSessionTimeoutMinutes` (30 each; `sessionTimeoutMinutes` is deprecated and sets both), continue across a cold start within the foreground timeout, and `session_start` carries `session_index` and `previous_session_id`. Queued events older than `maxQueuedEventAgeDays` (30) are dropped and counted in `dropped`.

The SDK also fetches remote settings from the console (Settings, SDK settings) at launch and at most hourly on foreground, and applies the cached ones at launch: they override your `HeraldOptions`, and turning off "Collect events" there stops collection and clears the queue until it is turned back on (push tokens and subscription changes wait and go out then). `Herald.remoteConfigVersion` shows the version in use. `Herald.setConsent(basis, documentId, documentVersion)` / `Herald.clearConsent()` record the lawful basis your app uses, sent with each batch for your compliance records; it doesn't change what is collected.

The full guide, including push setup, is at https://heraldsdk.com/docs.

## Video

A push with a video shows its poster: Android push ignores `video_url`.

In-app modal and full-screen messages and captioned-image content cards with `videoUrl` show the poster with a play
button ("Play video" for TalkBack); a tap plays the video inline with sound and the standard controls (platform
`VideoView`, no new dependency). Cards with `videoAutoplay` play muted and looped in `ContentCardFeed` while at least
half visible, and not at all with the system "remove animations" setting on. Slideup, HTML, classic and image-only
layouts ignore the video. herald-ui sends `video_play` and `video_complete` interactions once per play; a custom display
calls `Herald.logVideoPlay(card)` and `Herald.logVideoComplete(card)` (messages report through `InAppMessageActions` or
`InAppMessageCallbacks`). `credit` holds the photographer's name and links for apps that show a credit.

## Support ID

`Herald.heraldId` is the identified person's User ID (`XXXX-XXXX`), which support can search on People in Herald.
Show it on a settings or help screen labeled "Support ID". It is null until the first batch after `identify` is
accepted, and again after `reset()`.

## Pushes your app sends

Herald limits how many pushes a person gets in 24 hours, counting pushes your app sends itself. Report each one from
your backend with the `$external_push` event (`POST /api/v1/events`), or from the app:

```kotlin
Herald.trackExternalPush(messageId = "order-42-shipped", category = ExternalPushCategory.TRANSACTIONAL, source = "orders")
```

With `trackExternalPushes` on (the default, in `HeraldOptions`), herald-fcm's `HeraldMessagingService` also records an
FCM message that isn't from Herald and carries a notification when it arrives. The SDKs also record some of these pushes on their own: on iOS when someone taps one, and on Android when one arrives. To count every push, report them from your backend. Data-only messages are never
recorded, and taps on your own notifications aren't. Put the id your backend reports in the data key
`herald_external_id` (else `RemoteMessage.messageId` is used) and `transactional`, `marketing` or `other` in
`herald_category`, so the backend's report and the SDK's count once. In your own FirebaseMessagingService, call
`Herald.handleExternalPush(message.data, message.notification != null, message.messageId)`. Guide:
https://heraldsdk.com/docs/push-notifications/pushes-your-app-sends

## Geofences

From 0.7.0. Add `herald-geofence`, declare and request `ACCESS_FINE_LOCATION` and `ACCESS_BACKGROUND_LOCATION` in your own flow, then call `Herald.enableGeofences()` after `configure` at every launch. The SDK never asks for permission and reads no location before that call. It registers the app's geofences (Settings, Geofences in the console, at most 100) with Play Services and sends `$geofence_enter` / `$geofence_exit`. Guide: https://heraldsdk.com/docs/concepts/geofences

## License

Apache License 2.0. See [LICENSE](LICENSE).
