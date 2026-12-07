/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.duplicates

import suwayomi.tachidesk.fork.duplicates.matcher.DuplicateGroup
import suwayomi.tachidesk.fork.duplicates.matcher.DuplicateMatcher
import suwayomi.tachidesk.fork.duplicates.matcher.MatchProfile
import suwayomi.tachidesk.fork.duplicates.matcher.MatcherConfig
import suwayomi.tachidesk.fork.duplicates.matcher.PairEvidence
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Connects the fork's duplicate subjects to the evidence-based [DuplicateMatcher] (ported unchanged from the old fork,
 * where it was tested on real library folders). The matcher itself never sees the database; this object only maps
 * data in and results out.
 */
object ForkMatcher {
    /** The Local source has id 0: it is a folder tree the user arranged, so one series may legitimately appear in it many times. */
    const val LOCAL_SOURCE_ID = 0L

    fun profile(subject: DuplicateSubject) =
        MatchProfile(
            id = subject.mangaId,
            sourceId = subject.sourceId,
            title = subject.title,
            author = subject.author,
            artist = subject.artist,
            description = subject.description,
            url = subject.url,
            chapterCount = subject.chapterCount,
            firstChapter = subject.chapterNumbers.minOrNull(),
            lastChapter = subject.chapterNumbers.maxOrNull(),
            coverHash = subject.coverHash,
            trackerKeys = subject.trackerKeys,
        )

    /** The signal weights become multipliers relative to their defaults; 0 switches a signal off, 1 is the default. */
    fun config(weights: DuplicateWeights): MatcherConfig {
        val defaults = DuplicateWeights()

        fun ratio(
            value: Double,
            default: Double,
        ) = (value / default).coerceIn(0.0, 2.0)
        return MatcherConfig(
            possibleThreshold = weights.minThreshold,
            strongThreshold = weights.strongThreshold,
            titleWeight = ratio(weights.title, defaults.title),
            aliasWeight = ratio(weights.alias, defaults.alias),
            coverWeight = ratio(weights.thumbnail, defaults.thumbnail),
            chapterWeight = ratio(weights.chapter, defaults.chapter),
            trackerWeight = if (weights.useTrackerMatching) ratio(weights.tracker, defaults.tracker) else 0.0,
            urlWeight = ratio(weights.url, defaults.url),
            useAliases = weights.alias > 0.0,
            useContainment = true,
            unconstrainedSourceIds = setOf(LOCAL_SOURCE_ID),
            mergeSameSourceParts = weights.mergeSameSourceParts,
        )
    }

    fun create(
        subjects: List<DuplicateSubject>,
        weights: DuplicateWeights,
    ) = DuplicateMatcher(subjects.map(::profile), config(weights))

    fun pairKey(
        a: Int,
        b: Int,
    ): Long = minOf(a, b).toLong() shl 32 or (maxOf(a, b).toLong() and 0xffffffffL)

    /** The matcher keeps a pair as one Long; the ignore list holds (low, high) id pairs. */
    fun decode(key: Long): Pair<Int, Int> = (key ushr 32).toInt() to key.toInt()

    /** Candidate pairs of the whole library that were not ignored by the user. */
    fun candidateKeys(
        matcher: DuplicateMatcher,
        ignored: Set<Pair<Int, Int>>,
    ): Set<Long> = matcher.candidatePairs().filterNot { decode(it) in ignored }.toSet()

    fun cluster(
        matcher: DuplicateMatcher,
        keys: Set<Long>,
        weights: DuplicateWeights,
    ): List<DuplicateGroup> = matcher.cluster(minAverage = weights.minThreshold, candidates = keys)

    /** One pair as the API's score: signals with 50 as neutral (above supports a match, below speaks against it). */
    fun toScore(
        a: Int,
        b: Int,
        evidence: PairEvidence,
        weights: DuplicateWeights,
    ): DuplicateScore {
        val totalAbs = evidence.reasons.sumOf { abs(it.llr) }.takeIf { it > 0.0 } ?: 1.0
        val seasonConflict = evidence.reasons.any { it.signal == "season" }
        val relation =
            when {
                !evidence.cannotLink -> PairRelation.DUPLICATE
                seasonConflict -> PairRelation.SERIES
                else -> PairRelation.CONFLICT
            }
        return DuplicateScore(
            a = minOf(a, b),
            b = maxOf(a, b),
            score = evidence.score,
            breakdown =
                evidence.reasons.map {
                    SignalScore(
                        it.signal,
                        (abs(it.llr) / totalAbs * 100).roundToInt() / 100.0,
                        ((50 + it.llr * 10).roundToInt().coerceIn(0, 100)) / 100.0,
                    )
                },
            sequelBlocked = seasonConflict,
            strong = evidence.score >= weights.strongThreshold && !evidence.cannotLink,
            relation = relation,
        )
    }

    /** Short sentences for the review screen: what supports the match and what speaks against it. */
    fun supporting(evidence: PairEvidence): List<String> =
        evidence.reasons
            .filter { it.llr > 0 }
            .sortedByDescending { it.llr }
            .map { it.detail.replaceFirstChar { c -> c.uppercase() } }

    fun against(evidence: PairEvidence): List<String> =
        evidence.reasons
            .filter { it.llr < 0 }
            .sortedBy { it.llr }
            .map { it.detail.replaceFirstChar { c -> c.uppercase() } }
}
