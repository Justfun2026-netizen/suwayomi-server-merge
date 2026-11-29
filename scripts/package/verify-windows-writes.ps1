# This Source Code Form is subject to the terms of the Mozilla Public
# License, v. 2.0. If a copy of the MPL was not distributed with this
# file, You can obtain one at https://mozilla.org/MPL/2.0/.

param(
    [Parameter(Mandatory=$true)][string]$CsvPath,
    [Parameter(Mandatory=$true)][string]$DataRoot,
    [Parameter(Mandatory=$true)][int]$ProcessId
)
$ErrorActionPreference = 'Stop'
$Root = [IO.Path]::GetFullPath($DataRoot).TrimEnd('\')
$Prefix = $Root + '\'
$Writes = Import-Csv $CsvPath | Where-Object {
    ([int]$_['PID'] -eq $ProcessId) -and
    ($_.'Process Name' -eq 'java.exe') -and
    ($_.Result -eq 'SUCCESS') -and
    (
        $_.Operation -eq 'WriteFile' -or
        $_.Operation -match 'SetRenameInformation|SetDispositionInformation|SetEndOfFileInformation' -or
        ($_.Operation -eq 'CreateFile' -and $_.Detail -match 'Generic Write|Write Data|Add File|Append Data|Delete')
    )
}
$Outside = @($Writes | Where-Object {
    try {
        $Path = [IO.Path]::GetFullPath($_.Path)
        -not ($Path.Equals($Root, [StringComparison]::OrdinalIgnoreCase) -or $Path.StartsWith($Prefix, [StringComparison]::OrdinalIgnoreCase))
    } catch { $true }
})
if ($Outside.Count -gt 0) {
    throw "Process Monitor observed $($Outside.Count) successful Java file writes outside the fresh data root."
}
if (@($Writes).Count -eq 0) {
    throw 'Process Monitor observed no successful Java file writes; the trace did not prove application data creation.'
}
"Process Monitor confirmed $(@($Writes).Count) successful Java file writes, all within the fresh data root."
