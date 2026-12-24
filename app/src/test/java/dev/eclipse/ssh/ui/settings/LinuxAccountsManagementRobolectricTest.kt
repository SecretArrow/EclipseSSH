package dev.eclipse.ssh.ui.settings

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.google.common.truth.Truth.assertThat
import dev.eclipse.ssh.EclipseApp
import dev.eclipse.ssh.linux.GuestAccount
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * The management screen's own composables — the account row and its two dialogs — composed
 * directly over a hand-built list and recording callbacks, the DistroCardGridRobolectricTest
 * idiom applied one layer down.
 *
 * The activity is not the subject here, and the reason is the same one
 * [dev.eclipse.ssh.UbuntuActivityRobolectricTest] gives: its Hilt-injected controller is
 * unsupported on a JVM host (the real build needs `nativeLibraryDir`, which Robolectric does not
 * provide), so the window renders its empty branch — which
 * [dev.eclipse.ssh.LinuxAccountsActivityRobolectricTest] asserts at the window level. What is
 * asserted here is the screen's own furniture: that a registry record renders as a row with its
 * badge, its facts and its three named controls; that the elevation switch calls through and the
 * badge follows the list; that the change-password dialog validates with the same rules the add
 * form uses; and that deletion asks before it calls through, saying what is lost.
 *
 * The harness is a snapshot list plus recording lambdas rather than the real controller because
 * what the row owes the screen is a call and a rendering, and a recording callback carries both
 * without the coroutine machinery the real controller would drag in — the controller's own
 * contract with the manager is pinned by the controller's suite, and the wiring from these
 * callbacks to it is one line per operation in the activity.
 *
 * A Compose dialog is exactly what `waitForIdle` cannot settle — the reason
 * [dev.eclipse.ssh.ShortcutBarActivityRobolectricTest] and the forward-form suite pump by hand —
 * so every dialog claim here reads the tree through [pumpUntil], and each dialog stage gets its
 * own test method: `setContent` composes one frame per rule, and a field typed into twice is a
 * field appended to, not a field replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EclipseApp::class, sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
class LinuxAccountsManagementRobolectricTest {
    @get:Rule
    val compose = createComposeRule()

    /** The deletion dialog's full stakes, copied from the dialog's own text — the claim is that it is on screen. */
    private val deleteStakes =
        "This removes the account from the guest: its lines in /etc/passwd, /etc/group and " +
            "/etc/shadow, its home directory and everything in it, and the password the app " +
            "stored for it. The rest of the userspace — packages, files and the workspace — " +
            "is untouched. This cannot be undone."

    /** The core's password floor sentence, word for word — the dialog validates with the form's rules. */
    private val shortPassword = "the password must be at least 8 characters"
    private val mismatchedConfirm = "the two passwords do not match"

    /**
     * A registry record, the shape [GuestAccount] carries. The hash is a fixture string, never a
     * real one: the row renders the record's facts, and the password material is none of them —
     * the screen never sees a hash, let alone a plaintext.
     */
    private fun account(
        username: String,
        uid: Int = 1000,
        sudo: Boolean = false,
    ) = GuestAccount(
        username = username,
        uid = uid,
        sudo = sudo,
        passwordHash = "\$6\$fixture-salt\$fixture-hash",
        passwordSetDays = 19850,
    )

    /**
     * Drives frames and main-looper work until [condition] holds — the shortcut bar suite's
     * helper, copied rather than shared because the suite keeps these file-private on purpose.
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

    /** Waits for a string to be in the tree at all, visible or not. */
    private fun awaitText(
        text: String,
        describe: () -> String,
    ) = pumpUntil(describe = describe) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    /**
     * Types [value] into the field labelled [label], the way a user does — the forward-form
     * suite's helper, copied for the same reason. Material merges a text field's label into the
     * field's own semantics, so the label resolves to the control that accepts input and not to
     * its decoration.
     */
    private fun typeInto(
        label: String,
        value: String,
    ) {
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(label).performTextInput(value)
        compose.mainClock.advanceTimeByFrame()
    }

    /** The row renders the record: the name, the plain badge, and the uid and home a terminal reaches for. */
    @Test
    fun theRowRendersTheAccountWithItsBadgeAndFacts() {
        compose.setContent {
            GuestAccountRow(
                account = account("alice"),
                onChangePassword = { },
                onToggleSudo = { },
                onDelete = { },
            )
        }
        compose.waitForIdle()

        compose.onNodeWithText("alice").assertIsDisplayed()
        compose.onNodeWithText("plain").assertIsDisplayed()
        compose.onNodeWithText("uid 1000 · /home/alice").assertIsDisplayed()
    }

    /**
     * The elevation switch calls through with the account and the new state, and the badge follows
     * the list: the harness flips the record the way the screen's own refresh would after the
     * core's setSudo lands, and the row answers with the flipped badge — the switch is the control,
     * the badge is the truth, and the two are kept in step by the list between them.
     */
    @Test
    fun theSudoSwitchCallsThroughAndTheBadgeFollowsTheList() {
        val toggles = mutableListOf<Pair<String, Boolean>>()
        var accounts by mutableStateOf(listOf(account("alice")))
        compose.setContent {
            GuestAccountRow(
                account = accounts.first(),
                onChangePassword = { },
                onToggleSudo = { enabled ->
                    toggles += "alice" to enabled
                    accounts = accounts.map { if (it.username == "alice") it.copy(sudo = enabled) else it }
                },
                onDelete = { },
            )
        }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("sudo access for alice").performClick()
        compose.waitForIdle()

        assertThat(toggles).containsExactly("alice" to true)
        compose.onNodeWithText("sudo").assertIsDisplayed()
        compose.onAllNodesWithText("plain").fetchSemanticsNodes().isEmpty()
    }

