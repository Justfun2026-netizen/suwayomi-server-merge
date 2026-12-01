/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork

import suwayomi.tachidesk.graphql.types.ForkFeaturesAvailableStatus
import suwayomi.tachidesk.server.serverConfig

object ForkFeatureAvailability {
    enum class Feature {
        MERGE,
        DUPLICATES,
        REINDEX,
        DOCTOR,
        TIME_CLEAR,
    }

    enum class Status {
        AVAILABLE,
        UNAVAILABLE,
    }

    internal data class Switches(
        val stockMode: Boolean,
        val mergeEnabled: Boolean,
        val duplicatesEnabled: Boolean,
        val reindexEnabled: Boolean,
        val doctorEnabled: Boolean,
        val timeClearEnabled: Boolean = false,
    )

    @Volatile
    private var currentStatus = Status.AVAILABLE

    fun status(): Status = currentStatus

    fun graphqlStatus(): ForkFeaturesAvailableStatus {
        val switches =
            Switches(
                stockMode = serverConfig.forkStockMode.value,
                mergeEnabled = serverConfig.mergeEnabled.value,
                duplicatesEnabled = serverConfig.duplicatesEnabled.value,
                reindexEnabled = serverConfig.reindexEnabled.value,
                doctorEnabled = serverConfig.doctorEnabled.value,
                timeClearEnabled = serverConfig.timeClearEnabled.value,
            )
        return graphqlStatus(currentStatus, switches)
    }

    internal fun graphqlStatus(
        migrationStatus: Status,
        switches: Switches,
    ): ForkFeaturesAvailableStatus {
        if (migrationStatus == Status.UNAVAILABLE) return ForkFeaturesAvailableStatus.UNAVAILABLE
        if (switches.stockMode) return ForkFeaturesAvailableStatus.DISABLED_BY_STOCK_MODE

        val anyFeatureEnabled =
            switches.mergeEnabled || switches.duplicatesEnabled || switches.reindexEnabled || switches.doctorEnabled ||
                switches.timeClearEnabled

        return if (anyFeatureEnabled) ForkFeaturesAvailableStatus.AVAILABLE else ForkFeaturesAvailableStatus.DISABLED_BY_SETTING
    }

    fun isEnabled(feature: Feature): Boolean {
        val switches =
            Switches(
                stockMode = serverConfig.forkStockMode.value,
                mergeEnabled = serverConfig.mergeEnabled.value,
                duplicatesEnabled = serverConfig.duplicatesEnabled.value,
                reindexEnabled = serverConfig.reindexEnabled.value,
                doctorEnabled = serverConfig.doctorEnabled.value,
                timeClearEnabled = serverConfig.timeClearEnabled.value,
            )
        return isEnabled(feature, currentStatus, switches)
    }

    internal fun isEnabled(
        feature: Feature,
        status: Status,
        switches: Switches,
    ): Boolean {
        if (status != Status.AVAILABLE || switches.stockMode) {
            return false
        }

        return when (feature) {
            Feature.MERGE -> switches.mergeEnabled
            Feature.DUPLICATES -> switches.duplicatesEnabled
            Feature.REINDEX -> switches.reindexEnabled
            Feature.DOCTOR -> switches.doctorEnabled
            Feature.TIME_CLEAR -> switches.timeClearEnabled
        }
    }

    fun markUnavailable() {
        currentStatus = Status.UNAVAILABLE
    }

    fun markAvailable() {
        currentStatus = Status.AVAILABLE
    }
}
