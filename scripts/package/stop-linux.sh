#!/usr/bin/env bash
# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

set -euo pipefail
DATA_DIR="${XDG_DATA_HOME:-${HOME}/.local/share}/suwayomi-merge"
if [[ -f "$DATA_DIR/server.pid" ]]; then
    pid="$(cat "$DATA_DIR/server.pid")"
    kill "$pid" 2>/dev/null || true
    for _ in $(seq 1 30); do
        kill -0 "$pid" 2>/dev/null || break
        sleep 1
    done
    if kill -0 "$pid" 2>/dev/null; then
        kill -KILL "$pid" 2>/dev/null || true
    fi
    rm -f "$DATA_DIR/server.pid"
fi
