/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.merge

import suwayomi.tachidesk.graphql.types.MergeDedupeStrategy
import suwayomi.tachidesk.graphql.types.MergeOfflineMode

/** A named set of merge options the merge dialog can apply in one click (the old "Save preset" row). */
data class MergePreset(
    val name: String,
    val dedupeStrategy: MergeDedupeStrategy,
    val chapterOrder: MergeChapterOrder,
    val offlineMode: MergeOfflineMode,
    val chapterFilter: MergeChapterFilter?,
    /** Old "Keep all chapters of the first manga" box: selects the KEEP_FIRST_MANGA strategy. */
    val keepFirstMangaChapters: Boolean,
    val onlyMissingFromLaterSources: Boolean,
)

/**
 * The stored form of a preset: the pipe-separated value the old fork wrote, so presets of an old database keep working.
 * Old strategy names are read as their new equivalents; the new names are what is written.
 */
object ForkMergePresetFormat {
    const val META_PREFIX = "suwayomi.merge.preset."

    /** The chapter filter, strategy and the two flags become the options of a new merge. */
    fun toOptions(preset: MergePreset): MergeOptions =
        MergeOptions(
            dedupeStrategy = strategyName(preset),
            chapterOrder = preset.chapterOrder.name,
            offlineMode = preset.offlineMode.name,
            onlyMissingFromLaterSources = preset.onlyMissingFromLaterSources,
        )

    private fun strategyName(preset: MergePreset) =
        if (preset.keepFirstMangaChapters) MergeDedupeStrategy.KEEP_FIRST_MANGA.name else preset.dedupeStrategy.name

    fun encode(preset: MergePreset): String =
        listOf(
            preset.dedupeStrategy.name,
            preset.chapterOrder.name,
            legacyOffline(preset.offlineMode),
            preset.chapterFilter?.downloaded?.toString() ?: "",
            preset.chapterFilter?.read?.toString() ?: "",
            preset.chapterFilter?.bookmarked?.toString() ?: "",
            preset.keepFirstMangaChapters.toString(),
            preset.onlyMissingFromLaterSources.toString(),
        ).joinToString("|")

    fun decode(
        name: String,
        value: String,
    ): MergePreset? {
        val parts = value.split("|")
        if (parts.size < 8) return null
        val filter =
            MergeChapterFilter(optionalBoolean(parts[3]), optionalBoolean(parts[4]), optionalBoolean(parts[5]))
                .takeUnless { it.isEmpty }
        return MergePreset(
            name = name,
            dedupeStrategy = strategyOf(parts[0]),
            chapterOrder =
                runCatching { MergeChapterOrder.valueOf(parts[1]) }
                    .getOrDefault(MergeChapterOrder.INTERLEAVE_BY_CHAPTER_NUMBER),
            offlineMode = offlineOf(parts[2]),
            chapterFilter = filter,
            keepFirstMangaChapters = parts[6].toBoolean(),
            onlyMissingFromLaterSources = parts[7].toBoolean(),
        )
    }

    /** Old names (PAGE_COUNT, UPLOAD_DATE, FIRST_SOURCE, MANUAL) map to their linked-model equivalents; unknown values keep every chapter. */
    fun strategyOf(value: String): MergeDedupeStrategy =
        when (value) {
            "PAGE_COUNT" -> MergeDedupeStrategy.MOST_PAGES
            "UPLOAD_DATE" -> MergeDedupeStrategy.NEWEST_UPLOAD
            "FIRST_SOURCE" -> MergeDedupeStrategy.PREFERRED_SOURCE
            "MANUAL" -> MergeDedupeStrategy.MANUAL_PER_CHAPTER
            else -> runCatching { MergeDedupeStrategy.valueOf(value) }.getOrDefault(MergeDedupeStrategy.KEEP_ALL)
        }

    fun offlineOf(value: String): MergeOfflineMode =
        when (value) {
            "USE_EXISTING_DOWNLOADS" -> MergeOfflineMode.USE_EXISTING
            "MATERIALIZE_MERGED_DOWNLOADS" -> MergeOfflineMode.MATERIALIZE
            else -> runCatching { MergeOfflineMode.valueOf(value) }.getOrDefault(MergeOfflineMode.USE_EXISTING)
        }

    /** Written with the old names so a downgrade to the old fork still reads the preset. */
    private fun legacyOffline(mode: MergeOfflineMode): String =
        when (mode) {
            MergeOfflineMode.USE_EXISTING -> "USE_EXISTING_DOWNLOADS"
            MergeOfflineMode.MATERIALIZE -> "MATERIALIZE_MERGED_DOWNLOADS"
            MergeOfflineMode.ONLINE_ONLY -> "ONLINE_ONLY"
        }

    private fun optionalBoolean(value: String): Boolean? =
        when (value) {
            "true" -> true
            "false" -> false
            else -> null
        }
}
