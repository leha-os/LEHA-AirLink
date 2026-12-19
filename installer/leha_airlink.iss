[Setup]
AppName=LEHA AirLink
AppVersion=1.3.5
AppPublisher=LEHA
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
Name: "desktopicon"; Description: "Tạo biểu tượng trên Desktop"; GroupDescription: "Tùy chọn bổ sung:"

[Files]
Source: "..\dist\LEHA_AirLink.exe"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{group}\LEHA AirLink"; Filename: "{app}\LEHA_AirLink.exe"
Name: "{autodesktop}\LEHA AirLink"; Filename: "{app}\LEHA_AirLink.exe"; Tasks: desktopicon

[Run]
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""LEHA AirLink UDP 53410"" dir=in action=allow protocol=UDP localport=53410"; Flags: runhidden; Check: IsAdminInstallMode
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""LEHA AirLink TCP 53411-53413"" dir=in action=allow protocol=TCP localport=53411-53413"; Flags: runhidden; Check: IsAdminInstallMode
Filename: "{app}\LEHA_AirLink.exe"; Description: "Mở LEHA AirLink ngay"; Flags: nowait postinstall skipifsilent
