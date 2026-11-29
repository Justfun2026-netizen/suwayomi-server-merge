# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

$ErrorActionPreference = 'Stop'
$InstallDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$DataDir = Join-Path $env:LOCALAPPDATA 'Suwayomi Merge\data'
$env:SUWAYOMI_MERGE_DATA = $DataDir
$WebUiHashFile = Join-Path $DataDir '.bundled-webui.sha256'
New-Item -ItemType Directory -Force -Path $DataDir, (Join-Path $DataDir 'tmp'), (Join-Path $DataDir 'home'), (Join-Path $DataDir 'logs') | Out-Null
$env:USERPROFILE = Join-Path $DataDir 'home'
$env:APPDATA = Join-Path $DataDir 'config\Roaming'
$env:LOCALAPPDATA = Join-Path $DataDir 'config\Local'
$env:TEMP = Join-Path $DataDir 'tmp'
$env:TMP = $env:TEMP
New-Item -ItemType Directory -Force -Path $env:APPDATA, $env:LOCALAPPDATA, $env:TEMP | Out-Null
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
$Java = Join-Path $InstallDir 'runtime\bin\java.exe'
$Jar = Join-Path $InstallDir 'server.jar'
$Log = Join-Path $DataDir 'logs\server.log'
$ErrorLog = Join-Path $DataDir 'logs\server-error.log'
$JvmArgs = "`"-Dsuwayomi.tachidesk.config.server.rootDir=$DataDir`" `"-Djava.io.tmpdir=$(Join-Path $DataDir 'tmp')`" `"-Duser.home=$(Join-Path $DataDir 'home')`" `"-Djava.util.prefs.userRoot=$DataDir/java-prefs/user`" `"-Djava.util.prefs.systemRoot=$DataDir/java-prefs/system`" -Djava.util.prefs.PreferencesFactory=java.util.prefs.FileSystemPreferencesFactory -XX:-UsePerfData -jar `"$Jar`""
$Process = Start-Process -FilePath $Java -ArgumentList $JvmArgs -WorkingDirectory $DataDir -PassThru -RedirectStandardOutput $Log -RedirectStandardError $ErrorLog
Set-Content -Path (Join-Path $DataDir 'server.pid') -Value $Process.Id -NoNewline
$Ready = $false
for ($i = 0; $i -lt 60; $i++) {
    try {
        $Response = Invoke-WebRequest -Uri 'http://127.0.0.1:4567/' -UseBasicParsing -TimeoutSec 2
        if ($Response.StatusCode -eq 200) { $Ready = $true; break }
    } catch { }
    if ($Process.HasExited) { throw "Server exited with code $($Process.ExitCode); log: $Log" }
    Start-Sleep -Seconds 1
}
if (!$Ready) {
    $Diagnostics = @("Server did not become ready; log: $Log; error log: $ErrorLog")
    foreach ($Path in @($Log, $ErrorLog)) {
        if (Test-Path $Path) {
            $Diagnostics += "--- $Path (last 120 lines) ---"
            $Diagnostics += Get-Content -Path $Path -Tail 120
        }
    }
    throw ($Diagnostics -join [Environment]::NewLine)
}
if ($env:SUWAYOMI_NO_BROWSER -ne '1') { Start-Process 'http://127.0.0.1:4567/' }
