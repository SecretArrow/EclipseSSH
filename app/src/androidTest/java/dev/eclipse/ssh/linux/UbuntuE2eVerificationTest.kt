package dev.eclipse.ssh.linux

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.eclipse.ssh.di.LinuxUserspaceGraphProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The deep-verification half of the Ubuntu E2E pipeline (android-ubuntu-e2e.yml): the install
 * itself is driven through the real UI by the adb driver, and THEN this test opens the very graph
 * the app uses — no Hilt wiring, no mocks, the same [LinuxUserspaceGraphProvider] the controller
 * reads — and proves the installed Ubuntu actually works by executing commands in it.
 *
 * Every command here runs through [ProotRuntime.runCommand] with the real session argv — the
 * exact code path the terminal UI's sessions take — so a passing test means the environment a
 * user gets is genuinely usable: shell, account, DNS, the package database, HTTP. This is the
 * difference the pipeline exists to enforce: "the UI said Installation completed" is not
 * evidence, a shell that answered is.
 *
 * ## Why an instrumentation arg gates every test
 *
 * The androidTest APK also carries the ordinary release suite, which runs on every PR and every
 * release validation. This test requires a userspace installed by the E2E driver first (its
 * phase A); in any other context it would fail on a fresh device for no defect at all. So the
 * runner skips it unless `-e ubuntuE2e true` is passed — a skipped test in the normal suite, a
 * full participant in the E2E pipeline only.
 *
 * ## Phases
 *
 * `-e e2ePhase write` (default): the deep verification plus writing the persistence markers.
 * `-e e2ePhase read`: run AFTER `am force-stop` + relaunch — reads the markers back, proving
 * the rootfs and workspace survived the app process dying, which is the persistence acceptance
 * criterion (a reboot of the *device* is the same on-disk fact and needs no separate test).
 *
 * `-e e2eAccounts name:password:elevation,…`: the guest accounts the driver drove the install
 * dialog's form with. When the argument is present, the write phase also proves the install's
 * account output — the registry file, the three `/etc` lines, the `$6$` hashes, the homes, the
 * elevation group's members — and the read phase proves the same files survived the restart.
 * The checks live in the existing phase's tests rather than in tests of their own: this class
 * is excluded from the ordinary suite by the arg gate above, and its method count is a figure
 * the documentation owns, so an assertion that rides an existing test moves no figure.
 */
@RunWith(AndroidJUnit4::class)
class UbuntuE2eVerificationTest {
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val graphOrNull by lazy {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        LinuxUserspaceGraphProvider(context).graph
    }

    /**
     * A null graph means no ABI this device reports maps to an Ubuntu rootfs - a pipeline
     * misconfiguration, not a device defect.
     *
     * The message names the device's own ABIs rather than presuming the emulator's. It used to
     * assert the E2E emulator "must run an x86_64 APK", which was true of the only leg that
     * existed and would have been actively misleading on the arm64 leg the same catalog serves:
     * what is wrong is the pairing of APK and device, and only the device can say which ABIs it
     * offered. `versionsFor` is handed the whole list, so the whole list is what belongs here.
     */
    private val graph get() =
        checkNotNull(graphOrNull) {
            val deviceAbis = Build.SUPPORTED_ABIS.joinToString(", ")
            "GRAPH stage: no userspace graph for this device - it reports the ABIs [$deviceAbis] and " +
                "LinuxDistroCatalog maps none of them to a rootfs. The pipeline must install an APK " +
                "whose ABI the catalog carries (the per-ABI split for this device), not a build that " +
                "resolved to some other ABI"
        }

    @Before
    fun onlyInsideTheE2ePipeline() {
        assumeTrue("true" == arguments.getString("ubuntuE2e"))
    }

    private fun assumeWritePhase() {
        assumeTrue("read" != arguments.getString("e2ePhase"))
    }

    private fun assumeReadPhase() {
        assumeTrue("read" == arguments.getString("e2ePhase"))
    }

