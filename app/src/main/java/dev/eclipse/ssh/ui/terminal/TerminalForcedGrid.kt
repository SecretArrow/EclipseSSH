package dev.eclipse.ssh.ui.terminal

import android.graphics.Typeface
import android.text.TextPaint
import kotlin.math.ceil

/**
 * The app's copy of the termlib renderer's own size math.
 *
 * Two jobs need it. The first is the free axis: a width or height floor pins one axis of the
 * forced grid, and the other axis has to be filled - at the font the pinned axis dictates,
 * there is room for a different number of rows or columns than the session font suggested,
 * and taking them is what puts the grid flush against every edge (and gives the user the
 * rows the old estimate left dead).
 *
 * The second is the frame: termlib draws a green border around a forced grid - `Terminal.kt`'s
 * `TERMINAL_BORDER_WIDTH`, unconditional whenever `forcedSize` is set, with no parameter that
 * turns it off, in every version up to the one this app ships. The app hides that frame by
 * painting the terminal's own background over it, and painting over it needs the rect the
 * library drew it around. So the font search and the cell measurement here are kept
 * line-for-line with the library's `findOptimalFontSize` and `calculateDimensions`: a plain
 * `TextPaint`, an "M" for the width, ascent plus descent for the height, the same 0.1 search
 * epsilon and the same 6..30 sp bounds. Drift between the two searches would leave a hairline
 * of green; the cover stroke is a dp wide, which absorbs a fraction of a pixel and no more.
 */
internal const val TERMINAL_FORCED_MIN_FONT_SP = 6f

internal const val TERMINAL_FORCED_MAX_FONT_SP = 30f

/** The library's own binary-search tolerance, [FONT_SIZE_SEARCH_EPSILON] in Terminal.kt. */
private const val FONT_SIZE_SEARCH_EPSILON = 0.1f

/** The cell width at [fontSizeSp]: one "M", exactly the string the library measures. */
internal fun terminalCellWidth(
    typeface: Typeface,
    density: Float,
    fontSizeSp: Float,
): Float {
    val paint = TextPaint()
    paint.typeface = typeface
    paint.textSize = fontSizeSp * density
    return paint.measureText("M")
}

/**
 * The cell height at [fontSizeSp]: ascent plus descent, snapped to whole pixels exactly as the
 * library snaps it, because a fractional row pitch would drift a pixel every few dozen rows.
 */
internal fun terminalCellHeight(
    typeface: Typeface,
    density: Float,
    fontSizeSp: Float,
): Float {
    val paint = TextPaint()
    paint.typeface = typeface
    paint.textSize = fontSizeSp * density
    val metrics = paint.fontMetrics
    val height = ceil(metrics.descent - metrics.ascent)
    return if (height <= 0f) 20f else height
}

/**
 * The largest font size in sp whose [rows]×[cols] grid fits [availableWidth]×[availableHeight]
 * pixels - the library's [findOptimalFontSize] binary search, run with the same bounds and the
 * same epsilon so the app's answer is the library's answer to within the epsilon itself.
 *
 * A degenerate axis (rows or cols of 1) makes that axis's constraint trivially true, which is
 * how the free-axis computation asks for "the font the pinned axis alone dictates".
 */
internal fun findForcedFontSize(
    typeface: Typeface,
    density: Float,
    rows: Int,
    cols: Int,
    availableWidth: Float,
    availableHeight: Float,
): Float {
    var minSize = TERMINAL_FORCED_MIN_FONT_SP
    var maxSize = TERMINAL_FORCED_MAX_FONT_SP
    while (maxSize - minSize > FONT_SIZE_SEARCH_EPSILON) {
        val midSize = (minSize + maxSize) / 2f
        val width = cols * terminalCellWidth(typeface, density, midSize)
        val height = rows * terminalCellHeight(typeface, density, midSize)
        if (width <= availableWidth && height <= availableHeight) {
            minSize = midSize
        } else {
            maxSize = midSize
        }
    }
    return minSize.coerceIn(TERMINAL_FORCED_MIN_FONT_SP, TERMINAL_FORCED_MAX_FONT_SP)
}

/** The pixel rect a [rows]×[cols] grid drawn at [fontSizeSp] occupies: what the frame wraps. */
internal fun forcedGridPixels(
    typeface: Typeface,
    density: Float,
    fontSizeSp: Float,
    rows: Int,
    cols: Int,
): Pair<Float, Float> = cols * terminalCellWidth(typeface, density, fontSizeSp) to rows * terminalCellHeight(typeface, density, fontSizeSp)
