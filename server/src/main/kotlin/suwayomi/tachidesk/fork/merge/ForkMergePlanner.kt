/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.merge

import suwayomi.tachidesk.graphql.types.MergeDedupeStrategy
import suwayomi.tachidesk.graphql.types.MergeUnnumberedChapterMatching
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * Pure merge planner (no database, no clock). Preview and execution both call [plan] with the same
 * input, so a created merge always equals its preview (D28).
 *
 * Rules:
 * - MIRROR: chapters with a known number (>= 0) are grouped by that number. Unnumbered chapters are
 *   grouped by normalized title + scanlator (TITLE_SCANLATOR) or each kept separately (KEEP_ALL); they
 *   never collapse into a single "-1" group (D11). Offsets are ignored in mirror mode (D12).
 * - SEQUENCE: every chapter is its own entry; its number is the real number plus the source offset.
 * - SPLIT: entries of the single source restricted to `includedSourceChapterIds` (F4).
 * - onlyMissingFromLaterSources: a source only adds numbers that no earlier source has (numbers include offsets in SEQUENCE).
 * - chapterOrder: INTERLEAVE_BY_CHAPTER_NUMBER, SOURCE_BLOCKS, UPLOAD_DATE, FETCHED_AT, NAME_NATURAL or MANUAL; null = mode default.
 * - Real numbers, names and scanlators are never rewritten (D2); they travel in the link.
 */
object ForkMergePlanner {
    fun plan(
        input: PlanInput,
        defaultStrategy: MergeDedupeStrategy,
        defaultUnnumbered: MergeUnnumberedChapterMatching,
        fallbacksEnabled: Boolean,
    ): MergePlan {
        val allEnabled = input.sources.filter { it.enabled }.sortedBy { it.rank }
        val conflictInput = allEnabled
        val enabled =
            if (input.options.onlyMissingFromLaterSources && input.mode != MergeMode.SPLIT) {
                onlyMissingFromLater(allEnabled, input.mode)
            } else {
                allEnabled
            }
        val rankOf = enabled.associate { it.sourceMangaId to it.rank }
        val strategy =
            input.options.dedupeStrategy
                ?.let { runCatching { MergeDedupeStrategy.valueOf(it) }.getOrNull() } ?: defaultStrategy
        val unnumbered =
            input.options.unnumberedMatching
                ?.let { runCatching { MergeUnnumberedChapterMatching.valueOf(it) }.getOrNull() } ?: defaultUnnumbered
        val warnings = mutableListOf<String>()

        val rawEntries: List<PlanEntry> =
            when (input.mode) {
                MergeMode.MIRROR -> {
                    mirrorEntries(enabled, rankOf, strategy, unnumbered, input.options, fallbacksEnabled)
                }

                MergeMode.SEQUENCE -> {
                    enabled.flatMap { source ->
                        source.chapters.sortedBy { it.sourceOrder }.map { chapter ->
                            PlanEntry(
                                entryKey = uniqueKey(chapter),
                                number = if (chapter.number >= 0f) chapter.number + source.offset else -1f,
                                primary = chapter,
                                fallbacks = emptyList(),
                                kind = LinkKind.CHAPTER,
                            )
                        }
                    }
                }

                MergeMode.SPLIT -> {
                    val included = input.options.includedSourceChapterIds.toSet()
                    if (enabled.size != 1) warnings += "A split view must have exactly one source"
                    enabled.flatMap { source ->
                        source.chapters
                            .filter { it.id in included }
                            .sortedBy { it.sourceOrder }
                            .map { chapter ->
                                PlanEntry(uniqueKey(chapter), chapter.number, chapter, emptyList(), LinkKind.CHAPTER)
                            }
                    }
                }
            }

        val hiddenByParts =
            input.options.partDefinitions
                .flatMap { it.hidesEntryKeys }
                .toSet()
        val excluded = input.options.excludedEntryKeys
        val chaptersById = input.sources.flatMap { it.chapters }.associateBy { it.id }

        val partEntries =
            input.options.partDefinitions.mapNotNull { definition ->
                val first = definition.parts.firstOrNull() ?: return@mapNotNull null
                val primary = chaptersById[first.sourceChapterId]
                if (primary == null) {
                    warnings += "Part definition '${definition.key}' points at a chapter that no longer exists"
                    return@mapNotNull null
                }
                PlanEntry(
                    entryKey = "p:${definition.key}",
                    number = definition.number,
                    primary = primary,
                    fallbacks = emptyList(),
                    kind = if (definition.parts.size == 1) LinkKind.PART else LinkKind.PARTS,
                    parts = definition.parts,
                    nameOverride = definition.name,
                )
            }

        val kept =
            (rawEntries.filterNot { it.entryKey in excluded || it.entryKey in hiddenByParts } + partEntries)
                .filterNot { it.entryKey in excluded }

        val order = input.options.chapterOrder?.let { runCatching { MergeChapterOrder.valueOf(it) }.getOrNull() }
        val ordered =
            when {
                order != null && input.mode != MergeMode.SPLIT -> {
                    kept.sortedWith(orderComparator(order, rankOf, input.options.manualOrder))
                }

                input.mode == MergeMode.SEQUENCE || input.mode == MergeMode.SPLIT -> {
                    // Keep source order; part entries are placed by number among them.
                    val (parts, chapters) = kept.partition { it.kind != LinkKind.CHAPTER }
                    insertByNumber(chapters, parts)
                }

                else -> {
                    kept.sortedWith(mirrorOrder(rankOf))
                }
            }

        return MergePlan(
            entries = ordered,
            excludedEntryKeys = rawEntries.map { it.entryKey }.filter { it in excluded }.sorted(),
            warnings = warnings,
            conflicts = if (input.mode == MergeMode.SPLIT) emptyList() else conflicts(conflictInput, input.mode, strategy, rankOf),
            gaps = gaps(ordered),
        )
    }

