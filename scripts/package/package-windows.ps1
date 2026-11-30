# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

param(
    [Parameter(Mandatory=$true)][string]$ServerJar,
    [Parameter(Mandatory=$true)][string]$WebUiDist,
    [Parameter(Mandatory=$true)][string]$RuntimeImage,
    [Parameter(Mandatory=$true)][string]$PackageInfo,
    [Parameter(Mandatory=$true)][string]$Version,
    [Parameter(Mandatory=$true)][string]$ProductVersion,
    [Parameter(Mandatory=$true)][string]$OutputDir
)
$ErrorActionPreference = 'Stop'
$Repo = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$Stage = Join-Path $env:RUNNER_TEMP 'suwayomi-merge-stage'
Remove-Item $Stage -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $Stage, (Join-Path $Stage 'webui') | Out-Null
Copy-Item $ServerJar (Join-Path $Stage 'server.jar')
Copy-Item $PackageInfo (Join-Path $Stage 'package-info.txt')
Copy-Item (Join-Path $WebUiDist '*') (Join-Path $Stage 'webui') -Recurse
Copy-Item $RuntimeImage (Join-Path $Stage 'runtime') -Recurse
$WebUiFiles = Get-ChildItem (Join-Path $Stage 'webui') -File -Recurse | Sort-Object FullName
$WebUiMaterial = ($WebUiFiles | ForEach-Object { (Get-FileHash $_.FullName -Algorithm SHA256).Hash }) -join "`n"
$ShaProvider = [Security.Cryptography.SHA256]::Create()
$WebUiHash = [Convert]::ToHexString($ShaProvider.ComputeHash([Text.Encoding]::UTF8.GetBytes($WebUiMaterial))).ToLowerInvariant()
$ShaProvider.Dispose()
Set-Content -Path (Join-Path $Stage 'webui.sha256') -Value $WebUiHash -NoNewline
Copy-Item (Join-Path $PSScriptRoot 'start-windows.ps1') (Join-Path $Stage 'start.ps1')
Copy-Item (Join-Path $PSScriptRoot 'stop-windows.ps1') (Join-Path $Stage 'stop.ps1')
Copy-Item (Join-Path $PSScriptRoot 'start-windows.vbs') (Join-Path $Stage 'start.vbs')
Copy-Item (Join-Path $PSScriptRoot 'stop-windows.vbs') (Join-Path $Stage 'stop.vbs')
$Manifest = Get-ChildItem $Stage -File -Recurse | Sort-Object FullName | ForEach-Object {
    '{0} {1} bytes' -f $_.FullName.Substring($Stage.Length + 1), $_.Length
}
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$Manifest | Set-Content (Join-Path $OutputDir 'package-files.txt')

