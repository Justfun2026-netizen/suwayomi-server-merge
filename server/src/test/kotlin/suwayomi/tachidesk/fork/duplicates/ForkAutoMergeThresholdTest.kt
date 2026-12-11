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
}
