package com.kreativekoala.echonote.ui.components

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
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
    minFontSize: TextUnit = 8.sp,
) {
    val style = LocalTextStyle.current
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val maxWidth = constraints.maxWidth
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
    val start = (if (style.fontSize.isSpecified) style.fontSize else 12.sp).value
    // Letter spacing is a fixed sp amount (labelMedium: 0.5 sp), so it has to shrink with the font or the text never fits.
    val spacing = style.letterSpacing
    fun at(size: Float): TextStyle = style.copy(
        fontSize = size.sp,
        letterSpacing = if (spacing.isSp) (spacing.value * size / start).sp else spacing,
    )
    var size = start
    var current = at(size)
    while (widthOf(current) > maxWidth && size > minFontSize.value) {
        size = (size * 0.92f).coerceAtLeast(minFontSize.value)
        current = at(size)
    }
    return current
}
