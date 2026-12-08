/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.graphql.types

enum class MergeDefaultMode {
    MIRROR,
    SEQUENCE,
}

enum class MergeDedupeStrategy {
    PREFERRED_SOURCE,
    MOST_PAGES,
    NEWEST_UPLOAD,
    MANUAL_PER_CHAPTER,

    /** Every chapter of every source stays, even when the numbers are equal. */
    KEEP_ALL,

    /** Chapters of the first source always stay; later sources only fill numbers the first one does not have. */
    KEEP_FIRST_MANGA,
}

enum class MergeUnnumberedChapterMatching {
    TITLE_SCANLATOR,
    KEEP_ALL,
}

enum class MergeChapterDisplay {
    ORIGINAL,
    NORMALIZED,
}

enum class MergeOfflineMode {
    USE_EXISTING,
    MATERIALIZE,
    ONLINE_ONLY,
}

enum class ProgressConflictPolicy {
    NEWEST_WINS,
    VIRTUAL_WINS,
    SOURCE_WINS,
}

enum class ProgressBookmarkPolicy {
    UNION,
    FOLLOW_LATEST,
}

enum class ProgressDirection {
    BOTH,
    TO_SOURCE_ONLY,
}

enum class MergeTrackerPolicy {
    COPY,
    MERGE,
    IGNORE,
}

enum class MergeOpdsVisibility {
    MERGED_ONLY,
    BOTH,
}

/** STRICT 80/92, BALANCED 74/88 and AGGRESSIVE 66/82 (minimum / strong score); CUSTOM uses the two threshold settings. */
enum class DuplicateSensitivityPreset {
    STRICT,
    BALANCED,
    AGGRESSIVE,
    CUSTOM,
}

enum class ReindexAdoptMode {
    COPY,
    MOVE,
}

enum class DoctorSchedule {
    OFF,
    DAILY,
    WEEKLY,
}

enum class ForkFeaturesAvailableStatus {
    AVAILABLE,
    DISABLED_BY_SETTING,
    DISABLED_BY_STOCK_MODE,
    UNAVAILABLE,
}
