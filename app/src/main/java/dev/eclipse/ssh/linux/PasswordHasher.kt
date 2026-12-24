package dev.eclipse.ssh.linux

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SHA-512 crypt (`$6$`), the password hash a Linux guest's `pam_unix` verifies against — so this
 * is not a hash the app merely stores, it is one the *guest* must be able to check. A wrong
 * implementation here does not fail loudly at creation time; it fails silently the first time the
 * user runs `su` or `sudo` inside the rootfs and the password they just set is refused. That is
 * why every vector in [PasswordHasherTest] is a value `openssl passwd -6` and glibc's own
 * `crypt_r` — the exact function pam_unix calls — produced, and why this file reproduces the
 * algorithm rather than reaching for a library: Android ships no crypt(3), so the only way the
 * hash the app writes into `/etc/shadow` is the hash the guest recognises is one this file computes
 * the same way glibc does.
 *
 * ## The algorithm, in the order it runs
 *
 * The `$6$` scheme (Robert Coffey's design, as glibc implements it) is a sequence of SHA-512
 * digests, each feeding the next, so the cost of one hash is [rounds] SHA-512 computations:
 *
 *  1. `db` — `SHA-512(password + salt + password)`.
 *  2. `da` — `SHA-512(password + salt + db` repeated to the password's length, then once more for
 *     each bit of the password's length, low bit first: `db` when the bit is 1, the password when
 *     it is 0`).` The password's own length is therefore part of what is hashed, which is why two
 *     passwords of the same characters but different lengths never collide here.
 *  3. `dp` — `SHA-512(password` repeated as many times as it is long`)`, then that digest repeated
 *     to the password's length. A stand-in for the password itself in the rounds below, so the
 *     rounds never re-hash the raw bytes.
 *  4. `ds` — `SHA-512(salt` repeated `16 + da[0]` times`)`, truncated to the salt's length. The
 *     salt, stretched by the first byte of `da`.
 *  5. `dc` — the rounds loop, [rounds] iterations. Each iteration hashes a combination of `dc`,
 *     `dp` and `ds` chosen by whether the iteration index is a multiple of 2, 3 and 7 — the
 *     pattern repeats every 42 (lcm of 2, 3, 7), which is why the original spec's loop and any
 *     optimisation of it agree. The first iteration starts from `da`.
 *  6. The encoding: `dc`'s 64 bytes are transposed through a fixed permutation, then base64'd with
 *     the crypt alphabet (`./0-9A-Za-z`, *not* the standard `A-Za-z0-9+/`), low bits of each byte
 *     first. The transposition is why the decoded output is not the digest in order — a fact that
 *     cost an afternoon to discover the hard way, and the reason the test vectors are compared
 *     whole rather than field by field.
 *
 * ## What this does deliberately not do
 *
 * It does not truncate the password. glibc's `crypt_r` refuses passwords of 512 bytes and above
 * (it returns `*0`), and `openssl passwd` truncates to 256 — with a warning, not silently — so the
 * two references disagree above 256 bytes, and there is no single correct behaviour to match up
 * there. This hashes the whole password, which matches glibc byte-for-byte for every length
 * glibc itself accepts (up to 511) and matches `openssl` for every length openssl does not
 * truncate (up to 256). A password
 * long enough to fall outside glibc's range would produce a hash the guest could never verify, so
 * the account layer's validation is where a ceiling belongs, not here.
 *
 * It uses [MessageDigest] (SHA-512) and nothing else. The scheme is raw SHA-512 throughout — there
 * is no HMAC anywhere in it, so [javax.crypto.Mac] is deliberately not imported: an unused
 * dependency on a password path is a dependency that can drift.
 *
 * @see PasswordHasherTest for the openssl/glibc vectors this is pinned to
 */
object PasswordHasher {
    /**
     * The default round count, and the one glibc uses when a stored hash omits `rounds=`. Chosen
     * to match glibc's own default rather than a "secure" larger number: the point of the rounds
     * is to make a stolen `/etc/shadow` expensive to attack, and 5000 is the value the guest's
     * tools assume when the field is absent — a different default here would mean every hash this
     * app writes carries an explicit `rounds=` the guest's own `passwd` would not.
     */
    const val DEFAULT_ROUNDS: Int = 5000

    /** The crypt base64 alphabet: `.` and `/` first, where standard base64 has `+` and `/`. */
    private const val ALPHABET = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

    /**
     * The fixed byte permutation the final digest is transposed through before encoding. Not
     * derivable by eye — it is part of the `$6$` specification, and any other ordering produces a
     * hash the guest refuses. The indices are `dc`'s byte positions, read out in output order.
     */
    private val TRANSPOSE =
        intArrayOf(
            42,
            21,
            0,
            1,
            43,
            22,
            23,
            2,
            44,
            45,
            24,
            3,
            4,
            46,
            25,
            26,
            5,
            47,
            48,
            27,
            6,
            7,
            49,
            28,
            29,
            8,
            50,
            51,
            30,
            9,
            10,
            52,
            31,
            32,
            11,
            53,
            54,
            33,
            12,
            13,
            55,
            34,
            35,
            14,
            56,
            57,
            36,
            15,
            16,
            58,
            37,
            38,
            17,
            59,
            60,
            39,
            18,
            19,
            61,
            40,
            41,
            20,
            62,
            63,
        )

    private val RANDOM = SecureRandom()

    /**
     * Hashes [password] the way glibc's `crypt_r` does, and returns the full stored form —
     * `$6$<salt>$<checksum>`, or `$6$rounds=<n>$<salt>$<checksum>` when [rounds] is not
     * [DEFAULT_ROUNDS] (the spec permits omitting `rounds=` at the default, and glibc's own
     * `passwd` does, so this does too).
     *
     * @param password the plaintext; encoded UTF-8, never truncated (see the class doc for the
     *   glibc length ceiling and why a ceiling belongs above this layer, not here)
     * @param salt the salt, 0 to 16 characters from `[./0-9A-Za-z]`; null generates one (see
     *   [generateSalt]). A caller that passes its own salt gets a deterministic hash — which is
     *   what makes the test vectors reproducible — but a real account must use a generated salt so
     *   two accounts with the same password do not share a hash.
     * @param rounds the SHA-512 iteration count; [DEFAULT_ROUNDS] unless a test pins another
     * @throws IllegalArgumentException when [salt] is too long or carries a character outside the
     *   crypt alphabet, or [rounds] is below 1 — a bad salt or round count would otherwise produce
     *   a hash the guest silently refuses, which is the failure this whole file exists to avoid
     */
    fun hash(
        password: String,
        salt: String? = null,
        rounds: Int = DEFAULT_ROUNDS,
    ): String {
        require(rounds >= 1) { "rounds must be at least 1, got $rounds" }
        val saltValue = salt ?: generateSalt()
        require(saltValue.length <= MAX_SALT_LENGTH) {
            "the salt is ${saltValue.length} characters; crypt accepts at most $MAX_SALT_LENGTH"
        }
        require(SALT_CHARACTERS.matches(saltValue)) {
            "the salt carries a character outside [./0-9A-Za-z]"
        }
        val passwordBytes = password.toByteArray(Charsets.UTF_8)
        val saltBytes = saltValue.toByteArray(Charsets.US_ASCII)
        val checksum = checksum(passwordBytes, saltBytes, rounds)
        // The stored form: `$6$<salt>$<checksum>`, or with an explicit `rounds=` segment when the
        // count is not the default (the spec permits omitting it at 5000, and glibc's passwd does).
        return if (rounds == DEFAULT_ROUNDS) {
            "\$6\$$saltValue\$$checksum"
        } else {
            "\$6\$rounds=$rounds\$$saltValue\$$checksum"
        }
    }

    /**
     * Whether [password] is the one [storedHash] was made from — the check the account layer runs
     * before it accepts a password change, and the only consumer of [hash]'s output besides the
     * guest itself.
     *
     * Parses the stored hash for its salt and round count, recomputes, and compares. A stored hash
     * that does not parse, or that is not a `$6$` hash, reads as "does not match" rather than
     * throwing: the caller is asking a yes/no question about a value that may have been written by
     * an older version or by hand, and an exception there would be a worse answer than `false`.
     * The comparison is over the checksum bytes and is constant-time, so a wrong password cannot be
     * told from a right one by how long the answer takes.
     */
    fun verify(
        password: String,
        storedHash: String,
    ): Boolean {
        val parsed = parse(storedHash) ?: return false
        val passwordBytes = password.toByteArray(Charsets.UTF_8)
        val saltBytes = parsed.salt.toByteArray(Charsets.US_ASCII)
        val recomputed = checksum(passwordBytes, saltBytes, parsed.rounds)
        val stored = parsed.checksum.toByteArray(Charsets.US_ASCII)
        val actual = recomputed.toByteArray(Charsets.US_ASCII)
        // Constant-time, and false on a length mismatch too — a stored checksum of the wrong
        // length is a hash this version did not write, and "does not match" is the honest answer.
        return MessageDigest.isEqual(stored, actual)
    }

    /**
     * A fresh salt: 16 characters from the crypt alphabet, from [SecureRandom]. Sixteen is the
     * maximum the format carries, and a salt this app generates is always that long — the length
     * only ever matters for matching a hash an external tool wrote, never for one of ours.
     */
    fun generateSalt(): String {
        val salt = CharArray(MAX_SALT_LENGTH)
        for (i in 0 until MAX_SALT_LENGTH) {
            salt[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)]
        }
        return String(salt)
    }

    /** The maximum salt length the `$6$` format carries; glibc truncates anything longer. */
    const val MAX_SALT_LENGTH: Int = 16

    private val SALT_CHARACTERS = Regex("[./0-9A-Za-z]*")

    /** A stored hash taken apart: its round count, salt and checksum. */
    private data class Parsed(
        val rounds: Int,
        val salt: String,
        val checksum: String,
    )

    /**
     * Parses `$6$[rounds=<n>$]<salt>$<checksum>` into its parts, or null when the string is not
     * that shape. The salt and checksum are separated by the next `$`, and neither may contain one
     * (the crypt alphabet has no `$`), so the split is unambiguous once the optional `rounds=`
     * segment is accounted for.
     */
    private fun parse(storedHash: String): Parsed? {
        if (!storedHash.startsWith("\$6$")) return null
        var rest = storedHash.removePrefix("\$6$")
        var rounds = DEFAULT_ROUNDS
        if (rest.startsWith("rounds=")) {
            val cut = rest.indexOf('$')
            if (cut < 0) return null
            rounds = rest.substring("rounds=".length, cut).toIntOrNull() ?: return null
            if (rounds < 1) return null
            rest = rest.substring(cut + 1)
        }
        val saltCut = rest.indexOf('$')
        if (saltCut < 0) return null
        val salt = rest.substring(0, saltCut)
        val checksum = rest.substring(saltCut + 1)
        if (salt.isEmpty() || checksum.isEmpty()) return null
        return Parsed(rounds, salt, checksum)
    }

    /**
     * The checksum for one (password, salt, rounds) — the whole digest sequence of the class doc,
     * encoded. Split from [hash] so [verify] can recompute against a stored salt and round count
     * without re-deriving either.
     */
    private fun checksum(
        password: ByteArray,
        salt: ByteArray,
        rounds: Int,
    ): String {
        val passwordLength = password.size
        // 1. db = SHA-512(password + salt + password)
        val db = sha512(password, salt, password)
        // 2. da = SHA-512(password + salt + db^n + per-bit-of-length)
        val daDigest = MessageDigest.getInstance("SHA-512")
        daDigest.update(password)
        daDigest.update(salt)
        daDigest.update(repeat(db, passwordLength))
        var lengthBits = passwordLength
        while (lengthBits > 0) {
            daDigest.update(if (lengthBits and 1 == 1) db else password)
            lengthBits = lengthBits shr 1
        }
        val da = daDigest.digest()
        // 3. dp = SHA-512(password repeated passwordLength times), repeated to passwordLength
        val dpDigest = MessageDigest.getInstance("SHA-512")
        repeat(passwordLength) { dpDigest.update(password) }
        val dp = repeat(dpDigest.digest(), passwordLength)
        // 4. ds = SHA-512(salt repeated 16 + da[0] times), truncated to the salt's length.
        // The repetition is whole copies — the salt fed 16 + da[0] times over — not [repeat]'s
        // cycle-to-a-total-length, which is the shape the da and dp steps want. The two agree
        // only when the salt's length divides the total, which for the generated 16-character
        // salt happens one round in sixteen; a hash computed with the cycled shape is one the
        // guest refuses, and the vectors in [PasswordHasherTest] are what pins the difference.
        val saltFirstByte = da[0].toInt() and 0xFF
        val saltCopies = 16 + saltFirstByte
        val dsInput = ByteArray(salt.size * saltCopies) { index -> salt[index % salt.size] }
        val ds = sha512(dsInput).copyOf(salt.size)
        // 5. dc — the rounds loop, each iteration hashing a 2/3/7-indexed combination
        var dc = da
        for (i in 0 until rounds) {
            val roundDigest = MessageDigest.getInstance("SHA-512")
            roundDigest.update(if (i and 1 == 1) dp else dc)
            if (i % 3 != 0) roundDigest.update(ds)
            if (i % 7 != 0) roundDigest.update(dp)
            roundDigest.update(if (i and 1 == 1) dc else dp)
            dc = roundDigest.digest()
        }
        // 6. transpose dc, then base64 with the crypt alphabet
        val transposed = ByteArray(dc.size) { index -> dc[TRANSPOSE[index]] }
        return encode(transposed)
    }

    /** SHA-512 over the concatenation of [parts]. */
    private fun sha512(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-512")
        for (part in parts) digest.update(part)
        return digest.digest()
    }

    /**
     * [source] cycled and truncated to exactly [size] bytes in total — the shape the `da` and `dp`
     * steps want, which the specification words as "repeated to the password's length": the whole
     * source is fed, but only as many bytes as the password is long. The `ds` step deliberately
     * does not come through here — it feeds the source a whole number of times rather than cycled
     * to a total, and builds that input inline — because the two shapes agree only when the
     * source's length divides the total, and a step handed the wrong shape produces a hash the
     * guest refuses. An empty [source] (or a non-positive [size]) yields an empty result rather
     * than dividing by zero: the degenerate empty-salt and empty-password cases the format admits
     * then hash as "the salt contributed nothing", which is what glibc does with them too.
     */
    private fun repeat(
        source: ByteArray,
        size: Int,
    ): ByteArray {
        if (source.isEmpty() || size <= 0) return ByteArray(0)
        val out = ByteArray(size)
        for (i in 0 until size) out[i] = source[i % source.size]
        return out
    }

    /**
     * The crypt base64 encoding: three bytes become four characters, but low bits first — the
     * first character carries the *first* byte's low six bits, not its high six. This is the
     * inverse of the standard base64 bit order, and it is the detail most re-implementations get
     * wrong; the vectors in the test are what catch it.
     */
    private fun encode(data: ByteArray): String {
        val out = StringBuilder(data.size / 3 * 4 + 4)
        var index = 0
        val chunks = data.size / 3
        for (chunk in 0 until chunks) {
            val v1 = data[index].toInt() and 0xFF
            val v2 = data[index + 1].toInt() and 0xFF
            val v3 = data[index + 2].toInt() and 0xFF
            index += 3
            out.append(ALPHABET[v1 and 0x3F])
            out.append(ALPHABET[((v2 and 0x0F) shl 2) or (v1 shr 6)])
            out.append(ALPHABET[((v3 and 0x03) shl 4) or (v2 shr 4)])
            out.append(ALPHABET[v3 shr 2])
        }
        // The tail: one or two leftover bytes become two or three characters, zero-padded.
        when (data.size - chunks * 3) {
            1 -> {
                val v1 = data[index].toInt() and 0xFF
                out.append(ALPHABET[v1 and 0x3F])
                out.append(ALPHABET[v1 shr 6])
            }
            2 -> {
                val v1 = data[index].toInt() and 0xFF
                val v2 = data[index + 1].toInt() and 0xFF
                out.append(ALPHABET[v1 and 0x3F])
                out.append(ALPHABET[((v2 and 0x0F) shl 2) or (v1 shr 6)])
                out.append(ALPHABET[v2 shr 4])
            }
        }
        return out.toString()
    }
}
