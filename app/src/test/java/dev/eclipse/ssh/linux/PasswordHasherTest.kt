package dev.eclipse.ssh.linux

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * [PasswordHasher] pinned to the references, not to itself.
 *
 * Every vector below is a value an implementation outside this repo produced — `openssl passwd -6`
 * (OpenSSL 3.5.7) for the default-rounds ones, each cross-checked byte-for-byte against glibc's
 * own `crypt_r` reached through `perl -e 'print crypt($pw, "$6$salt$")'`, the exact function
 * pam_unix calls and the one that will verify these hashes on a guest. The two references agree
 * with each other on every vector openssl can produce; where they are the only source — the
 * `rounds=1000` pair, because this OpenSSL's `passwd` CLI has no `-rounds` option — the vector is
 * glibc's own, which is the more authoritative of the two for a hash pam_unix must accept.
 *
 * The vectors are hardcoded rather than generated at test time on purpose: a test that regenerated
 * its expectations with the code under test would pin a bug instead of catching one, and the
 * `$6$` scheme has enough quietly-failable steps (the ds repetition's shape, the transposition,
 * the low-bits-first encoding) that an expectation recomputed by the same mistake is no
 * expectation at all.
 */
class PasswordHasherTest {
    private companion object {
        /** The salts the vectors were generated with; 16 characters each, from the crypt alphabet. */
        const val SALT_PLAIN = "SaltFace12345678"
        const val SALT_DOTS_SLASHES = "a.b/cDEfgHIjKlMN"
        const val SALT_SECOND = "ZZaa//99bbQQzz22"

        /**
         * (password, salt, rounds, the hash openssl and glibc produced) — the whole evidence table.
         * Lengths 8, 64, 200 and 256 carry the password-length cases the algorithm weaves into the
         * digest chain; the Unicode password carries the encoding (UTF-8 bytes, hashed as such);
         * the `.` and `/` salts carry the salt characters that are *not* in standard base64's
         * alphabet; the rounds=1000 pair carries a non-default round count.
         */
        val VECTORS =
            listOf(
                Quad(
                    "passw0rd",
                    SALT_PLAIN,
                    5000,
                    "\$6\$SaltFace12345678\$RZVa/Hm7sLwptEkBpAqk9FqURnCoFbacfEdoifGd2f4IUOwRXCes1FRzdpn4819vB9oPktULZUpzk0eI6ZRId1",
                ),
                Quad(
                    "passw0rd",
                    SALT_SECOND,
                    5000,
                    "\$6\$ZZaa//99bbQQzz22\$2UeICJAwAKLL.TzfWkpH5FZSv5hzJ0tIlnMy9.g88qacnacOF.fe.cKyYfhCe2.ZIS0BY3hsBvPEN59545PlJ.",
                ),
                Quad(
                    "a".repeat(64),
                    SALT_PLAIN,
                    5000,
                    "\$6\$SaltFace12345678\$phLeo6L4/pWvkTUh4xZ9EGTGa2mIsBgWS1fHEiO6durNeMFuNoAL5IkSATfSfpc4e8kXQZOAf6ap9PNsUSlEF1",
                ),
                Quad(
                    "b".repeat(200),
                    SALT_PLAIN,
                    5000,
                    "\$6\$SaltFace12345678\$Zowe.KjOQqAAqOt6PG5mkrvlnM2h724un5iy82GKIY2DAojq8O5r/XQ8hXL7Yt8dUhoBP5HvAc2W9.HkpDlTF.",
                ),
                Quad(
                    "c".repeat(256),
                    SALT_PLAIN,
                    5000,
                    "\$6\$SaltFace12345678\$UB.fyE4RxAyNX/nXROVtV4/qZ.p5heP5pqUwVnT4CyQP2YmXv8Bo5Rm9wtp.bZZTtqeVS82TxZ3CO5llYz0Z60",
                ),
                Quad(
                    "pässwörd-☃-1234",
                    SALT_DOTS_SLASHES,
                    5000,
                    "\$6\$a.b/cDEfgHIjKlMN\$jEFwzTOazMQWSSGg3iLg4vl1Hm2.6XYT9/v9qpmj9pkwZYkF0IrBXiZi87dHcqfNlsKaRuMnFbriEAR.nXNJC0",
                ),
                Quad(
                    "passw0rd",
                    SALT_DOTS_SLASHES,
                    5000,
                    "\$6\$a.b/cDEfgHIjKlMN\$ZhUnu6x3gZn.FZmFqDKcTPRJKsA1nYf12DmT7wfTt5Yq6zFr9EWkVgrnj1jM5j3l0aVlVS/J14yhuZxLcbT/f0",
                ),
                Quad(
                    "passw0rd",
                    SALT_PLAIN,
                    1000,
                    "\$6\$rounds=1000\$SaltFace12345678\$jOu8wmzo1XIWTemfNLBQ7/TGc196e/8VJ/3J1rkoj49I39ey2gmVoKZp1EMpvgv2.l3jPz2BMsYsPAAZWpN0d1",
                ),
                Quad(
                    "passw0rd",
                    SALT_DOTS_SLASHES,
                    1000,
                    "\$6\$rounds=1000\$a.b/cDEfgHIjKlMN\$vMrzaLsmxhJID5La47gItp8PYEAg0qkMVfP9MRgZNkpfxqonAlvl.b/deGMC2CDZOJ/CQZPZ26O.zb0gq/cxI.",
                ),
            )
    }

