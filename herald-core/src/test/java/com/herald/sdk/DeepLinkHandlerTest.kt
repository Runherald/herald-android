package com.herald.sdk

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** I5: Herald.openUrl routes links through deepLinkHandler before ACTION_VIEW, as iOS does. */
class DeepLinkHandlerTest {
    @After
    fun clearHandler() {
        Herald.deepLinkHandler = null
    }

    @Test
    fun openUrlAsksTheHandlerFirst() {
        val seen = mutableListOf<String>()
        Herald.deepLinkHandler = { url -> seen += url; url.startsWith("lumen://") }
        Herald.openUrl("lumen://plan/today")
        Herald.openUrl("https://example.com") // handler returns false: falls back to ACTION_VIEW (no context in tests)
        assertEquals(listOf("lumen://plan/today", "https://example.com"), seen)
    }

    @Test
    fun aThrowingHandlerNeverReachesTheApp() {
        Herald.deepLinkHandler = { throw IllegalStateException("boom") }
        Herald.openUrl("lumen://x") // logged, not thrown
    }

    @Test
    @OptIn(HeraldModuleApi::class)
    fun blockedSchemesNeverReachTheHandlerOrActionView() {
        // SDK audit 2026-12-14 SEC-7/AND-11: one rule for push, card, banner, button and HTML links.
        assertTrue(Herald.opensOutside("https://example.com/plus"))
        assertTrue(Herald.opensOutside("lumen://plus"))
        val blocked = listOf(
            "file:///sdcard/x", "CONTENT://com.host.app.provider/1", "javascript:alert(1)", "data:text/html,x", "about:blank",
            "blob:https://x/1", "intent://scan/#Intent;scheme=zxing;end",
        )
        (blocked + "relative/path").forEach { assertFalse(it, Herald.opensOutside(it)) }
        val seen = mutableListOf<String>()
        Herald.deepLinkHandler = { url -> seen += url; true }
        blocked.forEach(Herald::openUrl)
        Herald.openUrl("lumen://plus")
        Herald.openUrl("/plans/1") // no scheme: the app's handler may route it; ACTION_VIEW never gets it
        assertEquals(listOf("lumen://plus", "/plans/1"), seen)
    }

    @Test
    fun pushTapsNeedTheTapTokenOrFcmsTrayMarker() {
        // SDK audit 2026-12-14 AND-1: a background FCM notification message is drawn by the system, without the token.
        val dir = Files.createTempDirectory("herald-tap").toFile()
        val token = com.herald.sdk.internal.TapToken.get(dir)
        assertTrue(Herald.isHeraldTap(token, null, dir)) // drawn by herald-fcm
        assertTrue(Herald.isHeraldTap(null, "0:1700000000000000%abc", dir)) // drawn by the system from FCM
        assertFalse(Herald.isHeraldTap(null, null, dir)) // another app's intent with Herald's extras
        assertFalse(Herald.isHeraldTap("0".repeat(32), "", dir))
        assertFalse(Herald.isHeraldTap(token, null, null)) // before configure
    }
}
