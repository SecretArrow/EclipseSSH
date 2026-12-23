package dev.eclipse.ssh

import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.google.common.truth.Truth.assertWithMessage
import dev.eclipse.ssh.data.model.AppSettings
import dev.eclipse.ssh.data.settings.SettingsRepository
import dev.eclipse.ssh.ui.settings.ShortcutBarActivity
import dev.eclipse.ssh.ui.terminal.KeyBarPrefsCodec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * The shortcut bar editor, in its own window.
 *
 * A separate class from the Settings suite because the subject is what the window shows rather than
 * the row that opens it.
 *
 * This is the one promoted screen whose title appears *twice in the same case*: the bar carries it, and
 * so does the [dev.eclipse.ssh.ui.settings.SettingRow] the window keeps as a summary of the row it came
 * from. So the title assertion here is a collection of at least two rather than a single node, and the
 * section header - the same words uppercased, a third string - is asserted on its own.
 *
 * The editor body itself is the one part not asserted, and the reason is scope rather than difficulty:
 * it is `ShortcutBarEditorBody`, which is the editor's own composable rather than this window's - the
 * deleted dialog drew the same one - so what it renders is the editor's subject. What this class pins
 * is that the window composed it at all - the count on the row above is read from the editor's live
 * working copy, so a count on screen is a statement that the editor state exists and is rendering -
 * plus the two actions the window owns and the discard guard's *absence* until there is something to
 * discard.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EclipseApp::class, sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class ShortcutBarActivityRobolectricTest {
    @get:Rule
    val compose = createAndroidComposeRule<ShortcutBarActivity>()

    /**
     * The row's own subtitle, kept by the window so the screen reads as the row that opened it.
     *
     * Belt and braces with [theTitleIsOnTheBarAndRepeatedOnTheRow]: that test proves the string is
     * present twice, this one proves the sentence under it is the Settings list's own.
     */
    private val subtitle = "Choose the keys on the bar, add custom buttons, set the rows"

    /**
     * Asserts the window names itself on the bar *and* on the row it keeps.
     *
     * Two nodes at minimum, and a collection rather than `onNodeWithText` for exactly that reason -
     * the single-node form demands one match and would fail on the pair. Both are asserted displayed,
     * so neither copy being off screen passes.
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

        compose.assertTitled("Shortcut bar")
    }

    @Test
    fun theCardHeaderNamesTheSection() {
        compose.waitForIdle()

        compose.assertSectionHeader("Shortcut bar")
    }

    @Test
    fun theRowKeepsTheSettingsListsOwnSubtitle() {
        compose.waitForIdle()

        compose.onNodeWithText(subtitle).assertIsDisplayed()
    }

    /**
     * The row's summary counts the arrangement the editor is actually holding.
     *
     * The expected number is not written down here, because writing it down would mean re-deriving the
     * app's default arrangement in a test file and then asserting the screen agreed with the copy. It
     * is read from the same two places the screen reads it from - the store's default blob, through the
     * codec the screen decodes it with, and the catalog the editor merges in - so what this asserts is
     * that the window reports *the arrangement it loaded* rather than a stale or invented number, and
     * that it spells the singular and the plural the way it always has.
     *
     * It is also the evidence that the editor body composed: the count lives inside the row the window
     * draws above that body, and a window that failed to build its editor state has no count to show.
     */
    @Test
    fun theRowCountsTheArrangementTheEditorLoaded() {
        compose.waitForIdle()

        val loaded = KeyBarPrefsCodec.decode(AppSettings().terminalKeyBarJson).withMissingStandardCaps()
        val buttons = loaded.caps.count { it.visible }
        val readout = if (buttons == 1) "1 button" else "$buttons buttons"

        compose.onNodeWithText(readout).assertIsDisplayed()
    }

    /**
     * The two actions this window owns are offered, and they are the dialog's.
     *
     * `Reset` queues a preset replacement - the confirmation it takes is the shared one, not a
     * reworded copy - and `Save` writes the whole blob. Neither is asserted *enabled*, because unlike
     * the key-generation screen this one has no in-flight flag at all: the same blob written twice is
     * the same blob, so a double tap costs a redundant write and nothing else.
     *
     * The dialog's "Cancel" has no twin here on purpose: leaving *is* Cancel on this screen, and the
     * back-out guard below is what asks before it drops anything.
     *
     * Scrolled to first, because the page does: the two buttons sit under the card, and the editor body
     * above them is taller than the window at any size the shortcut key set reaches. That is the same
     * shape `HostFormActivityRobolectricTest` asserts its Save through, and the alternative - asserting
     * them without scrolling - is a claim about the screen's height that this screen never made. It is
     * what failed when this class first ran for real: until the window could open at all, every test
     * here died at launch, so this one had never once reported the truth.
     */
    @Test
    fun theWindowOffersResetAndSave() {
        compose.waitForIdle()

        compose.onNodeWithText("Reset").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Save").performScrollTo().assertIsDisplayed()
    }

    /**
     * Nothing is offered to discard on open, because nothing has been changed yet.
     *
     * The guard is `enabled = editor.isDirty && !editor.hasSubDialog`, and a freshly opened editor is
     * not dirty - `isDirty` compares against the arrangement it opened on, *after* the standard caps
     * were merged in, so merely opening the screen is not a change. The dialog this replaces had no
     * such guard at all: its Cancel, its back and an outside tap all dropped the working copy
     * silently, which is the behaviour this screen deliberately does not copy.
     *
     * The confirmation is deliberately never opened here for the reason the known-hosts suite gives:
     * a Compose dialog is exactly what `waitForIdle` cannot settle, and the absence claim is about the
     * body anyway.
     */
    @Test
    fun nothingOffersToDiscardBeforeAnythingIsChanged() {
        compose.waitForIdle()

        assertWithMessage("the window asks about discarding edits that have not been made")
            .that(compose.onAllNodesWithText("Discard").fetchSemanticsNodes())
            .isEmpty()
    }

    /**
     * The body is laid out in a window that carries the destination's own chrome.
     *
     * Worth more here than on the sibling screens: the editor's body is what the dialog capped at 75%
     * of the screen height, and a frame like that coming back - the body letterboxed inside a window
     * that already scrolls - is what a regression here looks like. The header and the row are asserted
     * displayed without any scrolling first, which is the closest this level can come to saying the
     * page is the page.
     */
    @Test
    fun theBodyIsLaidOutInAWindowWithItsOwnChrome() {
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithText(subtitle).assertIsDisplayed()
    }

    /**
     * The store the window's own save writes to - the same DataStore the Hilt-injected repository
     * holds, because the delegate caches one store per classloader. A locally built repository
     * over the same application sees the same bytes the injected one writes.
     */
    private val repository get() = SettingsRepository(RuntimeEnvironment.getApplication())

    /** The whole suite shares one classloader and therefore one DataStore: leave the default behind. */
    @After
    fun restoreTheDefaultBar() {
        runBlocking { repository.setTerminalKeyBarJson("{}") }
    }

    /**
     * Drives frames and main-looper work until [condition] holds - `HostFormActivityRobolectricTest`'s
     * helper, copied rather than shared because the suite keeps these file-private on purpose.
     * `idleFor` rather than `idle` so the real work behind the store write comes due, and the
     * frame advance so the recomposition a dialog needs is composed, not merely scheduled.
     */
    private fun pumpUntil(
        timeoutMs: Long = 20_000,
        describe: () -> String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline && !condition()) {
            Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        check(condition()) { "timed out after ${timeoutMs}ms: ${describe()}" }
    }

    /** Makes an edit, saves, and asserts the store now holds what the editor showed. */
    @Test
    fun aSaveWritesTheEditedArrangementToTheStore() {
        compose.waitForIdle()

        // An edit the blob can carry: one fewer visible cap, made through the row's own switch.
        val loaded = KeyBarPrefsCodec.decode(AppSettings().terminalKeyBarJson).withMissingStandardCaps()
        val victim = loaded.caps.first { it.visible }
        val victimLabel =
            victim.label ?: dev.eclipse.ssh.ui.terminal.KeyBarCatalog
                .defaultLabel(victim)
        compose.onNodeWithContentDescription("Show $victimLabel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Save").performScrollTo().performClick()

        // The save is a real DataStore write on Dispatchers.IO, so the store is pumped until
        // the write has landed; reading it on the click's own thread would race the write and
        // assert against the default bar the editor opened on.
        val blob = { runBlocking { repository.settings.first().terminalKeyBarJson } }
        val defaultBlob = AppSettings().terminalKeyBarJson
        pumpUntil(describe = { "the save never reached the store" }) {
            blob() != defaultBlob
        }

        val saved = KeyBarPrefsCodec.decode(blob())
        assertWithMessage("the save wrote the default bar rather than the edited one")
            .that(saved.caps.count { it.visible })
            .isEqualTo(loaded.caps.count { it.visible } - 1)
    }

    /**
     * The window leaves on its own once the write has landed: a save whose window stayed would
     * read as a failed one, because the window closing *is* the confirmation the user gets.
     */
    @Test
    fun aSaveThatLandsClosesTheWindow() {
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Show SHIFT").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Save").performScrollTo().performClick()

        // The write is a real DataStore write on Dispatchers.IO: pump the looper until the
        // window has actually left, which is the confirmation a landed save gives the user.
        pumpUntil(describe = { "the window stayed open after a successful save" }) {
            compose.activity.isFinishing
        }
    }

    /**
     * The back arrow is a back press, not a second finish(): the arrow and the gesture are the
     * same event to the guard, so dirty edits ask before they go whichever way the user leaves.
     *
     * This is the gap that lost real arrangements: the arrow used to call `finish()` from outside
     * the body, so the discard guard never fired for it, and the only leave that always worked -
     * the arrow, the one a thumb reaches for - silently dropped whatever the editor was holding.
     */
    @Test
    fun theBackArrowAsksBeforeDroppingDirtyEdits() {
        compose.waitForIdle()

        // The row's own switch contentDescription is unique to the editor list (the preview
        // carries no per-cap descriptions), so the toggle is unambiguous even with the
        // preview drawing the same labels on screen.
        // The ESC row sits below the fold on this window, so the row is scrolled to before
        // it is tapped - a click injected at an off-screen row's coordinates lands on nothing,
        // and a guard test that never made an edit would prove nothing about the guard.
        compose.onNodeWithContentDescription("Show ESC").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Back").performClick()

        // A Compose dialog is what waitForIdle cannot settle, so the tree is read through the
        // pump until the question is actually on it.
        pumpUntil(describe = { "the arrow dropped dirty edits without asking" }) {
            compose.onAllNodesWithText("Discard your changes?").fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * A clean editor leaves immediately through the same arrow: the guard is armed by *changes*,
     * not by the arrow being a back press, so an untouched screen falls through to the default
     * back behaviour and finishes.
     */
    @Test
    fun theBackArrowLeavesWhenThereIsNothingToGuard() {
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Back").performClick()

        pumpUntil(describe = { "a clean editor was asked to confirm its own dismissal" }) {
            compose.activity.isFinishing
        }
    }

    /**
     * The whole cap row is the switch: a tap anywhere on the row answers, which is the point of
     * promoting the row to the control. The row's count readout is what proves the tap landed -
     * it reads the same working copy the row just wrote.
     */
    @Test
    fun theCapRowItselfTogglesItsCap() {
        compose.waitForIdle()

        val loaded = KeyBarPrefsCodec.decode(AppSettings().terminalKeyBarJson).withMissingStandardCaps()
        val before = loaded.caps.count { it.visible }
        val readoutBefore = if (before == 1) "1 button" else "$before buttons"
        compose.onNodeWithText(readoutBefore).assertIsDisplayed()

        // The row's own description names the cap and lives only on the editor row - the
        // preview draws the same label but carries no description - so the toggle is aimed at
        // the row the way a thumb aims anywhere along it.
        compose.onNodeWithContentDescription("Show ESC").performScrollTo().performClick()

        val after = before - 1
        val readoutAfter = if (after == 1) "1 button" else "$after buttons"
        pumpUntil(describe = { "tapping the row did not toggle the cap it names" }) {
            compose.onAllNodesWithText(readoutAfter).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * The live preview: the editor renders the bar itself, through the same composable the
     * terminal does, so an edit is answered by the bar *above* the list before any save. The
     * default bar's first cap is CTRL; after hiding it, the preview row no longer carries it.
     */
    @Test
    fun theEditorPreviewsTheBarItIsEditing() {
        compose.waitForIdle()

        // The preview draws real TerminalKeyCap boxes, so the CTRL cap - the default bar's
        // first - is on screen as part of the preview before anything is edited.
        val capsBefore = compose.onAllNodesWithText("CTRL").fetchSemanticsNodes()
        assertWithMessage("the editor drew no preview of the bar it is editing")
            .that(capsBefore.size)
            .isAtLeast(1)

        // Toggle CTRL off through its own row - the switch's description names the cap and
        // lives only on the editor row, never on the preview.
        compose.onNodeWithContentDescription("Show CTRL").performClick()

        // The preview no longer renders the hidden cap: every CTRL node left on screen belongs
        // to the editor list, so the count drops by exactly the preview's copy.
        val capsAfter = { compose.onAllNodesWithText("CTRL").fetchSemanticsNodes().size }
        pumpUntil(describe = { "the preview still shows a cap the edit hid" }) {
            capsAfter() < capsBefore.size
        }
    }
}
