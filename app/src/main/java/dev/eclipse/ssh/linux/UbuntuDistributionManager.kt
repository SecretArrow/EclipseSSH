package dev.eclipse.ssh.linux

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Turns a freshly extracted Ubuntu Base rootfs into the distribution the feature promises: an
 * `ubuntu` account, a persisted workspace, working DNS, a package manager pointed at the archive
 * that actually serves this device's architecture, and the base packages — bash and its
 * completions, apt, git, curl, wget, sudo and an SSH client — installed through apt itself, not
 * simulated.
 *
 * Deliberately minimal, by decision: the userspace is a real Ubuntu with a working `apt`, and
 * everything past that base (Python, Node.js, an editor, a compiler) is the user's own
 * `apt-get install` inside the terminal. The base is what makes that possible; guessing at the
 * rest would put a curated toolchain and its third-party registries in the install path for
 * everybody, and a `deb.nodesource.com` outage would then decide whether "Ubuntu" installed.
 *
 * Nothing here talks to the network except through the rootfs's own tools (`apt-get`, `curl`),
 * run inside proot — with one deliberate exception: the [mirror list feed][fetchMirrorList],
 * which the app fetches itself because apt cannot run before its own sources are configured, and
 * because the feed only ever *reorders* candidates, never bypasses a pin.
 *
 * The account model: the app's Android uid is also registered as user `ubuntu` in `/etc/passwd`,
 * but every proot run — sessions included — carries `-0`, proot's fake root, so the shell the user
 * gets is `root` (see [ProotRuntime] for why that is the only thing that makes `apt install` and
 * `su` work at all). The `ubuntu` entry is kept because it names the uid that really owns
 * everything on disk, and because `su - ubuntu` is the way back to an unprivileged view.
 *
 * @param distro the pinned distribution being set up; its architecture selects the apt archive
 *   and its release names the apt suites
 * @param runtime the proot context this manager runs its commands through
 * @param appUid the app's Android uid, registered as the `ubuntu` account
 * @param appGid the app's Android gid for the account's primary group
 * @param dnsServers supplies the resolvers written into the rootfs's `/etc/resolv.conf`. A
 *   function, resolved when the file is written, because the graph is built once while the
 *   device's network keeps changing — a captured list would freeze the rootfs to whatever
 *   network it was built on, and Repair could then never fix a DNS breakage
 * @param mirrorListUrl the always-current mirror feed used when the primary archive fails;
 *   injectable so tests point it at something that refuses instantly — or a `file:` URL —
 *   instead of touching the network
 * @param networkOnline consulted before the network-heavy phases; returning false fails the
 *   step as a typed [UserspaceFailure.Offline] instead of letting every rung fail for a reason
 *   that is not any mirror's
 * @param aptUpdateAttemptTimeoutMs one rung's whole budget; injectable so a test can time a
 *   rung out without waiting ten real minutes
 */
