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

Do not change these rows to passed without the corresponding exact run or
owner-machine evidence. The isolated test profile must set `kcefEnabled = false`
before first start; the application default remains upstream's enabled default.
