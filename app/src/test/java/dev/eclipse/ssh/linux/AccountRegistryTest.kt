package dev.eclipse.ssh.linux

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The registry's persistence and its two directions of travel: the properties file it lives in
 * (round-trip, mutation, the honest-empty answer to a torn file), and [AccountRegistry.rederive] —
 * the mirror of the projection, for the one case where the rootfs is the newer intent: an imported
 * userspace whose `/etc` files are re-read *into* the registry, replacing whatever this device had.
 *
 * The tests run against real files in temp directories, because the registry's whole job is being
 * a file on disk that outlives the rootfs — an in-memory stand-in would prove nothing about the
 * part that matters.
 */
class AccountRegistryTest {
    /** A registry file of its own, in a temp directory of its own; absent until first written. */
    private fun registryFile(): File =
        Files
            .createTempDirectory("account-registry-test")
            .toFile()
            .apply { deleteOnExit() }
            .resolve("accounts.properties")

    private fun account(
        username: String,
        uid: Int,
        sudo: Boolean = false,
        hash: String = "\$6\$SaltFace12345678\$checksum",
        days: Int = 19850,
    ) = GuestAccount(
        username = username,
        uid = uid,
        sudo = sudo,
        passwordHash = hash,
        passwordSetDays = days,
    )

    /**
     * The round-trip that is the registry's whole reason to exist: an account written through one
     * [AccountRegistry] instance reads back, field for field, through another instance over the
     * same file — the way the userspace manager's instance and the distribution manager's instance
     * (or the next app launch) read the one file the graph passed.
     */
    @Test
    fun `an account written through one registry reads back through another`() {
        val file = registryFile()
        AccountRegistry(file).add(account("alice", 1000, sudo = true, hash = "\$6\$aB\$x", days = 20001))

        val readBack = AccountRegistry(file).list()

        assertThat(readBack).containsExactly(account("alice", 1000, sudo = true, hash = "\$6\$aB\$x", days = 20001))
        val alice = AccountRegistry(file).get("alice")
        assertThat(alice?.passwordHash).isEqualTo("\$6\$aB\$x")
        assertThat(alice?.passwordSetDays).isEqualTo(20001)
        assertThat(alice?.sudo).isTrue()
    }

    /**
     * The list is sorted by username, because [java.util.Properties] does not preserve order and a
     * list that shuffled between two reads of the same state would be a worse answer than one that
     * is merely alphabetical.
     */
    @Test
    fun `the list is sorted by username`() {
        val registry = AccountRegistry(registryFile())
        registry.add(account("zoe", 1002))
        registry.add(account("alice", 1000))
        registry.add(account("mallory", 1001))

        assertThat(registry.list().map { it.username }).containsExactly("alice", "mallory", "zoe").inOrder()
    }

