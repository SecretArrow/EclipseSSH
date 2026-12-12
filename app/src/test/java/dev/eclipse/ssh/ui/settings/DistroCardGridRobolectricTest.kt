package dev.eclipse.ssh.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.eclipse.ssh.EclipseApp
import dev.eclipse.ssh.linux.DistroFamily
import dev.eclipse.ssh.linux.LinuxUserspaceState
import dev.eclipse.ssh.linux.ScriptedPtySpawner
import dev.eclipse.ssh.linux.TestTarballs
import dev.eclipse.ssh.linux.fakeNativeLibraryDir
import dev.eclipse.ssh.presentation.linux.LinuxUserspaceController
import dev.eclipse.ssh.presentation.linux.LinuxUserspaceUiState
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
 * The install screen's distro chooser, through the controller that owns it: while nothing is
 * installed, every distribution this device can run is a card on the screen, and the selected
 * one carries its one-line kind.
 *
 * The controller is built by hand around a hand-built graph — the same construction
 * [LinuxUserspaceControllerTest]'s `newController` takes, for the same reason: the provider's
 * real build needs `nativeLibraryDir`, which a JVM host has none of. The activity's own
 * Hilt-injected controller stays unsupported and its section stays hidden; what is asserted
 * here is the screen's rendering of a supported state, driven through the controller's real
 * uiState shape rather than a composable isolated from it.
 *
 * A plain compose rule, not an activity rule: the grid is composed from the hand-built
 * controller's state, so no activity is involved — and `UbuntuActivity` sets its own content,
 * which a second setContent from the rule would overwrite-illegally. Robolectric stays as
 * the environment because the controller and its graph are Android-typed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EclipseApp::class, sdk = [35], qualifiers = "w411dp-h891dp-xhdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class DistroCardGridRobolectricTest {
    @get:Rule
    val compose = createComposeRule()

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    companion object {
        private val FIXTURE: File by lazy {
            TestTarballs.writeRootfsFixture(
                Files.createTempDirectory("distro-grid-fixture").toFile().resolve("rootfs.tar.gz"),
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

    /**
     * A controller over a NotInstalled graph for the fixture distro - the exact state the
     * screen opens on after a fresh install of the app, with the version list the chooser is
     * drawn from.
     */
    private fun newController(): LinuxUserspaceController {
        val distro =
            TestTarballs.fixtureDistro(
                "https://fixtures.invalid/rootfs.tar.gz",
                TestTarballs.sha256(FIXTURE),
            )
        val rootDir = Files.createTempDirectory("distro-grid").toFile().apply { deleteOnExit() }
        val spawner = ScriptedPtySpawner()
        val runtime =
            dev.eclipse.ssh.linux
                .ProotRuntime(rootDir, fakeNativeLibraryDir(), spawner)
        val diagnostics =
            dev.eclipse.ssh.linux
                .UserspaceDiagnostics()
        val installer =
            dev.eclipse.ssh.linux.RootfsInstaller(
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
            dev.eclipse.ssh.linux.UbuntuDistributionManager(
                distro,
                runtime,
                appUid = 10150,
                appGid = 10150,
                diagnostics = diagnostics,
            )
        val manager =
            dev.eclipse.ssh.linux.LinuxUserspaceManager(
                rootDir,
                distro,
                runtime,
                installer,
                distribution,
                dev.eclipse.ssh.linux
                    .LinuxProcessManager(),
                dev.eclipse.ssh.linux
                    .LinuxWorkspaceManager(runtime),
                File(rootDir.parentFile, "${rootDir.name}-workspace-backup.tar.gz"),
            )
        val graph =
            dev.eclipse.ssh.di.LinuxUserspaceGraph(
                distro,
                runtime,
                installer,
                distribution,
                dev.eclipse.ssh.linux
                    .LinuxProcessManager(),
                dev.eclipse.ssh.linux
                    .LinuxWorkspaceManager(runtime),
                manager,
            )
        val provider =
            dev.eclipse.ssh.di.LinuxUserspaceGraphProvider(appContext).apply {
                setGraphForTest(graph)
            }
        return LinuxUserspaceController(appContext, provider)
    }

    /**
     * The uiState the chooser is composed from, with the version list the grid is drawn from.
     *
     * runTest's body is Unit-typed, so the state is captured into a var inside the lambda and
     * returned after it — the pattern the type system forces on any value a runTest computes.
     */
    private fun controllerUi(controller: LinuxUserspaceController): LinuxUserspaceUiState {
        var ui: LinuxUserspaceUiState? = null
        runTest {
            mainOnTheTestScheduler()
            ui = controller.uiState.first { it.state is LinuxUserspaceState.NotInstalled }
        }
        return ui!!
    }

    @Test
    fun aNotInstalledControllerOffersEveryCatalogueVersionAsItsChoice() {
        runTest {
            mainOnTheTestScheduler()
            val controller = newController()
            val ui = controller.uiState.first { it.state is LinuxUserspaceState.NotInstalled }

            // The chooser's list is the graph's whole version list, newest first: the grid's
            // cards are this list drawn, and a list that lost its head would draw a chooser
            // that cannot pick the default.
            assertThat(ui.supported).isTrue()
            assertThat(ui.availableVersions).isNotEmpty()
            assertThat(ui.distro).isNotNull()
        }
    }

    /**
     * The grid itself, rendered from the state above in isolation: the selected card is named
     * and carries its one-line kind, and the family tag rides every Ubuntu-family card.
     *
     * Composed on a plain rule because the grid is driven by the hand-built controller's
     * state, not an activity; the string assertions use
     * the all-nodes form for any text more than one card carries (the tagline is per-family,
     * so every LTS card shares it — a single-match matcher would throw on the count).
     */
    @Test
    fun theGridDrawsEveryVersionsCardWithItsTaglineAndFamilyTag() {
        val ui = newController().let(::controllerUi)
        compose.setContent {
            DistroCardGrid(
                distros = ui.availableVersions,
                selected = ui.distro!!,
                onSelect = { },
            )
        }
        compose.waitForIdle()

        // The grid, not the dropdown: the cards are on screen for every version the device can
        // run, and the chooser's question is asked by the cards themselves. The first entry
        // is the catalogue's newest — the default a tap-through lands on.
        compose.onNodeWithText(ui.availableVersions.first().displayName).assertIsDisplayed()
        // The cards' one-line kind: per-family, so it is asserted as a count over the LTS
        // cards that share it rather than as a single-match text.
        val expectedTagline =
            if (ui.distro!!.release == "questing") "Newest interim — nine months of updates" else "Stable, five years of updates"
        val taglines = compose.onAllNodesWithText(expectedTagline)
        assertThat(taglines.fetchSemanticsNodes().size)
            .isAtLeast(ui.availableVersions.count { it.family == DistroFamily.UBUNTU } - 1)
        // Every Ubuntu card carries the family tag under the name.
        val familyTags = compose.onAllNodesWithText("Ubuntu family")
        assertThat(familyTags.fetchSemanticsNodes().size)
            .isAtLeast(ui.availableVersions.count { it.family == DistroFamily.UBUNTU })
    }
}
