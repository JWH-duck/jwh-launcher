; JWH 启动器 Windows 安装包脚本
; 用法：ISCC.exe tools\setup-jwh.iss
; 产物：dist-installer\JWH-Launcher-Setup-<版本>.exe
; 说明：安装到用户目录（免管理员），因为启动器自更新需要写入 exe 所在目录。

#define AppName "JWH 启动器"
#define AppVersion "1.0.47"
#define AppExe "JWH-Launcher.exe"
#define StageDir "C:\Users\33095\AppData\Local\Temp\jwh-pack-dist\JWH-Launcher"
#define OutDir "C:\Users\33095\Doubao\chats\2026-10-21\new-chat\dist-installer"

[Setup]
AppId={{B7E4C1A2-9D31-4F6E-8A57-2C4D9E1B7F03}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
VersionInfoVersion=1.0.47.0
VersionInfoCompany=JWH
VersionInfoDescription={#AppName} 安装程序
VersionInfoProductName={#AppName}
VersionInfoProductVersion={#AppVersion}
AppPublisher=JWH
AppPublisherURL=https://jwhl.top
AppSupportURL=https://jwhl.top
AppUpdatesURL=https://jwhl.top
DefaultDirName={localappdata}\Programs\JWH-Launcher
DefaultGroupName=JWH 启动器
DisableProgramGroupPage=yes
DisableDirPage=no
; 固定“仅当前用户”安装：启动器自更新要写 exe 所在目录，装到 Program Files 会导致更新失败，
; 因此不提供“为所有人安装”的分叉，玩家一路下一步即可，也不需要管理员权限。
PrivilegesRequired=lowest
OutputDir={#OutDir}
OutputBaseFilename=JWH-Launcher-Setup-{#AppVersion}
SetupIconFile={#StageDir}\app\icon.ico
UninstallDisplayIcon={app}\{#AppExe}
UninstallDisplayName={#AppName}
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
CloseApplications=yes
RestartApplications=no
AllowNoIcons=yes
ShowLanguageDialog=no
SetupLogging=yes
; 安装包引导层用原生 64 位：被精简过、32 位兼容层（WoW64）缺失的 Windows 上，
; 32 位安装程序会直接被系统弹「此应用无法在你的电脑上运行」，连安装界面都进不去。
UseSetupLdr=x64

[Languages]
Name: "zh"; MessagesFile: "compiler:Languages\ChineseSimplified.isl"

[CustomMessages]
zh.WelcomeLabel1=欢迎安装 [name]
zh.WelcomeLabel2=安装 [name:AppName] 到你的电脑。%n%n这是完整安装版：装好后桌面和开始菜单都会有快捷方式，之后版本更新由启动器自己完成。%n%n如果只想免安装使用，可以到官网下载压缩包版本。
zh.FinishedHeadingLabel=安装完成
zh.FinishedLabelNoIcons=[name:AppName] 已安装完成。
zh.RunEntryLabel=立即启动 JWH 启动器

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务："; Flags: checkedonce

[Files]
Source: "{#StageDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\JWH 启动器"; Filename: "{app}\{#AppExe}"; WorkingDir: "{app}"
Name: "{group}\卸载 JWH 启动器"; Filename: "{uninstallexe}"
Name: "{autodesktop}\JWH 启动器"; Filename: "{app}\{#AppExe}"; WorkingDir: "{app}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExe}"; Description: "{cm:RunEntryLabel}"; WorkingDir: "{app}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
Type: filesandordirs; Name: "{app}\.jwh-update"
Type: files; Name: "{app}\jwh-update.bat"
Type: files; Name: "{app}\jwh-update.vbs"
Type: files; Name: "{app}\update-url.txt"
Type: files; Name: "{app}\jwh-avatar.log"

[Code]
// 玩家反馈“提示此应用无法在你的电脑上运行”——那是 Windows 在 exe 加载阶段就拒绝，
// Java 根本不会启动，启动器自己的日志/兜底提示都抓不到。所以判断放到安装阶段，
// 用中文说清楚到底缺什么，而不是装完双击只看到系统那句冷冰冰的话。

// 真实的 CPU 架构：在 64 位系统上跑 32 位安装程序时，PROCESSOR_ARCHITECTURE 会被伪装成 x86，
// 真实值在 PROCESSOR_ARCHITEW6432（AMD64 / ARM64）。
function RealArch(): String;
var
  A, B: String;
begin
  B := Uppercase(Trim(GetEnv('PROCESSOR_ARCHITEW6432')));
  A := Uppercase(Trim(GetEnv('PROCESSOR_ARCHITECTURE')));
  if B <> '' then
    Result := B
  else
    Result := A;
end;

function InitializeSetup(): Boolean;
var
  Arch: String;
  R: Integer;
begin
  Result := True;
  Arch := RealArch();

  // 纯 32 位系统：本启动器是 64 位 x64 程序 + 64 位 Java 运行时，装上也跑不起来，直接拦。
  if (Arch = 'X86') or (Arch = 'IA64') then
  begin
    MsgBox('检测到你的 Windows 是 32 位系统。' + #13#10 + #13#10 +
      'JWH 启动器是 64 位程序，需要 64 位的 Windows 10 / Windows 11。' + #13#10 +
      '在 32 位系统上双击会一直提示“此应用无法在你的电脑上运行”，这不是系统版本不兼容。' + #13#10 + #13#10 +
      '解决方式：换成 64 位系统的电脑，或先把系统重装为 64 位版本。',
      mbCriticalError, MB_OK);
    Result := False;
    Exit;
  end;

  // ARM64（骁龙 / 高通处理器）：Win11 ARM64 自带 x64 模拟，多数情况能跑；
  // 但个别机器关掉了模拟或系统版本较早，就会弹“此应用无法在你的电脑上运行”。先说明再决定。
  if Pos('ARM64', Arch) > 0 then
  begin
    R := MsgBox('检测到你的电脑是 ARM64 架构（骁龙 / 高通处理器的笔记本或平板）。' + #13#10 + #13#10 +
      '当前安装包是 64 位 x64 版本，需要 Windows 11 的“x64 模拟”能力才能运行。' + #13#10 +
      '如果安装后双击提示“此应用无法在你的电脑上运行”，就是这台机器不能直接运行 x64 程序。' + #13#10 + #13#10 +
      '仍要继续安装吗？（选“否”将退出安装）',
      mbConfirmation, MB_YESNO);
    Result := (R = IDYES);
  end;
end;

// 只检查“本安装目录里的那份”是否在运行：
// 玩家从免安装压缩包转装安装版时，压缩包那份通常在运行，但两者目录不同、互不占用文件，
// 不应该拦。只有真正会被覆盖的同一个目录被占用时才提示关闭。
function IsAppDirInstanceRunning(): Boolean;
var
  ResultCode: Integer;
  Ps1, OutFile, Cmd, AppDir, Body: String;
  Lines: TArrayOfString;
  I: Integer;
begin
  Result := False;
  AppDir := ExpandConstant('{app}');
  Ps1 := ExpandConstant('{tmp}\jwh-check.ps1');
  OutFile := ExpandConstant('{tmp}\jwh-check.txt');

  Body := '$ErrorActionPreference = ''SilentlyContinue''; $root = ''APPROOT''; $hit = Get-Process -Name ''JWH-Launcher'' | Where-Object { $_.Path -and $_.Path.ToLowerInvariant().StartsWith($root) } | Select-Object -First 1; if ($hit) { Write-Output ''RUNNING'' } else { Write-Output ''IDLE'' }';
  StringChangeEx(Body, 'APPROOT', Lowercase(AppDir), True);
  SaveStringToFile(Ps1, Body, False);

  Cmd := '/c powershell -NoProfile -ExecutionPolicy Bypass -File "' + Ps1 + '" > "' + OutFile + '" 2>nul';
  if Exec(ExpandConstant('{cmd}'), Cmd, '', SW_HIDE, ewWaitUntilTerminated, ResultCode) then
    if LoadStringsFromFile(OutFile, Lines) then
      for I := 0 to GetArrayLength(Lines) - 1 do
        if Pos('RUNNING', Lines[I]) > 0 then
          Result := True;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  if IsAppDirInstanceRunning() then
    Result := '这个安装位置里的 JWH 启动器正在运行，请先关闭它（其他位置的启动器不受影响），再点击“下一步”。'
  else
    Result := '';
end;
