package dev.eclipse.ssh.linux

import dev.eclipse.ssh.ssh.SessionEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Properties

/**
 * The userspace's lifecycle: Not Installed → Installing → Stopped ⇄ Starting ⇄ Running →
 * Stopping, with NeedsRepair as the honest alternative to pretending a broken install works.
 *
 * What "Running" means here needs saying, because proot has no daemon: the userspace is *not* a
 * process that starts and stops. It is a rootfs plus the ability to fork shells into it. Running
 * therefore means "held open": the manager has verified the runtime with a health probe and
 * declared the environment active, and the foreground service (wired outside this class) keeps the
 * app's process — and with it every live proot child — alive while the user is elsewhere. Closing
 * the last terminal does *not* stop it; only an explicit Stop (or the app's process dying, which
 * takes the pty masters with it) returns it to Stopped. That is the spec's "terminal close is not
 * logout" rule, and this is the only class that enforces it.
 *
 * Persistence is one properties file under the userspace root, holding nothing but facts
 * (`installed=true`, which distro, when). Derived truth is always re-derived: on construction the
 * persisted "installed" is checked against the files actually on disk, and a disagreement yields
 * NeedsRepair rather than a state the UI would render as healthy. Crash recovery is exactly this
 * path — after a crash the sessions are gone (their pty masters died with the process), the files
 * usually are not, and the manager comes back as Stopped, ready to Start again.
 *
 * Every public operation is serialized by one mutex, so there is exactly one transition in flight
 * at any moment and no state can be observed mid-flight.
 *
 * @param rootDir the userspace root (`filesDir/linux`)
 * @param distro the pinned distribution this manager installs and runs
 * @param backupFile where the keep-workspace uninstall parks its snapshot, when a caller (a test)
 *   needs its own; by default the storage manager's path, which sits deliberately outside
 *   [rootDir] so an uninstall (which deletes the root) cannot destroy the thing it was keeping
 */
