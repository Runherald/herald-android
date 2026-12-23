package com.herald.sdk

import android.app.Activity

enum class InAppMessageType(internal val wire: String) {
    SLIDEUP("slideup"),
    MODAL("modal"),
    FULL("full"),
    HTML("html"),
    /** Questions in [InAppContent.survey]. */
    SURVEY("survey"),
    /** Onboarding pages in [InAppContent.screens]. */
    SCREENS("screens"),
    /** A bubble pointing at the view the app registered under [InAppContent.tooltipAnchor]. */
    TOOLTIP("tooltip"),
}

enum class TriggerType(internal val wire: String) {
    SESSION_START("session_start"),
    EVENT("event"),
    PUSH_OPEN("push_open"),
}

enum class FilterOperator(internal val wire: String) {
    EQ("eq"), NEQ("neq"), GT("gt"), GTE("gte"), LT("lt"), LTE("lte"), CONTAINS("contains"), EXISTS("exists"),
}

data class PropertyFilter(val key: String, val op: FilterOperator, val value: Any?)

data class InAppTrigger(
    val type: TriggerType,
    val event: String?,
    val propertyFilters: List<PropertyFilter>,
)

enum class ReEligibilityMode(internal val wire: String) { ONCE("once"), AFTER_HOURS("after_hours") }

data class ReEligibility(val mode: ReEligibilityMode, val hours: Double?)

enum class ButtonActionType(internal val wire: String) { DEEPLINK("deeplink"), URL("url"), CLOSE("close") }

data class ButtonAction(val type: ButtonActionType, val value: String?)

data class InAppButton(val id: String, val text: String, val action: ButtonAction)

data class InAppContent(
    val header: String?,
    val body: String?,
    val imageUrl: String?,
    val buttons: List<InAppButton>,
    val html: String?,
    /** "top" or "bottom" for slideups; null means the presenter's default. */
    val slideFrom: String?,
    val dismissAfterSeconds: Double?,
    /** A video to play in place of the image; [imageUrl] then holds its poster. */
    val videoUrl: String? = null,
    /** The video's poster (the same as [imageUrl]). */
    val videoPosterUrl: String? = null,
    /** Who made the stock photo or video, for apps that show a credit. */
    val credit: MediaCredit? = null,
    /** The questions of a [InAppMessageType.SURVEY] message. */
    val survey: InAppSurvey? = null,
    /** The pages of a [InAppMessageType.SCREENS] message. */
    val screens: InAppScreens? = null,
    /** The anchor ID of a [InAppMessageType.TOOLTIP] message ([header], [body] and [buttons] hold its text and button). */
    val tooltipAnchor: String? = null,
)

/** [NEXT] on the last page finishes the flow. */
enum class ScreensAction(internal val wire: String) {
    NEXT("next"), CLOSE("close"), DEEPLINK("deeplink"), PUSH_PERMISSION("push_permission"),
}

/** [url] is the deep link of a [ScreensAction.DEEPLINK] button. */
data class ScreensButton(val id: String, val text: String, val action: ScreensAction, val url: String? = null)

data class ScreensPage(val imageUrl: String?, val title: String, val body: String?, val buttons: List<ScreensButton>)

/**
 * Onboarding screens: 1 to 6 full-screen pages swiped in order. The default view sends `screens_viewed`,
 * `screens_button_tapped` and `screens_completed` with `messageId` = [id] (the campaign).
 */
data class InAppScreens(val id: String, val pages: List<ScreensPage>, val skippable: Boolean)

/**
 * Answers: NPS 0 to 10 and RATING 1 to 5 as numbers, SINGLE_CHOICE and TEXT as strings, MULTIPLE_CHOICE as a list of
 * strings, APP_RATING as "yes" or "no".
 */
enum class SurveyQuestionType(internal val wire: String) {
    NPS("nps"), RATING("rating"), SINGLE_CHOICE("single_choice"), MULTIPLE_CHOICE("multiple_choice"), TEXT("text"), APP_RATING("app_rating"),
}

/** [prompt] may hold `{app}`, the app's name. */
data class SurveyQuestion(val key: String, val type: SurveyQuestionType, val prompt: String, val choices: List<String> = emptyList()) {
    /** The question id an app rating's "No" feedback is sent under. */
    val feedbackId: String get() = "${key}_feedback"
}

data class SurveyThankYou(val title: String, val body: String?)

/**
 * A survey message's 1 to 3 questions. [id] is the campaign the answers belong to; [key] names the person
 * attributes `survey.<key>.<question key>`. Send answers with [Herald.logSurveyAnswer].
 */
data class InAppSurvey(val id: String, val key: String, val questions: List<SurveyQuestion>, val thankYou: SurveyThankYou?)

/** Null fields mean "use the app theme". Colors are hex strings such as "#101828". */
data class InAppStyle(
    val backgroundColor: String?,
    val textColor: String?,
    val buttonColor: String?,
    val buttonTextColor: String?,
    val cornerRadius: Double?,
)

/** An in-app message synced from Herald and evaluated on the device. */
data class InAppMessage(
    val id: String,
    val type: InAppMessageType,
    val priority: Int,
    val trigger: InAppTrigger,
    val reEligibility: ReEligibility,
    val expiresAt: Long?,
    val content: InAppContent,
    val style: InAppStyle,
    val decisionId: String?,
)

enum class InAppDisplayDecision { DISPLAY, LATER, DISCARD }

/**
 * Lets the app show, hold or drop a triggered message. Asked at display time, on the SDK's background
 * thread; return quickly. LATER keeps the message pending: it is offered again (and the delegate asked
 * again) on the next trigger, foreground, activity resume or message close, or by [Herald.showNext].
 */
fun interface InAppMessageDelegate {
    fun shouldDisplay(message: InAppMessage): InAppDisplayDecision
}

/** Callbacks a presenter reports back through so Herald logs interactions and frees the screen. */
interface InAppMessageCallbacks {
    /** The message became visible. */
    fun onImpression()

    /** The user tapped the message body (buttonId null) or a button. */
    fun onClick(buttonId: String?)

    /** The message's video started playing (once per play). */
    fun onVideoPlay() {}

    /** The message's video played to the end (once per play). */
    fun onVideoComplete() {}

    /** The message left the screen, for any reason. Must be called exactly once. */
    fun onDismiss()

    /** For Herald's own presenter: in place of [onDismiss] when the message couldn't be drawn, so no dismissal is logged. */
    @HeraldModuleApi
    fun onFailed() = onDismiss()
}

/**
 * Draws in-app messages. herald-ui supplies the default; apps may provide their own.
 * Called on the main thread. Return true only when the message is now on screen; Herald then marks it
 * shown. Return false and Herald retries it on the next activity resume.
 */
fun interface InAppMessagePresenter {
    fun present(activity: Activity, message: InAppMessage, callbacks: InAppMessageCallbacks): Boolean

    /** Take down the message on screen without user action (the user was reset or switched). Main thread. */
    fun dismissCurrent() {}
}
