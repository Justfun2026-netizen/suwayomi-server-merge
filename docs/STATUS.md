# Package verification status

This file tracks only the forked Windows MSI packaging work; it is not the
whole-workspace feature status.

**Policy:** MSI CI is package-only. It builds and hashes the MSI artifact but
never installs, launches, or uninstalls an MSI. Runtime testing is manual and
owner-performed. A successful package build is not a runtime verification.

| Check | Result | Evidence |
|---|---|---|
| Previous Windows PowerShell syntax parse | Passed on earlier revisions | Historical local validation; verifier script has since been removed under the manual-only MSI testing policy |
| Current package workflow after this policy change | Pending | Exact-SHA Fork CI and package workflow |
| MSI artifact download and SHA-256 | Pending | Exact-SHA package run artifact |
| MSI installation/runtime behavior and screenshots | Not run by automation; owner-manual | Explicit owner policy; no local MSI installation will be performed |

## Exact-SHA attempts before package-only policy

These earlier attempts included MSI installation tests. They are historical
diagnostics, not current verification and not a reason to reintroduce MSI tests.

| Server SHA | Fork CI | Package workflow | Observed result |
|---|---|---|---|
| `4d8162d8417125835836978b1fb4ef6ad0cdfe3d` | [46383325776](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46383325776) | [46383326243](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46383326243) | Fork CI green; package failed WiX `LGHT0094` due unresolved `SystemFolder` in the uninstall action. |
| `f608133d3a6ab9f409fb5156108423c03eb2abd1` | [46385046622](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46385046622) | [46385046650](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46385046650) | Fork CI green; MSI built, but automated install test timed out waiting for HTTP readiness. |
| `5e101a67a5cd3099877d562d298d65491e313fe1` | [46387277063](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46387277063) | [46387276983](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46387276983) | Fork CI green; package built, but automated launch test found Windows Java preferences-factory startup failure. |
| `a7b2b316f66e23565f393f840414cd466849d307` | [46390519865](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46390519865) | [46390519728](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46390519728) | Fork CI green; package run was cancelled after the owner changed the policy to manual-only MSI runtime tests. No result is claimed for this MSI. |

The KCEF default remains the upstream-enabled default. The owner-observed
first-start download was approximately 589 MB. Only an isolated test profile
may set `kcefEnabled = false` before first start; never use the owner's real
Tachidesk data as a test target.
