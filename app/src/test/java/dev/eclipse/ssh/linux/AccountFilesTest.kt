package dev.eclipse.ssh.linux

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * The account projection and its validation, against a temp directory standing in for a rootfs —
 * the file-level half of the guest-account feature, with the manager-level wiring pinned in
 * [UbuntuDistributionManagerTest] and [LinuxUserspaceManagerTest].
 *
 * What these tests hold to account is the contract [AccountFiles.project] states for itself: the
 * three `/etc` files are rewritten as whole documents, compare-then-write, so a re-projection over
 * an already-correct rootfs costs one read of three small files and nothing else — and the line
 * formats are the ones a real `login`, `su` and `sudo` read, because a line that parses here and
 * not in the guest is a password that is refused the first time it is used.
 */
class AccountFilesTest {
    // ------------------------------------------------------------------ fixtures

    /** A temp directory standing in for an Ubuntu-Base-shaped rootfs: the three account files. */
    private fun rootfs(): File {
        val root = Files.createTempDirectory("account-files").toFile().apply { deleteOnExit() }
        val etc = File(root, "etc").apply { mkdirs() }
        File(etc, "passwd").writeText("root:x:0:0:root:/root:/bin/bash\ndaemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin\n")
        File(etc, "group").writeText("root:x:0:\ndaemon:x:1:\n")
        File(etc, "shadow").writeText("root:*:19850:0:99999:7:::\ndaemon:*:19850:0:99999:7:::\n")
        return root
    }

    /** A guest account in the shape the registry holds one: a hash the projection copies as-is. */
    private fun account(
        username: String,
        uid: Int,
        sudo: Boolean = false,
    ) = GuestAccount(
        username = username,
        uid = uid,
        sudo = sudo,
        passwordHash = "\$6\$Saltsalt1234567\$fakehashforprojectiontests",
        passwordSetDays = 19850,
    )

    /**
     * A registry file of its own, in a temp directory of its own: the registry is a file on disk
     * like any other fixture here, and a fixed path shared between tests would let one test's
     * accounts answer another test's questions.
     */
    private fun registryFile(): File =
        Files
            .createTempDirectory("account-registry")
            .toFile()
            .apply { deleteOnExit() }
            .resolve("accounts.properties")

    private fun lines(file: File): List<String> = file.readLines()

    // ------------------------------------------------------------------ the projection

    /**
     * The three lines one guest account produces, in the shapes a real `login`, `su` and `sudo`
     * read: the passwd line with its private gid, the group line with the gid equal to the uid
     * (the USERGROUPS_ENAB idiom — a stored separate gid would only be a way for the two to
     * disagree), the elevation group's member list carrying the name, and the shadow line in the
     * field order the file's own entries use. The distribution's own lines survive beside them.
     */
    @Test
    fun `the projection writes the exact passwd group and shadow lines a login needs`() {
        val root = rootfs()
        val changed =
            AccountFiles.project(root, listOf(account("alice", 1000, sudo = true)), "sudo", 27, "/bin/bash")

        assertThat(changed).isTrue()
        val passwd = lines(File(root, "etc/passwd"))
        assertThat(passwd).contains("alice:x:1000:1000:Linux Account:/home/alice:/bin/bash")
        // The distribution's own lines are kept, in their order, ahead of the guest's.
        assertThat(passwd.first()).isEqualTo("root:x:0:0:root:/root:/bin/bash")
        val group = lines(File(root, "etc/group"))
        assertThat(group).contains("alice:x:1000:")
        assertThat(group).contains("sudo:x:27:alice")
        val shadow = lines(File(root, "etc/shadow"))
        assertThat(shadow).contains("alice:\$6\$Saltsalt1234567\$fakehashforprojectiontests:19850:0:99999:7:::")
    }

