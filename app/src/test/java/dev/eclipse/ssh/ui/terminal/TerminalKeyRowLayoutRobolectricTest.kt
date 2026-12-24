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
 * The assertions are geometric rather than pixel-based, and they compare caps that fit the viewport:
 * within a row the left edge must grow with reading order (a Row lays out in order; a Box puts
 * everything at one x), and the second row must sit below the first. A cap scrolled past the
 * viewport's edge reports no usable position under Robolectric, so the order claim rides on the
 * first five caps of a row — CTRL through TAB, three hundred of the four hundred eleven dp the
 * qualifiers give — and both facts hold for every font and every device density, which is what makes
 * them worth pinning here rather than in an instrumentation golden.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EclipseApp::class, sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class TerminalKeyRowLayoutRobolectricTest {
    @get:Rule
    val compose = createComposeRule()

    /** The five caps every case below compares, in reading order: they fit the viewport together. */
    private val firstFive = listOf("CTRL", "ALT", "SHIFT", "ESC", "TAB")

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
     * Each of the first five must sit to the right of the one before it: that is the whole
     * difference between a row and a pile, because in a pile every cap shares one x and the second
     * comparison fails at once.
     */
    @Test
    fun capsLayOutSideBySideInsteadOfStackedInOnePile() {
        setBar(KeyBarPrefs())
        val caps = firstFive.map { compose.onNodeWithText(it).getBoundsInRoot() }
        for (index in 1 until caps.size) {
            assertWithMessage("cap $index does not sit to the right of cap ${index - 1}")
                .that(caps[index].left)
                .isGreaterThan(caps[index - 1].left)
        }
    }

    /**
     * DOUBLE mode halves the same sixteen caps onto two rows of eight: CTRL..the up arrow on the
     * first, the right arrow..the enter key on the second. The first row's visible caps lay out in
     * order within themselves, the second row's first two do the same, and the second row sits below
     * the first — the two facts a two-row bar is made of.
     */
    @Test
    fun twoRowsDrawBothRowsLaidOutWithinThemselves() {
        setBar(KeyBarPrefs(mode = KeyBarLayoutMode.DOUBLE))
        val rowOne = firstFive.map { compose.onNodeWithText(it).getBoundsInRoot() }
        val rowTwoFirst = compose.onNodeWithText("→").getBoundsInRoot()
        val rowTwoSecond = compose.onNodeWithText("HOME").getBoundsInRoot()
        for (index in 1 until rowOne.size) {
            assertWithMessage("the first row does not lay its caps out in order")
                .that(rowOne[index].left)
                .isGreaterThan(rowOne[index - 1].left)
        }
        assertWithMessage("the second row does not lay its caps out in order")
            .that(rowTwoSecond.left)
            .isGreaterThan(rowTwoFirst.left)
        assertWithMessage("the second row is not below the first")
            .that(rowTwoFirst.top)
            .isGreaterThan(rowOne.first().top)
    }
}
