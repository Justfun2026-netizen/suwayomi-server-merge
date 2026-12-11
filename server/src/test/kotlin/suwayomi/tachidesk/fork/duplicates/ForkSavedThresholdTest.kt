package suwayomi.tachidesk.fork.duplicates

import suwayomi.tachidesk.graphql.types.DuplicateSensitivityPreset
import kotlin.test.Test
import kotlin.test.assertEquals

/** The saved settings, not a request argument, decide the minimum and strong score (presets 80/74/66, or the custom thresholds). */
class ForkSavedThresholdTest {
    private fun resolve(
        preset: DuplicateSensitivityPreset,
        min: Int,
        strong: Int,
    ) = DuplicateWeights.resolveThresholds(preset, min, strong)

    @Test
    fun `presets override the saved thresholds`() {
        assertEquals(80 to 92, resolve(DuplicateSensitivityPreset.STRICT, 60, 70))
        assertEquals(74 to 88, resolve(DuplicateSensitivityPreset.BALANCED, 60, 70))
        assertEquals(66 to 82, resolve(DuplicateSensitivityPreset.AGGRESSIVE, 90, 95))
    }

    @Test
    fun `custom uses the saved thresholds and keeps strong at or above the minimum`() {
        assertEquals(70 to 90, resolve(DuplicateSensitivityPreset.CUSTOM, 70, 90))
        assertEquals(90 to 90, resolve(DuplicateSensitivityPreset.CUSTOM, 90, 60))
    }
}
