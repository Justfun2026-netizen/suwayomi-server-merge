# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

$ErrorActionPreference = 'Stop'
$DefaultDataDir = Join-Path $env:LOCALAPPDATA 'Suwayomi Merge\data'
$DataRoot = if ([string]::IsNullOrWhiteSpace($env:SUWAYOMI_MERGE_DATA)) { $DefaultDataDir } else { $env:SUWAYOMI_MERGE_DATA }
$PidFile = Join-Path $DataRoot 'server.pid'
if (!(Test-Path $PidFile)) { exit 0 }

$ServerPid = 0
if (![int]::TryParse((Get-Content $PidFile -Raw).Trim(), [ref]$ServerPid) -or $ServerPid -le 0) {
    Remove-Item $PidFile -Force
    exit 0
}

$Process = Get-CimInstance Win32_Process -Filter "ProcessId = $ServerPid" -ErrorAction SilentlyContinue
if (!$Process) {
    Remove-Item $PidFile -Force -ErrorAction SilentlyContinue
    exit 0
}

$ExpectedExe = [IO.Path]::GetFullPath((Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) 'runtime\bin\javaw.exe'))
$ActualExe = if ($Process.ExecutablePath) { [IO.Path]::GetFullPath($Process.ExecutablePath) } else { '' }
$ExpectedJar = [IO.Path]::GetFullPath((Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) 'server.jar'))
if (!$ActualExe.Equals($ExpectedExe, [StringComparison]::OrdinalIgnoreCase) -or
    $Process.CommandLine.IndexOf($ExpectedJar, [StringComparison]::OrdinalIgnoreCase) -lt 0) {
    throw "PID file $PidFile points to PID $ServerPid, but that is not this installation's packaged server; refusing to stop it."
}

# There is no server shutdown endpoint. Stop only the exact packaged process
# recorded by Start; never target another Java or browser process.
Stop-Process -Id $ServerPid -Force
try { Wait-Process -Id $ServerPid -Timeout 30 -ErrorAction Stop } catch {
    if (Get-Process -Id $ServerPid -ErrorAction SilentlyContinue) {
        throw "Packaged server PID $ServerPid did not stop within 30 seconds."
    }
}
Remove-Item $PidFile -Force -ErrorAction SilentlyContinue
