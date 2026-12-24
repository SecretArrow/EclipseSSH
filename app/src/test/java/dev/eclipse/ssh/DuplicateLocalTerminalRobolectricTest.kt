package dev.eclipse.ssh

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import com.google.common.truth.Truth.assertThat
import dev.eclipse.ssh.data.model.SessionTab
import dev.eclipse.ssh.linux.LocalLinuxHost
import dev.eclipse.ssh.linux.PtyProcess
import dev.eclipse.ssh.linux.PtySpawner
import dev.eclipse.ssh.linux.TestTarballs
import dev.eclipse.ssh.linux.fakeNativeLibraryDir
import dev.eclipse.ssh.presentation.MainViewModel
import dev.eclipse.ssh.presentation.linux.LinuxUserspaceController
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * "New Terminal" on a *local Linux* tab — the one route that used to be a silent no-op.
 *
 * The local environment's profile is synthesized from the live userspace state and never stored in
 * the host table, so `duplicateSession`'s host lookup — written for table-backed SSH hosts — found
 * nothing and returned before creating anything: no second shell, no error, a tap that did nothing
 * while the runtime under it happily supports N sessions. This suite holds the fallback that
 * answers for the synthesized profile, and the shell it must actually spawn.
 *
 * Robolectric rather than a plain JUnit suite because the route under test starts at the real
 * Hilt-injected [MainViewModel] of a real [MainActivity]: what is being verified is the wiring —
 * that a graph handed to the app's own controller reaches the duplicate through the same fields
 * production uses.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EclipseApp::class, sdk = [35])
class DuplicateLocalTerminalRobolectricTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val spawner = LocalScriptedPtySpawner()

    @After
    fun endEverySession() {
        runCatching { compose.runOnUiThread { viewModel().disconnectAll() } }
    }

    /**
     * Pumps the compose clock and Robolectric's main looper until [condition] holds - the same
     * idiom the SSH duplicate suite pumps with, minus its server counters.
     */
    private fun pumpUntil(
        timeoutMs: Long = 10_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline && !condition()) {
            androidx.compose.runtime.snapshots.Snapshot
                .sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame()
            org.robolectric.Shadows
                .shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(16))
        }
        check(condition()) { "timed out waiting for the duplicate to land" }
    }

    // ---------------------------------------------------------------- the feature

    /**
     * The regression, told end to end: a running userspace's tab duplicated into a second tab whose
     * host id is the local one and whose key is its own — the same two-logins shape the SSH suite
     * asserts, but here the second "login" is a second pty fork in this process.
     */
    @Test
    fun duplicatingALocalLinuxTabOpensASecondShell() {
        val controller = controllerWithRunningUserspace()

        compose.runOnUiThread {
            // The first local tab, exactly as the card's tap creates it: the synthesized profile,
            // routed through connect() to connectLocal().
            viewModel().connect(LocalLinuxHost.hostProfile(controller.graph!!.distro))
            // connectLocal creates the tab synchronously - the duplicate this suite exists for can
            // be asked for in the same UI turn, before any coroutine has run.
            viewModel().duplicateSession(checkNotNull(tabFor(LocalLinuxHost.HOST_ID)))
        }
        // connectLocal creates its tab synchronously; the duplicate's too. Both are in the list
        // before any coroutine runs.
        // The tab is created inside the connect coroutine, not synchronously in connect(): the
        // dial itself only resolves the key. Wait for both terminals to reach a settled state -
        // connected, or failed with a reason worth reading - before asserting anything.
        pumpUntil {
            liveTabs().count { it.hostId == LocalLinuxHost.HOST_ID } >= 2 &&
                liveTabs()
                    .filter { it.hostId == LocalLinuxHost.HOST_ID }
                    .all { it.state == dev.eclipse.ssh.data.model.SessionConnectionState.CONNECTED || it.lastError != null }
        }

        // The runtime forked one pty per terminal: the two *interactive* spawns. Probe and setup
        // commands ride as `bash -c <command>`, so the interactive ones are the spawns whose argv
        // carries no -c - counted from the argv the spawner was handed, not from the command log.
        val tabs = liveTabs().filter { it.hostId == LocalLinuxHost.HOST_ID }
        assertThat(tabs).hasSize(2)
        // Each terminal is a session of its own: the duplicate's key is a fresh UUID, not the
        // local host's own id — two shells, not two tabs on one pty.
        assertThat(tabs.map(SessionTab::id).toSet()).contains(LocalLinuxHost.HOST_ID)
        assertThat(tabs.map(SessionTab::id).toSet()).hasSize(2)
        assertThat(spawner.interactiveShellSpawns.get()).isEqualTo(2)
    }

    /**
     * A local tab with no graph behind it (fresh install, nothing running) still declines — the
     * fallback answers for a *userspace*, not for the constant. The decline stays silent rather
     * than raising a dialog for a state the card's own button already reflects.
     */
    @Test
    fun aLocalTabWithoutAUserspaceDeclinesTheDuplicate() {
        // No graph installed: the controller's provider starts empty in this fresh app.

        compose.runOnUiThread {
            // A tab pointing at the local host id without a userspace behind it is a state only
            // this test manufactures; duplicateSession must still answer "nothing to duplicate".
            viewModel().duplicateSession(SessionTab(id = LocalLinuxHost.HOST_ID, hostId = LocalLinuxHost.HOST_ID, title = "Local Ubuntu"))
        }

        assertThat(spawner.commands).isEmpty()
    }

    // ---------------------------------------------------------------- the harness

    /** The view model of the real activity, with its real Hilt singletons. */
    private fun viewModel(): MainViewModel = ViewModelProvider(compose.activity)[MainViewModel::class.java]

    /** Reads the view model's injected controller singleton by its field name. */
    private fun controller(): LinuxUserspaceController =
        MainViewModel::class.java
            .getDeclaredField("linuxUserspace")
            .apply { isAccessible = true }
            .get(viewModel()) as LinuxUserspaceController

    /**
     * The controller's own [dev.eclipse.ssh.di.LinuxUserspaceGraphProvider] — the Hilt singleton,
     * reached through the same field the controller reads `graph` from. Setting the graph on a
     * provider instance built here instead would change nothing the controller can see, which is
     * exactly the trap the first draft of this harness fell into.
     */
    private fun controllerProvider(): dev.eclipse.ssh.di.LinuxUserspaceGraphProvider =
        LinuxUserspaceController::class.java
            .getDeclaredField("graphProvider")
            .apply { isAccessible = true }
            .get(controller()) as dev.eclipse.ssh.di.LinuxUserspaceGraphProvider

    /**
     * A controller whose provider holds a graph built around the scripted pty spawner, in a state
     * the connect path accepts — the exact precondition of "new terminal for a running proot".
     *
     * The manager is *installed* rather than driven through a real install: its persisted state
     * file says `installed=true`, and the derived truth (rootfs tree, passwd entry, apt sources
     * with the manager's marker, workspace directory) is laid out on disk to match what that flag
     * claims. `connectLocal` gates on exactly these facts, and what this suite tests is the
     * duplicate route, not the install.
     */
    private fun controllerWithRunningUserspace(): LinuxUserspaceController {
        val controller = controller()
        val distro = TestTarballs.fixtureDistro("https://fixtures.invalid/rootfs.tar.gz", "00")
        val rootDir = Files.createTempDirectory("duplicate-local").toFile().apply { deleteOnExit() }
        val runtime =
            dev.eclipse.ssh.linux
                .ProotRuntime(rootDir, fakeNativeLibraryDir(), spawner)
        val diagnostics =
            dev.eclipse.ssh.linux
                .UserspaceDiagnostics()
        val installer =
            dev.eclipse.ssh.linux
                .RootfsInstaller(rootDir, distro, diagnostics = diagnostics)
        val distribution =
            dev.eclipse.ssh.linux.UbuntuDistributionManager(
                distro,
                runtime,
                appUid = 10150,
                appGid = 10150,
                diagnostics = diagnostics,
            )
        // The derived truth the manager re-derives its start state from: a rootfs with its bin
        // directory, the account's passwd line, the apt sources carrying the marker, and the
        // workspace the account's files live in.
        val rootfs = File(rootDir, "rootfs")
        // Every parent directory before its file: writeText creates no folders, and the derived
        // truth this fixture lays out spans four of them.
        File(rootfs, "bin").mkdirs()
        File(rootfs, "etc/apt").mkdirs()
        File(rootfs, "home/ubuntu/workspace").mkdirs()
        File(rootfs, "etc/passwd").writeText("root:x:0:0:root:/root:/bin/bash\nubuntu:x:10150:10150:Ubuntu:/home/ubuntu:/bin/bash\n")
        File(rootfs, "etc/apt/sources.list").writeText("# managed by Eclipse SSH\ndeb http://ports.ubuntu.com/ubuntu-ports jammy main\n")
        // The persisted half of the same truth: `installed=true`, for this distro. Written before
        // the manager is constructed, because the manager's start state is derived once, in its
        // constructor - a file written after that moment is read by no one.
        File(rootDir, "state.properties").writeText("installed=true\ndistroId=${distro.id}\ninstalledAtMs=0\n")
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
        controllerProvider().setGraphForTest(graph)
        return controller
    }

    /**
     * The view model's own tab list, straight off the [MutableStateFlow] the connect paths write.
     * Reading `uiState.value` here instead would read a state that never updates: it is a
     * `stateIn(WhileSubscribed)` and nothing in this suite subscribes to it, so it stays at its
     * initial empty [dev.eclipse.ssh.presentation.MainUiState] forever and the tab count reads 0
     * however many tabs exist.
     */
    @Suppress("UNCHECKED_CAST")
    private fun liveTabs(): List<SessionTab> =
        (
            MainViewModel::class.java
                .getDeclaredField("tabs")
                .apply { isAccessible = true }
                .get(viewModel()) as kotlinx.coroutines.flow.MutableStateFlow<List<SessionTab>>
        ).value

    /** The local host's first tab, if the connect created one. */
    private fun tabFor(hostId: String): SessionTab? = liveTabs().firstOrNull { it.hostId == hostId }

    /**
     * The scripted spawner the runtime forks through: a pty that answers the probe markers and then
     * ends its output, one per spawn. A local class rather than a reuse of the linux suite's
     * [ScriptedPtySpawner] because that one is `internal` to the linux package's own test tree and
     * this suite sits one package up.
     */
    private class LocalScriptedPtySpawner : PtySpawner {
        val commands = mutableListOf<String>()

        /** The spawns whose argv is an interactive shell (no `-c`): one per live terminal. */
        val interactiveShellSpawns =
            java.util.concurrent.atomic
                .AtomicInteger()

        override fun spawn(
            argv: List<String>,
            envp: List<String>,
            cwd: String,
            rows: Int,
            columns: Int,
        ): PtyProcess {
            val command = argv.lastOrNull() ?: ""
            commands += command
            // A scripted command rides as `bash -c <command>`: the argv that ends in the command
            // string itself, not in the shell's own login flags. Only a session without -c is a
            // live interactive shell - everything else is a probe or a setup command to answer.
            val scripted = argv.any { it == "-c" }
            val interactive = !scripted && argv.any { it == "bash" || it == "/bin/bash" }
            if (interactive) interactiveShellSpawns.incrementAndGet()
            return if (interactive) {
                LivePty()
            } else {
                AnsweringPty(answerFor(command))
            }
        }

        /** What a probe command prints: the markers the health probe reads, nothing else. */
        private fun answerFor(command: String): String =
            when {
                command == "whoami" -> "root\n"
                command.startsWith("echo ") -> command.removePrefix("echo ") + "\n"
                else -> ""
            }
    }

    /** A scripted probe run: its answer is served once, then the stream ends. */
    private class AnsweringPty(
        private val output: String,
    ) : PtyProcess {
        private val bytes = output.toByteArray(Charsets.UTF_8)
        private var served = false

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int =
            if (served) {
                -1
            } else {
                served = true
                val n = minOf(length, bytes.size)
                System.arraycopy(bytes, 0, buffer, offset, n)
                n
            }

        override fun write(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int = length

        override fun resize(
            rows: Int,
            columns: Int,
        ) {}

        override fun awaitExit(): Int = 0

        override fun close() {}
    }

    /**
     * An interactive shell's pty: it prints nothing and parks, unbounded, until close() wakes it -
     * a live terminal that has said nothing yet. Unbounded on purpose: a timeout here *is* the
     * end-of-stream signal the collector reads as the session ending, and every tab this test
     * opened would disconnect itself the moment the park expired. close() is the one thing that
     * may wake a blocked read, and it does.
     */
    private class LivePty : PtyProcess {
        private val wake = java.util.concurrent.CountDownLatch(1)

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            wake.await()
            return -1
        }

        override fun write(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int = length

        override fun resize(
            rows: Int,
            columns: Int,
        ) {}

        override fun awaitExit(): Int = 0

        override fun close() {
            wake.countDown()
        }
    }
}
