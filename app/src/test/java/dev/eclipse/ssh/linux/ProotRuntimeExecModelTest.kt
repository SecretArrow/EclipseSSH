package dev.eclipse.ssh.linux

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The exec model's one non-negotiable flag: every proot run carries `-0`, sessions included.
 *
 * This is the regression test for a device report that took a userspace that *installed* and made
 * it unusable the moment the user typed in it: `apt install zip` ended in `dpkg: error: requested
 * operation requires superuser privilege` and `su - root` in `su: System error`. Both are one
 * fact — the shell was not uid 0. dpkg refuses to unpack as anyone else, and proot's fake identity
 * is all-or-nothing per process tree, so a session without `-0` has no way to ascend: the fix is
 * the flag on the session's own argv, not a smarter command.
 *
 * No test caught it because nothing asserted the argv a session is spawned with. The setup
 * pipeline's commands had `-0` (and were asserted), the health probe went through the session argv
 * and asked `whoami` — but the answer it got, `ubuntu`, was the *expected* one at the time, since
 * the app's own Android uid is registered under that name. The suite agreed with the bug. So what
 * is pinned here is the flag itself, on the argv, read back from the spawn seam.
 *
 * The `whoami` half of the same claim lives in `LinuxUserspaceManagerTest` (the probe now expects
 * `root`, and a userspace that answers anything else is NeedsRepair) and in the E2E pipeline,
 * which runs the real thing on a real emulator.
 */
class ProotRuntimeExecModelTest {
    private val spawner = ScriptedPtySpawner()

    private fun root(): File = Files.createTempDirectory("proot-exec-model").toFile().apply { deleteOnExit() }

    private fun runtime(): ProotRuntime = ProotRuntime(root(), fakeNativeLibraryDir(), spawner)

    /**
     * A native library directory holding both components, with the exec bit stripped from [on].
     *
     * Built fresh here rather than by mutating [fakeNativeLibraryDir]: that fixture is one directory
     * per JVM, shared by every test that forks, so a mode change made for one test's subject would
     * be a mode change for every other test in the run. The files are the fixture's kind — real,
     * present, empty — because what is under test is the *exec* half of the check, and a directory
     * holding nothing would decide it on existence instead and prove the wrong branch.
     */
    private fun nativeLibraryDirWithoutExecBit(on: String): String {
        // Registered before the files it holds: the JVM deletes registered paths in reverse order,
        // so the directory is removed last, after it is empty.
        val dir = Files.createTempDirectory("native-no-exec-bit").toFile().apply { deleteOnExit() }
        for (name in listOf("libproot.so", "libproot-loader.so")) {
            val executable = name != on
            val verb = if (executable) "set" else "clear"
            val component = File(dir, name)
            component.writeText("")
            component.deleteOnExit()
            component.setExecutable(executable)
            // The mode is asserted rather than assumed: a filesystem that quietly ignored the bit
            // would otherwise leave every test below passing for the reason it was written to deny.
            check(component.canExecute() == executable) {
                "the test could not $verb the exec bit of ${component.path}"
            }
        }
        return dir.path
    }

    /**
     * An interactive session — the argv the terminal tab actually forks — is fake root.
     *
     * Asserted on the recorded spawn rather than on `sessionArgv()` alone, so the whole path is
     * covered: the builder, the storage gate in front of it, and the spawner's own arguments.
     */
    @Test
    fun `an interactive session is spawned with fake root`() {
        val runtime = runtime()

        runtime.spawnSession(rows = 24, columns = 80)

        val argv = spawner.spawns.single().argv
        assertThat(argv).contains("-0")
        // Order matters to proot: the flag belongs before the bindings, which belong before the
        // shell. A `-0` that drifted after `/bin/bash` would be passed to bash instead.
        assertThat(argv.indexOf("-0")).isLessThan(argv.indexOf("-b"))
        assertThat(argv)
            .containsExactly(
                "${fakeNativeLibraryDir()}/libproot.so",
                "--rootfs=${runtime.rootfsDir.absolutePath}",
                "-0",
                "-b",
                "/dev",
                "-b",
                "/proc",
                "-b",
                "/sys",
                "-w",
                "/home/ubuntu",
                "/bin/bash",
                "--login",
            ).inOrder()
    }

    /**
     * The F2FS workaround is off for every child: it fabricates ENOENT for names its readdir of
     * the parent has not caught up with, which is exactly what killed deep npm/dpkg unpacks with
     * "Cannot mkdir: No such file or directory" on parents that existed.
     */
    @Test
    fun `every child runs with the F2FS workaround disabled`() {
        val runtime = runtime()

        runtime.spawnSession(rows = 24, columns = 80)

        val envp = spawner.spawns.single().envp
        assertThat(envp).contains("PROOT_F2FS_WORKAROUND=0")
    }

    /**
     * A scripted command is fake root too, and rides as `bash --login -c`.
     *
     * One builder serves both paths, which is the point: the pipeline needed `-0` for dpkg's
     * ownership changes long before the session did, and the two disagreeing is what produced a
     * terminal that could not install anything.
     */
    @Test
    fun `a scripted command is spawned with fake root and runs through bash -c`() {
        val runtime = runtime()

        val argv = runtime.commandArgv("whoami")

        assertThat(argv).contains("-0")
        assertThat(argv.takeLast(2)).containsExactly("-c", "whoami").inOrder()
        assertThat(argv).containsExactlyElementsIn(runtime.sessionArgv("whoami")).inOrder()
    }

