package dev.eclipse.ssh.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.eclipse.ssh.data.model.AppSettings
import dev.eclipse.ssh.data.settings.SettingsRepository
import dev.eclipse.ssh.linux.GuestAccount
import dev.eclipse.ssh.linux.LinuxUserspaceState
import dev.eclipse.ssh.presentation.linux.LinuxUserspaceController
import javax.inject.Inject

/**
 * The guest accounts, in their own window: the management half of the account surface the install
 * dialog starts.
 *
 * The promotion follows [ShortcutBarActivity]'s rule — the subject gets a window of its own — and
 * for the reason that rule exists: this screen is a list, a form and three dialogs (add, change
 * password, delete), which is a page's worth of chrome and questions rather than a row. A section
 * inside [UbuntuActivity] was the alternative, and the reason it was not taken is the reason
 * UbuntuActivity's own class doc gives for its dialogs: questions belong to the subject they are
 * asked about. The install dialog's account section asks a question *of the install* ("and what
 * else with it?"); these ask questions *of the accounts*, and the userspace screen already carries
 * the install's. Like every destination here, the window keeps the row it came from — the same
 * icon, the same title, and a count of what the registry holds — so the screen reads as the row
 * that opened it.
 *
 * The list is local state, re-read after every mutation settles, and that is a deliberate shape
 * rather than a shortcut: the registry is a properties file, not a flow, so the controller offers
 * the accounts as a read ([LinuxUserspaceController.listAccounts]) plus mutations that end with a
 * settle callback. A screen that held the list in a `remember` keyed on nothing would show a stale
 * roster after its own delete; one that re-read on every recomposition would be reading the file on
 * every frame for a list that only its own taps can change. The settle callback is the cue, and the
 * read is cheap enough (a few lines of properties) that being early costs nothing.
 *
 * The screen gates on the userspace's state for the same reason the core does: the manager refuses
 * every account mutation outside Stopped and Running (the userspace manager's own gate), and a
 * screen offering controls that can only fail is the lie this package's screens are built against.
 * NotInstalled, mid-flight and NeedsRepair all render the honest empty state instead, and the row
 * that opens this window is offered in [UbuntuActivity] under exactly the same gate.
 *
 * The passwords follow the surface's one rule: plaintext lives only in composition memory, for the
 * length of the request. The add form hands its request to the controller at the tap and closes —
 * the create runs on the controller's scope and its outcome lands on the error row below, exactly
 * as every other operation's does — and the change-password dialog likewise closes at its tap
 * rather than holding the fields open while an operation it cannot observe runs. Nothing on this
 * screen writes a password (or a hash) anywhere but the core registry, which keeps the hash and
 * never sees the plaintext beyond the instant it is hashed.
 */
@AndroidEntryPoint
class LinuxAccountsActivity : SettingsDestinationActivity() {
    /**
     * The userspace's state, actions and error line, injected rather than reached through the
     * Settings view model — the same `@Singleton` [UbuntuActivity] acts through, so a delete
     * performed here is the state the userspace screen and the host-list card see.
     */
    @Inject lateinit var linuxUserspace: LinuxUserspaceController

    override val screenTitle = "Guest accounts"

