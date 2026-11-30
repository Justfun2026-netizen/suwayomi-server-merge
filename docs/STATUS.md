# Package verification status

This file tracks only the forked Windows MSI packaging work; it is not the
whole-workspace feature status.

| Check | Result | Evidence |
|---|---|---|
| PowerShell syntax parse for launcher, stop, package and Windows verification scripts | Passed locally | Windows PowerShell parser; no parse errors |
| WiX build and MSI identity | Pending | Exact-SHA `package.yml` run |
| Windows CI install, hidden-window sampling, one-instance Start, Stop, uninstall, data preservation | Pending | Exact-SHA `package.yml` artifact evidence |
| Owner-machine Start-menu window/browser-profile/tab verification | Pending | Requires retest of downloaded exact-SHA MSI |
| Owner-machine screenshots and broader UI survey | Pending | Requires running installed MSI in the isolated D: test profile |

## Exact-SHA attempts so far

| Server SHA | Package workflow | Observed result |
|---|---|---|
| `4d8162d8417125835836978b1fb4ef6ad0cdfe3d` | [46383326243](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46383326243) | MSI link failed with WiX `LGHT0094` because the uninstall custom action referenced an unresolved `SystemFolder` directory. |
| `f608133d3a6ab9f409fb5156108423c03eb2abd1` | [46385046650](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46385046650) | MSI built; Windows install test did not reach HTTP 200. The added launcher diagnostics identified `FileSystemPreferencesFactory` initialization failure. |
| `5e101a67a5cd3099877d562d298d65491e313fe1` | [46387276983](https://github.com/Justfun2026-netizen/suwayomi-server-merge/actions/runs/46387276983) | Same Java preferences-factory failure; diagnostics were uploaded. The fix removes that Windows-only JVM override and makes readiness probes bounded. |

Do not change these rows to passed without the corresponding exact run or
owner-machine evidence. The isolated test profile must set `kcefEnabled = false`
before first start; the application default remains upstream's enabled default.
