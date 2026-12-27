[Setup]
AppName=LEHA AirLink
AppVersion=1.4.2
AppPublisher=LEHA
AppCopyright=Copyright (c) 2026 Le Ha
LicenseFile=..\LICENSE
DefaultDirName={autopf}\LEHA_AirLink
DefaultGroupName=LEHA AirLink
DisableProgramGroupPage=yes
OutputDir=..\dist_setup
OutputBaseFilename=LEHA_AirLink_Setup
SetupIconFile=..\assets\leha_airlink.ico
Compression=lzma2
SolidCompression=yes
PrivilegesRequired=lowest

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Additional tasks:"
Name: "startup"; Description: "Start LEHA AirLink silently in the system tray at login (recommended for instant wake-up)"; GroupDescription: "Additional tasks:"
Name: "contextmenu"; Description: "Add 'Send with LEHA AirLink' to Windows Explorer right-click menu"; GroupDescription: "Additional tasks:"

[Files]
Source: "..\dist\LEHA_AirLink\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\LEHA AirLink"; Filename: "{app}\LEHA_AirLink.exe"
Name: "{autodesktop}\LEHA AirLink"; Filename: "{app}\LEHA_AirLink.exe"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "LEHAAirLink"; ValueData: """{app}\LEHA_AirLink.exe"" --minimized"; Flags: uninsdeletevalue; Tasks: startup
Root: HKCU; Subkey: "Software\Classes\*\shell\LEHAAirLink"; ValueType: string; ValueName: ""; ValueData: "Send with LEHA AirLink"; Flags: uninsdeletekey; Tasks: contextmenu
Root: HKCU; Subkey: "Software\Classes\*\shell\LEHAAirLink"; ValueType: string; ValueName: "Icon"; ValueData: "{app}\LEHA_AirLink.exe"; Tasks: contextmenu
Root: HKCU; Subkey: "Software\Classes\*\shell\LEHAAirLink\command"; ValueType: string; ValueName: ""; ValueData: """{app}\LEHA_AirLink.exe"" --share ""%1"""; Tasks: contextmenu
Root: HKCU; Subkey: "Software\Classes\Directory\shell\LEHAAirLink"; ValueType: string; ValueName: ""; ValueData: "Send with LEHA AirLink"; Flags: uninsdeletekey; Tasks: contextmenu
Root: HKCU; Subkey: "Software\Classes\Directory\shell\LEHAAirLink"; ValueType: string; ValueName: "Icon"; ValueData: "{app}\LEHA_AirLink.exe"; Tasks: contextmenu
Root: HKCU; Subkey: "Software\Classes\Directory\shell\LEHAAirLink\command"; ValueType: string; ValueName: ""; ValueData: """{app}\LEHA_AirLink.exe"" --share ""%1"""; Tasks: contextmenu

[Run]
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""LEHA AirLink UDP 53410"" dir=in action=allow protocol=UDP localport=53410"; Flags: runhidden; Check: IsAdminInstallMode
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""LEHA AirLink TCP 53411-53413"" dir=in action=allow protocol=TCP localport=53411-53413"; Flags: runhidden; Check: IsAdminInstallMode
Filename: "{app}\LEHA_AirLink.exe"; Description: "Launch LEHA AirLink"; Flags: nowait postinstall skipifsilent
