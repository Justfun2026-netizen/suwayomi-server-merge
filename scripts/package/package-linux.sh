#!/usr/bin/env bash
# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

set -euo pipefail

if [[ $# -ne 6 ]]; then
    echo "usage: package-linux.sh <server.jar> <webui-dist> <runtime-image> <package-info> <version> <output-dir>" >&2
    exit 2
fi
JAR="$1"; WEBUI="$2"; RUNTIME="$3"; PACKAGE_INFO="$4"; VERSION="$5"; OUT="$6"
ROOT="$(cd -- "$(dirname -- "$0")/../.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
PKG="$WORK/pkg"
INSTALL="$PKG/opt/suwayomi-server-merge"
mkdir -p "$INSTALL/webui" "$PKG/usr/bin" "$PKG/usr/share/applications" "$PKG/DEBIAN" "$OUT"
install -m 0644 "$JAR" "$INSTALL/server.jar"
install -m 0644 "$PACKAGE_INFO" "$INSTALL/package-info.txt"
cp -a "$WEBUI/." "$INSTALL/webui/"
cp -a "$RUNTIME" "$INSTALL/runtime"
WEBUI_SHA="$(cd "$INSTALL/webui" && find . -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum | cut -d' ' -f1)"
printf '%s\n' "$WEBUI_SHA" > "$INSTALL/webui.sha256"
install -m 0755 "$ROOT/scripts/package/start-linux.sh" "$INSTALL/start.sh"
install -m 0755 "$ROOT/scripts/package/stop-linux.sh" "$INSTALL/stop.sh"
cat > "$PKG/usr/bin/suwayomi-merge" <<'EOF'
#!/bin/sh
exec /opt/suwayomi-server-merge/start.sh "$@"
EOF
chmod 0755 "$PKG/usr/bin/suwayomi-merge"
cat > "$PKG/usr/share/applications/suwayomi-merge.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=Suwayomi Merge
Comment=Suwayomi Merge server
Exec=/opt/suwayomi-server-merge/start.sh
Terminal=false
Categories=Network;Utility;
EOF
cat > "$PKG/DEBIAN/control" <<EOF
Package: suwayomi-server-merge
Version: $VERSION
Section: net
Priority: optional
Architecture: amd64
Maintainer: Suwayomi Merge Contributors
Depends: xdg-utils
Description: Suwayomi Server fork package with bundled WebUI and Java runtime
EOF
dpkg-deb --root-owner-group --build "$PKG" "$OUT/suwayomi-server-merge_${VERSION}_amd64.deb"
dpkg-deb --info "$OUT/suwayomi-server-merge_${VERSION}_amd64.deb"
dpkg-deb --contents "$OUT/suwayomi-server-merge_${VERSION}_amd64.deb" > "$OUT/deb-contents.txt"
(cd "$OUT" && sha256sum "suwayomi-server-merge_${VERSION}_amd64.deb" > "suwayomi-server-merge_${VERSION}_amd64.deb.sha256")
"$INSTALL/runtime/bin/java" -version 2> "$OUT/runtime-version.txt"
find "$PKG" -type f -printf '%P %s bytes\n' | LC_ALL=C sort > "$OUT/package-files.txt"