    /**
     * A name cannot be registered twice: two accounts with one name would fight over the same
     * `/etc/passwd` line, and the collision is a bug in the caller, not a state to paper over.
     */
    @Test
    fun `adding a name that is already registered throws`() {
        val registry = AccountRegistry(registryFile())
        registry.add(account("alice", 1000))

        val failure = runCatching { registry.add(account("alice", 1001)) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(IllegalStateException::class.java)
    }

    /**
     * The mutations answer honestly for a name that is not registered — false, not a thrown
     * exception and not a half-account — and the caller's report is built on that answer.
     */
    @Test
    fun `mutations of an unregistered name answer false`() {
        val registry = AccountRegistry(registryFile())

        assertThat(registry.setPassword("nobody", "hash", 19850)).isFalse()
        assertThat(registry.setSudo("nobody", true)).isFalse()
        assertThat(registry.remove("nobody")).isFalse()
        assertThat(registry.list()).isEmpty()
    }

    /**
     * The mutations land on a registered name and persist: the password hash and the day, the
     * elevation flag, and the removal of every field of the name.
     */
    @Test
    fun `the mutations land on a registered name and persist`() {
        val file = registryFile()
        val registry = AccountRegistry(file)
        registry.add(account("alice", 1000))

        assertThat(registry.setPassword("alice", "\$6\$newhash", 20002)).isTrue()
        assertThat(registry.setSudo("alice", true)).isTrue()

        val readBack = AccountRegistry(file).get("alice")
        assertThat(readBack?.passwordHash).isEqualTo("\$6\$newhash")
        assertThat(readBack?.passwordSetDays).isEqualTo(20002)
        assertThat(readBack?.sudo).isTrue()

        assertThat(registry.remove("alice")).isTrue()
        assertThat(AccountRegistry(file).list()).isEmpty()
    }

    /**
     * A registry file that will not load reads as empty rather than throwing: the registry is the
     * source of truth, but a torn one must not brick the userspace — an empty registry means "no
     * accounts", and the next create re-establishes it. The malformed unicode escape is what makes
     * the loader refuse the file outright, before any account key is read.
     */
    @Test
    fun `a torn registry file reads as empty`() {
        val file = registryFile()
        // The invalid escape comes first, so nothing loads ahead of the refusal.
        file.writeText("\\uZZZZ not a properties file\n")

        assertThat(AccountRegistry(file).list()).isEmpty()
        assertThat(AccountRegistry(file).isEmpty()).isTrue()
    }

    /**
     * [AccountRegistry.rederive] reads an imported rootfs's account files into the list: the
     * system accounts below the uid floor are skipped, the locked accounts (the distribution's own
     * `ubuntu`/`alpine`, whose shadow entries are `*` or `!`) are skipped because a locked marker
     * is not a hash, and the guests — uid at or above the floor, a real `$…$` hash, present in all
     * three files — are carried with their uid, their day and their elevation flag.
     */
    @Test
    fun `rederive carries the guests and skips the system and the locked`() {
        val rootfs = etcTree()
        File(rootfs, "etc/passwd").writeText(
            "root:x:0:0:root:/root:/bin/bash\n" +
                "daemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin\n" +
                "ubuntu:x:10150:10150:Ubuntu:/home/ubuntu:/bin/bash\n" +
                "alice:x:1000:1000:Linux Account:/home/alice:/bin/bash\n" +
                "bob:x:1001:1001:Linux Account:/home/bob:/bin/bash\n",
        )
        File(rootfs, "etc/shadow").writeText(
            "root:*:19850:0:99999:7:::\n" +
                "daemon:*:19850:0:99999:7:::\n" +
                "ubuntu:!:19850:0:99999:7:::\n" +
                "alice:\$6\$SaltFace12345678\$ahash:20001:0:99999:7:::\n" +
                "bob:\$6\$SaltFace12345678\$bhash:19850:0:99999:7:::\n",
        )
        File(rootfs, "etc/group").writeText(
            "root:x:0:\n" +
                "sudo:x:27:alice\n" +
                "wheel:x:10:bob\n",
        )

        val derived = AccountRegistry(registryFile()).rederive(rootfs)

        assertThat(derived.map { it.username }).containsExactly("alice", "bob").inOrder()
        val alice = derived.first { it.username == "alice" }
        assertThat(alice.uid).isEqualTo(1000)
        assertThat(alice.passwordHash).isEqualTo("\$6\$SaltFace12345678\$ahash")
        assertThat(alice.passwordSetDays).isEqualTo(20001)
        // Elevated by either group: the importer may not know the family, and a name in `sudo` or
        // in `wheel` is elevated under whichever the distro uses.
        assertThat(alice.sudo).isTrue()
        val bob = derived.first { it.username == "bob" }
        assertThat(bob.sudo).isTrue()
        assertThat(bob.passwordSetDays).isEqualTo(19850)
    }

    /**
     * A guest with no shadow entry has no password to carry, and one whose hash is a locked marker
     * is not a guest at all: both are skipped, because the projection a re-derived registry feeds
     * must never write a shadow line the guest's own `passwd` would refuse.
     */
    @Test
    fun `rederive skips a guest with no shadow entry or a locked hash`() {
        val rootfs = etcTree()
        File(rootfs, "etc/passwd").writeText(
            "root:x:0:0:root:/root:/bin/bash\n" +
                "ghost:x:1000:1000:Ghost:/home/ghost:/bin/bash\n" +
                "locked:x:1001:1001:Locked:/home/locked:/bin/bash\n",
        )
        File(rootfs, "etc/shadow").writeText(
            "root:*:19850:0:99999:7:::\n" +
                "locked:!::0:99999:7:::\n",
        )
        File(rootfs, "etc/group").writeText("root:x:0:\n")

        val derived = AccountRegistry(registryFile()).rederive(rootfs)

        assertThat(derived).isEmpty()
    }

    /**
     * [AccountRegistry.replaceAll] is the import path's move: whatever this device had is replaced
     * wholesale, because the archive the user imported carries accounts this device never knew
     * about and a merge would keep accounts the user's import deliberately did not carry.
     */
    @Test
    fun `replaceAll swaps the whole registry`() {
        val file = registryFile()
        val registry = AccountRegistry(file)
        registry.add(account("olduser", 1000))

        registry.replaceAll(listOf(account("imported", 1001, sudo = true)))

        val readBack = AccountRegistry(file).list()
        assertThat(readBack.map { it.username }).containsExactly("imported")
        assertThat(readBack.single().sudo).isTrue()
    }

    /**
     * A rootfs with no account files at all re-derives as empty — the honest answer for an archive
     * that carries no guests, and the safe direction for the import path that replaces the
     * registry with it: no accounts, rather than the previous device's accounts re-projected into
     * a userspace that never asked for them.
     */
    @Test
    fun `rederive of a rootfs with no account files is empty`() {
        val rootfs = etcTree()

        assertThat(AccountRegistry(registryFile()).rederive(rootfs)).isEmpty()
    }

    /** A bare `etc/` directory: the tree [AccountRegistry.rederive] reads its files from. */
    private fun etcTree(): File =
        Files
            .createTempDirectory("rederive-rootfs")
            .toFile()
            .apply { deleteOnExit() }
            .also { File(it, "etc").mkdirs() }
}