open class UbuntuDistributionManager(
    /**
     * The pinned distribution being set up. Protected rather than private so a subclass
     * ([DebianDistributionManager]) can read [LinuxDistro.release] / [LinuxDistro.repoBaseUrl] /
     * [LinuxDistro.ubuntuArch] from its overrides of the open setup hooks; the parent treats it
     * as immutable, and a subclass must too.
     */
    protected val distro: LinuxDistro,
    private val runtime: ProotRuntime,
    private val appUid: Int,
    private val appGid: Int,
    /**
     * The app process's supplementary Android group IDs, as `/proc/self/status` reports them. A
     * lambda for the same reason [dnsServers] is one: the groups belong to the running process,
     * not to the graph, and a permission granted after the graph was built is one more of them.
     * Empty by default, which names nothing — see [nameSupplementaryGroups].
     */
    private val supplementaryGids: () -> IntArray = { IntArray(0) },
    private val dnsServers: () -> List<String> = { DEFAULT_DNS_SERVERS },
    private val mirrorListUrl: String = DEFAULT_MIRROR_LIST_URL,
    private val networkOnline: () -> Boolean = { true },
    private val aptUpdateAttemptTimeoutMs: Long = APT_UPDATE_ATTEMPT_TIMEOUT_MS,
    /**
     * The installer that owns the pinned tarball, read by [restoreMissingEssentials] when the guest
     * has lost a program `dpkg` cannot run without.
     *
     * The one place this class reaches past apt, and it has to: the failure it exists for is apt's
     * own foundation being gone (`'rm' not found in PATH`), which no package-manager command can
     * repair, because running one needs the missing program. Nullable, and null by default, so a
     * test that builds this class alone still constructs — the restore step then reports the
     * missing programs as a warning it cannot act on instead of doing nothing silently.
     */
    private val installer: RootfsInstaller? = null,
    /**
     * The ring every event of an install is filed into, and the one the "Install log" row reads.
     * A constructor parameter rather than a property this class makes for itself, because the
     * install is more than this class: [RootfsInstaller] downloads, verifies and extracts the rootfs
     * before any of the work below starts, and one log has to hold both halves. The DI graph passes
     * a single instance to both; the default is for the tests that build one of the two alone.
     */
    override val diagnostics: UserspaceDiagnostics = UserspaceDiagnostics(),
    /**
     * The guest account registry the install's [SetupStep.CREATE_ACCOUNTS] step registers into —
     * [RuntimeStorageManager.accountsFile], which the graph owns the path of and passes. Nullable
     * and null by default for the same reason [installer] is: a test that builds this class alone
     * still constructs. A request that arrives without one is a wiring mistake the step refuses by
     * name rather than a step that silently creates nothing — see [createGuestAccounts].
     */
    private val accountRegistry: AccountRegistry? = null,
) : DistributionManager {
    private val rootfs: File get() = runtime.rootfsDir

    /**
     * The family's elevation facts, for the account projection and for [LinuxUserspaceManager],
     * which re-projects the registry without knowing the family. `sudo` at gid 27 is what both
     * Ubuntu and Debian ship and what their sudoers' `%sudo` rule acts on; the guest shell is
     * `/bin/bash`, the shell the family's own account is registered with.
     */
    override val sudoGroup: String get() = "sudo"

    override val sudoGroupGid: Int get() = 27

    override val guestShell: String get() = "/bin/bash"

    /**
     * The apt archive base this manager writes into `sources.list` and tries first on the ladder.
     * Defaults to the Ubuntu archive ([primaryArchiveUrl]); the Debian family overrides it to return
     * [LinuxDistro.repoBaseUrl] so a distro that carries its own archive base (Debian's
     * `deb.debian.org`, Deepin's `packages.deepin.com`, Trisquel's `archive.trisquel.info`) uses it
     * instead. Ubuntu entries (repoBaseUrl null) keep the current `archive.ubuntu.com` /
     * `ports.ubuntu.com` behaviour byte-for-byte.
     */
    protected open fun archiveBaseUrl(distro: LinuxDistro): String = primaryArchiveUrl(distro)

    /**
     * The built-in last-resort mirrors the ladder joins once the primary and the live feed have both
     * failed. Defaults to Ubuntu's [builtinMirrorUrls]; the Debian family overrides it to an empty
     * list — Debian/Deepin/Trisquel publish no machine-readable mirror feed at `mirrors.ubuntu.com`
     * (see [skipMirrorFeed]) and their only honest fallback is the primary archive retried with IPv4
     * forced, not a list of Ubuntu-specific university mirrors that would 404 on a foreign archive.
     */
    protected open fun builtinMirrors(distro: LinuxDistro): List<String> = builtinMirrorUrls(distro)

    /**
     * Whether the ladder should fetch the official Ubuntu mirror feed. The feed lives at
     * `mirrors.ubuntu.com/mirrors.txt` and lists Ubuntu ports/archive mirrors only — it is
     * meaningless for a Debian-family distro whose archive is `deb.debian.org` or
     * `packages.deepin.com`. The Debian family overrides this to true, so [aptUpdate] skips the
     * fetch entirely and the ladder is just the primary archive as-is + the primary with IPv4 forced.
     */
    protected open val skipMirrorFeed: Boolean get() = false

    /**
     * The sources.list body for one archive base. Defaults to the Ubuntu shape
     * ([sourcesListContent]: release, -updates, -security, all from the same base, with the Ubuntu
     * component set); the Debian family overrides it because the security suite lives at a different
     * base for Debian/Trisquel, Deepin ships a single rolling suite, and the component sets differ.
     */
    protected open fun sourcesListFor(baseUri: String): String = sourcesListContent(distro, baseUri)

    /**
     * The mirror list fetched during this manager's lifetime, once [aptUpdate] has needed it.
     * Cached rather than re-fetched because Repair re-runs the same ladder over the same network.
     */
    private var fetchedMirrors: List<String>? = null

    /**
     * The resolvers [configureDns] actually wrote — what a DNS failure must name, and what the
     * taxonomy classifier receives. Kept even though the file could be read back, because the
     * written list is the filtered one and the file is the truth of the past.
     */
    private var writtenDnsServers: List<String> = emptyList()

    /**
     * How the mirror feed answered, once [aptUpdate] has needed it; null until then. Carried
     * separately from [fetchedMirrors] because "the feed was unreachable" and "the feed named no
     * usable mirror" are different facts, and the ladder's failure message must be able to say
     * which one it was.
     */
    private var mirrorFeedStatus: String? = null

    /**
     * The setup pipeline, in order. Each step either completes or throws — there is no partial
     * success, because the state machine only marks the userspace installed once everything below
     * (including [healthProbe]) has passed.
     *
     * The steps up to and including the base packages come from the pinned Ubuntu archive, reached
     * through [aptUpdate]'s ladder, and none of them is tolerable: [SetupReport] carries warnings
     * for the two softer things inside a step — a base package apt would only install on its own,
     * and sudo — but a step itself either completes or throws.
     *
     * [SetupStep.INSTALL_EXTRA_PACKAGES] is the exception, and it is the reason it is a step of its
     * own. It is the only part of the pipeline whose failure is *always* a warning: it reaches the
     * npm registry as well as the archive, it runs only because the user asked for it, and the
     * userspace underneath it is already complete when it starts. The decision it reverses — the
     * 2026-09-18 one that removed the NodeSource install and its two npm globals so that no step
     * could depend on a registry outside the archive — is reversed *for the user's own selection
     * only*: with nothing ticked, this step does not exist, and the property the removal bought
     * ("a deb.nodesource.com outage cannot decide whether Ubuntu installed") still holds for every
     * install that did not ask otherwise.
     *
     * @param onStep invoked as each step begins, for the install screen's progress display
     * @param onProgress invoked with the newest output line of the long-running commands, so a
     *   slow-but-alive apt is visibly alive instead of looking wedged behind a step label
     * @param extras the optional packages the user ticked on the install dialog. Empty — which is
     *   every call but the install's own, and the default — means the step does not run at all and
     *   the pipeline is exactly the pipeline it was before the checkboxes existed. A non-empty
     *   selection adds one step after the base packages, which may reach apt, npm's registry and a
     *   tool's own installer in turn, and a failure inside it is a warning: the base system installed,
     *   and the extras are on top of a userspace that is already whole.
     * @param accounts the guest accounts the user asked the install to create. Empty — which is
     *   every call but the install's own, and the default — means the accounts step does not run
     *   at all, and a failure inside it is *not* a warning: the accounts are what the user asked
     *   for by name, so a batch that cannot be created fails the install rather than reporting
     *   success without them. See [SetupStep.CREATE_ACCOUNTS].
     * @return the warnings collected along the way (empty on a fully clean install)
     */
    override suspend fun setup(
        onStep: suspend (SetupStep) -> Unit,
        onProgress: (String) -> Unit,
        extras: List<OptionalPackage>,
        accounts: List<LinuxAccountRequest>,
    ): SetupReport {
        val warnings = mutableListOf<String>()
        requireOnline("starting setup")
        // One run, one blocked-syscall log: the fork appends to it for as long as it runs, so
        // without this the evidence for a failure at minute twelve is buried under the traps of
        // every previous run this device has done.
        runtime.resetSigsysLog()
        onStep(SetupStep.REGISTER_USER)
        registerUbuntuUser()
        // Still inside the account step, because it is the same subject — the two files a login
        // shell reads its identity out of — and because a step of its own would move every
        // percentage on the install screen for a write that takes no measurable time. Soft, on
        // the reasoning [configureSudo] uses: the userspace is completely usable without these
        // names, its `groups` output just shows numbers instead, so a rootfs that cannot be
        // written here is a warning on the report rather than a failed install.
        runCatching { nameSupplementaryGroups() }.onFailure { failure ->
            warnings += "could not name the Android group IDs in /etc/group: " +
                (failure.message ?: failure.javaClass.simpleName)
        }
        onStep(SetupStep.PREPARE_WORKSPACE)
        prepareWorkspace()
        onStep(SetupStep.CONFIGURE_DNS)
        configureDns()
        // Still inside the DNS step's label: resolution is verified from inside proot before a
        // single package byte is fetched, so a dead resolver is named as DNS — not discovered by
        // exhausting the whole mirror ladder ten minutes later.
        verifyResolution()
        onStep(SetupStep.CONFIGURE_APT)
        configureAptSources()
        onStep(SetupStep.UPDATE_PACKAGES)
        // The first proot execution used to be the apt rung itself, which is how a broken runtime
        // read as "every mirror is down". The smoke command answers before any archive is asked
        // anything, and its verdict is a [UserspaceFailure.ProotLaunchFailed].
        verifyRuntime()
        // The dpkg repair prologue: an interrupted earlier install leaves dpkg half-configured,
        // and apt refuses to proceed until `dpkg --configure -a` has run — the one state Repair
        // is routed to, so Repair itself must be able to clear it (tolerated here: the ladder is
        // the real verdict, this pass only clears what it can).
        repairPackageState(warnings, onProgress)
        requireOnline("updating package lists")
        // The installer's disk gate ran before the download; since then the tarball and the
        // extracted rootfs have consumed what it budgeted, and the apt phase is the next big
        // write. Re-checking here turns "apt dies on ENOSPC twenty minutes in" into a named
        // refusal before a single package byte is fetched.
        requireAptDiskSpace()
        aptUpdate(onProgress)
        onStep(SetupStep.INSTALL_BASE_PACKAGES)
        installBasePackages(onProgress, warnings)
        configureSudo(warnings)
        // The one step that may not run, and for the reason the extras step below is given: an
        // empty selection emits no step at all, so a user who asked for no accounts watches the
        // same pipeline — and reads the same percentages — as before the accounts existed. Placed
        // after the sudo configuration because the elevation group is the question an account's
        // sudo flag is answered by, and it is settled by then; and before the PATH files because
        // an account's first login should already find the programs the guest's own tools need.
        // Unlike the extras step, a failure inside this one is not a warning: the accounts are
        // what the user asked for by name, and an install that reported success without them
        // would be the "it installed" / "it works" conflation this pipeline exists to refuse.
        if (accounts.isNotEmpty()) {
            onStep(SetupStep.CREATE_ACCOUNTS)
            createGuestAccounts(accounts)
        }
        // The other half of the same subject, and after it: sudo decides the PATH of the
        // commands it elevates, and the four files below decide it for every other way into the
        // guest. Both are soft for the same reason — a userspace with a short PATH is one where
        // `apt` and `dpkg` complain about the sbin directories, not one that failed to install.
        configureGuestPath(warnings)
        // The one step that may not run: an empty selection emits no step at all, so a user who
        // ticked nothing watches the same pipeline — and reads the same percentages — as before
        // the checkboxes existed. Placed after the PATH files rather than before them because a
        // package that ships a program into /usr/games or /sbin is exactly what those files exist
        // for, and a user who ticks "Python 3" should find `python` on their PATH in the very
        // first terminal the install opens.
        if (OptionalPackages.resolve(extras).isNotEmpty()) {
            onStep(SetupStep.INSTALL_EXTRA_PACKAGES)
            installExtraPackages(extras, onProgress, warnings)
        }
        // After the extras, not before them: an npm global or vendor installer writes new
        // `#!/usr/bin/env node` shims into /usr/bin, and those are exactly the entries the
        // shebang repair exists to wrap. Running it once here means the first terminal the
        // install opens can call everything the install just put there by name.
        repairShebangShims(warnings)
        onStep(SetupStep.VERIFY)
        return SetupReport(warnings.toList())
    }

    /**
     * [installApps] for an Ubuntu rootfs: the extras half of [setup], plus the two passes that
     * make the result callable. Nothing that touches identity or sources runs — an installed
     * userspace has its account, its apt lists and its mirrors, and re-running those against a
     * live rootfs is how a Repair dialog gets manufactured.
     *
     * The order is [setup]'s own: extras first (apt, then Node-dependent globals, then vendor
     * installers), the shebang repair after them (it exists to wrap what the extras just wrote),
     * and the PATH/linker pass last of all. `eclipse-fix-shebangs` re-runs inside this too, so
     * anything a *previous* terminal session left unwrapped gets the same one-pass treatment.
     */
    override suspend fun installApps(
        onStep: suspend (SetupStep) -> Unit,
        onProgress: (String) -> Unit,
        extras: List<OptionalPackage>,
    ): SetupReport {
        val warnings = mutableListOf<String>()
        if (extras.isEmpty()) {
            // A refusal, not a silent success: an empty list is the caller's bug (a dialog
            // confirmed with nothing ticked), and a no-op report would read as "installed".
            throw IllegalArgumentException("no apps selected")
        }
        runtime.resetSigsysLog()
        requireOnline("installing apps")
        // The dpkg prologue [setup] runs before any package work: an interrupted install left
        // half-configured is exactly as fatal to `apt-get install` here as it was there.
        repairPackageState(warnings, onProgress)
        onStep(SetupStep.INSTALL_EXTRA_PACKAGES)
        installExtraPackages(extras, onProgress, warnings)
        // After the extras, for the same reason setup runs it there: what the extras just wrote
        // into /usr/bin and the home bin directories is what this pass wraps.
        repairShebangShims(warnings)
        configureGuestPath(warnings)
        return SetupReport(warnings.toList())
    }

    /**
     * Whether setup has run to completion: the account exists, the workspace is in place and the
     * apt sources carry our marker. Cheap and file-based — [healthProbe] is the expensive truth.
     *
     * Never throws: it is called from the state machine's *constructor* to reconstruct state after
     * a crash, where a missing rootfs (the very thing it is checking for) must read as "not
     * configured", not as an exception nobody can catch there.
     */
    override fun isConfigured(): Boolean {
        val passwd = File(rootfs, "etc/passwd")
        val sources = File(rootfs, "etc/apt/sources.list")
        if (!passwd.isFile || !sources.isFile) return false
        return passwd.readLines().any { it.startsWith(PASSWD_PREFIX) } &&
            File(rootfs, WORKSPACE_DIR).isDirectory &&
            sources.readText().contains(APT_MARKER)
    }

    /**
     * The post-install and on-demand health check: can the user-facing session path (the very argv
     * a terminal tab gets) actually run commands, is the session root — the one identity under
     * which `dpkg` will unpack and `su`/`sudo` can act — is DNS up, is the package database
     * consistent. The host-list card is shown only while this passes.
     *
     * Two of [HealthReport]'s fields are not answers from a shell at all: the guest's temporary
     * directories and the package locks are asked of the [installer], on the host, because both are
     * states in which the guest's own tooling reports something else entirely (see the fields' own
     * docs). A probe built without an installer — a test that constructs this class alone — reports
     * both as healthy, which is what "not examined" has to mean for a report whose other fields are
     * all measured.
     *
     * @param probeNetwork when false the name-resolution command is not run at all, and
     *   [HealthReport.networkUp] reads as passing by the same convention the installer's absence
     *   above uses. The ladder asks for this: it can be running because the network is down, and a
     *   repair that reached for the network before it had looked at the rootfs is the mistake this
     *   whole layer is arranged to avoid.
     */
    override suspend fun healthProbe(probeNetwork: Boolean): HealthReport {
        val shell = runSessionCommand("echo $PROBE_MARKER", PROBE_TIMEOUT_MS)
        val whoami = runSessionCommand("whoami", PROBE_TIMEOUT_MS)
        val network =
            if (probeNetwork) {
                runSessionCommand("getent hosts $networkHost", NETWORK_TIMEOUT_MS)
            } else {
                null
            }
        val apt = runSessionCommand("apt-get check", APT_TIMEOUT_MS)
        // One more command, and the one that answers the failure this probe could not name before:
        // `whoami` proves the session is fake root, but says nothing about the PATH the login shell
        // built or whether dpkg's own programs are still on it. Both are read here rather than
        // inferred, because "'rm' not found in PATH" has two causes — a short PATH and an absent
        // file — and the repair for each is different.
        val login = runSessionCommand(LOGIN_PROBE_COMMAND, PROBE_TIMEOUT_MS)
        // The two faults no command from inside the guest would ever report as themselves, asked on
        // the host instead: the installer owns both proofs (a probe file for writability, an open for
        // the lock path) and neither question needs a proot child to answer. They are here because
        // they are the two states that silently disable package management while every other field
        // of this report passes — and because the ladder's local rung repairs exactly them, which is
        // what makes a failed probe here mean something the user can act on.
        val unusableTemp = installer?.unusableGuestTemp().orEmpty()
        val unusableLocks = installer?.unusablePackageLocks().orEmpty()
        val loginLines =
            login
                ?.outputText()
                ?.lines()
                ?.map { stripEscapes(it).trim() }
                .orEmpty()
        // The answer line, not the capture. proot writes its own teardown notes to this command's
        // own pty, after `whoami` has already answered, and read whole they became the "account
        // name" — see answerLine() for the device transcript that cost this report its verdict.
        val account = whoami?.outputText()?.answerLine()

        fun marked(prefix: String): String? =
            loginLines
                .firstOrNull { it.startsWith(prefix) }
                ?.removePrefix(prefix)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        return HealthReport(
            shellWorks = shell != null && shell.exitCode == 0 && shell.outputText().contains(PROBE_MARKER),
            account = account,
            accountCorrect = account == ROOT_ACCOUNT,
            networkUp = if (probeNetwork) network?.exitCode == 0 else true,
            aptUsable = apt?.exitCode == 0,
            loginUid = marked(PROBE_UID_PREFIX)?.toIntOrNull(),
            loginPath = marked(PROBE_PATH_PREFIX),
            missingPrograms =
                loginLines
                    .filter { it.startsWith(PROBE_MISSING_PREFIX) }
                    .map { it.removePrefix(PROBE_MISSING_PREFIX).trim() }
                    .filter { it.isNotEmpty() },
            unusableTempDirs = unusableTemp,
            unusablePackageLocks = unusableLocks,
        )
    }

    // ------------------------------------------------------------------ steps

    /**
     * Registers the app uid as the `ubuntu` user by editing `/etc/passwd`, `/etc/group` and
     * `/etc/shadow` directly — no `useradd`, which would want to be root for real.
     *
     * This is not the account a session runs as (that is proot's fake root, and `/etc/passwd`'s own
     * `root` entry is where `whoami` reads it from); it is the name of the uid that really owns
     * every file in the rootfs, and the account `su - ubuntu` drops to. Nothing is created for the
     * root entry itself: the rootfs ships it.
     *
     * The shadow entry's password field is `*`: locked. The account is entered by process identity
     * (the app's uid *is* the account), never by password, so there is no password to attack.
     */
    private fun registerUbuntuUser() {
        val passwd = File(rootfs, "etc/passwd")
        val group = File(rootfs, "etc/group")
        val shadow = File(rootfs, "etc/shadow")
        val passwdLine = "$ACCOUNT_NAME:x:$appUid:$appGid:Ubuntu:$HOME_DIR:/bin/bash"
        val groupLine = "$ACCOUNT_NAME:x:$appGid:"
        val shadowLine = "$ACCOUNT_NAME:*:19850:0:99999:7:::"
        rewriteKeepingOthers(passwd, PASSWD_PREFIX, passwdLine)
        rewriteKeepingOthers(group, PASSWD_PREFIX, groupLine)
        rewriteKeepingOthers(shadow, PASSWD_PREFIX, shadowLine)
    }

    /**
     * Names the Android group IDs the app process is in, by writing a line per unnamed ID into the
     * rootfs's `/etc/group` — [AndroidGroupNames] is where the why of it lives. Called from
     * [setup], and again from every start of the userspace, because the set of groups is a property
     * of the *running* app rather than of the install: an install made before this naming existed
     * is corrected the first time its terminal is opened, instead of staying wrong until the user
     * reinstalls.
     *
     * Idempotent, and it writes only when the file does not already say the right thing, so the
     * second call — and every call after it — is one read of a small text file and nothing else.
     *
     * @return whether `/etc/group` was rewritten
     * @throws IOException when the file exists but cannot be read or replaced. Callers decide
     *   whether that is fatal; for both of them it is not, because a userspace without these names
     *   works — its `groups` output is the only thing that differs.
     */
    override fun nameSupplementaryGroups(): Boolean {
        val group = File(rootfs, "etc/group")
        // Nothing to name when there is no file: [registerUbuntuUser] writes it on the line above
        // this call, so a rootfs that has none is one the extractor did not finish, and its own
        // verdict is what reports that — not this.
        if (!group.isFile) return false
        val existing = group.readLines()
        val named = AndroidGroupNames.groupFile(existing, supplementaryGids())
        if (named == existing) return false
        writeAtomically(group, named.joinToString("\n", postfix = "\n"))
        return true
    }

    // The atomic-write pair ([rewriteKeepingOthers] and [writeAtomically]) lives at the top of
    // AccountFiles.kt, shared: the guest-account projection needs the same guarantee the two
    // private copies here used to give, and one definition is the one that cannot drift from the
    // other. The reasoning that was on the private copies travelled with them.

    /**
     * The two directories setup promises exist before the first shell opens: the user's workspace,
     * and the guest's own temporary trees.
     *
     * The temporary trees are the installer's job ([RootfsInstaller.ensureGuestTemp]) and are called
     * rather than reimplemented, because the repair ladder's local rung puts the same two
     * directories right and a second implementation here is the one that drifts. It already had: this
     * method once created `tmp` with a bare `mkdirs` whose answer nobody read, so a `tmp` that was a
     * *file*, or a `run` that could not be written through, let setup report success and the failure
     * surface later in whatever tool happened to need a temporary file first — with that tool's
     * words for it. The installer's version deletes NOFOLLOW, recreates, sets the archive's modes,
     * and proves writability with a probe rather than assuming it. The `?:` arm is a test that built
     * this class without an installer; production always has one.
     *
     * The workspace is created here because its lifecycle (sizes, clearing, surviving an uninstall)
     * belongs to [LinuxWorkspaceManager], while its *creation* belongs to setup, so the first shell
     * lands in a home that already has it. A symlink is not accepted as one: [LinuxWorkspaceManager.clear]
     * deletes inside this directory, and a link would have it empty whatever it points at — possibly
     * something outside the rootfs — so creating the link state here would be creating exactly what
     * the repair path then has to undo.
     *
     * Failure is named rather than swallowed. `mkdirs` returning false used to be nothing at all: the
     * install completed, [isConfigured] reported false from then on, and the userspace read as
     * "the installed files are incomplete" — a sentence about the rootfs, for a home directory that
     * was not there.
     */
    private suspend fun prepareWorkspace() {
        val rootfsInstaller = installer
        if (rootfsInstaller == null) {
            // A class built by a test, which is the only way this can be null; production always has
            // one, and it is the checked implementation above.
            File(rootfs, "tmp").mkdirs()
            File(rootfs, "run").mkdirs()
        } else {
            rootfsInstaller.ensureGuestTemp()
        }
        val workspace = File(rootfs, WORKSPACE_DIR)
        val linked =
            java.nio.file.Files
                .isSymbolicLink(workspace.toPath())
        if (workspace.isDirectory && !linked) return
        deleteTreeNoFollow(workspace)
        workspace.mkdirs()
        if (!workspace.isDirectory) {
            throw IOException(
                "could not create the workspace at ${workspace.path} - the home directory " +
                    "is missing or not writable",
            )
        }
    }

    private fun configureDns() {
        val servers = filterDnsServers(dnsServers())
        writtenDnsServers = servers
        val resolv = File(rootfs, "etc/resolv.conf")
        // Ubuntu Base ships this as a symlink into /run/systemd/resolve, which does not exist
        // under proot; the atomic replace writes a real file over the symlink (a rename replaces
        // the link itself, not its target), so every name lookup does not fail.
        writeAtomically(
            resolv,
            buildString {
                servers.forEach { append("nameserver $it\n") }
                append("options timeout:2 attempts:3\n")
            },
        )
        diagnostics.record(
            UserspaceDiagnosticCategory.DNS,
            "resolv.conf written",
            detail = servers.joinToString(" "),
        )
    }

    /**
     * Proves resolution works from inside proot before anything network-heavy runs: `getent`
     * against the archive host the ladder's first rung will ask for. A failure here is a typed
     * [UserspaceFailure.DnsUnresolved] naming the resolvers that were written — not a mirror
     * verdict ten minutes later.
     *
     * Launcher-aware: if proot itself cannot run, `getent` never executed and the exit code is
     * the launcher's — that is a [UserspaceFailure.ProotLaunchFailed], not a DNS fact.
     */
    private suspend fun verifyResolution() {
        val startedAt = System.currentTimeMillis()
        val result = runSetupCommand("getent hosts $networkHost", RESOLUTION_TIMEOUT_MS)
        val failure =
            UserspaceFailure.fromAptRun(
                networkHost,
                result?.exitCode,
                result?.outputText() ?: "",
                dnsServers = writtenDnsServers,
            )
        if (failure is UserspaceFailure.ProotLaunchFailed) throw failure
        if (result == null || result.exitCode != 0) {
            throw UserspaceFailure.DnsUnresolved(
                servers = writtenDnsServers,
                detail =
                    if (result == null) {
                        "the check did not answer within ${RESOLUTION_TIMEOUT_MS / 1000} seconds"
                    } else {
                        result.outputText().take(500).ifBlank { "getent hosts $networkHost failed without a word" }
                    },
            )
        }
        diagnostics.record(
            UserspaceDiagnosticCategory.DNS,
            "resolution verified",
            detail = networkHost,
            exitCode = 0,
            durationMs = System.currentTimeMillis() - startedAt,
        )
    }

    /**
     * Writes the primary archive into sources.list, and retires every apt source the rootfs
     * shipped. Ubuntu Base's newer releases carry a deb822 `ubuntu.sources` pointed at the primary
     * archive: left alone, every rung would fetch the failing primary alongside the mirror under
     * test and the ladder could never succeed. All of them go, because every list in
     * `sources.list.d` is a shipped one — the app's own entry lives in `sources.list` itself (see
     * [writeSourcesList]) — with one exception, which [disableShippedAptLists] names.
     */
    private fun configureAptSources() {
        disableShippedAptLists()
        writeSourcesList(archiveBaseUrl(distro))
    }

    /**
     * Renames every apt source in `sources.list.d` that the *rootfs* shipped, keeping ours.
     *
     * The exception is [NODESOURCE_LIST_FILE], and it exists because this method runs on every
     * setup — including every Repair — long after the install that wrote it. Retiring it would
     * leave the user with the archive's Node.js and a source line that no longer exists, so a
     * later `apt-get upgrade` would silently move them *backwards* to the version the extras step
     * deliberately upgraded past. The file is ours by construction: nothing else in this app writes
     * a list there, and the name is a constant of this class rather than anything read off disk.
     */
    private fun disableShippedAptLists() {
        val dir = File(rootfs, "etc/apt/sources.list.d")
        val shipped = dir.listFiles() ?: return
        for (file in shipped) {
            val name = file.name
            val aptList = name.endsWith(".list") || name.endsWith(".sources")
            val ours = name == NODESOURCE_LIST_FILE
            if (aptList && !ours && !name.endsWith(".disabled")) {
                if (file.renameTo(File(dir, "$name.disabled"))) {
                    diagnostics.record(
                        UserspaceDiagnosticCategory.APT,
                        "shipped source disabled",
                        detail = name,
                    )
                }
            }
        }
    }

    /**
     * `apt-get update`, made of retries and alternatives rather than one archive and a prayer.
     *
     * The ladder, in order (see [aptUpdateCandidates] for the pure version and the reasoning):
     * the primary archive as-is; the primary pinned to IPv4; then the live mirror list; then the
     * built-in fallback mirrors. The first rung that succeeds leaves its sources.list on disk, so
     * Repair — and every later `apt-get install` — reuses the mirror that actually worked on this
     * device, on this network.
     *
     * Every rung runs *scoped* — `Dir::Etc::sourcelist` pinned to the sources.list it just wrote,
     * `sourceparts` pointed at /dev/null — so a rung's verdict is a fact about the archive under
     * test, not about whatever else the rootfs's `sources.list.d` carries. The winner is then
     * confirmed by one unscoped update, which is what a later `apt-get install` sees.
     *
     * Three verdicts are not any mirror's, and the ladder treats them accordingly: a rung that
     * dies with the launcher's exit code (126/127/128+n) or with proot's own error text aborts
     * the whole step as a [UserspaceFailure.ProotLaunchFailed] — descending would only burn every
     * remaining rung against a broken runtime; a timed-out rung is recorded and the ladder moves
     * on; and when every rung has failed, the failure is classified from the evidence and thrown
     * typed, the last-known-good mirror is restored into sources.list first (an exhausted ladder
     * must not leave the last failed mirror as the rootfs's standing configuration), and the
     * message names every archive tried, what the mirror feed said, and the tail of the last
     * attempt.
     */
    private suspend fun aptUpdate(onProgress: (String) -> Unit) {
        val failures = mutableListOf<String>()
        // (baseUri, exitCode, output) per failed rung — the evidence the exhaustion classifier
        // walks, in ladder order.
        val evidence = mutableListOf<Triple<String, Int?, String>>()
        var lastTail = ""
        // The ladder starts with the two primary rungs alone; the fallback rungs join only once
        // both have failed, at the bottom of the loop.
        val rungs = ArrayDeque(ladderCandidates(emptyList()).take(PRIMARY_RUNGS))
        var extendedWithFallbacks = false
        while (rungs.isNotEmpty()) {
            val attempt = rungs.removeFirst()
            writeSourcesList(attempt.baseUri)
            val startedAt = System.currentTimeMillis()
            val result = runSetupCommand(aptUpdateCommand(attempt), aptUpdateAttemptTimeoutMs, lineTracker(onProgress))
            val durationMs = System.currentTimeMillis() - startedAt
            if (result != null && result.exitCode == 0) {
                recordLastGoodMirror(attempt.baseUri)
                diagnostics.record(
                    UserspaceDiagnosticCategory.APT,
                    "rung won",
                    detail = attempt.baseUri,
                    exitCode = 0,
                    durationMs = durationMs,
                )
                // The scoped rung only refreshed the archive under test; one unscoped update
                // confirms the whole sources tree. Best-effort: the lists the install needs are
                // already on disk, and a third-party entry failing here must not undo a won rung.
                val unscoped =
                    runSetupCommand(
                        aptUpdateCommand(attempt, scoped = false),
                        aptUpdateAttemptTimeoutMs,
                        lineTracker(onProgress),
                    )
                if (unscoped == null || unscoped.exitCode != 0) {
                    diagnostics.record(
                        UserspaceDiagnosticCategory.APT,
                        "unscoped confirmation failed",
                        detail = "after ${attempt.baseUri}",
                        exitCode = unscoped?.exitCode,
                    )
                }
                return
            }
            val output = result?.outputText() ?: ""
            failures +=
                if (result == null) {
                    "${attempt.baseUri}: timed out after ${aptUpdateAttemptTimeoutMs / 60000} minutes"
                } else {
                    "${attempt.baseUri}: exit ${result.exitCode}"
                }
            // A null result carries no signature at all, so it can never be mistaken for the
            // launcher's — the timeout is recorded, and the ladder moves on to the next rung.
            evidence += Triple(attempt.baseUri, result?.exitCode, output.take(2000))
            lastTail = output.take(2000).ifBlank { lastTail }
            if (result == null) {
                diagnostics.record(
                    UserspaceDiagnosticCategory.APT,
                    "rung timed out",
                    detail = attempt.baseUri,
                    durationMs = durationMs,
                )
            } else {
                diagnostics.record(
                    UserspaceDiagnosticCategory.APT,
                    "rung failed",
                    detail =
                        "${attempt.baseUri}" +
                            (
                                output
                                    .lineSequence()
                                    .map { it.trim() }
                                    .firstOrNull { it.startsWith("Err:") || it.startsWith("E:") }
                                    ?.let { " $it" } ?: ""
                            ),
                    exitCode = result.exitCode,
                    durationMs = durationMs,
                )
            }
            // A failed rung is the one moment the proot fork's blocked-syscall log can explain
            // the failure (an unmapped SIGSYS reads as a bare ENOSYS in apt's output). The log
            // only grows while proot runs, so its tail right after the failure names every
            // syscall the handler could not downgrade. Absent, empty or unreadable means no
            // SIGSYS happened — not worth a diagnostic of its own.
            recordSigsysTail("rung failed: ${attempt.baseUri}")
            UserspaceFailure
                .fromAptRun(attempt.baseUri, result?.exitCode, output, dnsServers = writtenDnsServers)
                ?.let { classified ->
                    if (classified is UserspaceFailure.ProotLaunchFailed) {
                        // The launcher's exit codes and proot's own error text are facts about
                        // the runtime, not about this or any mirror: descend no further.
                        diagnostics.record(
                            UserspaceDiagnosticCategory.PROOT,
                            "ladder aborted",
                            detail = "rung ${attempt.baseUri}",
                            exitCode = result?.exitCode,
                        )
                        restoreLastGoodMirror()
                        throw classified
                    }
                }
            if (rungs.isEmpty() && !extendedWithFallbacks) {
                // Both primary rungs are gone: only now is the live mirror list worth a fetch —
                // a happy-path install must not pay for the fallbacks it never needs. The fetch
                // failing yields an empty list, and the built-in rungs still join below: the feed
                // itself must not become the new single point of failure. The guard flag stops
                // the loop from re-extending itself forever once the last fallback has failed.
                //
                // skipMirrorFeed short-circuits the fetch for a Debian-family distro: the feed at
                // mirrors.ubuntu.com lists Ubuntu mirrors only and is meaningless for a distro whose
                // archive is deb.debian.org or packages.deepin.com, so the ladder skips straight to
                // the built-in fallbacks (empty for the Debian family — see [builtinMirrors]).
                extendedWithFallbacks = true
                val fetched =
                    if (skipMirrorFeed) {
                        emptyList()
                    } else {
                        fetchedMirrors ?: fetchMirrorList().also { fetchedMirrors = it }
                    }
                rungs += ladderFallbacks(fetched)
            }
        }
        restoreLastGoodMirror()
        val feedNote = mirrorFeedStatus?.let { " (mirror feed: $it)" } ?: ""
        val summary =
            "every archive tried: ${failures.joinToString("; ")}$feedNote" +
                (lastTail.takeIf { it.isNotBlank() }?.let { " - last output: $it" } ?: "")
        // Every rung ran out of time without a word: no exit code and no output anywhere in the
        // evidence. Nothing can be classified from that — an empty output matches no pattern in the
        // taxonomy — and the generic sentence below is the one verdict that misleads, because
        // "failed on every archive tried" reads as the archives' doing while the archives were never
        // heard from. A step slower than its budget is a fact about the connection, and the one
        // thing the user can act on, so it is named as itself. The ladder's verdict arm has a place
        // for it (nothing about it is a rebuild's to fix), which is why the type exists at all.
        if (evidence.isNotEmpty() && evidence.all { it.second == null && it.third.isBlank() }) {
            throw UserspaceFailure.StepTimedOut(UPDATE_PACKAGES_STEP, detail = summary)
        }
        // First rung whose evidence the taxonomy recognizes decides the type; the summary rides
        // along as the detail so no rung stops being named.
        throw evidence.firstNotNullOfOrNull { (uri, exitCode, output) ->
            UserspaceFailure.fromAptRun(uri, exitCode, output, dnsServers = writtenDnsServers, detail = summary)
        } ?: IOException(
            "Updating package lists failed on every archive tried: $summary",
        )
    }

    /**
     * `dpkg --configure -a` plus an `apt-get -f install`, run before the ladder: the one pass
     * that can clear a half-configured dpkg state. Tolerated — its failure is captured and
     * reported as a warning, because the ladder below is the step's real verdict and a fresh
     * rootfs has nothing to configure anyway.
     *
     * Tolerated is not the same as unexamined: this pass failing is what leaves dpkg interrupted
     * for every command after it (apt then exits 100 without touching a mirror, and the install
     * dies at the base packages with an error that names neither dpkg nor this pass). So its
     * failure is recorded with both ends of the evidence — the app's own error line, the dpkg
     * database the host sees, and the fork's log — and the warning carries dpkg's line, which is
     * the sentence the user can act on.
     */
    private suspend fun repairPackageState(
        warnings: MutableList<String>,
        onProgress: (String) -> Unit,
    ) {
        // Before dpkg is asked anything, because dpkg cannot answer if it is the broken thing. An
        // install whose `rm` or `tar` has gone is one where every command below fails with the same
        // "'<program>' not found in PATH or not executable", so a pass that did not check first
        // would report "the dpkg repair pass did not fully succeed" forever while the actual cause —
        // a program that is not there — went unnamed and unrepaired.
        restoreMissingEssentials(warnings, onProgress)
        val startedAt = System.currentTimeMillis()
        val result = runSetupCommand(DPKG_REPAIR_COMMAND, INSTALL_TIMEOUT_MS, lineTracker(onProgress))
        val ok = result != null && result.exitCode == 0
        diagnostics.record(
            UserspaceDiagnosticCategory.APT,
            "dpkg repair pass",
            exitCode = result?.exitCode,
            durationMs = System.currentTimeMillis() - startedAt,
            detail = failureTail(result?.outputText(), lines = 1, maxChars = 160),
        )
        // The fork's own record of what it did about hard links: on a device where the kernel
        // refuses them in app data, the emulation is the reason this pass can now succeed — and
        // where it still fails, the log says which decision it made before the failure.
        recordSigsysTail("dpkg repair pass")
        if (!ok) {
            // The state the failed pass leaves behind, which is what every later apt run trips
            // over, and the one reading that distinguishes "nothing to configure" from "the
            // database is interrupted and no mirror can help".
            diagnostics.record(
                UserspaceDiagnosticCategory.APT,
                "dpkg database",
                detail = dpkgDatabaseSummary(),
                exitCode = result?.exitCode,
            )
            warnings +=
                "the dpkg repair pass did not fully succeed" +
                (
                    failureTail(result?.outputText(), lines = 1)
                        ?.let { ": $it" } ?: ": the pass did not answer in time"
                )
        }
    }

    /**
     * Puts back any of [ESSENTIAL_PROGRAMS] the rootfs has lost, out of the pinned archive.
     *
     * The one repair that cannot go through the package manager, because the package manager is what
     * it is repairing: `dpkg` looks up `sh`, `rm` and `tar` in `PATH` before it will do anything at
     * all, so when one of them is gone, `dpkg --configure -a` and `apt-get -f install` — the two
     * commands every other recovery in this class is built on — fail identically, and Repair can
     * never clear the state it exists to clear. The bytes therefore come from where the install got
     * them: the same tarball at the same pin and SHA256, through
     * [RootfsInstaller.restoreFromPinnedTarball], which touches only the members it is given.
     *
     * Runs on every repair pass and costs one `stat` per program when nothing is missing, which is
     * the case it is built for.
     *
     * Two honest refusals rather than silence: with no installer wired, the missing programs are
     * recorded and warned about but not restored (a test-built manager, and the report should say so
     * rather than pretend the check passed); and a program the archive itself does not carry comes
     * back absent from the restore's answer, which is named as such — that is a different fault from
     * a file that was deleted, and no amount of re-downloading will change it.
     */
    private suspend fun restoreMissingEssentials(
        warnings: MutableList<String>,
        onProgress: (String) -> Unit,
    ) {
        val paths = runCatching { RootfsPaths(rootfs) }.getOrNull() ?: return
        // An unresolvable path counts as missing: `hostPath` throws for a link that loops or climbs
        // out of the root, and an essential program that cannot be resolved is not one dpkg can run
        // either. The failure is recorded rather than thrown — this runs inside the repair prologue,
        // where a check that could throw would replace the evidence with itself.
        val missing =
            ESSENTIAL_PROGRAMS.filter { guest ->
                runCatching { !paths.hostPath(guest).exists() }.getOrDefault(true)
            }
        if (missing.isEmpty()) return
        val detail = "missing=" + missing.joinToString(",")
        val restorer = installer
        if (restorer == null) {
            diagnostics.record(UserspaceDiagnosticCategory.ROOTFS, "essential programs missing", detail = detail)
            warnings += "the userspace is missing ${missing.joinToString(", ")} and this build cannot restore them"
            return
        }
        onProgress("restoring ${missing.size} missing program(s)")
        val members = missing.flatMap { guest -> tarSpellingsOf(guest) }.toSet()
        val restored =
            runCatching {
                restorer.restoreFromPinnedTarball(members, onProgress = { progress ->
                    // The download is the only part of this that is slow enough to be worth reporting,
                    // and it is exactly the part a user would otherwise see as a repair that has hung.
                    if (progress is RootfsInstaller.Progress.Downloading && progress.total > 0) {
                        onProgress("restoring: ${progress.received * 100 / progress.total}%")
                    }
                })
            }.getOrElse { failure ->
                diagnostics.record(
                    UserspaceDiagnosticCategory.ROOTFS,
                    "essential restore failed",
                    detail = detail + "; " + (failure.message ?: failure.javaClass.simpleName),
                )
                recordSigsysTail("essential restore failed")
                warnings += "could not restore ${missing.joinToString(", ")}: " +
                    (failure.message ?: failure.javaClass.simpleName)
                return
            }
        // dpkg names the program it looked for, so the answer is recorded by name at both ends -
        // and in one vocabulary: the guest path, which is how the user's own error names it. What
        // the archive calls the member is an implementation detail of [tarSpellingsOf], and a line
        // that answered in two spellings could not be read as a list of what did and did not come
        // back.
        val restoredGuests = missing.filter { guest -> tarSpellingsOf(guest).any { it in restored } }
        diagnostics.record(
            UserspaceDiagnosticCategory.ROOTFS,
            "essential programs restored",
            detail = "$detail; restored=" + restoredGuests.joinToString(",").ifEmpty { "none" },
        )
        val unrepaired = missing - restoredGuests.toSet()
        if (unrepaired.isNotEmpty()) {
            warnings += "the pinned archive does not carry ${unrepaired.joinToString(", ")}"
        }
        if (restored.isNotEmpty()) {
            // Named even on success, because a repair that silently replaced binaries in a rootfs
            // the user is working in is a fact the install log has to hold.
            warnings += "restored ${restored.size} missing program(s) from the pinned archive"
        }
    }

    /**
     * The archive-relative names a guest path can be spelled by, for
     * [RootfsInstaller.restoreFromPinnedTarball]'s member set.
     *
     * Both spellings of a usrmerged path, because the two are the same file seen from two sides:
     * the guest reaches `ldconfig` as `/sbin/ldconfig` (through the `/sbin -> usr/sbin` link), while
     * the archive holds it at `usr/sbin/ldconfig` and holds `/sbin` itself as a symlink entry. A name
     * the archive does not carry is inert — the restore scans the tar and keeps only what it finds —
     * so passing both costs one string and removes the need to know which side of the link the
     * problem is on.
     */
    private fun tarSpellingsOf(guestPath: String): List<String> {
        val trimmed = guestPath.trim('/')
        val usrmerged =
            when {
                trimmed.startsWith("bin/") -> "usr/$trimmed"
                trimmed.startsWith("sbin/") -> "usr/$trimmed"
                else -> null
            }
        return listOfNotNull(trimmed, usrmerged).distinct()
    }

    /**
     * The end of a failed command's output, cleaned of terminal escapes and capped — where the
     * line that names a failure is. dpkg colours its errors whenever stderr is a terminal, and
     * under a pty it always is, so the same "error creating new backup file …: Permission denied"
     * arrives carrying `ESC[1m` sequences that would otherwise reach the diagnostics export and
     * the user's warning list. [lines] is how many of the last non-blank lines to join; the cap
     * keeps a wall of apt progress from becoming the message.
     */
    private fun failureTail(
        output: String?,
        lines: Int = 2,
        maxChars: Int = 300,
    ): String? =
        output
            ?.lineSequence()
            ?.map { stripEscapes(it).trim() }
            ?.filter { it.isNotBlank() }
            ?.toList()
            ?.takeLast(lines)
            ?.joinToString(" | ")
            ?.take(maxChars)
            ?.takeIf { it.isNotBlank() }

    /**
     * The up-to-three lines of a failed dpkg command that say *why*, for the diagnostics ring.
     * [dpkgFailureReason] is the whole of it, kept a top-level function so it can be tested against
     * transcripts this class can only produce on a device.
     */
    private fun failureReason(
        output: String?,
        maxChars: Int = UserspaceDiagnostics.MAX_DETAIL,
    ): String? = dpkgFailureReason(output, maxChars)

    /**
     * The runtime smoke step: `echo <marker>` under the same argv every scripted command uses.
     * The whole point is that this is the first proot execution in the pipeline — before it, the
     * ladder's apt rung was, and a runtime that could not launch at all reported itself as an
     * all-mirrors-failed apt error. Non-zero, silent, or over-budget: a typed
     * [UserspaceFailure.ProotLaunchFailed] that names the runtime, not any mirror.
     */
    private suspend fun verifyRuntime() {
        val startedAt = System.currentTimeMillis()
        val result = runSetupCommand("echo $RUNTIME_SMOKE_MARKER", RUNTIME_SMOKE_TIMEOUT_MS)
        val ok = result != null && result.exitCode == 0 && result.outputText().contains(RUNTIME_SMOKE_MARKER)
        diagnostics.record(
            UserspaceDiagnosticCategory.PROOT,
            "smoke",
            exitCode = result?.exitCode,
            durationMs = System.currentTimeMillis() - startedAt,
            detail = if (ok) null else "echo marker not answered",
        )
        if (!ok) {
            throw UserspaceFailure.ProotLaunchFailed(
                exitCode = result?.exitCode ?: -1,
                tail = result?.outputText()?.take(2000) ?: "",
                detail =
                    if (result == null) {
                        "the smoke command did not answer within ${RUNTIME_SMOKE_TIMEOUT_MS / 1000} seconds"
                    } else {
                        null
                    },
            )
        }
    }

    /** The offline gate for the network-heavy phases: one check, one typed verdict. */
    private fun requireOnline(phase: String) {
        if (!networkOnline()) {
            diagnostics.record(UserspaceDiagnosticCategory.APT, "offline gate", detail = phase)
            throw UserspaceFailure.Offline(detail = "checked before $phase")
        }
    }

    /**
     * The apt phase's own disk gate. The installer's gate ([RootfsInstaller.checkFreeSpace])
     * budgeted the tarball plus the unpacked system *and* apt's working space — but it ran before
     * any of that was written, and the disk may also have moved underneath the install since
     * (other apps, storage reclaim). The budget here is only what the packages themselves need;
     * 0 free bytes means "unknown" and never blocks, same contract as the installer's gate.
     *
     * The message starts with the [DISK_FULL_PREFIX] contract ("Linux needs") so the error
     * taxonomy maps it to [UserspaceFailure.DiskFull] instead of a generic apt failure.
     */
    private fun requireAptDiskSpace() {
        val free = runtime.freeBytes()
        if (free <= 0L) return
        val needed = distro.rootfsSizeBytes * APT_TARBALL_MULTIPLE + APT_HEADROOM_BYTES
        // Recorded whether or not it blocks. The gate only ever fires when the disk is already
        // too small; the failure this reading exists for is the one that arrives with the gate
        // passed — packages growing past the estimate, or storage reclaim from another app
        // mid-install — and by the time apt dies of it the number that would prove it is gone.
        diagnostics.record(
            UserspaceDiagnosticCategory.STORAGE,
            "apt disk gate",
            detail = "free=${free / MIB}MB, needed=${needed / MIB}MB",
        )
        if (free < needed) {
            throw IOException(
                "Linux needs about ${needed / MIB} MB of free storage to install the packages " +
                    "(the base system is already on disk), but only about ${free / MIB} MB is free. " +
                    "Free up storage and try again.",
            ).let { e ->
                // The same "Linux needs" → DiskFull mapping runSetupCommand applies to the
                // runtime's worded refusals, so both disk gates surface the same verdict.
                UserspaceFailure.fromMessage(e.message ?: "", e) ?: e
            }
        }
    }

    /**
     * Persists the winning mirror base to this manager's own sidecar — not the userspace state
     * file, whose lifecycle is the manager-above's — so a later exhausted ladder has something
     * known-good to restore.
     */
    private fun recordLastGoodMirror(baseUri: String) {
        runCatching { File(runtime.rootDir, LAST_GOOD_MIRROR_FILE).writeText(baseUri) }
            .onFailure {
                diagnostics.record(UserspaceDiagnosticCategory.APT, "last-good-mirror write failed", detail = it.message)
            }
    }

    /**
     * Clears the last-good-mirror sidecar. The uninstall path calls this: the memo describes an
     * install that no longer exists, and leaving it under the userspace root would make "removed
     * entirely" a lie a storage-usage read can see. A deleted memo is not a loss — the next
     * install's ladder re-probes and records a fresh winner.
     */
    override fun clearLastGoodMirror() {
        runCatching { File(runtime.rootDir, LAST_GOOD_MIRROR_FILE).delete() }
            .onFailure {
                diagnostics.record(UserspaceDiagnosticCategory.APT, "last-good-mirror delete failed", detail = it.message)
            }
    }

    /** Restores the last-known-good mirror — or the primary, when none has ever won — into sources.list. */
    private fun restoreLastGoodMirror() {
        val lastGood =
            runCatching { File(runtime.rootDir, LAST_GOOD_MIRROR_FILE).takeIf { it.isFile }?.readText()?.trim() }
                .getOrNull()
        val base = lastGood?.takeIf { it.isNotBlank() } ?: archiveBaseUrl(distro)
        writeSourcesList(base)
        diagnostics.record(
            UserspaceDiagnosticCategory.APT,
            "restored mirror",
            detail = base + (if (lastGood == null) " (primary; no last-known-good recorded)" else ""),
        )
    }

    /**
     * The base packages, and the whole of what the install adds: a shell and its completions, the
     * package manager, TLS roots, the two fetch tools, git, sudo and an SSH client. Everything
     * else — Python, Node.js, an editor, a compiler — is a `apt-get install` away inside the
     * terminal, which is the point of installing a real Ubuntu rather than a curated toolbox.
     *
     * Not all-or-nothing: the whole list is asked for first; a failure retries once with
     * `--fix-missing` (a partially-populated cache from an interrupted earlier run is exactly
     * what it exists for); a second failure clears the dpkg interruption the failure itself
     * caused and retries the list once more; and only then does it fall back to installing the
     * list package by package, so one unavailable package becomes a warning, not a failed
     * install. Only every single package failing ends the step — that is a broken apt, not a
     * missing one.
     */
    private suspend fun installBasePackages(
        onProgress: (String) -> Unit,
        warnings: MutableList<String>,
    ) {
        requireOnline("installing the base packages")
        val command = basePackagesCommand()
        val first = runSetupCommand(command, INSTALL_TIMEOUT_MS, lineTracker(onProgress))
        if (first != null && first.exitCode == 0) return
        // Whether every bulk attempt so far went *unanswered*, which is a different fact from every
        // bulk attempt failing: a null result carries no exit code and no output at all, so nothing
        // about it can be classified, and the verdict at the bottom of this method has to be able to
        // tell the two apart rather than reading silence as apt's refusal.
        var bulkUnanswered = first == null
        val retry = runSetupCommand("$command --fix-missing", INSTALL_TIMEOUT_MS, lineTracker(onProgress))
        if (retry != null && retry.exitCode == 0) {
            warnings += "base packages needed a --fix-missing retry to install"
            return
        }
        bulkUnanswered = bulkUnanswered && retry == null
        // Both bulk attempts are down, and this is the moment to read the three things the failure
        // itself cannot report: why dpkg refused, the disk it was writing to, and the dpkg database
        // it left behind. The fallback below overwrites the last two — every apt run it starts
        // appends to updates/, and its output is what a later reading of the database would be
        // reading — so they are recorded before it, as separate events: two facts of 200 characters
        // each stay readable where one event carrying both would have been truncated into neither.
        diagnostics.record(
            UserspaceDiagnosticCategory.APT,
            "bulk base-package install failed",
            detail =
                failureReason(first?.outputText() ?: retry?.outputText())
                    ?: failureTail(first?.outputText() ?: retry?.outputText(), lines = 2),
            exitCode = first?.exitCode ?: retry?.exitCode,
        )
        diagnostics.record(
            UserspaceDiagnosticCategory.STORAGE,
            "disk and dpkg state after the failed install",
            detail = "free=${freeSpaceReading()}, " + dpkgDatabaseSummary(),
        )
        recordSigsysTail("bulk base-package install failed")
        // A bulk install that failed is the usual cause of an *interrupted* dpkg: the packages it
        // was unpacking left their records in /var/lib/dpkg/updates, and apt refuses every command
        // while that state stands — in about a second, without contacting a mirror. The
        // per-package fallback below is exactly such a command, so without this pass it measures
        // the database rather than the packages: E2E run 35056615874 lost all 33 of them to 1-2s
        // refusals, while `apt-get check` exited 0 before and after. Clear the interruption
        // first, then retry `--fix-missing` — the one combination not yet tried, since the flag's
        // own attempt above was spent on the interrupted database — because one command that
        // installs the list is a better rung than 33 that each install one package.
        if (clearInterruptedDpkgState(onProgress)) {
            val afterRepair = runSetupCommand("$command --fix-missing", INSTALL_TIMEOUT_MS, lineTracker(onProgress))
            if (afterRepair != null && afterRepair.exitCode == 0) {
                warnings += "the base packages needed a dpkg repair pass to install"
                return
            }
            bulkUnanswered = bulkUnanswered && afterRepair == null
        }
        var installed = 0
        // The refusals, not just their count: what each one said is the evidence, and it belongs in
        // the ring rather than only in the warning sentence the UI shows one line of.
        val refusals = mutableListOf<Pair<String, ProotCommandResult?>>()
        for (pkg in BASE_PACKAGES) {
            val result = runSetupCommand("apt-get install -y --no-install-recommends $pkg", INSTALL_TIMEOUT_MS, lineTracker(onProgress))
            if (result != null && result.exitCode == 0) {
                installed++
            } else {
                refusals += pkg to result
                warnings +=
                    "package '$pkg' was not installed" +
                    (
                        failureTail(result?.outputText(), lines = 1)
                            ?.let { ": $it" } ?: ": the install did not answer in time"
                    )
            }
        }
        if (refusals.isNotEmpty()) {
            // Grouped by what apt said, not listed per package: a half-configured dependency makes
            // every remaining command refuse with the same sentence, so 33 identical entries would
            // be one fact written 33 times — and the ring is read by a person, not a counter. The
            // reason leads, because the cap trims the tail and the package list is the tail.
            refusals
                .groupBy { failureReason(it.second?.outputText()) ?: "no output before the timeout" }
                .forEach { (reason, group) ->
                    diagnostics.record(
                        UserspaceDiagnosticCategory.APT,
                        "base packages refused one by one",
                        detail =
                            "$reason | ${group.size}/${BASE_PACKAGES.size} refused: " +
                                group.joinToString(", ") { it.first },
                        exitCode = group.first().second?.exitCode,
                    )
                }
        }
        if (installed == 0) {
            // Every package failing is apt itself refusing, not a missing package: record what
            // the apt phase cannot say about itself - dpkg's database as the host sees it (an
            // interrupted one is the common cause and the message the user can act on) and the
            // fork's log - before the verdict is thrown.
            val dpkgState = dpkgDatabaseSummary()
            diagnostics.record(
                UserspaceDiagnosticCategory.APT,
                "every base package failed",
                detail = dpkgState,
                exitCode = first?.exitCode ?: retry?.exitCode,
            )
            recordSigsysTail("base packages failed")
            // Silence, all the way down: the bulk attempt, its `--fix-missing` retry, the retry after
            // the dpkg repair pass and every one of the per-package fallbacks ran out of their budget
            // without producing an exit code. No output means no pattern to match, so the classifier
            // below is being asked a question it cannot answer, and the sentence it falls back to
            // ("Installing base packages failed (exit null)") names a fact the user cannot act on.
            // Thirty-three commands each timing out in turn is a connection slower than this step's
            // budget, and saying so is the only honest verdict — and the only one that tells the user
            // their packages are not the problem.
            if (bulkUnanswered && refusals.all { it.second == null }) {
                throw UserspaceFailure.StepTimedOut(INSTALL_BASE_PACKAGES_STEP, detail = dpkgState)
            }
            throw UserspaceFailure.fromCommandOutput(
                INSTALL_BASE_PACKAGES_STEP,
                first?.exitCode ?: retry?.exitCode,
                first?.outputText() ?: retry?.outputText() ?: "",
                dnsServers = writtenDnsServers,
            ) ?: IOException(
                "Installing base packages failed (exit ${first?.exitCode ?: retry?.exitCode}): " +
                    (
                        failureTail(first?.outputText() ?: retry?.outputText(), lines = 3, maxChars = 2000)
                            ?: ""
                    ) +
                    " (" + dpkgState + ")",
            )
        }
    }

    /**
     * The packages the user ticked on the install dialog — the one step of the pipeline that may
     * not run, and the one whose failures never stop an install.
     *
     * Four things happen here, in the only order that works. The apt half lands first, from the
     * pinned archive and through the same ladder the base packages use, because Node.js itself comes
     * from there. Node.js is then *measured* rather than assumed: the npm tools below cannot run on
     * the 12.22 that jammy's archive carries, so [ensureRunnableNode] upgrades it from NodeSource
     * when the archive's is too old, and says so when even that does not land. Only then are the npm
     * globals installed, one command each — and only then, last of all,
     * [installExtraVendorPackages] runs a tool's own installer for the entries that name one. That
     * last step is deliberately outside the Node.js branch above: it needs no Node.js, so a runtime
     * that will not work must not be able to skip it.
     *
     * Everything here is a warning on failure, and the reason is the shape of the promise: the base
     * system is on disk and verified before this method is entered, so the userspace is whole
     * whether or not a single byte of this lands. Turning "cmake did not install" into "Ubuntu
     * failed to install" would send the user back through a 30 MB download to fix a package they can
     * add themselves in one apt command, and would make the install's success depend on npm's
     * registry — the dependency the base pipeline was deliberately built to avoid.
     *
     * That promise is why this step carries no offline gate, alone in the pipeline. Every other
     * network phase refuses before it starts ([requireOnline]), because a base package that cannot
     * be fetched means the userspace is not what the install claims it is — but here the userspace
     * is already complete, and a connection that drops at this instant is the one case where the
     * gate's own refusal is the worse outcome: a failed install, a redownload, and the same two
     * lines in a terminal. A dropped connection is instead a warning naming what did not install,
     * which is exactly what apt and npm say for themselves.
     */
    private suspend fun installExtraPackages(
        extras: List<OptionalPackage>,
        onProgress: (String) -> Unit,
        warnings: MutableList<String>,
    ) {
        val wanted = OptionalPackages.resolve(extras)
        installExtraAptPackages(OptionalPackages.aptPackages(wanted), onProgress, warnings)
        val globals = OptionalPackages.npmGlobals(wanted)
        if (globals.isNotEmpty()) {
            // The globals are skipped wholesale when Node.js itself is not usable: every one of them
            // would otherwise fail with the same npm error, three warnings that say one thing, and the
            // sentence the user needs — that the tools are missing because their runtime is — would be
            // the one no line contains.
            if (!ensureRunnableNode(wanted, onProgress, warnings)) {
                warnings += "the npm tools (${globals.joinToString(", ")}) were skipped: " +
                    "they need a working Node.js"
            } else {
                installNpmGlobals(globals, onProgress, warnings)
            }
        }
        // Last, and outside the npm block rather than before it. A vendor installer needs no Node.js,
        // so a runtime that will not work must not be able to skip it — which is why this is not
        // inside the `if`. After the globals rather than before them because a resolved selection is
        // in declaration order, that order is an install order (the docs say so, and a test pins the
        // half of it a test can see), and the entry that names an installer is declared last: a
        // mechanism that jumped the queue would make that sentence a half-truth, and nothing is gained
        // by jumping it — the script touches $HOME and needs only curl and sha256sum, neither of which
        // apt or npm is holding.
        installExtraVendorPackages(wanted, onProgress, warnings)
    }

    /**
     * The apt half of the extras, in one command, with the same two retries the base packages get
     * and the same per-package fallback — but a different ending: what fails here is named in a
     * warning, never thrown.
     *
     * The fallback is worth its commands for the reason it is for the base set, and more so: this
     * list is four times longer and mixes sets with different dependencies (a compiler, a Python,
     * a toolchain of fourteen utilities), so one unavailable package would otherwise cost the
     * whole selection. Its results are grouped by what apt said before they become warnings — a
     * full disk refuses twenty packages with one sentence, and twenty copies of it in the
     * "installed with warnings" row is one fact written twenty times.
     */
    private suspend fun installExtraAptPackages(
        packages: List<String>,
        onProgress: (String) -> Unit,
        warnings: MutableList<String>,
    ) {
        if (packages.isEmpty()) return
        val command = "apt-get install -y --no-install-recommends ${packages.joinToString(" ")}"
        val first = runSetupCommand(command, INSTALL_TIMEOUT_MS, lineTracker(onProgress))
        if (first != null && first.exitCode == 0) return
        val retry = runSetupCommand("$command --fix-missing", INSTALL_TIMEOUT_MS, lineTracker(onProgress))
        if (retry != null && retry.exitCode == 0) {
            warnings += "the extra packages needed a --fix-missing retry to install"
            return
        }
        // The recovery the base packages get, in the same place and for the same reason: a bulk
        // install that dies part-way is what *interrupts* dpkg — the packages it was unpacking leave
        // their records in /var/lib/dpkg/updates — and apt then refuses every command in about a
        // second without contacting a mirror. The per-package fallback below is exactly such a
        // command, so without a pass between them it measures the database rather than the packages
        // and loses the whole selection to identical refusals one at a time (the base set's case:
        // E2E run 35056615874, 33 packages, every one refused in 1-2s). Then `--fix-missing` again,
        // because that flag's own attempt above was spent on the interrupted database — the one
        // combination not yet tried.
        if (clearInterruptedDpkgState(onProgress)) {
            val afterRepair =
                runSetupCommand("$command --fix-missing", INSTALL_TIMEOUT_MS, lineTracker(onProgress))
            if (afterRepair != null && afterRepair.exitCode == 0) {
                warnings += "the extra packages needed a dpkg repair pass to install"
                return
            }
        }
        diagnostics.record(
            UserspaceDiagnosticCategory.APT,
            "bulk extra-package install failed",
            detail =
                failureReason(first?.outputText() ?: retry?.outputText())
                    ?: failureTail(first?.outputText() ?: retry?.outputText(), lines = 2),
            exitCode = first?.exitCode ?: retry?.exitCode,
        )
        val refusals = mutableListOf<Pair<String, ProotCommandResult?>>()
        for (pkg in packages) {
            val result =
                runSetupCommand("apt-get install -y --no-install-recommends $pkg", INSTALL_TIMEOUT_MS, lineTracker(onProgress))
            if (result == null || result.exitCode != 0) refusals += pkg to result
        }
        if (refusals.isEmpty()) return
        refusals
            .groupBy { failureReason(it.second?.outputText()) ?: "no output before the timeout" }
            .forEach { (reason, group) ->
                val names = group.joinToString(", ") { it.first }
                warnings += "these extra packages were not installed, $names: $reason"
                diagnostics.record(
                    UserspaceDiagnosticCategory.APT,
                    "extra packages refused one by one",
                    detail = "$reason | ${group.size}/${packages.size} refused: $names",
                    exitCode = group.first().second?.exitCode,
                )
            }
    }

    /**
     * Whether a Node.js the npm globals can actually run on is in place, upgrading it from
     * NodeSource when the archive's is too old to be one.
     *
     * The measurement is the point. Ubuntu's own `nodejs` is 12.22.9 on jammy and 18.19.1 on noble,
     * while [MODERN_NODE_MAJOR] is what the tools on that dialog document — so on both of the
     * releases this app offers the archive's Node.js would install cleanly, report success, and
     * leave the user with a `cline` that refuses to start. A version read back from the guest is
     * the only thing that can tell those two outcomes apart, and it is why this is a step rather
     * than a package list.
     *
     * NodeSource is reached only when the measurement says it is needed — never for the plain
     * "Node.js and npm" case on a release whose archive is already new enough — it is one pinned
     * major series, and every failure inside it degrades to a warning that leaves the archive's
     * Node.js installed and working. The key URL was fetched and confirmed live on 2026-09-23.
     *
     * @return whether Node.js is new enough now; false only when nothing usable is in place
     */
    private suspend fun ensureRunnableNode(
        wanted: List<OptionalPackage>,
        onProgress: (String) -> Unit,
        warnings: MutableList<String>,
    ): Boolean {
        val needsModern = OptionalPackages.needsModernNode(wanted)
        val installed = nodeMajorVersion(onProgress)
        when {
            installed == null -> {
                warnings += "Node.js is not installed, so nothing that needs it was installed"
                return false
            }
            !needsModern || installed >= MODERN_NODE_MAJOR -> {
                diagnostics.record(
                    UserspaceDiagnosticCategory.APT,
                    "node.js version",
                    detail = "major=$installed, modern required=$needsModern",
                )
                return true
            }
        }
        diagnostics.record(
            UserspaceDiagnosticCategory.APT,
            "node.js too old for the selected tools",
            detail = "archive major=$installed, needed=$MODERN_NODE_MAJOR",
        )
        // One command, because every part of it is a precondition of the next: the key has to be on
        // disk before it can be dearmoured, the keyring has to exist before the source can be
        // declared signed-by it, and the source has to be in place before apt can install from it.
        // `gnupg` comes from the pinned archive — the one package this route adds that is not part
        // of the selection — because the base rootfs has no `gpg` and `gpg --dearmor` is how a
        // binary keyring is written without the deprecated `apt-key`.
        val upgrade =
            runSetupCommand(
                "apt-get install -y --no-install-recommends gnupg && " +
                    "curl -fsSL $NODESOURCE_KEY_URL -o $NODESOURCE_KEY_FILE && " +
                    "gpg --dearmor -o $NODESOURCE_KEYRING $NODESOURCE_KEY_FILE && " +
                    "echo 'deb [signed-by=$NODESOURCE_KEYRING] $NODESOURCE_REPO $NODESOURCE_SUITE main' " +
                    "> /etc/apt/sources.list.d/$NODESOURCE_LIST_FILE && " +
                    "apt-get update $NODESOURCE_SCOPED_UPDATE_FLAGS && " +
                    "apt-get install -y --no-install-recommends nodejs",
                NODESOURCE_TIMEOUT_MS,
                lineTracker(onProgress),
            )
        val after = nodeMajorVersion(onProgress)
        return when {
            after != null && after >= MODERN_NODE_MAJOR -> {
                diagnostics.record(
                    UserspaceDiagnosticCategory.APT,
                    "node.js upgraded from nodesource",
                    detail = "major=$after",
                    exitCode = upgrade?.exitCode,
                )
                true
            }
            // The archive's Node.js is still installed and working, so this is a warning about the
            // tools rather than about the environment — and the sentence names the version the user
            // has, because "the tools did not install" and "your Node.js is 18" are the same fact.
            else -> {
                warnings += "Node.js is still version " +
                    "${after ?: installed} and the npm tools need $MODERN_NODE_MAJOR or newer" +
                    (failureTail(upgrade?.outputText(), lines = 1)?.let { ": $it" } ?: "")
                false
            }
        }
    }

    /** `node --version`'s major, or null when the command does not answer or names no version. */
    private suspend fun nodeMajorVersion(onProgress: (String) -> Unit): Int? {
        val result = runSetupCommand(NODE_VERSION_COMMAND, NODE_VERSION_TIMEOUT_MS, lineTracker(onProgress))
        if (result == null || result.exitCode != 0) return null
        return NODE_VERSION
            .find(result.outputText())
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
    }

    /**
     * The npm globals, one `npm install -g` each, every failure a warning that names the tool.
     *
     * One command per tool rather than one command for all of them, deliberately: they are three
     * unrelated packages from three publishers, and a single command would make the newest
     * publisher's typo decide whether the other two landed. Each gets the whole budget, because a
     * prebuilt binary over a phone connection is minutes and the alternative — a shared timeout —
     * would cut off whichever tool happened to be last in the list.
     *
     * A failed `npm` gets one retry through node itself. The shim at /usr/bin/npm is a shebang
     * script (`#!/usr/bin/env node`), and 26.04's extra packages put the uutils coreutils at
     * /usr/bin/env — a multi-call binary that dispatches on argv[0], which under proot's shebang
     * exec is the script's own name, so every npm invocation died with "coreutils: unknown
     * program 'npm'" and every npm global with it. Running npm-cli.js through node skips the shim
     * and the env it would fork; both layouts npm ships on Ubuntu are probed before the tool is
     * written off.
     */
    private suspend fun installNpmGlobals(
        globals: List<String>,
        onProgress: (String) -> Unit,
        warnings: MutableList<String>,
    ) {
        for (tool in globals) {
            var result =
                runSetupCommand("npm install -g $tool", NPM_INSTALL_TIMEOUT_MS, lineTracker(onProgress))
            if (result == null || result.exitCode != 0) {
                result =
                    runSetupCommand(
                        "node \$(ls /usr/share/nodejs/npm/bin/npm-cli.js " +
                            "/usr/lib/node_modules/npm/bin/npm-cli.js 2>/dev/null | head -n 1) install -g $tool",
                        NPM_INSTALL_TIMEOUT_MS,
                        lineTracker(onProgress),
                    )
            }
            if (result == null || result.exitCode != 0) {
                warnings +=
                    "npm package '$tool' was not installed" +
                    (
                        failureTail(result?.outputText(), lines = 1)
                            ?.let { ": $it" } ?: ": the install timed out"
                    )
                diagnostics.record(
                    UserspaceDiagnosticCategory.APT,
                    "npm global refused",
                    detail = tool,
                    exitCode = result?.exitCode,
                )
            }
        }
        // Every successful `npm install -g` leaves a fresh `#!/usr/bin/env node` shim in
        // /usr/bin, and every one of them is dead on arrival under this proot until the shebang
        // repair wraps it — the retry above kept the *install* alive through node, but the
        // command the user will type is the shim.
        repairShebangShims(warnings)
    }

    /**
     * The entries whose tool ships its own installer: fetched over https and run inside the guest, one
     * at a time, with every outcome a warning like the two mechanisms beside it.
     *
     * Three things per installer, and only the middle one is the install — the other two are the
     * *measurement*. The architecture gate answers before anything is fetched, because the vendor's own
     * script would answer it too, with a download already spent, and this app can say it in the user's
     * terms instead. The read-back answers after the script claims success, because a script's exit
     * status is its own word for what it did and the command it leaves behind is the fact: a user told
     * "installed" who then finds no `claude` in their terminal has been misled by this app rather than
     * by the vendor.
     *
     * Deduplicated by URL rather than by entry. Running a script is visible in a way fetching a package
     * is not, so two entries naming one installer must run it once — and the entry is what the warnings
     * name, which is the only reason this walks entries instead of addresses.
     */
    private suspend fun installExtraVendorPackages(
        wanted: List<OptionalPackage>,
        onProgress: (String) -> Unit,
        warnings: MutableList<String>,
    ) {
        val seen = mutableSetOf<String>()
        for (entry in wanted) {
            for (installer in entry.vendorInstallers) {
                if (!seen.add(installer.url)) continue
                if (distro.ubuntuArch !in installer.supportedArches) {
                    warnings += "${entry.label} was not installed: its installer ships " +
                        "${installer.supportedArches.joinToString(" and ")} builds, and this " +
                        "userspace is ${distro.ubuntuArch}"
                    diagnostics.record(
                        UserspaceDiagnosticCategory.APT,
                        "vendor installer skipped",
                        detail =
                            "${installer.url} | arch=${distro.ubuntuArch}, " +
                                "supported=${installer.supportedArches.joinToString("/")}",
                    )
                    continue
                }
                val result =
                    runSetupCommand(
                        vendorInstallCommand(installer.url),
                        VENDOR_INSTALL_TIMEOUT_MS,
                        lineTracker(onProgress),
                    )
                if (result == null || result.exitCode != 0) {
                    warnings += "${entry.label} was not installed" +
                        (
                            failureTail(result?.outputText(), lines = 1)
                                ?.let { ": $it" } ?: ": the install timed out"
                        )
                    diagnostics.record(
                        UserspaceDiagnosticCategory.APT,
                        "vendor installer refused",
                        detail =
                            "${installer.url} | " +
                                (
                                    failureTail(result?.outputText(), lines = 2)
                                        ?: "no output before the timeout"
                                ),
                        exitCode = result?.exitCode,
                    )
                    continue
                }
                if (!vendorCommandIsRunnable(installer.command)) {
                    warnings += "${entry.label} reported a successful install, but no " +
                        "${installer.command} command was found in a login shell"
                    diagnostics.record(
                        UserspaceDiagnosticCategory.APT,
                        "vendor installer not on path",
                        detail =
                            "${installer.url} | a login shell could not resolve " +
                                "${installer.command} after the installer exited 0",
                    )
                }
            }
        }
    }

    /**
     * The same repair pass [repairPackageState] runs as the prologue, run again *after* a failed
     * bulk install — because that failure is what interrupts the database, so the prologue cannot
     * have cleared it. Returns whether the pass exited 0, the only condition under which the
     * caller's bulk retry is worth spending.
     *
     * The database is read either side of it and recorded as one event: `updates=` going from
     * non-zero to zero is the pass having done its job, and the pair is what distinguishes "there
     * was nothing to configure and the packages are genuinely unavailable" from "the database was
     * interrupted, which is why nothing could be installed".
     */
    private suspend fun clearInterruptedDpkgState(onProgress: (String) -> Unit): Boolean {
        val before = dpkgDatabaseSummary()
        val startedAt = System.currentTimeMillis()
        val result = runSetupCommand(DPKG_REPAIR_COMMAND, INSTALL_TIMEOUT_MS, lineTracker(onProgress))
        val ok = result != null && result.exitCode == 0
        diagnostics.record(
            UserspaceDiagnosticCategory.APT,
            if (ok) "recovery repair pass" else "recovery repair pass failed",
            exitCode = result?.exitCode,
            durationMs = System.currentTimeMillis() - startedAt,
            detail =
                "$before -> " + dpkgDatabaseSummary() +
                    (failureTail(result?.outputText(), lines = 1)?.let { ": $it" } ?: ""),
        )
        recordSigsysTail("recovery repair pass")
        return ok
    }

    private fun basePackagesCommand(): String = "apt-get install -y --no-install-recommends ${BASE_PACKAGES.joinToString(" ")}"

    /**
     * Validates, hashes, registers and projects the guest accounts [requests] names — the install
     * pipeline's half of the account surface, sharing [prepareAccounts] and [AccountFiles.project]
     * with the post-install management API so the two cannot drift into creating accounts
     * differently. The registry is a constructor parameter rather than something this class
     * derives, because the path is [RuntimeStorageManager]'s to own and the graph is what passes
     * it; a request that arrives without one is refused by name — a wiring mistake has to be loud,
     * and a step that silently created nothing would be the "it installed" / "it works"
     * conflation this pipeline exists to refuse.
     *
     * The projection is the registry's whole list, not just this batch: the elevation group's
     * member list is reconciled against every account there is, so accounts an earlier run
     * created keep their memberships when this batch is projected beside them.
     */
    private fun createGuestAccounts(requests: List<LinuxAccountRequest>) {
        val registry =
            checkNotNull(accountRegistry) {
                "guest accounts were requested but this manager was built without an account registry"
            }
        val created = prepareAccounts(rootfs, registry, requests)
        AccountFiles.project(rootfs, registry.list(), sudoGroup, sudoGroupGid, guestShell)
        diagnostics.record(
            UserspaceDiagnosticCategory.ROOTFS,
            "guest accounts created",
            detail = "${created.size} account(s): ${created.joinToString(", ") { it.username }}",
        )
    }

    /**
     * Gives `ubuntu` passwordless sudo. Nothing needs it to become root — a session already is —
     * but scripts written for a real Ubuntu box call `sudo` and would otherwise stop at a password
     * prompt no one can answer, so the file is worth having. Best-effort: sudo refusing the file is
     * a warning, not a failed install.
     *
     * Also pins sudo's own PATH. `sudo` does not pass the caller's PATH through: it resets the
     * environment and builds a new PATH from `secure_path` (or, without it, from a compiled-in
     * default that can be as short as `/bin:/usr/bin`). That is precisely how a maintainer script
     * invoked through `sudo` ends up unable to find `/sbin/ldconfig` or the programs in
     * `/usr/sbin`, which `dpkg`
     * reports as `'<program>' not found in PATH or not executable` followed by the note about the
     * sbin directories. Setting it here — rather than `env_keep += "PATH"`, which the plan's first
     * draft proposed — is the deliberate choice: keeping the caller's PATH would preserve a *good*
     * one, but it would equally preserve a short one, and the point of this file is that the answer
     * no longer depends on what the caller happened to inherit.
     */
    private fun configureSudo(warnings: MutableList<String>) {
        try {
            val dir = File(rootfs, "etc/sudoers.d")
            dir.mkdirs()
            // 0440, owner-only: sudo ignores a sudoers file it considers writable by others —
            // and refuses to parse a torn one, so the write is atomic like the other config files.
            val file = File(dir, "90-eclipse-ubuntu")
            writeAtomically(
                file,
                "$ACCOUNT_NAME ALL=(ALL) NOPASSWD: ALL\n" +
                    "Defaults\tenv_reset\n" +
                    "Defaults\tsecure_path=\"$LINUX_PATH\"\n",
            )
            file.setExecutable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, false)
        } catch (t: Throwable) {
            warnings += "sudo configuration skipped: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    /**
     * Writes the guest's own PATH into every file a login shell, `su -` or PAM session reads it
     * from, so that no route into the userspace can hand a program a PATH without the sbin
     * directories.
     *
     * The app replaces the environment of the commands it runs itself ([setupEnv] and
     * [ProotRuntime.baseEnv] both carry the full path), so this is not about the app's own commands:
     * it is about the ones the *guest* starts. `sudo` rebuilds PATH from sudoers, `su -` from
     * `/etc/login.defs`, a PAM session from `/etc/environment`, and an interactive login shell from
     * the scripts in `/etc/profile.d` — four separate re-derivations of the same variable, none of
     * which the app was writing. Fixing fewer than all four leaves a way in that still produces the reported
     * failure, which is why this is one step and not four conditionals.
     *
     * Best-effort in the same sense as [configureSudo]: an unwritable `/etc` is a warning on the
     * report, not a failed install.
     */
    private fun configureGuestPath(warnings: MutableList<String>) {
        try {
            val etc = File(rootfs, "etc")
            // Read by pam_env on every session, including the non-interactive ones that never
            // source a profile — the strongest of the four, because nothing has to run for it.
            writeAtomically(File(etc, "environment"), "PATH=\"$LINUX_PATH\"\n")
            val profileDir = File(etc, "profile.d")
            profileDir.mkdirs()
            // Sourced by /etc/profile for login shells. The loop adds only the directories that are
            // actually absent, so a user who has arranged their own PATH keeps its order and its
            // extras — this file guarantees the required ones are present, it does not impose one.
            writeAtomically(File(profileDir, "00-eclipse-path.sh"), PROFILE_PATH_SCRIPT)
            rewriteLoginDefs(File(etc, "login.defs"))
            // Locally installed libraries — the `make install` and pip/npm payloads that land in
            // /usr/local/lib — are invisible to the dynamic linker until ldconfig knows the
            // directory, and ldconfig has no built-in entry for it on this image.
            val ldDir = File(etc, "ld.so.conf.d")
            ldDir.mkdirs()
            writeAtomically(File(ldDir, "eclipse-local-lib.conf"), "/usr/local/lib\n")
        } catch (t: Throwable) {
            warnings += "PATH configuration skipped: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    /**
     * Installs and runs the shebang-shim repair: [SHEBANG_REPAIR_SCRIPT] into
     * `/usr/local/bin/eclipse-fix-shebangs`, the apt `Post-Invoke` hook that re-runs it after
     * every dpkg transaction, and one pass of the script itself.
     *
     * The hook is what makes the fix hold after the install screen: an `apt install` typed by
     * the user in a terminal leaves the same broken `#!/usr/bin/env node` shims the npm
     * pipeline does, and apt re-runs the wrapper pass itself the moment its transaction ends.
     * npm has no equivalent hook, so a user-typed `npm install -g` is repaired by the next apt
     * run, the next app start, or by running `eclipse-fix-shebangs` directly — the script is
     * on PATH and idempotent, so any of the three is safe to repeat.
     *
     * Soft in the same sense as [configureGuestPath]: the userspace is fully usable without
     * the wrappers (the shims are the *extra* tools' entry points, not the system's), so a
     * rootfs that refuses the write is a warning, not a failed install.
     */
    private suspend fun repairShebangShims(warnings: MutableList<String>) {
        try {
            val binDir = File(rootfs, "usr/local/bin")
            binDir.mkdirs()
            val scriptFile = File(binDir, "eclipse-fix-shebangs")
            writeAtomically(scriptFile, SHEBANG_REPAIR_SCRIPT)
            scriptFile.setExecutable(true, false)
            val aptDir = File(rootfs, "etc/apt/apt.conf.d")
            aptDir.mkdirs()
            writeAtomically(File(aptDir, "60eclipse-post-invoke"), APT_POST_INVOKE_CONF)
        } catch (t: Throwable) {
            warnings += "shebang shim repair not installed: ${t.message ?: t.javaClass.simpleName}"
            return
        }
        val result = runSetupCommand("sh /usr/local/bin/eclipse-fix-shebangs", SHEBANG_REPAIR_TIMEOUT_MS)
        if (result == null || result.exitCode != 0) {
            warnings += "shebang shim repair did not run cleanly" +
                (
                    failureTail(result?.outputText(), lines = 1)
                        ?.let { ": $it" } ?: ": the pass timed out"
                )
        }
    }

    /**
     * Sets `ENV_PATH` and `ENV_SUPATH` in `/etc/login.defs`, which is what util-linux' `su -` reads
     * its shell's PATH from — the one entry point that does not consult `/etc/environment` at all,
     * since a login shell resets the environment it was handed.
     *
     * The rest of the file is preserved line for line: login.defs is a settings file the
     * distribution ships and the user may have edited, and this rewrites exactly the two keys it
     * owns. A rootfs with no login.defs gets one carrying only these two — the file is parsed as a
     * set of overrides, so a document that names two settings leaves every other at its
     * compiled-in default.
     */
    private fun rewriteLoginDefs(file: File) {
        val kept =
            if (file.isFile) {
                file.readLines().filterNot { line ->
                    // The key is the first whitespace-delimited token, not what precedes an `=`: this
                    // file spells a setting `ENV_PATH PATH=/usr/bin`, with the value's own `=` inside
                    // it, so splitting on `=` reads the key as "ENV_PATH PATH" and keeps the old line -
                    // which is the setting this method exists to replace, left in place beside its
                    // replacement. Whatever login and su read first is then the distro's short PATH.
                    val key = line.trim().takeWhile { !it.isWhitespace() }
                    key == "ENV_PATH" || key == "ENV_SUPATH"
                }
            } else {
                emptyList()
            }
        writeAtomically(
            file,
            (kept + "ENV_PATH PATH=$LINUX_PATH" + "ENV_SUPATH PATH=$LINUX_PATH").joinToString("\n") + "\n",
        )
    }

    // ------------------------------------------------------------------ command helpers

    /**
     * The environment for scripted root commands: the runtime's clean base plus the knobs apt
     * tooling needs to never stop and ask a question no pty user is there to answer, and two
     * deliberate adjustments of its own —
     *
     *  - `PATH` gains `$HOME/.local/bin` (first, where a login shell would put it), because
     *    `pip install --user` and friends land there and nothing found them;
     *  - `LC_ALL=C` pins apt's message text to English, which the failure classifier's regexes
     *    read. A locale-dependent "E:" line would classify as nothing; this pin makes the text a
     *    contract.
     */
    private fun setupEnv(): List<String> =
        runtime
            .baseEnv()
            .map { entry ->
                if (entry.startsWith("PATH=")) {
                    "PATH=$HOME_DIR/.local/bin:${entry.removePrefix("PATH=")}"
                } else {
                    entry
                }
            } + listOf("LC_ALL=C", "DEBIAN_FRONTEND=noninteractive")

    /**
     * Runs one scripted pipeline command — a setup or repair step — through the runtime's argv
     * (which carries `-0` like every other proot run) with [setupEnv]: apt's knobs, a pinned
     * locale, and `$HOME/.local/bin` on PATH.
     *
     * The session-shaped counterpart is [runSessionCommand], which exists so the health probe
     * answers for the path the user meets rather than the one this pipeline uses.
     */
    private suspend fun runSetupCommand(
        command: String,
        timeoutMs: Long,
        onOutput: ((ByteArray) -> Unit)? = null,
    ): ProotCommandResult? =
        try {
            runtime.runCommand(runtime.commandArgv(command), env = setupEnv(), timeoutMs = timeoutMs, onOutput = onOutput)
        } catch (e: IOException) {
            // Cross-fork contract: the runtime layer refuses to spawn with its own worded message
            // ("runtime storage not ready: …"); the taxonomy maps it so the user reads one verdict.
            throw UserspaceFailure.fromMessage(e.message ?: "", e) ?: e
        }

    /**
     * Runs a command through the *session* argv and environment — the exact pair a terminal tab is
     * spawned with — because [healthProbe] must prove the path the user meets works, not the one
     * the setup pipeline uses. Since sessions are fake root too (see [ProotRuntime]), the only
     * difference left is the environment: this one is the clean [ProotRuntime.baseEnv], not the
     * apt-tuned one [setupEnv] builds.
     */
    private suspend fun runSessionCommand(
        command: String,
        timeoutMs: Long,
    ): ProotCommandResult? = runtime.runCommand(runtime.sessionArgv(command), env = runtime.baseEnv(), timeoutMs = timeoutMs)

    /**
     * A vendor's installer as the one command the guest runs: fetch it whole, then — only if every
     * byte arrived — run it.
     *
     * `curl -fsSL <url> | bash` is the shape the vendors document, and it reports *success* when the
     * download does not arrive. A pipeline's status is its last command's, so a curl that 404'd (exit
     * 22) or could not resolve the name (exit 6) leaves `bash` reading an empty stdin and exiting 0, and
     * a dead host becomes indistinguishable from a finished install at the only place the pipeline
     * looks. `set -o pipefail` repairs that and still is not the shape used here, because it leaves the
     * other half of the fault in place: a connection that drops mid-body hands `bash` a *truncated
     * script to start executing* while curl's exit status is not yet known. `&&` is the whole
     * difference — the script runs only after curl has read every byte and exited 0 — and it costs one
     * path in the guest's own /tmp, which [prepareWorkspace] creates and the next attempt truncates.
     *
     * `bash`, named, not `sh`: these scripts use `=~` and `BASH_REMATCH`, and Ubuntu's `/bin/sh` is
     * dash. No `set -o pipefail` belongs here either — there is no pipeline left to guard.
     */
    private fun vendorInstallCommand(url: String): String = "curl -fsSL $url -o $VENDOR_INSTALL_SCRIPT && bash $VENDOR_INSTALL_SCRIPT"

    /**
     * Whether the command an installer claims to have left behind is one a login shell can actually
     * find — asked through [runSessionCommand], so the answer is the one a terminal gives rather than
     * the one this pipeline's own apt-tuned environment would.
     *
     * The marker rather than the exit status, following [LOGIN_PROBE_COMMAND]: `command -v` prints a
     * path when it succeeds, and a probe that read its output would be parsing a path it does not care
     * about. Absence is not an echo, so a shell that cannot find the command reports it by staying
     * silent and the caller reads that as the negative it is.
     */
    private suspend fun vendorCommandIsRunnable(command: String): Boolean {
        val result = runSessionCommand(vendorProbeCommand(command), VENDOR_PROBE_TIMEOUT_MS)
        return result != null &&
            result.exitCode == 0 &&
            result.outputText().contains(VENDOR_ON_PATH_MARKER)
    }

    private fun vendorProbeCommand(command: String): String = "command -v $command >/dev/null 2>&1 && echo $VENDOR_ON_PATH_MARKER"

    /**
     * Records the tail of the proot fork's blocked-syscall log ([ProotRuntime] points
     * `PROOT_SIGSYS_LOG` at it) as one diagnostic event, after a failed proot command. One line
     * per trapped syscall the fork could not downgrade — the difference between "apt failed with
     * ENOSYS" and "syscall 82 (rename) was trapped and unmapped". No event when the log is
     * missing or empty: most failures have no SIGSYS in them, and silence is not evidence.
     *
     * The fork also writes its *decisions* here, not only its traps: patch 0003 logs every link
     * it emulated and why, which is the one record of the platform refusing a hard link in app
     * data that no amount of guest-side output can carry.
     */
    private fun recordSigsysTail(when_: String) {
        val tail = runtime.sigsysLogTail()
        if (tail.isEmpty()) return
        diagnostics.record(
            UserspaceDiagnosticCategory.PROOT,
            "blocked-syscall log",
            detail = "$when_: " + tail.joinToString(" | "),
        )
    }

    /**
     * dpkg's database as the host filesystem holds it, in one line: the two files the status
     * backup rotates between, and how many update records are still pending. A non-empty
     * `updates/` is the exact state that makes every later apt run print "dpkg was interrupted,
     * you must manually run 'dpkg --configure -a'" and exit 100 — read here from the host side,
     * where it costs one directory listing and needs no working guest at all, which matters when
     * the failure under investigation is proot failing to write that directory.
     *
     * `status-old` is recorded with its size and not only its presence: the app-level fix for
     * Android's refusal of hard links recreates the backup as a copy, and a copy is what a
     * healthy install looks like here.
     */
    private fun dpkgDatabaseSummary(): String {
        val dpkgDir = File(rootfs, "var/lib/dpkg")

        fun describe(name: String): String {
            val file = File(dpkgDir, name)
            return if (file.isFile) "$name=${file.length()}B" else "$name=absent"
        }
        val pending = File(dpkgDir, "updates").listFiles()?.count { it.isFile } ?: 0
        val stuck = dpkgStuckPackages()
        return listOf(
            describe("status"),
            describe("status-old"),
            "updates=$pending pending record(s)",
            // The package names, not just the counts: a half-configured package is the thing every
            // later apt command dies on, and its name is the one fact that tells a reader where to
            // look — dpkg's database says it outright, so nothing has to be inferred from apt's
            // output. E2E run 35058820878 named the state ("status=169537B, updates=0") and not the
            // package, which left "which package, and therefore which script" unanswerable.
            if (stuck.isEmpty()) "no half-configured package" else "half-configured=" + stuck.joinToString(","),
        ).joinToString(", ")
    }

    /**
     * The packages dpkg is stuck on, read from its own database: a package whose `Status:` ends in
     * `half-configured` (its maintainer script failed, so the package is unpacked but not set up)
     * or `half-installed` (an unpack that was interrupted).
     *
     * The status file is plain text and each entry is a paragraph starting with `Package:`, so this
     * is a scan rather than a parser — bounded by [limit], and tolerant of a file that is missing or
     * being rewritten underneath it (a failure here yields no names, never an exception: this runs
     * while reporting another failure, and a diagnostic that could throw would replace the evidence
     * with itself).
     */
    private fun dpkgStuckPackages(limit: Int = 3): List<String> {
        val status = File(rootfs, "var/lib/dpkg/status")
        if (!status.isFile) return emptyList()
        val stuck = mutableListOf<String>()
        var current: String? = null
        runCatching {
            status.bufferedReader().use { reader ->
                reader.lineSequence().forEach { line ->
                    when {
                        line.startsWith("Package: ") -> current = line.removePrefix("Package: ").trim()
                        line.startsWith("Status: ") && stuck.size < limit -> {
                            val state = line.removePrefix("Status: ").trim()
                            val half = state.substringAfterLast(' ')
                            if (half == "half-configured" || half == "half-installed") {
                                // The state the database is in is the field's own name
                                // (half-configured), so it is not repeated per package; a
                                // half-*installed* one is marked, because it is a different fault
                                // (an unpack that was interrupted, not a script that refused).
                                stuck += (current ?: "?") +
                                    if (half == "half-installed") " (half-installed)" else ""
                            }
                        }
                    }
                }
            }
        }
        return stuck
    }

    /**
     * The userspace volume's free space in one word for a diagnostic: MB, or "unknown" when the
     * platform will not say — 0 is the runtime's "no answer" contract and never means "no space",
     * and a reading of "free=0MB" in an export would read as the opposite of what it is.
     */
    private fun freeSpaceReading(): String {
        val free = runtime.freeBytes()
        return if (free > 0L) "${free / MIB}MB" else "unknown"
    }

    /**
     * Wraps [ProotRuntime.runCommand]'s chunk callback into "the newest line of output", which is
     * the granularity the install screen can use. A chunk boundary can split a line; the half-line
     * then shows for one chunk and is replaced by its completion — acceptable for progress text,
     * where the alternative (buffering until a newline) would hide the very movement it exists to
     * show.
     */
    private fun lineTracker(onProgress: (String) -> Unit): (ByteArray) -> Unit =
        { chunk ->
            String(chunk, Charsets.UTF_8)
                .lineSequence()
                .lastOrNull { it.isNotBlank() }
                ?.let(onProgress)
        }

    private fun writeSourcesList(baseUri: String) {
        writeAtomically(File(rootfs, "etc/apt/sources.list"), sourcesListFor(baseUri))
    }

    /**
     * The full apt-update ladder for this manager's distro, in rung order: the primary archive
     * (this manager's [archiveBaseUrl]), the primary again with IPv4 forced, then the fetched mirrors
     * and this manager's [builtinMirrors]. Mirrors the free [aptUpdateCandidates] function but
     * routes the archive and the built-in fallbacks through the overridable members so a
     * Debian-family distro (whose archive is `deb.debian.org` and whose built-in mirror list is
     * empty) gets a ladder of its own rather than the Ubuntu-specific one the free function hardcodes.
     *
     * Rungs are deduplicated against the primary after trimming trailing slashes, the same way the
     * free function does, so a mirror that differs from an earlier rung only by its slash is one
     * rung, not two.
     */
    private fun ladderCandidates(fetchedMirrors: List<String>): List<AptUpdateAttempt> {
        val primary = archiveBaseUrl(distro).trimEnd('/')
        val fallbacks =
            (fetchedMirrors + builtinMirrors(distro))
                .distinctBy { it.trimEnd('/') }
                .filter { it.trimEnd('/') != primary }
        return listOf(
            AptUpdateAttempt(archiveBaseUrl(distro), forceIpv4 = false),
            AptUpdateAttempt(archiveBaseUrl(distro), forceIpv4 = true),
        ) + fallbacks.map { AptUpdateAttempt(it, forceIpv4 = false) }
    }

    /** The fallback rungs — what joins the ladder once both primary rungs have failed. */
    private fun ladderFallbacks(fetchedMirrors: List<String>): List<AptUpdateAttempt> = ladderCandidates(fetchedMirrors).drop(PRIMARY_RUNGS)

    /**
     * The always-current official mirror feed, fetched once [aptUpdate] has exhausted the primary
     * archive, over HTTPS: this fetch runs on the Android side, through the platform's own trust
     * store, so the "guest apt has no CA store" argument for plain-HTTP mirrors does not apply to
     * it — and since targetSdk 28 the platform denies cleartext by default, which silently turned
     * the old http feed into a dead rung. A `file:` URL is served from disk, so tests inject a
     * feed without touching the network.
     *
     * Any failure reads as an empty list with a recorded outcome — the built-in fallbacks still
     * run, so the feed is never a new single point of failure, and the exhaustion message can say
     * whether the feed was unreachable or simply named nothing usable.
     */
    private suspend fun fetchMirrorList(): List<String> =
        withContext(Dispatchers.IO) {
            val outcome = runCatching { fetchFeedBody() }
            val body = outcome.getOrNull()
            val mirrors = body?.let { parseMirrorList(it, archiveBaseUrl(distro)) } ?: emptyList()
            mirrorFeedStatus =
                when {
                    // Not "unreachable": the endpoint answered, its answer just cannot be trusted to be a
                    // mirror list — a misrired or hostile response serving an unbounded body.
                    outcome.exceptionOrNull() is MirrorFeedTooLarge -> "too large (over ${MIRROR_FEED_MAX_BYTES / 1024} KiB)"
                    outcome.isFailure ->
                        "unreachable" +
                            outcome
                                .exceptionOrNull()
                                ?.let { " (${(it.message ?: it.javaClass.simpleName).take(100)})" }
                    mirrors.isEmpty() -> "fetched, but it named no usable mirror"
                    else -> "ok, ${mirrors.size} mirrors"
                }
            diagnostics.record(
                UserspaceDiagnosticCategory.APT,
                "mirror feed",
                detail = "$mirrorListUrl -> $mirrorFeedStatus",
            )
            mirrors
        }

    private fun fetchFeedBody(): String {
        if (mirrorListUrl.startsWith("file:")) {
            return File(URI(mirrorListUrl).path).inputStream().use { readBodyBounded(it) }
        }
        val connection = URL(mirrorListUrl).openConnection() as HttpURLConnection
        connection.connectTimeout = MIRROR_FETCH_TIMEOUT_MS
        connection.readTimeout = MIRROR_FETCH_TIMEOUT_MS
        return try {
            val code = connection.responseCode
            check(code in 200..299) { "HTTP $code" }
            // Fail before reading a byte when the server names an oversized length; the streaming
            // bound below is the backstop for the chunked/no-length case.
            connection.contentLengthLong
                .takeIf { it > MIRROR_FEED_MAX_BYTES }
                ?.let { throw MirrorFeedTooLarge() }
            connection.inputStream.use { readBodyBounded(it) }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Reads at most [MIRROR_FEED_MAX_BYTES]: the feed is a list of plain-text URLs — a few KiB —
     * and anything past that is not a mirror list, so it is refused rather than held in memory.
     */
    private fun readBodyBounded(input: InputStream): String {
        val buffer = ByteArray(16 * 1024)
        val body = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MIRROR_FEED_MAX_BYTES) throw MirrorFeedTooLarge()
            body.write(buffer, 0, read)
        }
        return body.toString(Charsets.UTF_8.name())
    }

    /**
     * The host [verifyResolution] resolves inside proot, to confirm DNS works before any archive is
     * fetched. Derived from [archiveBaseUrl] so a Debian-family distro resolves its own archive host
     * (`deb.debian.org`, `packages.deepin.com`, `archive.trisquel.info`) rather than Ubuntu's
     * `archive.ubuntu.com`/`ports.ubuntu.com` — a Debian install whose DNS check probes
     * `ports.ubuntu.com` would pass while resolving nothing the install actually needs.
     */
    private val networkHost: String
        get() =
            runCatching { URI(archiveBaseUrl(distro)).host }.getOrNull()
                ?: if (distro.ubuntuArch == "amd64") "archive.ubuntu.com" else "ports.ubuntu.com"

    companion object {
        private const val ACCOUNT_NAME = "ubuntu"

        /**
         * What `whoami` has to answer inside a session: the identity proot's `-0` gives it, and the
         * one `dpkg` insists on before it will unpack anything. Anything else here means the
         * session is not fake root, and `apt install` / `su` are broken for the user.
         */
        private const val ROOT_ACCOUNT = "root"
        private const val HOME_DIR = "/home/ubuntu"

        /**
         * The user's persisted projects, inside their home, as a path *relative to the rootfs* — the
         * form every other path in this file takes. Named once because two places ask about it for
         * different reasons: [prepareWorkspace] creates it and [isConfigured] reads it as one of the
         * three marks that setup finished.
         */
        private const val WORKSPACE_DIR = "home/ubuntu/workspace"
        private const val PASSWD_PREFIX = "ubuntu:"

        /**
         * The two step names a [UserspaceFailure.StepTimedOut] can carry, worded exactly as the
         * other sentences about these steps word them — the generic failure below names the same
         * "Installing base packages", and the offline gate and the diagnostics both say "updating
         * package lists". One spelling per step, so a user comparing two reports of the same failure
         * is not left wondering whether they are the same failure.
         */
        private const val UPDATE_PACKAGES_STEP = "Updating package lists"
        private const val INSTALL_BASE_PACKAGES_STEP = "Installing base packages"

        /**
         * The PATH the guest is given everywhere the app can arrange it: the same value
         * [ProotRuntime.baseEnv] hands proot, written into the files the *guest's* own entry points
         * read it from.
         *
         * It is not a taste in directories: `/sbin` and `/usr/sbin` are where `ldconfig` and the
         * init-script helpers live, and a PATH without them is what makes `dpkg` stop with
         * `'rm' not found in PATH or not executable` and the note that follows it. `/usr/local/sbin`
         * is first for the same reason a real Ubuntu box puts it there — locally installed
         * administrative tools win over the distribution's.
         *
         * Internal rather than private because it is a contract two places have to agree on: what
         * the app hands proot ([ProotRuntime.baseEnv]) and what it writes into the guest's own
         * files. A test names it to assert both halves say the same thing.
         */
        internal const val LINUX_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

        /**
         * The login-shell fragment [configureGuestPath] installs as `/etc/profile.d/00-eclipse-path.sh`.
         *
         * A loop rather than an assignment, and that is the whole point of the file: a user who has
         * built their own PATH keeps its order, its extras and its `~/.local/bin`, and this only
         * appends the directories that are missing. An outright `PATH=…` here would silently undo
         * their profile every time they opened a terminal, which is a worse bug than the one it
         * fixes. The `case` guard makes re-sourcing idempotent, so nested login shells do not
         * accumulate duplicates.
         */
        private val PROFILE_PATH_SCRIPT =
            listOf(
                "# Written by Eclipse: keep the directories dpkg and apt require on PATH.",
                "#",
                "# A login shell rebuilds PATH from files the app never wrote, and a PATH without",
                "# /usr/sbin or /sbin is what makes dpkg stop with \"'rm' not found in PATH or not",
                "# executable\" the moment a maintainer script runs. Only the missing directories are",
                "# appended, so a PATH arranged by hand keeps its order.",
                "#",
                "# The home-relative entries are what a \"it installed, why is the command not",
                "# found\" session is missing: an installer that drops a binary under ~/.local/bin or",
                "# ~/.opencode/bin publishes it by editing ~/.profile — which this rootfs does not",
                "# ship for /home/ubuntu, and which a fake-root session with HOME pinned there",
                "# would never read. Existing-only and existence-guarded, so they are appended",
                "# exactly when there is something in them to find.",
                "for dir in " +
                    (
                        LINUX_PATH.split(":") +
                            listOf(
                                "\$HOME/.local/bin",
                                "\$HOME/.opencode/bin",
                                "\$HOME/.cargo/bin",
                                "\$HOME/.deno/bin",
                            )
                    ).joinToString(" ") + "; do",
                "  [ -d \"\$dir\" ] || continue",
                "  case \":\$PATH:\" in",
                "    *\":\$dir:\"*) ;;",
                "    *) PATH=\"\$PATH:\$dir\" ;;",
                "  esac",
                "done",
                "export PATH",
            ).joinToString("\n") + "\n"

        /**
         * The shebang-shim repair the app installs as `/usr/local/bin/eclipse-fix-shebangs`.
         *
         * Under this app's proot, a `#!/usr/bin/env <interp>` script in /usr/bin cannot be
         * executed: the loader patch names the exec alias after the *script* while the binary it
         * actually runs is the *interpreter* — and 26.04's interpreter for the env shebang is the
         * uutils coreutils multi-call binary, which dispatches on the name it was executed under,
         * so it sees "npm" where it expected "env" and dies with `coreutils: unknown program`.
         * Every `npm install -g` shim is this bug wearing a different name.
         *
         * The repair does not touch the package's own files — dpkg owns /usr/bin, and a wrapper
         * there would be clobbered by the next upgrade anyway. It writes /usr/local/bin wrappers
         * that `exec` the resolved interpreter directly, which skips the broken shebang
         * expansion entirely; /usr/local/bin precedes /usr/bin on every PATH this app sets, which
         * is exactly why the same wrapper built by hand in the field worked. Wrappers carry a
         * marker line, are never written over a file that does not carry it, and are removed
         * when the /usr/bin entry they wrap is gone.
         */
        private val SHEBANG_REPAIR_SCRIPT =
            listOf(
                "#!/bin/sh",
                "# eclipse-fix-shebangs — written by Eclipse. Idempotent; safe to re-run.",
                "# Wraps executables whose \"#!/usr/bin/env <interp>\" shebang cannot run",
                "# under this proot, by exec-ing the interpreter directly.",
                "# /usr/bin entries get a wrapper in /usr/local/bin named after the command;",
                "# entries in the home bin directories (pip --user, npm prefixes, vendor",
                "# installers) get a sibling <name>.shim wrapper beside them, because",
                "# /usr/local/bin is a system dir and a user's per-user commands are not",
                "# system commands - the wrapper has to live where the PATH entry that",
                "# already finds the script also finds the wrapper.",
                "MARKER=\"# eclipse-shebang-shim\"",
                "DEST=/usr/local/bin",
                "mkdir -p \"\$DEST\" 2>/dev/null || exit 0",
                "",
                "make_wrapper() {",
                "    name=\$1; interp=\$2; target=\$3",
                "    [ -n \"\$interp\" ] || return 0",
                "    f=\"\$DEST/\$name\"",
                "    # Never clobber a file this app did not write.",
                "    if [ -e \"\$f\" ] && ! head -n 1 \"\$f\" 2>/dev/null | grep -q \"^\$MARKER\"; then",
                "        return 0",
                "    fi",
                "    printf '%s\\n#!/bin/sh\\nexec %s %s \"\$@\"\\n' \"\$MARKER\" \"\$interp\" \"\$target\" > \"\$f\" \\",
                "        && chmod 0755 \"\$f\"",
                "}",
                "",
                "# The same wrapper for a script outside /usr/bin: a sibling file beside the",
                "# script itself, named <name> again but under this app's marker, so PATH -",
                "# which already has the script's directory on it - finds the wrapper first",
                "# only if the directory's own order says so. The wrapper execs the",
                "# interpreter on the script's own full path.",
                "make_sibling_shim() {",
                "    script=\$1; interp=\$2",
                "    [ -n \"\$interp\" ] || return 0",
                "    [ -f \"\$script\" ] || return 0",
                "    dir=\${script%/*}",
                "    name=\${script##*/}",
                "    f=\"\$dir/\$name.shim\"",
                "    if [ -e \"\$f\" ] && ! head -n 1 \"\$f\" 2>/dev/null | grep -q \"^\$MARKER\"; then",
                "        return 0",
                "    fi",
                "    printf '%s\\n#!/bin/sh\\nexec %s %s \"\$@\"\\n' \"\$MARKER\" \"\$interp\" \"\$script\" > \"\$f\" \\",
                "        && chmod 0755 \"\$f\"",
                "}",
                "",
                "interp_for() {",
                "    case \"\$1\" in",
                "        '#!/usr/bin/env node'*)    command -v node || true ;;",
                "        '#!/usr/bin/env nodejs'*)  command -v nodejs || true ;;",
                "        '#!/usr/bin/env python3'*) command -v python3 || true ;;",
                "        '#!/usr/bin/env python'*)  command -v python || true ;;",
                "        '#!/usr/bin/env bash'*)    command -v bash || true ;;",
                "        '#!/usr/bin/env perl'*)    command -v perl || true ;;",
                "        '#!/usr/bin/env ruby'*)    command -v ruby || true ;;",
                "        *) '' ;;",
                "    esac",
                "}",
                "",
                "for f in /usr/bin/*; do",
                "    [ -f \"\$f\" ] || continue",
                "    name=\${f##*/}",
                "    first=\$(head -n 1 \"\$f\" 2>/dev/null) || continue",
                "    interp=\$(interp_for \"\$first\")",
                "    [ -n \"\$interp\" ] && make_wrapper \"\$name\" \"\$interp\" \"/usr/bin/\$name\"",
                "done",
                "",
                "# The home bin directories the PATH script already carries: every script",
                "# with an env-shebang there gets a sibling shim, so a pip --user or vendor",
                "# install is callable by name in the same terminal that has the directory",
                "# on PATH. \$HOME is the session's own - the login shell reads this through",
                "# runSessionCommand, whose HOME is the user the app runs as.",
                "for dir in \"\$HOME/.local/bin\" \"\$HOME/.opencode/bin\" \"\$HOME/.cargo/bin\" \"\$HOME/.deno/bin\" \"/usr/local/bin\"; do",
                "    [ -d \"\$dir\" ] || continue",
                "    for f in \"\$dir\"/*; do",
                "        [ -f \"\$f\" ] || continue",
                "        case \"\$f\" in *.shim) continue ;; esac",
                "        first=\$(head -n 1 \"\$f\" 2>/dev/null) || continue",
                "        interp=\$(interp_for \"\$first\")",
                "        [ -n \"\$interp\" ] && make_sibling_shim \"\$f\" \"\$interp\"",
                "    done",
                "done",
                "",
                "# Drop wrappers whose /usr/bin entry is gone — the package was removed.",
                "for f in \"\$DEST\"/*; do",
                "    [ -f \"\$f\" ] || continue",
                "    head -n 1 \"\$f\" 2>/dev/null | grep -q \"^\$MARKER\" || continue",
                "    name=\${f##*/}",
                "    [ -e \"/usr/bin/\$name\" ] || rm -f \"\$f\"",
                "done",
                "",
                "# Drop sibling shims whose script is gone — the tool was uninstalled.",
                "for dir in \"\$HOME/.local/bin\" \"\$HOME/.opencode/bin\" \"\$HOME/.cargo/bin\" \"\$HOME/.deno/bin\" \"/usr/local/bin\"; do",
                "    [ -d \"\$dir\" ] || continue",
                "    for f in \"\$dir\"/*.shim; do",
                "        [ -f \"\$f\" ] || continue",
                "        script=\${f%.shim}",
                "        [ -e \"\$script\" ] || rm -f \"\$f\"",
                "    done",
                "done",
                "",
                "# Refresh the linker cache so /usr/local/lib is live in ld.so.cache.",
                "[ -x /usr/sbin/ldconfig ] && /usr/sbin/ldconfig 2>/dev/null",
                "exit 0",
            ).joinToString("\n") + "\n"

        /** The apt hook that re-runs the shebang repair after every dpkg transaction. */
        private const val APT_POST_INVOKE_CONF =
            "DPkg::Post-Invoke { \"sh /usr/local/bin/eclipse-fix-shebangs || true\"; };\n"

        /**
         * The programs `dpkg` and the repair path need to exist *before* either can run: the shell
         * a maintainer script is executed with, the four coreutils `dpkg` itself shells out to
         * (`rm`, `tar`, `env`, and the findutils trio), the package manager and its database, and
         * `ldconfig`, whose home is `/sbin` — the directory the reported note is about.
         *
         * Every entry is a canonical usrmerge path, because that is the spelling the pinned archive
         * carries: `/bin` and `/sbin` are symlinks into `usr/`, so the file a repair has to put back
         * for `/bin/sh` really lives at `usr/bin/sh`. Checking the canonical path therefore checks
         * the same file while naming the entry that can actually restore it.
         *
         * Deliberately short. A program this list does not name is one no repair will try to
         * restore, so an entry that the pinned image does not carry would be a re-download on every
         * pass for a file that was never going to appear — the list is the floor both `dpkg` and the
         * probe stand on, not an inventory of a base system.
         *
         * Internal so the tests can build a rootfs that has them: the check is a *check*, and a
         * fixture that does not carry the programs a real install put there would raise its warning
         * on every test that runs setup.
         */
        internal val ESSENTIAL_PROGRAMS =
            listOf(
                "/usr/bin/sh",
                "/usr/bin/dash",
                "/usr/bin/bash",
                "/usr/bin/rm",
                "/usr/bin/tar",
                "/usr/bin/env",
                "/usr/bin/find",
                "/usr/bin/sed",
                "/usr/bin/grep",
                "/usr/bin/xargs",
                "/usr/bin/dpkg",
                "/usr/bin/apt-get",
                "/usr/bin/apt",
                "/usr/sbin/ldconfig",
            )

        /**
         * The markers [LOGIN_PROBE_COMMAND] prints, one line each, so the probe's answer is read
         * back field by field rather than by position in the output.
         */
        private const val PROBE_UID_PREFIX = "eclipse-uid="
        private const val PROBE_PATH_PREFIX = "eclipse-path="
        private const val PROBE_MISSING_PREFIX = "eclipse-missing="

        /** The programs [healthProbe] asks a login shell to find, by name: `command -v`. */
        private val LOGIN_PROBE_PROGRAMS = listOf("sh", "rm", "tar", "dpkg", "apt-get", "ldconfig")

        /**
         * What [healthProbe] runs to answer for the *login* path rather than for the app's own.
         *
         * No nested shell: the session argv is already `bash --login -c <command>`
         * ([ProotRuntime.commandArgv]), so this text executes *inside* a login shell and `$PATH` here
         * is the one `/etc/profile` and `/etc/environment` produced — which is exactly the value
         * [configureGuestPath] exists to fix, and the one a user's own terminal shows them.
         *
         * A missing program is echoed rather than allowed to fail the command, so one probe reports
         * every absence at once instead of stopping at the first.
         */
        private val LOGIN_PROBE_COMMAND =
            "echo $PROBE_UID_PREFIX\$(id -u); echo $PROBE_PATH_PREFIX\$PATH; " +
                "for p in ${LOGIN_PROBE_PROGRAMS.joinToString(" ")}; do " +
                "command -v \$p >/dev/null 2>&1 || echo $PROBE_MISSING_PREFIX\$p; done"

        /**
         * Fallback resolvers, used when the wiring layer does not supply the device's live ones.
         * Public anycast DNS is the honest default: the app has no better universal answer, and
         * these two are the most widely operated.
         */
        val DEFAULT_DNS_SERVERS = listOf("1.1.1.1", "8.8.8.8")

        /**
         * Ubuntu's official mirror list, generated fresh per request and sorted for the asking
         * IP's region. This — not a hardcoded list — is what keeps the fallback mirrors current.
         * HTTPS because the fetch runs on the Android side through the platform trust store; the
         * guest apt's lack of a CA store constrains the *entries* (see [parseMirrorList]), not
         * the feed.
         */
        const val DEFAULT_MIRROR_LIST_URL = "https://mirrors.ubuntu.com/mirrors.txt"

        /**
         * The base packages the install adds: a shell and its completions, the package manager and
         * the tool that makes it talk, TLS roots, curl/wget, git, sudo, an SSH client, and the four
         * things every "install something" recipe on the internet assumes are already there — an
         * archive pair, a process viewer and cron.
         *
         * Every one of them comes from the pinned Ubuntu archive and nothing else, so no step of a
         * setup has a third-party registry to survive. What is deliberately *not* here is the real
         * weight — Python, Node.js, a compiler, an editor — because that is a curated toolchain,
         * and putting it in the install path makes a `deb.nodesource.com` outage decide whether
         * "Ubuntu" installed at all. The list below is the floor a user can build anything on, one
         * `apt-get install` away, on their own terms; it is not a toolchain.
         *
         * `cron` is the one entry here that is inert on its own: this userspace has no init, so
         * nothing starts `cron` at boot and a crontab will not fire by itself. It is installed
         * because scripts written for a real Ubuntu box shell out to it, and because a user who
         * wants it running can start the daemon by hand — not because the install makes it run.
         */
        private val BASE_PACKAGES =
            listOf(
                "apt-utils",
                "bash-completion",
                "ca-certificates",
                "cron",
                "curl",
                // The one binary every "what is this file" instinct reaches for, and the first
                // missing-command surprise a bare base image hands a user who types it.
                "file",
                "git",
                "htop",
                "openssh-client",
                "sudo",
                "unzip",
                "wget",
                "zip",
            )

        /**
         * How many lines of a failed command's output [dpkgFailureReason] keeps — see its doc.
         *
         * Three, not two, because a failing maintainer script's own diagnosis is not one line.
         * shadow(1) reports a lock it could not take in two, and the second is the one that reads
         * as the cause while the first is the one that says which lock and whose:
         *
         *     groupadd: /etc/group.2500379: lock file already used
         *     groupadd: cannot lock /etc/group; try again later.
         *
         * With two kept, the pair lost its first line and the report read as a bare failure to
         * lock — the PID and the file named in the evidence were the ones dropped. The verdict dpkg
         * appends is the third.
         */
        internal const val FAILURE_REASON_LINES = 3

        /** How dpkg opens its verdict on a package it could not configure. */
        internal const val DPKG_VERDICT_PREFIX = "dpkg: error"

        /**
         * What dpkg says on the line under its verdict when the failure was the package's own
         * script rather than, say, an unpack or a dependency. This is the marker [dpkgFailureReason]
         * picks its verdict by: a script that failed is the cause, and every verdict after it —
         * "dependency problems prevent configuration of …" — is a package reporting the damage.
         */
        internal val SCRIPT_FAILURE_MARKERS =
            listOf(
                "post-installation script",
                "pre-installation script",
                "pre-removal script",
                "post-removal script",
                "maintainer script",
                "subprocess returned error exit status",
            )

        /**
         * The lines apt and dpkg emit around a failure without being it: their own progress
         * reports. Filtered out of [dpkgFailureReason]'s window so that the lines it keeps are the
         * failing script's own output and dpkg's verdict, which are the only ones that diagnose.
         */
        internal val FAILURE_REASON_NOISE =
            listOf(
                "Setting up ",
                "Preparing to unpack ",
                "Unpacking ",
                "Selecting previously unselected",
                "Processing triggers for ",
                "Reading database",
                "Reading package lists",
                "Building dependency tree",
                "Reading state information",
                "Get:",
                "Ign:",
                "Hit:",
                "Fetched ",
                "update-alternatives: using",
                "update-alternatives: warning",
            )

        private const val PROBE_MARKER = "eclipse-probe-ok"

        /** What the runtime smoke step echoes back; anything else — or nothing — is a launch failure. */
        private const val RUNTIME_SMOKE_MARKER = "eclipse-runtime-ok"

        /** The dpkg repair prologue, verbatim: configure half-installed packages, then fix broken deps. */
        private const val DPKG_REPAIR_COMMAND = "dpkg --configure -a && apt-get -y -f install"

        /** This manager's own sidecar for the last mirror that won a rung. */
        private const val LAST_GOOD_MIRROR_FILE = "last-good-mirror"

        private const val PROBE_TIMEOUT_MS = 2 * 60_000L
        private const val NETWORK_TIMEOUT_MS = 60_000L
        private const val APT_TIMEOUT_MS = 5 * 60_000L

        /** The in-proot resolution check: short, because a wedged resolver is a wedged resolver. */
        private const val RESOLUTION_TIMEOUT_MS = 15_000L

        /** The runtime smoke command must answer quickly or the runtime is not answering at all. */
        private const val RUNTIME_SMOKE_TIMEOUT_MS = 15_000L

        /**
         * One apt-update rung. Shorter than the step used to wait on a single archive, because a
         * rung that cannot finish in ten minutes is a network fact, and the ladder's whole point
         * is that there is another rung to try.
         */
        internal const val APT_UPDATE_ATTEMPT_TIMEOUT_MS = 10 * 60_000L
        private const val INSTALL_TIMEOUT_MS = 45 * 60_000L

        /**
         * One npm global. The same fifteen minutes the pre-1.2 toolchain gave it, and for the same
         * reason: the package is a thin wrapper around a prebuilt binary that npm then fetches from
         * the registry, so the command is a download rather than a build — minutes on a phone
         * connection, and nothing like the base packages' forty-five.
         */
        private const val NPM_INSTALL_TIMEOUT_MS = 15 * 60_000L

        /** One pass of the shebang shim repair: an in-guest shell loop over /usr/bin, not a download. */
        private const val SHEBANG_REPAIR_TIMEOUT_MS = 2 * 60_000L

        /**
         * The whole NodeSource route in one budget: the `gnupg` install, the key, the source line,
         * a scoped `apt-get update` and the `nodejs` install. Generous for the same reason
         * [INSTALL_TIMEOUT_MS] is — a Node.js package is ~30 MB — and separate from it because a
         * route that hangs here must not eat the budget of the extras that already installed.
         */
        private const val NODESOURCE_TIMEOUT_MS = 20 * 60_000L

        /** `node --version` is a version print; a runner that needs a minute for it is not one. */
        private const val NODE_VERSION_TIMEOUT_MS = 60_000L

        /**
         * One vendor installer, whole: the script, then whatever release archive the script fetches.
         * That is [NODESOURCE_TIMEOUT_MS]'s shape — a fetch followed by real install work — rather than
         * [NPM_INSTALL_TIMEOUT_MS]'s single package, so it gets the former's budget; and it is its own
         * constant for the reason every route here is, so a script that hangs cannot eat the budget of
         * the entries after it.
         */
        private const val VENDOR_INSTALL_TIMEOUT_MS = 20 * 60_000L

        /**
         * The read-back after a vendor installer: a `command -v` either answers or it does not, so this
         * mirrors [NODE_VERSION_TIMEOUT_MS] rather than the install budgets.
         */
        private const val VENDOR_PROBE_TIMEOUT_MS = 60_000L

        /**
         * Where a vendor's installer is staged inside the guest before it runs. The guest's own /tmp,
         * which [prepareWorkspace] creates; each attempt truncates it, so a script that half-arrived
         * can never be the one the next run executes.
         */
        private const val VENDOR_INSTALL_SCRIPT = "/tmp/eclipse-vendor-install.sh"

        /** What [vendorProbeCommand] echoes when a login shell can find the command it asks about. */
        private const val VENDOR_ON_PATH_MARKER = "eclipse-vendor-on-path"

        /**
         * The Node.js major the npm tools on the install dialog document as their floor. Cline's
         * own documentation states 20 explicitly ("Node.js 20 or higher. Node.js 22 is
         * recommended"), which is also above what any Ubuntu release this app offers carries in
         * its archive — 12.22.9 on jammy, 18.19.1 on noble — so this number is the difference
         * between a checkbox that installs a tool and one that installs its runtime.
         */
        private const val MODERN_NODE_MAJOR = 20

        /**
         * `node --version` prints `v24.4.1` on a line of its own; the major is the only part this
         * needs.
         *
         * Anchored to the start of a line, which is not decoration: the command runs under
         * `bash --login`, so its output can carry the profile scripts' own lines ahead of the
         * version, and an unanchored `\d+\.\d+` would take `22.04` out of a banner that happens to
         * name the release. A major read off the wrong line is worse than no reading at all — it
         * would decide, silently, whether NodeSource is reached.
         */
        private val NODE_VERSION = Regex("""(?m)^\s*v?(\d+)\.\d+""")
        private const val NODE_VERSION_COMMAND = "node --version"

        /** NodeSource's signing key, fetched over TLS and dearmoured into [NODESOURCE_KEYRING]. */
        private const val NODESOURCE_KEY_URL = "https://deb.nodesource.com/gpgkey/nodesource.gpg.key"

        /** Where the fetched key waits before `gpg --dearmor` reads it. */
        private const val NODESOURCE_KEY_FILE = "/tmp/nodesource.gpg.key"

        /** The binary keyring apt reads the source line's `signed-by` against. */
        private const val NODESOURCE_KEYRING = "/usr/share/keyrings/nodesource.gpg"

        /** The apt source this app writes, and the one file in `sources.list.d` that is ours. */
        private const val NODESOURCE_LIST_FILE = "nodesource.list"

        /** One pinned major series; a bump is a deliberate change, not drift. */
        private const val NODESOURCE_REPO = "https://deb.nodesource.com/node_24.x"

        /** NodeSource's one suite for every distribution it supports. */
        private const val NODESOURCE_SUITE = "nodistro"

        /**
         * The scoped update that reads [NODESOURCE_LIST_FILE] and nothing else.
         *
         * Scoped for the reason every rung of [aptUpdate] is: the unscoped update belongs to the
         * ladder, which decides which archive this userspace uses. A second unscoped update here
         * would re-test every source and could fail on the archive the ladder just proved — taking
         * the Node.js install down with a failure that has nothing to do with Node.js.
         */
        private const val NODESOURCE_SCOPED_UPDATE_FLAGS =
            "-o Dir::Etc::sourcelist=/etc/apt/sources.list.d/$NODESOURCE_LIST_FILE " +
                "-o Dir::Etc::sourceparts=/dev/null -o APT::Get::List-Cleanup=0"

        /** The mirror feed must answer quickly or not participate at all. */
        // HttpURLConnection's timeouts are Int milliseconds, so the constant stays Int even though
        // every other timeout in this class is a Long.
        private const val MIRROR_FETCH_TIMEOUT_MS = 10_000

        /**
         * The feed body's hard ceiling. The real feed is a list of plain-text URLs — a few KiB —
         * so anything measured in MiB is not a mirror list (a misredirect, or a hostile endpoint),
         * and is refused rather than buffered.
         */
        private const val MIRROR_FEED_MAX_BYTES = 256 * 1024

        /**
         * The apt phase's disk budget: the base system is already on disk, so this is the
         * packages' unpacked size plus apt's own working space, as a multiple of the tarball the
         * same way the installer's gate budgets. The base packages are a few multiples of the
         * ~30 MB Base tarball in practice, and the multiple is deliberately generous now that the
         * list is twelve packages: it is this gate's job to refuse before apt is asked anything, and
         * a budget that guesses low fails as ENOSPC twenty minutes in.
         */
        private const val APT_TARBALL_MULTIPLE = 4L

        /** Headroom above the packages: apt's lists and archives under /var. */
        private const val APT_HEADROOM_BYTES = 300L * 1024 * 1024

        private const val MIB = 1024L * 1024
    }
}

/** The mirror feed answered, but its body exceeds any plausible mirror list. */
private class MirrorFeedTooLarge : IOException("mirror feed body exceeds 256 KiB")

/**
 * The lines of a failed dpkg command that say *why*, for the diagnostics ring.
 *
 * [UbuntuDistributionManager]'s failure tail answers "what was the last thing apt said", and for a
 * failed maintainer script that is the summary block — `Errors were encountered while processing: |
 * openssh-client | E: Sub-process /usr/bin/dpkg returned an error code (1)`. All of it true, none of
 * it a diagnosis: dpkg prints the failing script's own message *above* that block, then its own
 * verdict. So the reason is the verdict line (`dpkg: error processing package <pkg> (--configure):
 * …`) and the non-noise lines in front of it, which are whatever the script said before dying — the
 * sentences that name the step Android refused.
 *
 * This is the difference E2E run 35058820878 turned on: the install died 70 seconds into the base
 * packages, every later apt command then failed in one to two seconds (dpkg retries the
 * half-configured package before anything else), and the report carried only the summary block —
 * leaving "which of the postinst's steps failed" unanswerable from the evidence.
 *
 * Which verdict matters is the whole subtlety, and it is not the last one. A failed maintainer
 * script makes dpkg fail *every* package that depends on it in the same run ("dependency problems
 * prevent configuration of openssh-sftp-server: … however: Package openssh-client is not configured
 * yet"), each with its own `dpkg: error processing package` line — so taking the last verdict
 * describes a consequence and buries the cause several lines above it. The verdict wanted is the
 * first one whose script failed, recognized by dpkg's own sentence for it; only when no verdict
 * names a script does the last one stand in, which is the shape of an error that is not a maintainer
 * script's at all (a bad dependency, an unpack failure).
 */
internal fun dpkgFailureReason(
    output: String?,
    maxChars: Int = UserspaceDiagnostics.MAX_DETAIL,
): String? {
    val lines =
        output
            ?.lineSequence()
            ?.map { stripEscapes(it).trim() }
            ?.filter { it.isNotBlank() }
            ?.toList()
            ?: return null
    val verdicts = lines.indices.filter { lines[it].startsWith(UbuntuDistributionManager.DPKG_VERDICT_PREFIX) }
    val scriptFailure =
        verdicts.firstOrNull { index ->
            val next = lines.getOrNull(index + 1)
            next != null && UbuntuDistributionManager.SCRIPT_FAILURE_MARKERS.any { next.contains(it) }
        }
    val verdict = scriptFailure ?: verdicts.lastOrNull() ?: -1
    // Everything up to that verdict, minus apt's and dpkg's progress chatter; the survivors at the
    // end are the failing script's own output and the verdict that follows it.
    val window =
        (if (verdict >= 0) lines.subList(0, verdict + 1) else lines)
            .filterNot { line -> UbuntuDistributionManager.FAILURE_REASON_NOISE.any { line.startsWith(it) } }
            .takeLast(UbuntuDistributionManager.FAILURE_REASON_LINES)
    return window
        .joinToString(" | ")
        .take(maxChars)
        .takeIf { it.isNotBlank() }
}

/**
 * One rung of the apt-update ladder. [forceIpv4] exists because the classic "apt update hangs on a
 * phone" is an IPv6 route that answers nothing: the archive has both A and AAAA records, apt tries
 * the IPv6 address first, and every attempt burns the full connect timeout before falling back —
 * unless IPv4 is forced, which is rung two's only difference from rung one.
 */
data class AptUpdateAttempt(
    val baseUri: String,
    val forceIpv4: Boolean,
)

/** The primary archive for [distro]'s architecture: `archive.ubuntu.com` carries only amd64. */
internal fun primaryArchiveUrl(distro: LinuxDistro): String =
    if (distro.ubuntuArch == "amd64") {
        "http://archive.ubuntu.com/ubuntu"
    } else {
        "http://ports.ubuntu.com/ubuntu-ports"
    }

/**
 * The built-in last-resort mirrors, used when both the primary archive and every fetched mirror
 * have failed. `mirrors.edge.kernel.org` serves the amd64 archive; for every other architecture the
 * only complete mirror family is a handful of long-running university mirrors, because Ubuntu
 * publishes no machine-readable feed for the ports archive — these two are the established ones.
 * Every suite the app pins (release, -updates, -security, for all four LTS series) was verified to
 * exist on both before they were listed.
 */
internal fun builtinMirrorUrls(distro: LinuxDistro): List<String> =
    if (distro.ubuntuArch == "amd64") {
        listOf("http://mirrors.edge.kernel.org/ubuntu")
    } else {
        listOf("http://mirrors.ustc.edu.cn/ubuntu-ports", "http://mirror.nju.edu.cn/ubuntu-ports")
    }

/**
 * The full apt-update ladder for [distro], in the order the rungs are tried: the primary archive,
 * the primary again with IPv4 forced, then the fetched mirrors, then the built-ins. Pure on
 * purpose — the retry policy is decision logic, and decision logic gets tested like everything
 * else.
 *
 * Rungs are deduplicated and compared to the primary after trimming trailing slashes, so a mirror
 * that differs from an earlier rung only by its slash is one rung, not two. [parseMirrorList]
 * already trims what it parses; this is the second line of defence for the mirrors that reach it
 * any other way.
 */
internal fun aptUpdateCandidates(
    distro: LinuxDistro,
    fetchedMirrors: List<String>,
): List<AptUpdateAttempt> {
    val primary = primaryArchiveUrl(distro).trimEnd('/')
    val fallbacks =
        (fetchedMirrors + builtinMirrorUrls(distro))
            .distinctBy { it.trimEnd('/') }
            .filter { it.trimEnd('/') != primary }
    return listOf(
        AptUpdateAttempt(primaryArchiveUrl(distro), forceIpv4 = false),
        AptUpdateAttempt(primaryArchiveUrl(distro), forceIpv4 = true),
    ) + fallbacks.map { AptUpdateAttempt(it, forceIpv4 = false) }
}

/** The fallback rungs — what joins the ladder once both primary rungs have failed. */
internal fun fallbackCandidates(
    distro: LinuxDistro,
    fetchedMirrors: List<String>,
): List<AptUpdateAttempt> = aptUpdateCandidates(distro, fetchedMirrors).drop(PRIMARY_RUNGS)

/** The number of rungs that run before the fetched mirrors join. */
private const val PRIMARY_RUNGS = 2

/**
 * How many fetched mirrors join the ladder. The feed lists dozens; three fresh, geo-sorted
 * alternates is already more network diversity than any one phone needs, and every extra rung is
 * another potential ten-minute wait on a bad network.
 */
private const val FETCHED_MIRROR_RUNGS = 3

/**
 * Parses the official mirror feed's body into ladder candidates. Pure on purpose — the rules are
 * decision logic and get tested like the ladder itself.
 *
 * The rules: one URL per line matching [MIRROR_ENTRY] exactly — plain `http://` with a bare
 * registered hostname, an optional port, and a path over the path-safe characters, nothing else.
 * The guest apt has no CA store until `ca-certificates` installs from the base packages this
 * update unlocks (so `https` entries stay out), and a hostile feed must not smuggle suite or
 * component fields, a `#` fragment, userinfo or anything else past `trim()` and into a generated
 * `deb` line. Trailing slashes are trimmed so `http://x/ubuntu/` and `http://x/ubuntu` dedupe;
 * the primary archive is dropped (it has already failed twice by the time this list is
 * consulted); and only the first [FETCHED_MIRROR_RUNGS] are kept, in the feed's order — the feed
 * is geo-sorted for the asking IP, so the first entries are the nearest ones.
 */
internal fun parseMirrorList(
    body: String,
    primaryArchiveUrl: String,
): List<String> =
    body
        .lineSequence()
        .map { it.trim().trimEnd('/') }
        .filter { MIRROR_ENTRY.matches(it) }
        .distinct()
        .filter { it != primaryArchiveUrl }
        .take(FETCHED_MIRROR_RUNGS)
        .toList()

/** The exact shape a feed entry may take: http, bare host, optional port, tame path — nothing else. */
private val MIRROR_ENTRY = Regex("""http://[A-Za-z0-9.-]+(:\d+)?(/[A-Za-z0-9._~/-]*)?""")

/**
 * Filters the platform's resolver list down to what `/etc/resolv.conf` can honestly carry. Pure
 * on purpose — the rules are decision logic and get tested like the ladder.
 *
 * The rules: parseable literals only (a scope-suffixed link-local like `fe80::1%wlan0` is
 * unparseable by glibc's `res_init` and would sit as a dead nameserver eating the lookup
 * budget); IPv4 before IPv6 (a rung can force IPv4, and a v6-only list then resolves nothing);
 * at most [MAX_DNS_SERVERS] entries kept, with one slot reserved for a public fallback
 * resolver appended last — unless the platform list already carries a public resolver, in which
 * case no slot is reserved — so a degenerate platform list degrades to slow instead of failing,
 * and never silently exceeds the three nameservers glibc reads.
 */
internal fun filterDnsServers(candidates: List<String>): List<String> {
    val ipv4 = candidates.filter { isIpv4Literal(it) }.distinct()
    val ipv6 = candidates.filter { isIpv6Literal(it) }.distinct()
    val all = ipv4 + ipv6
    // The reserved fallback slot exists to guarantee a public resolver; when the platform list
    // already carries one, the reservation is redundant — a third platform server (the LAN
    // resolver the device actually uses) serves the user better than a second public one.
    val fallbacks = UbuntuDistributionManager.DEFAULT_DNS_SERVERS
    if (fallbacks.any { it in all }) {
        return all.take(MAX_DNS_SERVERS)
    }
    val platform = all.take(MAX_DNS_SERVERS - 1)
    val fallback = fallbacks.firstOrNull { it !in platform } ?: return platform
    return platform + fallback
}

/** glibc reads at most three nameservers; a fourth would be silently dropped, not queued. */
private const val MAX_DNS_SERVERS = 3

/** A dotted quad with each octet in range — `res_init` parses exactly this and nothing more. */
private fun isIpv4Literal(candidate: String): Boolean {
    if (!candidate.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))) return false
    return candidate.split('.').all { it.toInt() in 0..255 }
}

/** An IPv6 literal: hex and colons (IPv4-mapped tail allowed), at least two colons, no scope suffix. */
private fun isIpv6Literal(candidate: String): Boolean =
    candidate.count { it == ':' } >= 2 &&
        candidate.matches(Regex("""[0-9A-Fa-f:]{2,}(\.\d{1,3}){0,2}"""))

/**
 * The apt-get command for one rung of the ladder: three attempts per archive, no translation
 * indexes (a phone install never reads them and they are half the download), and a connect
 * timeout short enough that a black-holed address fails over instead of eating the rung's whole
 * budget. Rung two adds `-o Acquire::ForceIPv4=true` — see [AptUpdateAttempt]. Scoped by
 * default: the rung's verdict must be a fact about the archive under test, not about whatever
 * else the rootfs's `sources.list.d` carries. Pure so the test can assert the exact command the
 * pty receives.
 */
internal fun aptUpdateCommand(
    attempt: AptUpdateAttempt,
    scoped: Boolean = true,
): String =
    buildString {
        append("apt-get update -o Acquire::Retries=3 -o Acquire::Languages=none -o Acquire::http::Timeout=30")
        if (scoped) {
            append(" -o Dir::Etc::sourcelist=/etc/apt/sources.list -o Dir::Etc::sourceparts=/dev/null")
        }
        if (attempt.forceIpv4) append(" -o Acquire::ForceIPv4=true")
    }

/** Marks a sources.list as ours, so [UbuntuDistributionManager.isConfigured] can tell setup from the shipped file. */
internal const val APT_MARKER = "managed by Eclipse SSH"

private const val COMPONENTS = "main restricted universe multiverse"

/**
 * The sources.list for one archive base: the release, -updates and -security suites, which every
 * mirror in the ladder serves from the same base URL. Marked with the setup marker so
 * [UbuntuDistributionManager.isConfigured] can tell our file from the rootfs's shipped one.
 */
internal fun sourcesListContent(
    distro: LinuxDistro,
    baseUri: String,
): String =
    buildString {
        append("# $APT_MARKER\n")
        append("deb $baseUri ${distro.release} $COMPONENTS\n")
        append("deb $baseUri ${distro.release}-updates $COMPONENTS\n")
        append("deb $baseUri ${distro.release}-security $COMPONENTS\n")
    }

/**
 * The named steps of [UbuntuDistributionManager.setup], in order, for the install screen.
 *
 * [CREATE_ACCOUNTS] and [INSTALL_EXTRA_PACKAGES] are the two steps a run may not traverse at all:
 * each exists only for what the user asked for on the install dialog — the guest accounts, and the
 * optional packages — so a plain install emits them never, for the same reason (see
 * [UbuntuDistributionManager.setup]'s `accounts` and `extras`). They are declared here, between
 * the base packages and the verification, in the order each runs when it does run, and a step's
 * position in this enum is what [LinuxInstallProgress] reads to place it on the bar.
 */
enum class SetupStep {
    REGISTER_USER,
    PREPARE_WORKSPACE,
    CONFIGURE_DNS,
    CONFIGURE_APT,
    UPDATE_PACKAGES,
    INSTALL_BASE_PACKAGES,
    CREATE_ACCOUNTS,
    INSTALL_EXTRA_PACKAGES,
    VERIFY,
}

/** What [UbuntuDistributionManager.setup] has to say beyond "done". */
data class SetupReport(
    /** Non-fatal problems: base packages that would not install, sudo not configured. */
    val warnings: List<String>,
)

/** The outcome of [UbuntuDistributionManager.healthProbe], field by field. */
data class HealthReport(
    /** A shell ran and printed our marker. */
    val shellWorks: Boolean,
    /** The answer line of `whoami`'s output, for the settings screen's detail line. */
    val account: String?,
    /** `whoami` printed `root` — the session is fake root, so dpkg and su will work. */
    val accountCorrect: Boolean,
    /** A hostname in the device's apt archive resolved. */
    val networkUp: Boolean,
    /** `apt-get check` passed: the package database is consistent and usable. */
    val aptUsable: Boolean,
    /**
     * What `id -u` answers inside a *login* shell, or null when that shell would not run. Reported,
     * never gating: the session's identity is already [accountCorrect]'s subject, and this is the
     * same fact read through the other entry point — the pair disagreeing is the finding, not either
     * value on its own.
     */
    val loginUid: Int? = null,
    /**
     * The PATH a login shell actually ended up with — `/etc/profile`, `/etc/profile.d` and
     * `/etc/environment`, as the user's own terminal would see it, rather than the environment the
     * app hands its commands. Reported rather than judged: a PATH without `/sbin` is a fault only
     * when the programs in it are then unfindable, which is [missingPrograms]' question.
     */
    val loginPath: String? = null,
    /**
     * The programs `dpkg` needs that a login shell cannot find — `command -v` answered nothing for
     * them. Empty is the healthy answer, and also what a probe that could not run reports, which is
     * why [shellWorks] is checked separately rather than inferred from this.
     */
    val missingPrograms: List<String> = emptyList(),
    /**
     * The guest's own temporary directories that cannot be written through — a directory that is
     * missing, is a file, is a link, or refuses a write. Empty is the healthy answer.
     *
     * Asked on the host rather than from inside a shell, and by writing a file and removing it
     * rather than by reading modes: it is the same directory either way (proot does not virtualize
     * `/tmp`), and only a real write answers the question on a filesystem this app shares with the
     * device. It gates because every tool in the guest needs one of these two directories, and what
     * they say when it is gone names anything but the cause — "could not create temporary file" from
     * a compiler, a shell that will not start, an apt that dies without a word.
     */
    val unusableTempDirs: List<String> = emptyList(),
    /**
     * The package-manager lock *paths* apt cannot open — a directory where one of the four lock
     * files belongs, a file whose mode denies the write, a link resolving out of the userspace. Empty
     * is the healthy answer.
     *
     * **A lock file that exists with nothing holding it is not here, and that is the correction this
     * field carries.** Every apt and dpkg run leaves all four files on disk, empty and unheld,
     * because neither tool unlinks its lock file when it exits — so the state an earlier version of
     * this field reported as "an interrupted package operation left its lock behind" is the state a
     * *successful* install ends in, including this app's own setup pipeline. Two things followed: a
     * userspace that had just installed cleanly failed its own health check, and Repair could not
     * clear it, because every rung that runs the pipeline recreated the files before the probe ran
     * again. See [RootfsInstaller.clearUnusablePackageLocks] for the measurement and the argument.
     *
     * What is here does gate, and for a reason of the same shape as [unusableTempDirs]: nothing
     * else in the userspace notices it. A shell starts, `apt-get check` passes, and the next package
     * command refuses in about a second — `Could not open lock file` — in words that name a lock
     * rather than the directory that is standing where the lock belongs. One Repair clears it and
     * downloads nothing.
     */
    val unusablePackageLocks: List<String> = emptyList(),
) {
    /**
     * Healthy — and therefore card-worthy — only when every field passes.
     *
     * [missingPrograms] gates because it is the exact state that makes the package manager
     * unusable: `dpkg` searches `PATH` for `sh`, `rm` and `tar` before it will unpack anything, so
     * a userspace missing one of them cannot install, remove or repair a package at all. A missing
     * program is therefore not a detail of a working install; it is the install not working. The
     * same holds for the two fields the ladder's local rung repairs — a temporary directory nothing
     * can write to, and a package lock *path* apt cannot open: both leave the userspace unable to do
     * the one thing it exists for, and both are fixed by one Repair that downloads nothing.
     *
     * The line each of those two is drawn at is the same line, and it was learned the same way: what
     * gates is the state the userspace cannot work in, not the state it merely looks untidy in. A
     * lock file left on disk with nothing holding it is the second kind — every successful package
     * command ends in it — and gating on it made this verdict unreachable for a healthy install.
     */
    val healthy: Boolean
        get() = sound && networkUp

    /**
     * Everything [healthy] asks for except the network: the userspace can do what it exists for,
     * whatever the connection is doing.
     *
     * The ladder needs this verdict and not [healthy] at the point where it asks whether a local
     * rung has finished the job. A repair is often running *because* the network is down, and no
     * local rung can fix a resolver — so a check that failed on DNS would send the ladder deeper
     * for a reason not one of its rungs addresses, which is the shape of every expensive repair
     * this ladder has ever got wrong. The install's own final gate keeps [healthy], because "usable"
     * there includes being able to reach the archive the install just used.
     *
     * Split rather than redefined: [healthy] is read by `refreshHealth` and `start()` as well, and
     * moving its line would move theirs.
     */
    val sound: Boolean
        get() =
            shellWorks &&
                accountCorrect &&
                aptUsable &&
                missingPrograms.isEmpty() &&
                unusableTempDirs.isEmpty() &&
                unusablePackageLocks.isEmpty()

    /**
     * The failing fields as one sentence, for NeedsRepair's detail and the settings screen. Names
     * what is wrong, not what to do — the way out (Repair) is the same regardless.
     */
    fun describe(): String =
        buildList {
            if (!shellWorks) add("the shell does not run")
            if (!accountCorrect) add("the session runs as '${account ?: "unknown"}' instead of 'root'")
            if (!networkUp) add("DNS does not resolve")
            if (!aptUsable) add("the package database is inconsistent")
            if (missingPrograms.isNotEmpty()) {
                // dpkg's own words for this are "not found in PATH or not executable", which reads
                // as a PATH problem; naming the programs says which of the two causes it actually is
                // as soon as the PATH below is read next to it.
                add("the package manager cannot find ${missingPrograms.joinToString(", ")}")
            }
            if (unusableTempDirs.isNotEmpty()) {
                // The guest's paths, not the archive's relative names: this sentence is read by
                // someone looking at their own terminal, where the directory is `/tmp`.
                add("The Linux distribution's temporary directories cannot be written to (${unusableTempDirs.joinToString(", ") { "/$it" }})")
            }
            if (unusablePackageLocks.isNotEmpty()) {
                // The paths are apt's own relative spelling, which is how they appear in apt's own
                // refusal — the reader may be looking at exactly that line next.
                add(
                    "the package manager's lock cannot be opened " +
                        "(${unusablePackageLocks.joinToString(", ")}) - Repair clears it",
                )
            }
        }.joinToString(", ").ifEmpty { "healthy" }
}
