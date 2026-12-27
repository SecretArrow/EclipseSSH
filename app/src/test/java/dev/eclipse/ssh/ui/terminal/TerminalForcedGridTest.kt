package dev.eclipse.ssh.ui.terminal

import android.graphics.Typeface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The app's replica of the termlib renderer's size math - the one the fill math and the
 * frame-hider both run on. A drift from the library's own search is not a cosmetic bug: the
 * fill would leave the grid a row short of flush, and the cover would miss the library's
 * forced-grid frame by a hairline of green. So the properties pinned here are the ones that
 * keep the replica honest: the search's answer fits, never overshoots the bounds, and the
 * cell height is snapped the same way the library snaps it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TerminalForcedGridTest {
    private val density = 2f
    private val typeface = Typeface.MONOSPACE

    @Test
    fun `the fitted font's grid fits the viewport it was searched for`() {
        // 80 columns on a phone-shaped viewport: the search's own answer, fed back into the
        // same measurement, must land inside the box on both axes - that is the invariant the
        // library's binary search guarantees and the fill math leans on.
        val font = findForcedFontSize(typeface, density, 40, 80, availableWidth = 720f, availableHeight = 1280f)
        val (gridW, gridH) = forcedGridPixels(typeface, density, font, 40, 80)
        assertTrue("width $gridW overflows 720", gridW <= 720f)
        assertTrue("height $gridH overflows 1280", gridH <= 1280f)
    }

    @Test
    fun `a viewport too small for the minimum font clamps instead of failing`() {
        // 400 columns into a sliver of a viewport: nothing fits even at the floor, and the
        // search returns the floor rather than a size the renderer cannot draw.
        val font = findForcedFontSize(typeface, density, 24, 400, availableWidth = 100f, availableHeight = 100f)
        assertEquals(TERMINAL_FORCED_MIN_FONT_SP, font, 0.01f)
    }

    @Test
    fun `the cell height is a whole number of pixels`() {
        // The library snaps its cell to whole pixels so adjacent rows share a pixel boundary;
        // the replica must snap identically or the fill math drifts a row every few dozen.
        val height = terminalCellHeight(typeface, density, 13f)
        assertEquals(height, kotlin.math.floor(height), 0.001f)
    }
}
