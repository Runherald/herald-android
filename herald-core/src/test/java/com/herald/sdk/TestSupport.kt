package com.herald.sdk

import com.herald.sdk.internal.DeviceContext
import com.herald.sdk.internal.HeraldCore
import com.herald.sdk.internal.HttpRequest
import com.herald.sdk.internal.HttpResponse
import com.herald.sdk.internal.Transport
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

fun fixture(name: String): String =
    requireNotNull(object {}.javaClass.getResource("/fixtures/$name")) { "missing fixture $name" }.readText()

/** 2026-11-09T14:00:00.000Z, the fixtures' timestamp. */
const val FIXTURE_NOW = 1_794_232_800_000L

internal val fixtureContext = DeviceContext(
    appName = "Lumen", appVersion = "4.2.0", appBuild = "812", appNamespace = "com.lumen.app",
    osName = "iOS", osVersion = "18.1", region = "US",
    manufacturer = "Apple", model = "iPhone16,1", deviceType = "phone",
    screenWidth = 393, screenHeight = 852, screenDensity = 3,
    locale = "en-US", language = "en", timezone = "America/Chicago",
    networkType = "wifi", pushAuthorization = "authorized",
)

internal class FakeTransport : Transport {
    val requests = mutableListOf<HttpRequest>()
    var batchResponse: () -> HttpResponse = { HttpResponse(200, emptyMap(), """{"data":{"accepted":1,"duplicates":0}}""") }
    /** Like the server: an anonymous request (no userId) gets empty lists. */
    var messagesResponse: (HttpRequest) -> HttpResponse = { request ->
        if ("userId=" in request.url) HttpResponse(200, mapOf("ETag" to "\"v1\""), fixture("messages.json"))
        else HttpResponse(200, emptyMap(), fixture("messages-empty.json"))
    }

    /** `GET /api/v1/sdk/config`; unchanged (304) unless a test says otherwise. */
    var configResponse: () -> HttpResponse = { HttpResponse(304, emptyMap(), "") }

    /** `POST {adivoURL}/v1/attribution`; 201 unless a test says otherwise. */
    var attributionResponse: () -> HttpResponse = { HttpResponse(201, emptyMap(), "{}") }

    val batches: List<JSONObject> get() = requests.filter { it.method == "POST" && !it.url.endsWith("/v1/attribution") }.map { JSONObject(it.body!!) }
    val attributions: List<HttpRequest> get() = requests.filter { it.url.endsWith("/v1/attribution") }
    val gets: List<HttpRequest> get() = requests.filter { it.method == "GET" && !it.url.endsWith("/sdk/config") }
    val configs: List<HttpRequest> get() = requests.filter { it.url.endsWith("/sdk/config") }

    override fun execute(request: HttpRequest): HttpResponse {
        requests += request
        return when {
            request.url.endsWith("/v1/attribution") -> attributionResponse()
            request.method == "POST" -> batchResponse()
            request.url.endsWith("/sdk/config") -> configResponse()
            else -> messagesResponse(request)
        }
    }
}

class TestClock(var now: Long = FIXTURE_NOW) {
    fun advance(ms: Long) {
        now += ms
    }
}

internal class CoreHarness(
    val dir: File = Files.createTempDirectory("herald").toFile(),
    val transport: FakeTransport = FakeTransport(),
    val clock: TestClock = TestClock(),
    /** Off by default: most tests assert exact queues. */
    lifecycle: Boolean = false,
    val options: HeraldOptions = HeraldOptions(trackLifecycleEvents = lifecycle),
    val ids: Iterator<String> = generateSequence(1) { it + 1 }.map { "id-$it" }.iterator(),
) {
    val cards = MutableStateFlow<List<ContentCard>>(emptyList())
    val banners = MutableStateFlow<List<Banner>>(emptyList())
    val heraldId = MutableStateFlow<String?>(null)
    val experiences = MutableStateFlow<Map<String, com.herald.sdk.internal.ExperienceVariant>>(emptyMap())

    fun newCore(
        context: DeviceContext = fixtureContext,
        mainDispatcher: kotlinx.coroutines.CoroutineDispatcher? = null,
        onRemoteConfigVersion: (String?) -> Unit = {},
        background: (() -> Unit) -> Unit = { it() },
        installReferrer: () -> String? = { null },
    ) = HeraldCore(
        dir = dir,
        appKey = "pk_test",
        endpoint = "https://herald.test/",
        options = options,
        transport = transport,
        contextProvider = { context },
        sdkVersion = "0.4.0",
        bundleId = "com.lumen.app",
        contentCards = cards,
        banners = banners,
        heraldId = heraldId,
        experiences = experiences,
        clock = { clock.now },
        random = Random(42),
        newId = { ids.next() },
        mainDispatcher = mainDispatcher,
        background = background,
        onRemoteConfigVersion = onRemoteConfigVersion,
        installReferrer = installReferrer,
    )
}

/**
 * Deep JSON equality. AGP 9 compiles unit tests against android.jar's org.json, which lacks the real library's
 * `similar` (the real library still runs the tests).
 */
fun JSONObject.similar(other: Any?): Boolean {
    if (other !is JSONObject || length() != other.length()) return false
    return keys().asSequence().all { key -> other.has(key) && jsonEqual(get(key), other.get(key)) }
}

private fun jsonEqual(a: Any?, b: Any?): Boolean = when (a) {
    is JSONObject -> a.similar(b)
    is org.json.JSONArray -> b is org.json.JSONArray && a.length() == b.length() && (0 until a.length()).all { jsonEqual(a.get(it), b.get(it)) }
    is Number -> b is Number && a.toDouble() == b.toDouble()
    else -> a == b
}
