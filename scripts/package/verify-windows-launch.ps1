# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

param(
    [Parameter(Mandatory = $true)][string]$MsiPath,
    [Parameter(Mandatory = $true)][string]$EvidenceDir
)
$ErrorActionPreference = 'Stop'
$MsiPath = (Resolve-Path $MsiPath).Path
New-Item -ItemType Directory -Force -Path $EvidenceDir | Out-Null
$EvidenceDir = [IO.Path]::GetFullPath($EvidenceDir)
$DataRoot = Join-Path $env:RUNNER_TEMP 'suwayomi-merge-launch-test-data'
$Marker = Join-Path $DataRoot 'owner-data-marker.txt'
$Config = Join-Path $DataRoot 'server.conf'
Remove-Item $DataRoot -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path (Join-Path $DataRoot 'logs') | Out-Null
Set-Content -Path $Marker -Value 'preserve-on-uninstall' -NoNewline
@'
server {
  ip = "127.0.0.1"
  port = 4567
  kcefEnabled = false
  initialOpenInBrowserEnabled = false
}
'@ | Set-Content -Path $Config -Encoding utf8
$env:SUWAYOMI_MERGE_DATA = $DataRoot
$env:SUWAYOMI_NO_BROWSER = '1'

function Invoke-Msi([string[]]$Arguments, [string]$LogPath) {
    $process = Start-Process -FilePath "$env:SystemRoot\System32\msiexec.exe" -ArgumentList ($Arguments + @('/l*v', ('"{0}"' -f $LogPath))) -Wait -PassThru
    if ($process.ExitCode -notin @(0, 3010)) { throw "msiexec exited $($process.ExitCode): $LogPath" }
    return $process.ExitCode
}
function Get-PackagedJava {
    @(Get-CimInstance Win32_Process -Filter "Name = 'javaw.exe'" | Where-Object { $_.ExecutablePath -like "$InstallDir\runtime\bin\javaw.exe" })
}
function Wait-Server([bool]$Ready) {
    $deadline = [DateTime]::UtcNow.AddSeconds(80)
    while ([DateTime]::UtcNow -lt $deadline) {
        $isReady = $false
        $client = New-Object Net.Sockets.TcpClient
        try {
            $pending = $client.BeginConnect('127.0.0.1', 4567, $null, $null)
            if ($pending.AsyncWaitHandle.WaitOne(500)) {
                $client.EndConnect($pending)
                $isReady = (Invoke-WebRequest -UseBasicParsing -Uri 'http://localhost:4567' -TimeoutSec 1).StatusCode -eq 200
            }
        } catch { } finally { $client.Close() }
        if ($isReady -eq $Ready) { return }
        Start-Sleep -Milliseconds 250
    }
    $details = [Collections.Generic.List[string]]::new()
    foreach ($logName in @('server.log', 'server-error.log', 'launcher-error.log')) {
        $logPath = Join-Path $DataRoot "logs\$logName"
        if (Test-Path $logPath) { $details.Add("--- $logName (tail) ---"); $details.AddRange([string[]](Get-Content $logPath -Tail 60)) }
    }
    foreach ($process in @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object { $_.Name -in @('java.exe', 'javaw.exe', 'powershell.exe', 'wscript.exe') })) {
        $details.Add("process $($process.ProcessId) $($process.Name): $($process.CommandLine)")
    }
    $details | Set-Content (Join-Path $EvidenceDir 'startup-diagnostics.txt')
    foreach ($logName in @('server.log', 'server-error.log', 'launcher-error.log')) {
        $logPath = Join-Path $DataRoot "logs\$logName"
        if (Test-Path $logPath) { Copy-Item $logPath (Join-Path $EvidenceDir $logName) -Force }
    }
    throw "Server readiness did not become $Ready within 80 seconds. Diagnostics:`n$($details -join [Environment]::NewLine)"
}

$installLog = Join-Path $EvidenceDir 'msi-install.log'
$uninstallLog = Join-Path $EvidenceDir 'msi-uninstall.log'
$installExit = Invoke-Msi -Arguments @('/i', ('"{0}"' -f $MsiPath), '/qn', '/norestart') -LogPath $installLog
$InstallDir = Join-Path $env:ProgramFiles 'Suwayomi Server Merge'
if (!(Test-Path (Join-Path $InstallDir 'runtime\bin\javaw.exe'))) { throw 'MSI did not install the packaged javaw.exe.' }
$ShortcutDir = Join-Path $env:ProgramData 'Microsoft\Windows\Start Menu\Programs\Suwayomi Merge'
$StartLink = Join-Path $ShortcutDir 'Suwayomi Merge - Start.lnk'
$StopLink = Join-Path $ShortcutDir 'Suwayomi Merge - Stop.lnk'
if (!(Test-Path $StartLink) -or !(Test-Path $StopLink)) { throw 'MSI did not create both Start and Stop shortcuts.' }
$wsh = New-Object -ComObject WScript.Shell
$start = $wsh.CreateShortcut($StartLink)
$stop = $wsh.CreateShortcut($StopLink)
if ([IO.Path]::GetFileName($start.TargetPath) -ne 'wscript.exe' -or $start.Arguments -notmatch 'start\.vbs') { throw "Unexpected Start shortcut target/arguments: $($start.TargetPath) $($start.Arguments)" }
if ([IO.Path]::GetFileName($stop.TargetPath) -ne 'wscript.exe' -or $stop.Arguments -notmatch 'stop\.vbs') { throw "Unexpected Stop shortcut target/arguments: $($stop.TargetPath) $($stop.Arguments)" }

