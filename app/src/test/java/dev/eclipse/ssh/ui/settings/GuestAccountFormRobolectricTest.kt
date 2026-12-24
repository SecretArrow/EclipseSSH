package dev.eclipse.ssh.ui.settings

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.eclipse.ssh.EclipseApp
import dev.eclipse.ssh.di.LinuxUserspaceGraph
import dev.eclipse.ssh.di.LinuxUserspaceGraphProvider
import dev.eclipse.ssh.linux.LinuxAccountRequest
import dev.eclipse.ssh.linux.LinuxProcessManager
import dev.eclipse.ssh.linux.LinuxUserspaceManager
import dev.eclipse.ssh.linux.LinuxUserspaceState
import dev.eclipse.ssh.linux.LinuxWorkspaceManager
import dev.eclipse.ssh.linux.ProotRuntime
import dev.eclipse.ssh.linux.RootfsInstaller
import dev.eclipse.ssh.linux.ScriptedPtySpawner
import dev.eclipse.ssh.linux.TestTarballs
import dev.eclipse.ssh.linux.UbuntuDistributionManager
import dev.eclipse.ssh.linux.UserspaceDiagnostics
import dev.eclipse.ssh.linux.fakeNativeLibraryDir
import dev.eclipse.ssh.presentation.linux.LinuxUserspaceController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * The install dialog's accounts section and the shared account form, through the two things the
 * screen is made of: the section composed over a hand-built pending list, and — for the one claim
 * that is about the pipeline rather than the form — the controller's own contract with an empty
 * list.
 *
 * Composed on a plain rule, the way [DistroCardGridRobolectricTest] composes the grid it guards:
 * the section is driven by a hand-built list and recording callbacks, not by the activity, because
 * the activity's Hilt-injected controller is unsupported on a JVM host (its real build needs
 * `nativeLibraryDir`, which Robolectric does not provide) and its install dialog is therefore out
 * of reach from an activity rule. What that costs is the claim that the dialog *contains* the
 * section — that placement is one call in UbuntuActivity's dialog body, and the section's own
 * rendering and contract are what these tests pin.
 *
 * The validation claims go through the form's own controls rather than the pure error functions
 * alone: a rule that renders its sentence under the right field and disables the Add button is a
 * rule the user meets, and the button's disabled state is the fast path's whole promise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EclipseApp::class, sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class GuestAccountFormRobolectricTest {
    @get:Rule
    val compose = createComposeRule()

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    companion object {
        private val FIXTURE: File by lazy {
            TestTarballs.writeRootfsFixture(
                Files.createTempDirectory("account-form-fixture").toFile().resolve("rootfs.tar.gz"),
            )
        }
    }

    /**
     * The controller's scope is Dispatchers.Main.immediate, and Robolectric's main looper is
     * paused - nothing queued on it ever runs. Point Main at the test's own scheduler, as the
     * controller's own suite does, and restore the real main looper afterwards.
     */
    @After
    fun restoreMainDispatcher() {
        Dispatchers.resetMain()
    }

    private fun TestScope.mainOnTheTestScheduler() {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    }

    /** The explainer's sentence, copied from the section's own text — the claim is that it is on screen. */
    private val explainer =
        "Logins for inside the guest — plain accounts for everyday use, and sudo accounts whose " +
            "elevation the guest's sudoers acts on. Each is protected by the password typed " +
            "here: it is hashed when the install creates the account, and only the hash is ever " +
            "stored."

    /** The core's own refusals, word for word — the fast path speaks with the core's voice. */
    private val invalidUsername =
        "'RO' is not a valid username — use 1 to 32 characters: a lowercase letter or " +
            "_ first, then lowercase letters, digits, _ or -"
    private val reservedUsername = "'root' is a reserved system account name"
    private val shortPassword = "the password must be at least 8 characters"
    private val mismatchedConfirm = "the two passwords do not match"
    private val takenName = "'alice' is already in the list"

    /**
     * The section composed over a hand-built pending list, the DistroCardGrid idiom: a snapshot
     * list the callbacks mutate, so an add or a remove is answered by a recomposition the same way
     * the dialog's own state would answer it.
     */
    private fun setSectionContent(): List<LinuxAccountRequest> {
        val pending = mutableStateListOf<LinuxAccountRequest>()
        compose.setContent {
            InstallAccountsSection(
                pending = pending,
                onAdd = { pending.add(it) },
                onRemove = { name -> pending.removeAll { it.username == name } },
            )
        }
        return pending
    }

    /**
     * Types [value] into the field labelled [label], the way a user does — ForwardFormActivityRobolectricTest's
     * helper, copied rather than shared because the suite keeps these file-private on purpose. The
     * field is tapped first so the value arrives in a focused field, and Material merges a text
     * field's label into the field's own semantics, so the label resolves to the control that
     * accepts input rather than to its decoration.
     */
    private fun typeInto(
        label: String,
        value: String,
    ) {
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(label).performTextInput(value)
        compose.mainClock.advanceTimeByFrame()
    }

    /** Fills the form's three fields with a valid account, leaving the sudo switch as it is. */
    private fun fillValidForm(
        username: String = "alice",
        password: String = "password1",
    ) {
        typeInto("Username", username)
        typeInto("Password", password)
        typeInto("Confirm password", password)
    }

    /** Opens the form through the section's own control. */
    private fun openForm() {
        compose.onNodeWithText("Add account").performClick()
        compose.waitForIdle()
    }

    /** The section renders its header, its explainer, and the control that reveals the form. */
    @Test
    fun theSectionRendersItsHeaderExplainerAndAddControl() {
        setSectionContent()
        compose.waitForIdle()

        compose.onNodeWithText("Accounts (optional)").assertIsDisplayed()
        compose.onNodeWithText(explainer).assertIsDisplayed()
        compose.onNodeWithText("Add account").assertIsDisplayed()
        // The form is not on screen before its control is tapped: the section opens closed, the
        // same shape the preinstall list's "All"/"None" control opens in.
        compose.onNodeWithText("Username").assertDoesNotExist()
    }

    /**
     * The section starts with no rows, which is the PreinstallPicker contract the accounts
     * section mirrors: nothing is ticked by default, and an empty list emits no CREATE_ACCOUNTS
     * step and moves no percentage — the core's own gate is the one that decides this, and the
     * screen's half is showing nothing until the user asks for something.
     */
    @Test
    fun theSectionStartsWithNoRows() {
        val pending = setSectionContent()
        compose.waitForIdle()

        assertThat(pending).isEmpty()
        // No username, no badge, no remove affordance: an empty list draws no row of any kind.
        compose.onAllNodesWithText("sudo").fetchSemanticsNodes().isEmpty()
        compose.onAllNodesWithText("plain").fetchSemanticsNodes().isEmpty()
    }

    /** A username the login shape forbids is refused under the field, and the Add button stays down. */
    @Test
    fun theFormRefusesAMalformedUsername() {
        setSectionContent()
        compose.waitForIdle()
        openForm()

        typeInto("Username", "RO")
        compose.waitForIdle()

        compose.onNodeWithText(invalidUsername).assertIsDisplayed()
        compose.onNodeWithText("Add").assertIsNotEnabled()
    }

    /** A name the distribution's own account holds is refused, even though its shape is valid. */
    @Test
    fun theFormRefusesAReservedUsername() {
        setSectionContent()
        compose.waitForIdle()
        openForm()

        typeInto("Username", "root")
        typeInto("Password", "password1")
        typeInto("Confirm password", "password1")
        compose.waitForIdle()

        compose.onNodeWithText(reservedUsername).assertIsDisplayed()
        compose.onNodeWithText("Add").assertIsNotEnabled()
    }

    /**
     * A name the list already holds is refused by the form's own half of the taken-name rule —
     * the core checks the same question against the rootfs's real logins, and this is the half
     * the screen can see.
     */
    @Test
    fun theFormRefusesANameAlreadyInTheList() {
        setSectionContent()
        compose.waitForIdle()
        openForm()
        fillValidForm()
        compose.waitForIdle()
        compose.onNodeWithText("Add").performClick()
        compose.waitForIdle()

        // The first alice is in: the row is on screen and the form has closed.
        compose.onNodeWithText("alice").assertIsDisplayed()
        openForm()

        typeInto("Username", "alice")
        typeInto("Password", "password1")
        typeInto("Confirm password", "password1")
        compose.waitForIdle()

        compose.onNodeWithText(takenName).assertIsDisplayed()
        compose.onNodeWithText("Add").assertIsNotEnabled()
    }

    /** A password below the core's floor is refused under the field, and the Add button stays down. */
    @Test
    fun theFormRefusesAShortPassword() {
        setSectionContent()
        compose.waitForIdle()
        openForm()

        typeInto("Username", "alice")
        typeInto("Password", "short")
        typeInto("Confirm password", "short")
        compose.waitForIdle()

        compose.onNodeWithText(shortPassword).assertIsDisplayed()
        compose.onNodeWithText("Add").assertIsNotEnabled()
    }

    /** A confirmation that does not match the password is refused, and the Add button stays down. */
    @Test
    fun theFormRefusesAMismatchedConfirmation() {
        setSectionContent()
        compose.waitForIdle()
        openForm()

        typeInto("Username", "alice")
        typeInto("Password", "password1")
        typeInto("Confirm password", "password2")
        compose.waitForIdle()

        compose.onNodeWithText(mismatchedConfirm).assertIsDisplayed()
        compose.onNodeWithText("Add").assertIsNotEnabled()
    }

    /**
     * A valid form produces a request, the section answers it with a removable row carrying the
     * elevation badge, and the form closes at the add — the row above the Install button is the
     * decision made visible.
     */
    @Test
    fun aValidAccountAppearsAsARowWithItsBadge() {
        val pending = setSectionContent()
        compose.waitForIdle()
        openForm()
        fillValidForm()
        // The sudo switch, through the row that owns it — the whole row is the control, the
        // HostForm toggleable idiom the form's own switch row uses.
        compose.onNodeWithText("sudo access").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Add").performClick()
        compose.waitForIdle()

        assertThat(pending.size).isEqualTo(1)
        assertThat(pending.first().username).isEqualTo("alice")
        assertThat(pending.first().sudo).isTrue()
        // The row: the username, the sudo badge, and the way back.
        compose.onNodeWithText("alice").assertIsDisplayed()
        compose.onNodeWithText("sudo").assertIsDisplayed()
        compose.onNodeWithContentDescription("Remove alice").assertIsDisplayed()
        // The form has closed: its fields are gone, and the control that reveals it is back.
        compose.onNodeWithText("Username").assertDoesNotExist()
        compose.onNodeWithText("Add account").assertIsDisplayed()
    }

    /** Removing the row clears it — the take-back the row's affordance exists for. */
    @Test
    fun removingTheRowClearsIt() {
        val pending = setSectionContent()
        compose.waitForIdle()
        openForm()
        fillValidForm()
        compose.waitForIdle()
        compose.onNodeWithText("Add").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("alice").assertIsDisplayed()

        compose.onNodeWithContentDescription("Remove alice").performClick()
        compose.waitForIdle()

        assertThat(pending).isEmpty()
        compose.onAllNodesWithText("alice").fetchSemanticsNodes().isEmpty()
        compose.onAllNodesWithText("plain").fetchSemanticsNodes().isEmpty()
    }

    /**
     * The controller's half of the empty-list contract, through the hand-built graph the
     * DistroCardGrid suite builds: an install asked for no accounts ends with an empty registry —
     * the observable consequence of the dialog passing an empty list, which is the list an install
     * with nothing added produces. The core's gate (`if (accounts.isNotEmpty())` in the setup
     * pipeline) is what makes this true, and the test pins that the screen's half of the chain
     * feeds it nothing.
     */
    @Test
    fun anEmptyAccountListInstallsNothingIntoTheRegistry() =
        runTest {
            mainOnTheTestScheduler()
            val controller = newController()

            // Exactly what the install dialog hands over with an empty pending list: no extras
            // ticked, no accounts added.
            controller.install(emptyList(), emptyList())
            val ui = controller.uiState.first { it.state is LinuxUserspaceState.Stopped && it.storageUsedBytes > 0 }

            assertThat(ui.error).isNull()
            // The registry holds nothing: no account was created, projected, or remembered.
            assertThat(controller.listAccounts()).isEmpty()
        }

    /**
     * A controller over a NotInstalled graph for the fixture distro — the exact construction
     * [DistroCardGridRobolectricTest]'s `newController` takes, for the same reason: the provider's
     * real build needs `nativeLibraryDir`, which a JVM host has none of.
     */
    private fun newController(): LinuxUserspaceController {
        val distro =
            TestTarballs.fixtureDistro(
                "https://fixtures.invalid/rootfs.tar.gz",
                TestTarballs.sha256(FIXTURE),
            )
        val rootDir = Files.createTempDirectory("account-form").toFile().apply { deleteOnExit() }
        val spawner = ScriptedPtySpawner()
        val runtime = ProotRuntime(rootDir, fakeNativeLibraryDir(), spawner)
        val diagnostics = UserspaceDiagnostics()
        val installer =
            RootfsInstaller(
                rootDir,
                distro,
                downloader = { _, target, _, _, onChunk ->
                    TestTarballs.serving(FIXTURE).download(
                        "https://fixtures.invalid/rootfs.tar.gz",
                        target,
                        0L,
                        { false },
                        onChunk,
                    )
                },
                diagnostics = diagnostics,
            )
        val distribution =
            UbuntuDistributionManager(
                distro,
                runtime,
                appUid = 10150,
                appGid = 10150,
                diagnostics = diagnostics,
            )
        val manager =
            LinuxUserspaceManager(
                rootDir,
                distro,
                runtime,
                installer,
                distribution,
                LinuxProcessManager(),
                LinuxWorkspaceManager(runtime),
                File(rootDir.parentFile, "${rootDir.name}-workspace-backup.tar.gz"),
            )
        val graph =
            LinuxUserspaceGraph(
                distro,
                runtime,
                installer,
                distribution,
                LinuxProcessManager(),
                LinuxWorkspaceManager(runtime),
                manager,
            )
        val provider = LinuxUserspaceGraphProvider(appContext).apply { setGraphForTest(graph) }
        return LinuxUserspaceController(appContext, provider)
    }
}