    /** One vector: the inputs and the hash the outside references produced for them. */
    private data class Quad(
        val password: String,
        val salt: String,
        val rounds: Int,
        val expected: String,
    )

    /**
     * The whole evidence table in one walk: every vector, both round counts, every length and salt
     * shape, reproduced exactly. This is the test that would have caught the ds step's repetition
     * shape being wrong — the cycled-to-a-total-length shape agrees with the copies shape only one
     * round in sixteen, and every one of these vectors is a round the wrong shape loses.
     */
    @Test
    fun `every vector is the one openssl passwd -6 and glibc's crypt_r produced`() {
        for (vector in VECTORS) {
            assertThat(PasswordHasher.hash(vector.password, vector.salt, vector.rounds))
                .isEqualTo(vector.expected)
        }
    }

    /**
     * The same inputs always produce the same hash — the property the registry's persistence and
     * the test vectors above both rest on. Two calls, one salt, one answer.
     */
    @Test
    fun `the same salt and password always produce the same hash`() {
        val first = PasswordHasher.hash("passw0rd", SALT_PLAIN)
        val second = PasswordHasher.hash("passw0rd", SALT_PLAIN)
        assertThat(first).isEqualTo(second)
        assertThat(first).isEqualTo(VECTORS[0].expected)
    }

    /**
     * Two accounts with the same password do not share a hash: the salt is what separates them,
     * and the vectors carry the pair — the same password under two salts, two different checksums,
     * each matching its own vector.
     */
    @Test
    fun `a different salt produces a different hash`() {
        val plain = PasswordHasher.hash("passw0rd", SALT_PLAIN)
        val other = PasswordHasher.hash("passw0rd", SALT_SECOND)
        assertThat(plain).isNotEqualTo(other)
        assertThat(plain).isEqualTo(VECTORS[0].expected)
        assertThat(other).isEqualTo(VECTORS[1].expected)
    }

    /**
     * [PasswordHasher.verify] accepts every hash it is supposed to accept: each reference vector
     * verifies against its own password — including the `rounds=1000` pair, whose stored round
     * count the parser has to read back — and a hash made here with a generated salt verifies
     * against the password it was made from.
     */
    @Test
    fun `verify accepts the password its own hash was made from`() {
        for (vector in VECTORS) {
            assertThat(PasswordHasher.verify(vector.password, vector.expected)).isTrue()
        }
        val generated = PasswordHasher.hash("passw0rd")
        assertThat(PasswordHasher.verify("passw0rd", generated)).isTrue()
    }

    /**
     * [PasswordHasher.verify] rejects a wrong password — against a hash made here and against a
     * reference vector, because a verify that only ever meets hashes of its own making proves
     * nothing about the guest's.
     */
    @Test
    fun `verify rejects a wrong password`() {
        val own = PasswordHasher.hash("passw0rd", SALT_PLAIN)
        assertThat(PasswordHasher.verify("wrongpassword", own)).isFalse()
        assertThat(PasswordHasher.verify("passw0rX", VECTORS[0].expected)).isFalse()
        // One character different at either end of a long password: the length is woven into the
        // digest, and so is every byte of it.
        assertThat(PasswordHasher.verify("a".repeat(63) + "b", VECTORS[2].expected)).isFalse()
    }

