/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

package suwayomi.tachidesk.graphql.subscriptions

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import suwayomi.tachidesk.fork.merge.ForkMergeProgress
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.MergeProgressStage
import suwayomi.tachidesk.graphql.types.MergeProgressType

class ForkSubscription {
    data class MergeProgressInput(
        val maxUpdates: Int? = null,
    )

    /** Stages of the merges being created; the first message tells the client that it is connected. */
    @RequireAuth
    fun mergeProgress(input: MergeProgressInput): Flow<MergeProgressType> =
        ForkMergeProgress.events.onStart {
            emit(
                MergeProgressType(
                    stage = MergeProgressStage.VALIDATING,
                    message = "Waiting for merge progress",
                    done = 0,
                    total = input.maxUpdates ?: 0,
                    mergedMangaId = null,
                ),
            )
        }
}
