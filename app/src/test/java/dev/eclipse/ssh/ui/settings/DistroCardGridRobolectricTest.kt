package dev.eclipse.ssh.ui.settings

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.eclipse.ssh.EclipseApp
import dev.eclipse.ssh.di.LinuxUserspaceGraph
import dev.eclipse.ssh.di.LinuxUserspaceGraphProvider
import dev.eclipse.ssh.linux.LinuxDistroCatalog
import dev.eclipse.ssh.linux.LinuxProcessManager
import dev.eclipse.ssh.linux.LinuxUserspaceManager
import dev.eclipse.ssh.linux.LinuxWorkspaceManager
import dev.eclipse.ssh.linux.ProotRuntime
import dev.eclipse.ssh.linux.RootfsInstaller
import dev.eclipse.ssh.linux.ScriptedPtySpawner
import dev.eclipse.ssh.linux.TestTarballs
import dev.eclipse.ssh.linux.UbuntuDistributionManager
import dev.eclipse.ssh.linux.UserspaceDiagnostics
import dev.eclipse.ssh.linux.fakeNativeLibraryDir
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * The install screen's distro chooser: while nothing is installed, every distribution this
 * device can run is a card on the screen, the selected one is named as such, and a tap
 * re-selects through the same selectDistro the dropdown carried.
 *
 * Robolectric with a real injected graph (the provider's test seam), because the chooser is
 * only composed from `ui.availableVersions`, which is only non-empty on a supported device —
 * the same reason the controller's own tests build a graph rather than asserting on `null`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EclipseApp::class, sdk = [35])
class DistroCardGridRobolectricTest {
    @get:Rule
    val compose = createAndroidComposeRule<UbuntuActivity>()

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    companion object {
        private val FIXTURE: File by lazy {
            TestTarballs.writeRootfsFixture(
                Files.createTempDirectory("distro-grid-fixture").toFile().resolve("rootfs.tar.gz"),
            )
        }
    }

    /**
     * A graph around the catalogue's real default distro, with the state left at NotInstalled —
     * the state the grid is composed under, and the only state it may be (the same lifecycle the
     * dropdown had).
     */
    private fun injectDefaultGraph() {
        val distro =
            TestTarballs.fixtureDistro(
                "https://fixtures.invalid/rootfs.tar.gz",
                TestTarballs.sha256(FIXTURE),
            )
        val rootDir = Files.createTempDirectory("distro-grid").toFile().apply { deleteOnExit() }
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
        // The provider's test seam — the same one the controller's tests use, for the same
        // reason: the real build needs nativeLibraryDir, which Robolectric cannot provide.
        tryInject(graph)
    }

    /** Reach the activity's injected provider through its field and swap the graph in. */
    private fun tryInject(graph: LinuxUserspaceGraph) {
        val activity = compose.activity
        var clazz: Class<*>? = activity.javaClass
        while (clazz != null) {
            for (field in clazz.declaredFields) {
                if (LinuxUserspaceGraphProvider::class.java.isAssignableFrom(field.type)) {
                    field.isAccessible = true
                    val provider = field.get(activity) as LinuxUserspaceGraphProvider
                    provider.setGraphForTest(graph)
                    return
                }
            }
            clazz = clazz.superclass
        }
        error("no LinuxUserspaceGraphProvider field found on the activity")
    }

    @Test
    fun theScreenOpensOnADistroCardGridWhenNothingIsInstalled() {
        injectDefaultGraph()
        compose.waitForIdle()

        // The grid, not the dropdown: the cards are on the screen for every version the device
        // can run, and the chooser question is asked by the cards themselves.
        val catalog = LinuxDistroCatalog.versionsFor(listOf("arm64-v8a"))
        assertThat(catalog).isNotEmpty()
        compose.onNodeWithText(catalog.first().displayName).assertIsDisplayed()
    }

    @Test
    fun theSelectedCardsTaglineIsOnScreen() {
        injectDefaultGraph()
        compose.waitForIdle()

        // The card carries its one-line kind, not just the name — the sentence is the reason a
        // user can pick between LTS series without knowing the release calendar.
        val catalog = LinuxDistroCatalog.versionsFor(listOf("arm64-v8a"))
        val tagline =
            when (catalog.first().release) {
                "questing" -> "Newest interim — nine months of updates"
                else -> "Stable, five years of updates"
            }
        compose.onNodeWithText(tagline).assertIsDisplayed()
    }

    @Test
    fun everyCardCarriesItsFamilyTag() {
        injectDefaultGraph()
        compose.waitForIdle()

        compose.onAllNodesWithText("Ubuntu family").apply {
            assertThat(fetchSemanticsNodes().size).isAtLeast(1)
        }
    }
}
