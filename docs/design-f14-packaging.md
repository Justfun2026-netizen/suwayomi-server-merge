# F14 packaging decisions and verification

## KCEF first-start behavior

The package does not change the product default for `kcefEnabled`. The default
install currently inherits upstream's enabled behavior. The owner observed an
approximately 589 MB KCEF download during first start; this is recorded as
upstream behavior and remains an owner decision. Tests that must avoid external
KCEF downloads set `kcefEnabled = false` only in a fresh isolated test profile,
before its first start. The user's real Tachidesk data is not a test target.

## Windows launcher

The Windows MSI uses a hidden Windows Script Host entry point, Java's
`javaw.exe`, a PID file scoped to the package data directory, and the Windows
default URL handler. A fresh packaged config disables the server's own
open-browser-on-start setting so the launcher is the only URL opener. Existing
configs are not rewritten. The Stop shortcut and uninstall action use the PID
file and verify the executable and JAR paths before stopping anything.

Verification is pending until package CI and the owner-machine MSI tests finish.
The planned checks include 100 ms top-level-window sampling for 15 seconds,
single-instance Start, Stop, uninstall while running, and preservation of the
isolated test data. Default-browser interaction is owner-machine-only.
