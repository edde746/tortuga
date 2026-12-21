package com.edde746.tortuga.ui.focus

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection

/**
 * A scrolling column's or row's scrolling: an element that takes focus wholly in view stays where it is; one out of
 * view comes in as [platform] brings it (Android TV pivots it to 30 % of the height or width; elsewhere it comes just
 * inside the edge it was past). Without it, focus landing in a column (the wide details, TV's More panel, the player's
 * room panel) would scroll the lines above it off the screen, and in the Streams list's row of chips the chips before
 * it. In view means clear of [before] and [after] (px) at the container's ends, its top and bottom or its left and
 * right: a row's padding, which it scrolls across but where its chips go out of sight, so a chip there still comes in,
 * into the room between them (the first one back to its place at rest).
 */
internal class StayInViewSpec(private val platform: BringIntoViewSpec, private val before: Float = 0f, private val after: Float = 0f) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
        if (offset >= before && offset + size <= containerSize - after) 0f else platform.calculateScrollDistance(offset - before, size, containerSize - before - after)
}

/**
 * A sideways row's scrolling: an element that takes focus goes where [platform] brings it (Android TV pivots it to 30 %
 * of the width; elsewhere it comes just inside the edge it was past), but never into the row's padding, [before] and
 * [after] (px) at its left and right ends, which the row scrolls across but where its elements go out of sight under
 * the TV column or past the screen's margin: it stops at the padding's edge instead, so the first element walked back
 * to comes back to its place at rest.
 */
internal class ClearOfPaddingSpec(private val platform: BringIntoViewSpec, private val before: Float, private val after: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val distance = platform.calculateScrollDistance(offset, size, containerSize)
        // Where the element's leading edge lands.
        val start = offset - distance
        return when {
            start < before || size > containerSize - before - after -> offset - before
            start + size > containerSize - after -> offset + size - (containerSize - after)
            else -> distance
        }
    }
}

/**
 * [row], a row that scrolls sideways with [padding] at its ends, with focus bringing its elements in clear of that
 * padding ([ClearOfPaddingSpec]).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ClearOfPadding(padding: PaddingValues, row: @Composable () -> Unit) {
    val platform = LocalBringIntoViewSpec.current
    val direction = LocalLayoutDirection.current
    val (before, after) = with(LocalDensity.current) { padding.calculateLeftPadding(direction).toPx() to padding.calculateRightPadding(direction).toPx() }
    val spec = remember(platform, before, after) { ClearOfPaddingSpec(platform, before, after) }
    CompositionLocalProvider(LocalBringIntoViewSpec provides spec, content = row)
}
