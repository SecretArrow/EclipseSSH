package dev.eclipse.ssh.linux

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

// ---------------------------------------------------------------------------
// The atomic-write idiom, shared.
//
// These two were private to each distribution manager; the guest-account
// projection needs the same guarantee — a reader of /etc/passwd, a shell a
// repair spawns, or the app itself after a crash killed a write mid-rename must
// never see a half-written account file — so they live here once and both the
// managers and [AccountFiles] go through them. The reasoning that was on the
// private copies travels with them.
// ---------------------------------------------------------------------------

/**
 * Replaces [file]'s content in one step: the new bytes land in a sibling temporary file, which is
 * renamed onto the target. A rename within one directory is atomic on Linux, so whatever reads
 * these files next — the shell a repair spawns, apt mid-run, or the app itself after a crash killed
 * setup mid-write — sees either the old complete file or the new complete one, never a truncated
 * `/etc/passwd`. A torn account file is not a repairable state: the account writers are idempotent
 * only while the file parses.
 *
 * The rename also replaces a symlink *as a link* rather than writing through it, which is how
 * [UbuntuDistributionManager.configureDns] swaps Ubuntu Base's `resolv.conf -> /run/systemd/resolve`
 * stub for a real file without a delete-then-write window in which no resolv.conf exists at all.
 *
 * A crash between the write and the rename strands one `.name.new-<nanos>` file instead — inert,
 * unparseable by nothing, and swept by nothing because nothing reads that name.
 */
internal fun writeAtomically(
    file: File,
    content: String,
) {
    val parent = file.parentFile
    check(parent != null && parent.isDirectory) { "the rootfs has no ${parent?.path ?: file.path}" }
    val temp = File(parent, ".${file.name}.new-${System.nanoTime()}")
    try {
        temp.writeText(content)
        if (!temp.renameTo(file)) {
            throw IOException("could not replace ${file.path}: the rename in ${parent.path} failed")
        }
    } finally {
        // After a successful rename the temp is the target now; this only cleans up when the
        // rename never happened, so a failed write leaves no debris behind.
        temp.delete()
    }
}

/** Replaces any existing line starting with [prefix] with [line], preserving every other line. */
internal fun rewriteKeepingOthers(
    file: File,
    prefix: String,
    line: String,
) {
    check(file.isFile) { "the rootfs has no ${file.path}" }
    val kept = file.readLines().filterNot { it.startsWith(prefix) }
    writeAtomically(file, (kept + line).joinToString("\n", postfix = "\n"))
}

// ---------------------------------------------------------------------------
// Account validation errors.
// ---------------------------------------------------------------------------

/**
 * Why an account was refused, typed so the screen that asked can say which part of the form was
 * wrong rather than showing one sentence for every mistake.
 *
 * Deliberately *not* a [UserspaceFailure]: that sealed class is the closed set of ways an install
 * or a repair fails — the network, the archive, the runtime — and the controller renders its
 * sentences verbatim. An account refusal is a different kind of thing: it is the user's own input
 * being checked against a rule, it happens after the userspace is already installed, and the way
 * out is for the user to type a different name or password, not to press Repair. Folding it into
 * [UserspaceFailure] would make the controller's "this is not repairable" verdicts have to know
 * about it, and would put a form-validation error on the same footing as a dead mirror. So it is
 * its own small sealed set, thrown by the mutating account operations and mapped to a message by
 * whoever asked.
 */
sealed class AccountError(
    message: String,
) : Exception(message) {
    /** The name does not match the shape a Unix login may have. */
    class InvalidUsername(
        val username: String,
    ) : AccountError(
            "'$username' is not a valid username — use 1 to 32 characters: a lowercase letter or " +
                "_ first, then lowercase letters, digits, _ or -",
        )

    /** The name belongs to the distribution's own account, which a guest may not take. */
    class ReservedUsername(
        val username: String,
    ) : AccountError("'$username' is a reserved system account name")

    /** The name is already a login in this userspace — a guest may not reuse it. */
    class ExistingLogin(
        val username: String,
    ) : AccountError("'$username' already exists in this userspace")

    /** The password is shorter than the floor. */
    class PasswordTooShort(
        val min: Int,
    ) : AccountError("the password must be at least $min characters")
}