    @Composable
    override fun Body(
        settings: AppSettings,
        repository: SettingsRepository,
    ) {
        val ui by linuxUserspace.uiState.collectAsStateWithLifecycle()
        val state = ui.state

        /**
         * The accounts the registry holds, as this screen's own state.
         *
         * Read once when the window opens and re-read after every mutation settles (see the class
         * doc for why it is neither a flow nor re-read per frame). The nullables below are the two
         * dialogs' targets: the account whose password is being changed, the account whose deletion
         * is being confirmed — held as the record, not the name, so the dialogs name the account
         * the row showed.
         */
        var accounts by remember { mutableStateOf(linuxUserspace.listAccounts()) }
        var showingForm by remember { mutableStateOf(false) }
        var passwordTarget by remember { mutableStateOf<GuestAccount?>(null) }
        var deleteTarget by remember { mutableStateOf<GuestAccount?>(null) }

        // A local function, like the shortcut bar screen's own save: everything a mutation needs is
        // visible where it is called, and the re-read is one line rather than three callbacks
        // remembering to do it.
        fun refresh() {
            accounts = linuxUserspace.listAccounts()
        }

        SettingsSection(screenTitle) {
            // The Settings row this came from, in the shape every promoted destination keeps it:
            // the same icon, the same title, and the count of what the registry holds as the
            // row's control — the one summary an account list has.
            SettingRow(Icons.Default.Person, screenTitle, "The logins inside the guest · sudoers and plain accounts") {
                Text(
                    when (accounts.size) {
                        0 -> "0 accounts"
                        1 -> "1 account"
                        else -> "${accounts.size} accounts"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (state is LinuxUserspaceState.Stopped || state is LinuxUserspaceState.Running) {
                if (accounts.isEmpty() && !showingForm) {
                    // The empty state says what the screen is for rather than showing a blank card:
                    // an account list with nothing in it and no hint of what would fill it is a
                    // feature that looks broken.
                    Text(
                        "No guest accounts yet. Add one below: a plain account for everyday use, or " +
                            "one with sudo access for the commands that need root.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
                accounts.forEach { account ->
                    GuestAccountRow(
                        account = account,
                        onChangePassword = { passwordTarget = account },
                        onToggleSudo = { enabled ->
                            linuxUserspace.setSudo(account.username, enabled, onSettled = { refresh() })
                        },
                        onDelete = { deleteTarget = account },
                    )
                }
                if (showingForm) {
                    // The shared form, the install dialog's other caller: one form, two callers, so
                    // the rules and the fields cannot drift between the two screens (see
                    // [AccountForm]'s file doc). The form closes at the add — the plaintext leaves
                    // composition with it, and the create's outcome lands on the error row below.
                    AccountForm(
                        takenNames = accounts.map { it.username }.toSet(),
                        onAdd = { request ->
                            showingForm = false
                            linuxUserspace.createAccounts(listOf(request), onSettled = { refresh() })
                        },
                    )
                } else {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                        TextButton(
                            onClick = { showingForm = true },
                            modifier = Modifier.semantics { contentDescription = "Add an account" },
                        ) { Text("Add account") }
                    }
                }
            } else {
                // The honest empty state for every state the core will not accept a mutation in —
                // the same gate the core's own `requireInstalledForAccounts` draws, and the same
                // sentence the unsupported branch of the userspace screen carries, because on a
                // device that cannot run the userspace this window has nothing to say but that.
                Text(
                    if (!ui.supported) {
                        "Not supported on this device's processor"
                    } else {
                        "The guest accounts live inside the installed userspace. Install one from " +
                            "'Linux on this device' — or bring this one back to a settled state — " +
                            "and its accounts will be managed here."
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
            }

            // The last operation's failure, verbatim, with a way to clear it — the same idiom the
            // userspace screen uses, and the same channel every account mutation's failure lands
            // on, because they all funnel through the controller's one error story.
            if (ui.error != null) {
                SettingRow(
                    Icons.Default.Warning,
                    "Last operation",
                    ui.error ?: "",
                ) { TextButton(onClick = { linuxUserspace.clearError() }) { Text("OK") } }
            }
        }

        passwordTarget?.let { target ->
            ChangePasswordDialog(
                username = target.username,
                onDismiss = { passwordTarget = null },
                onSubmit = { password ->
                    // Closed at the tap, plaintext and all: the change runs on the controller's
                    // scope, and its outcome — the new hash projected into the guest, or the
                    // refusal — lands on the error row and the refreshed list, not on fields that
                    // are no longer on screen.
                    passwordTarget = null
                    linuxUserspace.setPassword(target.username, password, onSettled = { refresh() })
                },
            )
        }
        deleteTarget?.let { target ->
            DeleteAccountDialog(
                username = target.username,
                onDismiss = { deleteTarget = null },
                onConfirm = {
                    deleteTarget = null
                    linuxUserspace.removeAccount(target.username, onSettled = { refresh() })
                },
            )
        }
    }
}

/**
 * One guest account's row: the name, its elevation at a glance, its uid and home, and the three
 * actions — change password, toggle sudo, delete.
 *
 * The badge and the switch are kept apart on purpose: the badge says what is true, the switch is
 * what changes it, and a badge that is also the control would be a toggle that looks like a label.
 * The switch carries its own content description naming the account, because three controls sit on
 * one row and a screen reader hearing three unlabelled targets would be hearing noise; the same
 * reason the userspace screen's "View" buttons carry the row they belong to.
 *
 * The uid and the home are shown because they are the facts a user reaching for a terminal actually
 * needs (`id`, `cd ~`), and both are derivable from the record without a probe: the uid is the
 * registry's, and the home is the projection's — every guest account's home is
 * `/home/<username>`, which is what [dev.eclipse.ssh.linux.AccountFiles] creates.
 */
@Composable
internal fun GuestAccountRow(
    account: GuestAccount,
    onChangePassword: () -> Unit,
    onToggleSudo: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    account.username,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (account.sudo) "sudo" else "plain",
                    style = MaterialTheme.typography.labelSmall,
                    color =
                        if (account.sudo) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                )
            }
            Text(
                "uid ${account.uid} · /home/${account.username}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = account.sudo,
            onCheckedChange = onToggleSudo,
            modifier = Modifier.semantics { contentDescription = "sudo access for ${account.username}" },
        )
        IconButton(
            onClick = onChangePassword,
            modifier = Modifier.semantics { contentDescription = "Change password for ${account.username}" },
        ) {
            Icon(Icons.Default.Key, null)
        }
        IconButton(
            onClick = onDelete,
            modifier = Modifier.semantics { contentDescription = "Delete ${account.username}" },
        ) {
            Icon(Icons.Default.Delete, null)
        }
    }
}

/**
 * The change-password dialog: a new password and its confirmation, validated by the same two rules
 * the add form's fast path uses ([passwordError], [confirmError] — and through them the core's own
 * password floor, which the form imports rather than restates), because a password change is the
 * one mutation that can still break a rule a new account cleared at creation.
 *
 * The plaintext lives only in these fields for the length of the dialog: [onSubmit] is the tap, and
 * the caller closes the dialog with it — the change then runs where it cannot be observed from a
 * form, and its outcome lands on the screen's error row and refreshed list.
 */
@Composable
internal fun ChangePasswordDialog(
    username: String,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    // The window is chrome; the form inside it is the whole interactive subject — fields, rules
    // and buttons — and it is a composable of its own for one reason a Robolectric suite can
    // state plainly: a dialog window that holds text fields never settles waitForIdle (the class
    // doc of PinLockActivityRobolectricTest says as much), so the suite composes the form the way
    // this dialog does, and what the window adds around it is a dismissal path.
    //
    // A Dialog rather than an AlertDialog: the form carries its own buttons, and AlertDialog's
    // confirm-button slot is not optional — an empty one would leave a band of dead padding
    // under the form's own row. The Surface carries the dialog's own colours and shape.
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            ChangePasswordForm(username = username, onDismiss = onDismiss, onSubmit = onSubmit)
        }
    }
}

/**
 * The change-password form: the two fields, the rules between them, and the two buttons.
 *
 * [ChangePasswordDialog] wraps this in the window; the suite composes it directly. The header
 * names the account because the form is also the confirmation that the tap is changing *this*
 * account's password, and the buttons sit at the end of the body — where a dialog's own buttons
 * sit — so the form reads as a dialog's content whether it is in one or not.
 */
@Composable
internal fun ChangePasswordForm(
    username: String,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val passwordProblem = passwordError(password)
    val confirmProblem = confirmError(password, confirm)
    val ready =
        password.isNotBlank() &&
            confirm.isNotBlank() &&
            passwordProblem == null &&
            confirmProblem == null
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(24.dp),
    ) {
        Text(
            "Change the password for $username",
            style = MaterialTheme.typography.headlineSmall,
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("New password") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            isError = passwordProblem != null,
            supportingText = {
                if (passwordProblem != null) {
                    Text(passwordProblem, style = MaterialTheme.typography.labelSmall)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = confirm,
            onValueChange = { confirm = it },
            label = { Text("Confirm password") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            isError = confirmProblem != null,
            supportingText = {
                if (confirmProblem != null) {
                    Text(confirmProblem, style = MaterialTheme.typography.labelSmall)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss) { Text("Cancel") }
            TextButton(
                onClick = { onSubmit(password) },
                enabled = ready,
                modifier = Modifier.semantics { contentDescription = "Change the password" },
            ) { Text("Change") }
        }
    }
}

/**
 * The delete confirmation: what the tap removes, named in full, because the thing being removed is
 * an account's whole existence inside the guest and the only protection against a stray tap is a
 * sentence that says so plainly — the idiom the userspace screen's own destructive confirmations
 * use.
 *
 * It says what is lost (the registry entry, the three `/etc` lines, the home and everything in it,
 * the stored password hash) and what is not (the rest of the userspace), and it says that there is
 * no undo, because [dev.eclipse.ssh.linux.LinuxUserspaceManager.removeAccount] deletes the home
 * with the account and nothing in the app can reclaim it afterwards.
 */
@Composable
internal fun DeleteAccountDialog(
    username: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete $username?") },
        text = {
            Text(
                "This removes the account from the guest: its lines in /etc/passwd, /etc/group and " +
                    "/etc/shadow, its home directory and everything in it, and the password the app " +
                    "stored for it. The rest of the userspace — packages, files and the workspace — " +
                    "is untouched. This cannot be undone.",
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.semantics { contentDescription = "Delete $username" },
            ) { Text("Delete account", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
