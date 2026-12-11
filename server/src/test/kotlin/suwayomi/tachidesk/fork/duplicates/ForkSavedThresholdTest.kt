package suwayomi.tachidesk.fork.duplicates

import suwayomi.tachidesk.graphql.types.DuplicateSensitivityPreset
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The saved settings, not a request argument, decide the minimum and strong score (presets 80/74/66, or the custom thresholds). */
class ForkSavedThresholdTest : ApplicationTest() {
    private fun withSettings(
        preset: DuplicateSensitivityPreset,
        min: Int,
        strong: Int,
        check: (DuplicateWeights) -> Unit,
    ) {
        val oldPreset = serverConfig.duplicatesSensitivityPreset.value
        val oldMin = serverConfig.duplicatesMinThreshold.value
        val oldStrong = serverConfig.duplicatesStrongThreshold.value
        try {
            serverConfig.duplicatesSensitivityPreset.value = preset
            serverConfig.duplicatesMinThreshold.value = min
            serverConfig.duplicatesStrongThreshold.value = strong
            check(DuplicateWeights.fromConfig())
        } finally {
            serverConfig.duplicatesSensitivityPreset.value = oldPreset
            serverConfig.duplicatesMinThreshold.value = oldMin
            serverConfig.duplicatesStrongThreshold.value = oldStrong
        }
    }

    @Test
    fun `presets override the saved thresholds`() {
        withSettings(DuplicateSensitivityPreset.STRICT, 60, 70) { assertEquals(80 to 92, it.minThreshold to it.strongThreshold) }
        withSettings(DuplicateSensitivityPreset.BALANCED, 60, 70) { assertEquals(74 to 88, it.minThreshold to it.strongThreshold) }
        withSettings(DuplicateSensitivityPreset.AGGRESSIVE, 90, 95) { assertEquals(66 to 82, it.minThreshold to it.strongThreshold) }
    }

    @Test
    fun `custom uses the saved thresholds and keeps strong at or above the minimum`() {
        withSettings(DuplicateSensitivityPreset.CUSTOM, 70, 90) { assertEquals(70 to 90, it.minThreshold to it.strongThreshold) }
        withSettings(DuplicateSensitivityPreset.CUSTOM, 90, 60) { assertEquals(90 to 90, it.minThreshold to it.strongThreshold) }
    }
}