// ---------------------------------------------------------------------------
// Validation and account preparation.
// ---------------------------------------------------------------------------

/** The shape of a valid username: the first character a letter or `_`, the rest letters/digits/`_`/`-`, at most 32 total. */
private val USERNAME_PATTERN = Regex("[a-z_][a-z0-9_-]{0,31}")

/** The names no guest may take, over and above whatever the rootfs's `/etc/passwd` already lists. */
private val RESERVED_USERNAMES = setOf("root", "ubuntu", "debian", "alpine")

/** The password floor. Eight is the shortest a password this app will accept; below it a typo is most of the entropy. */
internal const val MIN_PASSWORD_LENGTH = 8

/**
 * The password floor [validateNewAccount] enforces, for the paths that change a password without
 * re-running the whole name validation — a password change on an account that already exists has
 * already cleared every name rule, and the one rule that can still break is this one.
 */
internal fun requirePasswordLength(password: String) {
    if (password.length < MIN_PASSWORD_LENGTH) throw AccountError.PasswordTooShort(MIN_PASSWORD_LENGTH)
}

/** The uid floor for a guest account — the same line [AccountRegistry] re-derives on. */
private const val MIN_GUEST_UID = 1000

/** The GECOS every guest account carries. A fixed phrase, not the username: the name is already the first field. */
private const val GECOS = "Linux Account"

/**
 * Checks one account request against the rules a new guest must pass, and returns the first rule
 * it breaks, or null when it breaks none.
 *
 * Pure and total: it decides, it does not write, and the order of the checks is the order the user
 * experiences — a malformed name is reported as malformed even if it is also reserved, because
 * "fix the shape first" is the more actionable sentence.
 *
 * @param existingLogins every name already a login — the rootfs's `/etc/passwd` plus anything the
 *   registry holds that is not yet projected — so a name cannot be taken twice across the two
 */
internal fun validateNewAccount(
    username: String,
    password: String,
    existingLogins: Set<String>,
): AccountError? =
    when {
        !USERNAME_PATTERN.matches(username) -> AccountError.InvalidUsername(username)
        username in RESERVED_USERNAMES -> AccountError.ReservedUsername(username)
        username in existingLogins -> AccountError.ExistingLogin(username)
        password.length < MIN_PASSWORD_LENGTH -> AccountError.PasswordTooShort(MIN_PASSWORD_LENGTH)
        else -> null
    }

/**
 * Validates, hashes, assigns uids and registers each [requests] entry, returning the accounts it
 * created. This is the one place a [LinuxAccountRequest] becomes a [GuestAccount]: the install
 * dialog's CREATE_ACCOUNTS step and the post-install management screen both come through here, so
 * the two cannot drift into registering accounts differently.
 *
 * The uid is the smallest free one at or above [MIN_GUEST_UID], computed against both the rootfs's
 * existing `/etc/passwd` and the registry — an account the registry holds but a repair has not yet
 * re-projected still occupies its uid, and handing it out twice would collide on the next
 * projection.
 *
 * The first request that fails validation aborts the whole batch and throws its [AccountError];
 * nothing is registered. A half-created batch is a state the user did not ask for and cannot see
 * (the projection has not run), so the batch is all-or-nothing at the registry level too.
 *
 * @throws AccountError when any request breaks a rule
 */
internal fun prepareAccounts(
    rootfs: File,
    registry: AccountRegistry,
    requests: List<LinuxAccountRequest>,
): List<GuestAccount> {
    if (requests.isEmpty()) return emptyList()
    val existingLogins = readPasswdLogins(rootfs) + registry.list().map { it.username }.toSet()
    val usedUids = (readPasswdUids(rootfs) + registry.usedUids()).toMutableSet()
    // Every request clears every rule before anything is registered: validating while registering
    // left the earlier requests of a batch that later failed in the registry — accounts the user
    // was never told about, under names the retry would then report as collisions with themselves.
    // The taken set grows as the pass goes, which is also what catches a batch asking for the same
    // name twice: the second of the pair meets the first as an existing login.
    val taken = existingLogins.toMutableSet()
    for (request in requests) {
        validateNewAccount(request.username, request.password, taken)?.let { throw it }
        taken += request.username
    }
    val created = mutableListOf<GuestAccount>()
    for (request in requests) {
        var uid = MIN_GUEST_UID
        while (uid in usedUids) uid++
        val account =
            GuestAccount(
                username = request.username,
                uid = uid,
                sudo = request.sudo,
                passwordHash = PasswordHasher.hash(request.password),
                passwordSetDays = daysSinceEpoch(),
            )
        registry.add(account)
        created += account
        usedUids += uid
    }
    return created
}

