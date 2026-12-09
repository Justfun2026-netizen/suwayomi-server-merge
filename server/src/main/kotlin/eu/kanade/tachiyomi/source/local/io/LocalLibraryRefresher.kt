/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package eu.kanade.tachiyomi.source.local.io

import eu.kanade.tachiyomi.source.local.metadata.COMIC_INFO_FILE
import eu.kanade.tachiyomi.source.local.metadata.ContentJsonConverter
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The file side of "Refresh" in the Local library: for every manga folder
 *
 *  1. a downloader folder (loose pages + `contentV2.json`) is converted to `Chapter N/` (see [LocalFolderConverter]),
 *  2. `ComicInfo.xml` is rebuilt from the latest `contentV2.json`, at the series level (json next to the
 *     chapter folders, or the json of the first chapter) and in every chapter folder that has its own json.
 *
 * A `ComicInfo.xml` is only replaced when this converter wrote it (see [ContentJsonConverter.isGenerated]);
 * one that someone wrote by hand is kept and counted. Folders with a `.noconvert` file are skipped completely.
 * Files whose content would not change are not touched.
 */
object LocalLibraryRefresher {
    data class Result(
        val folders: Int = 0,
        val converted: Int = 0,
        val rebuilt: Int = 0,
        val keptHandWritten: Int = 0,
        val failed: Int = 0,
        val failureSamples: List<String> = emptyList(),
    ) {
        operator fun plus(other: Result) =
            Result(
                folders + other.folders,
                converted + other.converted,
                rebuilt + other.rebuilt,
                keptHandWritten + other.keptHandWritten,
                failed + other.failed,
                (failureSamples + other.failureSamples).take(MAX_SAMPLES),
            )
    }

    private const val MAX_SAMPLES = 5

    private enum class Write { REBUILT, UNCHANGED, KEPT }

    fun refresh(
        mangaDirs: List<File>,
        libraryRoots: List<File>,
    ): Result =
        mangaDirs.fold(Result()) { total, dir ->
            total +
                try {
                    refreshFolder(dir, libraryRoots)
                } catch (e: Exception) {
                    Result(folders = 1, failed = 1, failureSamples = listOf("${dir.name}: ${e.message ?: e.javaClass.simpleName}"))
                }
        }

    fun refreshFolder(
        dir: File,
        libraryRoots: List<File>,
    ): Result {
        if (!dir.isDirectory || LocalFolderConverter.isOptedOut(dir, libraryRoots)) return Result()

        val converted = if (LocalFolderConverter.convert(dir, libraryRoots) != null) 1 else 0

        // a refresh looks again: a ".noxml" marker ("no ComicInfo.xml found, do not look again") is stale by now
        File(dir, ".noxml").delete()

        var rebuilt = 0
        var kept = 0
        var failed = 0
        val samples = mutableListOf<String>()

        fun count(write: () -> Write?) {
            try {
                when (write()) {
                    Write.REBUILT -> rebuilt++
                    Write.KEPT -> kept++
                    else -> Unit
                }
            } catch (e: Exception) {
                failed++
                samples += "${dir.name}: ${e.message ?: e.javaClass.simpleName}"
            }
        }

        val chapterDirs =
            dir
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory && !it.name.startsWith('.') }
                .sortedWith { a, b -> a.name.compareToCaseInsensitiveNaturalOrder(b.name) }

        // every chapter folder with its own json gets its own ComicInfo.xml
        val chapterJsons = chapterDirs.associateWith { jsonOf(it) }
        chapterJsons.forEach { (chapterDir, json) ->
            if (json != null) count { writeComicInfo(chapterDir, json) }
        }

        // the series: the json next to the chapter folders, else the first chapter's
        val seriesJson = jsonOf(dir)?.takeIf { it.visible } ?: chapterJsons.values.firstNotNullOfOrNull { it }
        if (seriesJson != null) count { writeComicInfo(dir, seriesJson) }

        return Result(
            folders = 1,
            converted = converted,
            rebuilt = rebuilt,
            keptHandWritten = kept,
            failed = failed,
            failureSamples = samples,
        )
    }

    private class Json(
        val content: ContentJsonConverter.Content,
        val visible: Boolean,
    )

    /** `contentV2.json` of a folder, or the hidden copy a conversion keeps (`.contentV2.json`). */
    private fun jsonOf(dir: File): Json? =
        ContentJsonConverter.readFile(File(dir, ContentJsonConverter.FILE_NAME))?.let { Json(it, true) }
            ?: ContentJsonConverter.readFile(File(dir, LocalFolderConverter.ORIGINAL_JSON))?.let { Json(it, false) }

    private fun writeComicInfo(
        dir: File,
        json: Json,
    ): Write {
        val xml = ContentJsonConverter.toComicInfoXml(json.content)
        val target = File(dir, COMIC_INFO_FILE)
        if (target.exists()) {
            val current = target.readText(Charsets.UTF_8)
            if (!ContentJsonConverter.isGenerated(current)) return Write.KEPT
            if (current == xml) return Write.UNCHANGED
        }
        // write next to it first, then swap, so a crash never leaves a half-written ComicInfo.xml
        val temp = File(dir, ".$COMIC_INFO_FILE.tmp")
        try {
            temp.writeText(xml, Charsets.UTF_8)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        return Write.REBUILT
    }
}
