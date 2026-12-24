package dev.eclipse.ssh.linux

import java.io.File
import java.util.Properties

/**
 * One guest account the app created, as the registry remembers it: the name and uid from
 * `/etc/passwd`, whether it may elevate, the password hash (never the plaintext — the plaintext
 * exists only for the instant it is hashed), and the day the password was set.
 *
 * The gid is deliberately not a field: a guest account's primary group is its *private* group,
 * `name:x:uid:`, with the gid equal to the uid — the USERGROUPS_ENAB idiom every desktop Linux
 * ships. Storing a separate gid would only be a way for the two to disagree.
 *
 * [passwordSetDays] is the shadow file's last-change field, in days since the epoch. It is stored
 * rather than recomputed at projection time for one reason: idempotence. A re-projection that
 * wrote "today" would rewrite `/etc/shadow` every day forever, and the compare-then-write that
 * makes [AccountFiles.project] a no-op on unchanged state would never be a no-op for this one
 * field. The day is fixed when the password is set — at creation, or at [AccountRegistry.setPassword]
 * — and every projection after that writes the same value.
 */
data class GuestAccount(
    val username: String,
    val uid: Int,
    val sudo: Boolean,
    val passwordHash: String,
    val passwordSetDays: Int,
)

/**
 * One account the user asked for, as it arrives from the install dialog or the management screen:
 * a username, the *plaintext* password, and whether to grant elevation.
 *
 * The plaintext lives only for the instant it takes to hash it ([PasswordHasher.hash]) and hand the
 * hash to [AccountRegistry]; nothing in this app stores it. It is a request, not a record — the
 * record is the [GuestAccount] the registry keeps.
 *
 * @param sudo true grants membership in the distro's elevation group — `sudo` on the apt family,
 *   `wheel` on Alpine — which is what the distro's sudoers `%group` rule (or, here, the per-account
 *   rule the managers write) acts on.
 */
data class LinuxAccountRequest(
    val username: String,
    val password: String,
    val sudo: Boolean = false,
)

/**
 * The guest accounts, as the userspace's source of truth — kept *outside* the rootfs, at
 * `filesDir/linux/accounts.properties`, so the accounts survive everything the rootfs does not.
 *
 * The rootfs's `/etc/passwd`, `/etc/group` and `/etc/shadow` are a *projection* of this registry,
 * not the other way round. That inversion is the whole design: the repair ladder's deepest rungs
 * rewrite the base system from the archive, and the archive's `/etc` files carry no trace of the
 * accounts the user created — so an install whose accounts lived only in the rootfs would lose
 * them to any deep repair, and a re-extract would lose them entirely. The registry sits beside the
 * rootfs, which no rung writes, and [AccountFiles.project] re-derives the three files from it
 * whenever they are missing, stale or overwritten. [rederive] is the mirror image, for the one
 * case where the rootfs is the newer intent: an imported userspace's `/etc` files are re-read
 * *into* the registry, replacing whatever this device had, because the archive the user imported
 * carries accounts this device never knew about.
 *
 * (The `/etc` spelling above is deliberate: Kotlin block comments *nest*, so a slash-star pair
 * anywhere in comment text opens one the closing markers below it answer in the wrong order, and
 * the file ends inside a comment nothing can close.)
 *
 * The format is the same one [LinuxUserspaceManager] uses for `state.properties` — a Java
 * [Properties] file, one `account.<name>.<field>` key per fact — because it is the persistence
 * idiom this codebase already has, it is human-readable when a user cats the file, and it survives
 * a torn write the same way (the file is rewritten whole; a half-written one reads as empty, which
 * is the safe direction: no accounts, rather than half an account).
 *
 * Never the plaintext: the only password material here is the [PasswordHasher] output, the same
 * `$6$…` string that goes into `/etc/shadow`.
 *
 * @param file the properties file — [RuntimeStorageManager.accountsFile], however it is reached:
 *   the graph passes one to the distribution managers, and [LinuxUserspaceManager] derives one
 *   from the storage it was built with, so both read and write the same file
 */