class LinuxUserspaceManager(
    private val rootDir: File,
    private val distro: LinuxDistro,
    private val runtime: ProotRuntime,
    private val installer: RootfsInstaller,
    private val distribution: DistributionManager,
    private val processes: LinuxProcessManager,
    private val workspace: LinuxWorkspaceManager,
    backupFile: File? = null,
    private val storage: RuntimeStorageManager = RuntimeStorageManager(rootDir),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val transition = Mutex()

    /**
     * The effective backup location: the storage manager's single definition, overridable for
     * tests that isolate each harness's backup from its neighbours in a shared temp directory.
     */
    private val backupFile: File = backupFile ?: storage.workspaceBackupFile

    /**
     * The guest account registry ([AccountRegistry]) — the userspace's source of truth for the
     * accounts that live inside the rootfs, kept beside the state file at
     * [RuntimeStorageManager.accountsFile] so no rung of the repair ladder and no re-extraction
     * can take them. The rootfs's `/etc/passwd`, `/etc/group` and `/etc/shadow` are a projection
     * of it ([AccountFiles.project]); every mutation path below writes the registry first and
     * re-projects after, and [start] re-projects on every start, so the two never disagree for
     * long. Derived from the storage rather than injected: the path is [RuntimeStorageManager]'s
     * to own, and the graph passes the same storage this manager was built with.
     */
    private val accountRegistry = AccountRegistry(storage.accountsFile)

    /**
     * The repair ladder's window into the install log — the ring the user reads, shared with every
     * other phase of the userspace (see `LinuxUserspaceGraphProvider`, which hands one instance to
     * the installer and the distribution). A repair that escalates through four rungs is exactly the
     * run whose log has to say which rung did the work, and it says it here.
     */
    private val diagnostics: UserspaceDiagnostics get() = distribution.diagnostics

    private val _state = MutableStateFlow<LinuxUserspaceState>(initialState())
    val state: StateFlow<LinuxUserspaceState> = _state

    /** The most recent health probe, when one has run; the settings screen's evidence line. */
    private val _lastHealth = MutableStateFlow<HealthReport?>(null)
    val lastHealth: StateFlow<HealthReport?> = _lastHealth

    val sessionCount: StateFlow<Int> get() = processes.sessionCount

    /**
     * Total bytes under the userspace root — rootfs, tmp and the workspace together.
     *
     * walkTreeNoFollow, not walkTopDown: the rootfs is merged-/usr, so its own `bin -> usr/bin`,
     * `lib -> usr/lib` and `sbin -> usr/sbin` links made every file beneath them count twice, and
     * the settings screen's storage line read roughly double what the userspace actually occupies.
     * A link is not content, so it counts nothing here — the files it names are already counted,
     * once apiece.
     */
    fun storageUsedBytes(): Long =
        if (rootDir.isDirectory) {
            walkTreeNoFollow(rootDir).filter { it.isRegularFileNoFollow() }.sumOf { it.length() }
        } else {
            0L
        }

    /** A workspace snapshot from a previous keep-workspace uninstall exists, awaiting reinstall. */
    fun hasPendingWorkspaceBackup(): Boolean = backupFile.isFile

    // ------------------------------------------------------------------ lifecycle operations

    /**
     * Parks the running install's download at the next chunk boundary. The install call stays
     * inside the download phase — state stays [LinuxUserspaceState.Installing] with
     * [LinuxInstallStep.Downloading.paused] set — until [resumeInstall], and the bytes fetched so
     * far stay on disk as the resume point. A no-op outside the download phase, and when no
     * install is running at all.
     */
    fun pauseInstall() {
        installer.requestPauseDownload()
    }

    /**
     * Releases a [pauseInstall]: the parked download continues from the fragment on disk through
     * a Range request rather than from byte zero. Safe to call any time — with no pause pending
     * it is a no-op that only clears the gate.
     */
    fun resumeInstall() {
        installer.resumeDownload()
    }

    /** Whether the running install's download is currently parked by [pauseInstall]. */
    fun isInstallPaused(): Boolean = installer.isDownloadPaused() && _state.value is LinuxUserspaceState.Installing

    /**
     * The full install: download → verify → extract → set up the distribution → health check →
     * Stopped. The state machine only reaches Stopped after the health probe passes, so "installed"
     * and "works" are the same fact here, which is what lets the host-list card trust the state.
     *
     * A workspace snapshot parked by a previous keep-workspace uninstall is restored as the final
     * step — the fresh rootfs's empty workspace is replaced before the user ever sees it — and a
     * failed restore is a warning, not a failed install: the user still has Ubuntu, and the backup
     * file is left in place for another attempt.
     *
     * @param extras the optional packages ticked on the install dialog, installed after the base
     *   system and before the health check — see [UbuntuDistributionManager.setup]'s own parameter.
     *   Defaulted rather than required because every caller but the dialog means "the base system
     *   only", which is what an empty list is; a failure among them is a warning on the report, so
     *   it cannot turn a working userspace into a failed install.
     * @param accounts the guest accounts the user asked the install to create, threaded through to
     *   [DistributionManager.setup] exactly as `extras` is — see its own parameter there. Defaulted
     *   for the same reason, and unlike `extras` a failure among them fails the install: the
     *   accounts are what the user asked for by name, and the registry they land in is the one
     *   [start] and the repair ladder re-project from afterwards.
     * @return the setup report's warnings (plus any restore warning)
     * @throws IllegalStateException from any state but NotInstalled/NeedsRepair
     * @throws IOException on any download, verification, extraction or health-check failure
     */
    suspend fun install(
        extras: List<OptionalPackage> = emptyList(),
        accounts: List<LinuxAccountRequest> = emptyList(),
    ): SetupReport =
        transition.withLock {
            // Storage before anything: every proot spawn this install leads to needs PROOT_TMP_DIR to
            // exist and be writable, and failing that here — by name — beats failing it five minutes
            // in as proot's "Permission denied".
            storage.requireReady()
            requireIdleForInstall()
            // One install at a time, process-wide: the lock is what makes a triple-tapped Install
            // button or a service-retry racing the UI's retry run exactly one install.
            storage.acquireInstallLock(distro.id, "install")
            try {
                try {
                    // The marker first, and inside the try that types failures: it writes
                    // `installing=true`, which [initialState] reads back as "a previous install was
                    // interrupted" — needs-repair on every launch, for ever — so every way this run
                    // can end has to reach the catch below. The snapshot is one of those ways.
                    writeInstallingMarker("install")
                    // A repair-shaped install (from NeedsRepair) re-extracts, and re-extraction deletes
                    // the old rootfs — with the workspace inside it. The snapshot parks it where the
                    // restore at the end of this install picks it back up; a snapshot failure aborts,
                    // because proceeding would delete the user's projects with nothing in their place.
                    if (_state.value is LinuxUserspaceState.NeedsRepair &&
                        !installer.isExtracted() &&
                        workspace.exists() &&
                        workspace.fileCount() > 0
                    ) {
                        workspace.snapshotTo(backupFile)
                    }

                    // Whether this run has a rootfs half is decided before it can be consumed by the
                    // half itself: a repair that finds an extracted rootfs skips the download, and the
                    // percentage the user watches must start at 0 for the work that is actually left.
                    val plan = installPlan()
                    var extractionWarnings: List<String> = emptyList()
                    if (!installer.isExtracted()) {
                        storage.updateInstallLockPhase("download")
                        installer.install(
                            onProgress = { progress ->
                                _state.value = LinuxUserspaceState.Installing(progress.toInstallStep(), plan)
                            },
                            onExtractionWarnings = { extractionWarnings = it },
                        )
                    }
                    // The belt under the installer's own promise: an extraction that produced nothing
                    // must fail here — an install failure the UI can name — rather than deep inside
                    // setup, where it surfaces as a missing-file error that reads like corruption.
                    check(installer.isExtracted()) {
                        "the extracted rootfs is incomplete - there is nothing to set up"
                    }
                    storage.updateInstallLockPhase("setup")
                    // Not setUpAndVerify directly: an install whose only problem is something already on
                    // the device fixes it here rather than handing the user a failure and a Repair
                    // button. See setUpVerifyAndHeal for what bounds that.
                    val report =
                        setUpVerifyAndHeal(
                            plan,
                            "The distribution installed but failed its health check",
                            extras,
                            accounts,
                        )

                    writeInstalledState()
                    val warnings = (extractionWarnings + report.warnings).toMutableList()
                    if (backupFile.isFile) {
                        val restored = runCatching { workspace.restoreFrom(backupFile) }.isSuccess
                        if (restored) {
                            backupFile.delete()
                        } else {
                            // Kept, not deleted: the next install (or Repair) tries again.
                            warnings += "the saved workspace could not be restored; the backup was kept"
                        }
                    }
                    _state.value = LinuxUserspaceState.Stopped
                    SetupReport(warnings)
                } catch (t: Throwable) {
                    onFailedInstallRun()
                    // Typed at this boundary rather than left as whatever the layer below said: the
                    // installer's own refusal is the ladder's key to stop on, not a sentence, and a
                    // user told "HTTP 503" has been told nothing they can act on. A failure the ladder
                    // already typed comes back unchanged — the classifier returns the first
                    // [UserspaceFailure] it finds in the chain — and the original stays the cause of
                    // whatever does come out of here.
                    val failure = UserspaceFailure.fromThrowable(t) ?: t
                    _state.value = failureState(failure)
                    throw failure
                }
            } finally {
                storage.releaseInstallLock()
            }
        }

    /**
     * Installs [extras] into the *installed* userspace — the engine behind the "Install Apps"
     * button. The complement of [install]: no rootfs half, no download, no state trajectory —
     * the extras step alone, then the shim/PATH passes that make the result callable by name
     * in the next terminal.
     *
     * Gated on the states an installed userspace sits in (Stopped, Starting, Running, and
     * NeedsRepair — a repairable one is still an installed one, and the dpkg prologue
     * [UbuntuDistributionManager.repairPackageState] runs first is exactly what a
     * half-configured dpkg state needs before it can accept new packages). Installing and
     * NotInstalled refuse, same sentence either way: one is mid-flight already, the other has
     * no rootfs to install into, and neither is fixable by this call.
     *
     * Serialized on the same transition mutex as [install] and [repair]: one apps-install at a
     * time, and one that never runs concurrently with an install or a state change. The storage
     * install lock is *not* taken — it exists to make one rootfs download and one extract
     * happen once, and neither happens here.
     *
     * No state transition at all on success: the userspace stays exactly where it was
     * (Running stays Running — an active terminal's session is not disturbed by an
     * `apt-get install` on the same rootfs). A failure leaves the state alone too: the
     * userspace itself did not break, the app installation did, and the caller's error
     * surface is where that belongs.
     */
    suspend fun installApps(extras: List<OptionalPackage>): SetupReport =
        transition.withLock {
            val current = _state.value
            check(
                current is LinuxUserspaceState.Stopped ||
                    current is LinuxUserspaceState.Starting ||
                    current is LinuxUserspaceState.Running ||
                    current is LinuxUserspaceState.NeedsRepair,
            ) {
                "installing apps is only possible on an installed userspace, not $current"
            }
            var setupStep = SetupStep.INSTALL_EXTRA_PACKAGES
            val report =
                distribution.installApps(
                    onStep = { step ->
                        // The install screen's SettingUp label carries the phase; extras-only rides
                        // the same surface a Repair's setup does, which is the closest precedent.
                        setupStep = step
                        _state.value = LinuxUserspaceState.Installing(LinuxInstallStep.SettingUp(step), InstallPlan.SETUP_ONLY)
                    },
                    onProgress = { line ->
                        // Conflated by the StateFlow, as every setup's lines are: a burst of apt
                        // output collapses to the newest line a watcher wants to see.
                        _state.value =
                            LinuxUserspaceState.Installing(
                                LinuxInstallStep.SettingUp(setupStep, line.take(120)),
                                InstallPlan.SETUP_ONLY,
                            )
                    },
                    extras = extras,
                )
            // The state the button found the userspace in is the state it stays in: an
            // apps-install is not a lifecycle event, and a Running userspace with a live
            // terminal on it must not be knocked back to Stopped by the button that just
            // installed a package into it.
            _state.value = current
            return report
        }

    /**
     * Marks the userspace active after verifying it still works. Starting is not ceremonial: the
     * health probe is what distinguishes "Stopped and fine" from "Stopped since the rootfs got
     * corrupted", and Running is the state the foreground service is held in.
     */
    suspend fun start() =
        transition.withLock {
            // Same storage-before-proot rule as install(): the health probe spawns proot, and a tmp
            // directory that cannot be written to is the failure this names early.
            storage.requireReady()
            // Before any spawn of this run, proot's own scratch directories from launches that are
            // over: one leaked per launch until proot patch 0006, so a userspace in use for months has
            // thousands of them. This is the sweep a *healthy* userspace gets — such a one is never
            // offered Repair, whose rung L clears the same litter and reports how much it cleared.
            storage.sweepOrphanTempDirs()
            val current = _state.value
            check(current is LinuxUserspaceState.Stopped || current is LinuxUserspaceState.NeedsRepair) {
                "Start is only possible from Stopped or Needs Repair, not $current"
            }
            _state.value = LinuxUserspaceState.Starting
            // Before the probe, and on every start rather than only at install time: the Android group
            // IDs a session shows are a property of the running app, so an install made before the
            // rootfs named them is corrected here — the first terminal it opens after this — instead of
            // only by a reinstall. Recorded and not fatal: the userspace is fine either way, what
            // changes is whether its `groups` output prints names or numbers, and the probe below is
            // the real verdict on it.
            runCatching { distribution.nameSupplementaryGroups() }.onFailure { failure ->
                distribution.diagnostics.record(
                    UserspaceDiagnosticCategory.PROOT,
                    "supplementary group names",
                    detail = failure.message ?: failure.javaClass.simpleName,
                )
            }
            // The guest accounts, re-projected on every start for the same reason the group names
            // above are: the registry is the source of truth, and a rootfs whose /etc files were
            // overwritten by a repair rung, an import or a hand is corrected here — the first
            // terminal it opens after this — instead of staying wrong until the next mutation.
            // Guarded on the registry holding something (see [reprojectAccounts]), and recorded
            // and not fatal for the same reason as the names above: a rootfs that cannot be
            // written here is a warning, never a failed start — the userspace is usable either
            // way, what changes is whether its accounts are there.
            runCatching { reprojectAccounts() }.onFailure { failure ->
                distribution.diagnostics.record(
                    UserspaceDiagnosticCategory.ROOTFS,
                    "guest account re-projection",
                    detail = failure.message ?: failure.javaClass.simpleName,
                )
            }
            val health =
                try {
                    distribution.healthProbe()
                } catch (t: Throwable) {
                    // A probe that cannot even run — proot failed to spawn — is a repair state, not a
                    // wedged Starting: the settings screen must be able to offer Repair.
                    _state.value = LinuxUserspaceState.NeedsRepair(t.message ?: t.javaClass.simpleName)
                    throw t
                }
            _lastHealth.value = health
            _state.value =
                if (health.healthy) {
                    LinuxUserspaceState.Running(clock())
                } else {
                    LinuxUserspaceState.NeedsRepair(health.describe())
                }
        }

    /**
     * The explicit stop: every live session is closed (this is the one path where closing a
     * terminal *is* logout — because the user asked for it), and the userspace returns to Stopped.
     */
    suspend fun stop() =
        transition.withLock {
            val current = _state.value
            check(
                current is LinuxUserspaceState.Stopped ||
                    current is LinuxUserspaceState.Starting ||
                    current is LinuxUserspaceState.Running ||
                    current is LinuxUserspaceState.NeedsRepair,
            ) {
                "Stop is not possible from $current"
            }
            _state.value = LinuxUserspaceState.Stopping
            processes.closeAll()
            _state.value = LinuxUserspaceState.Stopped
        }

    /** Stop, then Start again — the settings screen's Restart, one operation. */
    suspend fun restart() {
        stop()
        start()
    }

    /**
     * Re-runs whatever is broken, in the order of what each answer costs the user: the local state
     * nothing else can restore, the package database, the setup pipeline again, apt's own state —
     * and only if that run's failure named it — then the base files the archive says are missing,
     * then the base system rewritten wholesale, and only then a full reinstall from the pin.
     *
     * Until this ladder existed, Repair had exactly one rung — re-extract if there is no rootfs,
     * otherwise set up again — and the failure it was reported against ("Installing base packages
     * failed (exit 100): dpkg: error: 1 expected program not found in PATH or not executable") was
     * one it could not climb: the rootfs was present, complete enough to pass an existence check and
     * missing the programs dpkg runs, so every rung of the apt pipeline failed the same way and the
     * app answered the only failure it exists to clear. A rootfs that is *there* and wrong is the
     * case the deeper rungs are for, and the deepest of them cannot fail for want of a file: it
     * writes the pinned archive's own base system over whatever is on disk.
     *
     * Every rung that writes base bytes reads them from the archive the install already fetched and
     * verified, which the installer now keeps on disk for exactly this reason: a repair is the one
     * flow where the connection may be the thing that is broken, and a ladder that answered a broken
     * userspace by downloading thirty-four megabytes per rung would be answering it with the one
     * resource that is not available. Nothing here downloads unless the archive was never fetched,
     * was given up to a disk that could not fit the repair, or no longer matches its pin.
     *
     * The boundary the ladder refuses to cross is a failure a rebuild cannot fix — no network, no
     * DNS, a disk with nothing left to free, a mirror that refuses or serves an unsigned index, a
     * step that timed out, an archive that no longer matches its pin, a process the system killed, an
     * app runtime that is not on the device. Those stop it with a typed message ([aRebuildCouldFix])
     * rather than rewriting a working base system: on a metered connection, a rebuild is the one
     * repair that makes the state worse, and it would not have worked anyway. The disk is the
     * exception the ladder acts on before it starts: the space a userspace's own package caches hold
     * is regenerable, so it is given up rather than reported (see the space step in [repairLadder])
     * and a full disk stops the ladder only when there is nothing left that can be freed without
     * costing the user something.
     *
     * What no rung touches is the user's own data — with two narrow, deliberate exceptions, both of
     * them state the package manager itself owns and neither of them anything the user wrote. `/home`
     * (the workspace inside it) is preserved everywhere and the one rung that replaces the rootfs —
     * the reinstall — parks the workspace first and puts it back when it is done. `/var/lib/dpkg` and
     * the state trees beside it are preserved too, but one *named* file inside `/var/lib/dpkg` is the
     * exception that makes the rest of the ladder reachable at all: a package database that cannot be
     * read is a state no rung can work in, so rung D restores that one file and parks what was there
     * as `status.broken` (see [RootfsInstaller.restorePackageDatabase], which is also where the price
     * of the archive's copy is stated). Apt's index lists and downloaded packages are the other
     * exception, and they are given up only when a failed step names them (see [clearAptState]); a
     * workspace the user deleted is recreated empty, and told about. A repair therefore never costs
     * the user a package they installed or a file they wrote; the price of a success it cannot
     * achieve more cheaply is the base system's own bytes, written from the same SHA256-verified pin
     * the install used.
     *
     * @throws UserspaceFailure when the failure is one a rebuild cannot fix, unchanged, so the
     *   controller renders its own sentence rather than this layer's prose
     * @throws IOException when every rung ran and none of them worked, naming the last failure
     */
    suspend fun repair(): SetupReport =
        transition.withLock {
            storage.requireReady()
            val current = _state.value
            check(current is LinuxUserspaceState.NeedsRepair || current is LinuxUserspaceState.Stopped) {
                "Repair is only possible from Stopped or Needs Repair, not $current"
            }
            storage.acquireInstallLock(distro.id, "repair")
            try {
                try {
                    // Mirrors install()'s own invariant ("every way this run can end has to reach the
                    // catch below"): the marker write is inside the inner try so a full-disk failure
                    // here lands in the catch at :355, runs onFailedInstallRun(), and moves _state to
                    // the failure — rather than escaping to the outer try, skipping onFailedInstallRun,
                    // and leaving _state at Stopped/NeedsRepair while the truncated state file now
                    // reads NotInstalled on the next construction.
                    writeInstallingMarker("repair")
                    val warnings = mutableListOf<String>()
                    val report = repairLadder(warnings)
                    writeInstalledState()
                    warnings += report.warnings
                    if (backupFile.isFile) {
                        val restored = runCatching { workspace.restoreFrom(backupFile) }.isSuccess
                        if (restored) {
                            backupFile.delete()
                        } else {
                            // Kept, not deleted: the next install (or Repair) tries again.
                            warnings += "the saved workspace could not be restored; the backup was kept"
                        }
                    }
                    _state.value = LinuxUserspaceState.Stopped
                    SetupReport(warnings)
                } catch (t: Throwable) {
                    onFailedInstallRun()
                    // Typed at this boundary rather than left as whatever the layer below said: the
                    // installer's own refusal is the ladder's key to stop on, not a sentence, and a
                    // user told "HTTP 503" has been told nothing they can act on. A failure the ladder
                    // already typed comes back unchanged — the classifier returns the first
                    // [UserspaceFailure] it finds in the chain — and the original stays the cause of
                    // whatever does come out of here.
                    val failure = UserspaceFailure.fromThrowable(t) ?: t
                    _state.value = failureState(failure)
                    throw failure
                }
            } finally {
                storage.releaseInstallLock()
            }
        }

    /**
     * The rungs, cheapest first, each collected into [warnings] as it goes. Returns the report of
     * the first rung that ended with a healthy userspace, and throws when the ladder runs out.
     *
     * @param warnings the caller's list: warnings from a rung that failed are kept, because the
     *   extraction that skipped a hardlink is still a fact about the rootfs even when the rung built
     *   on top of it was superseded by a deeper one
     */
    private suspend fun repairLadder(warnings: MutableList<String>): SetupReport {
        var lastFailure: Throwable? = null
        val attempted = mutableListOf<String>()

        /**
         * One rung. A rung that succeeds returns its report; one that has nothing to do returns
         * null, as does one that fails for a reason a deeper rung could still fix — the difference
         * the user sees is only that the ladder keeps going. A failure no rebuild could fix is
         * thrown straight out, which is what stops the ladder before it does harm.
         */
        suspend fun rung(
            label: String,
            action: suspend () -> SetupReport?,
        ): SetupReport? {
            attempted += label
            return try {
                action()
            } catch (t: Throwable) {
                lastFailure = t
                if (!aRebuildCouldFix(t)) throw t
                diagnostics.record(
                    UserspaceDiagnosticCategory.ROOTFS,
                    "repair step left the userspace broken: $label",
                    detail = t.message ?: t.javaClass.simpleName,
                )
                null
            }
        }

        /**
         * One rung that only *prepares* the rootfs: it changes something or it does not, and it
         * never runs the setup pipeline itself.
         *
         * The split exists because the pipeline is expensive in exactly the currency this ladder's
         * whole shape is about — it updates apt, and apt re-fetches whatever its own state no longer
         * answers for. A rung that only puts the rootfs back into a state the pipeline can work in
         * has nothing to learn from running it, so the pipeline runs once, in its own rung below,
         * after every rung of this kind has had its turn. What each one did is in [warnings] and in
         * the diagnostics ring; what it hands back is the one fact the ladder above needs — whether
         * anything changed at all, because a probe of an unchanged state is a second measurement of
         * the same answer.
         *
         * @return true when the rung wrote or removed something
         */
        suspend fun localRung(
            label: String,
            action: suspend () -> Boolean,
        ): Boolean =
            try {
                val changed = action()
                // Only what actually happened. `(tried: …)` is read as a list of attempts, and a rung
                // that found nothing to do did not make one.
                if (changed) attempted += label
                changed
            } catch (t: Throwable) {
                // A rung that threw did try, so it is named whether or not it got as far as writing.
                attempted += label
                lastFailure = t
                if (!aRebuildCouldFix(t)) throw t
                diagnostics.record(
                    UserspaceDiagnosticCategory.ROOTFS,
                    "repair step left the userspace broken: $label",
                    detail = t.message ?: t.javaClass.simpleName,
                )
                false
            }

        // Rung 0 — a crashed extraction: a whole rootfs with a staging tree left beside it.
        // isExtracted() is false only because of the leftover, and every rung below checks it, so
        // the leftover is cleared before the ladder starts rather than mistaken for a missing
        // install. Nothing is deleted but the staging tree a failed run already abandoned.
        if (!installer.isExtracted() && installer.rootfsInPlace()) {
            installer.reclaimFailedExtraction()
            diagnostics.record(
                UserspaceDiagnosticCategory.ROOTFS,
                "reclaimed an interrupted extraction",
                detail = "the rootfs was in place; the staging tree beside it was not",
            )
        }

        // Rung S — the disk, before any rung that could need it. The space the deeper rungs work in
        // is the one thing about the environment a repair *can* change: the userspace's own apt
        // caches run to hundreds of megabytes after a package or two, and every byte of them is
        // rebuilt by the next `apt-get update`. So they are given up whenever the space is short —
        // and whenever the platform will not say how much there is, because a repair that cannot
        // prove there is room makes room rather than finding out partway through an extraction.
        // Nothing here can fail the ladder: it takes only what is regenerable, and takes it
        // best-effort (see [RootfsInstaller.reclaimSpace]).
        val free = storage.freeBytes()
        if (free <= 0L || free < installer.requiredFreeBytes) {
            val reclaimed = installer.reclaimSpace()
            if (reclaimed > 0L) {
                warnings += "freed ${reclaimed / (1024 * 1024)} MB of package caches and temporary " +
                    "files to make room for the repair"
            }
            // And the kept archive is deliberately not part of this, which is a change of mind worth
            // recording because the code here used to give it up. The gate that opened this block
            // measures the *install*: `requiredFreeBytes` is `rootfsSizeBytes * 5 + 600 MB`, so a
            // repair that trips it is short by hundreds of megabytes and the archive is
            // thirty-four. Freeing it could not move the reading that asked for the space, and every
            // rung at or below "restore missing files" writes base bytes out of it — including the
            // one directly below, which pays those same thirty-four megabytes back through
            // [RootfsInstaller.ensurePinnedArchive]. So the trade was a download spent to arrive at
            // the failure it was meant to avoid. What a device this short of room gets instead is
            // that failure, said plainly, with its archive intact for the retry once the user has
            // made room.
        }

        // Rung A — no rootfs at all. There is nothing to repair, only something to build, and the
        // ladder's later rungs all read the archive: going straight to the install is both the
        // cheapest answer here and the only one that can work.
        if (!installer.rootfsInPlace()) {
            return rung("reinstall", { reinstall(warnings) })
                ?: throw repairFailed(attempted, lastFailure)
        }

        // Rungs L and D — the two repairs that are entirely local. They sit above the setup rung
        // because the failures they answer make every rung below fail identically and instantly: a
        // package lock nothing holds makes every dpkg and apt call refuse in a second ("Could not get
        // lock ... is another process using it?"), and an unreadable package database makes them
        // refuse before they read anything else — so a ladder without them spent every rung on the
        // same refusal, and the reinstall it ended with did not touch either one. Neither rung
        // downloads anything, which matters here more than anywhere else on the ladder: a repair that
        // reads the network before it has looked at the rootfs spends a metered connection on a run
        // that the rootfs itself can already say will not work.
        val localStateRestored = localRung("restore local state") { restoreLocalState(warnings) }
        val packageDatabaseRestored =
            localRung("restore the package database") { restorePackageDatabase(warnings) }

        // The stop that makes this ladder in-place-first, and the reason it is here rather than one
        // rung further down.
        //
        // Every rung from `setup` onwards is expensive in the currency the user pays for: the setup
        // pipeline is **not** step-gated — [SetupStep] is progress labels, and nothing persists a
        // step — so it re-runs `registerUbuntuUser`, `configureDns`, `verifyRuntime`,
        // `repairPackageState`, `apt-get update` and the base packages on *every* call. Tens of
        // megabytes over whatever connection the device has, for a userspace that two local rungs
        // may already have put right. Before this, a fault a local rung fixed went on to spend that
        // anyway, because nothing looked: the only probe on the ladder was the setup rung's own.
        //
        // What licenses stopping is the probe, not the rungs. [HealthReport.sound] is the whole
        // report minus the network, which is the half a local rung can be responsible for; the
        // network is skipped because this ladder can be running *because* it is down, and no rung
        // here can fix a resolver.
        //
        // Only when one of them changed something: a probe is a measurement of a state, and if
        // neither rung touched one there is nothing new to measure — the setup rung's own probe
        // below answers the same question with the same answer.
        if (localStateRestored || packageDatabaseRestored) {
            val health = distribution.healthProbe(probeNetwork = false)
            // Kept, so a repair that ends here leaves the card showing what was just measured
            // rather than what was measured before the repair.
            _lastHealth.value = health
            if (health.sound) return SetupReport(warnings.toList())
        }

        return rung("setup", { setUpAgain(warnings) })
            // The one rung that answers a *failed* setup run, and the only reason it is below it:
            // the evidence it acts on is that run's own outcome. See [clearAptState].
            ?: rung("clear apt's package lists", { clearAptState(warnings, lastFailure) })
            ?: rung("restore missing files", { restoreDamaged(warnings) })
            ?: rung("rewrite the base system", { overlayBase(warnings) })
            ?: rung("reinstall", { reinstall(warnings) })
            ?: throw repairFailed(attempted, lastFailure)
    }

    /**
     * Rung L — the repairs that need nothing but what is already on disk: the package lock paths apt
     * cannot open, the guest directories that nothing else puts back, and proot's own leftover
     * scratch directories.
     *
     * Each part answers a failure the ladder could otherwise not see. A lock *path* apt cannot open
     * — a directory where the file belongs, a mode that denies the write, a link resolving out of
     * the userspace — refuses every package step of every rung in about a second, in a sentence
     * about a lock rather than about the thing standing where the lock belongs (see
     * [RootfsInstaller.clearUnusablePackageLocks] for the question it asks instead, which is apt's
     * own call, and for why a lock file that merely *exists* is not it). The guest's `tmp` and `run`
     * are preserved members that no rung writes and no archive overlay replaces, and the setup
     * pipeline's own attempt to create them — `prepareWorkspace` — throws its result away, so a
     * `tmp` that is a *file* and a workspace that is not a real directory both survived every repair
     * there was, silently. The scratch directories are not the rootfs' at all — proot's
     * `PROOT_TMP_DIR` is `files/linux/tmp`, beside it — and until patch 0006 an ordinary exit left
     * one behind per launch, four `proot warning:` lines with it: see
     * [RuntimeStorageManager.sweepOrphanTempDirs] for the leak and for what makes clearing them
     * safe.
     *
     * What is deliberately *not* here is apt's own state. This rung used to empty the package cache
     * and the index lists on every repair, whether or not either had anything to do with the failure
     * — which cost the user a full re-download of the index (tens of megabytes: `main restricted
     * universe multiverse` over three suites) and every package they had already downloaded, on
     * every press of Repair, to answer failures that were neither's. That clear now has its own rung
     * below the setup run, where the evidence for it exists: see [clearAptState].
     *
     * Everything here is unconditional in the other direction — it is gated on the *state*, not on
     * the failure — and that is safe because none of it can cost the user anything: a lock file apt
     * *can* open is left exactly where it is, whatever is holding it, and the directories are
     * recreated only when they are missing or wrong.
     *
     * What it did goes into [warnings] and the diagnostics ring as it goes, and whether it did
     * anything at all is the return value, because the ladder reads that: a rung that changed
     * nothing has given the probe below nothing new to measure, and naming it in a failure's
     * `(tried: …)` list would claim an attempt that was never made.
     *
     * @return true when this rung wrote or removed something
     */
    private suspend fun restoreLocalState(warnings: MutableList<String>): Boolean {
        var changed = false

        val sweep = installer.clearUnusablePackageLocks()
        if (sweep.removed.isNotEmpty()) {
            changed = true
            warnings += "cleared ${sweep.removed.size} package-manager lock(s) apt could not open: " +
                sweep.removed.joinToString(", ")
        }
        if (sweep.stillThere.isNotEmpty()) {
            // Not this rung's failure and not hidden either: something is standing where a lock file
            // belongs and this rung could not remove it, so the package steps below will refuse in
            // apt's own words rather than this one's.
            diagnostics.record(
                UserspaceDiagnosticCategory.APT,
                "package lock paths could not be removed; the package steps below will refuse",
                detail = sweep.stillThere.joinToString(", "),
            )
        }

        val temp = installer.ensureGuestTemp()
        if (temp.isNotEmpty()) {
            changed = true
            warnings += "recreated the guest's temporary directories: " +
                temp.joinToString(", ") { "/$it" }
        }

        val scratch = storage.sweepOrphanTempDirs()
        if (scratch > 0) {
            changed = true
            warnings +=
                if (scratch == 1) {
                    "cleared 1 leftover proot scratch directory from a launch that is over"
                } else {
                    "cleared $scratch leftover proot scratch directories from launches that are over"
                }
            diagnostics.record(
                UserspaceDiagnosticCategory.PROOT,
                "cleared leftover proot scratch directories",
                detail =
                    "removed $scratch under ${storage.tmpDir.name}/, made by processes that " +
                        "are gone",
            )
        }

        if (workspace.ensureExists()) {
            changed = true
            // Two sentences, because these are two different pieces of news and only one of them is
            // about the user's files. A workspace that is simply gone took their projects with it —
            // the snapshot that survives an uninstall is not involved, since nothing here deletes a
            // rootfs — while one that was a link or a file was never a workspace at all.
            if (workspace.exists()) {
                warnings += "the workspace in your home was missing or was not a real directory; an " +
                    "empty one was created in its place"
                diagnostics.record(
                    UserspaceDiagnosticCategory.ROOTFS,
                    "the workspace was missing and was recreated empty",
                    detail = "projects that were in it are not recoverable from the rootfs",
                )
            } else {
                warnings += "the workspace in your home is missing and could not be created"
            }
        }

        if (changed) {
            diagnostics.record(
                UserspaceDiagnosticCategory.ROOTFS,
                "local state restored",
                detail = "the rootfs itself was not written",
            )
        }
        return changed
    }

    /**
     * The rung for apt's own state, and the one rung on the ladder whose evidence is the *failure
     * that came before it*: it runs directly below the setup rung and asks that run's outcome what to
     * do, rather than emptying apt's trees pre-emptively on the way past.
     *
     * Two questions, and either one firing is enough. What did the failed step say? `Hash Sum
     * mismatch`, a list apt cannot parse, a merge list it will not read — apt naming its own
     * bookkeeping is the one piece of evidence that the bookkeeping is the problem (see
     * [AptDamage.of], which is where the phrases and their limits are argued). And what do the trees
     * look like? A `lists/partial` with something in it is an update that was killed mid-download,
     * and a zero-length index file is a write that never finished (see
     * [RootfsInstaller.aptIndexLooksDamaged], which answers both without running apt — the only kind
     * of check available here, since running apt is what just failed).
     *
     * Returns null when neither question names apt's state, and that is the point of the rung: a
     * setup run that failed over something else — a library replaced by one that does not load, a
     * mirror that is down, a disk that filled — leaves the index and every downloaded package exactly
     * where they are, so the rungs below it do not pay for a re-download to answer a failure that was
     * never apt's. The cost of the two clears is stated in the warnings, because it is the user's
     * connection: the lists cost one update, and the packages cost every byte apt will have to fetch
     * again.
     */
    private suspend fun clearAptState(
        warnings: MutableList<String>,
        failure: Throwable?,
    ): SetupReport? {
        val said = AptDamage.of(failure?.message)
        val damage =
            when {
                said == AptDamage.INDEX_AND_CACHE -> AptDamage.INDEX_AND_CACHE
                said == AptDamage.INDEX || installer.aptIndexLooksDamaged() -> AptDamage.INDEX
                else -> AptDamage.NONE
            }
        if (damage == AptDamage.NONE) {
            diagnostics.record(
                UserspaceDiagnosticCategory.APT,
                "apt's state left alone: nothing named it",
                detail = failure?.message ?: "the setup run did not report a failure",
            )
            return null
        }
        val freed = installer.clearAptState(damage)
        val mb = freed / (1024 * 1024)
        warnings +=
            if (damage == AptDamage.INDEX_AND_CACHE) {
                "apt's package lists and the packages it had already downloaded were given up " +
                    "($mb MB) because the step that failed named them; the next update re-fetches both"
            } else {
                "apt's package lists were given up ($mb MB) because the step that failed named them, " +
                    "and the next update rebuilds them"
            }
        return setUpAgain(warnings)
    }

    /**
     * Rung D — the package database, the one file no other rung may touch and every rung needs.
     *
     * `var/lib/dpkg` is a preserved member, so nothing writes it: not the setup rung, not the
     * file-level restore, not the overlay — and not the reinstall either, because a rebuild replaces
     * the base system but the preserved trees are the user's. That is the deadlock this rung exists
     * for: every repair of anything else begins with `dpkg --configure -a`, which reads
     * `/var/lib/dpkg/status` first, so a database that is truncated or unparseable fails every rung
     * in the same second and the ladder ends by rebuilding a rootfs whose only broken part was one
     * file. [RootfsInstaller.restorePackageDatabase] is where the three sources and their prices are
     * described; what belongs here is what the rung does with the answer.
     *
     * A database that reads as a database is the common answer, and it means this rung has no
     * opinion about the failure being repaired — the setup rung below it is the one that speaks.
     *
     * @return true when it wrote a database back, which is the same fact as "the reader refused the
     *   one that was there" — a null source means nothing was wrong with it and nothing changed
     */
    private suspend fun restorePackageDatabase(warnings: MutableList<String>): Boolean {
        val source = installer.restorePackageDatabase(onProgress = ::emitArchiveProgress) ?: return false
        warnings +=
            when (source) {
                // dpkg's own previous generation: the same database one write ago, so every package the
                // user installed is still recorded and nothing has to be reinstalled.
                PackageDatabaseSource.PREVIOUS ->
                    "the package database could not be read and was restored from dpkg's own previous " +
                        "copy; the unreadable file was kept as /var/lib/dpkg/status.broken"
                // The archive's copy: honest about the one thing it costs, because the user is the only
                // one who can put it back.
                PackageDatabaseSource.ARCHIVE ->
                    "the package database could not be read and was rebuilt from the distribution's archive, so " +
                        "packages installed on top of the base system are no longer tracked as " +
                        "installed; their files are still on disk and reinstalling them with apt puts " +
                        "the record back"
            }
        return true
    }

    /**
     * The rung that costs nothing but time: the setup pipeline again over a rootfs that is there.
     * Most repairs end here — a mirror that was down, a dpkg run that was interrupted, a package
     * half-configured — and it is the only rung the ladder used to have.
     */
    private suspend fun setUpAgain(warnings: MutableList<String>): SetupReport {
        storage.updateInstallLockPhase("setup")
        return setUpAndVerify(InstallPlan.SETUP_ONLY, HEALTH_FAILURE).also { warnings += it.warnings }
    }

    /**
     * The rung for a rootfs that is missing base files: the archive is compared with what is on
     * disk, the absent members are written back from it, and the setup pipeline runs over the
     * result.
     *
     * This is the rung the reported dpkg failure needs — `rm`, `tar` and `ldconfig` missing from the
     * rootfs are exactly members of the archive that are not on disk — and it is the cheapest way to
     * put a handful of binaries back, because it writes only those. Nothing else on disk is touched:
     * not the user's packages, not their files, and not a base file that happens to have been
     * upgraded rather than lost.
     *
     * Returns null when the scan found nothing missing, which is the honest answer for a rootfs
     * whose damage is not an absent file — the scan asks presence and kind, never bytes, so a
     * replaced library reads as whole and the rung has nothing to say about it. The overlay below
     * does not care what the scan thinks and rewrites the base system regardless.
     */
    private suspend fun restoreDamaged(warnings: MutableList<String>): SetupReport? {
        val integrity = installer.inspectAgainstPinnedArchive(onProgress = ::emitArchiveProgress)
        if (integrity.whole) return null
        val restored =
            installer.restoreFromPinnedTarball(
                integrity.damaged,
                onProgress = ::emitArchiveProgress,
                // The members that would not go back are part of what this rung has to say: the report
                // below names the ones that did, and a file the archive carries that the rootfs refused
                // is the reason the next press of Repair will find it there again.
                onWarning = { warnings += it },
            )
        if (restored.isEmpty()) {
            diagnostics.record(
                UserspaceDiagnosticCategory.ROOTFS,
                "nothing could be restored from the archive",
                detail = integrity.describe(),
            )
            return null
        }
        warnings += "restored ${restored.size} missing file(s) from the distribution's archive: " +
            restored.take(4).joinToString(", ") +
            (if (restored.size > 4) " and ${restored.size - 4} more" else "")
        val report = setUpAgain(warnings)
        // The rung wrote archive members over the rootfs, and the archive's /etc/passwd carries no
        // trace of the accounts the user created — the registry, which no rung writes, does.
        reapplyAccounts(warnings, "restore missing files")
        return report
    }

    /**
     * The rung for a base system that is present but wrong — a library replaced by something that
     * does not load, a binary that is there and not executable, damage no file-level restore can
     * name. Every member the archive carries is written over what the rootfs holds at that name,
     * with the preserved trees left alone (see [RootfsInstaller.isPreservedMember]), so packages the
     * user installed stay installed and tracked while the base system becomes the base system again.
     *
     * Returns null only when the archive named nothing to write, which no real archive does: a
     * non-null result of this rung means the rewrite happened, whether or not the setup after it
     * worked.
     */
    private suspend fun overlayBase(warnings: MutableList<String>): SetupReport? {
        val members =
            installer.overlayFromPinnedArchive(
                onProgress = ::emitArchiveProgress,
                onWarning = { warnings += it },
            )
        if (members == 0) return null
        diagnostics.record(
            UserspaceDiagnosticCategory.ROOTFS,
            "base system rewritten, then set up again",
            detail = "$members member(s)",
        )
        val report = setUpAgain(warnings)
        // Every member of the archive went over the rootfs at its name, /etc/passwd included: the
        // accounts this rung just overwrote are the registry's to put back.
        reapplyAccounts(warnings, "rewrite the base system")
        return report
    }

    /**
     * The last rung: the rootfs is thrown away and built again from the pinned archive, which is the
     * one repair that cannot fail for want of a file in the rootfs — whatever was wrong with the old
     * one, the new one is not it.
     *
     * It is last because it is the only rung that costs the user something: their installed packages
     * are gone with the base system they were installed into. Their *files* are not — the workspace
     * is parked before the rootfs is replaced and restored by [repair] when the run finishes, and a
     * snapshot that fails aborts the rung rather than proceeding without it.
     */
    private suspend fun reinstall(warnings: MutableList<String>): SetupReport {
        parkWorkspaceForRebuild()
        storage.updateInstallLockPhase("download")
        installer.install(
            onProgress = { progress ->
                _state.value = LinuxUserspaceState.Installing(progress.toInstallStep(), InstallPlan.FULL)
            },
            onExtractionWarnings = { warnings += it },
        )
        // The same belt as install(): an extraction that produced nothing must fail here, as a
        // repair the UI can name, rather than deep inside setup as a missing-file error.
        check(installer.isExtracted()) { "the extracted rootfs is incomplete - there is nothing to set up" }
        diagnostics.record(
            UserspaceDiagnosticCategory.ROOTFS,
            "rootfs rebuilt from the pinned archive",
            detail = "packages installed on top of the old base system are gone with it",
        )
        val report = setUpAgain(warnings)
        // The deepest rung replaces the whole rootfs, /etc included — the one place the accounts
        // are most certainly gone, and the one the registry was kept outside the rootfs for.
        reapplyAccounts(warnings, "reinstall")
        return report
    }

    /** Reports the archive scans to the install screen as if they were an extraction, which they are. */
    private fun emitArchiveProgress(progress: RootfsInstaller.Progress) {
        _state.value = LinuxUserspaceState.Installing(progress.toInstallStep(), InstallPlan.SETUP_ONLY)
    }

    /**
     * Parks the workspace where a rebuild's restore picks it back up. A snapshot failure propagates:
     * the rung that calls this is about to delete the rootfs the workspace lives in, and losing the
     * user's projects to an IO hiccup is the one outcome worth failing a repair over.
     */
    private suspend fun parkWorkspaceForRebuild() {
        if (!workspace.exists() || workspace.fileCount() <= 0) return
        workspace.snapshotTo(backupFile)
    }

    /**
     * Whether a rebuild could plausibly fix [failure] — the gate between "this rootfs is broken" and
     * "this rootfs cannot be repaired right now".
     *
     * The failures this refuses are the ones the *environment* owns: no network, no DNS, a full disk,
     * a mirror that refuses or serves an index whose signature does not verify, a step that ran out
     * of time, a clock that disagrees with the archive's timestamps, an archive that no longer matches
     * its pin, a process the system killed, an app runtime that is not there. A deeper rung cannot
     * touch any of them — they all read the same network, the same disk and the same device — and the
     * deepest one would rewrite a working base system to no purpose, which on a metered connection or
     * a nearly-full device leaves the user worse off than the failure did. Everything else, including
     * every failure whose evidence is inside the rootfs (a missing program, a broken package database,
     * proot's own exit 127, a lock an interrupted run left behind), passes: those are what the ladder
     * is for.
     *
     * The message prefixes are the same contracts the taxonomy reads ([RUNTIME_STORAGE_PREFIX],
     * [DISK_FULL_PREFIX]), checked along the cause chain as well as at the top, because a failure
     * that has been wrapped is still the failure.
     *
     * Internal rather than private so the gate can be tested as the table it is — one test per
     * failure type against its verdict — instead of only through a ladder that has to reach the type
     * by making something fail for real.
     */
    internal fun aRebuildCouldFix(failure: Throwable): Boolean {
        var seen: Throwable? = failure
        var depth = 0
        while (seen != null && depth++ < MAX_CAUSE_DEPTH) {
            if (seen is PinnedArchiveUnavailable) return false
            val message = seen.message ?: ""
            if (message.startsWith(RUNTIME_STORAGE_PREFIX) || message.startsWith(DISK_FULL_PREFIX)) return false
            seen = seen.cause
        }
        if (failure !is UserspaceFailure) return true
        return when (failure) {
            // The one type here whose verdict is not a property of the type at all, because the type
            // carries the measurement rather than a cause: the report says which field failed, so the
            // verdict is read out of the report, inverted.
            //
            // An *unsound* userspace — a missing program, a package database that will not open, a
            // lock path nothing can clear — is precisely what the deeper rungs are for: the overlay
            // re-extracts the base system and the reinstall builds it again, and both genuinely reach
            // those. That is a `true`, and it is the common case.
            //
            // A userspace that is sound except for the network is the opposite, and it is the case
            // this arm exists for. Nothing on this ladder can move a resolver or a connection: the
            // setup rung just failed on the same network, the archive rungs read it too, and the
            // deepest one would spend thirty megabytes of a connection that is not there to rewrite a
            // base system the probe has *just said is fine*. So it is a `false`, the rung rethrows,
            // and the user is told the one true thing — the network, not Ubuntu.
            is UserspaceFailure.GuestUnhealthy -> !failure.report.sound

            is UserspaceFailure.Offline,
            is UserspaceFailure.DnsUnresolved,
            is UserspaceFailure.MirrorUnreachable,
            is UserspaceFailure.RepositoryUnsigned,
            // The base system's own archive, which is what a rebuild is made of: there is no rung
            // below this one that does not read it, so the ladder would spend its last thirty
            // megabytes fetching the bytes that just failed to arrive. The installer's own
            // [PinnedArchiveUnavailable] is the same verdict reached one layer down, and the
            // chain-walk at the top of this function is what catches it there.
            is UserspaceFailure.ArchiveUnavailable,
            is UserspaceFailure.DiskFull,
            is UserspaceFailure.StepTimedOut,
            // The device's clock, which nothing inside the rootfs can move: apt's index reads as
            // expired (or as not valid yet) because the phone's date is wrong, and the deepest rung
            // would spend thirty megabytes and a base-system rewrite to reach the same sentence.
            is UserspaceFailure.ClockSkew,
            // The device, not the userspace: a kill by the system's low-memory killer or a crash is
            // an answer about the phone's memory or about a binary that segfaulted, and the deepest
            // rung is 30 MB of download and extraction that ends the same way. 137 in particular is
            // the one failure where a rebuild leaves the user worse off — the memory it needs is the
            // memory that was already gone.
            is UserspaceFailure.KilledBySignal,
            // The app's own runtime is what is missing (a wrong-ABI split, a half-updated app), so no
            // amount of writing the rootfs supplies it. See [ProotRuntime]'s loader check.
            is UserspaceFailure.NativeRuntimeMissing,
            // A device that cannot fork another pty: the rebuild forks them too.
            is UserspaceFailure.TooManyTerminals,
            -> false
            // Everything below is on the rootfs' side of the line — the failures the deeper rungs
            // are for. Each is named rather than swept up by an `else`, and that is the point: the
            // rule this function exists to keep is that *every* type has a verdict, and an `else`
            // would let the eighteenth failure type join the sealed class and become "rebuildable"
            // without anyone deciding that it was. That is the one mistake here that costs a user
            // thirty megabytes and a rewrite of a base system that was never broken, so the compiler
            // is made to ask the question instead. Adding a type to [UserspaceFailure] stops this
            // `when` compiling until its verdict is written down here.
            //
            // ProotLaunchFailed: exit 126/127/128 is the launcher's own answer — a program that is
            // not there — and putting a program back is what the deeper rungs do. A *hung* smoke
            // command arrives as the same type with exit -1, and it stays on this side deliberately:
            // proot heard from not at all is ambiguous between a device that is wedged (where the
            // rebuild is thirty megabytes that hang identically) and a file in the rootfs that hangs
            // the guest's own shell (where only a rebuild reaches it), and nothing this app can ask
            // tells the two apart. What bounds the cost is the ladder's shape rather than this line:
            // the rungs between here and the rebuild are file-level and cheap, so the expensive
            // answer is only reached by a rootfs that has already failed all of them.
            is UserspaceFailure.ProotLaunchFailed,
            // A broken package database is what `dpkg --configure -a` exists for.
            is UserspaceFailure.PackageDbBroken,
            // Rung L clears a lock *path* apt cannot open, which is the arm of this failure that no
            // amount of waiting fixes. The other arm — a lock something is holding — is not this
            // rung's to clear and is not on this line's account: it stays rebuildable because the
            // deeper rungs rewrite the files, including the one being held, so the ladder still ends
            // somewhere better than it started; and the sentence the user is shown for it names the
            // wait rather than a repair. See the type's own doc for the split.
            is UserspaceFailure.PackageLocksHeld,
            // Rung L clears the state the bad index lives in; nothing outside the rootfs is at fault.
            is UserspaceFailure.IndexHashMismatch,
            // Rung D's own last resort is the rebuild, and the archive's copy of the database is no
            // worse than the archive's copy of everything else.
            is UserspaceFailure.PackageDatabaseUnreadable,
            // A dpkg subprocess failing is the package's own script, which the repair pass re-runs.
            is UserspaceFailure.DpkgSubprocessFailed,
            // The rebuild re-extracts the whole tree, and that is what puts the directory back.
            is UserspaceFailure.GuestTmpUnwritable,
            -> true
        }
    }

    /**
     * What the user is told when every rung ran and the userspace is still broken. The last failure
     * is the one worth naming — the rungs above it were superseded by a deeper one, and the deepest
     * is the one that had the whole archive to work from.
     *
     * A typed failure stays typed: the controller renders its own sentence for those, and rewording
     * it here would fork one explanation into two. The classification reads the failure's *type*
     * before its prose ([UserspaceFailure.fromThrowable]), so the installer's own typed refusals
     * arrive with the sentence they were given rather than as the downloader's HTTP line.
     */
    private fun repairFailed(
        attempted: List<String>,
        failure: Throwable?,
    ): Throwable {
        failure?.let { UserspaceFailure.fromThrowable(it) }?.let { return it }
        return IOException(
            "The distribution could not be repaired: ${failure?.message ?: "every repair step failed"}" +
                " (tried: ${attempted.joinToString(", ")})",
            failure,
        )
    }

    private companion object {
        /**
         * The sentence a rung that ends with an unhealthy userspace is reported with. The probe's own
         * [HealthReport.describe] completes it, and it names the repair rather than the rung, because
         * which rung ran is the log's business and the user's business is only that it did not work.
         */
        const val HEALTH_FAILURE = "The distribution was repaired but still fails its health check"

        /**
         * How far down a cause chain [aRebuildCouldFix] looks before giving up. Three is deeper than
         * this code wraps — a typed failure wraps the IOException it classified, and nothing wraps
         * that — and a bound is what keeps a self-referential cause from spinning the check.
         */
        const val MAX_CAUSE_DEPTH = 4
    }

    /**
     * Removes the userspace entirely. With [keepWorkspace] the workspace is snapshotted to
     * [backupFile] first — and a snapshot failure aborts the uninstall, because losing the user's
     * projects to an IO hiccup is exactly the failure the keep option exists to prevent. Without
     * it, the workspace and any earlier backup are deleted too.
     */
    suspend fun uninstall(keepWorkspace: Boolean) =
        transition.withLock {
            val current = _state.value
            check(current !is LinuxUserspaceState.Installing && current !is LinuxUserspaceState.Stopping) {
                "Uninstall is not possible while $current"
            }
            withContext(Dispatchers.IO) {
                processes.closeAll()
                if (keepWorkspace && workspace.exists() && workspace.fileCount() > 0) {
                    workspace.snapshotTo(backupFile)
                }
                if (!keepWorkspace) {
                    backupFile.delete()
                }
                installer.deleteRootfs()
                // proot's temp dir holds its glue symlinks; NOFOLLOW so the sweep cannot chase one out.
                deleteTreeNoFollow(runtime.tmpDir)
                stateFile().delete()
                // The account registry lives beside the state file and is taken by the same
                // uninstall: it describes the accounts of an install that no longer exists, and a
                // leftover here would re-project stale accounts into the next install's rootfs on
                // its first start — the registry is non-empty, so [reprojectAccounts] would treat
                // them as the source of truth to enforce.
                storage.accountsFile.delete()
                // The distribution's mirror memo lives beside the rootfs, not inside it, so it
                // survives deleteRootfs — but it describes an install that no longer exists, and a
                // leftover here is why a "removed entirely" root still shows bytes in use.
                distribution.clearLastGoodMirror()
                // Belt under the not-while-Installing check: a lock left by any path is gone with
                // everything else, so the next install starts from a clean slate.
                storage.releaseInstallLock()
                _lastHealth.value = null
                _state.value = LinuxUserspaceState.NotInstalled
            }
        }

    /**
     * Runs the health probe on demand and records it. A failing probe on a Stopped userspace moves
     * the state to NeedsRepair (the card disappears — it shows only when healthy); a failing probe
     * on a Running one does *not* stop anything, because live sessions may still be fine and Stop
     * is the user's call.
     *
     * A probe that cannot run at all is not a verdict, and it is still recorded: the Stopped
     * userspace moves to NeedsRepair and the throwable is rethrown, exactly as [start] does it.
     */
    suspend fun refreshHealth(): HealthReport =
        transition.withLock {
            // Under the same mutex as every transition: a refresh racing a Start would otherwise
            // record a verdict about a userspace whose state changed underneath it.
            val health =
                try {
                    distribution.healthProbe()
                } catch (c: CancellationException) {
                    // Same rule as [noteSessionEnded]'s probe: a refresh the caller walked away from says
                    // nothing about the userspace, so it moves nothing.
                    throw c
                } catch (t: Throwable) {
                    // A probe that cannot even run — proot refused to spawn — is the same case [start]
                    // answers, and for the same reason: it is a userspace that is broken, not a refresh
                    // that was inconclusive. Left unrecorded it was the one *failure* this method could not
                    // express, so the settings screen's Verify button answered a userspace it cannot start
                    // by leaving the card exactly as it was, with Repair offered nowhere — the very state
                    // [start] refuses to leave a user in. Rethrown rather than swallowed, because the
                    // caller's error line is where the reason belongs; the state is already NeedsRepair.
                    if (_state.value is LinuxUserspaceState.Stopped) {
                        _state.value = LinuxUserspaceState.NeedsRepair(t.message ?: t.javaClass.simpleName)
                    }
                    throw t
                }
            _lastHealth.value = health
            if (!health.healthy && _state.value is LinuxUserspaceState.Stopped) {
                _state.value = LinuxUserspaceState.NeedsRepair(health.describe())
            }
            health
        }

    /**
     * A local terminal session ended with the guest's own shell missing, which the manager has to be
     * told because nothing else would conclude it: a shell that exits is not a fault as far as the tab
     * is concerned ([SessionEnd.isFault]), so the ending lands as DISCONNECTED, the userspace stays
     * Running, and the host card goes on offering a terminal that cannot open while the Repair that
     * would fix it is never offered at all. That is the failure this closes: exit 127 from a pty the
     * app forked means proot ran and the program it was asked for was not in the rootfs, and no
     * ending an SSH session can produce means that about *this* userspace.
     *
     * Three conditions, and they are the same three the class's own reasoning about a Running
     * userspace implies (see [refreshHealth], which deliberately leaves a running environment alone):
     * the ending has to blame the userspace ([sessionEndBlamesUserspace]), no other local session may
     * still be live — a sibling terminal that is still typing is proof the environment works, whatever
     * this one exit says — and the environment has to be unsound on its own account. Only when all
     * three hold does the state become NeedsRepair, and the probe is what keeps a user who typed a
     * command that does not exist, or `exit 127` by hand, from being told their environment is broken:
     * it passes, and the userspace stays exactly as it was.
     *
     * "On its own account" is [HealthReport.sound] and not [HealthReport.healthy], and a probe that
     * cannot run at all counts against the environment rather than for it — both stated at the two
     * places below, because both are the kind of difference that only shows up on the device that
     * has them.
     *
     * The probe runs here rather than being left to Repair's first rung, because by then the user has
     * pressed a button and the answer is already needed: a card that offers Repair for a healthy
     * userspace is its own kind of lie.
     */
    suspend fun noteSessionEnded(
        sessionKey: String,
        end: SessionEnd,
    ) = transition.withLock {
        if (!sessionEndBlamesUserspace(end)) return@withLock
        val current = _state.value
        if (current !is LinuxUserspaceState.Running && current !is LinuxUserspaceState.Starting) {
            return@withLock
        }
        val live = processes.liveCountExcept(sessionKey)
        if (live > 0) {
            diagnostics.record(
                UserspaceDiagnosticCategory.ROOTFS,
                "a terminal session ended with exit 127, but $live other session(s) are still open",
                detail = "the environment is in use, so the ending was not treated as its verdict",
            )
            return@withLock
        }
        // The probe is the only one of the three conditions that can *fail* rather than answer: it
        // forks proot, so a userspace whose runtime will not start — which is what exit 127 may be
        // saying — throws here. Uncaught it escaped onto the caller's scope (a plain
        // `launch` on `Dispatchers.IO`, no handler), and a throwable nothing catches on a bare
        // coroutine thread is the app's death, from a health check. A probe that cannot run is
        // therefore read as the disagreement it is: the ending stands, and the sentence is the
        // throwable's own, which is the same treatment [start] gives it.
        val health =
            try {
                distribution.healthProbe()
            } catch (c: CancellationException) {
                // The scope went away mid-probe (the screen closed, the ViewModel was cleared). That is
                // not the environment disagreeing with anything, so it is not evidence — the throwable
                // travels on and the ending is simply not acted on.
                throw c
            } catch (t: Throwable) {
                val detail = t.message ?: t.javaClass.simpleName
                diagnostics.record(
                    UserspaceDiagnosticCategory.ROOTFS,
                    "a terminal session ended with exit 127 and the health check could not run",
                    detail = detail,
                )
                _state.value = LinuxUserspaceState.NeedsRepair(detail)
                return@withLock
            }
        _lastHealth.value = health
        // `sound`, not `healthy`, and the difference is the whole point of this condition: the
        // userspace can be condemned only for something a Repair could have put right, and the one
        // field [HealthReport.healthy] adds is the network — which no repair of this rootfs fixes,
        // and which a session that ended with exit 127 says nothing about. On [HealthReport.healthy]
        // an offline device had its working environment replaced by "DNS does not resolve" the
        // moment one shell ended badly, and Repair would have been offered to fix the resolver the
        // reading was already complaining about. Same split as the ladder's own local-rung stop:
        // see [repairLadder]'s note on [HealthReport.sound].
        if (health.sound) {
            diagnostics.record(
                UserspaceDiagnosticCategory.ROOTFS,
                "a terminal session ended with exit 127; the environment itself is still sound",
                detail = health.describe(),
            )
            return@withLock
        }
        diagnostics.record(
            UserspaceDiagnosticCategory.ROOTFS,
            "a terminal session ended with exit 127 and the health check now fails",
            detail = health.describe(),
        )
        _state.value = LinuxUserspaceState.NeedsRepair(health.describe())
    }

    // ------------------------------------------------------------------ internals

    private fun requireIdleForInstall() {
        val current = _state.value
        check(
            current is LinuxUserspaceState.NotInstalled || current is LinuxUserspaceState.NeedsRepair,
        ) {
            "an install is only possible from Not Installed or Needs Repair, not $current"
        }
    }

    /**
     * Where a failed install/repair lands: a rootfs that extracted is a repairable install (setup
     * can resume from it), anything less is a clean Not Installed.
     */
    private fun failureState(t: Throwable): LinuxUserspaceState =
        if (installer.isExtracted()) {
            LinuxUserspaceState.NeedsRepair(t.message ?: t.javaClass.simpleName)
        } else {
            LinuxUserspaceState.NotInstalled
        }

    private fun stateFile(): File = storage.stateFile

    /**
     * The constructor's state: persisted facts checked against the filesystem, so a crash, a
     * cleared directory or a stale flag can never present as a healthy install.
     */
    private fun initialState(): LinuxUserspaceState {
        val props = readStateFile() ?: return LinuxUserspaceState.NotInstalled
        if (props.getProperty("installing") == "true") {
            // The last run never reached its finally: whatever is on disk — a half-extracted
            // staging tree, a rootfs that setup never finished with — is not a system to present
            // as anything but repairable.
            return LinuxUserspaceState.NeedsRepair("a previous install was interrupted")
        }
        if (props.getProperty("installed") != "true" || props.getProperty("distroId") != distro.id) {
            return LinuxUserspaceState.NotInstalled
        }
        return if (installer.isExtracted() && distribution.isConfigured()) {
            LinuxUserspaceState.Stopped
        } else {
            LinuxUserspaceState.NeedsRepair("the installed files are incomplete")
        }
    }

    private fun readStateFile(): Properties? {
        val file = stateFile()
        if (!file.isFile) return null
        return runCatching {
            file.inputStream().use { input ->
                Properties().apply { load(input) }
            }
        }.getOrNull()
    }

    private fun writeInstalledState() {
        rootDir.mkdirs()
        val props = Properties()
        props.setProperty("installed", "true")
        props.setProperty("distroId", distro.id)
        props.setProperty("installedAtMs", clock().toString())
        stateFile().outputStream().use { output -> props.store(output, "Eclipse SSH Linux userspace") }
    }

    /**
     * Records that an install/repair run is in flight — the fact [initialState] reads back after
     * a crash to refuse presenting the leftovers as anything but NeedsRepair. Merged into
     * whatever state is already on disk, so a repair of an installed system does not erase the
     * installed fact it is trying to restore.
     */
    private fun writeInstallingMarker(phase: String) {
        rootDir.mkdirs()
        val props = readStateFile() ?: Properties()
        props.setProperty("installing", "true")
        props.setProperty("distroId", distro.id)
        props.setProperty("phase", phase)
        props.setProperty("startedAtMs", clock().toString())
        stateFile().outputStream().use { output -> props.store(output, "Eclipse SSH Linux userspace") }
    }

    /**
     * What a failed install/repair run leaves behind. A rootfs that extracted stays — the next
     * attempt's extraction guard resumes from it. A run that produced nothing reclaims its
     * staging tree while keeping the verified tarball (the retry resumes instead of
     * re-downloading) and drops the state file. Both clear the installing marker, so the next
     * construction reads the failure as it was, not as an interruption.
     */
    private fun onFailedInstallRun() {
        if (installer.isExtracted()) {
            clearInstallingMarker()
        } else {
            installer.reclaimFailedExtraction()
            stateFile().delete()
        }
    }

    /** Removes the in-flight marker, preserving any installed fact recorded before the run. */
    private fun clearInstallingMarker() {
        val props = readStateFile() ?: return
        props.remove("installing")
        props.remove("phase")
        props.remove("startedAtMs")
        if (props.getProperty("installed") == "true") {
            stateFile().outputStream().use { output -> props.store(output, "Eclipse SSH Linux userspace") }
        } else {
            stateFile().delete()
        }
    }

    private fun RootfsInstaller.Progress.toInstallStep(): LinuxInstallStep =
        when (this) {
            is RootfsInstaller.Progress.Downloading -> LinuxInstallStep.Downloading(received, total, paused)
            is RootfsInstaller.Progress.Verifying -> LinuxInstallStep.Verifying
            is RootfsInstaller.Progress.Extracting -> LinuxInstallStep.Extracting(entries, fraction = fraction)
        }

    /**
     * Which halves this run will traverse, decided before either half can consume the answer:
     * a rootfs already on disk and complete means the download, the verification and the extraction
     * are not work this run has to do, and [LinuxInstallProgress] renormalizes its ladder so the
     * percentage starts where the work does.
     */
    private fun installPlan(): InstallPlan = if (installer.isExtracted()) InstallPlan.SETUP_ONLY else InstallPlan.FULL

    /**
     * The second half of both [install] and [repair]: the setup pipeline for real, then the health
     * check, emitting the install state — and its percentage — as each step lands.
     *
     * Shared rather than duplicated, because the progress a user watches must not depend on which
     * verb brought them here; the two callers disagree about one thing, the sentence a failed health
     * check is reported with, and that is the parameter.
     *
     * @param healthFailure the start of the message a failing health check is reported with; the
     *   probe's own [HealthReport.describe] completes it
     * @param extras the optional packages this run installs beyond the base system. Passed through
     *   from [install] and empty everywhere else — a repair restores what is broken, and the extras
     *   are not broken: they are either on disk already, or the user's own to add. Repairing a
     *   userspace must not re-download a toolchain on a metered connection because a *previous*
     *   install was told to.
     * @param accounts the guest accounts this run creates, passed through from [install] and empty
     *   everywhere else, for the same reason `extras` is: a repair restores what is broken, and the
     *   accounts are not broken — they are in the registry already, and the ladder's re-apply
     *   ([reapplyAccounts]) puts them back into any rootfs a rung rewrote. Repairing a userspace
     *   must not re-create accounts the user deleted on purpose.
     * @throws UserspaceFailure.GuestUnhealthy when the health check fails — the install is not done
     *   until the environment has been proven usable, and a report that says otherwise would be the
     *   exact "it installed" / "it works" conflation the pipeline exists to refuse. Typed rather
     *   than thrown as prose so the ladder's gate can read *which* field failed and refuse a rebuild
     *   for a complaint a rebuild cannot answer
     */
    private suspend fun setUpAndVerify(
        plan: InstallPlan,
        healthFailure: String,
        extras: List<OptionalPackage> = emptyList(),
        accounts: List<LinuxAccountRequest> = emptyList(),
    ): SetupReport {
        // The step the progress line belongs to: onStep and onProgress arrive as separate callbacks,
        // and the emitted state must carry both. The within-step fraction is the *highest* apt has
        // reported for the current step, never the latest: apt redraws its bar many times a second
        // for its own reasons, and a bar that walked backwards would read as a step being undone.
        var setupStep = SetupStep.REGISTER_USER
        var setupDetail: String? = null
        var setupWithin: Float? = null
        val report =
            distribution.setup(
                onStep = { step ->
                    setupStep = step
                    // Cleared, not carried: the previous step's line and its 90% both describe work
                    // that is over, and leaving either standing would attribute it to this step.
                    setupDetail = null
                    setupWithin = null
                    _state.value = LinuxUserspaceState.Installing(LinuxInstallStep.SettingUp(step), plan)
                },
                onProgress = { line ->
                    // Conflated by the StateFlow: a burst of apt lines collapses to the newest, which is
                    // exactly the line a watcher wants to see.
                    setupWithin = maxOf(setupWithin ?: 0f, aptProgressFraction(line) ?: 0f).takeIf { it > 0f }
                    setupDetail = progressDetail(line) ?: setupDetail
                    _state.value =
                        LinuxUserspaceState.Installing(
                            LinuxInstallStep.SettingUp(setupStep, setupDetail, setupWithin),
                            plan,
                        )
                },
                extras = extras,
                accounts = accounts,
            )
        storage.updateInstallLockPhase("health")
        _state.value = LinuxUserspaceState.Installing(LinuxInstallStep.VerifyingHealth, plan)
        val health = distribution.healthProbe()
        _lastHealth.value = health
        if (!health.healthy) throw UserspaceFailure.GuestUnhealthy(health, healthFailure)
        return report
    }

    /**
     * [setUpAndVerify], and one bounded attempt to put the userspace right *in place* before the
     * failure is handed to the user.
     *
     * The install is supposed to finish on its own and be usable when it does. When the health check
     * is the only thing standing in the way — a lock path apt cannot open, a temporary directory
     * nothing can write to, a package database that will not parse, a base file the kept archive can
     * supply — everything needed to fix it is already on the device, and the alternative is an
     * install that reports failure and a user who is told to press a button. So the failures the
     * in-place rungs answer are answered here, and only what is left over is a failure.
     *
     * Three things bound it, and each is deliberate:
     *
     * - **Once.** There is no loop: a second pass over remedies that just ran would repeat the same
     *   work for the same verdict, and the ladder is the place for trying harder.
     * - **Never [distribution]'s setup again.** The setup pipeline is not step-gated — it re-runs
     *   `apt-get update` and the base packages on every call — so re-entering it to answer a probe a
     *   file-level remedy can answer would spend tens of megabytes of the user's connection. The
     *   remedies below touch files, not the network.
     * - **The full gate, not [HealthReport.sound].** The ladder stops early on `sound`, because a
     *   repair is about the rootfs and may legitimately run with no network. An install is not: it
     *   has just used the network, and "'installed' and 'works' are the same fact" is the promise the
     *   card is shown under. So a healed install has to pass what an untouched one has to pass.
     *
     * @throws UserspaceFailure.GuestUnhealthy the original verdict, when the remedies did not change
     *   it — the user sees the sentence they would have seen anyway, and the state stays NeedsRepair
     */
    private suspend fun setUpVerifyAndHeal(
        plan: InstallPlan,
        healthFailure: String,
        extras: List<OptionalPackage> = emptyList(),
        accounts: List<LinuxAccountRequest> = emptyList(),
    ): SetupReport {
        val healing = mutableListOf<String>()
        val report =
            try {
                setUpAndVerify(plan, healthFailure, extras, accounts)
            } catch (unhealthy: UserspaceFailure.GuestUnhealthy) {
                healing += "the health check failed, so the userspace was repaired in place rather than " +
                    "reporting the install as failed"
                healInPlace(healing)
                val health = distribution.healthProbe()
                _lastHealth.value = health
                if (!health.healthy) throw unhealthy
                return SetupReport(healing)
            }
        return SetupReport(report.warnings + healing)
    }

    /**
     * The remedies an install can apply to itself, in the ladder's own order, reusing the ladder's
     * own steps.
     *
     * Each is guarded on its own, and the guard is not decoration: a heal runs *after* a failure, so
     * anything it threw would replace an honest verdict with a smaller one. What a remedy could not
     * do belongs in [warnings], beside what it did.
     *
     * The last one is gated on the archive being here rather than on anything about the failure,
     * because that gate is what makes it local. An install has just fetched and verified it and keeps
     * it for repair, so the gate is satisfied in the ordinary case; without it this call is a
     * download, and a heal that needs the network is not a heal.
     */
    private suspend fun healInPlace(warnings: MutableList<String>) {
        try {
            restoreLocalState(warnings)
        } catch (t: Throwable) {
            warnings += healWarning("clearing the package-manager locks and the guest's temporary state", t)
        }
        try {
            restorePackageDatabase(warnings)
        } catch (t: Throwable) {
            warnings += healWarning("restoring the package database", t)
        }
        if (installer.pinnedArchiveOnDisk()) {
            try {
                restoreDamaged(warnings)
            } catch (t: Throwable) {
                warnings += healWarning("restoring the base files the archive still has", t)
            }
        }
    }

    /** One remedy that did not finish, said in the same breath as the ones that did. */
    private fun healWarning(
        what: String,
        t: Throwable,
    ): String = "$what did not finish: ${t.message ?: t.javaClass.simpleName}"

    // ------------------------------------------------------------------ guest accounts

    /**
     * Re-projects the registry's accounts into the rootfs — the idempotent direction of the
     * registry-is-truth design: [AccountFiles.project] compares the desired documents with what is
     * on disk and writes only what differs, so this is a no-op on a rootfs that is already right,
     * and a full re-projection on one whose `/etc` files were overwritten, and it costs one read of
     * three small files when there is nothing to do. Guarded on the registry holding something: an
     * install that created no accounts has nothing to project, and the guard is what keeps [start]
     * — which calls this on every start — from touching a rootfs that never asked for accounts.
     *
     * Throws when the rootfs's account files are missing or cannot be written — [AccountFiles.project]
     * says so by name rather than repairing a corrupt file it did not write. The callers that run
     * this on a possibly-broken rootfs ([start], the ladder's [reapplyAccounts]) wrap it; the
     * mutation paths below let it through, because a mutation that could not reach the files has
     * not finished.
     */
    private fun reprojectAccounts() {
        if (accountRegistry.isEmpty()) return
        AccountFiles.project(
            runtime.rootfsDir,
            accountRegistry.list(),
            distribution.sudoGroup,
            distribution.sudoGroupGid,
            distribution.guestShell,
        )
    }

    /**
     * Re-applies the registry's accounts after a rung that wrote archive members over the rootfs,
     * best-effort: a rung that re-applied nothing has still done its work, and the accounts are
     * still in the registry for the next start's re-projection, so a failure here is a warning
     * beside the rung's own rather than a repair that failed over files the next start would put
     * back anyway. [RuntimeStorageManager]'s lock discipline is already this rung's — the ladder
     * runs under the install lock [repair] took — so there is nothing to take here.
     */
    private fun reapplyAccounts(
        warnings: MutableList<String>,
        rung: String,
    ) {
        if (accountRegistry.isEmpty()) return
        runCatching { reprojectAccounts() }.onFailure { t ->
            warnings += "guest accounts could not be re-applied after $rung: ${t.message ?: t.javaClass.simpleName}"
            distribution.diagnostics.record(
                UserspaceDiagnosticCategory.ROOTFS,
                "guest accounts re-apply failed after $rung",
                detail = t.message ?: t.javaClass.simpleName,
            )
        }
    }

    /**
     * The state gate every account mutation shares: the userspace must be installed and not
     * mid-flight. [LinuxUserspaceState.Stopped] and [LinuxUserspaceState.Running] are the two
     * states in which the rootfs is a userspace this app vouches for; a NeedsRepair rootfs is what
     * Repair is for, and an Installing one is mid-sentence about its own /etc files.
     */
    private fun requireInstalledForAccounts() {
        val current = _state.value
        check(current is LinuxUserspaceState.Stopped || current is LinuxUserspaceState.Running) {
            "guest accounts can only be managed on an installed userspace, not $current"
        }
    }

    /**
     * Creates the guest accounts [requests] names: validate, hash, register in the registry, and
     * project the three `/etc` files and the homes — the post-install half of the surface the
     * install dialog's CREATE_ACCOUNTS step runs, sharing [prepareAccounts] and
     * [AccountFiles.project] with it so the two cannot drift into creating accounts differently.
     *
     * All-or-nothing at the registry level: the first request that breaks a rule throws its
     * [AccountError] and nothing is registered (see [prepareAccounts]), so a dialog that half
     * worked can be corrected and retried without colliding with itself.
     *
     * @throws AccountError when any request breaks a validation rule
     * @throws IllegalStateException from any state but Stopped/Running, or when another process
     *   holds the install lock
     */
    suspend fun createAccounts(requests: List<LinuxAccountRequest>): List<GuestAccount> =
        transition.withLock {
            requireInstalledForAccounts()
            // The install lock, not a second mechanism: an account mutation writes the same /etc
            // files a repair's archive rungs write, and the lock is what the whole feature already
            // agrees means "one userspace operation at a time".
            storage.acquireInstallLock(distro.id, "accounts")
            try {
                val created = prepareAccounts(runtime.rootfsDir, accountRegistry, requests)
                reprojectAccounts()
                created
            } finally {
                storage.releaseInstallLock()
            }
        }

    /**
     * Re-projects the registry's accounts into the rootfs on demand — the management screen's
     * "make the rootfs say what the registry says" button, and the same idempotent operation
     * [start] runs guarded. A no-op when the registry holds nothing; throws when the rootfs's
     * account files cannot be written, because a projection that could not reach the files has
     * not projected them.
     */
    suspend fun applyAccounts() =
        transition.withLock {
            requireInstalledForAccounts()
            storage.acquireInstallLock(distro.id, "accounts")
            try {
                reprojectAccounts()
            } finally {
                storage.releaseInstallLock()
            }
        }

    /**
     * Removes a guest account: the registry entry, its lines in the three `/etc` files, and its
     * home. The registry drop and the file drop are two operations and the second runs even when
     * the first found nothing to drop — a removal that failed half way (the process died between
     * the two, or the file writes were refused) is retried by the same call, and an "already gone"
     * registry entry must not skip the file cleanup that would leave a stale login behind. The
     * home goes with it: an account's home holds nothing the account itself can reclaim once the
     * name is gone.
     *
     * @return whether anything was removed — true when the name was in the registry or in the
     *   rootfs's files; false for a name that was in neither, which the management screen reports
     *   as "already gone" rather than as a failure
     * @throws IllegalStateException from any state but Stopped/Running, or when another process
     *   holds the install lock
     */
    suspend fun removeAccount(username: String): Boolean =
        transition.withLock {
            requireInstalledForAccounts()
            storage.acquireInstallLock(distro.id, "accounts")
            try {
                val removedFromRegistry = accountRegistry.remove(username)
                val removedFromFiles =
                    AccountFiles.removeFromFiles(runtime.rootfsDir, username, distribution.sudoGroup)
                removedFromRegistry || removedFromFiles
            } finally {
                storage.releaseInstallLock()
            }
        }

    /**
     * Sets a guest account's password: the plaintext is hashed here with a fresh salt — two sets
     * of the same password must not produce the same hash, or the registry would reveal that the
     * password was reused — the registry records the hash and the day, and the projection puts the
     * new hash into `/etc/shadow`. The floor [validateNewAccount] enforces applies here too: a
     * password change on an account that already exists has already cleared every name rule, and
     * the one rule that can still break is this one.
     *
     * @throws AccountError.PasswordTooShort when the password is below the floor
     * @throws IllegalStateException when the name is not registered, or from any state but
     *   Stopped/Running, or when another process holds the install lock
     */
    suspend fun setPassword(
        username: String,
        password: String,
    ) = transition.withLock {
        requireInstalledForAccounts()
        requirePasswordLength(password)
        storage.acquireInstallLock(distro.id, "accounts")
        try {
            val hash = PasswordHasher.hash(password)
            check(accountRegistry.setPassword(username, hash, daysSinceEpoch())) {
                "no guest account '$username' is registered"
            }
            reprojectAccounts()
        } finally {
            storage.releaseInstallLock()
        }
    }

    /**
     * Turns a guest account's elevation on or off: the registry flag, and the projection that puts
     * the name on or off the family's elevation group line — the group the family's sudoers acts
     * on. Idempotent, and a no-op in the sense that matters (the group line is already right)
     * whenever the flag is set to what it already was.
     *
     * @throws IllegalStateException when the name is not registered, or from any state but
     *   Stopped/Running, or when another process holds the install lock
     */
    suspend fun setSudo(
        username: String,
        enabled: Boolean,
    ) = transition.withLock {
        requireInstalledForAccounts()
        storage.acquireInstallLock(distro.id, "accounts")
        try {
            check(accountRegistry.setSudo(username, enabled)) {
                "no guest account '$username' is registered"
            }
            reprojectAccounts()
        } finally {
            storage.releaseInstallLock()
        }
    }

    /**
     * The registry's accounts, sorted by username — what the management screen lists. A plain read
     * of the registry file, not a probe of the rootfs: the registry is the source of truth, and a
     * rootfs whose projection has drifted is corrected by the next [applyAccounts] or [start], not
     * by this list.
     */
    fun listAccounts(): List<GuestAccount> = accountRegistry.list()
}