/** Days since the Unix epoch, the unit `/etc/shadow`'s last-change field is counted in. */
internal fun daysSinceEpoch(): Int = (System.currentTimeMillis() / 86_400_000L).toInt()

/** Every login name in the rootfs's `/etc/passwd`, or empty when the file is absent or unreadable. */
internal fun readPasswdLogins(rootfs: File): Set<String> =
    readLines(File(rootfs, "etc/passwd"))
        .mapNotNull { it.substringBefore(":").takeIf { it.isNotEmpty() } }
        .toSet()

/** Every uid in the rootfs's `/etc/passwd`, or empty when the file is absent or unreadable. */
internal fun readPasswdUids(rootfs: File): Set<Int> =
    readLines(File(rootfs, "etc/passwd"))
        .mapNotNull { it.split(":").getOrNull(2)?.toIntOrNull() }
        .toSet()

private fun readLines(file: File): List<String> = if (file.isFile) runCatching { file.readLines() }.getOrDefault(emptyList()) else emptyList()

// ---------------------------------------------------------------------------
// The projection.
// ---------------------------------------------------------------------------

/**
 * Writes the registry's accounts into a rootfs's `/etc/passwd`, `/etc/group` and `/etc/shadow`, and
 * gives each one a home — the projection the registry is the source of truth *for*.
 *
 * The three files are rewritten as whole documents, compare-then-write: the desired content is
 * built (every line that is not a guest account's, kept in order, plus every guest account's line),
 * compared with what is on disk, and written only when they differ. That is what makes re-running
 * the projection over an already-correct rootfs — which [LinuxUserspaceManager.start] does on every
 * start, and the repair ladder does after every rung that rewrites the base system — cost one read
 * of three small files and nothing else. It is the same honesty [UbuntuDistributionManager.nameSupplementaryGroups]
 * uses, and for the same reason.
 *
 * What it deliberately does *not* do is repair a corrupt `/etc/passwd`. A file that will not parse
 * is not this code's to fix — [UbuntuDistributionManager.registerUbuntuUser] has the same contract,
 * and the repair ladder's archive rungs are what put a broken account file back. The projection
 * assumes the three files exist and are line-oriented, and says so by throwing when they do not.
 *
 * Idempotence is per-file and compare-then-write, with one wrinkle worth stating: the guest
 * accounts' lines are moved to the end of each file (the kept lines stay in their order, the
 * account lines are appended). The first projection over a rootfs that carries an account line
 * somewhere in the middle therefore rewrites once, to normalise the order; every projection after
 * that is a no-op. A rootfs the app itself projected is always already in order.
 *
 * @param accounts the accounts to project — the registry's whole list, not a subset: the elevation
 *   group's member list is reconciled against the full set (a sudo guest left out of a subset would
 *   be dropped from the group's line by the reconciliation), and the compare-then-write is only a
 *   no-op when the desired document is the whole one. A removed account's lines are deliberately
 *   *not* this function's to drop — every line whose name is not a guest's is kept, because that
 *   is also how `root` and the distribution's own accounts survive — so the removal path drops
 *   them with [removeFromFiles] beside the registry removal, and a projection over a rootfs whose
 *   stale line a removal did not reach leaves that line exactly where it was.
 * @param sudoGroup the elevation group this family uses: `sudo` on the apt family, `wheel` on Alpine
 * @param sudoGroupGid the gid to give [sudoGroup] when the rootfs does not already carry it — 27 on
 *   the apt family (Ubuntu's own sudo gid), 10 on Alpine (alpine-baselayout's wheel gid)
 * @param shell the login shell for the account line: `/bin/bash` on the apt family, `/bin/sh` on
 *   Alpine, matching the shell the family's own account is registered with
 * @return whether any of the three files was rewritten
 */
