#!/usr/bin/env bash
# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

set -euo pipefail

INSTALL_DIR="$(cd -- "$(dirname -- "$0")" && pwd)"
DATA_DIR="${XDG_DATA_HOME:-${HOME}/.local/share}/suwayomi-merge"
mkdir -p "$DATA_DIR" "$DATA_DIR/tmp" "$DATA_DIR/home"
export HOME="$DATA_DIR/home"
export XDG_CONFIG_HOME="$DATA_DIR/config"
export XDG_CACHE_HOME="$DATA_DIR/cache"
export XDG_STATE_HOME="$DATA_DIR/state"
export TMPDIR="$DATA_DIR/tmp"

# Keep the bundled UI in the package-owned data subdirectory. Refresh it when
# the package changes, while leaving the database and the rest of user data.
WEBUI_SHA="$(cat "$INSTALL_DIR/webui.sha256")"
if [[ ! -f "$DATA_DIR/.bundled-webui.sha256" ]] || [[ "$(cat "$DATA_DIR/.bundled-webui.sha256")" != "$WEBUI_SHA" ]]; then
    rm -rf "$DATA_DIR/webUI"
    cp -a "$INSTALL_DIR/webui" "$DATA_DIR/webUI"
    printf '%s\n' "$WEBUI_SHA" > "$DATA_DIR/.bundled-webui.sha256"
fi

if [[ ! -f "$DATA_DIR/server.conf" ]]; then
    cat > "$DATA_DIR/server.conf" <<'EOF'
server {
  ip = "127.0.0.1"
  port = 4567
  webUIFlavor = CUSTOM
  initialOpenInBrowserEnabled = false
  forkStockMode = true
  mergeEnabled = false
  duplicatesEnabled = false
  reindexEnabled = false
  doctorEnabled = false
  syncYomiEnabled = false
  updateMangas = false
  autoDownloadNewChapters = false
  koreaderSyncStrategyForward = DISABLED
  koreaderSyncStrategyBackward = DISABLED
}
EOF
fi

mkdir -p "$DATA_DIR/logs"
cd "$DATA_DIR"
nohup "$INSTALL_DIR/runtime/bin/java" \
  "-Dsuwayomi.tachidesk.config.server.rootDir=$DATA_DIR" \
  "-Djava.io.tmpdir=$DATA_DIR/tmp" \
  "-Duser.home=$DATA_DIR/home" \
  "-Djava.util.prefs.userRoot=$DATA_DIR/java-prefs/user" \
  "-Djava.util.prefs.systemRoot=$DATA_DIR/java-prefs/system" \
  -Djava.util.prefs.PreferencesFactory=java.util.prefs.FileSystemPreferencesFactory \
  -XX:-UsePerfData \
  -jar "$INSTALL_DIR/server.jar" > "$DATA_DIR/logs/server.log" 2>&1 &
SERVER_PID=$!
printf '%s\n' "$SERVER_PID" > "$DATA_DIR/server.pid"

for _ in $(seq 1 60); do
    if curl --fail --silent http://127.0.0.1:4567/ >/dev/null; then
        if [[ "${SUWAYOMI_NO_BROWSER:-0}" != 1 ]]; then
            xdg-open http://127.0.0.1:4567/ >/dev/null 2>&1 || true
        fi
        exit 0
    fi
    if ! kill -0 "$SERVER_PID" 2>/dev/null; then
        cat "$DATA_DIR/logs/server.log"
        exit 1
    fi
    sleep 1
done
echo "Server did not become ready; log: $DATA_DIR/logs/server.log" >&2
exit 1
