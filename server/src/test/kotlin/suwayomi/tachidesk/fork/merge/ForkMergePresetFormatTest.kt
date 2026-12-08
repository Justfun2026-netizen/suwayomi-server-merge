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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Presets are stored the way the old fork stored them, so the ones of an old database still load. */
class ForkMergePresetFormatTest {
    @Test
    fun `a preset written by the old fork is read with the new names`() {
        val preset = ForkMergePresetFormat.decode("Old", "PAGE_COUNT|UPLOAD_DATE|MATERIALIZE_MERGED_DOWNLOADS|true||false|true|true")!!
        assertEquals(MergeDedupeStrategy.MOST_PAGES, preset.dedupeStrategy)
        assertEquals(MergeChapterOrder.UPLOAD_DATE, preset.chapterOrder)
        assertEquals(MergeOfflineMode.MATERIALIZE, preset.offlineMode)
        assertEquals(MergeChapterFilter(downloaded = true, read = null, bookmarked = false), preset.chapterFilter)
        assertEquals(true, preset.keepFirstMangaChapters)
        assertEquals(true, preset.onlyMissingFromLaterSources)
    }

    @Test
    fun `old strategy names map to their equivalents and unknown ones keep everything`() {
        assertEquals(MergeDedupeStrategy.PREFERRED_SOURCE, ForkMergePresetFormat.strategyOf("FIRST_SOURCE"))
        assertEquals(MergeDedupeStrategy.NEWEST_UPLOAD, ForkMergePresetFormat.strategyOf("UPLOAD_DATE"))
        assertEquals(MergeDedupeStrategy.MANUAL_PER_CHAPTER, ForkMergePresetFormat.strategyOf("MANUAL"))
        assertEquals(MergeDedupeStrategy.KEEP_FIRST_MANGA, ForkMergePresetFormat.strategyOf("KEEP_FIRST_MANGA"))
        assertEquals(MergeDedupeStrategy.KEEP_ALL, ForkMergePresetFormat.strategyOf("SOMETHING_NEW"))
    }

    @Test
    fun `encode and decode round trip and use the old names for the offline mode`() {
        val preset =
            MergePreset(
                "Mine",
                MergeDedupeStrategy.MOST_PAGES,
                MergeChapterOrder.NAME_NATURAL,
                MergeOfflineMode.ONLINE_ONLY,
                MergeChapterFilter(read = false),
                keepFirstMangaChapters = false,
                onlyMissingFromLaterSources = true,
            )
        val text = ForkMergePresetFormat.encode(preset)
        assertEquals("MOST_PAGES|NAME_NATURAL|ONLINE_ONLY||false||false|true", text)
        assertEquals(preset, ForkMergePresetFormat.decode("Mine", text))
        assertEquals(
            "USE_EXISTING_DOWNLOADS",
            ForkMergePresetFormat.encode(preset.copy(offlineMode = MergeOfflineMode.USE_EXISTING)).split("|")[2],
        )
    }

    @Test
    fun `a broken value is ignored instead of failing the list`() {
        assertNull(ForkMergePresetFormat.decode("Broken", "a|b"))
    }

    @Test
    fun `keeping the first manga's chapters selects that strategy for a new merge`() {
        val preset =
            MergePreset(
                "Keep",
                MergeDedupeStrategy.MOST_PAGES,
                MergeChapterOrder.SOURCE_BLOCKS,
                MergeOfflineMode.USE_EXISTING,
                null,
                keepFirstMangaChapters = true,
                onlyMissingFromLaterSources = false,
            )
        val options = ForkMergePresetFormat.toOptions(preset)
        assertEquals("KEEP_FIRST_MANGA", options.dedupeStrategy)
        assertEquals("SOURCE_BLOCKS", options.chapterOrder)
        assertEquals("USE_EXISTING", options.offlineMode)
    }
}
