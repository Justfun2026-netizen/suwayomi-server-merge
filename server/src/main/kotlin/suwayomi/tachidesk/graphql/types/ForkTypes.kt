/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.graphql.types

import suwayomi.tachidesk.fork.merge.MergeChapterOrder

/*
 * GraphQL types of the fork (Suwayomi Next). They live in `suwayomi.tachidesk.graphql` because graphql-kotlin
 * only generates types from `supportedPackages` (TachideskGraphQLSchema.kt). Inputs are nullable with
 * conservative server-side defaults; destructive choices are enums or explicit flags that default to off (R11).
 */

enum class ForkMergeMode {
    MIRROR,
    SEQUENCE,
    SPLIT,
}

enum class ForkLifecycleAction {
    SOFT_REMOVE,
    REMOVE_MERGED,
    UNMERGE,
    REMOVE_SOURCE_FROM_MERGE,
}

enum class ForkLinkStatus {
    OK,
    SOURCE_MISSING,
    NEEDS_REVIEW,
}

enum class ForkLinkKind {
    CHAPTER,
    PART,
    PARTS,
}

enum class ForkMangaState {
    ACTIVE,
    HIDDEN_BY_MERGE,
    SOFT_REMOVED,
}

/** "Progress synced with source" / "Progress needs review" (design F6). */
enum class ForkProgressSyncStatus {
    SYNCED,
    NEEDS_REVIEW,
    OFF,
}

data class ForkMergeSourceType(
    val sourceMangaId: Int,
    val rank: Int,
    val offset: Double,
    val enabled: Boolean,
    val title: String,
    val sourceId: String,
    val state: ForkMangaState,
    /** Path of the cover image, null when the manga has none. */
    val thumbnailUrl: String? = null,
    val thumbnailUrlLastFetched: Long? = null,
)

data class ForkChapterLinkType(
    val mergedChapterId: Int,
    val sourceChapterId: Int?,
    val sourceMangaId: Int,
    val originalNumber: Double,
    val originalName: String,
    val originalScanlator: String?,
    val status: ForkLinkStatus,
    val kind: ForkLinkKind,
    val entryKey: String,
    val pageStart: Int?,
    val pageEnd: Int?,
    val fallbackSourceMangaIds: List<Int>,
    /** Derived from the source chapter's download state, never copied (D23). */
    val sourceDownloaded: Boolean,
)

data class ForkPartDefinitionType(
    val key: String,
    val name: String,
    val number: Double,
    val pageCount: Int,
    val sourceChapterIds: List<Int>,
)

data class ForkMergeInfoType(
    val groupId: Int,
    val mergedMangaId: Int,
    val mode: ForkMergeMode,
    val coverSourceMangaId: Int?,
    val sources: List<ForkMergeSourceType>,
    val excludedEntryKeys: List<String>,
    val partDefinitions: List<ForkPartDefinitionType>,
    val chapterLinks: List<ForkChapterLinkType>,
    val progressSyncStatus: ForkProgressSyncStatus,
)

data class ForkMergePlanEntryType(
    val entryKey: String,
    val number: Double,
    val name: String,
    val scanlator: String?,
    val sourceMangaId: Int,
    val sourceChapterId: Int,
    val fallbackSourceMangaIds: List<Int>,
    val kind: ForkLinkKind,
    val needsManualChoice: Boolean,
)

data class ForkPreviewSourceType(
    val sourceMangaId: Int,
    val title: String,
    val chapterCount: Int,
    val sourceId: String = "",
    /** Path of the cover image, null when the manga has none. */
    val thumbnailUrl: String? = null,
    val thumbnailUrlLastFetched: Long? = null,
)

data class ForkChapterFilterType(
    val downloaded: Boolean?,
    val read: Boolean?,
    val bookmarked: Boolean?,
)

/** A saved set of merge options (the old "Save preset" row of the merge dialog). */
data class ForkMergePresetType(
    val name: String,
    val dedupeStrategy: MergeDedupeStrategy,
    val chapterOrder: MergeChapterOrder,
    val offlineMode: MergeOfflineMode,
    val chapterFilter: ForkChapterFilterType?,
    val keepFirstMangaChapters: Boolean,
    val onlyMissingFromLaterSources: Boolean,
)

/** A chapter number several sources have: [keptChapterId] is the one shown, null when all of them stay (a sequence). */
data class ForkPlanConflictType(
    val chapterNumber: Double,
    val keptChapterId: Int?,
    val duplicateChapterIds: List<Int>,
)

