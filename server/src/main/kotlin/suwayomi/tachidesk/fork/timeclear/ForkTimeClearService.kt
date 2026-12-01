/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.timeclear

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.fork.ForkClock
import suwayomi.tachidesk.fork.ForkFeatureAvailability.Feature
import suwayomi.tachidesk.fork.ForkGate
import suwayomi.tachidesk.fork.database.ForkTimeClearPauseTable
import suwayomi.tachidesk.fork.database.ForkTimeClearRangeTable
import suwayomi.tachidesk.fork.forkRequire
import suwayomi.tachidesk.fork.journal.ForkJournal
import suwayomi.tachidesk.fork.journal.ForkOperation
import suwayomi.tachidesk.fork.require
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.server.database.dbTransaction

/** What can be cleared: the History list (`lastReadAt`) or the Updates list (`fetchedAt`). */
enum class TimeClearKind(
    internal val column: Column<Long>,
) {
    HISTORY(ChapterTable.lastReadAt),
    UPDATES(ChapterTable.fetchedAt),
}

data class TimeClearResult(
    val kind: TimeClearKind,
    val from: Long,
    val to: Long,
    val count: Int,
    val dryRun: Boolean,
    val journalId: Int?,
)

data class TimeClearStatus(
    val kind: TimeClearKind,
    val pausedSince: Long?,
    val lastAutoClearJournalId: Int?,
    val lastAutoClearCount: Int?,
    val lastAutoClearAt: Long?,
)

@Serializable
internal data class TimeClearJournalPayload(
    val kind: String,
    val from: Long,
    val to: Long,
    val count: Int,
)

/**
 * Knows every cleared range, so a write site (backup restore, sync) can drop a timestamp that lies in one.
 * With the feature off it is empty and performs no SQL.
 */
class TimeClearGuard internal constructor(
    private val ranges: Map<TimeClearKind, List<LongRange>>,
) {
    fun history(timestamp: Long): Long = suppress(TimeClearKind.HISTORY, timestamp)

    fun updates(timestamp: Long): Long = suppress(TimeClearKind.UPDATES, timestamp)

    private fun suppress(
        kind: TimeClearKind,
        timestamp: Long,
    ): Long = if (timestamp > 0 && ranges[kind].orEmpty().any { timestamp in it }) 0 else timestamp

    companion object {
        val NONE = TimeClearGuard(emptyMap())
    }
}

/**
 * Clear and pause for History and Updates (F15).
 *
 * "Clear" sets only the list column (`lastReadAt` or `fetchedAt`) to 0 for chapters in a time range and records
 * the range forever, so a later restore or sync cannot bring it back (incognito rule). Reading progress, read
 * flags, bookmarks and the chapters themselves are never touched. "Pause" stores a start time; resume (or the
 * next server start) clears `[pausedSince, now]` and ends the pause in one transaction.
 */
