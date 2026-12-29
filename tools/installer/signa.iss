; Установщик службы Signa (Inno Setup 6.7+). Собирается только через build-installer.ps1 — он готовит StageDir
; (служба, pgsql, app\signa-tsd.apk + version.json) и передаёт AppVersion/StageDir/OutputDir.
; Тексты — в lang\*.isl (UTF-8 с BOM): здесь только код, ADR-0003. Решения — docs/adr/0008-installer.md.

#ifndef AppVersion
  #error AppVersion is not defined: run build-installer.ps1
#endif
#ifndef StageDir
  #error StageDir is not defined: run build-installer.ps1
#endif
#ifndef OutputDir
  #define OutputDir "out"
#endif
; Только для проверки кода без прав администратора (см. README, «Проверка»): установщик всегда admin.
#ifndef Privileges
  #define Privileges "admin"
#endif

#define ServiceName "Signa"
#define PanelPort "7080"
#define ApiPort "7443"
#define PgPort "7432"

[Setup]
; AppId не менять: по нему новая версия находит старую (обновление на месте) и запись «Установка и удаление программ».
AppId={{6B0E5C7A-3F1D-4E8B-9A57-2C4D8E1F9B30}
AppName=Signa
AppVersion={#AppVersion}
AppVerName=Signa {#AppVersion}
AppPublisher=Viant
VersionInfoVersion={#AppVersion}
VersionInfoProductName=Signa
DefaultDirName={autopf}\Signa
DisableDirPage=yes
DisableProgramGroupPage=yes
DisableReadyPage=no
ShowLanguageDialog=yes
UsePreviousLanguage=no
LanguageDetectionMethod=none
PrivilegesRequired={#Privileges}
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
; Windows 10 1809 / Server 2019 и новее (как .NET 10).
MinVersion=10.0.17763
Compression=lzma2/ultra64
SolidCompression=yes
LZMAUseSeparateProcess=yes
LZMANumBlockThreads=4
; Службу останавливает и запускает [Code]: перезапуск приложений Restart Manager-ом здесь не нужен.
CloseApplications=no
RestartApplications=no
SetupLogging=yes
WizardStyle=modern
UninstallDisplayName=Signa
UninstallDisplayIcon={sys}\shell32.dll,13
OutputDir={#OutputDir}
OutputBaseFilename=Signa-Setup-{#AppVersion}
; Повторяемая сборка: время в архиве — время файлов StageDir (их выставляет build-installer.ps1).
TimeStampsInUTC=yes

[Languages]
Name: "ru"; MessagesFile: "compiler:Languages\Russian.isl,lang\ru.isl"
Name: "uz"; MessagesFile: "compiler:Default.isl,lang\uz.isl"
Name: "en"; MessagesFile: "compiler:Default.isl,lang\en.isl"

[InstallDelete]
; Обновление: убрать файлы старой версии, которых нет в новой (служба .NET и PostgreSQL кладутся целиком).
; appsettings.json не трогаем — это настройки клиента.
Type: filesandordirs; Name: "{app}\pgsql"
Type: filesandordirs; Name: "{app}\app"
Type: filesandordirs; Name: "{app}\ru"
Type: filesandordirs; Name: "{app}\uz"
Type: filesandordirs; Name: "{app}\en"
Type: files; Name: "{app}\*.dll"

[Files]
Source: "{#StageDir}\*"; Excludes: "\appsettings.json"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
; Настройки: только при первой установке. Значения по умолчанию есть в коде службы, поэтому новые ключи
; новой версии работают и без правки файла. Язык из мастера записывается в DefaultLanguage (см. [Code]).
Source: "{#StageDir}\appsettings.json"; DestDir: "{app}"; Flags: onlyifdoesntexist

[Icons]
; Ярлык открывает панель в браузере. QR подключения и скачивания приложения панель строит по сетевым адресам
; компьютера, поэтому localhost здесь подходит.
Name: "{autoprograms}\Signa"; Filename: "http://localhost:{#PanelPort}/"; Comment: "{cm:ShortcutComment}"

[Run]
Filename: "http://localhost:{#PanelPort}/setup"; Description: "{cm:OpenPanel}"; Flags: shellexec postinstall nowait skipifsilent

[Code]
var
  AppSettingsExisted: Boolean;
  ServiceWasStopped: Boolean;
  InstallDone: Boolean;
  CapturedText: String;

function Sys(const Name: String): String;
begin
  Result := ExpandConstant('{sys}\' + Name);
end;

procedure CaptureLine(const S: String; const Error, FirstLine: Boolean);
begin
  CapturedText := CapturedText + S + #13#10;
end;

{ Запуск утилиты без окна; вывод — в журнал установки и в CapturedText. }
function Run(const Exe, Params: String; var Output: String): Integer;
var
  Code: Integer;
begin
  CapturedText := '';
  Log('> ' + Exe + ' ' + Params);
  if not ExecAndLogOutput(Exe, Params, '', SW_HIDE, ewWaitUntilTerminated, Code, @CaptureLine) then
    Code := -1;
  Output := CapturedText;
  Log('  exit ' + IntToStr(Code));
  Result := Code;
end;

function RunQuiet(const Exe, Params: String): Integer;
var
  Ignored: String;
begin
  Result := Run(Exe, Params, Ignored);
end;

function ServiceExists: Boolean;
begin
  { 1060 = ERROR_SERVICE_DOES_NOT_EXIST }
  Result := RunQuiet(Sys('sc.exe'), 'query {#ServiceName}') = 0;
end;

{ Состояние из вывода sc query: слова RUNNING/STOPPED не переводятся в локализованной Windows. }
function ServiceState: String;
var
  Output: String;
begin
  Result := '';
  if Run(Sys('sc.exe'), 'query {#ServiceName}', Output) <> 0 then exit;
  if Pos('STOP_PENDING', Output) > 0 then Result := 'STOP_PENDING'
  else if Pos('START_PENDING', Output) > 0 then Result := 'START_PENDING'
  else if Pos('STOPPED', Output) > 0 then Result := 'STOPPED'
  else if Pos('RUNNING', Output) > 0 then Result := 'RUNNING'
  else Result := 'OTHER';
end;

function WaitServiceState(const Wanted: String; Seconds: Integer): Boolean;
var
  I: Integer;
begin
  for I := 1 to Seconds * 2 do
  begin
    if ServiceState = Wanted then
    begin
      Result := True;
      exit;
    end;
    Sleep(500);
  end;
  Result := ServiceState = Wanted;
end;

{ Остановка службы: она сама останавливает PostgreSQL (pg_ctl stop -m fast), ждём до 2 минут. }
function StopService: Boolean;
begin
  Result := True;
  if not ServiceExists then exit;
  if ServiceState = 'STOPPED' then exit;
  RunQuiet(Sys('sc.exe'), 'stop {#ServiceName}');
  Result := WaitServiceState('STOPPED', 120);
  if Result then ServiceWasStopped := True;
end;

function DataRoot: String;
begin
  Result := ExpandConstant('{commonappdata}\Signa');
end;

{ PostgreSQL, оставшийся без службы (служба была убита), держит порт 7432 и файлы pgsql — останавливаем его. }
procedure StopOrphanPostgres;
var
  PgCtl: String;
begin
  PgCtl := ExpandConstant('{app}\pgsql\bin\pg_ctl.exe');
  if FileExists(PgCtl) and FileExists(DataRoot + '\pgdata\postmaster.pid') then
    RunQuiet(PgCtl, 'stop -D "' + DataRoot + '\pgdata" -m fast -w -t 60');
end;

function PortName(const Port: String): String;
begin
  if Port = '{#PanelPort}' then Result := CustomMessage('PortPanel')
  else if Port = '{#ApiPort}' then Result := CustomMessage('PortApi')
  else Result := CustomMessage('PortDb');
end;

{ Имя процесса по PID через tasklist (CSV: "name.exe","1234",...). }
function ProcessName(const Pid: String): String;
var
  Output: String;
  P: Integer;
begin
  Result := '';
  if Run(Sys('tasklist.exe'), '/FI "PID eq ' + Pid + '" /FO CSV /NH', Output) <> 0 then exit;
  if (Length(Output) > 1) and (Output[1] = '"') then
  begin
    Delete(Output, 1, 1);
    P := Pos('"', Output);
    if P > 1 then Result := Copy(Output, 1, P - 1);
  end;
end;

{ Слова строки через пробелы. }
function Words(const Line: String): TArrayOfString;
var
  S: String;
  P, N: Integer;
begin
  S := Trim(Line);
  N := 0;
  SetArrayLength(Result, 0);
  while S <> '' do
  begin
    P := Pos(' ', S);
    if P = 0 then P := Length(S) + 1;
    SetArrayLength(Result, N + 1);
    Result[N] := Copy(S, 1, P - 1);
    N := N + 1;
    S := Trim(Copy(S, P, Length(S)));
  end;
end;

function EndsWith(const S, Suffix: String): Boolean;
begin
  Result := (Length(S) >= Length(Suffix)) and (Copy(S, Length(S) - Length(Suffix) + 1, Length(Suffix)) = Suffix);
end;

{ PID процесса, слушающего порт (netstat -ano), или '' — порт свободен. Строка: «TCP  0.0.0.0:7080  0.0.0.0:0  LISTENING  1234»;
  слово LISTENING в локализованной Windows бывает переведено, поэтому слушающий сокет узнаём по удалённому адресу :0. }
function ListeningPid(const Netstat, Port: String): String;
var
  L, Line: String;
  W: TArrayOfString;
  P: Integer;
begin
  Result := '';
  L := Netstat;
  StringChangeEx(L, #13#10, #10, True);
  while L <> '' do
  begin
    P := Pos(#10, L);
    if P = 0 then P := Length(L) + 1;
    Line := Copy(L, 1, P - 1);
    Delete(L, 1, P);
    W := Words(Line);
    if (GetArrayLength(W) = 5) and (CompareText(Copy(W[0], 1, 3), 'TCP') = 0) and EndsWith(W[1], ':' + Port)
       and ((W[2] = '0.0.0.0:0') or (W[2] = '[::]:0')) then
    begin
      Result := W[4];
      exit;
    end;
  end;
end;

{ Порт в диапазоне, зарезервированном Windows (Hyper-V, WinNAT, Docker): «netsh int ipv4 show excludedportrange». }
function ExcludedRange(const Ranges: String; Port: Integer): String;
var
  L, Line, A, B: String;
  P, Lo, Hi: Integer;
begin
  Result := '';
  L := Ranges;
  StringChangeEx(L, #13#10, #10, True);
  while Length(L) > 0 do
  begin
    P := Pos(#10, L);
    if P = 0 then P := Length(L) + 1;
    Line := Trim(Copy(L, 1, P - 1));
    Delete(L, 1, P);
    P := Pos(' ', Line);
    if P > 0 then
    begin
      A := Copy(Line, 1, P - 1);
      B := Trim(Copy(Line, P, Length(Line)));
      P := Pos(' ', B);
      if P > 0 then B := Copy(B, 1, P - 1);
      Lo := StrToIntDef(A, -1);
      Hi := StrToIntDef(B, -1);
      if (Lo > 0) and (Hi >= Lo) and (Port >= Lo) and (Port <= Hi) then
      begin
        Result := A + '-' + B;
        exit;
      end;
    end;
  end;
end;

{ Проверка портов 7080/7443/7432 после остановки старой службы: занят — понятный текст, установка не идёт. }
function CheckPorts: String;
var
  Netstat, V6, Ranges, Pid, Name, Range, Lines: String;
  Ports: TArrayOfString;
  I: Integer;
begin
  Result := '';
  Lines := '';
  SetArrayLength(Ports, 3);
  Ports[0] := '{#PanelPort}';
  Ports[1] := '{#ApiPort}';
  Ports[2] := '{#PgPort}';
  Run(Sys('netstat.exe'), '-ano -p TCP', Netstat);
  Run(Sys('netstat.exe'), '-ano -p TCPv6', V6);
  Netstat := Netstat + #13#10 + V6;
  Run(Sys('netsh.exe'), 'int ipv4 show excludedportrange protocol=tcp', Ranges);
  for I := 0 to GetArrayLength(Ports) - 1 do
  begin
    Pid := ListeningPid(Netstat, Ports[I]);
    if Pid <> '' then
    begin
      Name := ProcessName(Pid);
      if Name = '' then Name := FmtMessage(CustomMessage('ProcessPid'), [Pid])
      else Name := Name + ' (PID ' + Pid + ')';
      Lines := Lines + FmtMessage(CustomMessage('PortBusyLine'), [Ports[I], PortName(Ports[I]), Name]) + #13#10;
    end
    else
    begin
      Range := ExcludedRange(Ranges, StrToInt(Ports[I]));
      if Range <> '' then
        Lines := Lines + FmtMessage(CustomMessage('PortExcludedLine'), [Ports[I], PortName(Ports[I]), Range]) + #13#10;
    end;
  end;
  if Lines <> '' then
    Result := CustomMessage('PortsBusyHead') + #13#10#13#10 + Lines + #13#10 + CustomMessage('PortsBusyTail');
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  Result := '';
  AppSettingsExisted := FileExists(ExpandConstant('{app}\appsettings.json'));
  if not StopService then
  begin
    Result := CustomMessage('ServiceStopFailed');
    exit;
  end;
  StopOrphanPostgres;
  Result := CheckPorts;
  Log('Port check: ' + Result);
end;

{ Язык мастера → Signa:DefaultLanguage (ADR-0003). Только при первой установке: при обновлении настройки клиента не трогаем. }
procedure WriteDefaultLanguage;
var
  F: String;
  S: AnsiString;
  U: String;
begin
  F := ExpandConstant('{app}\appsettings.json');
  if not LoadStringFromFile(F, S) then exit;
  U := String(S);
  if StringChangeEx(U, '"DefaultLanguage": "ru"', '"DefaultLanguage": "' + ActiveLanguage + '"', True) > 0 then
    SaveStringToFile(F, AnsiString(U), False);
end;

{ Папка данных: SYSTEM и Администраторы — полный доступ, учётная запись службы — изменение. Обычные пользователи
  компьютера базу, бэкапы и журналы не читают (в ProgramData по умолчанию читают все). }
procedure SecureDataRoot;
begin
  ForceDirectories(DataRoot);
  RunQuiet(Sys('icacls.exe'), '"' + DataRoot + '" /inheritance:r /grant:r *S-1-5-18:(OI)(CI)F *S-1-5-32-544:(OI)(CI)F "NT SERVICE\{#ServiceName}:(OI)(CI)M" /Q');
  { Папку секретов служба создаёт без наследования: учётной записи службы нужен явный доступ, если её создала
    служба под другой учётной записью (ручная установка до установщика). }
  if DirExists(DataRoot + '\secrets') then
    RunQuiet(Sys('icacls.exe'), '"' + DataRoot + '\secrets" /grant "NT SERVICE\{#ServiceName}:(OI)(CI)F" /Q');
end;

function RegisterService: Boolean;
var
  Bin, Common: String;
begin
  Bin := '"\"' + ExpandConstant('{app}\Signa.Service.exe') + '\""';
  { Виртуальная учётная запись NT SERVICE\Signa: без пароля, без прав администратора (ADR-0008). }
  Common := 'binPath= ' + Bin + ' start= auto obj= "NT SERVICE\{#ServiceName}" DisplayName= "Signa"';
  if ServiceExists then
    Result := RunQuiet(Sys('sc.exe'), 'config {#ServiceName} ' + Common) = 0
  else
    Result := RunQuiet(Sys('sc.exe'), 'create {#ServiceName} ' + Common) = 0;
  if not Result then exit;
  RunQuiet(Sys('sc.exe'), 'description {#ServiceName} "' + CustomMessage('ServiceDescription') + '"');
  { Перезапуск при сбое: 5 с, 15 с, 1 мин; счётчик сбрасывается через сутки. failureflag 1 — и при остановке с ошибкой. }
  RunQuiet(Sys('sc.exe'), 'failure {#ServiceName} reset= 86400 actions= restart/5000/restart/15000/restart/60000');
  RunQuiet(Sys('sc.exe'), 'failureflag {#ServiceName} 1');
  RunQuiet(Sys('sc.exe'), 'sidtype {#ServiceName} unrestricted');
end;

procedure RemoveFirewallRules;
begin
  RunQuiet(Sys('netsh.exe'), 'advfirewall firewall delete rule name="Signa Panel"');
  RunQuiet(Sys('netsh.exe'), 'advfirewall firewall delete rule name="Signa TSD API"');
  { Правило тестового пакета tools/portable/start.cmd. }
  RunQuiet(Sys('netsh.exe'), 'advfirewall firewall delete rule name="Signa"');
end;

{ Правила для всех профилей (сеть склада часто определяется как «Общественная»), только для Signa.Service.exe.
  Панель — только с адресов локальной сети и VPN (как NetworkFilter службы); API ТСД — отовсюду (ADR-0005). }
procedure AddFirewallRules;
var
  Prog: String;
begin
  RemoveFirewallRules;
  Prog := ' program="' + ExpandConstant('{app}\Signa.Service.exe') + '" enable=yes profile=any';
  RunQuiet(Sys('netsh.exe'), 'advfirewall firewall add rule name="Signa Panel" dir=in action=allow protocol=TCP localport={#PanelPort}' +
    ' remoteip=localsubnet,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,169.254.0.0/16,100.64.0.0/10,fe80::/10,fc00::/7' + Prog);
  RunQuiet(Sys('netsh.exe'), 'advfirewall firewall add rule name="Signa TSD API" dir=in action=allow protocol=TCP localport={#ApiPort}' + Prog);
end;

procedure SetStatus(const Key: String);
begin
  WizardForm.StatusLabel.Caption := CustomMessage(Key);
  WizardForm.Refresh;
end;

procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep <> ssPostInstall then exit;
  if not AppSettingsExisted then WriteDefaultLanguage;

  SetStatus('StatusService');
  if not RegisterService then
  begin
    SuppressibleMsgBox(CustomMessage('ServiceCreateFailed'), mbCriticalError, MB_OK, IDOK);
    exit;
  end;
  SecureDataRoot;

  SetStatus('StatusFirewall');
  AddFirewallRules;

  SetStatus('StatusStarting');
  RunQuiet(Sys('sc.exe'), 'start {#ServiceName}');
  if not WaitServiceState('RUNNING', 60) then
    SuppressibleMsgBox(FmtMessage(CustomMessage('ServiceStartFailed'), [DataRoot + '\logs']), mbError, MB_OK, IDOK);
  InstallDone := True;
end;

{ Отменили установку после остановки старой службы — запускаем её обратно. }
procedure DeinitializeSetup;
begin
  if ServiceWasStopped and not InstallDone and ServiceExists then
    RunQuiet(Sys('sc.exe'), 'start {#ServiceName}');
end;

{ ---------- Удаление ---------- }

var
  DeleteData: Boolean;

function HasParam(const Name: String): Boolean;
var
  I: Integer;
begin
  Result := False;
  for I := 1 to ParamCount do
    if CompareText(ParamStr(I), Name) = 0 then Result := True;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then
  begin
    { Данные удаляются только по явному выбору: «Нет» — кнопка по умолчанию; в тихом режиме — ключ /DELETEDATA. }
    if UninstallSilent then
      DeleteData := HasParam('/DELETEDATA')
    else
      DeleteData := MsgBox(FmtMessage(CustomMessage('DeleteDataAsk'), [DataRoot]), mbConfirmation, MB_YESNO or MB_DEFBUTTON2) = IDYES;

    if ServiceExists then
    begin
      RunQuiet(Sys('sc.exe'), 'stop {#ServiceName}');
      WaitServiceState('STOPPED', 120);
    end;
    StopOrphanPostgres;
    RunQuiet(Sys('sc.exe'), 'delete {#ServiceName}');
    RemoveFirewallRules;
  end;
  if (CurUninstallStep = usPostUninstall) and DeleteData then
    DelTree(DataRoot, True, True, True);
end;