    /** Effective number used to compare chapters of different sources: the real number, plus the offset in SEQUENCE. */
    private fun effectiveNumber(
        chapter: PlanChapter,
        source: PlanSource,
        mode: MergeMode,
    ): Float? = chapter.number.takeIf { it >= 0f }?.let { if (mode == MergeMode.SEQUENCE) it + source.offset else it }

    /** "Only add missing chapters from later manga": drops chapters whose number an earlier source already has. */
    private fun onlyMissingFromLater(
        sources: List<PlanSource>,
        mode: MergeMode,
    ): List<PlanSource> {
        val seen = HashSet<Float>()
        return sources.map { source ->
            val numbers = source.chapters.map { effectiveNumber(it, source, mode) }
            val kept = source.chapters.filterIndexed { index, _ -> numbers[index] == null || numbers[index] !in seen }
            numbers.filterNotNull().forEach { seen += it }
            source.copy(chapters = kept)
        }
    }

    /** Chapter numbers that several sources have. Strategies that keep everything (KEEP_ALL, MANUAL_PER_CHAPTER) report none, as before. */
    private fun conflicts(
        sources: List<PlanSource>,
        mode: MergeMode,
        strategy: MergeDedupeStrategy,
        rankOf: Map<Int, Int>,
    ): List<PlanConflict> {
        if (strategy == MergeDedupeStrategy.KEEP_ALL || strategy == MergeDedupeStrategy.MANUAL_PER_CHAPTER) return emptyList()
        val groups = LinkedHashMap<Float, MutableList<PlanChapter>>()
        sources.forEach { source ->
            source.chapters.forEach { chapter ->
                effectiveNumber(chapter, source, mode)?.let { groups.getOrPut(it) { mutableListOf() }.add(chapter) }
            }
        }
        return groups
            .filterValues { it.size > 1 }
            .map { (number, group) ->
                if (mode == MergeMode.SEQUENCE) {
                    PlanConflict(number, null, group.map { it.id })
                } else {
                    val ordered = sortCandidates(group, strategy, rankOf, null)
                    val kept = ordered.first()
                    PlanConflict(number, kept.id, ordered.drop(1).map { it.id })
                }
            }.sortedBy { it.number }
    }

    private fun gaps(entries: List<PlanEntry>): List<PlanGap> =
        entries
            .map { it.number }
            .filter { it >= 0f }
            .distinct()
            .sorted()
            .zipWithNext()
            .filter { (left, right) -> right - left > 1f }
            .map { (left, right) -> PlanGap(left, right) }

    /** The offsets the old merge dialog filled in by itself: each source continues after the highest number of the ones before. */
    fun automaticOffsets(sources: List<Pair<Int, Collection<Float>>>): Map<Int, Float> {
        var offset = 0f
        return sources.associate { (id, numbers) ->
            val current = offset
            offset += numbers.filter { it >= 0f }.maxOrNull() ?: 0f
            id to current
        }
    }

