package suwayomi.tachidesk.fork.duplicates

import suwayomi.tachidesk.graphql.mutations.ForkMaintenanceQuery
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.full.valueParameters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guards for the old "minScore became a required Int!" bug (D-11): the minimum score is a setting (presets 80/74/66, or the custom
 * threshold), never a required argument, so a client that sends nothing must still be accepted and must get the saved setting.
 */
class ForkAutoMergeThresholdTest {
    @Test
    fun `every argument of the duplicate queries is optional`() {
        val queries = ForkMaintenanceQuery::class.declaredMemberFunctions.filter { it.name in setOf("autoMergePlan", "mergeSuggestions") }
        assertEquals(2, queries.size)
        for (query in queries) {
            for (parameter in query.valueParameters) {
                assertTrue(parameter.type.isMarkedNullable, "${query.name}(${parameter.name}) must be nullable so clients can omit it")
            }
        }
    }

    private fun subject(
        id: Int,
        title: String,
        source: Long,
    ) = DuplicateSubject(
        mangaId = id,
        title = title,
        author = "Siu",
        artist = null,
        url = "/m/$id",
        chapterNumbers = (1 until 21).map { it.toFloat() }.toSet(),
        trackerKeys = emptySet(),
        sourceId = source,
    )

    @Test
    fun `the saved minimum score decides which pairs are grouped`() {
        val subjects = listOf(subject(1, "The Beginning After The End", 1), subject(2, "The Beginning After The End", 2))
        val grouped = ForkAutoMergePlanner.plan(subjects, emptySet(), DuplicateWeights(minThreshold = 74))
        assertEquals(1, grouped.groups.size)
        val none = ForkAutoMergePlanner.plan(subjects, emptySet(), DuplicateWeights(minThreshold = 101, strongThreshold = 101))
        assertTrue(none.groups.isEmpty())
    }
}
