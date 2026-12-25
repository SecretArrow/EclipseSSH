package dev.eclipse.ssh.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.eclipse.ssh.linux.LinuxAccountRequest
import dev.eclipse.ssh.linux.MIN_PASSWORD_LENGTH

/**
 * The guest account form, shared by the install dialog and the management screen.
 *
 * One form, two callers, and the sharing is the point: the rules are the same rules and the fields
 * are the same fields, and a second copy of either is exactly the pair that drifts — a form on one
 * screen accepting a name the other screen's core path then refuses, or explaining a rule in two
 * wordings. Both callers live in this package, so the form is reachable from each without either
 * depending on the other, and the install dialog stays a caller of a component rather than the
 * owner of one.
 *
 * The validation below is a **fast path, not a gate**. [dev.eclipse.ssh.linux.AccountFiles]'s
 * rules are re-run by the core where it matters — the install's CREATE_ACCOUNTS step and
 * [dev.eclipse.ssh.linux.LinuxUserspaceManager.createAccounts] both validate against the rootfs's
 * real `/etc/passwd` before anything is written — so a name this screen cannot know about (an
 * account an import brought in, a registry the screen has not re-read) is still caught where the
 * write happens, with the core's own sentence. What the fast path buys is the shape of the
 * exchange: the Add button is disabled while the form is wrong, and the error sits under the field
 * that is wrong, instead of a refusal arriving after a tap that should not have been possible.
 *
 * The password rules import the core's floor ([MIN_PASSWORD_LENGTH]) rather than restating eight;
 * the username pattern and the reserved set are mirrored from `AccountFiles.kt`'s private
 * constants, because the core keeps them to itself and a fast path needs them. If the two ever
 * drift, the cost is an error message, not an account: the core remains the authority, and its
 * refusal is the one that lands in the registry's absence.
 */

/**
 * The shape a Unix login may have — the same pattern `AccountFiles.kt` enforces, mirrored here for
 * the form's fast path (see the file doc for why the mirror is deliberate and bounded).
 */
private val FORM_USERNAME_PATTERN = Regex("[a-z_][a-z0-9_-]{0,31}")

/**
 * The names no guest may take, over and above whatever the list already holds — the same set
 * `AccountFiles.kt` reserves, mirrored for the fast path.
 */
private val FORM_RESERVED_USERNAMES = setOf("root", "ubuntu", "debian", "alpine")

/**
 * The username field's fast-path error, or null when the field is empty or breaks nothing.
 *
 * Empty answers null rather than an error on purpose: an empty field is not a wrong one, it is an
 * unfilled one, and a form that scolds itself before anything has been typed reads as broken. The
 * caller gates the Add button on the fields being non-blank *and* this being null, so "empty" costs
 * the button, not a sentence. The first two refusals are `AccountError`'s own sentences, word for
 * word, so the fast path and the core's refusal speak alike; the taken-name one is the form's own
 * wording ("already in the list") because what it names is the caller's list, and at install time
 * nothing is in a userspace yet for the core's sentence to be true of.
 */
internal fun usernameError(
    username: String,
    takenNames: Set<String>,
): String? =
    when {
        username.isEmpty() -> null
        !FORM_USERNAME_PATTERN.matches(username) ->
            "'$username' is not a valid username — use 1 to 32 characters: a lowercase letter or " +
                "_ first, then lowercase letters, digits, _ or -"
        username in FORM_RESERVED_USERNAMES -> "'$username' is a reserved system account name"
        username in takenNames -> "'$username' is already in the list"
        else -> null
    }

/**
 * The password field's fast-path error, or null when the field is empty or clears the core's
 * floor. The floor is [MIN_PASSWORD_LENGTH] imported from the core rather than restated as eight:
 * the day the core moves it, this moves with it, and the two cannot disagree about the number.
 */
internal fun passwordError(password: String): String? =
    if (password.isNotEmpty() && password.length < MIN_PASSWORD_LENGTH) {
        "the password must be at least $MIN_PASSWORD_LENGTH characters"
    } else {
        null
    }

/**
 * The confirmation field's fast-path error, or null when the field is empty or matches.
 *
 * The one rule that is the form's alone: the core never sees a confirmation, because by the time a
 * request reaches it the password has been typed once and agreed with twice.
 */
internal fun confirmError(
    password: String,
    confirm: String,
): String? =
    if (confirm.isNotEmpty() && confirm != password) {
        "the two passwords do not match"
    } else {
        null
    }

/**
 * The account form: username, password, confirmation, and the elevation switch — the one form both
 * account surfaces use (see the file doc for why it is shared).
 *
 * The plaintext password lives only in these fields' composition memory: [onAdd] hands the typed
 * values out as a [LinuxAccountRequest] at the tap, and what the caller does with it (the install
 * dialog parks it beside the other pending requests; the management screen sends it straight to the
 * core, which hashes it) is the caller's decision, made in the same composition that typed it.
 * Nothing here writes a password anywhere but the fields.
 *
 * [takenNames] is the names the caller already holds — the install dialog's pending list, the
 * management screen's registry list — so a name cannot be asked for twice across the form's own
 * rows. The core checks the same question against the rootfs's real logins; this is the half the
 * screen can see.
 *
 * The Add button stays disabled until every field is filled and every rule passes, which is the
 * fast path's whole promise: the tap that reaches [onAdd] is a tap the core will not refuse for a
 * reason the screen could have shown.
 */
