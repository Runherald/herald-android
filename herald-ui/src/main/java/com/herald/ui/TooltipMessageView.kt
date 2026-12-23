package com.herald.ui

import android.graphics.Rect
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Rect as GeometryRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.herald.sdk.Herald
import com.herald.sdk.HeraldModuleApi
import com.herald.sdk.InAppMessage
import java.lang.ref.WeakReference

/**
 * Registers [view] as the anchor [id] that tooltip messages point at (for example `"log-workout"`). Call it once the
 * view is laid out on screen; Herald keeps a weak reference. A tooltip whose anchor isn't on screen waits until it
 * is, until the message expires. Main thread.
 */
fun Herald.registerAnchor(id: String, view: View) {
    TooltipAnchors.views[id] = WeakReference(view)
    // A tooltip may be waiting for this anchor.
    if (TooltipAnchors.waiting.remove(id)) showNext()
}

/** Main thread only. */
internal object TooltipAnchors {
    val views = mutableMapOf<String, WeakReference<View>>()

    /** Anchors a tooltip couldn't show for, so registering one retries it. */
    val waiting = mutableSetOf<String>()

    /** The anchor's visible bounds in its window, in pixels, while it is shown; else null. */
    fun bounds(id: String): Rect? {
        val view = views[id]?.get() ?: return null
        if (!view.isAttachedToWindow || !view.isShown) return null
        val loc = IntArray(2).also(view::getLocationInWindow)
        val rect = Rect(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
        return rect.takeIf { view.getGlobalVisibleRect(Rect()) }
    }
}

/**
 * A small bubble pointing at the app's registered anchor view, as on iOS: 8 dp from it with the arrow filling the gap,
 * below it when it fits there (or there is more room below), else above. Title, body and one button (Got it when the
 * message has none). Tapping outside the bubble, or back, dismisses.
 */
@OptIn(HeraldModuleApi::class)
@Composable
fun TooltipMessageView(message: InAppMessage, actions: InAppMessageActions, theme: HeraldTheme) {
    val colors = messageColors(message.style, theme)
    val light = !(theme.darkMode ?: isSystemInDarkTheme())
    val density = LocalDensity.current
    var originY by remember { mutableStateOf(0f) }
    var originX by remember { mutableStateOf(0f) }
    var bubbleHeight by remember { mutableStateOf(0.dp) }
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .onGloballyPositioned { originX = it.boundsInWindow().left; originY = it.boundsInWindow().top }
            .pointerInput(Unit) { detectTapGestures { actions.dismiss() } },
    ) {
        // Read on every layout: a view that left the screen after the tooltip showed closes it.
        val anchor = TooltipAnchors.bounds(message.content.tooltipAnchor ?: "")
        if (anchor == null) {
            LaunchedEffect(Unit) { actions.failed() } // the person didn't dismiss it
            return@BoxWithConstraints
        }
        with(density) {
            val gap = ARROW
            val top = (anchor.top - originY).toDp()
            val bottom = (anchor.bottom - originY).toDp()
            val midX = (anchor.exactCenterX() - originX).toDp()
            val roomBelow = maxHeight - bottom - gap - 24.dp
            val roomAbove = top - gap - 24.dp
            val below = bubbleHeight <= roomBelow || roomBelow >= roomAbove
            // Scrolls when large text makes it taller than the room beside the anchor.
            val room = (if (below) roomBelow else roomAbove).coerceAtLeast(120.dp)
            val width = minOf(300.dp, maxWidth - theme.spacing * 2)
            val left = (midX - width / 2).coerceIn(theme.spacing, maxWidth - width - theme.spacing)
            val tip = (midX - left).coerceIn(colors.cornerRadius + 10.dp, width - colors.cornerRadius - 10.dp)
            val shape = TooltipShape(tip, up = below, gap, colors.cornerRadius)
            val shown = minOf(bubbleHeight, room)
            Column(
                Modifier.width(width)
                    .offset(x = left, y = if (below) bottom else top - gap - shown)
                    .alpha(if (bubbleHeight > 0.dp) 1f else 0f)
                    .onSizeChanged { bubbleHeight = it.height.toDp() - gap }
                    // Taps inside the bubble don't dismiss.
                    .pointerInput(Unit) { detectTapGestures { } }
                    .shadow(6.dp, shape)
                    .background(colors.background, shape)
                    .then(if (light) Modifier.border(Dp.Hairline, Color.Black.copy(alpha = 0.12f), shape) else Modifier)
                    .padding(top = if (below) gap else 0.dp, bottom = if (below) 0.dp else gap)
                    .heightIn(max = room)
                    .verticalScroll(rememberScrollState())
                    .padding(theme.spacing),
            ) {
                message.content.header?.let {
                    Text(it, style = theme.typography.title, color = colors.text, modifier = Modifier.semantics(properties = headerSemantics))
                }
                message.content.body?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = theme.typography.body, color = colors.text)
                }
                Spacer(Modifier.height(8.dp))
                val button = message.content.buttons.firstOrNull()
                Button(
                    onClick = { if (button != null) actions.buttonClicked(button) else actions.dismiss() },
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(colors.cornerRadius),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.button, contentColor = colors.buttonText),
                ) { Text(button?.text ?: stringResource(R.string.herald_tooltip_got_it), style = theme.typography.button) }
            }
        }
    }
}

private val ARROW = 8.dp

/** The bubble and its arrow as one outline, so fill, hairline and shadow read as one piece (as on iOS). */
private class TooltipShape(val tipX: Dp, val up: Boolean, val arrow: Dp, val radius: Dp) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = with(density) {
        val a = arrow.toPx()
        val tip = tipX.toPx()
        val w = size.width
        val top = if (up) a else 0f
        val bottom = size.height - if (up) 0f else a
        val r = minOf(radius.toPx(), (bottom - top) / 2, w / 2)
        val path = Path().apply {
            moveTo(r, top)
            if (up) {
                lineTo(tip - a, top); lineTo(tip, 0f); lineTo(tip + a, top)
            }
            lineTo(w - r, top)
            arcTo(GeometryRect(w - 2 * r, top, w, top + 2 * r), 270f, 90f, false)
            lineTo(w, bottom - r)
            arcTo(GeometryRect(w - 2 * r, bottom - 2 * r, w, bottom), 0f, 90f, false)
            if (!up) {
                lineTo(tip + a, bottom); lineTo(tip, size.height); lineTo(tip - a, bottom)
            }
            lineTo(r, bottom)
            arcTo(GeometryRect(0f, bottom - 2 * r, 2 * r, bottom), 90f, 90f, false)
            lineTo(0f, top + r)
            arcTo(GeometryRect(0f, top, 2 * r, top + 2 * r), 180f, 90f, false)
            close()
        }
        Outline.Generic(path)
    }
}