# Enumerate top-level windows every 100 ms for 15 s while the real MSI shortcut starts.
Add-Type @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;
public static class WindowProbe {
  public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
  [DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc callback, IntPtr lParam);
  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr hWnd);
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int count);
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] public static extern int GetClassName(IntPtr hWnd, StringBuilder text, int count);
  [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint processId);
  public static List<string> Visible() {
    var result = new List<string>();
    EnumWindows((h, p) => { if (IsWindowVisible(h)) { uint pid; GetWindowThreadProcessId(h, out pid); var title=new StringBuilder(512); var cls=new StringBuilder(256); GetWindowText(h,title,title.Capacity); GetClassName(h,cls,cls.Capacity); result.Add(pid+"|"+cls+"|"+title); } return true; }, IntPtr.Zero);
    return result;
  }
}
'@
$startProc = Start-Process -FilePath $start.TargetPath -ArgumentList $start.Arguments -PassThru
$knownPids = [Collections.Generic.HashSet[int]]::new()
$knownPids.Add($startProc.Id) | Out-Null
$windowRows = [Collections.Generic.List[string]]::new()
$sampleCount = 0
$deadline = [DateTime]::UtcNow.AddSeconds(15)
while ([DateTime]::UtcNow -lt $deadline) {
    $sampleCount++
    $all = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue)
    $changed = $true
    while ($changed) {
        $changed = $false
        foreach ($candidate in $all) {
            if ($knownPids.Contains([int]$candidate.ParentProcessId) -and $knownPids.Add([int]$candidate.ProcessId)) { $changed = $true }
        }
    }
    foreach ($raw in [WindowProbe]::Visible()) {
        $parts = $raw -split '\|', 3
        if ($knownPids.Contains([int]$parts[0])) { $windowRows.Add("$(Get-Date -Format o)|$raw") }
    }
    Start-Sleep -Milliseconds 100
}
$windowRows | Set-Content (Join-Path $EvidenceDir 'window-samples.txt')
if ($sampleCount -lt 100) { throw "Only $sampleCount window polls completed in 15 seconds; expected at least 100 at a 100 ms target interval." }
if ($windowRows.Count) { throw "Visible top-level window(s) owned by the Start launcher process tree were observed; see window-samples.txt." }
Wait-Server $true
$java = Get-PackagedJava
if ($java.Count -ne 1) { throw "Expected exactly one packaged javaw process after first Start; found $($java.Count)." }
foreach ($logName in @('server.log', 'server-error.log')) {
    if (!(Test-Path (Join-Path $DataRoot "logs\$logName"))) { throw "Expected redirected log file in the data folder: $logName" }
}
$processArgs = $java[0].CommandLine
if ($processArgs -notmatch [regex]::Escape((Join-Path $InstallDir 'server.jar'))) { throw 'The recorded Java process is not running this MSI server JAR.' }
Set-Content (Join-Path $EvidenceDir 'first-start-process.txt') $processArgs

# Clicking Start again while HTTP is ready must not create another server.
Start-Process -FilePath $start.TargetPath -ArgumentList $start.Arguments -Wait
Start-Sleep -Seconds 2
$java = Get-PackagedJava
if ($java.Count -ne 1) { throw "Repeated Start created a second server process; found $($java.Count)." }

# Stop shortcut must stop only the recorded packaged server.
Start-Process -FilePath $stop.TargetPath -ArgumentList $stop.Arguments -Wait
Wait-Server $false
if ((Get-PackagedJava).Count -ne 0) { throw 'Stop shortcut left a packaged javaw process.' }

# Re-start then uninstall while it is running; verify installer stops it and preserves user data.
Start-Process -FilePath $start.TargetPath -ArgumentList $start.Arguments -Wait
Wait-Server $true
if ((Get-PackagedJava).Count -ne 1) { throw 'Could not restart server before uninstall test.' }
$uninstallExit = Invoke-Msi -Arguments @('/x', ('"{0}"' -f $MsiPath), '/qn', '/norestart') -LogPath $uninstallLog
Wait-Server $false
if ((Get-PackagedJava).Count -ne 0) { throw 'Uninstall left a packaged javaw process.' }
if (Test-Path $InstallDir) { throw 'Uninstall did not remove the installed files.' }
if (!(Test-Path $Marker) -or (Get-Content $Marker -Raw) -ne 'preserve-on-uninstall') { throw 'Uninstall modified or removed the isolated data marker.' }
if (!(Test-Path $Config) -or (Get-Content $Config -Raw) -notmatch 'kcefEnabled\s*=\s*false') { throw 'Uninstall modified or removed the isolated kcef=false config.' }

@"
MSI install exit: $installExit
MSI uninstall exit: $uninstallExit
Window samples: $sampleCount at 100 ms target interval; visible launcher-owned windows: 0
Start process count after first and repeated Start: 1
Stop shortcut: port free; packaged process count 0
Uninstall while running: port free; packaged process count 0; installed files absent
Isolated data preserved: marker and kcefEnabled=false config remain
Default-browser tab behavior: skipped on CI by design
"@ | Set-Content (Join-Path $EvidenceDir 'windows-verification.txt')
