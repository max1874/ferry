package com.max1874.ferry

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contrast gates for enabled text and essential boundaries, including our actual alpha composites. */
class FerryThemeTest {
    @Test fun textLinksAndStatusMessagesRemainReadableOnEveryAppSurface() {
        for (dark in listOf(false, true)) {
            val colors = ferryColors(dark)
            val surfaces = mapOf(
                "canvas" to colors.canvas, "navigation" to colors.navigation, "panel" to colors.panel,
                "inset" to colors.inset, "input" to colors.input, "elevated" to colors.elevated,
                "hover" to colors.hover, "selected" to colors.selected, "outgoing" to colors.outgoing,
            )
            val text = mapOf(
                "text" to colors.text, "secondary text" to colors.secondaryText,
                "link/action" to colors.accent, "error" to colors.error, "offline warning" to colors.warning,
            )
            for ((surface, background) in surfaces) for ((role, foreground) in text) {
                contrastAtLeast("$dark $role on $surface", foreground, background, 4.5f)
            }
        }
    }

    @Test fun nativeFilledControlsAndErrorContainersKeepTheirPairedTextReadable() {
        for (dark in listOf(false, true)) {
            val scheme = ferryColorScheme(dark)
            val pairs = mapOf(
                "primary" to (scheme.onPrimary to scheme.primary),
                "secondary" to (scheme.onSecondary to scheme.secondary),
                "tertiary" to (scheme.onTertiary to scheme.tertiary),
                "primary container" to (scheme.onPrimaryContainer to scheme.primaryContainer),
                "secondary container" to (scheme.onSecondaryContainer to scheme.secondaryContainer),
                "tertiary container" to (scheme.onTertiaryContainer to scheme.tertiaryContainer),
                "error" to (scheme.onError to scheme.error),
                "error container" to (scheme.onErrorContainer to scheme.errorContainer),
                "inverse surface" to (scheme.inverseOnSurface to scheme.inverseSurface),
                "inverse action" to (scheme.inversePrimary to scheme.inverseSurface),
            )
            for ((role, pair) in pairs) contrastAtLeast("$dark $role", pair.first, pair.second, 4.5f)
        }
    }

    @Test fun inputAndFocusOutlinesRemainVisibleAgainstBothSidesOfTheBoundary() {
        for (dark in listOf(false, true)) {
            val colors = ferryColors(dark)
            for (surface in listOf(colors.input, colors.navigation, colors.canvas, colors.panel, colors.elevated)) {
                contrastAtLeast("$dark control outline", colors.outline, surface, 3f)
                contrastAtLeast("$dark focused outline", colors.accent, surface, 3f)
            }
        }
    }

    @Test fun queueTextIsMeasuredAfterItsAlphaFillIsComposited() {
        for (dark in listOf(false, true)) {
            val colors = ferryColors(dark)
            for (text in listOf(colors.text, colors.secondaryText, colors.accent, colors.error)) {
                contrastAtLeast("$dark queue text", text, colors.queue, 4.5f)
            }
            // The labeled queue container has a decorative edge. Essential input/focus
            // outlines retain their independent 3:1 gate above.
        }
    }

    @Test fun tagBadgesKeepContrastIndependentlyOfTheirParentSurface() {
        for (dark in listOf(false, true)) for (tag in TagColor.entries + listOf(null)) {
            val colors = tagPillColors(tag, ferryColorScheme(dark))
            assertTrue("The tag background must not depend on the parent tint", colors.background.alpha == 1f)
            contrastAtLeast("$dark tag $tag", colors.content, colors.background, 4.5f)
        }
    }

    @Test fun navigationMessagesAndSelectionKeepDistinctSurfaces() {
        for (dark in listOf(false, true)) {
            val colors = ferryColors(dark)
            assertNotEquals("Navigation must remain separate from the canvas", colors.navigation, colors.canvas)
            assertNotEquals("Messages must remain separate from the canvas", colors.panel, colors.canvas)
            assertNotEquals("Outgoing messages have their own surface", colors.panel, colors.outgoing)
            assertNotEquals("A selected item must not look like hover", colors.selected, colors.hover)
        }
    }

    private fun contrastAtLeast(label: String, foreground: Color, background: Color, minimum: Float) {
        val first = foreground.luminance()
        val second = background.luminance()
        val ratio = (maxOf(first, second) + .05f) / (minOf(first, second) + .05f)
        assertTrue("$label: $ratio:1 is below $minimum:1", ratio >= minimum)
    }
}
