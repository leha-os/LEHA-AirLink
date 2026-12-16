' Creates a Windows Desktop shortcut for LEHA AirLink with the official icon
Option Explicit

Dim shell, fso, scriptDir, desktopDir, shortcut
Set shell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")

scriptDir = fso.GetParentFolderName(WScript.ScriptFullName)
desktopDir = shell.SpecialFolders("Desktop")

Set shortcut = shell.CreateShortcut(desktopDir & "\LEHA AirLink.lnk")
shortcut.TargetPath = "wscript.exe"
shortcut.Arguments = """" & scriptDir & "\LEHA_AirLink.vbs"""
shortcut.WorkingDirectory = scriptDir
shortcut.IconLocation = scriptDir & "\assets\leha_airlink.ico,0"
shortcut.Description = "LEHA AirLink v1.0.0 - LAN File Transfer & Mobile Bridge"
shortcut.Save

MsgBox "Desktop shortcut 'LEHA AirLink' has been created.", vbInformation, "LEHA AirLink v1.0.0"
