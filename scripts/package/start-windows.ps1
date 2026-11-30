# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

$ErrorActionPreference = 'Stop'
$InstallDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$DefaultDataDir = Join-Path $env:LOCALAPPDATA 'Suwayomi Merge\data'
$DataDir = if ([string]::IsNullOrWhiteSpace($env:SUWAYOMI_MERGE_DATA)) { $DefaultDataDir } else { $env:SUWAYOMI_MERGE_DATA }
$DataDir = [IO.Path]::GetFullPath($DataDir)
$Uri = 'http://localhost:4567'
$ProbeUri = 'http://127.0.0.1:4567'
$PidFile = Join-Path $DataDir 'server.pid'
$Log = Join-Path $DataDir 'logs\server.log'
$ErrorLog = Join-Path $DataDir 'logs\server-error.log'
$LauncherLog = Join-Path $DataDir 'logs\launcher.log'
$StartMutex = New-Object Threading.Mutex($false, 'Local\SuwayomiMergeStart4567')
$MutexOwned = $false
$ServerProcess = $null
# A first start on a fresh data folder can take minutes (database setup, first-run downloads). The script waits for
# as long as the server process is alive and NEVER kills a server that is merely slow.
$ReadyTimeoutSeconds = 600
$FirstStartNoticeSeconds = 15

function Write-LauncherLog([string]$Message) {
    try { Add-Content -Path $LauncherLog -Value "$(Get-Date -Format o) $Message" } catch { }
}

function Show-StartupError([string]$Message) {
    if ($env:CI -eq 'true') { return }
    $shell = New-Object -ComObject WScript.Shell
    [void]$shell.Popup($Message, 0, 'Suwayomi Merge could not start', 0x10)
}

# Information only: closes by itself after 8 seconds and is never an error.
function Show-StartupInfo([string]$Message) {
    if ($env:CI -eq 'true') { return }
    try {
        $shell = New-Object -ComObject WScript.Shell
        [void]$shell.Popup($Message, 8, 'Suwayomi Merge', 0x40)
    } catch { }
}

