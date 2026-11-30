# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

$ErrorActionPreference = 'Stop'
$InstallDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$DefaultDataDir = Join-Path $env:LOCALAPPDATA 'Suwayomi Merge\data'
$DataDir = if ([string]::IsNullOrWhiteSpace($env:SUWAYOMI_MERGE_DATA)) { $DefaultDataDir } else { $env:SUWAYOMI_MERGE_DATA }
$DataDir = [IO.Path]::GetFullPath($DataDir)
$Uri = 'http://localhost:4567'
$PidFile = Join-Path $DataDir 'server.pid'
$Log = Join-Path $DataDir 'logs\server.log'
$ErrorLog = Join-Path $DataDir 'logs\server-error.log'
$StartMutex = New-Object Threading.Mutex($false, 'Local\SuwayomiMergeStart4567')
$MutexOwned = $false

function Show-StartupError([string]$Message) {
    if ($env:CI -eq 'true') { return }
    $shell = New-Object -ComObject WScript.Shell
    [void]$shell.Popup($Message, 0, 'Suwayomi Merge could not start', 0x10)
}

function Test-ServerReady {
    $client = New-Object Net.Sockets.TcpClient
    try {
        $pending = $client.BeginConnect('127.0.0.1', 4567, $null, $null)
        if (!$pending.AsyncWaitHandle.WaitOne(500)) { return $false }
        $client.EndConnect($pending)
        $response = Invoke-WebRequest -Uri $Uri -UseBasicParsing -TimeoutSec 1
        return $response.StatusCode -eq 200
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

try {
    New-Item -ItemType Directory -Force -Path $DataDir, (Join-Path $DataDir 'logs') | Out-Null
    try { $MutexOwned = $StartMutex.WaitOne([TimeSpan]::FromSeconds(70)) } catch [Threading.AbandonedMutexException] { $MutexOwned = $true }
    if (!$MutexOwned) { throw 'Another Start operation is still running. Try again in a few seconds.' }
    # A repeated Start click must never launch a second Java process.
    if (Test-ServerReady) {
        if ($env:SUWAYOMI_NO_BROWSER -ne '1') { Start-Process $Uri }
        return
    }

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
    $JvmArgs = "`"-Dsuwayomi.tachidesk.config.server.rootDir=$DataDir`" `"-Djava.io.tmpdir=$(Join-Path $DataDir 'tmp')`" `"-Duser.home=$(Join-Path $DataDir 'home')`" `"-Djava.util.prefs.userRoot=$DataDir/java-prefs/user`" `"-Djava.util.prefs.systemRoot=$DataDir/java-prefs/system`" -XX:-UsePerfData -jar `"$Jar`""
    $ServerProcess = Start-Process -FilePath $Java -ArgumentList $JvmArgs -WorkingDirectory $DataDir -PassThru -RedirectStandardOutput $Log -RedirectStandardError $ErrorLog
    Set-Content -Path $PidFile -Value $ServerProcess.Id -NoNewline

    $Ready = $false
    $ReadyDeadline = [DateTime]::UtcNow.AddSeconds(60)
    while ([DateTime]::UtcNow -lt $ReadyDeadline) {
        if (Test-ServerReady) { $Ready = $true; break }
        $ServerProcess.Refresh()
        if ($ServerProcess.HasExited) {
            throw "Server exited with code $($ServerProcess.ExitCode). Logs: $Log and $ErrorLog"
        }
        Start-Sleep -Milliseconds 250
    }
    if (!$Ready) { throw "Server did not answer HTTP 200 within 60 seconds. Logs: $Log and $ErrorLog" }
    if ($env:SUWAYOMI_NO_BROWSER -ne '1') { Start-Process $Uri }
} catch {
    $Message = "Suwayomi Merge failed to start: $($_.Exception.Message)"
    try {
        New-Item -ItemType Directory -Force -Path (Join-Path $DataDir 'logs') | Out-Null
        Add-Content -Path (Join-Path $DataDir 'logs\launcher-error.log') -Value "$(Get-Date -Format o) $Message"
        if ($ServerProcess -and !$ServerProcess.HasExited) {
            Stop-Process -Id $ServerProcess.Id -Force -ErrorAction SilentlyContinue
        }
        if (Test-Path $PidFile) { Remove-Item $PidFile -Force -ErrorAction SilentlyContinue }
    } catch { }
    Show-StartupError "$Message`n`nSee logs under: $(Join-Path $DataDir 'logs')"
    exit 1
} finally {
    if ($MutexOwned) { $StartMutex.ReleaseMutex() }
    $StartMutex.Dispose()
}