/** Two neighbouring chapter numbers more than 1 apart. */
data class ForkPlanGapType(
    val afterChapterNumber: Double,
    val beforeChapterNumber: Double,
)

data class ForkSourceOffsetType(
    val sourceMangaId: Int,
    val offset: Double,
)

data class ForkMergePreviewType(
    val sources: List<ForkPreviewSourceType>,
    val entries: List<ForkMergePlanEntryType>,
    val excludedEntryKeys: List<String>,
    val warnings: List<String>,
    val chapterCount: Int,
    val gaps: List<ForkPlanGapType> = emptyList(),
    val conflicts: List<ForkPlanConflictType> = emptyList(),
    /** The chapter number offsets the merge will use (the automatic ones when none were given). */
    val offsets: List<ForkSourceOffsetType> = emptyList(),
)

data class ForkMergeResultType(
    val groupId: Int,
    val mergedMangaId: Int,
    val journalId: Int,
    val chaptersAdded: Int,
    val chaptersRemoved: Int,
    val chaptersUpdated: Int,
    val chapterCount: Int,
    val warnings: List<String>,
)

data class ForkReconcileResultType(
    val chaptersAdded: Int,
    val chaptersRemoved: Int,
    val chaptersUpdated: Int,
    val chapterCount: Int,
)

data class ForkBatchMergeResultType(
    val index: Int,
    val ok: Boolean,
    val mergedMangaId: Int?,
    val errorCode: String?,
    val errorMessage: String?,
)

data class ForkSourceUpdateResultType(
    val sourceMangaId: Int,
    val ok: Boolean,
    val error: String?,
)

data class ForkMergeUpdateResultType(
    val mergedMangaId: Int,
    val sources: List<ForkSourceUpdateResultType>,
    val chaptersAdded: Int,
    val chaptersRemoved: Int,
    val chapterCount: Int,
    val flaggedForReview: Int,
)

data class ForkLifecyclePreviewType(
    val action: ForkLifecycleAction,
    val targetState: ForkMangaState,
    val virtualChaptersRemoved: Int,
    val sourcesRestored: List<Int>,
    val sourceRowsDeleted: Int,
    val sourceFilesDeleted: Int,
    val materializedFilesDeleted: Int,
    val writesProgressBack: Boolean,
    val sourceImpact: String,
)

data class ForkLifecycleResultType(
    val journalId: Int,
    val progressWrittenBack: Int,
)

data class ForkTrashItemType(
    val mangaId: Int,
    val title: String,
    val reason: String?,
    val removedAt: Long,
    val ownerGroupId: Int?,
    val isMerged: Boolean,
    /** Epoch seconds; 0 = kept forever. */
    val purgeAfter: Long,
)

data class ForkPurgePreviewType(
    val nonce: String,
    val mangaIds: List<Int>,
    val mergedMangaRows: Int,
    val virtualChapterRows: Int,
    val libraryRemovals: Int,
    val sourceRowsDeleted: Int,
    val sourceFilesDeleted: Int,
    val expiresAt: Long,
)

data class ForkJournalEntryType(
    val id: Int,
    val operation: String,
    val state: String,
    val groupId: Int?,
    val mangaId: Int?,
    val reversible: Boolean,
    val createdAt: Long,
    val undoneAt: Long?,
    val errorMessage: String?,
)

data class ForkMangaStateType(
    val mangaId: Int,
    val state: ForkMangaState,
    val isMerged: Boolean,
    val mergedIntoMangaId: Int?,
)

data class ForkMigrationCheckType(
    val mangaId: Int,
    val allowed: Boolean,
    val reason: String?,
)

enum class MergeProgressStage {
    VALIDATING,
    COLLECTING_CHAPTERS,
    DEDUPLICATING,
    SORTING,
    INSERTING,
    REMOVING_SOURCES_FROM_LIBRARY,
    DONE,
    ERROR,
}

data class MergeProgressType(
    val stage: MergeProgressStage,
    val message: String?,
    val done: Int,
    val total: Int,
    val mergedMangaId: Int?,
)

data class MergeHealthIssueType(
    val severity: String,
    val code: String,
    val message: String,
    val mangaId: Int,
    val chapterId: Int?,
    val sourceMangaId: Int?,
    val sourceChapterId: Int?,
    val repairable: Boolean,
)

data class MergeHealthResultType(
    val mergedMangaId: Int,
    val ok: Boolean,
    val issues: List<MergeHealthIssueType>,
    val repaired: Int,
)
