; Windows' setup, made by app/install.mjs with Inno Setup. For the person who runs it alone: no administrator needed.
; It takes away only what it put there itself, so any folder can be chosen.
#define Version GetEnv("TUBEHAUS_VERSION")
#define From GetEnv("TUBEHAUS_FROM")
#define Out GetEnv("TUBEHAUS_OUT")
#define Named GetEnv("TUBEHAUS_NAME")

[Setup]
AppId={{6E0B7C1D-52B4-4C39-9B0E-3D1C7A94F2A8}
AppName=TubeHaus Next
AppVersion={#Version}
AppPublisher=TubeHaus
AppPublisherURL=https://github.com/biolend83/tubehaus
DefaultDirName={localappdata}\Programs\TubeHaus Next
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
SetupIconFile=icon.ico
UninstallDisplayIcon={app}\TubeHaus.exe
CloseApplications=yes
RestartApplications=no
OutputDir={#Out}
OutputBaseFilename={#Named}

[Languages]
Name: "en"; MessagesFile: "compiler:Default.isl"
#define Lang(str Code, str File) FileExists(AddBackslash(CompilerPath) + "Languages\" + File + ".isl") ? "Name: """ + Code + """; MessagesFile: ""compiler:Languages\" + File + ".isl""" : ""
#emit Lang("ko", "Korean")
#emit Lang("ja", "Japanese")
#emit Lang("de", "German")
#emit Lang("fr", "French")
#emit Lang("es", "Spanish")
#emit Lang("it", "Italian")
#emit Lang("pt", "BrazilianPortuguese")
#emit Lang("pl", "Polish")
#emit Lang("ru", "Russian")
#emit Lang("uk", "Ukrainian")
#emit Lang("tr", "Turkish")

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; Flags: unchecked

[Files]
Source: "{#From}\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion

[Icons]
Name: "{autoprograms}\TubeHaus Next"; Filename: "{app}\TubeHaus.exe"
Name: "{autodesktop}\TubeHaus Next"; Filename: "{app}\TubeHaus.exe"; Tasks: desktopicon
; the music window by itself, with its own place on the taskbar (app/window/src/shortcut.rs gives the window the same name)
Name: "{autoprograms}\TubeHaus Music"; Filename: "{app}\TubeHaus.exe"; Parameters: "--music"; IconFilename: "{app}\TubeHaus.exe"; IconIndex: 1; AppUserModelID: "TubeHaus.Music"
Name: "{autodesktop}\TubeHaus Music"; Filename: "{app}\TubeHaus.exe"; Parameters: "--music"; IconFilename: "{app}\TubeHaus.exe"; IconIndex: 1; AppUserModelID: "TubeHaus.Music"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Classes\tubehaus"; ValueType: string; ValueData: "URL:TubeHaus"; Flags: uninsdeletekey
Root: HKCU; Subkey: "Software\Classes\tubehaus"; ValueType: string; ValueName: "URL Protocol"; ValueData: ""
Root: HKCU; Subkey: "Software\Classes\tubehaus\shell\open\command"; ValueType: string; ValueData: """{app}\TubeHaus.exe"" ""%1"""

[Run]
Filename: "{app}\TubeHaus.exe"; Description: "{cm:LaunchProgram,TubeHaus}"; Flags: nowait postinstall skipifsilent
; TubeHaus updated itself (src/update.rs): it comes back
Filename: "{app}\TubeHaus.exe"; Flags: nowait; Check: Updating

[Code]
function Updating: Boolean;
begin
  Result := ExpandConstant('{param:UPDATE|0}') = '1';
end;
