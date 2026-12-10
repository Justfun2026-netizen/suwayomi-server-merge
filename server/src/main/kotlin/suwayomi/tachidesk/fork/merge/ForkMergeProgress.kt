/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

package suwayomi.tachidesk.fork.merge

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import suwayomi.tachidesk.graphql.types.MergeProgressStage
import suwayomi.tachidesk.graphql.types.MergeProgressType

/** Progress of a merge being created, for the `mergeProgress` subscription (the old fork's progress overlay). */
object ForkMergeProgress {
    private val flow = MutableSharedFlow<MergeProgressType>(extraBufferCapacity = 64)
    val events: SharedFlow<MergeProgressType> = flow.asSharedFlow()

    fun emit(
        stage: MergeProgressStage,
        message: String?,
        done: Int,
        total: Int,
        mergedMangaId: Int? = null,
    ) {
        flow.tryEmit(MergeProgressType(stage, message, done, total, mergedMangaId))
    }
}