class ForkTimeClearService(
    private val gate: ForkGate = ForkGate.production,
) {
    private val logger = KotlinLogging.logger {}

    fun preview(
        kind: TimeClearKind,
        from: Long,
        to: Long,
    ): TimeClearResult = clear(kind, from, to, dryRun = true)

    /** Anything other than an explicit `dryRun = false` only counts. */
    fun clear(
        kind: TimeClearKind,
        from: Long,
        to: Long,
        dryRun: Boolean = true,
    ): TimeClearResult {
        gate.require(Feature.TIME_CLEAR)
        forkRequire(from >= 0 && to >= 0, "INVALID_RANGE") { "Range bounds must not be negative." }
        forkRequire(from <= to, "INVALID_RANGE") { "The start of the range is after its end." }
        return dbTransaction { clearInTransaction(kind, from, to, dryRun, ForkOperation.TIME_CLEAR) }
    }

    fun pause(kind: TimeClearKind): TimeClearStatus {
        gate.require(Feature.TIME_CLEAR)
        dbTransaction {
            if (pausedSinceInTransaction(kind) == null) {
                ForkTimeClearPauseTable.insert {
                    it[ForkTimeClearPauseTable.kind] = kind.name
                    it[ForkTimeClearPauseTable.pausedSince] = ForkClock.now()
                }
            }
        }
        return status(kind)
    }

    /** Clears the paused period and ends the pause in ONE transaction; on failure the pause stays. */
    fun resume(
        kind: TimeClearKind,
        dryRun: Boolean = true,
    ): TimeClearResult {
        gate.require(Feature.TIME_CLEAR)
        return dbTransaction {
            val since = pausedSinceInTransaction(kind)
            forkRequire(since != null, "NOT_PAUSED") { "${kind.name.lowercase()} is not paused." }
            val now = ForkClock.now()
            val result =
                if (since!! > now) {
                    TimeClearResult(kind, since, since, 0, dryRun, null)
                } else {
                    clearInTransaction(kind, since, now, dryRun, ForkOperation.TIME_CLEAR)
                }
            if (!dryRun) ForkTimeClearPauseTable.deleteWhere { ForkTimeClearPauseTable.kind eq kind.name }
            result
        }
    }

    fun status(kind: TimeClearKind): TimeClearStatus {
        gate.require(Feature.TIME_CLEAR)
        return dbTransaction {
            val lastAuto =
                ForkJournal
                    .recent(200)
                    .asSequence()
                    .filter { it.operation == ForkOperation.TIME_CLEAR_AUTO }
                    .mapNotNull { entry ->
                        val payload =
                            runCatching {
                                ForkJournal.json.decodeFromString(TimeClearJournalPayload.serializer(), entry.payload.orEmpty())
                            }.getOrNull()
                        if (payload?.kind == kind.name) entry to payload else null
                    }.firstOrNull()
            TimeClearStatus(
                kind = kind,
                pausedSince = pausedSinceInTransaction(kind),
                lastAutoClearJournalId = lastAuto?.first?.id,
                lastAutoClearCount = lastAuto?.second?.count,
                lastAutoClearAt = lastAuto?.first?.createdAt,
            )
        }
    }

    /**
     * Runs once after startup (fork migrations done). Only when the feature is on: for every paused kind the paused
     * period is cleared and the pause ends. A clear that fails leaves the pause set (retried next start); this
     * function never throws, so startup cannot fail because of it.
     */
    fun autoClearOnStartup(): List<TimeClearResult> {
        if (!gate.isEnabled(Feature.TIME_CLEAR)) return emptyList()
        return TimeClearKind.entries.mapNotNull { kind ->
            runCatching { autoClear(kind) }
                .onFailure { logger.error(it) { "Auto-clear of paused ${kind.name.lowercase()} failed; it stays paused" } }
                .getOrNull()
        }
    }

    private fun autoClear(kind: TimeClearKind): TimeClearResult? =
        dbTransaction {
            val since = pausedSinceInTransaction(kind) ?: return@dbTransaction null
            val now = ForkClock.now()
            if (since > now) {
                logger.warn { "Paused ${kind.name.lowercase()} start is in the future (clock change); nothing deleted, pause ended" }
                ForkTimeClearPauseTable.deleteWhere { ForkTimeClearPauseTable.kind eq kind.name }
                return@dbTransaction null
            }
            val result = clearInTransaction(kind, since, now, dryRun = false, ForkOperation.TIME_CLEAR_AUTO)
            ForkTimeClearPauseTable.deleteWhere { ForkTimeClearPauseTable.kind eq kind.name }
            logger.info { "Auto-cleared ${result.count} paused ${kind.name.lowercase()} entries on startup" }
            result
        }

    /** Loaded once per restore or sync batch. Off means stock: no SQL and nothing is dropped. */
    fun guard(): TimeClearGuard {
        if (!gate.isEnabled(Feature.TIME_CLEAR)) return TimeClearGuard.NONE
        return dbTransaction {
            val rows = ForkTimeClearRangeTable.selectAll().toList()
            TimeClearGuard(
                TimeClearKind.entries.associateWith { kind ->
                    rows
                        .filter { it[ForkTimeClearRangeTable.kind] == kind.name }
                        .map { it[ForkTimeClearRangeTable.fromAt]..it[ForkTimeClearRangeTable.toAt] }
                },
            )
        }
    }

    private fun pausedSinceInTransaction(kind: TimeClearKind): Long? =
        ForkTimeClearPauseTable
            .selectAll()
            .where { ForkTimeClearPauseTable.kind eq kind.name }
            .firstOrNull()
            ?.get(ForkTimeClearPauseTable.pausedSince)

    private fun clearInTransaction(
        kind: TimeClearKind,
        from: Long,
        to: Long,
        dryRun: Boolean,
        operation: ForkOperation,
    ): TimeClearResult {
        val now = ForkClock.now()
        // Never clear (or record) the future, and never touch the 0 = "no entry" value.
        val start = maxOf(from, 1L)
        val end = minOf(to, now)
        if (start > end) return TimeClearResult(kind, start, end, 0, dryRun, null)

        val count = countInRange(kind, start, end)
        if (dryRun) return TimeClearResult(kind, start, end, count, true, null)

        ChapterTable.update({ (kind.column greaterEq start) and (kind.column lessEq end) }) { it[kind.column] = 0L }
        recordRange(kind, start, end, now)
        val journalId =
            ForkJournal.record(
                operation,
                ForkJournal.json.encodeToString(
                    TimeClearJournalPayload.serializer(),
                    TimeClearJournalPayload(kind.name, start, end, count),
                ),
                reversible = false,
            )
        return TimeClearResult(kind, start, end, count, false, journalId)
    }

    /** What the user sees: History counts every chapter with an entry; Updates counts library chapters. */
    private fun countInRange(
        kind: TimeClearKind,
        start: Long,
        end: Long,
    ): Int {
        val inRange = (kind.column greaterEq start) and (kind.column lessEq end)
        val query =
            when (kind) {
                TimeClearKind.HISTORY -> ChapterTable.selectAll().where { inRange }
                TimeClearKind.UPDATES ->
                    ChapterTable
                        .join(MangaTable, JoinType.INNER, ChapterTable.manga, MangaTable.id)
                        .selectAll()
                        .where { inRange and (MangaTable.inLibrary eq true) }
            }
        return query.count().toInt()
    }

    /** Stores the range, merging every stored range of this kind that overlaps or touches it. */
    private fun recordRange(
        kind: TimeClearKind,
        start: Long,
        end: Long,
        now: Long,
    ) {
        val touching =
            ForkTimeClearRangeTable
                .selectAll()
                .where { ForkTimeClearRangeTable.kind eq kind.name }
                .filter { it[ForkTimeClearRangeTable.fromAt] <= end + 1 && it[ForkTimeClearRangeTable.toAt] >= start - 1 }
        val mergedFrom = minOf(start, touching.minOfOrNull { it[ForkTimeClearRangeTable.fromAt] } ?: start)
        val mergedTo = maxOf(end, touching.maxOfOrNull { it[ForkTimeClearRangeTable.toAt] } ?: end)
        val ids = touching.map { it[ForkTimeClearRangeTable.id].value }
        if (ids.isNotEmpty()) ForkTimeClearRangeTable.deleteWhere { ForkTimeClearRangeTable.id inList ids }
        ForkTimeClearRangeTable.insert {
            it[ForkTimeClearRangeTable.kind] = kind.name
            it[ForkTimeClearRangeTable.fromAt] = mergedFrom
            it[ForkTimeClearRangeTable.toAt] = mergedTo
            it[ForkTimeClearRangeTable.createdAt] = now
        }
    }

    companion object {
        val default: ForkTimeClearService by lazy { ForkTimeClearService() }
    }
}
