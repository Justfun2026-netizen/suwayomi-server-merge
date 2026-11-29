# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

$ErrorActionPreference = 'Stop'
$DataRoot = $env:SUWAYOMI_MERGE_DATA
if ([string]::IsNullOrWhiteSpace($DataRoot)) { $DataRoot = Join-Path $env:LOCALAPPDATA 'Suwayomi Merge\data' }
$PidFile = Join-Path $DataRoot 'server.pid'
if (Test-Path $PidFile) {
    $ServerPid = [int](Get-Content $PidFile -Raw)
    Stop-Process -Id $ServerPid -Force -ErrorAction SilentlyContinue
    Remove-Item $PidFile -Force -ErrorAction SilentlyContinue
}
