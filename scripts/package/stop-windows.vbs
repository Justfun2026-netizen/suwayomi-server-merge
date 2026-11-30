' Windows Script Host is a GUI executable; run PowerShell hidden so no console
' or Windows Terminal window is created for the Stop-menu shortcut or uninstall.
Set fso = CreateObject("Scripting.FileSystemObject")
Set shell = CreateObject("WScript.Shell")
folder = fso.GetParentFolderName(WScript.ScriptFullName)
powershell = shell.ExpandEnvironmentStrings("%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe")
script = fso.BuildPath(folder, "stop.ps1")
command = Chr(34) & powershell & Chr(34) & " -NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File " & Chr(34) & script & Chr(34)
exitCode = shell.Run(command, 0, True)
WScript.Quit exitCode
