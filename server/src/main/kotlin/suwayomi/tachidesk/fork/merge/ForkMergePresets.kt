/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.merge

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.global.impl.GlobalMeta
import suwayomi.tachidesk.global.model.table.GlobalMetaTable
import java.util.Locale

/** Presets live in the global meta table under the key the old fork used: `suwayomi.merge.preset.<name>`. */
object ForkMergePresets {
    private const val META_PREFIX = ForkMergePresetFormat.META_PREFIX

    fun save(preset: MergePreset): MergePreset {
        val name = preset.name.trim()
        require(name.isNotEmpty()) { "Preset name cannot be blank" }
        val saved = preset.copy(name = name)
        GlobalMeta.modifyMeta(META_PREFIX + name, ForkMergePresetFormat.encode(saved))
        return saved
    }

    fun delete(name: String): Boolean =
        transaction {
            GlobalMetaTable.deleteWhere { GlobalMetaTable.key eq (META_PREFIX + name) } > 0
        }

    fun list(): List<MergePreset> =
        GlobalMeta
            .getMetaMap()
            .filterKeys { it.startsWith(META_PREFIX) }
            .mapNotNull { (key, value) -> ForkMergePresetFormat.decode(key.removePrefix(META_PREFIX), value) }
            .sortedBy { it.name.lowercase(Locale.getDefault()) }
}
