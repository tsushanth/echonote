package com.kreativekoala.echonote.ui.components

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp

/**
 * A label that always stays on one line: when the text is wider than its slot (German "Einstellungen" in a bottom-navigation
 * tab on a 360 dp phone), the font steps down until it fits, never below [minFontSize]. Without this the tab wrapped as
 * "Einstellunge" / "n" (CV85 release check F9).
 */
@Composable
fun OneLineLabel(
    text: String,
    modifier: Modifier = Modifier,
    minFontSize: TextUnit = 9.sp,
) {
    val style = LocalTextStyle.current
    val start = if (style.fontSize.isSpecified) style.fontSize else 12.sp
    var fontSize by remember(text, start) { mutableStateOf(start) }
    var fits by remember(text, start) { mutableStateOf(false) }
    Text(
        text = text,
        modifier = modifier.drawWithContent { if (fits) drawContent() },
        style = style.copy(fontSize = fontSize),
        maxLines = 1,
        softWrap = false,
        textAlign = TextAlign.Center,
        onTextLayout = { layout ->
            // hasVisualOverflow stays false for a non-wrapping label that is wider than its slot, so compare widths directly.
            val tooWide = layout.multiParagraph.intrinsics.maxIntrinsicWidth > layout.size.width + 0.5f
            if ((tooWide || layout.hasVisualOverflow) && fontSize.value > minFontSize.value) {
                fontSize = (fontSize.value * 0.92f).coerceAtLeast(minFontSize.value).sp
            } else {
                fits = true
            }
        },
    )
}