/**
 * Whether a session ending is evidence about the *userspace* rather than about the session.
 *
 * Exactly one ending is, and it is not the one an eye would pick: not a fault ([SessionEnd.isFault]),
 * which is a tab's distinction and puts a killed shell in the same bucket as a broken one, but exit
 * 127 with no signal — the status a proot child leaves when the program it was asked to run is not in
 * the rootfs. A missing `bash`, a missing `sh`, a startup program `dpkg` needs that is not there: that
 * is exactly the damage the repair ladder's deeper rungs exist for, and it is invisible to every other
 * part of the app — the shell "ran and exited", so the tab says DISCONNECTED, and nothing reports the
 * environment as broken while every new terminal fails the same way.
 *
 * The endings deliberately *not* included, and why the line is drawn here rather than at "any fault":
 *
 *  - a signal death — 137 (the low-memory killer) above all — is the device's answer, not the
 *    rootfs's. Treating it as evidence would send the user to Repair over a userspace that is
 *    intact, and the probe that adjudicates forks another proot into the same shortage of memory.
 *  - an ordinary exit (`exit`, `exit 1`, a shell script that finished) is a session doing what it was
 *    asked, and `exit 127` typed by hand is indistinguishable from the damage by the status alone:
 *    the health probe is what tells them apart, and this predicate is only the first of the three
 *    conditions [LinuxUserspaceManager.noteSessionEnded] requires before it concludes anything.
 *  - every other [SessionEnd] is about a transport, and a local pty has none.
 *
 * A top-level function rather than a method because both sides need it and neither owns the other:
 * MainViewModel decides whether a session ending is worth reporting, and the manager decides what to
 * do about it, and a rule that lived in one of them would be re-derived — or drift — in the other.
 */
