/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.graphql.mutations

import suwayomi.tachidesk.fork.timeclear.ForkTimeClearService
import suwayomi.tachidesk.fork.timeclear.TimeClearKind
import suwayomi.tachidesk.fork.timeclear.TimeClearResult
import suwayomi.tachidesk.fork.timeclear.TimeClearStatus
import suwayomi.tachidesk.graphql.directives.RequireAuth

/** Which list a clear or pause applies to. */
enum class ForkTimeClearKind {
    HISTORY,
    UPDATES,
}

data class ForkTimeClearResultType(
    val kind: ForkTimeClearKind,
    /** First second (epoch seconds) that was or would be cleared. */
    val from: Long,
    val to: Long,
    val count: Int,
    val dryRun: Boolean,
    val journalId: Int?,
)

data class ForkTimeClearStatusType(
    val kind: ForkTimeClearKind,
    /** Epoch seconds; null when not paused. */
    val pausedSince: Long?,
    val lastAutoClearJournalId: Int?,
    val lastAutoClearCount: Int?,
    val lastAutoClearAt: Long?,
)

internal fun ForkTimeClearKind.toDomain() = TimeClearKind.valueOf(name)

internal fun TimeClearKind.toType() = ForkTimeClearKind.valueOf(name)

internal fun TimeClearResult.toType() = ForkTimeClearResultType(kind.toType(), from, to, count, dryRun, journalId)

internal fun TimeClearStatus.toType() =
    ForkTimeClearStatusType(kind.toType(), pausedSince, lastAutoClearJournalId, lastAutoClearCount, lastAutoClearAt)

class ForkTimeClearQuery {
    @RequireAuth
    fun timeClearStatus(kind: ForkTimeClearKind): ForkTimeClearStatusType = ForkTimeClearService.default.status(kind.toDomain()).toType()
}

class ForkTimeClearMutation {
    data class ClearTimeRangeInput(
        val clientMutationId: String? = null,
        val kind: ForkTimeClearKind,
        /** Epoch seconds, inclusive. */
        val from: Long,
        val to: Long,
        /** Anything other than an explicit `false` only counts the entries. */
        val dryRun: Boolean? = null,
    )

    data class ClearTimeRangePayload(
        val clientMutationId: String?,
        val result: ForkTimeClearResultType,
    )

    @RequireAuth
    fun clearTimeRange(input: ClearTimeRangeInput): ClearTimeRangePayload =
        ClearTimeRangePayload(
            input.clientMutationId,
            ForkTimeClearService.default
                .clear(input.kind.toDomain(), input.from, input.to, dryRun = input.dryRun != false)
                .toType(),
        )

    data class PauseTimeClearInput(
        val clientMutationId: String? = null,
        val kind: ForkTimeClearKind,
    )

    data class PauseTimeClearPayload(
        val clientMutationId: String?,
        val status: ForkTimeClearStatusType,
    )

    @RequireAuth
    fun pauseTimeClear(input: PauseTimeClearInput): PauseTimeClearPayload =
        PauseTimeClearPayload(input.clientMutationId, ForkTimeClearService.default.pause(input.kind.toDomain()).toType())

    data class ResumeTimeClearInput(
        val clientMutationId: String? = null,
        val kind: ForkTimeClearKind,
        /** Anything other than an explicit `false` only counts what resuming would delete. */
        val dryRun: Boolean? = null,
    )

    data class ResumeTimeClearPayload(
        val clientMutationId: String?,
        val result: ForkTimeClearResultType,
        val status: ForkTimeClearStatusType,
    )

    @RequireAuth
    fun resumeTimeClear(input: ResumeTimeClearInput): ResumeTimeClearPayload {
        val kind = input.kind.toDomain()
        val result = ForkTimeClearService.default.resume(kind, dryRun = input.dryRun != false)
        return ResumeTimeClearPayload(input.clientMutationId, result.toType(), ForkTimeClearService.default.status(kind).toType())
    }
}
