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
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Turns a downloader folder that holds its pages directly into the standard local layout:
 *
 * ```
 * artist - Series/                         artist - Series/
 *   00001.jpg ...                            cover.jpg            (was thumb.jpg)
 *   thumb.jpg                      ->        Chapter 1/
 *   contentV2.json                             00001.jpg ...
 *                                              ComicInfo.xml      (made from the json)
 *                                              .contentV2.json    (the original, hidden)
 * ```
 *
 * The original json is hidden on purpose: a visible `contentV2.json` inside every chapter folder
 * would make the library take each chapter folder for a manga of its own.
 *
 * It only touches folders that carry a recognised `contentV2.json`, never moves anything outside
 * the folder, stages the pages in a hidden folder first and puts everything back if a step fails.
 * Putting an [OPT_OUT_FILE] into a folder, or into the library root, switches it off.
 */
object LocalFolderConverter {
    const val OPT_OUT_FILE = ".noconvert"
    const val ORIGINAL_JSON = ".contentV2.json"
    private const val STAGING_PREFIX = ".converting-"

    private val lock = Any()

    /**
     * Converts [mangaDir] if it qualifies and returns the new chapter folder, or null when nothing
     * was (or could be) converted. [libraryRoots] are only looked at for the opt-out file.
     * Safe to call again and again: after a conversion the folder no longer qualifies.
     */
    fun convert(
        mangaDir: File,
        libraryRoots: List<File>,
    ): File? =
        synchronized(lock) {
            try {
                convertLocked(mangaDir, libraryRoots)
            } catch (_: Exception) {
                // read-only library, locked file, ...: the folder is left readable as it was
                null
            }
        }

    /** True when a `.noconvert` file in the folder or in a library root asks to leave it alone. */
    fun isOptedOut(
        mangaDir: File,
        libraryRoots: List<File>,
    ): Boolean = File(mangaDir, OPT_OUT_FILE).exists() || libraryRoots.any { File(it, OPT_OUT_FILE).exists() }

    private fun convertLocked(
        mangaDir: File,
        libraryRoots: List<File>,
    ): File? {
        if (!mangaDir.isDirectory) return null
        if (isOptedOut(mangaDir, libraryRoots)) return null

        recoverInterrupted(mangaDir)

        if (!LocalLayout.hasContentJson(mangaDir) || !LocalLayout.isFlatManga(mangaDir)) return null
        val content = ContentJsonConverter.readFrom(mangaDir) ?: return null

        val chapterName = chapterFolderName(content)
        val target = File(mangaDir, chapterName)
        if (target.exists()) return null

        val staging = File(mangaDir, STAGING_PREFIX + chapterName)
        val moved = mutableListOf<Pair<File, File>>() // from -> to, to undo
        try {
            staging.mkdir()

            fun move(
                from: File,
                to: File,
            ) {
                moveFile(from, to)
                moved += from to to
            }

            LocalLayout.flatImages(mangaDir).forEach { move(it, File(staging, it.name)) }

            File(staging, COMIC_INFO_FILE).writeText(ContentJsonConverter.toComicInfoXml(content), Charsets.UTF_8)

            // the original json is kept, hidden, as the record of this chapter
            move(File(mangaDir, ContentJsonConverter.FILE_NAME), File(staging, ORIGINAL_JSON))

            if (!Files.isDirectory(target.toPath())) moveFile(staging, target)
        } catch (e: Exception) {
            moved.asReversed().forEach { (from, to) -> runCatching { moveFile(to, from) } }
            runCatching { File(staging, COMIC_INFO_FILE).delete() }
            runCatching { staging.delete() }
            throw e
        }

        // the cover is not a page: it becomes the series cover, when there is none yet
        runCatching {
            val hasCover = mangaDir.listFiles().orEmpty().any { it.isFile && it.nameWithoutExtension.equals("cover", true) }
            if (!hasCover) {
                mangaDir
                    .listFiles()
                    .orEmpty()
                    .firstOrNull { LocalLayout.isImage(it) && it.nameWithoutExtension.equals("thumb", true) }
                    ?.let { moveFile(it, File(mangaDir, "cover." + it.extension.lowercase())) }
            }
        }
        return target
    }

    /** A crash can leave pages in a staging folder: put them back so the next run starts clean. */
    private fun recoverInterrupted(mangaDir: File) {
        mangaDir
            .listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.name.startsWith(STAGING_PREFIX) }
            .forEach { staging ->
                staging.listFiles().orEmpty().forEach { file ->
                    val back = restoreTarget(mangaDir, file)
                    if (back == null) {
                        file.delete()
                    } else if (!back.exists()) {
                        moveFile(file, back)
                    }
                }
                staging.delete()
            }
    }

    // where a file of an interrupted conversion goes back to; null for the generated ComicInfo.xml (rebuilt by the next run)
    private fun restoreTarget(
        mangaDir: File,
        file: File,
    ): File? =
        when (file.name) {
            ORIGINAL_JSON -> File(mangaDir, ContentJsonConverter.FILE_NAME)
            COMIC_INFO_FILE -> null
            else -> File(mangaDir, file.name)
        }

    /** "Chapter 1" from the json; falls back to "Chapter 1" and never contains path characters. */
    fun chapterFolderName(content: ContentJsonConverter.Content): String {
        val raw = content.chapterLabel ?: content.chapterNumber?.let { "Chapter $it" } ?: "Chapter 1"
        val clean =
            raw
                .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_")
                .trim()
                .trimEnd('.', ' ')
                .removePrefix(".")
        return clean.ifBlank { "Chapter 1" }
    }

    private fun moveFile(
        from: File,
        to: File,
    ) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath())
        }
    }
}
