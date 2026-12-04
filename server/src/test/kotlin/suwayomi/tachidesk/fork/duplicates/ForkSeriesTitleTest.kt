package suwayomi.tachidesk.fork.duplicates

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure title parser tests. Written for CI; not run in the authoring sandbox. */
class ForkSeriesTitleTest {
    private fun parse(title: String) = ForkSeriesTitle.parse(title)

    @Test
    fun `plain title has no season`() {
        val parsed = parse("Tower of God")
        assertEquals("tower of god", parsed.base)
        assertNull(parsed.ordinal)
        assertEquals(1, parsed.effectiveOrdinal)
    }

    @Test
    fun `hyphen number is a season`() {
        val parsed = parse("Tower of God-2")
        assertEquals("tower of god", parsed.base)
        assertEquals(2, parsed.ordinal)
    }

    @Test
    fun `bracketed alternative title is kept as an alias and the trailing number is the season`() {
        val parsed = parse("Tower of God (Kami no Tou) 3")
        assertEquals("tower of god", parsed.base)
        assertEquals(3, parsed.ordinal)
        assertTrue("kami no tou" in parsed.aliases)
    }

    @Test
    fun `season word forms`() {
        assertEquals(2, parse("Tower of God Season 2").ordinal)
        assertEquals(2, parse("Tower of God 2nd Season").ordinal)
        assertEquals(2, parse("Tower of God Second Season").ordinal)
        assertEquals(3, parse("Tower of God S3").ordinal)
        assertEquals(2, parse("Tower of God Part II").ordinal)
        assertEquals(2, parse("Tower of God (Season 2)").ordinal)
        assertEquals("tower of god", parse("Tower of God (Season 2)").base)
        assertEquals(12, parse("Overlord Vol. 12").ordinal)
    }

    @Test
    fun `numbers that belong to the title are not seasons`() {
        assertNull(parse("Mob Psycho 100").ordinal)
        assertEquals("mob psycho 100", parse("Mob Psycho 100").base)
        assertNull(parse("Hunter x Hunter").ordinal)
        assertNull(parse("20th Century Boys").ordinal)
    }

    @Test
    fun `edition noise and years are dropped without becoming aliases`() {
        val parsed = parse("One Piece (Official) (2020) [Colored]")
        assertEquals("one piece", parsed.base)
        assertTrue(parsed.aliases.isEmpty())
        assertFalse(parsed.novel)
    }

    @Test
    fun `novel marker is a format not part of the title`() {
        val parsed = parse("Solo Leveling (Novel)")
        assertEquals("solo leveling", parsed.base)
        assertTrue(parsed.novel)
    }

    @Test
    fun `description aliases are read from alternative name lines`() {
        val found = ForkSeriesTitle.descriptionAliases("A tower story.\nAlternative Names: Kami no Tou; Tower of God\nMore text")
        assertEquals(listOf("Kami no Tou", "Tower of God"), found)
    }
}