    /**
     * The session's home is `/home/ubuntu` even though its identity is root.
     *
     * The two are deliberately not the same account: the workspace, the editor and SFTP all live
     * under `/home/ubuntu`, so a shell that started in root's own home would be standing nowhere
     * near the user's files. Both halves are asserted — the `-w` proot starts the shell with, and
     * the `HOME` the environment carries — because a login shell reading `/etc/passwd` would
     * otherwise resolve it back to `/root`.
     */
    @Test
    fun `the session starts in the ubuntu home with HOME pinned to it`() {
        val runtime = runtime()

        runtime.spawnSession(rows = 24, columns = 80)

        val argv = spawner.spawns.single().argv
        assertThat(argv[argv.indexOf("-w") + 1]).isEqualTo("/home/ubuntu")
        assertThat(runtime.homePath).isEqualTo("/home/ubuntu")
        assertThat(runtime.workspacePath).isEqualTo("/home/ubuntu/workspace")
        assertThat(spawner.spawns.single().envp).contains("HOME=/home/ubuntu")
    }

    /**
     * An app whose own runtime is not installed properly refuses before it forks, and says which
     * file is missing.
     *
     * What this replaces: an exec of a file that is not there fails *inside* the child, so the pty
     * comes up, the shell reports 126/127, and every rung of the ladder reads a shell's exit code
     * instead of the fact that this installation is half missing — the whole userspace is then
     * rebuilt, three times, over an APK split for the wrong ABI. The check is here rather than in
     * each caller because a session, a setup step and a health probe all fork through this.
     */
    @Test
    fun `a session refuses to fork when the app's own runtime is not installed`() {
        val empty = Files.createTempDirectory("no-native-runtime").toFile().apply { deleteOnExit() }
        val runtime = ProotRuntime(root(), empty.path, spawner)

        // Both files, in the order they are exec'd — a wrong-ABI split extracts neither, and a
        // half-finished update can leave one without an exec bit, which is why executability is
        // asked of both rather than existence alone.
        assertThat(runtime.missingNativeComponents())
            .containsExactly("${empty.path}/libproot.so", "${empty.path}/libproot-loader.so")
            .inOrder()

        val failure = runCatching { runtime.spawnSession(rows = 24, columns = 80) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(UserspaceFailure.NativeRuntimeMissing::class.java)
        assertThat(failure!!.message).contains("libproot.so")
        // Nothing was forked: the failure is this app's installation, and it is caught before a
        // child exists to report it as anything else.
        assertThat(spawner.spawns).isEmpty()
    }

    /**
     * A proot binary that is there but not executable is refused exactly the same way.
     *
     * The missing case is the loud one — a wrong-ABI split extracts nothing — but the same unusable
     * userspace is what a half-finished update leaves: the file is present, the kernel answers
     * `EACCES` at `execve`, and the fork comes up as a pty whose shell reports 126/127 instead of an
     * app whose own runtime is broken. Only the binary is stripped here, which is what isolates the
     * exec branch: it is asked first (see [ProotRuntime.missingNativeComponents]), so with the
     * loader whole the `canExecute` half of the check is the one fact that can put it on the list.
     */
    @Test
    fun `a session refuses to fork when the app's own proot binary is not executable`() {
        val nativeLib = nativeLibraryDirWithoutExecBit(on = "libproot.so")
        val runtime = ProotRuntime(root(), nativeLib, spawner)

        // Present, and present as a file: existence is not what this refusal is about.
        assertThat(File(nativeLib, "libproot.so").isFile).isTrue()
        assertThat(runtime.missingNativeComponents()).containsExactly("$nativeLib/libproot.so")

        val failure = runCatching { runtime.spawnSession(rows = 24, columns = 80) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(UserspaceFailure.NativeRuntimeMissing::class.java)
        assertThat(failure!!.message).contains("libproot.so")
        // Same as the missing case: the child is never created, so nothing can report this as a
        // shell that failed to start.
        assertThat(spawner.spawns).isEmpty()
    }

    /**
     * The loader's exec bit is asked for too, not only the binary's.
     *
     * The two are exec'd as separate files — `PROOT_LOADER` is what the fork hands the kernel, and
     * proot reaches the rootfs only through it — so a check that stopped at the binary would send a
     * loader this installation cannot exec into a child that dies inside `execve` with EACCES. Here
     * the binary is whole and the loader is stripped, so the refusal has to walk past a healthy
     * first component to name the second — the branch the proot-binary case above cannot reach.
     */
    @Test
    fun `a session refuses to fork when the app's own loader is not executable`() {
        val nativeLib = nativeLibraryDirWithoutExecBit(on = "libproot-loader.so")
        val runtime = ProotRuntime(root(), nativeLib, spawner)

        assertThat(runtime.missingNativeComponents())
            .containsExactly("$nativeLib/libproot-loader.so")

        val failure = runCatching { runtime.spawnSession(rows = 24, columns = 80) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(UserspaceFailure.NativeRuntimeMissing::class.java)
        assertThat(failure!!.message).contains("libproot-loader.so")
        assertThat(spawner.spawns).isEmpty()
    }
}
