package dev.eclipse.ssh.background

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import dagger.hilt.android.AndroidEntryPoint
import dev.eclipse.ssh.MainActivity
import dev.eclipse.ssh.R
import dev.eclipse.ssh.di.LinuxUserspaceGraph
import dev.eclipse.ssh.linux.LinuxDistro
import dev.eclipse.ssh.linux.LinuxInstallStep
import dev.eclipse.ssh.linux.LinuxUserspaceState
import dev.eclipse.ssh.linux.LocalLinuxHost
import dev.eclipse.ssh.linux.SetupStep
import dev.eclipse.ssh.linux.percent
import dev.eclipse.ssh.presentation.linux.LinuxUserspaceController
import dev.eclipse.ssh.presentation.linux.holdsProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Holds the app process — and with it every forked proot shell — at foreground importance while
 * the local Ubuntu userspace is in a state that runs proot children: Running (the open
 * terminals), and Installing, Starting or Stopping (the lifecycle operations' own proot runs —
 * an install is the longest of them, and screen-off during it must not kill the process).
 *
 * The userspace has no daemon to keep alive (proot is a fresh fork per shell; see
 * `ProotRuntime`), so what backgrounding actually risks is the *process*: Android reclaims a
 * cached process freely, and every Ubuntu terminal is a child of it. The spec's "app background ≠
 * stop, only an explicit Stop" is therefore a process-liveness promise, and this service is how
 * it is kept.
 *
 * Existence is derived, never requested: [LinuxUserspaceController] owns the binding — it starts
 * this service when the state machine enters a holding state and stops it when the machine
 * leaves — and this service *also* watches the state itself, under the same
 * [dev.eclipse.ssh.presentation.linux.holdsProcess] predicate, and stops itself if it is ever
 * alive while the userspace is in no state that needs holding. The second rule is the belt to
 * the first's braces: it makes the service self-healing against any future path into the state
 * machine the controller's binding does not know about, and it is the same "derived, never
 * registered" posture as the host card.
 *
 * Started with [ACTION_STOP] only from the notification's Stop action; that is the one-stop
 * gesture the notification exists to offer, and it goes through the manager (the same code path
 * as Settings → Stop) rather than killing anything directly.
 */
@AndroidEntryPoint
class LinuxUserspaceService : LifecycleService() {
    @Inject lateinit var linuxUserspace: LinuxUserspaceController

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The CPU lock this service holds for the whole time it is foreground. Unlike the session
     * service's lock (which is keyed to live SSH sessions and the app being invisible), the
     * userspace's whole reason to exist here is keeping proot children alive in the background:
     * an idle `apt install`, a long build, a download — work that does nothing visible but must
     * not stall when the screen goes off. Under Doze, even a foreground `dataSync` service can
     * have its process's CPU suspended between maintenance windows; a `PARTIAL_WAKE_LOCK` is the
     * only thing that keeps the CPU running for a process the user is not looking at.
     *
     * Re-acquired on a timeout rather than held indefinitely: a timed lock releases itself if the
     * process dies or this code forgets to refresh it, which is the safety a permanent acquire
     * would not have. Refreshed on every state change below, so an install that takes an hour
     * re-arms the lock for the next window before the previous one expires.
     */
    private var userspaceWakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val graph = linuxUserspace.graph
        // The controller never starts this service on an unsupported device, so a null graph here
        // means a start from somewhere else; there is nothing to hold open, so leave.
        if (graph == null) {
            stopSelf()
            return
        }
        NotificationChannels.ensureCreated(this)
        if (!promote(graph)) {
            stopSelf()
            return
        }
        acquireWakeLock()
        serviceScope.launch {
            // Every live source of the notification's text, plus the state rule that ends this
            // service. Session count is in the body because it is the number the user's Stop
            // decision turns on: "3 terminals held open" is a different act to stop than "0".
            combine(graph.manager.state, graph.processes.sessionCount) { state, count ->
                state to count
            }.collect { (state, count) ->
                // The same predicate the controller's binding rule uses — a Running-only rule here
                // would undemote an install the binding now deliberately promotes.
                if (!state.holdsProcess()) {
                    stopSelf()
                    return@collect
                }
                // Refresh the wake lock on every state change: an install that runs an hour needs
                // the lock re-armed before the previous timed window lapses, and a transition to
                // Running (the settled state) is the moment to confirm the hold is still wanted.
                refreshWakeLock()
                updateNotification(state, count, graph.distro)
            }
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        super.onStartCommand(intent, flags, startId)
        val graph = linuxUserspace.graph
        if (intent?.action == ACTION_STOP && graph != null) {
            // Through the manager, not a direct kill: Stop is a lifecycle verb with a state
            // transition (it closes every local session and parks the machine in Stopped), and
            // the observer above then stops this service as a consequence, exactly as it would
            // for a Stop tapped in Settings.
            serviceScope.launch {
                runCatching { graph.manager.stop() }
            }
        } else if (graph != null) {
            // A plain re-start of an already-promoted service. Every startForegroundService call
            // re-arms the "must call startForeground" deadline — even for a service already in
            // the foreground — so the promotion is repeated, not assumed from onCreate. The
            // controller's re-promotion rule (after the dataSync timeout) depends on this
            // answering its re-starts correctly.
            if (!promote(graph)) {
                stopSelf(startId)
            }
        }
        // Not sticky: if the process was killed, every proot child died with it and the fresh
        // process's state machine is not Running, so a restarted service would observe that and
        // immediately stop itself — a promotion and a dismissal for nothing.
        return START_NOT_STICKY
    }