$Wxs = Join-Path $env:RUNNER_TEMP 'suwayomi-merge.wxs'
$Harvest = Join-Path $env:RUNNER_TEMP 'suwayomi-merge-files.wxs'
@'
<?xml version="1.0" encoding="UTF-8"?>
<Wix xmlns="http://schemas.microsoft.com/wix/2006/wi">
  <Product Id="*" Name="Suwayomi Merge" Language="1033" Version="$(var.ProductVersion)" Manufacturer="Suwayomi Merge Contributors" UpgradeCode="1F0F5A72-B30B-451C-9405-6B600E426042">
    <Package InstallerVersion="500" Compressed="yes" InstallScope="perMachine" Platform="x64" />
    <MajorUpgrade DowngradeErrorMessage="A newer Suwayomi Merge package is already installed." />
    <MediaTemplate EmbedCab="yes" />
    <Property Id="ARPNOMODIFY" Value="1" />
    <Property Id="ARPPRODUCTNAME" Value="Suwayomi Merge $(var.ForkVersion)" />
    <Directory Id="TARGETDIR" Name="SourceDir">
      <Directory Id="ProgramFiles64Folder">
        <Directory Id="INSTALLDIR" Name="Suwayomi Server Merge" />
      </Directory>
      <Directory Id="CommonAppDataFolder">
        <Directory Id="CommonStartMenuMicrosoft" Name="Microsoft">
          <Directory Id="CommonStartMenuWindows" Name="Windows">
            <Directory Id="CommonStartMenu" Name="Start Menu">
              <Directory Id="CommonProgramsFolder" Name="Programs">
                <Directory Id="ProgramMenuDir" Name="Suwayomi Merge" />
              </Directory>
            </Directory>
          </Directory>
        </Directory>
      </Directory>
    </Directory>
    <Feature Id="Main" Title="Suwayomi Merge" Level="1">
      <ComponentGroupRef Id="PackageFiles" />
      <ComponentRef Id="MenuShortcut" />
    </Feature>
    <DirectoryRef Id="ProgramMenuDir">
      <Component Id="MenuShortcut" Guid="*">
        <Shortcut Id="StartMenuShortcut" Name="Suwayomi Merge - Start" Target="[SystemFolder]wscript.exe" Arguments="//B //NoLogo &quot;[INSTALLDIR]start.vbs&quot;" WorkingDirectory="INSTALLDIR" />
        <Shortcut Id="StopMenuShortcut" Name="Suwayomi Merge - Stop" Target="[SystemFolder]wscript.exe" Arguments="//B //NoLogo &quot;[INSTALLDIR]stop.vbs&quot;" WorkingDirectory="INSTALLDIR" />
        <RemoveFolder Id="RemoveProgramMenuDir" On="uninstall" />
        <RegistryValue Root="HKLM" Key="Software\SuwayomiMerge\Installer" Name="installed" Type="integer" Value="1" KeyPath="yes" />
      </Component>
    </DirectoryRef>
    <CustomAction Id="StopServerOnUninstall" Directory="INSTALLDIR" ExeCommand="&quot;[SystemFolder]wscript.exe&quot; //B //NoLogo &quot;[INSTALLDIR]stop.vbs&quot;" Execute="deferred" Return="check" />
    <InstallExecuteSequence>
      <Custom Action="StopServerOnUninstall" Before="RemoveFiles">REMOVE=&quot;ALL&quot;</Custom>
    </InstallExecuteSequence>
  </Product>
</Wix>
'@ | Set-Content -Path $Wxs -Encoding utf8
& heat.exe dir $Stage -cg PackageFiles -dr INSTALLDIR -arch x64 -srd -sreg -sfrag -ag -var var.StageRoot -out $Harvest
if ($LASTEXITCODE -ne 0) { throw "heat.exe exited $LASTEXITCODE" }
$HarvestXml = Get-Content -Raw $Harvest
$HarvestedComponents = [regex]::Matches($HarvestXml, '<Component(?=\s)[^>]*>').Count
if ($HarvestedComponents -eq 0) { throw 'Heat produced no file components' }
$HarvestXml = [regex]::Replace($HarvestXml, '<Component(?=\s)([^>]*)>', '<Component$1 Win64="yes">')
if ([regex]::Matches($HarvestXml, '<Component(?=\s)[^>]*Win64="yes"[^>]*>').Count -ne $HarvestedComponents) {
    throw 'Could not mark every harvested file component as 64-bit'
}
Set-Content -Path $Harvest -Value $HarvestXml -Encoding utf8
& candle.exe -nologo "-dProductVersion=$ProductVersion" "-dForkVersion=$Version" -out (Join-Path $env:RUNNER_TEMP 'main.wixobj') $Wxs
if ($LASTEXITCODE -ne 0) { throw "candle.exe main exited $LASTEXITCODE" }
& candle.exe -nologo "-dStageRoot=$Stage" -out (Join-Path $env:RUNNER_TEMP 'files.wixobj') $Harvest
if ($LASTEXITCODE -ne 0) { throw "candle.exe harvest exited $LASTEXITCODE" }
$Msi = Join-Path $OutputDir "suwayomi-server-merge-$Version-x64.msi"
& light.exe -nologo -ext WixUIExtension -out $Msi (Join-Path $env:RUNNER_TEMP 'main.wixobj') (Join-Path $env:RUNNER_TEMP 'files.wixobj')
if ($LASTEXITCODE -ne 0) { throw "light.exe exited $LASTEXITCODE" }
(Get-FileHash $Msi -Algorithm SHA256).Hash.ToLowerInvariant() + '  ' + (Split-Path $Msi -Leaf) | Set-Content "$Msi.sha256"
Add-Content -Path (Join-Path $OutputDir 'package-files.txt') -Value ('{0} {1} bytes' -f (Split-Path $Msi -Leaf), (Get-Item $Msi).Length)
& (Join-Path $Stage 'runtime\bin\java.exe') -version 2> (Join-Path $OutputDir 'runtime-version.txt')
if ($LASTEXITCODE -ne 0) { throw "Bundled java -version exited $LASTEXITCODE" }
