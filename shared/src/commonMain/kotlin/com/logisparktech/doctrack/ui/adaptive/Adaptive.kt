package com.logisparktech.doctrack.ui.adaptive

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max

/** Maximum widths that keep content readable on tablets instead of stretching edge to edge. */
object ContentWidth {
    /** Forms and settings-style single columns. */
    val Form = 720.dp

    /** Plain lists. */
    val List = 760.dp

    /** Grids and multi-pane screens. */
    val Wide = 1200.dp
}

/**
 * Horizontal space for a screen's content: [start]/[end] are the paddings to put on a full-width
 * scroll container (so it still scrolls from anywhere) and [contentWidth] is what is left between them.
 */
@Immutable
data class Gutter(val start: Dp, val end: Dp, val contentWidth: Dp) {
    fun padding(top: Dp = 0.dp, bottom: Dp = 0.dp) = PaddingValues(start = start, top = top, end = end, bottom = bottom)
}

/**
 * Fills the available space and centres [content] at no more than [maxContentWidth], keeping at
 * least [minGutter] at the sides. [insets] (e.g. a Scaffold's content padding) are added at the
 * sides so content clears display cutouts and the navigation rail in landscape.
 */
@Composable
fun AdaptiveContainer(
    maxContentWidth: Dp,
    modifier: Modifier = Modifier.fillMaxSize(),
    insets: PaddingValues = PaddingValues(0.dp),
    minGutter: Dp = 16.dp,
    content: @Composable (Gutter) -> Unit,
) {
    val direction = LocalLayoutDirection.current
    BoxWithConstraints(modifier) {
        val insetStart = insets.calculateStartPadding(direction)
        val insetEnd = insets.calculateEndPadding(direction)
        val usable = maxWidth - insetStart - insetEnd
        val side = max(minGutter, (usable - maxContentWidth) / 2)
        content(Gutter(insetStart + side, insetEnd + side, max(0.dp, usable - side * 2)))
    }
}

/** For a scrolling Column: centres it at no more than [maxWidth]. Put it after `verticalScroll`. */
fun Modifier.centeredContent(maxWidth: Dp = ContentWidth.Form): Modifier =
    fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = maxWidth)
