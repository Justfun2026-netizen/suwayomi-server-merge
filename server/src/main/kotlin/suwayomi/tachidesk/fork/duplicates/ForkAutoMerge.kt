/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.duplicates

import kotlin.math.ceil

enum class AutoMergeBucket {
    STRONG,
    LIKELY,
    BORDERLINE,
}

data class AutoMergeMember(
    val mangaId: Int,
    val sourceId: Long,
    val title: String,
    val chapterCount: Int,
    val lastChapter: Float?,
    /** Season/part number written in the title, null when the title states none. */
    val ordinal: Int?,
)

data class AutoMergePair(
    val mangaIdA: Int,
    val mangaIdB: Int,
    val score: Int,
)

/** Same series on different sources. [score] is the weakest pair inside the group. */
data class AutoMergeGroup(
    /** Best first: most chapters, then lowest id. The first member is the suggested preferred source. */
    val members: List<AutoMergeMember>,
    val score: Int,
    val bucket: AutoMergeBucket,
    val pairs: List<AutoMergePair>,
)

data class SeriesFamilyMember(
    val member: AutoMergeMember,
    val ordinal: Int,
    /** Chapter number offset that makes this season continue where the previous one ended. */
    val suggestedOffset: Float,
    /** False for a second copy of a season that is already represented by a better source. */
    val defaultSelected: Boolean,
)

/** Seasons / parts of one franchise ("Tower of God", "Tower of God 2", "Tower of God (Kami no Tou) 3"). */
data class SeriesFamily(
    val title: String,
    val members: List<SeriesFamilyMember>,
    /** TITLE when every member has the same base title, ALIAS when an alternative title linked them. */
    val matchedBy: String,
    val recommendedMode: String,
    val warnings: List<String>,
)

data class AutoMergeStats(
    val libraryCount: Int,
    val candidatePairs: Int,
    val scoredPairs: Int,
    val strongGroups: Int,
    val likelyGroups: Int,
    val borderlineGroups: Int,
    val families: Int,
    val durationMs: Long,
    val algorithmVersion: Int,
)

data class AutoMergePlan(
    val groups: List<AutoMergeGroup>,
    val families: List<SeriesFamily>,
    val stats: AutoMergeStats,
)

/**
 * Turns scored pairs into merge suggestions. Pure: the caller loads the subjects and the ignore list.
 *
 * - Groups use complete linkage: a manga joins a group only when it scores at or above the threshold against every
 *   member, so one lucky pair can never chain unrelated series together. The group score is its weakest pair.
 * - A group never holds two entries of the same source.
 * - Borderline pairs (score from [BORDERLINE_FLOOR] up to the likely threshold) are only offered as pairs.
 * - Seasons of one franchise are reported as a [SeriesFamily] instead of as duplicates.
 */
object ForkAutoMergePlanner {
    const val BORDERLINE_FLOOR = 50
    private const val MAX_FAMILY_SIZE = 16

    fun plan(
        subjects: List<DuplicateSubject>,
        ignored: Set<Pair<Int, Int>>,
        weights: DuplicateWeights,
        coverLoader: ((Int) -> Long?)? = null,
    ): AutoMergePlan {
        val started = System.nanoTime()
        val pairs = ForkDuplicateScorer.candidatePairs(subjects).filterNot { it in ignored }
        val prepared = if (weights.useThumbnailHash && coverLoader != null) withCovers(subjects, pairs, coverLoader) else subjects
        val byId = prepared.associateBy { it.mangaId }
        val scored = pairs.map { (a, b) -> ForkDuplicateScorer.score(byId.getValue(a), byId.getValue(b), weights) }
        val edges = scored.filter { it.relation == PairRelation.DUPLICATE && !it.sequelBlocked && it.score >= BORDERLINE_FLOOR }
        val groups = cluster(edges, byId, weights)
        val families = families(prepared, ignored)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        val stats =
            AutoMergeStats(
                libraryCount = subjects.size,
                candidatePairs = pairs.size,
                scoredPairs = scored.size,
                strongGroups = groups.count { it.bucket == AutoMergeBucket.STRONG },
                likelyGroups = groups.count { it.bucket == AutoMergeBucket.LIKELY },
                borderlineGroups = groups.count { it.bucket == AutoMergeBucket.BORDERLINE },
                families = families.size,
                durationMs = elapsedMs,
                algorithmVersion = ForkDuplicateScorer.ALGORITHM_VERSION,
            )
        return AutoMergePlan(groups, families, stats)
    }

