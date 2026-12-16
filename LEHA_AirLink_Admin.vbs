' LEHA AirLink Elevated (Administrator) Launcher for Full Remote PC Control over UAC/Admin Windows
Option Explicit

Dim shellApp, fso, scriptDir
Set shellApp = CreateObject("Shell.Application")
Set fso = CreateObject("Scripting.FileSystemObject")

scriptDir = fso.GetParentFolderName(WScript.ScriptFullName)
shellApp.ShellExecute "wscript.exe", """" & scriptDir & "\LEHA_AirLink.vbs""", scriptDir, "runas", 1