    /**
     * Re-projecting an unchanged registry writes nothing: the second pass compares the desired
     * documents with what is on disk, finds them equal, and returns false — the property
     * [LinuxUserspaceManager.start] rests on when it re-projects on every start.
     */
    @Test
    fun `re-projecting an unchanged registry writes nothing`() {
        val root = rootfs()
        val accounts = listOf(account("alice", 1000, sudo = true), account("bob", 1001))
        AccountFiles.project(root, accounts, "sudo", 27, "/bin/bash")
        val before =
            listOf("etc/passwd", "etc/group", "etc/shadow").map { File(root, it).readText() }

        val changed = AccountFiles.project(root, accounts, "sudo", 27, "/bin/bash")

        assertThat(changed).isFalse()
        val after =
            listOf("etc/passwd", "etc/group", "etc/shadow").map { File(root, it).readText() }
        assertThat(after).isEqualTo(before)
    }

    /**
     * The elevation group's member list is reconciled against the registry, idempotently, and the
     * distribution's own members are kept: `root` on the shipped line survives, the guest's name
     * comes and goes with its sudo flag, and a second pass over the reconciled line writes
     * nothing. Turning elevation off is a projection away, not a rewrite of the file.
     */
    @Test
    fun `the elevation group member list is reconciled and idempotent`() {
        val root = rootfs()
        // A rootfs that ships a sudo group with a member of its own.
        File(root, "etc/group").appendText("sudo:x:27:root\n")
        val accounts = listOf(account("alice", 1000, sudo = true))

        AccountFiles.project(root, accounts, "sudo", 27, "/bin/bash")
        var group = lines(File(root, "etc/group"))
        assertThat(group).contains("sudo:x:27:root,alice")

        // Elevation off: the name leaves the member list, the distribution's member stays.
        AccountFiles.project(root, listOf(account("alice", 1000, sudo = false)), "sudo", 27, "/bin/bash")
        group = lines(File(root, "etc/group"))
        assertThat(group).contains("sudo:x:27:root")

        // And the reconciled state re-projects as a no-op.
        assertThat(AccountFiles.project(root, listOf(account("alice", 1000, sudo = false)), "sudo", 27, "/bin/bash"))
            .isFalse()
    }

    /**
     * The elevation group is created only when there is someone to put in it, and it carries the
     * gid the family's tooling expects: 27 on the apt family, 10 on Alpine — and an install with
     * no elevated account does not invent the group at all, because a line no distribution
     * shipped and no user asked for is litter.
     */
    @Test
    fun `the elevation group is created when absent with the family gid, and not when nobody wants it`() {
        // Ubuntu shape: no sudo group shipped, one elevated guest.
        val ubuntu = rootfs()
        AccountFiles.project(ubuntu, listOf(account("alice", 1000, sudo = true)), "sudo", 27, "/bin/bash")
        assertThat(lines(File(ubuntu, "etc/group"))).contains("sudo:x:27:alice")

        // Alpine shape: alpine-baselayout ships wheel:x:10:root; the guest joins it, gid 10 kept.
        val alpine = rootfs()
        File(alpine, "etc/group").writeText("root:x:0:\nwheel:x:10:root\n")
        AccountFiles.project(alpine, listOf(account("alice", 1000, sudo = true)), "wheel", 10, "/bin/sh")
        assertThat(lines(File(alpine, "etc/group"))).contains("wheel:x:10:root,alice")

        // No elevated account: the group is not invented.
        val plain = rootfs()
        AccountFiles.project(plain, listOf(account("bob", 1000, sudo = false)), "sudo", 27, "/bin/bash")
        assertThat(lines(File(plain, "etc/group")).none { it.startsWith("sudo:") }).isTrue()
    }