    private fun withCovers(
        subjects: List<DuplicateSubject>,
        pairs: List<Pair<Int, Int>>,
        loader: (Int) -> Long?,
    ): List<DuplicateSubject> {
        val needed = pairs.flatMap { listOf(it.first, it.second) }.toSet()
        return subjects.map { if (it.mangaId in needed && it.coverHash == null) it.copy(coverHash = loader(it.mangaId)) else it }
    }

    private class Cluster(
        val members: MutableList<Int>,
    )

    private fun member(subject: DuplicateSubject) =
        AutoMergeMember(
            subject.mangaId,
            subject.sourceId,
            subject.title,
            subject.chapterCount,
            subject.chapterNumbers.maxOrNull(),
            subject.series.ordinal,
        )

    private fun cluster(
        edges: List<DuplicateScore>,
        byId: Map<Int, DuplicateSubject>,
        weights: DuplicateWeights,
    ): List<AutoMergeGroup> {
        val scoreOf = HashMap<Pair<Int, Int>, Int>()
        edges.forEach { scoreOf[it.a to it.b] = it.score }
        val clusterOf = HashMap<Int, Cluster>()

        fun join(
            a: Int,
            b: Int,
            threshold: Int,
            pairsOnly: Boolean,
        ) {
            val left = clusterOf.getOrPut(a) { Cluster(mutableListOf(a)) }
            val right = clusterOf.getOrPut(b) { Cluster(mutableListOf(b)) }
            if (left === right) return
            if (pairsOnly && (left.members.size > 1 || right.members.size > 1)) return
            val sources = (left.members + right.members).map { byId.getValue(it).sourceId }.filter { it != 0L }
            if (sources.size != sources.toSet().size) return
            for (x in left.members) {
                for (y in right.members) {
                    val pairScore = scoreOf[minOf(x, y) to maxOf(x, y)] ?: return
                    if (pairScore < threshold) return
                }
            }
            left.members.addAll(right.members)
            right.members.forEach { clusterOf[it] = left }
        }

        val ordered = edges.sortedWith(compareByDescending<DuplicateScore> { it.score }.thenBy { it.a }.thenBy { it.b })
        ordered.filter { it.score >= weights.minThreshold }.forEach { join(it.a, it.b, weights.minThreshold, false) }
        ordered.filter { it.score < weights.minThreshold }.forEach { join(it.a, it.b, BORDERLINE_FLOOR, true) }

        val groups =
            clusterOf.values
                .distinct()
                .filter { it.members.size >= 2 }
                .map { cluster -> toGroup(cluster.members, scoreOf, byId, weights) }
        return groups.sortedWith(
            compareBy<AutoMergeGroup> { it.bucket.ordinal }.thenByDescending { it.score }.thenByDescending { it.members.size },
        )
    }

    private fun toGroup(
        ids: List<Int>,
        scoreOf: Map<Pair<Int, Int>, Int>,
        byId: Map<Int, DuplicateSubject>,
        weights: DuplicateWeights,
    ): AutoMergeGroup {
        val sorted = ids.sorted()
        val pairs = ArrayList<AutoMergePair>()
        for (i in sorted.indices) {
            for (j in i + 1 until sorted.size) {
                scoreOf[sorted[i] to sorted[j]]?.let { pairs += AutoMergePair(sorted[i], sorted[j], it) }
            }
        }
        val weakest = pairs.minOf { it.score }
        val bucket =
            if (weakest >= weights.strongThreshold) {
                AutoMergeBucket.STRONG
            } else if (weakest >= weights.minThreshold) {
                AutoMergeBucket.LIKELY
            } else {
                AutoMergeBucket.BORDERLINE
            }
        val members =
            ids
                .map { byId.getValue(it) }
                .sortedWith(compareByDescending<DuplicateSubject> { it.chapterCount }.thenBy { it.mangaId })
                .map { member(it) }
        return AutoMergeGroup(members, weakest, bucket, pairs)
    }