internal fun sessionEndBlamesUserspace(end: SessionEnd): Boolean =
    when (end) {
        is SessionEnd.ShellEnded -> end.signal == null && end.status == GUEST_SHELL_MISSING
        else -> false
    }

/**
 * Exit 127, the status of a child whose program could not be executed.
 *
 * Named rather than repeated, because it means two different things in this feature and only one of
 * them is this: `ProotLaunchFailed` carries it as "the launcher could not start" for a non-interactive
 * command, and here it is the interactive ending that says the same thing about a pty — proot ran,
 * and the program it was told to run was not there.
 */
internal const val GUEST_SHELL_MISSING = 127

/**
 * The userspace's lifecycle states. Every state is observable by the UI; the card shows only for
 * Stopped/Starting/Running with a healthy probe, and the settings screen renders all of them.
 */
sealed interface LinuxUserspaceState {
    /** Nothing installed; the settings screen offers Install (or shows a pending backup hint). */
    data object NotInstalled : LinuxUserspaceState

    /**
     * An install or repair is in progress; [step] is the current phase for the progress display,
     * and [plan] says which halves this run traverses so its percentage starts where its work
     * does. Both default to the whole pipeline, which is what a caller that has nothing to say
     * about either means.
     */
    data class Installing(
        val step: LinuxInstallStep,
        val plan: InstallPlan = InstallPlan.FULL,
    ) : LinuxUserspaceState