    /**
     * One guest account the driver asked the install dialog to create, as the
     * `-e e2eAccounts` argument carries it: `username:password:elevation`
     * records, comma-separated. The driver drives the dialog's account form
     * with these, so the accounts asserted here are the ones a user's taps
     * would have created — the same expectation on both sides of the wire.
     */
    private data class E2eGuestAccount(
        val username: String,
        val password: String,
        val sudo: Boolean,
    )

    /** The accounts the driver passed, or empty when the run asked for none. */
    private val e2eAccounts: List<E2eGuestAccount> by lazy {
        arguments
            .getString("e2eAccounts")
            .orEmpty()
            .split(",")
            .filter { it.isNotBlank() }
            .map { record ->
                val fields = record.split(":")
                check(fields.size == 3) {
                    "ACCOUNTS stage: the e2eAccounts record '$record' is not username:password:elevation"
                }
                E2eGuestAccount(fields[0], fields[1], fields[2] == "sudo")
            }
    }

    /**
     * The accounts the install was asked for, as facts on disk: the registry
     * file holds each one, and the rootfs carries its `/etc/passwd`, `/etc/group`
     * and `/etc/shadow` lines and its home. Read straight from the files — this
     * runs in the app's own process, which is the only one that can see them:
     * the driver has no root on the emulator, and the rootfs lives under the
     * app's `filesDir`. The sudo guest's membership is checked against the
     * family's elevation group (`sudo` on the apt family this pipeline installs),
     * because that line is what the guest's tools read.
     */
    private fun assertGuestAccountsProjected() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val registry = File(context.filesDir, "linux/accounts.properties")
        check(registry.isFile) {
            "ACCOUNTS stage: the registry file ${registry.path} does not exist - the accounts the " +
                "install was asked for were never registered"
        }
        val registryLines = registry.readLines()
        val rootfs = graph.runtime.rootfsDir
        val passwd = File(rootfs, "etc/passwd").readLines()
        val shadow = File(rootfs, "etc/shadow").readLines()
        val group = File(rootfs, "etc/group").readLines()
        for (account in e2eAccounts) {
            val name = account.username
            check(registryLines.any { it.startsWith("account.$name.uid=") }) {
                "ACCOUNTS stage: the registry holds no uid for '$name'"
            }
            check(passwd.any { it.startsWith("$name:") }) {
                "ACCOUNTS stage: /etc/passwd has no line for '$name'"
            }
            // checkNotNull rather than check(x != null): it returns the line, so the
            // reads below need no smart cast, and it is the spelling this file's
            // session() helper already uses for "the answer must be there".
            val shadowLine =
                checkNotNull(shadow.firstOrNull { it.startsWith("$name:") }) {
                    "ACCOUNTS stage: /etc/shadow has no line for '$name' - the password was never " +
                        "hashed into it"
                }
            // The hash field is the second one, and the shape is the whole point: a
            // hash pam_unix cannot verify fails silently the first time the guest
            // checks one, so the shape is asserted here rather than left to a
            // login nobody can automate (see suReachesTheTargetAccount).
            val hash = shadowLine.split(":").getOrNull(1).orEmpty()
            check(hash.startsWith("\$6\$")) {
                "ACCOUNTS stage: '$name's shadow hash is not SHA-512 crypt (\$6\$): ${hash.take(40)}"
            }
            check(group.any { it.startsWith("$name:") }) {
                "ACCOUNTS stage: /etc/group has no private group line for '$name'"
            }
            check(File(rootfs, "home/$name").isDirectory) {
                "ACCOUNTS stage: the rootfs has no home for '$name'"
            }
            if (account.sudo) {
                val sudoLine =
                    checkNotNull(group.firstOrNull { it.startsWith("sudo:") }) {
                        "ACCOUNTS stage: /etc/group has no sudo line for the elevated guest '$name'"
                    }
                val members =
                    sudoLine
                        .split(":")
                        .getOrNull(3)
                        .orEmpty()
                        .split(",")
                check(members.contains(name)) {
                    "ACCOUNTS stage: '$name' is not in the sudo group's members: ${sudoLine.take(120)}"
                }
            }
        }
    }

    /**
     * One real session command, run to completion with a per-command timeout. The message names
     * the stage so the pipeline's failure report can attribute the break to a phase, not just a
     * stack trace — and carries whatever the command printed before going silent, because "no
     * output" and "started printing then died" are different diagnoses (proot errors, shell
     * errors and DNS messages all live in that partial output).
     */
    private fun session(
        command: String,
        timeoutMs: Long = COMMAND_TIMEOUT_MS,
    ): ProotCommandResult {
        val runtime = graph.runtime
        val partial = StringBuilder()
        val result =
            runBlocking {
                runtime.runCommand(
                    runtime.sessionArgv(command),
                    env = runtime.baseEnv(),
                    timeoutMs = timeoutMs,
                ) { chunk ->
                    synchronized(partial) { partial.append(chunk.toString(Charsets.UTF_8)) }
                }
            }
        checkNotNull(result) {
            val printed = synchronized(partial) { partial.toString() }
            "UBUNTU SHELL stage: '$command' did not answer within ${timeoutMs / 1000}s" +
                (
                    if (printed.isBlank()) {
                        " and printed nothing at all"
                    } else {
                        " but printed this before going silent: ${printed.take(2000)}"
                    }
                )
        }
        return result
    }

    private fun sessionSucceeds(
        command: String,
        timeoutMs: Long = COMMAND_TIMEOUT_MS,
    ): String {
        val result = session(command, timeoutMs)
        check(result.exitCode == 0) {
            "UBUNTU SHELL stage: '$command' exited ${result.exitCode}: ${result.outputText().take(2000)}"
        }
        return result.outputText()
    }

    @Test
    fun installedStateIsVerifiedStopped() {
        assumeWritePhase()
        val manager = graph.manager
        val state = manager.state.value
        check(state is LinuxUserspaceState.Stopped) {
            "STATE stage: expected Stopped (installed and health-probed), was $state"
        }
        // The install's other output, when the driver asked for accounts: the
        // registry holds them and the rootfs carries their lines and homes.
        // Gated on the argument's presence, so an install asked for no accounts
        // runs exactly the state check it always did.
        if (e2eAccounts.isNotEmpty()) {
            assertGuestAccountsProjected()
        }
    }

    /**
     * The A/B for a wedged pty path: the very same libproot.so, rootfs and environment the
     * sessions use, but exec'd straight through [ProcessBuilder] — no pty pair, no fork of our
     * own, nothing of [LinuxPty] in the process. When pty-backed commands hang but this passes,
     * the break is in the pty bridge's child (the fork-side code path); when this hangs too,
     * proot itself does not run on this ABI/emulator combination. Either verdict names the next
     * fix precisely, which is why it lives here rather than in a one-off manual probe.
     */
    @Test
    fun prootExecsOutsideThePtyBridge() {
        assumeWritePhase()
        val runtime = graph.runtime
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir)
        val argv =
            listOf(
                File(nativeLibraryDir, "libproot.so").absolutePath,
                "--rootfs=${runtime.rootfsDir.absolutePath}",
                "-b",
                "/dev",
                "-b",
                "/proc",
                "-b",
                "/sys",
                "-w",
                runtime.homePath,
                "/bin/bash",
                "--login",
                "-c",
                "echo DIRECT_EXEC_OK",
            )
        val process =
            ProcessBuilder(argv)
                .apply {
                    environment().clear()
                    environment()["PROOT_LOADER"] = File(nativeLibraryDir, "libproot-loader.so").absolutePath
                    environment()["PROOT_TMP_DIR"] = runtime.tmpDir.absolutePath
                    environment()["HOME"] = runtime.homePath
                    environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                    environment()["TERM"] = "xterm-256color"
                    environment()["LANG"] = "C.UTF-8"
                    // directory() returns ProcessBuilder (builder pattern), so Kotlin exposes no
                    // `directory` property - assignment does not compile, the call does.
                    directory(runtime.spawnCwd)
                    redirectErrorStream(true)
                }.start()
        val finished = process.waitFor(DIRECT_EXEC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            // Kill first: reading the output stream of a live process blocks until it exits,
            // and a wedged proot would turn the diagnostic itself into the hang it diagnoses.
            process.destroy()
            process.waitFor(5, TimeUnit.SECONDS)
            check(false) {
                "DIRECT-EXEC A/B stage: proot exec'd without the pty bridge also failed to answer " +
                    "within ${DIRECT_EXEC_TIMEOUT_SECONDS}s - the defect is in proot on this " +
                    "ABI/emulator, not in the pty bridge"
            }
        }
        // Plain java.io reads, not readBytes(): the minified app APK carries only the
        // kotlin.io symbols the app itself uses, and the instrumentation APK resolves
        // against it at runtime - readBytes() was stripped once already (NoClassDefFoundError:
        // kotlin/io/ByteStreamsKt) and took the A/B verdict down with it.
        val collected = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val n = process.inputStream.read(chunk)
            if (n < 0) break
            collected.write(chunk, 0, n)
        }
        val output = String(collected.toByteArray(), Charsets.UTF_8)
        check(process.exitValue() == 0 && "DIRECT_EXEC_OK" in output) {
            "DIRECT-EXEC A/B stage: proot exec'd without the pty bridge exited " +
                "${process.exitValue()} without the marker (output: ${output.take(2000)})"
        }
    }

    @Test
    fun healthProbePasses() {
        assumeWritePhase()
        val health = runBlocking { graph.manager.refreshHealth() }
        check(health.healthy) {
            "HEALTH stage: ${health.describe()}"
        }
    }

    @Test
    fun shellExecutesAMarkerCommand() {
        assumeWritePhase()
        val output = sessionSucceeds("echo TEST_OK")
        check("TEST_OK" in output) { "SHELL stage: echo did not print TEST_OK, got: ${output.take(500)}" }
    }

    @Test
    fun osReleaseIsUbuntu() {
        assumeWritePhase()
        val output = sessionSucceeds("cat /etc/os-release")
        // Not pinned to a codename: the version chooser offers every LTS, so the contract is
        // "an Ubuntu", whichever series the driver let the UI pick.
        check("ID=ubuntu" in output && "Ubuntu" in output) {
            "OS-RELEASE stage: /etc/os-release is not Ubuntu: ${output.take(500)}"
        }
    }

    /**
     * A session is proot's fake root, and it says so.
     *
     * This is the identity `dpkg` demands before it will unpack anything, and the only one from
     * which `su`/`sudo` have anywhere to go — proot's fake ids are all-or-nothing per process
     * tree. It used to be the opposite: sessions ran as the app's own uid (registered as `ubuntu`)
     * on the theory that a terminal account should never be root, and the result on a device was
     * `apt install` refusing with "requested operation requires superuser privilege" and `su`
     * dying with "System error". Both are one fact, and this asserts the fact.
     *
     * `id -u` is asked as well as `whoami`: the name comes from `/etc/passwd`, the number from the
     * fake identity itself, and a rootfs whose passwd was edited by hand could disagree.
     */
    @Test
    fun sessionRunsAsRoot() {
        assumeWritePhase()
        // The answer line, not the whole capture — the same reading the app's health probe makes,
        // asserted here so the two cannot drift apart. proot writes its teardown notes to this same
        // pty *after* the command has answered, and a captured transcript read whole is why a
        // correctly-root session was once reported as "not root".
        val whoami = sessionSucceeds("whoami")
        val account = whoami.answerLine()
        check(account == "root") {
            "ACCOUNT stage: whoami is '$account', expected 'root' - without uid 0 the shell cannot " +
                "install packages or su to anything. Capture was: ${whoami.take(500)}"
        }
        val uid = sessionSucceeds("id -u").answerLine()
        check(uid == "0") { "ACCOUNT stage: id -u is '$uid', expected 0" }
    }

    /**
     * The user's own report, run end to end: install a package the userspace does not ship.
     *
     * Anything the base install already put on disk would prove nothing — the setup pipeline's
     * `apt-get install` has always worked, because it was the only thing carrying `-0`. `zip` is
     * deliberately a package the minimal base does not include, so this exercises the whole path a
     * user's `apt install zip` takes: the lists, the dependency resolver, and dpkg unpacking as
     * uid 0 and being told its `chown`s succeeded.
     */
    @Test
    fun aNewPackageInstallsThroughApt() {
        assumeWritePhase()
        sessionSucceeds("apt-get install -y zip", APT_TIMEOUT_MS)
        // Ran, not merely registered: dpkg only unpacks what its database records, and the
        // binary is what the user asked for in the first place.
        val version = sessionSucceeds("zip -v", APT_TIMEOUT_MS)
        check("Zip" in version && "Info-ZIP" in version) {
            "APT INSTALL stage: zip installed but does not run: ${version.take(500)}"
        }
    }

    /**
     * `su` changes identity instead of failing with a system error.
     *
     * The password prompt the user met is gone for a reason worth stating: `su`'s PAM stack lets a
     * caller whose effective uid is already 0 through without one (`pam_rootok`), and proot
     * answers `getuid`/`geteuid` from the fake identity, so no password is ever asked for or
     * needed. What is asserted is the other side of the same syscall path — that `su`'s
     * `setgid`/`setuid`/`setgroups` calls (trapped by the zygote's seccomp filter and answered by
     * the fork's SIGSYS handler) leave the child believing it is root.
     */
    @Test
    fun suReachesTheTargetAccount() {
        assumeWritePhase()
        val asRoot = sessionSucceeds("su root -c 'id -u'").answerLine()
        check(asRoot == "0") { "SU stage: 'su root -c id -u' answered '$asRoot', expected 0" }
        // And the way back down to the account that owns every file: the app's own uid,
        // registered as `ubuntu`. The guest accounts the driver asked the install for are
        // checked further down - proot identities, not kernel ones.
        val asUbuntu = sessionSucceeds("su ubuntu -c 'whoami'").answerLine()
        check(asUbuntu == "ubuntu") {
            "SU stage: 'su ubuntu -c whoami' answered '$asUbuntu', expected 'ubuntu'"
        }
        // The guest accounts the driver asked the install for are reachable the
        // same way — and the exec path is the one that proves the accounts are
        // real inside the guest, not just on paper: `id` reads them out of
        // /etc/passwd, `getent` reads the elevation group out of /etc/group, and
        // `su` reaches each one. No password is asked for any of them, because
        // the session is fake root and the su PAM stack lets an effective uid of
        // 0 through (pam_rootok) — the same reason the two checks above need
        // none. A password-prompting su is deliberately NOT automated here: the
        // prompt is the fragile part, and the fact worth proving is that the
        // account is reachable at all.
        if (e2eAccounts.isNotEmpty()) {
            for (account in e2eAccounts) {
                val name = account.username
                val id = sessionSucceeds("id $name")
                check(name in id) {
                    "ACCOUNTS stage: 'id $name' does not report the account: ${id.take(300)}"
                }
                val asGuest = sessionSucceeds("su $name -c 'whoami'").answerLine()
                check(asGuest == name) {
                    "SU stage: 'su $name -c whoami' answered '$asGuest', expected '$name'"
                }
            }
            val elevated = e2eAccounts.filter { it.sudo }
            if (elevated.isNotEmpty()) {
                val sudoGroup = sessionSucceeds("getent group sudo")
                for (account in elevated) {
                    check(account.username in sudoGroup) {
                        "ACCOUNTS stage: 'getent group sudo' does not list the elevated guest " +
                            "'${account.username}': ${sudoGroup.take(300)}"
                    }
                }
            }
        }
    }

    @Test
    fun workingDirectoryIsTheUbuntuHome() {
        assumeWritePhase()
        val pwd = sessionSucceeds("pwd").answerLine()
        check(pwd == "/home/ubuntu") { "WORKDIR stage: pwd is '$pwd', expected /home/ubuntu" }
    }

    @Test
    fun kernelReportsLinuxOnTheDeviceArchitecture() {
        assumeWritePhase()
        val output = sessionSucceeds("uname -a")
        check("Linux" in output) { "KERNEL stage: uname did not report Linux: ${output.take(500)}" }
    }

    @Test
    fun dnsResolvesFromInsideTheRootfs() {
        assumeWritePhase()
        sessionSucceeds("getent hosts ubuntu.com", DNS_TIMEOUT_MS)
    }

    @Test
    fun packageManagerDatabaseIsConsistent() {
        assumeWritePhase()
        sessionSucceeds("apt-get check", APT_TIMEOUT_MS)
    }

    @Test
    fun httpReachesTheInternet() {
        // curl is a base package the setup pipeline installs, so this also proves the base-package
        // install really happened rather than the setup merely claiming it did.
        assumeWritePhase()
        sessionSucceeds("curl -I https://example.com", HTTP_TIMEOUT_MS)
    }

    @Test
    fun hardLinksShareOneInode() {
        assumeWritePhase()
        // Patch 0004's contract, probed the way shadow(1) probes it: hard-link two names together
        // and ask each how many links it has. Android's app seccomp filter refuses link(2), so the
        // fork emulates it by copying the bytes — two inodes of one link each — and every tool that
        // takes a lock with a hard link (adduser, groupadd, passwd: they link <db> to <db>.lock and
        // verify by counting links) reads that copy as a lock already held. Two names, one inode,
        // two links is what a real link looks like, and it is what let openssh-client's postinst
        // lock /etc/group at all.
        //
        // ONE session, not four. The patch's record of the pair lives in the proot process that made
        // the link, so a stat(2) served by the *next* proot invocation finds an empty table and
        // answers with the kernel's copy — one link each. Splitting these commands into separate
        // sessions is how this test first failed (run 35100526297: "test a -ef b exited 1"), and the
        // failure was the test's, not the patch's: shadow takes its lock and verifies it inside one
        // process, which is the case the patch is built for and the only one it claims.
        //
        // `test -ef` and `stat -c '%h %i'` are deliberately both asked: -ef goes through the shell's
        // own stat (glibc's newfstatat) and coreutils' stat goes through statx, so the two syscall
        // paths the patch corrects are both exercised.
        val probe =
            sessionSucceeds(
                "rm -rf /tmp/link-probe && mkdir -p /tmp/link-probe && printf x > /tmp/link-probe/a && " +
                    "ln /tmp/link-probe/a /tmp/link-probe/b && " +
                    // Not chained with &&: a 'no' answer must still reach the stat below, so the failure
                    // message can carry what the filesystem actually said instead of an empty output.
                    "{ test /tmp/link-probe/a -ef /tmp/link-probe/b && echo same-file=yes || echo same-file=no; } && " +
                    "stat -c 'links=%h inode=%i' /tmp/link-probe/a /tmp/link-probe/b",
            )
        check(probe.contains("same-file=yes")) {
            "LINK stage: the shell does not see the two names as one file, so shadow(1) would read " +
                "its own lock as held: ${probe.take(500)}"
        }
        // Printed as well as asserted: the assertion is the verdict, but the device's own numbers
        // belong in the artifact, where a reader can check them without trusting this test. The
        // instrumentation transcript (instrument-write.txt) is the only surviving output of a run.
        println("LINK PROBE: ${probe.trim()}")

        // Plain String operations, not Regex(...).find(...) + MatchResult.groupValues: the test APK
        // resolves its Kotlin stdlib against the MINIFIED app APK, which carries only the members
        // the app itself reaches (proguard-instrumentation.pro lists exactly which), and
        // MatchResult.getGroupValues was not among them - every app call site had been devirtualized,
        // so R8 removed it from the interface. The call threw NoSuchMethodError on run 35106576845,
        // at the line below, AFTER the probe above had already succeeded; the same class of strip
        // the readBytes() note further up this file records.
        val rows =
            probe
                .lines()
                .map { it.trim() }
                .filter { it.startsWith("links=") }
        check(rows.size == 2) {
            "LINK stage: expected 'stat' to report two 'links=<n> inode=<n>' rows, got: ${probe.take(500)}"
        }
        // The numbers stay strings - only equality is asserted (same inode, two links each), and an
        // inode is not obliged to fit in an Int on every filesystem. toLongOrNull is just the
        // shape check: a row that is not a number must fail here, not compare unequal later.
        val links = rows.map { it.removePrefix("links=").substringBefore(' ') }
        val inodes = rows.map { it.substringAfter("inode=") }
        check(links.all { it.toLongOrNull() != null } && inodes.all { it.toLongOrNull() != null }) {
            "LINK stage: 'stat' printed rows this probe cannot read: ${probe.take(500)}"
        }
        check(links[0] == "2" && links[1] == "2") {
            "LINK stage: the two names report ${links[0]} and ${links[1]} links, expected 2 each — " +
                "the link was emulated as a byte copy, so shadow(1) would read its own lock as held: ${probe.take(500)}"
        }
        check(inodes[0] == inodes[1]) {
            "LINK stage: the two names report inodes ${inodes[0]} and ${inodes[1]}, expected one inode: ${probe.take(500)}"
        }
    }

    @Test
    fun persistenceMarkersAreWritten() {
        assumeWritePhase()
        // Two markers on purpose: /tmp proves the rootfs tree itself persists across an app
        // restart, the workspace proves the directory the UI promises survives ("kept by Stop
        // and Restart") keeps its bytes too.
        sessionSucceeds("mkdir -p /tmp/e2e-test && echo persistent-test > /tmp/e2e-test/result.txt")
        sessionSucceeds("echo workspace-test > /home/ubuntu/workspace/e2e-marker.txt")
        check(sessionSucceeds("cat /tmp/e2e-test/result.txt").contains("persistent-test")) {
            "PERSISTENCE stage: the marker was not readable right after writing it"
        }
    }

    @Test
    fun persistenceMarkersSurviveAppRestart() {
        assumeReadPhase()
        val tmp = sessionSucceeds("cat /tmp/e2e-test/result.txt")
        check("persistent-test" in tmp) {
            "PERSISTENCE stage: /tmp/e2e-test/result.txt did not survive the app restart: ${tmp.take(500)}"
        }
        val workspace = sessionSucceeds("cat /home/ubuntu/workspace/e2e-marker.txt")
        check("workspace-test" in workspace) {
            "PERSISTENCE stage: the workspace marker did not survive the app restart: ${workspace.take(500)}"
        }
        // The accounts survive the same restart. The registry is worth naming
        // here specifically: it lives OUTSIDE the rootfs (filesDir/linux/,
        // beside state.properties), so the two markers above — one inside the
        // rootfs tree, one in the workspace — do not cover it. If the registry
        // or the projected files did not survive, the userspace would come back
        // without the logins the install created.
        if (e2eAccounts.isNotEmpty()) {
            assertGuestAccountsProjected()
        }
    }

    companion object {
        private val COMMAND_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(120)
        private val DNS_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(60)
        private val APT_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(180)
        private val HTTP_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(90)
        private const val DIRECT_EXEC_TIMEOUT_SECONDS = 30L
    }
}
