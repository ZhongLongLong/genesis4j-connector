; Inno Setup 6.3+ (Unicode). build.ps1 supplies the image, version and output name.
[Setup]
AppId=Zacye.GenesisConnector
AppName=拼板助手 · Genesis 连接器
AppVersion={#AppVersion}
AppPublisher=Zacye
DefaultDirName={localappdata}\Programs\Zacye\GenesisConnector
DisableDirPage=yes
DisableProgramGroupPage=yes
DisableWelcomePage=yes
DisableReadyPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible and not arm64
MinVersion=10.0
WizardStyle=modern
OutputBaseFilename={#SetupName}
UninstallDisplayIcon={app}\GenesisConnector.exe
Compression=lzma2
SolidCompression=yes
AppMutex=Local\Zacye.GenesisConnector
CloseApplications=no
RestartApplications=no
UsePreviousTasks=yes

[Tasks]
Name: "desktop"; Description: "在桌面创建快捷方式"
Name: "autostart"; Description: "登录 Windows 后自动运行连接器（推荐）"

[Files]
Source: "{#ImageDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{userprograms}\Genesis 连接器"; Filename: "{app}\GenesisConnector.exe"; WorkingDir: "{app}"
Name: "{userdesktop}\Genesis 连接器"; Filename: "{app}\GenesisConnector.exe"; WorkingDir: "{app}"; Tasks: desktop
Name: "{userstartup}\Genesis 连接器"; Filename: "{app}\GenesisConnector.exe"; WorkingDir: "{app}"; Tasks: autostart

[InstallDelete]
Type: files; Name: "{userstartup}\Genesis 连接器.lnk"; Tasks: not autostart
Type: files; Name: "{userdesktop}\Genesis 连接器.lnk"; Tasks: not desktop

[Run]
Filename: "{app}\GenesisConnector.exe"; WorkingDir: "{app}"; Description: "启动 Genesis 连接器"; Flags: postinstall nowait skipifsilent

[Messages]
SetupAppTitle=安装
SetupWindowTitle=安装 %1
SetupAppRunningError=%1 正在运行。请等待任务完成，从托盘安全退出后再继续安装。
UninstallAppRunningError=%1 正在运行。请等待任务完成，从托盘安全退出后再卸载。
ButtonNext=安装
ButtonInstall=安装
ButtonCancel=取消
ButtonFinish=完成
WizardSelectTasks=安装 Genesis 连接器
SelectTasksDesc=为当前 Windows 用户安装，已内置 Java 运行环境。
SelectTasksLabel2=请使用运行 Genesis 10 的 Windows 账户安装。确认以下选项后点击「安装」。
WizardInstalling=正在安装
InstallingLabel=正在安装 [name]，请稍候。
StatusExtractFiles=正在复制程序文件…
StatusCreateIcons=正在创建快捷方式…
FinishedHeadingLabel=安装完成
FinishedLabel=首次打开时请核对 Gateway、登录会话和拼板助手地址。配置完成后，连接器将在系统托盘运行。
FinishedLabelNoIcons=安装完成。请使用当前账户启动连接器。
ClickFinish=点击「完成」退出安装程序。
