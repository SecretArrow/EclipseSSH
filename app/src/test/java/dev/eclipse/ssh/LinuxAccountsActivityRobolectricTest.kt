package dev.eclipse.ssh

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.google.common.truth.Truth.assertWithMessage
import dev.eclipse.ssh.ui.settings.LinuxAccountsActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The guest accounts screen, in its own window.
 *
 * A separate class from the management suite because the subject is what the window shows rather
 * than the row and dialogs inside it — and because of the constraint
 * [dev.eclipse.ssh.UbuntuActivityRobolectricTest] runs into and this one inherits: the
 * Hilt-injected controller is unsupported on a JVM host (its real build needs `nativeLibraryDir`,
 * which Robolectric does not provide), so the window renders its unsupported branch, and that
 * branch is the one assertable at this level. What the branch proves is the gate: a window with no
 * userspace to manage offers no account control — not a disabled one — and says why, the same rule
 * the userspace screen's own unsupported branch encodes.
 *
 * The manageable branch — the list, the switch, the dialogs — is asserted in
 * [dev.eclipse.ssh.ui.settings.LinuxAccountsManagementRobolectricTest], composed from the screen's
 * own composables over a hand-built list, because no controller a JVM host can build is ever in a
 * state the screen would offer it in.
 *
 * The title appears twice in the same case on this screen, as it does on every promoted destination:
 * once on the bar, and once on the row the body keeps. Hence a collection of at least two, with the
 * section header - the same words uppercased - asserted separately.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EclipseApp::class, sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class LinuxAccountsActivityRobolectricTest {
    @get:Rule
    val compose = createAndroidComposeRule<LinuxAccountsActivity>()

    /**
     * The row's own subtitle, kept by the window so the screen reads as the row that opened it.
     *
     * A named value rather than a literal in each test because two of them read it for different
     * claims — what it says, and where it was laid out — and two copies of a sentence this long
     * are two things to keep in step.
     */
    private val summary = "The logins inside the guest · sudoers and plain accounts"

    /**
     * Asserts the window names itself on the bar *and* on the row it keeps.
     *
     * A collection rather than `onNodeWithText`, which demands exactly one match and would fail on
     * the pair. Both copies are asserted displayed, so neither being off screen passes.
     */
    private fun AndroidComposeTestRule<*, *>.assertTitled(title: String) {
        val named = onAllNodesWithText(title)
        assertWithMessage("the window does not name itself twice: \"$title\"")
            .that(named.fetchSemanticsNodes().size)
            .isAtLeast(2)
        repeat(named.fetchSemanticsNodes().size) { named[it].assertIsDisplayed() }
    }

    /** `SettingsSection` renders `title.uppercase()`, which is a different string from both above. */
    private fun AndroidComposeTestRule<*, *>.assertSectionHeader(title: String) {
        onNode(hasText(title.uppercase())).assertIsDisplayed()
    }

    @Test
    fun theTitleIsOnTheBarAndRepeatedOnTheRow() {
        compose.waitForIdle()

        compose.assertTitled("Guest accounts")
    }

    @Test
    fun theCardHeaderNamesTheSection() {
        compose.waitForIdle()

        compose.assertSectionHeader("Guest accounts")
    }

    /**
     * The row keeps the summary, and its control counts what the registry holds.
     *
     * The count is zero because the window's controller has no graph to read a registry from — the
     * honest number for a device with no userspace, and the same read the management suite's
     * hand-built list stands in for.
     */
    @Test
    fun theRowKeepsTheSummaryAndCountsWhatTheRegistryHolds() {
        compose.waitForIdle()

        compose.onNodeWithText(summary).assertIsDisplayed()
        compose.onNodeWithText("0 accounts").assertIsDisplayed()
    }

    /**
     * No account control is offered without a userspace — not even a disabled one.
     *
     * The add control, the switch and the two dialogs' buttons are composed only inside the
     * manageable branch, and this window's state never reaches it, so their absence is asserting
     * the gate: a screen whose operations the core would refuse in every state here must not offer
     * them. "Add account" is the one whose presence would be a lie — the others are not even
     * strings this branch could produce.
     */
    @Test
    fun noAccountControlIsOfferedWithoutAUserspace() {
        compose.waitForIdle()

        assertWithMessage("the window offers an account control with no userspace to manage")
            .that(compose.onAllNodesWithText("Add account").fetchSemanticsNodes())
            .isEmpty()
    }

    /**
     * The branch's entire message: on a device that cannot run the userspace, the window says so
     * in the userspace screen's own words rather than looking broken.
     */
    @Test
    fun anUnsupportedDeviceIsToldSoRatherThanShownNothing() {
        compose.waitForIdle()

        compose.onNodeWithText("Not supported on this device's processor").assertIsDisplayed()
    }

    /**
     * The body is laid out in a window that carries the destination's own chrome.
     *
     * What a regression to a dialog would take away: the shell's own bar with its navigation icon,
     * and body content laid out inside the window rather than clipped beneath a fold.
     */
    @Test
    fun theBodyIsLaidOutInAWindowWithItsOwnChrome() {
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithText(summary).assertIsDisplayed()
    }
}
