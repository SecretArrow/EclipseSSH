package dev.eclipse.ssh.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The install screen's presentation facts — the family tag, the one-line kind and the size label
 * every distro card carries.
 *
 * The distros under test are the catalogue's real entries, read through [LinuxDistroCatalog]'s
 * per-family accessors, because the point of these tests is the mapping from a real entry to its
 * card: a hand-built distro would pin the mapping against inputs no screen ever sees. Ubuntu
 * first (the family the default lands on), then one entry from each of the other two families,
 * which is also the order the chooser surfaces them in.
 */
class DistroPresentationTest {

    /** The first Ubuntu LTS this device's ABI resolves to — the default a tap-through lands on. */
    private val ubuntu =
        LinuxDistroCatalog.versionsFor(listOf("arm64-v8a")).first()

    /** The first Alpine series for the same ABI. */
    private val alpine =
        LinuxDistroCatalog.alpineVersionsFor(listOf("arm64-v8a")).first()

    /** The first Debian-family series for the same ABI. */
    private val debian =
        LinuxDistroCatalog.debianVersionsFor(listOf("arm64-v8a")).first()

    @Test
    fun everyFamilyHasATag() {
        // The tag is the first thing under the name on every card, so a family without one would
        // draw a card with a hole where the family line goes.
        assertEquals("Ubuntu family", DistroPresentation.familyTag(ubuntu))
        assertEquals("Alpine family", DistroPresentation.familyTag(alpine))
        assertEquals("Debian family", DistroPresentation.familyTag(debian))
    }

    @Test
    fun everyTaglineSaysWhatKindItIs() {
        // One sentence per family, and every entry of the family reads the same sentence: the
        // release series says the same thing about each of them.
        assertTrue(DistroPresentation.tagline(ubuntu).contains("updates"))
        assertTrue(DistroPresentation.tagline(alpine).contains("Lightweight"))
        assertTrue(DistroPresentation.tagline(debian).isNotBlank())
    }

    @Test
    fun theInterimReleaseSaysSoRatherThanClaimingFiveYears() {
        // The interim (25.10) is the one Ubuntu entry whose support window is nine months, and
        // the card that said "five years of updates" about it would be the one lie on the screen.
        val interim =
            LinuxDistroCatalog.versionsFor(listOf("arm64-v8a")).first { it.release == "questing" }
        assertEquals("Newest interim — nine months of updates", DistroPresentation.tagline(interim))
    }

    @Test
    fun aPinnedSizeBecomesAMegabyteLabel() {
        // The label rounds the catalogue's own estimate up to whole MB — the same direction the
        // storage gates read it in.
        assertTrue(DistroPresentation.downloadSizeLabel(ubuntu)!!.startsWith("~"))
        assertTrue(DistroPresentation.downloadSizeLabel(ubuntu)!!.endsWith("MB download"))
    }

    @Test
    fun anUnpinnedSizeHasNoLabelRatherThanAGuess() {
        // rootfsSizeBytes == 0 is the catalogue's "unknown", and the presentation copies the
        // gates' rule — skip rather than guess — instead of inventing a number.
        val unpinned = ubuntu.copy(rootfsSizeBytes = 0L)
        assertNull(DistroPresentation.downloadSizeLabel(unpinned))
    }

    @Test
    fun theCardFactsStackFamilyAndSize() {
        // What the card stacks under the name: the family tag and the size, joined by a dot.
        val facts = DistroPresentation.cardFacts(ubuntu)
        assertTrue(facts.startsWith("Ubuntu family"))
        assertTrue(facts.contains("MB download"))
    }

    @Test
    fun theCardFactsCarryTheFamilyAloneWhenSizeIsUnknown() {
        val unpinned = ubuntu.copy(rootfsSizeBytes = 0L)
        assertEquals("Ubuntu family", DistroPresentation.cardFacts(unpinned))
    }
}