    /**
     * The home is created when missing at mode `0750` and seeded from `/etc/skel`, and the seed
     * copies only files the home does not already have: a re-projection never overwrites a
     * `.bashrc` the user has since edited, and a home that is already there stays exactly as it
     * is.
     */
    @Test
    fun `the home is created at mode 0750 and seeded from skel without overwriting`() {
        val root = rootfs()
        val skel = File(root, "etc/skel").apply { mkdirs() }
        File(skel, ".bashrc").writeText("# skel bashrc\n")
        File(skel, ".profile").writeText("# skel profile\n")

        AccountFiles.project(root, listOf(account("alice", 1000)), "sudo", 27, "/bin/bash")

        val home = File(root, "home/alice")
        assertThat(home.isDirectory).isTrue()
        // The canonical string form, not the set's own toString: the mode is what a login shell's
        // `ls -ld` shows, and the comparison has to be against that shape.
        val permissions = PosixFilePermissions.toString(Files.getPosixFilePermissions(home.toPath()))
        assertThat(permissions).isEqualTo("rwxr-x---")
        assertThat(File(home, ".bashrc").readText()).isEqualTo("# skel bashrc\n")
        assertThat(File(home, ".profile").readText()).isEqualTo("# skel profile\n")

        // The user edits their bashrc; the next projection leaves it alone.
        File(home, ".bashrc").writeText("# my edits\n")
        AccountFiles.project(root, listOf(account("alice", 1000)), "sudo", 27, "/bin/bash")
        assertThat(File(home, ".bashrc").readText()).isEqualTo("# my edits\n")
    }

    // ------------------------------------------------------------------ removal

    /**
     * Removal drops the account from all three files and takes its home with it — and a second
     * removal, with nothing left to drop, reports that honestly instead of failing.
     */
    @Test
    fun `removal drops the account from all three files and its home`() {
        val root = rootfs()
        AccountFiles.project(root, listOf(account("alice", 1000, sudo = true)), "sudo", 27, "/bin/bash")
        assertThat(File(root, "home/alice").isDirectory).isTrue()

        val changed = AccountFiles.removeFromFiles(root, "alice", "sudo")

        assertThat(changed).isTrue()
        assertThat(lines(File(root, "etc/passwd")).none { it.startsWith("alice:") }).isTrue()
        assertThat(lines(File(root, "etc/group")).none { it.startsWith("alice:") }).isTrue()
        assertThat(lines(File(root, "etc/shadow")).none { it.startsWith("alice:") }).isTrue()
        assertThat(lines(File(root, "etc/group")).none { it.startsWith("sudo:x:27:alice") }).isTrue()
        assertThat(File(root, "home/alice").exists()).isFalse()
        // The distribution's own lines are untouched by a removal.
        assertThat(lines(File(root, "etc/passwd")).first()).isEqualTo("root:x:0:0:root:/root:/bin/bash")

        assertThat(AccountFiles.removeFromFiles(root, "alice", "sudo")).isFalse()
    }

    // ------------------------------------------------------------------ validation

    /**
     * The name rules, in the order the user experiences them: a malformed name is reported as
     * malformed even when it is also reserved, because "fix the shape first" is the more
     * actionable sentence. Uppercase, a leading digit and a 33rd character are all shape failures;
     * the 32-character name is the boundary the shape allows.
     */
    @Test
    fun `username shape is checked first, at a thirty-two character boundary`() {
        assertThat(validateNewAccount("Alice", "password1", emptySet()))
            .isInstanceOf(AccountError.InvalidUsername::class.java)
        assertThat(validateNewAccount("1alice", "password1", emptySet()))
            .isInstanceOf(AccountError.InvalidUsername::class.java)
        assertThat(validateNewAccount("a".repeat(33), "password1", emptySet()))
            .isInstanceOf(AccountError.InvalidUsername::class.java)
        assertThat(validateNewAccount("a".repeat(32), "password1", emptySet())).isNull()
        assertThat(validateNewAccount("_under_score", "password1", emptySet())).isNull()
        assertThat(validateNewAccount("dash-name", "password1", emptySet())).isNull()
    }

    /**
     * The reserved names — the distribution's own accounts, which a guest may not take — and the
     * password floor. A reserved name with a too-short password is reported reserved: the name is
     * the part of the form that can never be fixed, so it is the part worth saying first.
     */
    @Test
    fun `reserved names and the password floor are refused`() {
        for (reserved in listOf("root", "ubuntu", "debian", "alpine")) {
            assertThat(validateNewAccount(reserved, "password1", emptySet()))
                .isInstanceOf(AccountError.ReservedUsername::class.java)
        }
        assertThat(validateNewAccount("root", "short", emptySet()))
            .isInstanceOf(AccountError.ReservedUsername::class.java)
        assertThat(validateNewAccount("alice", "short", emptySet()))
            .isInstanceOf(AccountError.PasswordTooShort::class.java)
        assertThat(validateNewAccount("alice", "pass1234", emptySet())).isNull()
    }

