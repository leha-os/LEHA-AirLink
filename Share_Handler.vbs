' LEHA AirLink Windows Explorer Share & SendTo Handler
Option Explicit

Dim shell, fso, scriptDir, mainScript, pyCmd, args, i, argList
Set shell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")

scriptDir = fso.GetParentFolderName(WScript.ScriptFullName)
mainScript = scriptDir & "\main.py"

Set args = WScript.Arguments
If args.Count = 0 Then
    shell.Run "wscript.exe """ & scriptDir & "\LEHA_AirLink.vbs""", 0, False
    WScript.Quit 0
End If

argList = ""
For i = 0 To args.Count - 1
    argList = argList & " """ & args(i) & """"
Next

On Error Resume Next
shell.CurrentDirectory = scriptDir

If shell.Run("cmd /c where pythonw >nul 2>&1", 0, True) = 0 Then
    pyCmd = "pythonw"
ElseIf shell.Run("cmd /c where pyw >nul 2>&1", 0, True) = 0 Then
    pyCmd = "pyw -3"
Else
    pyCmd = "python"
End If

shell.Run pyCmd & " """ & mainScript & """ --share" & argList, 0, False
