package suwayomi.tachidesk.fork.duplicates

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Pure planner tests. Written for CI; not run in the authoring sandbox. */
class ForkAutoMergePlannerTest {
    private fun subject(
        id: Int,
        title: String,
        source: Long,
        chapters: Int = 20,
        start: Int = 1,
    ) = DuplicateSubject(
        mangaId = id,
        title = title,
        author = "Siu",
        artist = null,
        url = "/m/$id",
        chapterNumbers = (start until start + chapters).map { it.toFloat() }.toSet(),
        trackerKeys = emptySet(),
        sourceId = source,
    )

    private fun plan(
        subjects: List<DuplicateSubject>,
        ignored: Set<Pair<Int, Int>> = emptySet(),
    ) = ForkAutoMergePlanner.plan(subjects, ignored, DuplicateWeights())

    @Test
    fun `same series on three sources becomes one strong group`() {
        val result =
            plan(
                listOf(
                    subject(1, "Dungeon Reset", 10, 50),
                    subject(2, "Dungeon Reset!", 11, 40),
                    subject(3, "Dungeon-Reset", 12, 30),
                ),
            )
        assertEquals(1, result.groups.size)
        val group = result.groups.single()
        assertEquals(AutoMergeBucket.STRONG, group.bucket)
        assertEquals(listOf(1, 2, 3), group.members.map { it.mangaId })
        assertEquals(3, group.pairs.size)
    }

    @Test
    fun `two entries of the same source are never grouped`() {
        val result = plan(listOf(subject(1, "Dungeon Reset", 10), subject(2, "Dungeon Reset", 10)))
        assertTrue(result.groups.isEmpty())
    }

    @Test
    fun `an ignored pair is not suggested`() {
        val result = plan(listOf(subject(1, "Dungeon Reset", 10), subject(2, "Dungeon Reset", 11)), setOf(1 to 2))
        assertTrue(result.groups.isEmpty())
    }

    @Test
    fun `tower of god seasons form one family with chained offsets`() {
        val result =
            plan(
                listOf(
                    subject(1, "Tower of God", 10, chapters = 79),
                    subject(2, "Tower of God-2", 10, chapters = 70),
                    subject(3, "Tower of God (Kami no Tou) 3", 10, chapters = 60),
                ),
            )
        assertTrue(result.groups.isEmpty(), "seasons are not duplicates")
        val family = result.families.single()
        assertEquals("SEQUENCE", family.recommendedMode)
        assertEquals(listOf(1, 2, 3), family.members.map { it.ordinal })
        assertEquals(listOf(0f, 79f, 149f), family.members.map { it.suggestedOffset })
        assertTrue(family.members.all { it.defaultSelected })
        assertTrue(family.warnings.isEmpty(), family.warnings.toString())
    }

    @Test
    fun `seasons that keep counting get no offset`() {
        val result = plan(listOf(subject(1, "Tower of God", 10, 79), subject(2, "Tower of God 2", 10, 70, start = 80)))
        val family = result.families.single()
        val members = family.members
        val offsets = members.map { it.suggestedOffset }
        assertEquals(listOf(0f, 0f), offsets)
    }

    @Test
    fun `a duplicate of one season is a group and the family keeps the better copy selected`() {
        val result =
            plan(
                listOf(
                    subject(1, "Tower of God", 10, 79),
                    subject(2, "Tower of God", 11, 60),
                    subject(3, "Tower of God Season 2", 10, 70),
                ),
            )
        assertEquals(1, result.groups.size)
        val group = result.groups.single()
        val members = group.members
        val grouped = members.map { it.mangaId }
        assertEquals(listOf(1, 2), grouped)
        val family = result.families.single()
        assertEquals(3, family.members.size)
        assertEquals(listOf(1, 3), family.members.filter { it.defaultSelected }.map { it.member.mangaId })
        assertTrue("SAME_SEASON_ALTERNATIVES" in family.warnings)
    }

    @Test
    fun `an ignored season pair removes the family`() {
        val result = plan(listOf(subject(1, "Tower of God", 10), subject(2, "Tower of God 2", 10)), setOf(1 to 2))
        assertTrue(result.families.isEmpty())
    }

    @Test
    fun `unrelated titles produce nothing`() {
        val result = plan(listOf(subject(1, "Dungeon Reset", 10), subject(2, "Omniscient Reader", 11), subject(3, "Tower of God", 12)))
        assertTrue(result.groups.isEmpty())
        assertTrue(result.families.isEmpty())
        assertEquals(0, result.stats.candidatePairs)
    }
}
