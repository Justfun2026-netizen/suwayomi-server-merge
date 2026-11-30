# Packaging work state

- Scope: Windows MSI launcher behavior on `fork/claude-continuation-2` only.
- Product identity remains distinct from official Suwayomi Server (separate
  product name and existing fork UpgradeCode).
- Launcher changes: hidden WSH entry points; `javaw.exe`; logs under the data
  directory; idempotent Start; shell-default URL opening; PID-validated Stop;
  MSI uninstall stop action.
- KCEF default remains unchanged. The owner-observed first-start download is
  approximately 589 MB; test profiles alone may set `kcefEnabled = false`.
- Exact-SHA CI, package download/checksum, and Windows owner-machine verification
  are pending. Do not describe the launcher as verified until those results are
  added to `STATUS.md`.
- The separate workspace repository's dirty `main` branch is not part of this
  packaging change and must remain untouched.
