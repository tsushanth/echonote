package com.kreativekoala.echonote.ui.components

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp

/**
 * A label that always stays on one line: when the text is wider than its slot (German "Einstellungen" in a bottom-navigation
 * tab on a 360 dp phone), the font steps down until it fits, never below [minFontSize]. Without this the tab wrapped as
 * "Einstellunge" / "n" (CV85 release check F9).
 *
 * The size is chosen while measuring (BoxWithConstraints + TextMeasurer), in the same frame, so the first frame drawn is
 * already the fitted one.
 */
@Composable
fun OneLineLabel(
    text: String,
    modifier: Modifier = Modifier,
    /** The width the label may use when its parent measures it unbounded (Material3 NavigationBarItem does). */
    slotWidth: Dp? = null,
    minFontSize: TextUnit = 9.sp,
) {
    val style = LocalTextStyle.current
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else slotWidth?.let { with(density) { it.roundToPx() } } ?: Constraints.Infinity
        val fitted = remember(text, style, maxWidth, minFontSize) {
            fittedStyle(text, style, maxWidth, minFontSize) { s ->
                measurer.measure(text, s, softWrap = false, maxLines = 1, constraints = Constraints()).size.width
            }
        }
        Text(text = text, style = fitted, maxLines = 1, softWrap = false, textAlign = TextAlign.Center)
    }
}

/** The largest style, stepping the font down by 8 %, whose one-line width fits [maxWidth] px; [minFontSize] at the least. */
internal fun fittedStyle(text: String, style: TextStyle, maxWidth: Int, minFontSize: TextUnit, widthOf: (TextStyle) -> Int): TextStyle {
    if (text.isEmpty() || maxWidth == Constraints.Infinity) return style
    var size = (if (style.fontSize.isSpecified) style.fontSize else 12.sp).value
    var current = style.copy(fontSize = size.sp)
    while (widthOf(current) > maxWidth && size > minFontSize.value) {
        size = (size * 0.92f).coerceAtLeast(minFontSize.value)
        current = style.copy(fontSize = size.sp)
    }
    return current
}

/**
 * The width a Material3 NavigationBarItem label can show: the bar splits [barWidth] into [count] equal items 8 dp apart, and the
 * label sits 4 dp in from each side of its item (360 dp bar, 4 tabs: 76 dp). The item measures the label unbounded, so the label
 * has to be told.
 */
fun navBarLabelSlot(barWidth: Dp, count: Int): Dp =
    if (count <= 0) barWidth else ((barWidth - 8.dp * (count - 1)) / count - 8.dp).coerceAtLeast(24.dp)
