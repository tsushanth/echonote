package com.kreativekoala.echonote.uicheck

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.text.TextLayoutResult
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.ui.navigation.BottomNavItem
import com.kreativekoala.echonote.ui.theme.EchoNoteTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/*
 * CV85 release check F9: in German the Settings tab wrapped as "Einstellunge" / "n" on the S22 (360 dp wide). Every bottom-tab
 * label must stay on one line, unclipped, in long-word languages and at a large font size.
 */
@RunWith(RobolectricTestRunner::class)
// Real text measurement (the default legacy mode measures every character as 1 px, so nothing ever looks too wide).
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h780dp-xxhdpi")
class BottomNavLabelTest {
    @get:Rule val compose = createComposeRule()

    private val tabs = listOf(BottomNavItem.Recordings, BottomNavItem.Folders, BottomNavItem.Favorites, BottomNavItem.Settings)

    private fun assertLabelsOnOneLine(locale: String, fontScale: Float = 1f) {
        RuntimeEnvironment.setQualifiers("+$locale")
        RuntimeEnvironment.setFontScale(fontScale)
        val res = RuntimeEnvironment.getApplication().resources
        compose.setContent { EchoNoteTheme { TabFrame(BottomNavItem.Settings) {} } }
        compose.waitForIdle()
        for (tab in tabs) {
            val label = res.getString(tab.labelResId)
            // The icon's contentDescription repeats the label; the label Text is the node that lays out text.
            val nodes = compose.onAllNodesWithText(label, useUnmergedTree = true).fetchSemanticsNodes()
            val layouts = nodes.mapNotNull { node ->
                val results = mutableListOf<TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
                results.firstOrNull()
            }
            assertFalse("$locale: no text layout for \"$label\"", layouts.isEmpty())
            for (layout in layouts) {
                assertEquals("$locale x$fontScale: \"$label\" wraps", 1, layout.lineCount)
                // Not hasVisualOverflow: the semantics action rebuilds the layout on a slow path that reports overflow for
                // centred one-line text that fits. The width check below is the one the screen-geometry kit uses.
                val needed = layout.multiParagraph.intrinsics.maxIntrinsicWidth
                assertTrue("$locale x$fontScale: \"$label\" needs ${needed}px but has ${layout.size.width}px", needed <= layout.size.width + 0.5f)
            }
        }
    }

    private fun <T> androidx.compose.ui.semantics.SemanticsConfiguration.getOrNull(
        key: androidx.compose.ui.semantics.SemanticsPropertyKey<T>,
    ): T? = if (contains(key)) get(key) else null

    @Test fun germanLabelsStayOnOneLine() {
        assertEquals("Einstellungen", RuntimeEnvironment.getApplication().also { RuntimeEnvironment.setQualifiers("+de") }
            .resources.getString(R.string.nav_settings))
        assertLabelsOnOneLine("de")
    }

    @Test fun germanLabelsStayOnOneLineAtLargeFont() = assertLabelsOnOneLine("de", fontScale = 1.3f)

    @Test fun russianLabelsStayOnOneLine() = assertLabelsOnOneLine("ru")

    @Test fun finnishLabelsStayOnOneLine() = assertLabelsOnOneLine("fi")
}