internal object AccountFiles {
    /**
     * Projects [accounts] into the rootfs. See the object doc for the compare-then-write contract
     * and for what is deliberately not repaired here.
     */
    fun project(
        rootfs: File,
        accounts: List<GuestAccount>,
        sudoGroup: String,
        sudoGroupGid: Int,
        shell: String,
    ): Boolean {
        // All three projections run before the results combine: `||` short-circuits, and Kotlin
        // has no `|=` — the val-then-OR shape is what says "run everything, then combine" here.
        val passwdChanged = projectPasswd(rootfs, accounts, shell)
        val groupChanged = projectGroup(rootfs, accounts, sudoGroup, sudoGroupGid)
        val shadowChanged = projectShadow(rootfs, accounts)
        for (account in accounts) {
            projectHome(rootfs, account)
        }
        return passwdChanged || groupChanged || shadowChanged
    }

    /**
     * Drops [username] from the three files and removes its home. The mirror of [project] for one
     * account: the registry drop happens beside this (the manager removes it first, then calls
     * here), and the home goes with it — an account's home holds nothing the account itself can
     * reclaim once the name is gone, and leaving it behind is the litter a remove should not leave.
     *
     * @return whether anything was removed
     */
    fun removeFromFiles(
        rootfs: File,
        username: String,
        sudoGroup: String,
    ): Boolean {
        val passwdRemoved = dropLineFromFile(File(rootfs, "etc/passwd"), "$username:")
        val shadowRemoved = dropLineFromFile(File(rootfs, "etc/shadow"), "$username:")
        val groupRemoved = dropAccountFromGroup(rootfs, username, sudoGroup)
        val home = File(rootfs, "home/$username")
        val homeRemoved = home.exists() && deleteTreeNoFollow(home)
        return passwdRemoved || shadowRemoved || groupRemoved || homeRemoved
    }

    private fun projectPasswd(
        rootfs: File,
        accounts: List<GuestAccount>,
        shell: String,
    ): Boolean {
        val file = File(rootfs, "etc/passwd")
        check(file.isFile) { "the rootfs has no ${file.path}" }
        val existing = file.readLines()
        val names = accounts.map { it.username }.toSet()
        val kept = existing.filterNot { it.substringBefore(":") in names }
        val lines = kept + accounts.map { "${it.username}:x:${it.uid}:${it.uid}:$GECOS:/home/${it.username}:$shell" }
        return writeIfDifferent(file, existing, lines)
    }

    private fun projectGroup(
        rootfs: File,
        accounts: List<GuestAccount>,
        sudoGroup: String,
        sudoGroupGid: Int,
    ): Boolean {
        val file = File(rootfs, "etc/group")
        check(file.isFile) { "the rootfs has no ${file.path}" }
        val existing = file.readLines()
        val names = accounts.map { it.username }.toSet()
        val sudoNames = accounts.filter { it.sudo }.map { it.username }.sorted()
        val lines = mutableListOf<String>()
        var sudoGroupSeen = false
        for (line in existing) {
            val name = line.substringBefore(":")
            // A guest's private group is re-written below with its gid, so the shipped line (if any)
            // is dropped here rather than kept and then contradicted.
            if (name in names) continue
            if (name == sudoGroup) {
                sudoGroupSeen = true
                lines.add(withMembers(line, names, sudoNames))
                continue
            }
            lines.add(line)
        }
        // The elevation group is created only when there is someone to put in it: an empty `sudo`
        // group this app invented would be a line no distribution shipped and no user asked for.
        if (!sudoGroupSeen && sudoNames.isNotEmpty()) {
            lines.add("$sudoGroup:x:$sudoGroupGid:${sudoNames.joinToString(",")}")
        }
        for (account in accounts) {
            lines.add("${account.username}:x:${account.uid}:")
        }
        return writeIfDifferent(file, existing, lines)
    }

    /**
     * The [sudoGroup] line with its member list reconciled against the registry: the members that
     * are not guest accounts (the distribution's own — `root` on wheel, whoever the image shipped)
     * are kept as they are, and the guest members become exactly the accounts whose sudo flag is
     * set. That is what makes [setSudo] a projection away: turning elevation off drops the name
     * from the list on the next pass, and turning it on adds it, with no duplicate ever.
     */
    private fun withMembers(
        line: String,
        accountNames: Set<String>,
        sudoNames: List<String>,
    ): String {
        val fields = line.split(":").toMutableList()
        while (fields.size < 4) fields.add("")
        val kept = fields[3].split(",").filter { it.isNotEmpty() && it !in accountNames }
        fields[3] = (kept + sudoNames).distinct().joinToString(",")
        return fields.joinToString(":")
    }