    /**
     * A stored value that is not a `$6$` hash reads as "does not match" rather than throwing: a
     * sha256 hash, a plaintext field, an empty string, and the `$6$` shape with its parts missing
     * are all answers the caller can act on, and an exception there would be a worse answer than
     * `false`.
     */
    @Test
    fun `verify answers false for a hash of another scheme or a half-shaped one`() {
        assertThat(PasswordHasher.verify("passw0rd", "\$2b\$SaltFace12345678\$checksum")).isFalse()
        assertThat(PasswordHasher.verify("passw0rd", "\$5\$SaltFace12345678\$checksum")).isFalse()
        assertThat(PasswordHasher.verify("passw0rd", "plaintext")).isFalse()
        assertThat(PasswordHasher.verify("passw0rd", "")).isFalse()
        assertThat(PasswordHasher.verify("passw0rd", "\$6\$")).isFalse()
        assertThat(PasswordHasher.verify("passw0rd", "\$6\$SaltFace12345678\$")).isFalse()
        assertThat(PasswordHasher.verify("passw0rd", "\$6\$SaltFace12345678")).isFalse()
    }

    /**
     * A `$6$` hash that does not parse — a checksum truncated to the wrong length, a round count
     * below the floor, a round count that is not a number — reads as "does not match" rather than
     * throwing, the same honesty as a hash of another scheme entirely.
     */
    @Test
    fun `verify answers false for a corrupt sha-512 crypt hash`() {
        val good = VECTORS[0].expected
        assertThat(PasswordHasher.verify("passw0rd", good.dropLast(1))).isFalse()
        assertThat(PasswordHasher.verify("passw0rd", "\$6\$rounds=0\$SaltFace12345678\$x")).isFalse()
        assertThat(PasswordHasher.verify("passw0rd", "\$6\$rounds=abc\$SaltFace12345678\$x")).isFalse()
        assertThat(PasswordHasher.verify("passw0rd", "\$6\$rounds=1000\$SaltFace12345678")).isFalse()
    }

    /**
     * A generated salt is sixteen characters — the maximum the format carries — and every character
     * is one the crypt alphabet allows, over enough draws that a character outside it would show.
     */
    @Test
    fun `generateSalt produces sixteen characters from the crypt alphabet`() {
        val alphabet = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        repeat(200) {
            val salt = PasswordHasher.generateSalt()
            assertThat(salt).hasLength(16)
            for (character in salt) {
                assertThat(alphabet.contains(character)).isTrue()
            }
        }
    }

    /**
     * The stored form carries `rounds=` exactly when the count is not the default: glibc's own
     * `passwd` omits the segment at 5000, and so does this — a hash written here reads to the
     * guest's tools as one written by the guest's own `passwd`.
     */
    @Test
    fun `a rounds count other than the default is stored as an explicit rounds segment`() {
        val explicit = PasswordHasher.hash("passw0rd", SALT_PLAIN, 1000)
        assertThat(explicit).startsWith("\$6\$rounds=1000\$")
        assertThat(explicit).isEqualTo(VECTORS[7].expected)
        val default = PasswordHasher.hash("passw0rd", SALT_PLAIN)
        assertThat(default).doesNotContain("rounds=")
        assertThat(default).isEqualTo(VECTORS[0].expected)
    }

    /**
     * A salt the format cannot carry is refused at the door: longer than sixteen characters (the
     * format truncates, and a truncated salt would produce a hash the caller's salt never asked
     * for), carrying a character outside the alphabet, or a round count below the floor. Each of
     * these would otherwise produce — silently — a hash the guest refuses, which is the failure
     * this whole file exists to avoid.
     */
    @Test
    fun `a salt or round count the format cannot carry is refused`() {
        assertThat(runCatching { PasswordHasher.hash("passw0rd", "S".repeat(17)) }.exceptionOrNull())
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(runCatching { PasswordHasher.hash("passw0rd", "has\$dollar12345678") }.exceptionOrNull())
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(runCatching { PasswordHasher.hash("passw0rd", "with space1234567") }.exceptionOrNull())
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(runCatching { PasswordHasher.hash("passw0rd", SALT_PLAIN, rounds = 0) }.exceptionOrNull())
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