    /** The row's two further actions are named controls: the key changes the password, the bin deletes. */
    @Test
    fun theRowOffersChangePasswordAndDeleteThroughNamedControls() {
        val passwordChanges = mutableListOf<String>()
        val deletes = mutableListOf<String>()
        compose.setContent {
            GuestAccountRow(
                account = account("alice"),
                onChangePassword = { passwordChanges += "alice" },
                onToggleSudo = { },
                onDelete = { deletes += "alice" },
            )
        }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Change password for alice").performClick()
        compose.onNodeWithContentDescription("Delete alice").performClick()
        compose.waitForIdle()

        assertThat(passwordChanges).containsExactly("alice")
        assertThat(deletes).containsExactly("alice")
    }

    /** A password below the core's floor is named under the field, and the Change button stays down. */
    @Test
    fun theChangePasswordDialogRefusesAShortPassword() {
        compose.setContent {
            ChangePasswordDialog(
                username = "alice",
                onDismiss = { },
                onSubmit = { },
            )
        }
        awaitText("Change the password for alice", describe = { "the dialog never composed" })

        typeInto("New password", "short")
        typeInto("Confirm password", "short")
        awaitText(shortPassword, describe = { "the short password was not named" })

        // The error text's existence is the awaitText above; the button's state is fetched, not
        // asserted into idleness — a focused field in a dialog window never stops blinking its
        // cursor, and waitForIdle never settles on that (the PIN suite's pumpUntil is the shape).
        pumpUntil(describe = { "the Change button never went down for a short password" }) {
            compose.onAllNodes(hasText("Change") and isEnabled()).fetchSemanticsNodes().isEmpty()
        }
    }

    /** A confirmation that does not match is named, and the Change button stays down. */
    @Test
    fun theChangePasswordDialogRefusesAMismatchedConfirmation() {
        compose.setContent {
            ChangePasswordDialog(
                username = "alice",
                onDismiss = { },
                onSubmit = { },
            )
        }
        awaitText("Change the password for alice", describe = { "the dialog never composed" })

        typeInto("New password", "password1")
        typeInto("Confirm password", "password2")
        awaitText(mismatchedConfirm, describe = { "the mismatch was not named" })

        // Fetched, not asserted into idleness — the same reason the short-password case gives:
        // the dialog's focused field blinks forever, and waitForIdle never settles on that.
        pumpUntil(describe = { "the Change button never went down for a mismatched confirmation" }) {
            compose.onAllNodes(hasText("Change") and isEnabled()).fetchSemanticsNodes().isEmpty()
        }
    }

    /**
     * Once both fields clear the rules the dialog hands the password out — the one tap that
     * carries plaintext, and the harness is where it lands, exactly as the controller's call would
     * receive it.
     */
    @Test
    fun theChangePasswordDialogOffersChangeOnceBothFieldsAreValid() {
        var submitted: String? = null
        compose.setContent {
            ChangePasswordDialog(
                username = "alice",
                onDismiss = { },
                onSubmit = { submitted = it },
            )
        }
        awaitText("Change the password for alice", describe = { "the dialog never composed" })

        typeInto("New password", "password1")
        typeInto("Confirm password", "password1")

        // Both fields clear the rules: the button arms. Its arming is pumped-and-fetched rather
        // than waited into idleness — a focused field in a dialog window never stops blinking its
        // cursor, and waitForIdle never settles on that (the PIN suite's tapSave is the shape).
        pumpUntil(describe = { "the Change button never armed with both fields valid" }) {
            compose.onAllNodes(hasText("Change") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        // The tap is the one that carries the plaintext out of the dialog.
        compose.onNodeWithText("Change").performClick()
        pumpUntil(describe = { "the tap never reached the harness" }) { submitted != null }

        assertThat(submitted).isEqualTo("password1")
    }

    /** The deletion asks first, and its question names what is lost in full. */
    @Test
    fun theDeleteDialogAsksBeforeItCallsThrough() {
        var confirmed = false
        compose.setContent {
            DeleteAccountDialog(
                username = "alice",
                onDismiss = { },
                onConfirm = { confirmed = true },
            )
        }
        awaitText("Delete alice?", describe = { "the confirmation never composed" })

        compose.onNodeWithText(deleteStakes).assertIsDisplayed()
        compose.onNodeWithContentDescription("Delete alice").performClick()
        compose.waitForIdle()

        assertThat(confirmed).isTrue()
    }

    /** Cancelling the deletion leaves the account alone — the confirmation is a question, not a formality. */
    @Test
    fun theDeleteDialogCancelLeavesTheAccountAlone() {
        var confirmed = false
        compose.setContent {
            DeleteAccountDialog(
                username = "alice",
                onDismiss = { },
                onConfirm = { confirmed = true },
            )
        }
        awaitText("Delete alice?", describe = { "the confirmation never composed" })

        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()

        assertThat(confirmed).isFalse()
    }
}
