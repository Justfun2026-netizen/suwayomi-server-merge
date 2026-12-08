/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.merge

import kotlinx.serialization.Serializable

/** Merge modes stored in `fork_merge_group.mode`. SPLIT is a series-split view over one manga (F4). */
enum class MergeMode {
    MIRROR,
    SEQUENCE,
    SPLIT,
}

/** How the chapters of a merge are ordered (old "Chapter order" list). Null in the options means the mode's default. */
enum class MergeChapterOrder {
    INTERLEAVE_BY_CHAPTER_NUMBER,
    SOURCE_BLOCKS,
    UPLOAD_DATE,
    FETCHED_AT,
    NAME_NATURAL,
    MANUAL,
}

/** Which chapters are taken over when the merge is created (old "Chapters to merge"); null means no condition. */
@Serializable
data class MergeChapterFilter(
    val downloaded: Boolean? = null,
    val read: Boolean? = null,
    val bookmarked: Boolean? = null,
) {
    val isEmpty get() = downloaded == null && read == null && bookmarked == null

    fun matches(chapter: PlanChapter) =
        (downloaded == null || chapter.isDownloaded == downloaded) &&
            (read == null || chapter.isRead == read) &&
            (bookmarked == null || chapter.isBookmarked == bookmarked)
}

/** `fork_chapter_link.status` / `fork_chapter_part.status`. */
enum class LinkStatus {
    OK,
    SOURCE_MISSING,
    NEEDS_REVIEW,
}

/** `fork_chapter_link.link_kind`. */
enum class LinkKind {
    CHAPTER,
    PART,
    PARTS,
}

/** A page range of one real source chapter (0-based, inclusive). Never points at a virtual chapter (D1). */
@Serializable
data class PartRange(
    val sourceChapterId: Int,
    val pageStart: Int,
    val pageEnd: Int,
    val sourcePageCount: Int,
)

/** User-defined chapter-level edit (F3): one virtual chapter built from page ranges. */
@Serializable
data class PartDefinition(
    val key: String,
    val name: String,
    val number: Float,
    val parts: List<PartRange>,
    /** Entry keys of plan entries hidden because this definition replaces them (D7: originals hidden, never deleted). */
    val hidesEntryKeys: List<String> = emptyList(),
)

/**
 * Per-merge options (`fork_merge_group.options`). Null fields fall back to the global settings.
 * This is the single owner of user edits to a merge plan; the planner derives everything else.
 */
@Serializable
data class MergeOptions(
    val dedupeStrategy: String? = null,
    val unnumberedMatching: String? = null,
    val chapterDisplay: String? = null,
    val offlineMode: String? = null,
    val excludedEntryKeys: Set<String> = emptySet(),
    /** entry key -> preferred source manga id (manual per-chapter choice). */
    val preferredSourceByEntry: Map<String, Int> = emptyMap(),
    /** SPLIT mode: the real chapter ids of the single source that belong to this view. */
    val includedSourceChapterIds: List<Int> = emptyList(),
    val partDefinitions: List<PartDefinition> = emptyList(),
    /** [MergeChapterOrder] name; null = number order in MIRROR and source blocks in SEQUENCE. */
    val chapterOrder: String? = null,
    /** MANUAL order: entry keys in the chosen order; entries that are not listed follow in the default order. */
    val manualOrder: List<String> = emptyList(),
    /** Later sources only add chapter numbers that no earlier source has. */
    val onlyMissingFromLaterSources: Boolean = false,
)

data class MergeGroupRow(
    val id: Int,
    val mangaId: Int,
    val mode: MergeMode,
    val options: MergeOptions,
    val coverSourceMangaId: Int?,
)

data class MergeSourceRow(
    val sourceMangaId: Int,
    val rank: Int,
    val offset: Float,
    val enabled: Boolean,
)

/** A real chapter as seen by the planner (read from `chapter`). */
data class PlanChapter(
    val id: Int,
    val sourceMangaId: Int,
    val url: String,
    val name: String,
    val number: Float,
    val scanlator: String?,
    val uploadDate: Long,
    val pageCount: Int,
    val sourceOrder: Int,
    val fetchedAt: Long = 0,
    val isDownloaded: Boolean = false,
    val isRead: Boolean = false,
    val isBookmarked: Boolean = false,
)

data class PlanSource(
    val sourceMangaId: Int,
    val rank: Int,
    val offset: Float,
    val enabled: Boolean,
    val chapters: List<PlanChapter>,
)

data class PlanInput(
    val mode: MergeMode,
    val sources: List<PlanSource>,
    val options: MergeOptions,
)

data class PlanEntry(
    val entryKey: String,
    /** Display/sort number of the virtual chapter: the real number in MIRROR, real + offset in SEQUENCE. */
    val number: Float,
    val primary: PlanChapter,
    val fallbacks: List<PlanChapter>,
    val kind: LinkKind,
    val parts: List<PartRange> = emptyList(),
    val nameOverride: String? = null,
    val needsManualChoice: Boolean = false,
)

/** A chapter number that more than one source has. [keptChapterId] is the one shown; the others are its fallbacks or hidden. */
data class PlanConflict(
    val number: Float,
    val keptChapterId: Int?,
    val duplicateChapterIds: List<Int>,
)

/** Two neighbouring chapter numbers that are more than 1 apart. */
data class PlanGap(
    val after: Float,
    val before: Float,
)

data class MergePlan(
    val entries: List<PlanEntry>,
    val excludedEntryKeys: List<String>,
    val warnings: List<String>,
    val conflicts: List<PlanConflict> = emptyList(),
    val gaps: List<PlanGap> = emptyList(),
)
