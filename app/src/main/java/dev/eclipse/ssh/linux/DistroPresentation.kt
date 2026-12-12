package dev.eclipse.ssh.linux

/**
 * The install screen's presentation-layer facts about a [LinuxDistro]: the one-line kind of
 * sentence ("Stable, long support"), the rough download size and the two-word family tag the
 * distro cards carry.
 *
 * The catalogue deliberately knows none of this: its fields are the install pipeline's inputs
 * (urls, hashes, architectures), and a tagline is not an input to anything. This file is where
 * the install screen's own words live, so a sentence that changes changes here and not in the
 * pin-carrying catalogue every consumer of the catalogue shares.
 *
 * The sizes are derived from [LinuxDistro.rootfsSizeBytes] where the entry pins one — the
 * catalogue's own estimate, rounded for reading — and a label rather than a number where it
 * does not (0 means "unknown", and a gate that skips rather than guesses is the model to copy).
 */
object DistroPresentation {
    /** The card's family tag: two words the screen reader hears before the version. */
    fun familyTag(distro: LinuxDistro): String =
        when (distro.family) {
            DistroFamily.UBUNTU -> "Ubuntu family"
            DistroFamily.ALPINE -> "Alpine family"
            DistroFamily.DEBIAN -> "Debian family"
        }

    /**
     * The one-line sentence under the distro's name on its card.
     *
     * One sentence per family rather than per release: the release series (26.04 vs 24.04) says
     * the same thing about each of them, and a card that carried a bespoke line per release
     * would be a second place a new series has to be remembered when the catalogue is the list.
     */
    fun tagline(distro: LinuxDistro): String =
        when (distro.family) {
            DistroFamily.UBUNTU ->
                if (distro.release == "questing") "Newest interim — nine months of updates" else "Stable, five years of updates"
            DistroFamily.ALPINE -> "Lightweight — small and fast"
            DistroFamily.DEBIAN ->
                if (distro.release == "apricot") {
                    "Desktop-focused Debian derivative"
                } else if (distro.release == "nabia") {
                    "Fully-free Debian derivative"
                } else {
                    "The stable base other distros build on"
                }
        }

    /**
     * The pinned tarball's approximate size, rounded to the nearest whole MB above one, or null
     * where the catalogue pins no size for this entry (the pipeline's gates skip on 0 and this
     * follows the same rule rather than guessing a number the pin does not carry).
     */
    fun downloadSizeLabel(distro: LinuxDistro): String? {
        if (distro.rootfsSizeBytes <= 0L) return null
        val mb = (distro.rootfsSizeBytes + 999_999L) / 1_000_000L
        return "~$mb MB download"
    }

    /** The pair the cards stack under the name: the family tag and the size, when it is known. */
    fun cardFacts(distro: LinuxDistro): String = listOfNotNull(familyTag(distro), downloadSizeLabel(distro)).joinToString(" · ")
}