    /**
     * Promotes this service to the foreground with the notification the current state earns.
     *
     * API 31+ rejects background foreground-service starts and API 34+ requires the declared
     * type; either failure must not take the process down (EclipseSessionService's posture). A
     * failure also tells the controller the hold is gone, so its binding rule asks again on the
     * next foreground transition instead of remembering a promotion that died here.
     *
     * [type] defaults to `dataSync` (the budgeted six-hour type the session service also uses,
     * since the two share one budget). [onTimeout] re-calls this with `specialUse` — which has no
     * budget — to keep the userspace foreground past the six-hour cap, mirroring the session
     * service's own recovery.
     */
    private fun promote(
        graph: LinuxUserspaceGraph,
        type: Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
    ): Boolean =
        runCatching {
            ServiceCompat.startForeground(
                this,
                NotificationChannels.ID_LINUX,
                buildNotification(
                    state = graph.manager.state.value,
                    sessionCount = graph.processes.sessionCount.value,
                    distro = graph.distro,
                ),
                type,
            )
        }.isSuccess.also { promoted ->
            if (!promoted) {
                linuxUserspace.onForegroundHoldLost()
            }
        }

    /**
     * Android 15 caps dataSync foreground services at six hours per 24-hour window and then calls
     * this; a service that does not stop itself within seconds is killed with a fatal
     * `RemoteServiceException`. Stopping is safe by design: the userspace's Running state and its
     * shells are left exactly as they are — an activity on screen holds the process at foreground
     * importance on its own — and the state machine stays Running, so Settings and the host card
     * keep telling the truth. What is lost is only the *background* protection, and the alert
     * says so rather than letting the shells die silently later. The controller is told as well,
     * so its binding rule asks for the hold back on the next foreground transition once the
     * 24-hour window rolls, instead of the degradation lasting until the next Stop/Start.
     *
     * Deliberately does not call `super`: the base method exists only from API 35, and its
     * implementation there is a no-op anyway.
     */
    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        // First answer: change type, do not stop — the same recovery the session service uses. The
        // budget that just ran out belongs to `dataSync`, and the userspace the user is keeping
        // open (a long install, a session they mean to come back to) is exactly the case `specialUse`
        // exists for. `specialUse` has no budget, so re-promoting resets the clock the platform was
        // counting down rather than dropping the process out of foreground importance — which, with
        // no PID persistence and (under Doze) no keep-alive, would be the loss of every proot shell.
        val graph = linuxUserspace.graph
        if (graph == null) {
            stopSelf(startId)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            promote(graph, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        ) {
            Log.i(TAG, "dataSync budget exhausted; re-promoted Linux userspace as specialUse")
            return
        }
        // Tell the binding rule first, before anything else can go wrong in the teardown: after
        // this service dies nothing else knows the hold is gone, and the rule must ask again on
        // the next foreground transition rather than trust its last promotion forever.
        linuxUserspace.onForegroundHoldLost()
        // Stopping is the deadline's only deliverable, so it happens before the alert - the
        // alert is three binder calls (permission check, PendingIntent build, notify) that the
        // "few seconds" of grace should not be spent on. The posting still runs: destruction is
        // queued on the main looper behind the current message, so the service cannot die
        // between the stopSelf and the notify.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        postAlert(
            this,
            // Its own id, not the session service's: both services share the one dataSync
            // budget, so when it runs out they both land here, and a shared id made this
            // alert overwrite the session service's - one notification about two services.
            NotificationChannels.ID_TIMEOUT_LINUX,
            getString(R.string.notif_timeout_title),
            getString(R.string.notif_timeout_body),
            PendingIntent.getActivity(
                this,
                REQUEST_TIMEOUT_OPEN,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
    }

    override fun onDestroy() {
        // The mirror of the session service's teardown: if the system recycles this service
        // without going through onTimeout (a low-memory reclaim, or a task removal despite
        // stopWithTask=false), the ongoing ID_LINUX notification would otherwise be left
        // posted with no service behind it. stopForeground(REMOVE) retires it explicitly so
        // the notification cannot outlive the service that owned it.
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(
        state: LinuxUserspaceState,
        sessionCount: Int,
        distro: LinuxDistro,
    ): Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                REQUEST_OPEN,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val stopIntent =
            PendingIntent.getService(
                this,
                REQUEST_STOP,
                Intent(this, LinuxUserspaceService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val builder =
            NotificationCompat
                .Builder(this, NotificationChannels.LINUX)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(LocalLinuxHost.notificationTitle(distro))
                .setContentText(notificationBody(state, sessionCount, distro))
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .addAction(0, getString(R.string.notif_linux_action_open), openIntent)
        if (state !is LinuxUserspaceState.Installing) {
            // Stop is a lifecycle verb the manager refuses mid-install, so during Installing the
            // action would be a button that does nothing; it returns once the install settles.
            builder.addAction(0, getString(R.string.notif_linux_action_stop), stopIntent)
        }
        return builder
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    /**
     * What the notification says about the userspace right now. Installing gets the install's own
     * phase — the same live evidence the settings screen's progress line shows — because a
     * backgrounded install is exactly when the user needs to see that it is alive and moving.
     */
    private fun notificationBody(
        state: LinuxUserspaceState,
        sessionCount: Int,
        distro: LinuxDistro,
    ): String =
        when (state) {
            is LinuxUserspaceState.Installing ->
                "Installing ${distro.displayName} · ${describeInstallStep(state.step)} · ${state.percent}%"
            LinuxUserspaceState.Starting -> "Starting ${distro.displayName}"
            LinuxUserspaceState.Stopping -> "Stopping ${distro.displayName}"
            // Running, and — for the moment between a state change and this service's own
            // stop — the settled states, where the session count is the line the user reads.
            else -> getString(R.string.notif_linux_body, sessionCount)
        }

    /**
     * One install phase as the notification body renders it. Plain literals, matching the settings
     * screen's own install-progress vocabulary (describeInstallStep in MainActivity), which is
     * also literal: the labels ship beside apt's own English output either way.
     */
    private fun describeInstallStep(step: LinuxInstallStep): String =
        when (step) {
            is LinuxInstallStep.Downloading ->
                if (step.paused) "paused · ${step.received} bytes kept" else "downloading"
            LinuxInstallStep.Verifying -> "verifying the download"
            is LinuxInstallStep.Extracting -> "extracting · ${step.entries} files"
            is LinuxInstallStep.SettingUp -> describeSetupStep(step.step, step.detail)
            LinuxInstallStep.VerifyingHealth -> "running the health check"
        }

    private fun describeSetupStep(
        step: SetupStep,
        detail: String?,
    ): String {
        val label =
            when (step) {
                SetupStep.REGISTER_USER -> "creating the user account"
                SetupStep.PREPARE_WORKSPACE -> "preparing the workspace"
                SetupStep.CONFIGURE_DNS -> "configuring DNS"
                SetupStep.CONFIGURE_APT -> "configuring package sources"
                SetupStep.UPDATE_PACKAGES -> "updating package lists"
                SetupStep.INSTALL_BASE_PACKAGES -> "installing the base packages"
                SetupStep.CREATE_ACCOUNTS -> "creating the guest accounts"
                SetupStep.INSTALL_EXTRA_PACKAGES -> "installing the extra packages"
                SetupStep.VERIFY -> "verifying"
            }
        // The newest command output beside the label — the notification's one line of proof that
        // a slow-but-alive apt is moving. Capped, because an apt line is unbounded prose and the
        // notification body is one line.
        return if (detail.isNullOrBlank()) label else "$label · ${detail.trim().take(80)}"
    }

    private fun updateNotification(
        state: LinuxUserspaceState,
        sessionCount: Int,
        distro: LinuxDistro,
    ) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            manager.notify(NotificationChannels.ID_LINUX, buildNotification(state, sessionCount, distro))
        }
    }

    /**
     * Acquires (or re-acquires) the partial wake lock that keeps the CPU running for the proot
     * children while the screen is off. See [userspaceWakeLock]'s KDoc for why this service holds
     * one at all — the session service's lock is keyed to SSH sessions and the app being invisible,
     * so a pure-local Linux terminal with no SSH session would otherwise get no CPU keep-alive.
     *
     * Timed, not indefinite: the timeout is long enough that the per-state-change refresh in
     * [onCreate]'s collector re-arms it well before it lapses, and short enough that a process
     * crash or a forgotten release cannot hold the CPU awake for hours.
     */
    private fun acquireWakeLock() {
        val lock =
            userspaceWakeLock ?: runCatching {
                (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    .apply { setReferenceCounted(false) }
            }.getOrNull()?.also { userspaceWakeLock = it } ?: return
        runCatching { if (!lock.isHeld) lock.acquire(WAKE_LOCK_TIMEOUT_MS) }
    }

    /**
     * Re-arms the timed lock if it has lapsed but the service is still foreground. The collector in
     * [onCreate] calls this on every state change; an install that runs an hour re-acquires here
     * before the previous window expires.
     */
    private fun refreshWakeLock() {
        val lock = userspaceWakeLock ?: return
        runCatching {
            if (!lock.isHeld) lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        val lock = userspaceWakeLock ?: return
        runCatching { if (lock.isHeld) lock.release() }
        userspaceWakeLock = null
    }

    companion object {
        /** The notification's Stop button — the one-stop gesture this service exists to offer. */
        const val ACTION_STOP = "dev.eclipse.ssh.background.LinuxUserspaceService.STOP"

        private const val TAG = "LinuxUserspaceService"

        // This service's own PendingIntent codes. They were bare 0 and 1, which collided on paper
        // with every other class that also picked 0 or 1; the values themselves are not what keeps
        // the identities apart (the Intent's component does), so they are named for the reader, and
        // offset from the session service's 0..3 so no two of this app's services share a code at
        // all. See the same note in [EclipseSessionService].
        private const val REQUEST_OPEN = 10
        private const val REQUEST_STOP = 11

        /**
         * The timeout alert's tap target, distinct from [REQUEST_OPEN]: nothing else about it
         * differs — same class, no extras — so the code is the only thing separating "you can
         * reopen the app" from "your userspace was paused", and a shared code would make the second
         * silently become the first.
         */
        private const val REQUEST_TIMEOUT_OPEN = 12

        /** The wake lock tag (visible in `adb shell dumpsys power`) and its timed window. */
        private const val WAKE_LOCK_TAG = "EclipseSSH:LinuxUserspace"
        private const val WAKE_LOCK_TIMEOUT_MS = 60 * 60_000L
    }
}
