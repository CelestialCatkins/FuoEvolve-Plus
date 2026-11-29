package org.feeluown.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

internal fun shouldShowDetailBackNavigation(isAdaptiveDetailPane: Boolean): Boolean =
    !isAdaptiveDetailPane

@Composable
internal fun AdaptiveDetailNavigationIcon(content: @Composable () -> Unit) {
    if (shouldShowDetailBackNavigation(LocalAppIsAdaptiveDetailPane.current)) content()
}

/**
 * Shared detail-page shell used by provider and local-library resources.
 *
 * [LocalAppLayoutInfo] is evaluated at the navigation entry's bounds. An adaptive Navigation 3
 * pane uses the compact layout instead of creating a second split inside its available space.
 * Very wide desktop windows center a bounded reading area rather than stretching track rows.
 */
@Composable
internal fun AdaptiveDetailLayout(
    modifier: Modifier = Modifier,
    /** When true the detail header collapses while the list scrolls, freeing vertical space. */
    collapsibleHeader: Boolean = true,
    header: @Composable ColumnScope.(stacked: Boolean) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalAppLayoutInfo.current.useWideLayout) {
        BoxWithConstraints(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Row(
                modifier = Modifier
                    .width(maxWidth.coerceAtMost(1200.dp))
                    .fillMaxHeight()
                    .padding(horizontal = FuoSpacing.xl, vertical = FuoSpacing.lg),
                horizontalArrangement = Arrangement.spacedBy(FuoSpacing.xl),
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(min = 260.dp, max = 360.dp)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(FuoSpacing.lg),
                ) {
                    header(true)
                }
                Column(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(FuoSpacing.lg),
                ) {
                    content()
                }
            }
        }
    } else {
        var headerHeightPx by remember { mutableIntStateOf(0) }
        var collapsedPx by remember { mutableStateOf(0f) }
        // Once the header is fully collapsed it stays hidden until the list is scrolled back to
        // its very top. Without this latch any small upward drag popped the header back, which
        // made the list jump around while browsing.
        var collapsedLatched by remember { mutableStateOf(false) }
        val collapseConnection = remember(collapsibleHeader) {
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (!collapsibleHeader || headerHeightPx <= 0) return Offset.Zero
                    val delta = available.y
                    if (delta == 0f) return Offset.Zero
                    return if (delta < 0f) {
                        val amount = minOf(-delta, headerHeightPx - collapsedPx)
                        if (amount <= 0f) {
                            Offset.Zero
                        } else {
                            collapsedPx += amount
                            if (collapsedPx >= headerHeightPx - COLLAPSE_EPSILON_PX) {
                                collapsedPx = headerHeightPx.toFloat()
                                collapsedLatched = true
                            }
                            Offset(0f, -amount)
                        }
                    } else {
                        // Latched: upward drags must not reveal the header again.
                        if (collapsedLatched) return Offset.Zero
                        val amount = minOf(delta, collapsedPx)
                        if (amount <= 0f) {
                            Offset.Zero
                        } else {
                            collapsedPx -= amount
                            Offset(0f, amount)
                        }
                    }
                }

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    // The list hit its top and the user keeps pulling: that is the only moment
                    // the collapsed header comes back.
                    if (!collapsibleHeader) return Offset.Zero
                    if (collapsedLatched && available.y > 0f) {
                        collapsedLatched = false
                        collapsedPx = 0f
                    }
                    return Offset.Zero
                }
            }
        }
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = FuoSpacing.lg)
                .nestedScroll(collapseConnection),
            verticalArrangement = Arrangement.spacedBy(FuoSpacing.lg),
        ) {
            Layout(
                content = { Column { header(false) } },
                modifier = Modifier.fillMaxWidth().clipToBounds(),
            ) { measurables, constraints ->
                val placeable = measurables.first().measure(
                    constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity),
                )
                if (headerHeightPx != placeable.height) headerHeightPx = placeable.height
                val visible = (placeable.height - collapsedPx.toInt()).coerceIn(0, placeable.height)
                layout(constraints.maxWidth, visible) { placeable.place(0, 0) }
            }
            content()
        }
    }
}

/** Tolerance used when deciding that a header has been fully collapsed (sub-pixel rounding). */
private const val COLLAPSE_EPSILON_PX = 2f