    /** Groups seasons / parts of one franchise. Entries are linked by an equal base title or a shared alternative title. */
    fun families(
        subjects: List<DuplicateSubject>,
        ignored: Set<Pair<Int, Int>>,
    ): List<SeriesFamily> {
        val parent = IntArray(subjects.size) { it }

        fun find(x: Int): Int {
            var root = x
            while (parent[root] != root) root = parent[root]
            var node = x
            while (parent[node] != root) {
                val next = parent[node]
                parent[node] = root
                node = next
            }
            return root
        }

        // A name links entries only when it is somebody's base title or a longer alternative title; one bracket word
        // that many titles carry ("(springtime)") links nothing.
        val byName = HashMap<String, MutableList<Int>>()
        val linking = HashSet<String>()
        subjects.forEachIndexed { index, subject ->
            val parsed = subject.series
            parsed.allNames.filter { it.replace(" ", "").length >= 4 }.forEach { name ->
                val key = "${parsed.novel}|${name.replace(" ", "")}"
                byName.getOrPut(key) { mutableListOf() }.add(index)
                if (name == parsed.base || (name.contains(' ') && name.length >= 8)) linking += key
            }
        }
        byName.filterKeys { it in linking }.values.forEach { indexes ->
            indexes.drop(1).forEach { parent[find(it)] = find(indexes.first()) }
        }

        val grouped = subjects.indices.groupBy { find(it) }
        val components = grouped.values.filter { it.size in 2..MAX_FAMILY_SIZE }
        return components.mapNotNull { buildFamily(it.map { index -> subjects[index] }, ignored) }.sortedBy { it.title.lowercase() }
    }

    private fun buildFamily(
        members: List<DuplicateSubject>,
        ignored: Set<Pair<Int, Int>>,
    ): SeriesFamily? {
        if (members.map { it.series.effectiveOrdinal }.toSet().size < 2) return null
        val linked =
            members.filter { m ->
                members.any { o ->
                    val key = minOf(m.mangaId, o.mangaId) to maxOf(m.mangaId, o.mangaId)
                    o.series.effectiveOrdinal != m.series.effectiveOrdinal && key !in ignored
                }
            }
        val ordinals = linked.map { it.series.effectiveOrdinal }.toSortedSet()
        if (ordinals.size < 2) return null
        // Bare trailing numbers ("Foo 2", "Foo 5") are only believed as seasons when the plain title is there too;
        // otherwise they are just numbered titles that must never be merged.
        val hasPlain = linked.any { it.series.ordinal == null }
        val allMarked = linked.all { it.series.ordinal == null || !it.series.bareOrdinal }
        if (!hasPlain && !allMarked) return null

        val best = compareByDescending<DuplicateSubject> { it.chapterCount }.thenBy { it.mangaId }
        val primaries = ordinals.map { ordinal -> linked.filter { it.series.effectiveOrdinal == ordinal }.sortedWith(best).first() }
        val offsets = suggestOffsets(primaries)
        val primaryIds = primaries.map { it.mangaId }.toSet()

        val rows =
            linked
                .sortedWith(compareBy<DuplicateSubject> { it.series.effectiveOrdinal }.then(best))
                .map { SeriesFamilyMember(member(it), it.series.effectiveOrdinal, offsets[it.mangaId] ?: 0f, it.mangaId in primaryIds) }

        val warnings = ArrayList<String>()
        if (rows.size > primaries.size) warnings += "SAME_SEASON_ALTERNATIVES"
        if (ordinals.last() - ordinals.first() + 1 != ordinals.size) warnings += "ORDINAL_GAP"
        if (primaries.any { it.chapterCount == 0 }) warnings += "NO_CHAPTERS"
        if (creatorsClash(primaries)) warnings += "DIFFERENT_CREATORS"
        val bases = linked.map { it.series.base }.toSet()
        return SeriesFamily(primaries.first().title, rows, if (bases.size == 1) "TITLE" else "ALIAS", "SEQUENCE", warnings)
    }

    private fun creatorsClash(members: List<DuplicateSubject>): Boolean {
        val known = members.map { ForkDuplicateScorer.creatorKeys(it) }.filter { it.isNotEmpty() }
        for (i in known.indices) {
            for (j in i + 1 until known.size) if (known[i].intersect(known[j]).isEmpty()) return true
        }
        return false
    }

    /**
     * Offsets for a SEQUENCE merge of seasons in order. A season whose numbering starts below where the previous
     * one ended is assumed to restart at 1 and continues after it; one that already continues keeps offset 0.
     */
    fun suggestOffsets(ordered: List<DuplicateSubject>): Map<Int, Float> {
        val result = LinkedHashMap<Int, Float>()
        var end = 0f
        ordered.forEachIndexed { index, subject ->
            val first = subject.chapterNumbers.minOrNull()
            val last = subject.chapterNumbers.maxOrNull()
            if (first == null || last == null) {
                result[subject.mangaId] = 0f
            } else {
                val offset = if (index == 0 || first >= end) 0f else ceil(end)
                result[subject.mangaId] = offset
                end = maxOf(end, last + offset)
            }
        }
        return result
    }
}