    /** Installed and verified but not held open; Start opens it. */
    data object Stopped : LinuxUserspaceState

    /** Verifying before declaring the runtime active. */
    data object Starting : LinuxUserspaceState

    /** Held open; sessions may exist, and closing them does not end this state. */
    data class Running(
        val sinceMs: Long,
    ) : LinuxUserspaceState

    /** Tearing down every session before returning to Stopped. */
    data object Stopping : LinuxUserspaceState

    /** Installed but not working; [detail] names the failure. Repair is the way out. */
    data class NeedsRepair(
        val detail: String,
    ) : LinuxUserspaceState
}

/** The phases of [LinuxUserspaceState.Installing], mapped from the installer's and setup's own progress. */
sealed interface LinuxInstallStep {
    /**
     * Downloading; [received] of [total] bytes. [paused] names a transfer parked by the user's
     * pause: the fragment on disk is what the number shows, and the resume continues from it —
     * the same install call, not a second pipeline.
     */
    data class Downloading(
        val received: Long,
        val total: Long,
        val paused: Boolean = false,
    ) : LinuxInstallStep

    data object Verifying : LinuxInstallStep

    /** [fraction] of the tarball read, 0 to 1, when the file would report its length. */
    data class Extracting(
        val entries: Int,
        val fraction: Float? = null,
    ) : LinuxInstallStep

    /**
     * A setup step is running. [detail], when present, is the newest output line of the command
     * behind the step — a slow-but-alive `apt-get update` shows "Get: 47 …" moving instead of a
     * label that could be wedged for all the user can tell. [fraction] is how far the step says it
     * has got, 0 to 1, for the steps that can measure themselves.
     */
    data class SettingUp(
        val step: SetupStep,
        val detail: String? = null,
        val fraction: Float? = null,
    ) : LinuxInstallStep

    data object VerifyingHealth : LinuxInstallStep
}

/**
 * The whole install's percentage for a state, 0 to 100 — what the Ubuntu window, the host list and
 * the foreground notification all show.
 *
 * An extension on the state rather than a second call to [LinuxInstallProgress]: the step and the
 * plan that qualify each other travel together, and every renderer that took the step alone would
 * have to be handed the plan as well and could quietly be given the wrong one.
 */
val LinuxUserspaceState.Installing.percent: Int
    get() = LinuxInstallProgress.percent(step, plan)
