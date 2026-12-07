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
import suwayomi.tachidesk.fork.duplicates.matcher.PairEvidence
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
    val hasThumbnail: Boolean = false,
    val thumbnailLastFetched: Long = 0L,
    /** Chapter number offset for a SEQUENCE group (numbered parts that each restart at chapter 1); 0 otherwise. */
    val suggestedOffset: Float = 0f,
)

data class AutoMergePair(
    val mangaIdA: Int,
    val mangaIdB: Int,
    val score: Int,
)

/**
 * One series found more than once. [score] is the average pair score inside the group (the pair score for a borderline pair);
 * the bucket follows its weakest link.
 */
data class AutoMergeGroup(
    /** In reading order: by part number in the title, then most chapters, then lowest id. The first member is the suggested first source. */
    val members: List<AutoMergeMember>,
    val score: Int,
    val bucket: AutoMergeBucket,
    val pairs: List<AutoMergePair>,
    /** Most common spelling among the members, for the name of the merged manga. */
    val suggestedTitle: String = "",
    /** What speaks for the match, strongest first. */
    val reasons: List<String> = emptyList(),
    /** What speaks against it or needs a look. */
    val warnings: List<String> = emptyList(),
    /** SEQUENCE when every member is a different numbered part of one series, MIRROR when they are copies of the same content. */
    val recommendedMode: String = "MIRROR",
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
 * Turns the library into merge suggestions. Pure: the caller loads the subjects and the ignore list.
 *
 * - Groups come from the ported old matcher: evidence-based pair scores and constrained average-linkage clustering
 *   (see [ForkMatcher]). The group score is the average pair score; the bucket is decided by its weakest link.
 * - Numbered parts of one source ("Title 1", "Title 2") and entries of the Local source may share a group
 *   ([DuplicateWeights.mergeSameSourceParts]); members are then ordered by part number.
 * - Borderline pairs (score from [BORDERLINE_FLOOR] up to the likely threshold) are only offered as pairs.
 * - Seasons of one franchise that no duplicate group holds completely are reported as a [SeriesFamily] for review.
 */
object ForkAutoMergePlanner {
    const val BORDERLINE_FLOOR = 50
    private const val BORDERLINE_PER_MANGA = 3
    private const val MAX_FAMILY_SIZE = 16

    fun plan(
        subjects: List<DuplicateSubject>,
        ignored: Set<Pair<Int, Int>>,
        weights: DuplicateWeights,
        coverLoader: ((Int) -> Long?)? = null,
    ): AutoMergePlan {
        val started = System.nanoTime()
        val prepared = if (weights.useThumbnailHash && coverLoader != null) withCovers(subjects, coverLoader) else subjects
        val byId = prepared.associateBy { it.mangaId }
        val matcher = ForkMatcher.create(prepared, weights)
        val keys = ForkMatcher.candidateKeys(matcher, ignored)
        val clusters = ForkMatcher.cluster(matcher, keys, weights)
        val groups =
            (clusters.map { toGroup(it, matcher, byId, weights) } + borderline(matcher, keys, clusters, byId, weights))
                .sortedWith(
                    compareBy<AutoMergeGroup> { it.bucket.ordinal }.thenByDescending { it.score }.thenByDescending { it.members.size },
                )
        // A family that one duplicate group already holds completely (numbered parts that were grouped) needs no second review.
        val groupSets = clusters.map { it.members.toSet() }
        val families =
            families(prepared, ignored).filterNot { family ->
                val ids = family.members.map { it.member.mangaId }.toSet()
                groupSets.any { it.containsAll(ids) }
            }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        val stats =
            AutoMergeStats(
                libraryCount = subjects.size,
                candidatePairs = keys.size,
                scoredPairs = keys.size,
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
        loader: (Int) -> Long?,
    ): List<DuplicateSubject> = subjects.map { if (it.coverHash == null) it.copy(coverHash = loader(it.mangaId)) else it }

    private fun member(subject: DuplicateSubject) =
        AutoMergeMember(
            subject.mangaId,
            subject.sourceId,
            subject.title,
            subject.chapterCount,
            subject.chapterNumbers.maxOrNull(),
            subject.series.ordinal,
            subject.hasThumbnail,
            subject.thumbnailLastFetched,
        )

    /**
     * Reading order: by the part number in the title, numerically (2 before 10); a title without a number is the first part.
     * Entries with the same part number (the same series from different sources) keep "most chapters first".
     */
    private fun ordered(
        ids: List<Int>,
        matcher: DuplicateMatcher,
        byId: Map<Int, DuplicateSubject>,
    ): List<DuplicateSubject> {
        val partKeys = ids.associateWith { matcher.partOrder(byId.getValue(it).title) }
        val byPart =
            Comparator<DuplicateSubject> { left, right ->
                val x = partKeys.getValue(left.mangaId)
                val y = partKeys.getValue(right.mangaId)
                for (i in 0 until maxOf(x.size, y.size)) {
                    val c = x.getOrElse(i) { 0.0 }.compareTo(y.getOrElse(i) { 0.0 })
                    if (c != 0) return@Comparator c
                }
                0
            }
        return ids.map { byId.getValue(it) }.sortedWith(byPart.thenByDescending { it.chapterCount }.thenBy { it.mangaId })
    }

    private fun toGroup(
        group: DuplicateGroup,
        matcher: DuplicateMatcher,
        byId: Map<Int, DuplicateSubject>,
        weights: DuplicateWeights,
    ): AutoMergeGroup {
        val members = ordered(group.members, matcher, byId)
        val partKeys = members.map { matcher.partOrder(it.title) }
        val sequence = members.size >= 2 && partKeys.toSet().size == partKeys.size
        val offsets = if (sequence) suggestOffsets(members) else emptyMap()
        val pairs = ArrayList<AutoMergePair>()
        val evidence = ArrayList<PairEvidence>()
        val sorted = group.members.sorted()
        for (i in sorted.indices) {
            for (j in i + 1 until sorted.size) {
                val ev = matcher.score(sorted[i], sorted[j])
                evidence += ev
                pairs += AutoMergePair(sorted[i], sorted[j], ev.score)
            }
        }
        val strong = group.minLink >= weights.strongThreshold
        val warnings =
            buildList {
                if (!strong) add("Contains possible matches that should be reviewed")
                group.weakPairs.take(3).forEach { (left, right) ->
                    add("Weak link between \"${byId[left]?.title ?: left}\" and \"${byId[right]?.title ?: right}\"")
                }
            }
        return AutoMergeGroup(
            members = members.map { member(it).copy(suggestedOffset = offsets[it.mangaId] ?: 0f) },
            score = group.score,
            bucket = if (strong) AutoMergeBucket.STRONG else AutoMergeBucket.LIKELY,
            pairs = pairs,
            suggestedTitle = matcher.suggestedTitle(group.members).ifBlank { members.minByOrNull { it.title.length }?.title.orEmpty() },
            reasons =
                evidence
                    .flatMap { ForkMatcher.supporting(it) }
                    .distinct()
                    .take(6)
                    .ifEmpty { listOf("Possible duplicate group") },
            warnings = warnings,
            recommendedMode = if (sequence) "SEQUENCE" else "MIRROR",
        )
    }

    /** Pairs that scored between the floor and the likely threshold, a few per manga, for the review list. */
    private fun borderline(
        matcher: DuplicateMatcher,
        keys: Set<Long>,
        clusters: List<DuplicateGroup>,
        byId: Map<Int, DuplicateSubject>,
        weights: DuplicateWeights,
    ): List<AutoMergeGroup> {
        val clusterOf = HashMap<Int, Int>()
        clusters.forEachIndexed { index, group -> group.members.forEach { clusterOf[it] = index } }
        return matcher
            .scoredPairs(BORDERLINE_FLOOR, keys)
            .filter { it.evidence.score < weights.minThreshold }
            .filterNot { clusterOf[it.a] != null && clusterOf[it.a] == clusterOf[it.b] }
            .groupBy { minOf(it.a, it.b) }
            .values
            .flatMap { it.take(BORDERLINE_PER_MANGA) }
            .map { pair ->
                val members = ordered(listOf(pair.a, pair.b), matcher, byId)
                AutoMergeGroup(
                    members = members.map { member(it) },
                    score = pair.evidence.score,
                    bucket = AutoMergeBucket.BORDERLINE,
                    pairs = listOf(AutoMergePair(minOf(pair.a, pair.b), maxOf(pair.a, pair.b), pair.evidence.score)),
                    suggestedTitle = matcher.suggestedTitle(listOf(pair.a, pair.b)),
                    reasons = ForkMatcher.supporting(pair.evidence).take(6),
                    warnings = ForkMatcher.against(pair.evidence).take(3),
                )
            }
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
