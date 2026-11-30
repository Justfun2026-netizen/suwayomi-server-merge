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
- Package-only result: server SHA `d43f95432e6cb706eaa425ce886fe71f069f1f24`;
  Fork CI [46391890573](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46391890573)
  and package run [46391890591](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46391890591)
  succeeded. MSI `suwayomi-server-merge-2.4.2528-fork.1-x64.msi` SHA-256:
  `608aff49ab6c4cc2c3aa707dca8bf6814ea4e1b9012b961bf89d13b87e4c50b0`.
  The downloaded artifact is under the workspace `ci-artifacts/<SHA>/msi-package-only/`.
- No MSI was installed, launched, or uninstalled here; runtime behavior remains
  owner-manual and unverified by this package run.
- The separate workspace repository's dirty `main` branch is not part of this
  packaging change and must remain untouched.
