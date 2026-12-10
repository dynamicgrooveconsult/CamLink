; Inno Setup script – built by .github/workflows/build-hub-windows.yml
#define AppName "Groove CamLink Hub"
#define AppVer  "0.2.0"

[Setup]
AppId={{6D0B4E1A-6C61-4B54-9E10-47A2C0E1A001}
AppName={#AppName}
AppVersion={#AppVer}
AppPublisher=Groove
DefaultDirName={autopf}\GrooveCamLinkHub
DefaultGroupName={#AppName}
OutputDir=output
OutputBaseFilename=GrooveCamLinkHub-Setup
Compression=lzma2
SolidCompression=yes
PrivilegesRequired=admin
ArchitecturesInstallIn64BitMode=x64compatible
WizardStyle=modern

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Shortcuts:"

[Files]
Source: "..\dist\GrooveHub\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[Icons]
Name: "{group}\{#AppName}"; Filename: "{app}\GrooveHub.exe"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\GrooveHub.exe"; Tasks: desktopicon

[Run]
; let phones reach the hub on your private network (control port 8765, SRT/SRTLA inputs, TCP/UDP from phones)
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""Groove CamLink Hub"" dir=in action=allow program=""{app}\GrooveHub.exe"" enable=yes profile=any"; Flags: runhidden
Filename: "{app}\GrooveHub.exe"; Description: "Start Groove CamLink Hub now"; Flags: postinstall nowait skipifsilent

[UninstallRun]
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""Groove CamLink Hub"""; Flags: runhidden
