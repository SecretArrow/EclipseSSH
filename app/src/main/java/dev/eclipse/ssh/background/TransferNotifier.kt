package dev.eclipse.ssh.background

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.eclipse.ssh.MainActivity
import dev.eclipse.ssh.R
import dev.eclipse.ssh.data.model.TransferItem
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TransferNotifier
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        fun notifyComplete(item: TransferItem) {
            notify(item, "Transfer complete", "${item.direction.label} finished: ${item.name}")
        }

        fun notifyFailed(item: TransferItem) {
            notify(item, "Transfer failed", "${item.direction.label} failed: ${item.name}")
        }

        /**
         * "Notify when done": the long command the user armed in a terminal's overflow menu has gone
         * quiet. One notification per arming - the caller disarms the detector when it fires - and the
         * tap intent is the app's own main activity, the same trampoline every notification here uses.
         */
        fun notifyTerminalDone(
            sessionKey: String,
            hostName: String,
        ) {
            if (!canPostNotifications()) return
            val openIntent =
                PendingIntent.getActivity(
                    context,
                    REQUEST_TERMINAL_DONE,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val notification =
                NotificationCompat
                    .Builder(context, NotificationChannels.TERMINAL)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("Terminal: $hostName")
                    .setContentText("Command finished")
                    .setContentIntent(openIntent)
                    .setAutoCancel(true)
                    .build()
            // Keyed by session so a second arming replaces the first rather than stacking.
            runCatching { notificationManager.notify(("terminal-done:$sessionKey").hashCode() and Int.MAX_VALUE, notification) }
        }

        private fun notify(
            item: TransferItem,
            title: String,
            text: String,
        ) {
            // Android 13+ drops notifications from apps without POST_NOTIFICATIONS. Checking
            // first keeps lint's MissingPermission happy and avoids building a notification
            // that the system would silently discard.
            if (!canPostNotifications()) return
            val openIntent =
                PendingIntent.getActivity(
                    context,
                    REQUEST_TRANSFER_RESULT,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val notification =
                NotificationCompat
                    .Builder(context, NotificationChannels.TRANSFERS)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(openIntent)
                    .setAutoCancel(true)
                    .build()
            runCatching { notificationManager.notify(item.id.hashCode() and Int.MAX_VALUE, notification) }
        }

        private fun canPostNotifications(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }

        companion object {
            /**
             * Distinct PendingIntent request codes for the two posters in this class. The previous
             * build used bare `0` for both, which — combined with `FLAG_UPDATE_CURRENT` and the same
             * `MainActivity` component — collapsed them to one PendingIntent identity across the app
             * (the Linux promotion alert also used `0`). Distinct codes keep the identities apart so
             * the last-built extras no longer silently win for whichever poster ran second.
             */
            private const val REQUEST_TERMINAL_DONE = 20
            private const val REQUEST_TRANSFER_RESULT = 21
        }
    }
