package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.local.LocalSource
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.MangaList.insertOrUpdate
import suwayomi.tachidesk.manga.impl.util.source.GetSource.getSourceOrNull
import suwayomi.tachidesk.manga.model.table.MangaTable

/**
 * "Refresh" of the Local library, in one go:
 *
 *  1. the folders on disk: downloader folders are converted, generated ComicInfo.xml files are rebuilt
 *     from the latest contentV2.json,
 *  2. the folder list is read again, so new folders become manga,
 *  3. for every local manga the details (title, author, genres, cover) and the chapter list are read again.
 */
object LocalLibraryRefresh {
    private val logger = KotlinLogging.logger {}
    private val running = Mutex()

    data class Result(
        val foldersScanned: Int,
        val foldersConverted: Int,
        val comicInfoRebuilt: Int,
        val comicInfoKept: Int,
        val mangaUpdated: Int,
        val chaptersUpdated: Int,
        val failed: Int,
        val failureSamples: List<String>,
    )

    suspend fun refresh(): Result {
        check(running.tryLock()) { "A refresh of the Local library is already running" }
        try {
            val source =
                getSourceOrNull(LocalSource.ID) as? LocalSource
                    ?: error("The Local source is not available")

            val files = source.refreshLibraryFolders()

            // new folders become manga entries
            val listed = source.getPopularManga(1)
            listed.insertOrUpdate(LocalSource.ID)

            val mangaIds =
                transaction {
                    MangaTable
                        .selectAll()
                        .where { MangaTable.sourceReference eq LocalSource.ID }
                        .map { it[MangaTable.id].value }
                }

            var mangaUpdated = 0
            var chaptersUpdated = 0
            var failed = files.failed
            val samples = files.failureSamples.toMutableList()
            for (id in mangaIds) {
                try {
                    // details and chapter list in one go, through the normal update path
                    Manga.updateMangaAndChapters(id)
                    mangaUpdated++
                    chaptersUpdated++
                } catch (e: Exception) {
                    failed++
                    if (samples.size < 5) samples += "manga $id: ${e.message ?: e.javaClass.simpleName}"
                    logger.warn(e) { "Refresh of local manga $id failed" }
                }
            }

            logger.info {
                "Local library refreshed: ${files.folders} folders, ${files.converted} converted, " +
                    "${files.rebuilt} ComicInfo.xml rebuilt, $mangaUpdated manga, $chaptersUpdated chapter lists, $failed failed"
            }

            return Result(
                foldersScanned = files.folders,
                foldersConverted = files.converted,
                comicInfoRebuilt = files.rebuilt,
                comicInfoKept = files.keptHandWritten,
                mangaUpdated = mangaUpdated,
                chaptersUpdated = chaptersUpdated,
                failed = failed,
                failureSamples = samples,
            )
        } finally {
            running.unlock()
        }
    }
}