    /** Entry keys of chapters that do not pass the creation filter. A source is never emptied by it (see [sourcesEmptiedBy]). */
    fun filteredOutKeys(
        plan: MergePlan,
        filter: MergeChapterFilter?,
    ): Set<String> =
        if (filter == null || filter.isEmpty) {
            emptySet()
        } else {
            plan.entries.filterNot { filter.matches(it.primary) }.map { it.entryKey }.toSet()
        }

    /** Sources that have chapters but none that pass the filter: such a merge would be a partial merge and is refused. */
    fun sourcesEmptiedBy(
        sources: List<PlanSource>,
        filter: MergeChapterFilter?,
    ): List<Int> =
        if (filter == null || filter.isEmpty) {
            emptyList()
        } else {
            sources.filter { source -> source.chapters.none { filter.matches(it) } }.map { it.sourceMangaId }
        }

    private fun mirrorEntries(
        sources: List<PlanSource>,
        rankOf: Map<Int, Int>,
        strategy: MergeDedupeStrategy,
        unnumbered: MergeUnnumberedChapterMatching,
        options: MergeOptions,
        fallbacksEnabled: Boolean,
    ): List<PlanEntry> {
        val all = sources.flatMap { it.chapters }
        val groups = LinkedHashMap<String, MutableList<PlanChapter>>()
        all.forEach { chapter ->
            val key =
                when {
                    chapter.number >= 0f -> numberKey(chapter.number)
                    unnumbered == MergeUnnumberedChapterMatching.TITLE_SCANLATOR -> titleKey(chapter)
                    else -> uniqueKey(chapter)
                }
            groups.getOrPut(key) { mutableListOf() }.add(chapter)
        }

        val firstRank = sources.minOfOrNull { it.rank }
        return groups.flatMap { (key, candidates) ->
            val preferred = options.preferredSourceByEntry[key]
            val ordered = sortCandidates(candidates, strategy, rankOf, preferred)
            val ownEntries =
                when (strategy) {
                    MergeDedupeStrategy.KEEP_ALL -> ordered
                    // All chapters of the first source stay, even when it has the same number twice.
                    MergeDedupeStrategy.KEEP_FIRST_MANGA ->
                        ordered.filter { rankOf[it.sourceMangaId] == firstRank }.takeIf { it.size > 1 }.orEmpty()
                    else -> emptyList()
                }
            if (ownEntries.isNotEmpty()) {
                ownEntries.map { PlanEntry(uniqueKey(it), it.number, it, emptyList(), LinkKind.CHAPTER) }
            } else {
                listOf(
                    PlanEntry(
                        entryKey = key,
                        number = ordered.first().number,
                        primary = ordered.first(),
                        fallbacks = if (fallbacksEnabled) ordered.drop(1) else emptyList(),
                        kind = LinkKind.CHAPTER,
                        needsManualChoice =
                            strategy == MergeDedupeStrategy.MANUAL_PER_CHAPTER && preferred == null && candidates.size > 1,
                    ),
                )
            }
        }
    }

    /** Deterministic candidate order; every strategy ends with source rank, then chapter id. */
    internal fun sortCandidates(
        candidates: List<PlanChapter>,
        strategy: MergeDedupeStrategy,
        rankOf: Map<Int, Int>,
        preferredSourceMangaId: Int?,
    ): List<PlanChapter> {
        val byRank = compareBy<PlanChapter>({ rankOf[it.sourceMangaId] ?: Int.MAX_VALUE }, { it.id })
        val strategyOrder: Comparator<PlanChapter> =
            when (strategy) {
                MergeDedupeStrategy.PREFERRED_SOURCE,
                MergeDedupeStrategy.MANUAL_PER_CHAPTER,
                MergeDedupeStrategy.KEEP_ALL,
                MergeDedupeStrategy.KEEP_FIRST_MANGA,
                -> byRank
                MergeDedupeStrategy.MOST_PAGES -> compareByDescending<PlanChapter> { it.pageCount }.then(byRank)
                MergeDedupeStrategy.NEWEST_UPLOAD -> compareByDescending<PlanChapter> { it.uploadDate }.then(byRank)
            }
        val preferredFirst =
            compareBy<PlanChapter> { if (preferredSourceMangaId != null && it.sourceMangaId == preferredSourceMangaId) 0 else 1 }
        return candidates.sortedWith(preferredFirst.then(strategyOrder))
    }

    private fun mirrorOrder(rankOf: Map<Int, Int>): Comparator<PlanEntry> =
        compareBy<PlanEntry>(
            { if (it.number >= 0f) 0 else 1 },
            { if (it.number >= 0f) it.number else 0f },
            { it.primary.uploadDate },
            { rankOf[it.primary.sourceMangaId] ?: Int.MAX_VALUE },
            { it.primary.sourceOrder },
            { it.entryKey },
        )

