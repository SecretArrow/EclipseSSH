package dev.eclipse.ssh.ui.terminal

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.google.common.truth.Truth.assertWithMessage
import dev.eclipse.ssh.EclipseApp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The key row's layout container: a row's caps sit side by side, and the rows stack.
 *
 * The regression this class exists for: [KeyRowScroller] wrapped a row's caps in a `Box`, and a Box
 * stacks its children at one corner, so every cap of a row landed at the same spot — the bar drew a
 * single overlapping pile per row, one button however many caps were configured, two buttons for two
 * rows. The terminal's bar and the editor's preview both compose through [TerminalKeyRow], so both
 * showed the piled bar; the frame-level tests could not see it, because the pile is a layout fact
 * below the frame.
 *
 * The assertions are geometric rather than pixel-based: within a row the left edge must grow with
 * reading order (a Row lays out in order; a Box puts everything at one x), and the second row must
 * sit below the first. Both hold for every font and every device density, which is what makes them
 * worth pinning here rather than in an instrumentation golden.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EclipseApp::class, sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class TerminalKeyRowLayoutRobolectricTest {
    @get:Rule
    val compose = createComposeRule()

    private fun setBar(prefs: KeyBarPrefs) {
        compose.setContent {
            MaterialTheme {
                TerminalKeyRow(
                    latches = TerminalLatches(),
                    prefs = prefs,
                    onKey = { _, _, _, _ -> },
                    onText = {},
                    onChar = { _, _, _ -> },
                    background = Color.Black,
                )
            }
        }
    }

    /**
     * The default bar is one row of sixteen caps — the three latches then the [NAMED_ROW] keys.
     * The first and the last of them must not share an x: that is the whole difference between a
     * row and a pile. The last cap sits past the viewport's width, which a scroll container still
     * lays out and reports; its bounds are read root-relative, viewport or not.
     */
    @Test
    fun capsLayOutSideBySideInsteadOfStackedInOnePile() {
        setBar(KeyBarPrefs())
        val first = compose.onNodeWithText("CTRL").getBoundsInRoot()
        val last = compose.onNodeWithText("⏎").getBoundsInRoot()
        assertWithMessage(
            "the row's caps stack at one x instead of laying out in order: CTRL at x=%d, the last cap at x=%d",
            first.left,
            last.left,
        ).that(last.left).isGreaterThan(first.left)
    }

    /**
     * DOUBLE mode halves the same sixteen caps onto two rows of eight: CTRL..the up arrow on the
     * first, the right arrow..the enter key on the second. Each row lays out in order within
     * itself, and the second row sits below the first — the two facts a two-row bar is made of.
     */
    @Test
    fun twoRowsDrawBothRowsLaidOutWithinThemselves() {
        setBar(KeyBarPrefs(mode = KeyBarLayoutMode.DOUBLE))
        val rowOneFirst = compose.onNodeWithText("CTRL").getBoundsInRoot()
        val rowOneLast = compose.onNodeWithText("↑").getBoundsInRoot()
        val rowTwoFirst = compose.onNodeWithText("→").getBoundsInRoot()
        val rowTwoLast = compose.onNodeWithText("⏎").getBoundsInRoot()
        assertWithMessage("the first row does not lay its caps out in order")
            .that(rowOneLast.left).isGreaterThan(rowOneFirst.left)
        assertWithMessage("the second row does not lay its caps out in order")
            .that(rowTwoLast.left).isGreaterThan(rowTwoFirst.left)
        assertWithMessage("the second row is not below the first")
            .that(rowTwoFirst.top).isGreaterThan(rowOneFirst.top)
    }
}