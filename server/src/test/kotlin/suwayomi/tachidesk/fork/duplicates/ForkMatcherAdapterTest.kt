/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.duplicates

import suwayomi.tachidesk.graphql.types.DuplicateSensitivityPreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The adapter between fork subjects and the ported matcher (the matcher's own rules are in its test class). */
class ForkMatcherAdapterTest {
    private fun subject(
        id: Int,
        title: String,
        source: Long = id.toLong(),
        author: String? = "Author",
        chapters: Int = 20,
        start: Int = 1,
        url: String = "/series/${title.lowercase().replace(' ', '-')}",
    ) = DuplicateSubject(id, title, author, null, url, (start until start + chapters).map { it.toFloat() }.toSet(), emptySet(), source)

    /** Seasons and numbered parts are only kept apart when merging numbered parts is switched off. */
    private val partsApart = DuplicateWeights(mergeSameSourceParts = false)

    private fun score(
        a: DuplicateSubject,
        b: DuplicateSubject,
        weights: DuplicateWeights = DuplicateWeights(),
    ): DuplicateScore {
        val matcher = ForkMatcher.create(listOf(a, b), weights)
        return ForkMatcher.toScore(a.mangaId, b.mangaId, matcher.score(a.mangaId, b.mangaId), weights)
    }

    @Test
    fun `same series on two sources scores strong`() {
        val result = score(subject(1, "The Great Hero"), subject(2, "The Great Hero!"))
        assertTrue(result.strong, "score was ${result.score}")
        assertEquals(PairRelation.DUPLICATE, result.relation)
        assertFalse(result.sequelBlocked)
    }

    @Test
    fun `the score does not depend on the order of the two entries`() {
        val a = subject(1, "The Great Hero")
        val b = subject(2, "The Great Hero!")
        assertEquals(score(a, b), score(b, a))
    }

    @Test
    fun `a later season of the same franchise is a series relation and never strong when parts are kept apart`() {
        val result =
            score(subject(1, "Hero Academy", chapters = 20), subject(2, "Hero Academy Season 2", chapters = 12, start = 21), partsApart)
        assertEquals(PairRelation.SERIES, result.relation)
        assertTrue(result.sequelBlocked)
        assertFalse(result.strong)
    }

    @Test
    fun `different numbers in otherwise equal titles are not a duplicate when parts are kept apart`() {
        val result = score(subject(1, "Mob Psycho 100", chapters = 30), subject(2, "Mob Psycho 101", chapters = 30, start = 31), partsApart)
        assertFalse(result.strong)
        assertTrue(result.score < DuplicateWeights().minThreshold, "score was ${result.score}")
    }

    @Test
    fun `numbered parts and seasons are one series by default, as in the old fork`() {
        val seasons = score(subject(1, "Hero Academy", chapters = 20), subject(2, "Hero Academy Season 2", chapters = 12, start = 21))
        assertTrue(seasons.strong, "score was ${seasons.score}")
        val parts = score(subject(3, "Short Stories 1", chapters = 5), subject(4, "Short Stories 2", chapters = 5, start = 6))
        assertTrue(parts.strong, "score was ${parts.score}")
    }

    @Test
    fun `unrelated titles share nothing`() {
        val result = score(subject(1, "Dungeon Reset"), subject(2, "Omniscient Reader"))
        assertTrue(result.score < 50, "score was ${result.score}")
    }

    @Test
    fun `the local source is unconstrained so one series can appear in it twice`() {
        val subjects =
            listOf(
                subject(1, "Short Stories", ForkMatcher.LOCAL_SOURCE_ID),
                subject(2, "Short Stories", ForkMatcher.LOCAL_SOURCE_ID),
            )
        assertEquals(1, ForkAutoMergePlanner.plan(subjects, emptySet(), partsApart).groups.size)
    }

    @Test
    fun `an ignored pair never reaches the clustering`() {
        val matcher = ForkMatcher.create(listOf(subject(1, "Dungeon Reset"), subject(2, "Dungeon Reset")), DuplicateWeights())
        assertEquals(1, ForkMatcher.candidateKeys(matcher, emptySet()).size)
        assertEquals(0, ForkMatcher.candidateKeys(matcher, setOf(1 to 2)).size)
    }

    @Test
    fun `pair keys round trip`() {
        assertEquals(3 to 90000, ForkMatcher.decode(ForkMatcher.pairKey(90000, 3)))
    }

    @Test
    fun `presets set the minimum and strong score and custom keeps the settings`() {
        assertEquals(80 to 92, DuplicateWeights.presetThresholds(DuplicateSensitivityPreset.STRICT))
        assertEquals(74 to 88, DuplicateWeights.presetThresholds(DuplicateSensitivityPreset.BALANCED))
        assertEquals(66 to 82, DuplicateWeights.presetThresholds(DuplicateSensitivityPreset.AGGRESSIVE))
        assertNull(DuplicateWeights.presetThresholds(DuplicateSensitivityPreset.CUSTOM))
    }

    @Test
    fun `default weights give the matcher its default configuration`() {
        val config = ForkMatcher.config(DuplicateWeights())
        assertEquals(74, config.possibleThreshold)
        assertEquals(88, config.strongThreshold)
        assertEquals(1.0, config.titleWeight)
        assertEquals(1.0, config.urlWeight)
        assertTrue(config.mergeSameSourceParts)
        assertEquals(setOf(0L), config.unconstrainedSourceIds)
    }

    @Test
    fun `candidate generation is not quadratic on a large synthetic library`() {
        val subjects = (1..5000).map { subject(it, "Series ${it.toString().padStart(5, '0')} Unique$it") }
        val started = System.nanoTime()
        val pairs = ForkMatcher.create(subjects, DuplicateWeights()).candidatePairs()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        println("PERF synthetic_manga=5000 operation=duplicate_candidate_pairs candidates=${pairs.size} elapsed_ms=$elapsedMs")
        assertTrue(pairs.size < 5000L * 4999 / 2 / 10, "blocking must prune most pairs, got ${pairs.size}")
        assertTrue(elapsedMs < 60_000, "took $elapsedMs ms")
    }
}
