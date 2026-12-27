# Changelog

Releases follow the policy on [Versioning and support](https://heraldsdk.com/docs/operations/versioning-and-support). iOS and Android share version numbers.

## 0.8.3

No changes on Android. The version matches the iOS release.

## 0.8.2

### Fixed

- Push tokens, `$geofence_enter` / `$geofence_exit` and pushes from other services recorded on arrival no longer start or extend a session or sync messages, as on iOS. Before, a token registered in the background counted as someone using the app.
- `trackPurchase` accepts a price up to 1,000,000,000 (either sign) and refuses a quantity over 10,000 or a currency that isn't three letters A to Z, which Herald rejects.
- `identify` and `setPushToken` called while the SDK is off are kept, so turning it on again uses the current person and token. `identify` keeps only the user ID: call it again with the traits after turning the SDK on.
- A tooltip whose view left the screen closes without being logged as dismissed.

## 0.8.1

### Fixed

- Events are no longer lost to an answer that isn't Herald's: a Wi-Fi sign-in page (a 200 with HTML) or a proxy's 403 or 404 keeps the batch and retries. Only a 400, 401, 413 or 422 drops it.
- A push's link no longer opens again when Android restores the app after closing it in the background.
- A geofence with a value Google Play services refuses is skipped instead of crashing the app.
- A failed file save keeps the previous file, and running out of memory during a send no longer stops later sends.
- An HTML in-app message that can't be drawn (WebView missing or updating, or its renderer gone) closes without being logged as dismissed.
- An empty `nexus_decision_id` or `herald_message_id` in a push counts as no id, so the open is logged under the other one instead of being refused.

## 0.8.0

### Added

- Install attribution to Adivo. New `HeraldOptions.adivoKey` and `adivoURL`: when both are set and the app includes `com.android.installreferrer:installreferrer` (a `compileOnly` dependency here, so the SDK still adds no runtime dependency), the SDK posts the Play install referrer to `{adivoURL}/v1/attribution` once per new install, off the SDK thread, with the device id, platform, app version and `trackingConsent`. Only installs that first launch with this SDK are attributed: an install upgrading from an earlier SDK, or one after `wipeData()`, sends nothing. No referrer, no request. 2xx settles it, a 4xx other than 429 gives up, anything else retries at the next launch for 7 days from install (counted from the first launch, even while the SDK is off); `setEnabled(true)` also tries again. The first `identify` after it with a user id it didn't carry re-sends it once with `userId`, and `setAdTrackingConsent(true)` after a request went out with `trackingConsent: false` re-sends it once with `true`. `Herald.setAdTrackingConsent(consent)` sets `trackingConsent` (false until called, persisted); the SDK never reads the advertising ID. An `adivoURL` that isn't https is refused with a warning. A reply that lands after `wipeData()` is ignored. `consumer-rules.pro` adds `-dontwarn com.android.installreferrer.**` for apps without the library.
- `HeraldPreferencesException.Network` (the request didn't complete; `cause` has the details) and `HeraldPreferencesException.Invalid` (an unreadable answer).

### Changed

- herald-ui and herald-fcm load images over https only: an `http://` image URL no longer renders (cards, in-app messages, banners, notifications).
- Videos in cards and in-app messages play only from `https://` and `android.resource://` URLs, like images; any other URL stays on the poster.
- `Herald.openUrl`, and so every push, card, banner and button link, never opens `file`, `content`, `javascript`, `data`, `about`, `blob` or `intent` URLs. A URL without a scheme (`/plans/1`) goes to `deepLinkHandler` only, never to `ACTION_VIEW`. HTML in-app messages refuse the same schemes and scheme-less links.
- HTML in-app messages load no iframes (a `frame-src 'none'` Content Security Policy is added to the page, after a leading `<!DOCTYPE>` so full documents keep standards mode), so third-party frames can't call the `herald` JavaScript bridge.
- Built with Android Gradle Plugin 9.5.3, Gradle 9.6.1 and Kotlin 2.2.21, compiled for Kotlin 2.0 (language and API version, with the 2.0.21 standard library), so apps on Kotlin 1.9 or later and Android Gradle Plugin 8 still build. Every module compiles against API 36 (the sample also targets 36); apps still need only compileSdk 35, and the minimum stays API 26. Dependencies are unchanged: herald-fcm stays on `firebase-messaging` 24.0.3 (a newer Firebase BoM in your app still wins), herald-core and herald-ui on `kotlinx-coroutines-android` 1.8.1.
- The event queue is one JSON line per event, appended as events are recorded, and the message cache has its own file. A 0.7.0 queue and cache are moved over at the first launch.

### Fixed

- Taps on pushes Android drew itself while the app was in the background (FCM notification messages) were ignored: `handleNotificationIntent` now accepts an intent with Herald's extras and a non-empty `google.message_id` extra, so the open is logged, `push_open` triggers run and the deep link opens. Another app on the device can forge such an intent (a fake open, and its link goes to `deepLinkHandler`); the blocked schemes are still refused. The `google.message_id` extra stays on the intent.
- `setEnabled(false)` and `wipeData()` could lose their push unsubscribe offline, leaving the device subscribed. The unsubscribe is kept in its own file (which `wipeData()` keeps until it is sent) and retried at launch and on each flush until Herald accepts it or refuses it with a 4xx other than 429. `setEnabled(true)` cancels one still waiting for this device; one for the device before `wipeData()` is still sent. An unsubscribe made while another is in flight goes out as soon as that one is answered.
- Network requests (batches, message sync, remote config, install attribution, preferences) run off the SDK thread, so a slow network never holds up recording, sessions or in-app messages.
- `getPreferences()` and `setPreference()` threw raw `IOException` or `JSONException` offline or on an unexpected answer, and waited forever when `configure` had failed. They now throw only `HeraldPreferencesException` (`Network`, `Invalid`, `NotConfigured`), and send nothing while the SDK is off (`NotConfigured`).
- Geofence crossings: the receiver works off the main thread and keeps the broadcast open until the event is stored, so a crossing that starts the app in the background is no longer lost. Two crossings reported at once can no longer both pass the 5-minute limit or drop each other's times.
- A Live Update campaign that ended could never start again on the device: a newer start of the same campaign now shows.
- Tapping a Live Update now opens the app's launch activity like a push tap: `handleNotificationIntent` logs the open (without a decision id) and opens the deep link through the same scheme rules and `deepLinkHandler`. Before, the link went straight to `ACTION_VIEW`, or nowhere when no activity handled it.
- A notification image download is cut at 8 s in total, so a slow server can't hold `onMessageReceived` past FCM's window.
- The next pending in-app message shows as soon as the previous one has finished animating out, instead of at the next activity resume.
- `wipeData()` also deletes herald-geofence's cached list and crossing times and herald-fcm's Live Update state.
- The notification tap token is read at `configure`, off the main thread, so a tap never reads it from disk on the main thread. A failed read is logged and doesn't stop `configure`.
- A push deep link is not opened again when the task is reopened from Recents.
- The in-app minimum interval survives a relaunch; a message logs one impression per display (a rotation logs none); a user token set while the SDK is off is kept; the `dropped` count is kept after a batch Herald refuses with a 4xx.

## 0.7.0

### Added

- Member preferences: `suspend fun getPreferences(): HeraldPreferences` and `suspend fun setPreference(category, channel, enabled)` read and change the signed-in person's message preferences (`/api/v1/sdk/preferences`), so the app can build its own preference screen. `HeraldPreferences` has the categories the app shows on its preference page, the app's channels, the person's opt-outs and `isEnabled(category, channel)`. Errors are `HeraldPreferencesException` (`NotConfigured`, `NotIdentified`, `Http(status)`).
- Banners. `BannerView(placement, height = …)` in `herald-ui` shows the banner Herald picked for the person in a placement (Settings › Placements in the console), or nothing when there is none; it logs an impression when it appears (once per banner per session) and a click when tapped, then opens the banner's url with `Herald.openUrl` (or calls `onClick`). It follows `LocalHeraldTheme`, dark mode and the font scale, and TalkBack reads it as one button. `Herald.banner(placement)` and `Herald.banners` (`StateFlow<List<Banner>>`) give the data for custom UIs, with `logImpression` and `logClick` for a `Banner`. Banners arrive in `GET /api/v1/sdk/messages` (`banners`, one per placement); the message sync now also runs every 30 minutes while the app is in the foreground. Interactions use `kind: "banner"`.
- Experiences. `Herald.experience("onboarding_flow")` returns the person's variant value (a guest's by device, kept after sign-in) (`Map<String, Any?>`) for an experience set up in the console, from the messages sync and cached on disk, so it works offline; null before the first sync, for an unknown key. Reading a value sends `experience_viewed` (`key`, `variant`) once per session per key. Older SDKs ignore the new `experiences` key in the sync.
- New module `herald-geofence` (depends on `herald-core` and `play-services-location` 21.3.0; adds no permissions). `Herald.enableGeofences()` (Java: `HeraldGeofence.enableGeofences(Herald.INSTANCE)`) downloads the app's geofence list (`GET /api/v1/sdk/geofences`, app key, ETag, cached) and registers all of them with `GeofencingClient` (an app has at most 100). Needs `ACCESS_FINE_LOCATION` and, on Android 10+, `ACCESS_BACKGROUND_LOCATION`, which the app declares and requests; without them the call logs a warning and does nothing. Crossings send `$geofence_enter` / `$geofence_exit` with `geofence_id` and `geofence_name`, at most one per geofence and direction every 5 minutes, and nothing while the SDK is off. The `geofences` remote setting set to `false` stops monitoring. `disableGeofences()` removes Herald's geofences.
- `Herald.moduleConfig` (opt-in `@HeraldModuleApi`): the configured context, app key and endpoint for Herald's own modules. Not for apps.
- Push stories in herald-fcm: a Herald data message with `herald_story` (2 to 10 pages of `image_url`, `title`, `subtitle`, `deeplink`) shows as a notification with the page's image, title and subtitle and Previous and Next buttons, which redraw the same notification (`HeraldStoryReceiver`, not exported). A tap opens the page's deep link and logs a push open and a `button` interaction `herald_story_page_<index>`. Rename the buttons with the string resources `herald_story_previous` and `herald_story_next`.
- Live Updates: herald-fcm shows a Live Activity campaign (FCM data message with `herald_type` `live_update` and `action` start, update or end) as an ongoing notification that requests promotion (`android.requestPromotedOngoing`), with `Notification.ProgressStyle` and the percentage as status chip text (`setShortCriticalText`) on API 36+, a standard progress bar or countdown below, and `setTimeoutAfter` to its end. An update replaces it by the same id, an end cancels it, and a dismissed one is not reposted. A tap opens the campaign's deep link. herald-fcm's manifest adds `POST_PROMOTED_NOTIFICATIONS`.
- `Herald.canPostLiveUpdates()`: `NotificationManager.canPostPromotedNotifications()`, false below API 36 or before `configure`.
- In-app surveys: a new message type `InAppMessageType.SURVEY` with `InAppContent.survey` (`InAppSurvey`: 1 to 3 questions of NPS, star rating, single choice, multiple choice, short text or app rating, and an optional thank-you screen). herald-ui draws it with `SurveyMessageView` (the in-app theme, dark mode, TalkBack, one question at a time). Each answer sends `survey_answered` (`surveyId`, `questionId`, `answer`) and sets the attribute `survey.<survey key>.<question key>` (and `nps_score` for NPS); custom views call `Herald.logSurveyAnswer`. An app rating's "Yes" opens Google Play's in-app review prompt (herald-ui now depends on `com.google.android.play:review` 2.0.2); "Not really" asks for feedback. Copy is in herald-ui's `herald_survey_*` strings, which apps can override or translate.
- Onboarding screens and tooltips. New message type `InAppMessageType.SCREENS` with `InAppContent.screens` (`InAppScreens`: 1 to 6 pages, each with an optional image, a title, a body and up to 2 buttons whose action is next, close, deep link or ask for push permission, plus an optional Skip). herald-ui draws it full screen with `ScreensMessageView` (swipe between pages, progress dots, the in-app theme, dark mode, TalkBack, font scaling) and sends `screens_viewed` (`messageId`, `page`), `screens_button_tapped` (+ `buttonId`) and `screens_completed`. New message type `InAppMessageType.TOOLTIP` (`InAppContent.tooltipAnchor`): `TooltipMessageView` draws a bubble pointing at the view the app registered with `Herald.registerAnchor("log-workout", view)`; a tooltip whose anchor isn't on screen stays pending until it is, or until the message expires. Strings: `herald_screens_skip`, `herald_screens_progress`, `herald_tooltip_got_it`.

### Changed

- herald-core and herald-fcm compile against API 36. Minimum stays API 26.

## 0.6.0

### Added

- `Herald.trackExternalPush(messageId, category, source)` reports a push your app sent itself (`$external_push`), so Herald's push limit across all sources counts it. `ExternalPushCategory` is `TRANSACTIONAL`, `MARKETING` or `OTHER` (the default). Never include the push's title or body.
- `HeraldOptions.trackExternalPushes` (default `true`): herald-fcm's `HeraldMessagingService` records an FCM message that isn't from Herald and carries a notification as `$external_push` when it reaches the app. Data-only messages never are. The id is the data key `herald_external_id` when present, else `RemoteMessage.messageId`; the category is `herald_category` (`transactional`, `marketing` or `other`), else `other`. Your own FirebaseMessagingService can call `Herald.handleExternalPush(data, hasNotification, fcmMessageId)`. Taps on your own notifications record nothing.
- `Herald.heraldId: String?`: the identified person's User ID (`XXXX-XXXX`), which support can search on People. Read from the batch response (`data.heraldId`) and cached; null until the first accepted batch after `identify`, and cleared by `reset()` or identifying another user. Show it as a "Support ID".
- Lifecycle events, on by default (`HeraldOptions.trackLifecycleEvents`): `$app_installed` (first launch of the install), `$app_updated` (a new version or build, with `previous_version` and `previous_build`), `$app_opened` (cold start, at its first foreground, with `from_push`), `$app_foreground` and `$app_background` (app-level, so a rotation or dark mode change sends nothing). They are `track` events with reserved names, sent in minimal data collection too. State from an earlier SDK only stores the version on its first 0.6.0 launch.
- `$deep_link_opened` (`trackDeepLinks`, on by default) when a URL goes through `Herald.openUrl` or a notification tap: `scheme`, `host`, `path` and `source` (`push` or `link`). No fragment or `;parameters`, and no query unless `trackDeepLinkQuery` is on. A URL without a host (`mailto:`, `tel:`) sends its scheme only. Minimal data collection sends scheme and host only.
- `HeraldOptions.foregroundSessionTimeoutMinutes` and `backgroundSessionTimeoutMinutes` (both 30): a session ends after the foreground timeout of inactivity, or after the background timeout once the app is in the background. A cold start within the foreground timeout of the last activity continues the session.
- A cold start after the app was last in the background decides continuation with the background timeout.
- `session_start` carries `properties.session_index` (sessions on this install, from 1) and `properties.previous_session_id` (null for the first).
- `HeraldOptions.maxQueuedEventAgeDays` (30): older queued events are dropped before a batch is built, logged at debug level and counted in `dropped` (Herald would reject them as `too_old`).
- Remote config: the SDK fetches the app's SDK settings from Herald (`GET /api/v1/sdk/config`) at launch and on a foreground at most once an hour, caches them and applies the cached ones at launch. Set in the console under Settings, SDK settings: collect events (the kill switch), send interval, foreground and background session timeouts, data collection, lifecycle events, pushes your app sends (`trackExternalPushes`) and deep links. A setting left at "Use app's value" keeps your `HeraldOptions`. A network or parse error keeps what is applied, and startup never waits for the fetch. With collection off, the SDK records and sends nothing and clears its queue, but keeps fetching config so it can be turned back on; push tokens and subscription changes wait and go out when it is. The fetch runs off the SDK thread, and the cache is tied to the app key. `Herald.remoteConfigVersion` shows the version in use.
- `Herald.setConsent(basis, documentId, documentVersion)` and `Herald.clearConsent()`: records the GDPR lawful basis (`ConsentBasis`) and your policy's id and version (each at most 100 characters), persisted and sent in each batch's `context.consent` until cleared. For your compliance records only: it doesn't change what the SDK collects.
- `Herald.track(event, properties, schemaVersion)`: an optional event schema version (such as `"1-0-0"`) sent as the event's `schemaVersion`, so Herald checks it against that version of the event's schema instead of the latest. A value that isn't a version like `1-0-0` is left off with a debug log; the event is still sent. Existing calls are unchanged.
- Video in in-app messages and content cards: `InAppContent` and `ContentCard` have `videoUrl`, `videoPosterUrl` (the same as `imageUrl`) and `credit` (`MediaCredit`: `name`, `profileUrl`, `sourceUrl`), and cards `videoAutoplay` (default `false`). Older payloads parse as before. herald-ui's modal, full-screen and captioned-image card views show the poster with a play button (TalkBack: "Play video", the string `herald_play_video`); a tap plays it inline with sound and the standard controls (platform `VideoView`, no new dependency). A card with `videoAutoplay` plays muted and looped in `ContentCardFeed` while at least half visible, pauses otherwise, and never autoplays with the system "remove animations" setting on. Push is unchanged (the poster; `video_url` is ignored).
- `Herald.logVideoPlay(card)` and `Herald.logVideoComplete(card)`, `InAppMessageCallbacks.onVideoPlay()` / `onVideoComplete()` and `InAppMessageActions.videoPlayed()` / `videoCompleted()` send `interaction` events with `action` `video_play` and `video_complete`. herald-ui logs them once per play (a replay is a new play; the next loop of an autoplay video is not); custom displays call them.

### Deprecated

- `sessionTimeoutMinutes`: it applies to each new timeout left null (the default), so setting it alone, in the constructor or in `copy`, sets both.

### Changed

- Events over 32 KB of JSON are dropped before they are queued, logged at debug level and counted in `dropped` (Herald would reject them).
- Partial rejects: when Herald accepts a batch but lists events it couldn't accept in `rejected`, the batch leaves the queue as before, each rejected event is logged at debug level with its reason, and none is retried. A 400 from an older server still drops the batch.

### Changed in Herald (server, every SDK version)

- Per-event validation: each event in a batch is checked on its own. An invalid event (unknown type, missing or invalid field, over 32 KB, or more than 30 days old) is rejected and listed in the response's `rejected`; the rest of the batch is kept. Before, one bad event failed the whole batch with a 400 and the SDK dropped all of it. The console lists rejected events on the connection's page for 30 days.
- Event schemas (optional, set in the console under Settings, Event schemas): a `track` event (or a `POST /api/v1/events` event) whose name has a schema is checked against it. In "Reject invalid events" mode a failing event is rejected (`schema_violation`, or `unknown_schema_version` for a `schemaVersion` the schema doesn't have) and logged at debug level like any reject; in "Accept and warn" mode it is kept. Events without a schema are accepted as before.
- Clock correction: event times are corrected for the device's clock using the batch's `sentAt` and the time it arrived, so a phone with a wrong clock no longer puts activity, send times or goal credit in the wrong window. The device's own timestamp is kept.
- Lifecycle event and `session_start` properties are checked for their types (`invalid_field`). `$app_opened` and `$app_foreground` count as app activity; `$app_installed`, `$app_updated`, `$app_background` and `$external_push` don't.
- "Store location from IP address" (console, per app, on by default): when off, Herald records no country from the request's IP address. The region your app sends from the device locale is still kept.
- The consent record is kept on the device and, for a verified user, as the reserved attribute `$consent`, shown to admins on the person's page. Apps can't set `$consent` with `setAttributes`. An invalid one is left out (the batch is kept) and listed with the rejected events as `invalid_consent`.

## 0.5.0

### Changed

- No Android changes. The version moves with iOS, which adds the build kind to device context and `flush(timeout:)` in 0.5.0.

## 0.4.0

### Changed

- No Android changes. The version moves with iOS, which adds opt-in crash and hang reports in 0.4.0.

## 0.3.0

### Changed

- No Android changes. The version moves with iOS, which adds Live Activities in 0.3.0.

## 0.2.3

### Added

- `com.herald.sdk.push.PushTokenSource`: herald-fcm's `HeraldMessagingService.syncToken` sets it so the SDK can fetch the FCM token again after `wipeData()`. Set it yourself only in a custom `FirebaseMessagingService` that does not call `syncToken`.

### Fixed

- Push comes back after `wipeData()` then `setEnabled(true)` while notifications are still allowed: the SDK asks herald-fcm to fetch the FCM token again (FCM does not issue an unchanged token on its own), then sends it and a push `subscribed`. Needs `HeraldMessagingService.syncToken(context)` after `configure`, as documented.
- herald-ui: HTML in-app messages have a native close button at the top end (44 dp, the theme's text color, TalkBack label from `herald_close`), as on iOS.
- Content card impressions are logged once per card per session, including across relaunches. Reset when a session starts or the user changes.
- An expired content card leaves `Herald.contentCards` (and an open `ContentCardFeed`) at its expiry time, without waiting for a sync, and on return to the foreground if the device slept past it.
- Once the server has refused an identified message sync without a user token, later identified syncs wait for `setUserToken` instead of collecting a 401. The expected 401 before the first `setUserToken` is logged at debug level.
- `context.push.authorization` is `not_determined` on Android 13+ until the app has asked through `Herald.requestPushAuthorization`, then `authorized` or `denied` (it was `denied` before the app ever asked). Below Android 13: `authorized` unless notifications are turned off.
- herald-ui: slideups dismiss by swiping toward their edge (up for a top slideup, down for a bottom one), as on iOS, instead of sideways.
- herald-ui: `ContentCardFeed` re-filters when Compose state that the `filter` lambda reads changes (for example a selected category).
- Sample app: registers a `lumen://` intent filter, so its deep links open the app.

## 0.2.2

### Added

- `Herald.deepLinkHandler`: push, card and in-app links go to it first; return true when the app handled the link, otherwise the SDK opens it with ACTION_VIEW as before. Same semantics as iOS.
- `Herald.isEnabled(context)`: whether the SDK is on. Reflects `setEnabled` / `wipeData` at once and works before `configure` (it reads the saved opt-out). herald-fcm uses it.

### Fixed

- Events recorded between `identify` and `setUserToken` are no longer lost. A 401 on a signed-in user's batch keeps it on the device, logs `Herald needs a user token: call setUserToken` once and holds that user's events until `setUserToken` is called, which sends them. Anonymous events keep flowing; the 1,000-event queue cap still applies.
- A 401 whose body is `Invalid app key` no longer drops events: the SDK keeps them, logs `Herald rejected the app key: check the publishable key in configure` and sends nothing more until the next launch.
- `setEnabled(false)` and `wipeData()` first send one best-effort `subscription` push `unsubscribed` event for the device (only when it has a push token), so Herald stops sending it pushes. herald-fcm does not show Herald pushes while the SDK is disabled. Cached content cards are hidden while disabled and come back on `setEnabled(true)`, which also re-sends the stored push token and a push `subscribed` event when notifications are enabled, so pushes resume.
- herald-ui: an in-app message that sets `backgroundColor` without `textColor` (or `buttonColor` without `buttonTextColor`) gets black or white text by WCAG contrast instead of the theme's text color, so it stays readable in dark mode.

## 0.2.1

### Fixed

- `Herald.handleRemoteMessage` waits for the sync push refresh to finish (8 seconds at most) before it returns, so FCM no longer stops the process mid-refresh. Called on the main thread it still returns at once.

## 0.2.0

### Added

- Sync push handling. Herald sends a silent push (`herald_sync` = "1") after it writes new content cards or in-app messages for a user; the SDK refreshes them in the background with the usual ETag check. A sync push never shows a notification and is never logged as a push open, and one that arrives within 30 seconds of the last one is skipped.
  - iOS: `Herald.shared.handleRemoteNotification(_:)`, called from `application(_:didReceiveRemoteNotification:fetchCompletionHandler:)`; it returns true for a Herald sync push (complete with `.newData`) and false otherwise. Needs the Remote notifications background mode.
  - Android: herald-fcm's `HeraldMessagingService` handles sync pushes on its own. Apps with their own `FirebaseMessagingService` call `Herald.handleRemoteMessage(data)` from `onMessageReceived`.

### Fixed

- iOS: `HeraldNotificationService` adds the push's `herald_actions` buttons when `aps.category` is a Herald category (an id starting with `herald.`), not only when `aps.category` is absent. A category the app registered itself is still kept.
- Push payloads that carry `herald_sync` are never treated as a push to open (iOS `handleNotificationResponse`, Android `handleNotificationIntent`).

## 0.1.0

The first public release. iOS 16 and later; Android 8.0 (API level 26) and later.

### Distribution

- iOS: Swift Package Manager, from `https://github.com/ender1311/herald-ios`.
- Android: JitPack, as `com.github.ender1311.herald-android:herald-core`, `herald-ui` and `herald-fcm`.
- Source for both under the Apache License 2.0.

### Modules

| iOS | Android | Contents |
|---|---|---|
| `HeraldSDK` | `herald-core` | Identity, events, sessions, push registration, content card data, in-app message rules |
| `HeraldUI` | `herald-ui` | Default content card feed and in-app message views, with theming and dark mode |
| `HeraldNotificationService` | `herald-fcm` | Push images and action buttons (iOS extension); FCM service, token sync, channel and notification display (Android) |

### Data collection

- Users: anonymous and identified users, `identify` with traits, `reset`, user switching, and identity verification with user tokens in three modes (required, optional, off).
- Events: `track`, `screen`, `trackPurchase`, user attributes, email and phone contacts, channel subscriptions, and an app-supplied location.
- Sessions with a configurable inactivity timeout.
- Two device data tiers, with a minimal mode. No advertising identifiers, carrier or automatic location.
- An on-disk queue of up to 1,000 events, batched uploads, retries with backoff, and validation of every call on the device.
- `setEnabled` and `wipeData` for consent and deletion. Calls made before `configure` are kept, up to 1,000.
- A privacy manifest in `HeraldSDK`.

### Push

- APNs and FCM token registration, re-sent after sign-in and sign-out.
- A permission prompt helper on both platforms that records the push subscription.
- Open tracking, deep link routing, and `push_open` in-app triggers.
- Images: a Notification Service Extension class on iOS, big picture style on Android.
- Up to three action buttons from a `herald_actions` payload key, reported as an open, then a button tap.

### Content cards

- Classic, captioned image and image-only cards; pinning, expiry, categories and extras.
- A default feed with impression, click and swipe-to-dismiss logging.
- Data APIs for a custom UI.

### In-app messages

- Slideup, modal, full-screen and HTML messages.
- Triggers on session start, custom events with property filters, and push opens; priority, re-eligibility, expiry and a minimum interval.
- Pending messages that wait until they can show, a delegate to show, hold or drop each one, and `showNext()`.
- Default views and presenter, with themes, per-message colors, custom views and accessibility support.
- Debug-only preview hooks: `debugLoadMessages` and `debugShowInAppMessage`.

### Known limitations

- Herald authors classic and captioned image cards, and slideup and modal messages that trigger at session start, once. Other card and message options work in the SDK and the sync API, and creating them from Herald is planned. See [Rebuilding cards and in-app messages](https://beaconfrontier.com/herald/docs/migration/rebuilding-cards-and-messages).
- Herald's push senders do not yet add action buttons, a per-message Android channel or silent pushes.
- App keys cannot be rotated.