    /**
     * A name that is already a login — the rootfs's own, or one this app registered earlier —
     * cannot be taken twice: the collision is caught before anything is written, which is what
     * keeps two accounts from fighting over one `/etc/passwd` line.
     */
    @Test
    fun `an existing login cannot be taken twice`() {
        assertThat(validateNewAccount("daemon", "password1", setOf("daemon")))
            .isInstanceOf(AccountError.ExistingLogin::class.java)
    }

    // ------------------------------------------------------------------ prepareAccounts

    /**
     * The batch is all-or-nothing: the first request that breaks a rule aborts the whole batch and
     * throws, and nothing is registered — not the requests before the failing one. A half-created
     * batch is a state the user did not ask for and cannot see, and the names in it would collide
     * with themselves on the retry.
     */
    @Test
    fun `a batch that breaks a rule anywhere registers nothing`() {
        val root = rootfs()
        val registry = AccountRegistry(registryFile())

        val failure =
            runCatching {
                prepareAccounts(
                    root,
                    registry,
                    listOf(
                        LinuxAccountRequest("alice", "password1", sudo = true),
                        LinuxAccountRequest("BOB", "password2"),
                    ),
                )
            }.exceptionOrNull()

        assertThat(failure).isInstanceOf(AccountError.InvalidUsername::class.java)
        assertThat(registry.list()).isEmpty()
        // And nothing reached the rootfs either: the projection has not run.
        assertThat(lines(File(root, "etc/passwd")).none { it.startsWith("alice:") }).isTrue()
    }

    /**
     * A batch asking for the same name twice is refused the way any taken name is: the second of
     * the pair meets the first as an existing login, and nothing is registered.
     */
    @Test
    fun `a batch that names the same account twice registers nothing`() {
        val root = rootfs()
        val registry = AccountRegistry(registryFile())

        val failure =
            runCatching {
                prepareAccounts(
                    root,
                    registry,
                    listOf(LinuxAccountRequest("alice", "password1"), LinuxAccountRequest("alice", "password2")),
                )
            }.exceptionOrNull()

        assertThat(failure).isInstanceOf(AccountError.ExistingLogin::class.java)
        assertThat(registry.list()).isEmpty()
    }

    /**
     * The uid is the smallest free one at or above the floor, computed against both the rootfs's
     * existing `/etc/passwd` and the registry — an account the registry holds but a repair has not
     * yet re-projected still occupies its uid, and handing it out twice would collide on the next
     * projection.
     */
    @Test
    fun `uids are assigned from the first free slot at or above the floor`() {
        val root = rootfs()
        // The rootfs already carries 1000; the registry already holds 1002.
        File(root, "etc/passwd").appendText("busy:x:1000:1000:Busy:/home/busy:/bin/bash\n")
        val registry = AccountRegistry(registryFile())
        registry.add(account("carol", 1002))

        val created =
            prepareAccounts(
                root,
                registry,
                listOf(LinuxAccountRequest("alice", "password1"), LinuxAccountRequest("bob", "password2")),
            )

        assertThat(created.map { it.uid }).containsExactly(1001, 1003).inOrder()
        assertThat(registry.list().map { it.username }).containsExactly("alice", "bob", "carol").inOrder()
    }

    /**
     * A name the registry holds but the rootfs does not (a repair has not re-projected it yet) is
     * still taken: the registry and the rootfs are one set of logins as far as validation is
     * concerned, and a name handed out twice is a collision waiting for the next projection.
     */
    @Test
    fun `a registry-held name is as taken as a rootfs-held one`() {
        val root = rootfs()
        val registry = AccountRegistry(registryFile())
        registry.add(account("alice", 1000))

        val failure =
            runCatching {
                prepareAccounts(root, registry, listOf(LinuxAccountRequest("alice", "password1")))
            }.exceptionOrNull()

        assertThat(failure).isInstanceOf(AccountError.ExistingLogin::class.java)
    }
}
