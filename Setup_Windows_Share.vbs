' Installs LEHA AirLink Desktop Shortcut, Explorer Right-Click Menu, and Windows SendTo entry with official .ico
Option Explicit

Dim shell, fso, scriptDir, desktopDir, sendToDir, iconPath, shareVbs, launchVbs, shortcut, regCmd
Set shell = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")

scriptDir = fso.GetParentFolderName(WScript.ScriptFullName)
desktopDir = shell.SpecialFolders("Desktop")
sendToDir = shell.SpecialFolders("SendTo")
iconPath = scriptDir & "\assets\leha_airlink.ico"
shareVbs = scriptDir & "\Share_Handler.vbs"
launchVbs = scriptDir & "\LEHA_AirLink.vbs"

' 1. Desktop shortcut with official .ico
Set shortcut = shell.CreateShortcut(desktopDir & "\LEHA AirLink.lnk")
shortcut.TargetPath = "wscript.exe"
shortcut.Arguments = """" & launchVbs & """"
shortcut.WorkingDirectory = scriptDir
shortcut.IconLocation = iconPath & ",0"
shortcut.Description = "LEHA AirLink v1.0.0 - LAN Transfer & Mobile Bridge"
shortcut.Save

' 2. Windows SendTo shortcut (supports multi-selecting multiple files -> Right-click -> Send to -> LEHA AirLink)
Set shortcut = shell.CreateShortcut(sendToDir & "\LEHA AirLink.lnk")
shortcut.TargetPath = "wscript.exe"
shortcut.Arguments = """" & shareVbs & """"
shortcut.WorkingDirectory = scriptDir
shortcut.IconLocation = iconPath & ",0"
shortcut.Description = "Send files via LEHA AirLink"
shortcut.Save

' 3. HKCU Explorer Right-click context menu for files and folders (no UAC needed)
regCmd = "wscript.exe """ & shareVbs & """ ""%1"""
shell.RegWrite "HKCU\Software\Classes\*\shell\LEHAAirLink\", "Gửi nhanh qua LEHA AirLink", "REG_SZ"
shell.RegWrite "HKCU\Software\Classes\*\shell\LEHAAirLink\MUIVerb", "Gửi nhanh qua LEHA AirLink", "REG_SZ"
shell.RegWrite "HKCU\Software\Classes\*\shell\LEHAAirLink\Icon", iconPath, "REG_SZ"
shell.RegWrite "HKCU\Software\Classes\*\shell\LEHAAirLink\command\", regCmd, "REG_SZ"

shell.RegWrite "HKCU\Software\Classes\Directory\shell\LEHAAirLink\", "Gửi nhanh qua LEHA AirLink", "REG_SZ"
shell.RegWrite "HKCU\Software\Classes\Directory\shell\LEHAAirLink\MUIVerb", "Gửi nhanh qua LEHA AirLink", "REG_SZ"
shell.RegWrite "HKCU\Software\Classes\Directory\shell\LEHAAirLink\Icon", iconPath, "REG_SZ"
shell.RegWrite "HKCU\Software\Classes\Directory\shell\LEHAAirLink\command\", regCmd, "REG_SZ"

MsgBox "LEHA AirLink v1.0.0 integration installed:" & vbCrLf & _
       "- Desktop shortcut with LEHA icon" & vbCrLf & _
       "- Right-click menu: Gui nhanh qua LEHA AirLink" & vbCrLf & _
       "- Send to (Gui toi) -> LEHA AirLink", vbInformation, "LEHA AirLink v1.0.0"