    private fun projectShadow(
        rootfs: File,
        accounts: List<GuestAccount>,
    ): Boolean {
        val file = File(rootfs, "etc/shadow")
        check(file.isFile) { "the rootfs has no ${file.path}" }
        val existing = file.readLines()
        val names = accounts.map { it.username }.toSet()
        val kept = existing.filterNot { it.substringBefore(":") in names }
        // The field order is the shadow file's own: name, hash, last change, min, max, warn,
        // inactive, expire, flag. The app sets no expiry and no warning window — a guest account's
        // password does not lapse — so those are the zeros and colons every other entry carries.
        val lines = kept + accounts.map { "${it.username}:${it.passwordHash}:${it.passwordSetDays}:0:99999:7:::" }
        return writeIfDifferent(file, existing, lines)
    }

    /**
     * The account's home: created when missing, mode `0750`, and seeded from `/etc/skel` when the
     * rootfs ships one. The seed copies only files the home does not already have, so a re-projection
     * never overwrites a `.bashrc` the user has since edited — and a home that is already there
     * stays exactly as it is.
     */
    private fun projectHome(
        rootfs: File,
        account: GuestAccount,
    ) {
        val home = File(rootfs, "home/${account.username}")
        if (!home.isDirectory) home.mkdirs()
        // Named rather than swallowed, for the reason [UbuntuDistributionManager.prepareWorkspace]
        // gives: a `mkdirs` whose false answer nothing reads let an install complete with a home
        // that was never there, and the failure surfaced later in whatever first needed it. An
        // account whose home cannot be created is a refusal this projection says out loud — the
        // registry keeps the account, and the next projection retries the home.
        check(home.isDirectory) { "the rootfs could not create the home for ${account.username} at ${home.path}" }
        val wanted = PosixFilePermissions.fromString("rwxr-x---")
        val current = runCatching { Files.getPosixFilePermissions(home.toPath()) }.getOrNull()
        if (current != wanted) {
            runCatching { Files.setPosixFilePermissions(home.toPath(), wanted) }
        }
        val skel = File(rootfs, "etc/skel")
        if (!skel.isDirectory) return
        for (entry in skel.listFiles().orEmpty()) {
            if (!entry.isFile) continue
            val target = File(home, entry.name)
            if (target.exists()) continue
            runCatching { entry.copyTo(target) }
        }
    }

    private fun dropLineFromFile(
        file: File,
        prefix: String,
    ): Boolean {
        if (!file.isFile) return false
        val existing = file.readLines()
        val kept = existing.filterNot { it.startsWith(prefix) }
        if (kept.size == existing.size) return false
        writeAtomically(file, kept.joinToString("\n", postfix = "\n"))
        return true
    }

    /** Drops the account's private group line and its name from the elevation group's members. */
    private fun dropAccountFromGroup(
        rootfs: File,
        username: String,
        sudoGroup: String,
    ): Boolean {
        val file = File(rootfs, "etc/group")
        if (!file.isFile) return false
        val existing = file.readLines()
        val lines = mutableListOf<String>()
        var changed = false
        for (line in existing) {
            val name = line.substringBefore(":")
            if (name == username) {
                changed = true
                continue
            }
            if (name == sudoGroup) {
                val fields = line.split(":").toMutableList()
                while (fields.size < 4) fields.add("")
                val original = fields[3].split(",").filter { it.isNotEmpty() }
                val members = original.filter { it != username }
                if (members.size != original.size) {
                    fields[3] = members.joinToString(",")
                    changed = true
                }
                lines.add(fields.joinToString(":"))
                continue
            }
            lines.add(line)
        }
        if (!changed) return false
        writeAtomically(file, lines.joinToString("\n", postfix = "\n"))
        return true
    }

    /** Writes [lines] to [file] only when they differ from [existing]; returns whether it wrote. */
    private fun writeIfDifferent(
        file: File,
        existing: List<String>,
        lines: List<String>,
    ): Boolean {
        if (lines == existing) return false
        writeAtomically(file, lines.joinToString("\n", postfix = "\n"))
        return true
    }
}
