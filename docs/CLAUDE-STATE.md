# Packaging work state

- Scope: Windows MSI launcher behavior on `fork/claude-continuation-2` only.
- Product identity remains distinct from official Suwayomi Server (separate
  product name and existing fork UpgradeCode).
- Launcher changes: hidden WSH entry points; `javaw.exe`; logs under the data
  directory; idempotent Start; shell-default URL opening; PID-validated Stop;
  MSI uninstall stop action.
- KCEF default remains unchanged. The owner-observed first-start download is
  approximately 589 MB; test profiles alone may set `kcefEnabled = false`.
- **MSI testing rule:** the automated workflow is package-only and must never
  install, launch, or uninstall an MSI. Runtime tests are manual and performed
  by the owner. Do not describe launcher runtime behavior as verified based on
  package-build success.
- Exact-SHA CI and package download/checksum evidence are pending; record them
  in `STATUS.md` when available.
- The separate workspace repository's dirty `main` branch is not part of this
  packaging change and must remain untouched.
