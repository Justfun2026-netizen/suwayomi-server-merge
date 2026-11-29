/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.fork.database

import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

interface ForkMigration {
    val version: Int
    val name: String

    fun apply(transaction: JdbcTransaction)
}