function Test-ServerReady {
    $client = New-Object Net.Sockets.TcpClient
    try {
        $pending = $client.BeginConnect('127.0.0.1', 4567, $null, $null)
        if (!$pending.AsyncWaitHandle.WaitOne(1000)) { return $false }
        $client.EndConnect($pending)
        # A busy server can answer slowly; redirects are followed and any 2xx or 3xx counts as ready.
        $response = Invoke-WebRequest -Uri $ProbeUri -UseBasicParsing -TimeoutSec 5
        return ($response.StatusCode -ge 200 -and $response.StatusCode -lt 400)
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

# Returns the process recorded in server.pid only if it is exactly this installation's packaged server.
function Get-PackagedServer {
    if (!(Test-Path $PidFile)) { return $null }
    $ServerPid = 0
    if (![int]::TryParse((Get-Content $PidFile -Raw).Trim(), [ref]$ServerPid) -or $ServerPid -le 0) { return $null }
    $Info = Get-CimInstance Win32_Process -Filter "ProcessId = $ServerPid" -ErrorAction SilentlyContinue
    if (!$Info -or !$Info.ExecutablePath -or !$Info.CommandLine) { return $null }
    $ExpectedExe = [IO.Path]::GetFullPath((Join-Path $InstallDir 'runtime\bin\javaw.exe'))
    $ExpectedJar = [IO.Path]::GetFullPath((Join-Path $InstallDir 'server.jar'))
    $ActualExe = [IO.Path]::GetFullPath($Info.ExecutablePath)
    if (!$ActualExe.Equals($ExpectedExe, [StringComparison]::OrdinalIgnoreCase)) { return $null }
    if ($Info.CommandLine.IndexOf($ExpectedJar, [StringComparison]::OrdinalIgnoreCase) -lt 0) { return $null }
    return (Get-Process -Id $ServerPid -ErrorAction SilentlyContinue)
}

try {
    New-Item -ItemType Directory -Force -Path $DataDir, (Join-Path $DataDir 'logs') | Out-Null
    # Only one Start may run at a time. A second click while the first is still waiting must not start anything.
    try { $MutexOwned = $StartMutex.WaitOne(0) } catch [Threading.AbandonedMutexException] { $MutexOwned = $true }
    if (!$MutexOwned) {
        Write-LauncherLog 'Start clicked while another Start is still in progress; not starting a second server.'
        Show-StartupInfo "Suwayomi Merge is already starting.`nYour browser opens when it is ready."
        return
    }
    Write-LauncherLog 'Start requested.'

    # A repeated Start click must never launch a second Java process.
    if (Test-ServerReady) {
        Write-LauncherLog 'Server already answering; opening the page.'
        if ($env:SUWAYOMI_NO_BROWSER -ne '1') { Start-Process $Uri }
        return
    }

    $ServerProcess = Get-PackagedServer
    if ($ServerProcess) {
        Write-LauncherLog "Packaged server PID $($ServerProcess.Id) is running but not answering yet; waiting for it, not starting another."
    } else {
        $WebUiHashFile = Join-Path $DataDir '.bundled-webui.sha256'
        $WebUiHash = (Get-Content (Join-Path $InstallDir 'webui.sha256') -Raw).Trim()
        if (!(Test-Path $WebUiHashFile) -or (Get-Content $WebUiHashFile -Raw).Trim() -ne $WebUiHash) {
            Remove-Item (Join-Path $DataDir 'webUI') -Recurse -Force -ErrorAction SilentlyContinue
            Copy-Item (Join-Path $InstallDir 'webui') (Join-Path $DataDir 'webUI') -Recurse
            Set-Content -Path $WebUiHashFile -Value $WebUiHash -NoNewline
        }

        $Config = Join-Path $DataDir 'server.conf'
        if (!(Test-Path $Config)) {
@'
server {
  ip = "127.0.0.1"
  port = 4567
  webUIFlavor = CUSTOM
  initialOpenInBrowserEnabled = false
  forkStockMode = true
  mergeEnabled = false
  duplicatesEnabled = false
  reindexEnabled = false
  doctorEnabled = false
  syncYomiEnabled = false
  updateMangas = false
  autoDownloadNewChapters = false
  koreaderSyncStrategyForward = DISABLED
  koreaderSyncStrategyBackward = DISABLED
}
'@ | ForEach-Object { [IO.File]::WriteAllText($Config, $_, [Text.UTF8Encoding]::new($false)) }
        }

        New-Item -ItemType Directory -Force -Path $DataDir, (Join-Path $DataDir 'tmp'), (Join-Path $DataDir 'home'), (Join-Path $DataDir 'logs') | Out-Null
        $Java = Join-Path $InstallDir 'runtime\bin\javaw.exe'
        $Jar = Join-Path $InstallDir 'server.jar'
        if (!(Test-Path $Java) -or !(Test-Path $Jar)) { throw "Packaged Java runtime or server JAR is missing under $InstallDir" }
        # Keep the previous run's logs: they are what explains a failed or interrupted start.
        if (Test-Path $Log) { Move-Item -Path $Log -Destination (Join-Path $DataDir 'logs\server.previous.log') -Force -ErrorAction SilentlyContinue }
        if (Test-Path $ErrorLog) { Move-Item -Path $ErrorLog -Destination (Join-Path $DataDir 'logs\server-error.previous.log') -Force -ErrorAction SilentlyContinue }
        $JvmArgs = "`"-Dsuwayomi.tachidesk.config.server.rootDir=$DataDir`" `"-Djava.io.tmpdir=$(Join-Path $DataDir 'tmp')`" `"-Duser.home=$(Join-Path $DataDir 'home')`" `"-Djava.util.prefs.userRoot=$DataDir/java-prefs/user`" `"-Djava.util.prefs.systemRoot=$DataDir/java-prefs/system`" -XX:-UsePerfData -jar `"$Jar`""
        $ServerProcess = Start-Process -FilePath $Java -ArgumentList $JvmArgs -WorkingDirectory $DataDir -PassThru -RedirectStandardOutput $Log -RedirectStandardError $ErrorLog
        Set-Content -Path $PidFile -Value $ServerProcess.Id -NoNewline
        Write-LauncherLog "Launched packaged server PID $($ServerProcess.Id)."
    }

    $Started = [DateTime]::UtcNow
    $Deadline = $Started.AddSeconds($ReadyTimeoutSeconds)
    $NoticeShown = $false
    $Ready = $false
    while ([DateTime]::UtcNow -lt $Deadline) {
        if (Test-ServerReady) { $Ready = $true; break }
        $ServerProcess.Refresh()
        if ($ServerProcess.HasExited) {
            $ExitCode = 'unknown'
            try { $ExitCode = $ServerProcess.ExitCode } catch { }
            throw "Server exited with code $ExitCode. Logs: $Log and $ErrorLog"
        }
        $Elapsed = ([DateTime]::UtcNow - $Started).TotalSeconds
        if (!$NoticeShown -and $Elapsed -ge $FirstStartNoticeSeconds) {
            $NoticeShown = $true
            Write-LauncherLog "Still waiting after $([math]::Round($Elapsed)) seconds; the server process is alive."
            Show-StartupInfo "Suwayomi Merge is starting.`nThe first start can take a few minutes.`nYour browser opens when it is ready."
        }
        Start-Sleep -Milliseconds 250
    }
    if (!$Ready) {
        # Alive but slow: leave it running. Killing it here is what made a slow first start look like a crash.
        Write-LauncherLog "Server process still alive but not answering after $ReadyTimeoutSeconds seconds; leaving it running."
        Show-StartupInfo "Suwayomi Merge is still starting and was left running.`nTry again in a minute, or look at the logs under:`n$(Join-Path $DataDir 'logs')"
        return
    }
    $Total = ([DateTime]::UtcNow - $Started).TotalSeconds
    Write-LauncherLog "Server ready after $([math]::Round($Total)) seconds."
    if ($env:SUWAYOMI_NO_BROWSER -ne '1') { Start-Process $Uri }
} catch {
    $Message = "Suwayomi Merge failed to start: $($_.Exception.Message)"
    try {
        New-Item -ItemType Directory -Force -Path (Join-Path $DataDir 'logs') | Out-Null
        Add-Content -Path (Join-Path $DataDir 'logs\launcher-error.log') -Value "$(Get-Date -Format o) $Message"
        Write-LauncherLog $Message
        # Only clean up when the server process is really gone; never kill a live server from here.
        if ($ServerProcess) {
            $ServerProcess.Refresh()
            if ($ServerProcess.HasExited -and (Test-Path $PidFile)) { Remove-Item $PidFile -Force -ErrorAction SilentlyContinue }
        }
    } catch { }
    Show-StartupError "$Message`n`nSee logs under: $(Join-Path $DataDir 'logs')"
    exit 1
} finally {
    if ($MutexOwned) { $StartMutex.ReleaseMutex() }
    $StartMutex.Dispose()
}
