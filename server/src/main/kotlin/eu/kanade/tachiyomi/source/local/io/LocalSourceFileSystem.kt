/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package eu.kanade.tachiyomi.source.local.io

import suwayomi.tachidesk.server.ApplicationDirs
import java.io.File

/** A manga folder and the url the library knows it by: its path below the library root. */
data class LocalMangaDir(
    val url: String,
    val dir: File,
)

class LocalSourceFileSystem(
    private val roots: () -> List<File>,
) {
    constructor(applicationDirs: ApplicationDirs) : this({ listOf(File(applicationDirs.localMangaRoot)) })

    fun getBaseDirectories(): Sequence<File> = roots().asSequence()

    fun getFilesInBaseDirectories(): Sequence<File> =
        getBaseDirectories()
            // Get all the files inside all baseDir
            .flatMap { it.listFiles().orEmpty().toList() }

    /**
     * All manga folders. A top-level folder keeps its plain name as url (as before), a folder found
     * inside a wrapper folder is addressed by its relative path, such as `wrapper/series`.
     */
    fun getMangaDirectories(): Sequence<LocalMangaDir> =
        getBaseDirectories().flatMap { base ->
            LocalLayout.mangaDirectories(base).asSequence().map {
                LocalMangaDir(it.relativeTo(base).invariantSeparatorsPath, it)
            }
        }

    fun getMangaDirectory(name: String): File? =
        getBaseDirectories()
            .mapNotNull { resolveInside(it, name) }
            // Get the first mangaDir or null
            .firstOrNull { it.isDirectory }

    fun getFilesInMangaDirectory(name: String): Sequence<File> =
        getMangaDirectory(name)
            ?.listFiles()
            .orEmpty()
            .asSequence()

    /** A folder directly below a library root, or one that carries its own `contentV2.json`. */
    fun isMangaLevelDirectory(dir: File): Boolean {
        val parent = dir.parentFile?.canonicalFile
        return LocalLayout.hasContentJson(dir) || getBaseDirectories().any { it.canonicalFile == parent }
    }

    /** Resolves [name] below [base], refusing anything that would leave it (`..`). */
    private fun resolveInside(
        base: File,
        name: String,
    ): File? {
        val file = File(base, name)
        val root = base.canonicalFile
        val canonical = file.canonicalFile
        return file.takeIf { canonical != root && canonical.path.startsWith(root.path + File.separator) }
    }
}