class AccountRegistry(
    private val file: File,
) {
    /**
     * Every account, sorted by username. Sorted rather than insertion-ordered because [Properties]
     * does not preserve order, and a list that shuffled between two reads of the same state would
     * be a worse answer than one that is merely alphabetical.
     */
    fun list(): List<GuestAccount> {
        val props = read()
        val byName = HashMap<String, MutableMap<String, String>>()
        for (key in props.stringPropertyNames()) {
            val match = ACCOUNT_KEY.matchEntire(key) ?: continue
            val name = match.groupValues[1]
            byName.getOrPut(name) { mutableMapOf() }[match.groupValues[2]] = props.getProperty(key)
        }
        return byName
            .mapNotNull { (name, fields) ->
                val uid = fields["uid"]?.toIntOrNull() ?: return@mapNotNull null
                val hash = fields["hash"] ?: return@mapNotNull null
                GuestAccount(
                    username = name,
                    uid = uid,
                    sudo = fields["sudo"]?.toBooleanStrictOrNull() ?: false,
                    passwordHash = hash,
                    passwordSetDays = fields["days"]?.toIntOrNull() ?: LEGACY_ACCOUNT_DAYS,
                )
            }.sortedBy { it.username }
    }

    /** One account by name, or null. */
    fun get(username: String): GuestAccount? = list().firstOrNull { it.username == username }

    /** Whether the name is taken — a new account may not reuse it, and a mutation may not miss it. */
    fun contains(username: String): Boolean = get(username) != null

    /** Whether the registry holds nothing; the guard [LinuxUserspaceManager.start] checks before re-projecting. */
    fun isEmpty(): Boolean = list().isEmpty()

    /** The uids the registry has handed out — one input to the next-free-uid search. */
    fun usedUids(): Set<Int> = list().map { it.uid }.toSet()

    /**
     * Adds [account]. Refuses a name already present: two accounts with one name would fight over
     * the same `/etc/passwd` line, and the collision is a bug in the caller, not a state to paper
     * over — so it throws rather than silently overwriting.
     *
     * @throws IllegalStateException when the username is already in the registry
     */
    fun add(account: GuestAccount) {
        val props = read()
        val prefix = "account.${account.username}."
        check(!props.containsKey(prefix + "uid")) { "the account ${account.username} is already registered" }
        put(props, prefix, account)
        write(props)
    }

    /**
     * Drops [username] and every field of it. Returns whether anything was there to drop — false
     * for a name that was not registered, which the remove-account path reports as "already gone"
     * rather than as a failure.
     */
    fun remove(username: String): Boolean {
        val props = read()
        val prefix = "account.$username."
        var removed = false
        for (field in FIELDS) {
            if (props.remove(prefix + field) != null) removed = true
        }
        if (removed) write(props)
        return removed
    }

    /**
     * Replaces [username]'s password hash and the day it was set. Returns false when the name is
     * not registered — a password for a non-existent account is a caller error, and the mutation
     * path reports it as such rather than creating a half-account.
     */
    fun setPassword(
        username: String,
        hash: String,
        days: Int,
    ): Boolean {
        val props = read()
        val prefix = "account.$username."
        if (!props.containsKey(prefix + "uid")) return false
        props.setProperty(prefix + "hash", hash)
        props.setProperty(prefix + "days", days.toString())
        write(props)
        return true
    }

    /**
     * Sets [username]'s elevation flag. Returns false when the name is not registered, for the
     * same reason [setPassword] does.
     */
    fun setSudo(
        username: String,
        sudo: Boolean,
    ): Boolean {
        val props = read()
        val prefix = "account.$username."
        if (!props.containsKey(prefix + "uid")) return false
        props.setProperty(prefix + "sudo", sudo.toString())
        write(props)
        return true
    }

    /**
     * Overwrites the whole registry with [accounts] — the import path's move. An imported
     * userspace's `/etc` files are the newer intent (see the class doc), so whatever this device
     * had is replaced wholesale rather than merged: a merge would keep accounts the user's import
     * deliberately did not carry.
     */
    fun replaceAll(accounts: List<GuestAccount>) {
        val props = Properties()
        for (account in accounts) {
            put(props, "account.${account.username}.", account)
        }
        write(props)
    }

    /**
     * Reads the rootfs's `/etc/passwd`, `/etc/group` and `/etc/shadow` and rebuilds the account
     * list from them — the mirror of [AccountFiles.project], for the one case where the rootfs is
     * the newer intent: an imported userspace.
     *
     * An account is a rootfs entry that is *all three* of:
     *
     *  - a uid of [MIN_GUEST_UID] or above — the system accounts (root, daemon, …) live below it,
     *    and the app's own `ubuntu`/`alpine` account sits above it but is caught by the next rule;
     *  - a real password hash in `/etc/shadow` — one that starts with `$`, the shape every crypt
     *    format uses (`$6$` here, `$2b$`, `$y$` for yescrypt on an imported system). The locked
     *    markers (`*`, `!`, `!!`, empty) are not hashes, and the `ubuntu`/`alpine` accounts are
     *    locked by design, so this is what keeps the system's own account out of the guest list;
     *  - present in all three files consistently — a passwd entry with no shadow entry has no
     *    password to carry.
     *
     * The sudo flag is membership in *either* the `sudo` or the `wheel` group. Both are checked
     * rather than the distro's one: this runs for an imported rootfs whose family the importer may
     * not know with certainty, and an account is elevated by whichever group its distro happens to
     * use — checking both is the reading that is right for either, and a name in neither is not
     * elevated under any of them.
     *
     * Returns the derived list; it does not write the registry. The caller replaces with
     * [replaceAll], which keeps the derive-and-swap two visible steps instead of one that mutates
     * behind the caller's back.
     */
    fun rederive(rootfs: File): List<GuestAccount> {
        val passwd = readLines(File(rootfs, "etc/passwd"))
        val shadow = readLines(File(rootfs, "etc/shadow"))
        val groups = readLines(File(rootfs, "etc/group"))
        // name -> the shadow line's fields, for the accounts that have one.
        val shadowByname =
            shadow
                .mapNotNull { line ->
                    val fields = line.split(":")
                    val name = fields.getOrNull(0)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    name to fields
                }.toMap()
        // The member lists of the two elevation groups, for the sudo flag.
        val sudoMembers = membersOf(groups, "sudo")
        val wheelMembers = membersOf(groups, "wheel")
        return passwd
            .mapNotNull { line ->
                val fields = line.split(":")
                val name = fields.getOrNull(0)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val uid = fields.getOrNull(2)?.toIntOrNull() ?: return@mapNotNull null
                if (uid < MIN_GUEST_UID) return@mapNotNull null
                val shadowFields = shadowByname[name] ?: return@mapNotNull null
                val hash = shadowFields.getOrNull(1).orEmpty()
                // A real hash starts with `$`; the locked markers (`*`, `!`, empty) do not.
                if (!hash.startsWith("$")) return@mapNotNull null
                val days = shadowFields.getOrNull(2)?.toIntOrNull() ?: LEGACY_ACCOUNT_DAYS
                GuestAccount(
                    username = name,
                    uid = uid,
                    sudo = name in sudoMembers || name in wheelMembers,
                    passwordHash = hash,
                    passwordSetDays = days,
                )
            }.sortedBy { it.username }
    }

    /** The member names of [group] in a `/etc/group` body, or empty when the group is absent. */
    private fun membersOf(
        groupLines: List<String>,
        group: String,
    ): Set<String> {
        for (line in groupLines) {
            val fields = line.split(":")
            if (fields.size >= 4 && fields[0] == group) {
                return fields[3].split(",").filter { it.isNotEmpty() }.toSet()
            }
        }
        return emptySet()
    }

    private fun put(
        props: Properties,
        prefix: String,
        account: GuestAccount,
    ) {
        props.setProperty(prefix + "uid", account.uid.toString())
        props.setProperty(prefix + "sudo", account.sudo.toString())
        props.setProperty(prefix + "hash", account.passwordHash)
        props.setProperty(prefix + "days", account.passwordSetDays.toString())
    }

    private fun read(): Properties {
        val props = Properties()
        if (!file.isFile) return props
        // A file that will not load reads as empty rather than throwing: the registry is the
        // source of truth, but a torn one must not brick the userspace — an empty registry means
        // "no accounts", and the next create re-establishes it. The same honesty the state file's
        // readers use.
        runCatching { file.inputStream().use { props.load(it) } }
        return props
    }

    private fun write(props: Properties) {
        file.parentFile?.mkdirs()
        file.outputStream().use { output -> props.store(output, "Eclipse SSH Linux guest accounts") }
    }

    private fun readLines(file: File): List<String> =
        if (file.isFile) {
            runCatching { file.readLines() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

    private companion object {
        /** One `account.<name>.<field>` key; the name carries no `.`, so the split is unambiguous. */
        val ACCOUNT_KEY = Regex("""account\.([a-z0-9_-]+)\.(uid|sudo|hash|days)""")

        val FIELDS = listOf("uid", "sudo", "hash", "days")

        /**
         * The uid floor for a guest account. Android's own uids start at 10000 and the system
         * accounts live below 1000, so 1000 is the line between "the distribution's accounts" and
         * "accounts a person added" — the same line `adduser`'s default starts counting at.
         */
        const val MIN_GUEST_UID = 1000

        /**
         * The last-change day a shadow entry without a parseable one is given. The managers write
         * `19850` for the locked system accounts; an imported entry with a missing or malformed
         * field is treated the same way rather than guessed at.
         */
        const val LEGACY_ACCOUNT_DAYS = 19850
    }
}