    /** The extra chapter orders of the old merge dialog; every one ends in rank, source order and key so the result is stable. */
    private fun orderComparator(
        order: MergeChapterOrder,
        rankOf: Map<Int, Int>,
        manualOrder: List<String>,
    ): Comparator<PlanEntry> {
        val rank = { entry: PlanEntry -> rankOf[entry.primary.sourceMangaId] ?: Int.MAX_VALUE }
        val numbered = { entry: PlanEntry -> if (entry.number >= 0f) 0 else 1 }
        val number = { entry: PlanEntry -> if (entry.number >= 0f) entry.number else 0f }
        val tail = compareBy<PlanEntry>(rank, { it.primary.sourceOrder }, { it.entryKey })
        return when (order) {
            MergeChapterOrder.INTERLEAVE_BY_CHAPTER_NUMBER -> mirrorOrder(rankOf)
            MergeChapterOrder.SOURCE_BLOCKS -> compareBy<PlanEntry>(rank, numbered, number).then(tail)
            MergeChapterOrder.UPLOAD_DATE -> compareBy<PlanEntry>({ it.primary.uploadDate }, numbered, number).then(tail)
            MergeChapterOrder.FETCHED_AT -> compareBy<PlanEntry>({ it.primary.fetchedAt }, numbered, number).then(tail)
            MergeChapterOrder.NAME_NATURAL -> Comparator<PlanEntry> { a, b -> naturalCompare(displayName(a), displayName(b)) }.then(tail)
            MergeChapterOrder.MANUAL -> {
                val position = manualOrder.withIndex().associate { it.value to it.index }
                compareBy<PlanEntry> { position[it.entryKey] ?: Int.MAX_VALUE }.then(mirrorOrder(rankOf))
            }
        }
    }

    private fun displayName(entry: PlanEntry) = entry.nameOverride ?: entry.primary.name

    /** Case-insensitive comparison in which digit runs compare by value, so "Chapter 2" comes before "Chapter 10". */
    internal fun naturalCompare(
        left: String,
        right: String,
    ): Int {
        val a = left.lowercase(Locale.ROOT)
        val b = right.lowercase(Locale.ROOT)
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            if (a[i].isDigit() && b[j].isDigit()) {
                var ie = i
                while (ie < a.length && a[ie].isDigit()) ie++
                var je = j
                while (je < b.length && b[je].isDigit()) je++
                val x = a.substring(i, ie).trimStart('0')
                val y = b.substring(j, je).trimStart('0')
                val byLength = x.length.compareTo(y.length)
                if (byLength != 0) return byLength
                val byValue = x.compareTo(y)
                if (byValue != 0) return byValue
                i = ie
                j = je
            } else {
                if (a[i] != b[j]) return a[i].compareTo(b[j])
                i++
                j++
            }
        }
        return (a.length - i).compareTo(b.length - j)
    }

    private fun insertByNumber(
        chapters: List<PlanEntry>,
        parts: List<PlanEntry>,
    ): List<PlanEntry> {
        if (parts.isEmpty()) return chapters
        val result = chapters.toMutableList()
        parts.sortedBy { it.number }.forEach { part ->
            val index = result.indexOfFirst { it.number >= 0f && it.number > part.number }
            if (index < 0) result.add(part) else result.add(index, part)
        }
        return result
    }

    fun numberKey(number: Float): String = "n:" + number.toBigDecimal().stripTrailingZeros().toPlainString()

    fun titleKey(chapter: PlanChapter): String = "t:" + normalize(chapter.name) + "|" + normalize(chapter.scanlator ?: "")

    fun uniqueKey(chapter: PlanChapter): String = "c:${chapter.sourceMangaId}:${shortHash(chapter.url)}"

    fun normalize(text: String): String =
        Normalizer
            .normalize(text, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()

    private fun shortHash(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray())
            .take(12)
            .joinToString("") { "%02x".format(it) }

    /** Stable URL of a virtual chapter row; also how stock code recognizes a virtual chapter without SQL. */
    fun virtualChapterUrl(
        groupId: Int,
        entryKey: String,
    ): String {
        val key = if (entryKey.length > 300) entryKey.take(200) + "~" + shortHash(entryKey) else entryKey
        return "$VIRTUAL_URL_PREFIX$groupId/$key"
    }

    const val VIRTUAL_URL_PREFIX = "fork-merge://"
}