@Composable
internal fun AccountForm(
    takenNames: Set<String>,
    onAdd: (LinuxAccountRequest) -> Unit,
) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var sudo by remember { mutableStateOf(false) }
    val usernameProblem = usernameError(username, takenNames)
    val passwordProblem = passwordError(password)
    val confirmProblem = confirmError(password, confirm)
    val ready =
        username.isNotBlank() &&
            password.isNotBlank() &&
            confirm.isNotBlank() &&
            usernameProblem == null &&
            passwordProblem == null &&
            confirmProblem == null
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text("Username") },
            singleLine = true,
            isError = usernameProblem != null,
            supportingText = {
                if (usernameProblem != null) {
                    Text(usernameProblem, style = MaterialTheme.typography.labelSmall)
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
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
        // A switch rather than a checkbox: it is one binary choice whose off state has to be as
        // visible as its on state, and the whole row is the target — `toggleable` puts the label,
        // the explanation and the switch in a single accessible node, the idiom the host form's own
        // switches use, so a screen reader meets one labelled control rather than a switch and a
        // label that are two targets for one decision.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = sudo,
                        role = Role.Switch,
                        onValueChange = { sudo = it },
                    ),
        ) {
            Column(Modifier.weight(1f)) {
                Text("sudo access")
                Text(
                    "The guest's sudoers acts on this flag — the account can run commands as root",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(10.dp))
            // Null handler: the row above owns the input, and a second clickable node here would
            // swallow taps on the switch itself and be announced twice.
            Switch(checked = sudo, onCheckedChange = null)
        }
        TextButton(
            onClick = { onAdd(LinuxAccountRequest(username = username, password = password, sudo = sudo)) },
            enabled = ready,
            modifier = Modifier.semantics { contentDescription = "Add account" },
        ) { Text("Add") }
    }
}

/**
 * One account the install dialog's form has added, as the removable row above the Install button:
 * the username, the elevation badge, and the way to take it back.
 *
 * The row carries no switch of its own — elevation is decided once, in the form, and this row's
 * job is to make the decision visible and revocable. The badge is the same word the management
 * screen's rows carry ("sudo" / "plain"), so the two surfaces name the same fact the same way.
 */
@Composable
internal fun PendingAccountRow(
    account: LinuxAccountRequest,
    onRemove: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            account.username,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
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
        Spacer(Modifier.width(8.dp))
        IconButton(
            onClick = onRemove,
            modifier = Modifier.semantics { contentDescription = "Remove ${account.username}" },
        ) {
            Icon(Icons.Default.Close, null)
        }
    }
}

/**
 * The "Accounts (optional)" section of the install dialog: the header, the explainer, the pending
 * rows, and the control that reveals the shared [AccountForm].
 *
 * It sits beside [PreinstallPicker] and follows its contract exactly: nothing is ticked by default,
 * an empty list emits no CREATE_ACCOUNTS step and moves no percentage — the core's own gate
 * (`if (accounts.isNotEmpty())` in the setup pipeline) means a user who asked for no accounts
 * watches the same pipeline, and reads the same percentages, as before the accounts existed. The
 * explainer's job is the same the picker's is: say what the optional part is for, in the words the
 * user will meet again if they come back to this screen — logins for inside the guest, and a
 * password protecting each one, hashed at creation and never stored as typed.
 *
 * [pending] is the caller's list of requests, plaintext and all, held in composition memory for the
 * length of the dialog — see [LinuxAccountRequest]'s own doc for what the plaintext is allowed to
 * touch. [onAdd] appends what the form produced; [onRemove] drops by username, which is unique
 * across the list because the form refuses a name twice.
 */
@Composable
internal fun InstallAccountsSection(
    pending: List<LinuxAccountRequest>,
    onAdd: (LinuxAccountRequest) -> Unit,
    onRemove: (String) -> Unit,
) {
    var showingForm by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.fillMaxWidth()) {
        Text(
            "Accounts (optional)",
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            "Logins for inside the guest — plain accounts for everyday use, and sudo accounts whose " +
                "elevation the guest's sudoers acts on. Each is protected by the password typed " +
                "here: it is hashed when the install creates the account, and only the hash is ever " +
                "stored.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        pending.forEach { account ->
            PendingAccountRow(
                account = account,
                onRemove = { onRemove(account.username) },
            )
        }
        if (showingForm) {
            AccountForm(
                takenNames = pending.map { it.username }.toSet(),
                onAdd = { request ->
                    onAdd(request)
                    // Closed at the add, not after it: the row above answers the tap, and a form
                    // that stayed open would be a form offering to add the same fields again.
                    showingForm = false
                },
            )
        } else {
            TextButton(
                onClick = { showingForm = true },
                modifier = Modifier.semantics { contentDescription = "Add an account" },
            ) { Text("Add account") }
        }
    }
}
