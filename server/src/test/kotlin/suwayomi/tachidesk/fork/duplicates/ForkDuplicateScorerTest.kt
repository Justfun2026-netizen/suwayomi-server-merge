package suwayomi.tachidesk.fork.duplicates

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Pure scorer tests. Written for CI; not run in the authoring sandbox. */
class ForkDuplicateScorerTest {
    private fun subject(
        id: Int,
        title: String,
        author: String? = "Author",
        chapters: Set<Float> = (1..20).map { it.toFloat() }.toSet(),
        url: String = "/series/${title.lowercase().replace(' ', '-')}",
        trackers: Set<String> = emptySet(),
        sourceId: Long = id.toLong(),
    ) = DuplicateSubject(id, title, author, null, url, chapters, trackers, sourceId)

    @Test
    fun `same series on two sources scores strong`() {
        // Punctuation differences only: every available signal is 1.0.
        val score = ForkDuplicateScorer.score(subject(1, "The Great Hero"), subject(2, "The Great Hero!"), DuplicateWeights())
        assertTrue(score.score >= 88, "score was ${score.score}")
        assertTrue(score.strong)
        assertTrue(score.breakdown.isNotEmpty(), "breakdown is always returned")
    }

    @Test
    fun `sequel markers block auto merge`() {
        val score = ForkDuplicateScorer.score(subject(1, "Hero Academy"), subject(2, "Hero Academy Season 2"), DuplicateWeights())
        assertTrue(score.sequelBlocked)
        assertFalse(score.strong)
    }

    @Test
    fun `D18 weights from settings change the score`() {
        val a = subject(1, "Alpha Story", chapters = setOf(1f, 2f, 3f, 4f))
        val b = subject(2, "Beta Story", chapters = setOf(1f, 2f, 3f, 4f))
        val noChapterBoost = ForkDuplicateScorer.score(a, b, DuplicateWeights(chapter = 0.0))
        val chapterBoost = ForkDuplicateScorer.score(a, b, DuplicateWeights(chapter = 0.3))
        assertTrue(chapterBoost.score > noChapterBoost.score)
    }

    @Test
    fun `D19 server scoring result is pinned and symmetric`() {
        val a = subject(1, "One Piece")
        val b = subject(2, "One-Piece")
        val score = ForkDuplicateScorer.score(a, b, DuplicateWeights())

        assertEquals(100, score.score)
        assertEquals(listOf("title", "creators", "url", "chapter"), score.breakdown.map { it.signal })
        assertTrue(score.strong)
        assertEquals(PairRelation.DUPLICATE, score.relation)
        assertEquals(score, ForkDuplicateScorer.score(b, a, DuplicateWeights()))
    }

    @Test
    fun `containment alone never reaches the default threshold`() {
        val score =
            ForkDuplicateScorer.score(
                subject(1, "Solo Leveling", author = "Chugong"),
                subject(2, "Solo Leveling Ragnarok", author = "Chugong", chapters = (30..60).map { it.toFloat() }.toSet()),
                DuplicateWeights(),
            )
        assertTrue(score.score < DuplicateWeights().minThreshold, "score was ${score.score}")
    }

    @Test
    fun `numbers that differ are not a typo`() {
        val score = ForkDuplicateScorer.score(subject(1, "Mob Psycho 100"), subject(2, "Mob Psycho 101"), DuplicateWeights())
        assertFalse(score.strong)
        assertTrue(score.score < DuplicateWeights().minThreshold, "score was ${score.score}")
    }

    @Test
    fun `tracker match lifts and tracker conflict vetoes`() {
        val a = subject(1, "Totally Different Name", author = null, trackers = setOf("1:55"))
        val matching = subject(2, "Another Title Entirely", author = null, trackers = setOf("1:55"))
        val conflicting = subject(3, "Another Title Entirely", author = null, trackers = setOf("1:56"))
        assertTrue(ForkDuplicateScorer.score(a, matching, DuplicateWeights()).score >= 78)
        val left = subject(4, "Same Title", trackers = setOf("1:9"))
        val right = subject(5, "Same Title", trackers = setOf("1:10"))
        val vetoed = ForkDuplicateScorer.score(left, right, DuplicateWeights())
        assertEquals(PairRelation.CONFLICT, vetoed.relation)
        assertFalse(vetoed.strong)
        assertTrue(ForkDuplicateScorer.score(a, conflicting, DuplicateWeights()).score < 40)
    }

    @Test
    fun `missing creators and chapters do not count against a pair`() {
        val left = subject(1, "Dungeon Reset", author = null, chapters = emptySet())
        val right = subject(2, "Dungeon Reset", author = null, chapters = emptySet())
        assertEquals(100, ForkDuplicateScorer.score(left, right, DuplicateWeights()).score)
    }

    @Test
    fun `tower of god seasons are one series not duplicates`() {
        val first = subject(1, "Tower of God")
        val second = subject(2, "Tower of God-2")
        val third = subject(3, "Tower of God (Kami no Tou) 3")
        listOf(first to second, first to third, second to third).forEach { (x, y) ->
            val score = ForkDuplicateScorer.score(x, y, DuplicateWeights())
            assertEquals(PairRelation.SERIES, score.relation, "${x.title} / ${y.title}")
            assertTrue(score.sequelBlocked)
            assertFalse(score.strong)
        }
    }

    @Test
    fun `candidate generation is not quadratic on a large synthetic library`() {
        val subjects = (1..5000).map { subject(it, "Series ${it.toString().padStart(5, '0')} Unique$it") }
        val started = System.nanoTime()
        val pairs = ForkDuplicateScorer.candidatePairs(subjects, blockCap = 200)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        println("PERF synthetic_manga=5000 operation=duplicate_candidate_pairs candidates=${pairs.size} elapsed_ms=$elapsedMs")
        assertTrue(pairs.size < 5000L * 4999 / 2 / 10, "blocking must prune most pairs, got ${pairs.size}")
        assertTrue(elapsedMs < 30_000, "took $elapsedMs ms")
    }
}
