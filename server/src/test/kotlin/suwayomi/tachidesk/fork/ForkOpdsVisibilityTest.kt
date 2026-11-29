/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork

import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import suwayomi.tachidesk.fork.lifecycle.ForkLifecycleStore
import suwayomi.tachidesk.fork.lifecycle.ForkVisibility
import suwayomi.tachidesk.fork.lifecycle.LifecycleState
import suwayomi.tachidesk.fork.merge.ForkMergedSource
import suwayomi.tachidesk.graphql.types.MergeOpdsVisibility
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ForkOpdsVisibilityTest : ApplicationTest() {
    private val previousGate = ForkVisibility.gate

    @AfterEach
    fun tearDown() {
        ForkVisibility.gate = previousGate
        ForkTestFixtures.reset()
    }

    @Test
    fun `merge off preserves stock OPDS predicate and source join`() {
        ForkVisibility.gate = ForkGate.allOff
        val base = MangaTable.inLibrary eq true

        transaction {
            val before = statementCount
            assertEquals(base, ForkVisibility.opds(base, MergeOpdsVisibility.MERGED_ONLY))
            assertEquals(JoinType.INNER, ForkVisibility.opdsSourceJoinType())
            assertEquals(before, statementCount)
        }
    }

    @Test
    fun `merged-only hides merge sources while both mode includes them`() {
        ForkVisibility.gate = ForkGate.allOn
        val active = ForkTestFixtures.manga("active")
        val hiddenSource = ForkTestFixtures.manga("hidden", source = 1L)
        val softRemoved = ForkTestFixtures.manga("removed")
        val virtualMerged = ForkTestFixtures.manga("merged", source = ForkMergedSource.ID)
        ForkLifecycleStore.set(hiddenSource, LifecycleState.HIDDEN_BY_MERGE, "merged", null)
        ForkLifecycleStore.set(softRemoved, LifecycleState.SOFT_REMOVED, "trash", null)

        val mergedOnly = visibleMangaIds(MergeOpdsVisibility.MERGED_ONLY)
        assertEquals(setOf(active, virtualMerged), mergedOnly)
        assertEquals(JoinType.LEFT, ForkVisibility.opdsSourceJoinType())

        val both = visibleMangaIds(MergeOpdsVisibility.BOTH)
        assertEquals(setOf(active, hiddenSource, virtualMerged), both)
    }

    private fun visibleMangaIds(visibility: MergeOpdsVisibility): Set<Int> =
        transaction {
            MangaTable
                .select(MangaTable.id)
                .where { ForkVisibility.opds(MangaTable.inLibrary eq true, visibility) }
                .map { it[MangaTable.id].value }
                .toSet()
        }
}
