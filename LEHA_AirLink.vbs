' LEHA AirLink Silent Desktop Launcher for Windows
Option Explicit

Dim shell, fso, scriptDir, mainScript
Set shell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")

scriptDir = fso.GetParentFolderName(WScript.ScriptFullName)
mainScript = scriptDir & "\main.py"

On Error Resume Next
shell.CurrentDirectory = scriptDir

If shell.Run("cmd /c where pythonw >nul 2>&1", 0, True) = 0 Then
    shell.Run "pythonw """ & mainScript & """", 0, False
ElseIf shell.Run("cmd /c where pyw >nul 2>&1", 0, True) = 0 Then
    shell.Run "pyw -3 """ & mainScript & """", 0, False
Else
    shell.Run """" & scriptDir & "\LEHA_AirLink.bat""", 1, False
End If
