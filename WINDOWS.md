# 拼板助手 · Genesis 连接器 Windows 版

面向 Windows 10 / 11 x64 工作站，使用已能登录 Genesis 10 的交互账户。连接器主动访问拼板助手 AI 后端，无需 SaaS 主服务。EXE 内置 Java 21，不修改系统 Java 和 PATH。仅安装和本地环境检测可以离线，领任务需要能访问 AI。Windows 7、32 位系统和 ARM 不在本版范围。

## 1. 客户首次使用

1. 让现场人员确认没有正在执行的取图、回写或待处理的异常。若 IDE 或 JAR 正在运行连接器，先正常停止，保留原工作目录。**同一工作站只运行一个连接器**，不同目录间的锁无法互相保护。
2. 用日常使用 Genesis 的 Windows 账户双击安装包。按需勾选桌面快捷方式和登录自启。程序按用户安装，完成后打开「Genesis 连接器」。已配置的工作站下次启动会自动连接，可双击托盘图标查看。
3. 首次打开会查找 `GENESIS_DIR`、`GENESIS_EDIR` 及 C 至 F 盘常见的 `genesis`、`genesis10` 目录。核对程序路径，必要时手选已知可信的 `e100\misc\gateway.exe`。如果此前必须通过特定脚本设置环境才能使用 Gateway，请先核对同一 Windows 用户的环境变量。
4. 核对工作目录。已有联调任务需继续使用原来的**绝对目录**，其中保存取图快照和回执。新装默认使用当前用户专属目录。Gateway 输出路径只允许英文字母、数字、点、下划线、短横线和路径分隔符。若用户名含中文或空格，请选择另一个由该账户独占的本地目录，如 `D:\CamData\WS01\work`，确保可写。不要放在 Genesis 工程库或程序安装目录。
5. 登录 Genesis 后点击「检测环境」。只执行 WHO 和本机单库检查。只有一个会话且原字段为空时自动填入，否则由用户确认。没有匹配项时检查 Genesis 登录或权限。物理库由 `sys/dblist` 核对，缺失或多库时可保留只读。**保持回写关闭**，直到现场确认允许创建测试工程。
6. 填写 AI 接口根地址。连接器、现场、工作站、逻辑库四个 ID 与 AI 端配置逐项核对，默认值 `C-01 / SITE-01 / WS-01 / LIB-A` 仅供参考。逻辑库 ID 和 Genesis 本机物理库名用途不同。
7. 选择下表中的接入方式，点击「保存并连接」。只有这一步会尝试连接 AI、登记并领取任务。请事先确认服务器环境与任务队列。显示「工作站就绪」后从硬板页面验证。匹配到会话仍需实际读取一份已授权的 Job 才能确认读权限。

| 接入方式 | 填写内容 |
| --- | --- |
| 设备认证，默认 | 填平台分配的完整 HTTPS 地址和一次性激活码。示例路径为 `https://<实际域名>/api/ai/genesis-demo/v1`。同一 Windows 账户、同一绑定及工作目录后续留空激活码即可。 |
| 已有隔离局域网联调 | 仅当 AI 已启用指定工作站 IP 的演示模式时才勾选。沿用已读通的 `http://<192.168.x.x>:<端口>/api/ai/genesis-demo/v1` 地址，不填激活码。仅支持 192.168 网段或回环地址。此模式无设备认证，不能直接对公网开放。 |

现有 AI 演示服务的认证模式要求激活码配置至少 20 个字符，激活窗口自服务初始化起 600 秒，且服务端设备文件须尚未生成。实际交付核对所用服务的策略。不要为演示擅自重启服务器、移除凭据或重置绑定。激活码只在窗口输入，绝不写入脚本、安装包、配置、聊天或日志。设备认证与 EXE 签名相互独立。

## 2. 日常、迁移和升级

- 绿色表示已登记，蓝色表示任务处理中，黄色表示等待，红色表示需要排查。登录 Windows 时若 Genesis 尚未登录，会继续按原配置探测，不自动切到另一人的会话。正常探测间隔约 30 秒，点「检查连接」可在当前任务结束后提前复查。
- 关闭窗口会收到托盘。双击图标打开配置，右键可查看日志、任务目录或安全退出。没有托盘时窗口保持可见，关闭时走安全退出。「暂停并修改」和「安全退出」等待已领取的任务结束，禁止强杀进程。暂停只对本次运行生效。
- 程序目录为 `%LOCALAPPDATA%\Programs\Zacye\GenesisConnector`。配置、滚动日志分别在 `%LOCALAPPDATA%\Zacye\GenesisConnectorData\settings.json` 和 `logs\connector.log`。桌面版独立维护这些设置，不导入 IDE 参数或外部 YAML。原命令行入口保持可用，Windows 调试可传 `--desktop`。
- `work` 中保存 `device.dpapi`、任务文件和快照。设备凭据由当前 Windows 用户的 DPAPI 保护，绑定平台地址和三项设备标识。首次从 IDE 迁移时，使用原 Windows 用户及完全相同的地址和标识。无法解密时先核查绑定，不能覆盖原凭据。
- 如有 `pending.json` 或 `panel-write.lock`，保留目录和原配置，按 [写入异常处理](WRITE_PANEL.md) 核查。禁止通过切换目录、复制脚本或删除锁绕过保护。旧版有未决任务时应先用原方式完成对账。
- 覆盖升级前从托盘安全退出。安装器不覆盖用户配置和任务数据，卸载仍保留这些文件。请按客户数据保留要求管理，不向外发送图层、凭据或原始日志。

## 3. 在 Windows 构建安装包

构建机需要 Git、Windows x64 JDK 21（含 jpackage，设置 JAVA_HOME）、Maven、Inno Setup 6.3 或更新的 6.x。建议使用具备分发许可的 OpenJDK 发行版并保留其许可文件。请按组织要求核实所用工具的许可。构建方式为 [jpackage app-image](https://docs.oracle.com/en/java/javase/21/jpackage/packaging-overview.html) 加 [Inno Setup](https://jrsoftware.org/isinfo.php)，不调用 jpackage 自带的 MSI/EXE 安装器生成步骤。

在连接器仓库根目录使用 PowerShell，先确认当前提交。脚本从 **Git HEAD 已提交** 的文件中提取 pom、Java 源码、测试、默认 application.yml 和安装脚本。五套拼板测试使用的 `manual-tests/genesis10-panel/example.json` 仅供构建时回归，不进入安装包。构建在临时目录进行，不会清空原有 target 或工作目录。当前账户的 TEMP、TMP 路径最好不含中文或空格，以便模拟 Gateway 文件测试。

```powershell
git status --short --branch
git log -1 --oneline
.\packaging\windows\build.ps1
```

若找不到 Inno 编译器，传 `-Iscc 'C:\Program Files (x86)\Inno Setup 6\ISCC.exe'`。脚本会运行 Maven 测试，生成仅含应用与私有 JVM 的镜像，用启动器的 `--desktop-check` 在当前用户下检查 Java 版本、Swing 和 DPAPI 测试数据往返，再编译安装包。自检不连接 AI 或 Genesis，也不读工作站凭据。任何一步失败都应停止，核查本次构建输出及时间，避免分发旧包。

输出目录 `target\windows\`。无证书时生成 `GenesisConnector-Setup-<版本>-win-x64-unsigned-test.exe` 和同名 `.sha256`，仅限受控环境验证。安装环境如禁止未签名程序，请取得客户 IT 许可或使用签名版，不能关闭系统防护。

### 正式发布签名

代码签名让 Windows 核验发布者和签名后文件的完整性。新版本仍可能出现 [SmartScreen 提示](https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/smartscreen-reputation)。公司申请受信任的代码签名证书，配置到签名机当前账户的个人证书库，并通过证书提供方的令牌或密钥服务授权。将 Windows SDK 的 [SignTool](https://learn.microsoft.com/en-us/windows/win32/seccrypto/signtool) 加入路径。私钥、PIN、PFX 均不进仓库。

```powershell
.\packaging\windows\build.ps1 -CertificateThumbprint '<40位证书指纹>' -TimestampUrl 'https://<证书机构提供的RFC3161时间戳地址>'
```

两个参数同时提供。脚本先签应用启动器，再签最终安装包，分别核验签名、证书指纹和时间戳，失败不会降级为未签名发布。输出文件名含 `signed`。证书指纹用于选证，文件摘要和时间戳摘要均用 SHA-256。单独的校验和文件用于核对传输结果，不能证明发布者。当前脚本未单独签卸载器。

## 4. Windows 实机验收记录

在测试工作站进行。若有真实生产队列，先确认可用的隔离环境。每项记录通过、失败或未测及原因。

| 项目 | 验收依据 |
| --- | --- |
| 构建 | 记录 Git 提交、Windows 架构、构建工具版本、测试数、镜像自检、安装包路径、大小、摘要和签名状态 |
| 无 Java 安装 | 优先在无 Java 的干净测试机安装。只有开发机时可在单个测试进程临时清空 JAVA_HOME 并排除 PATH 中的 Java，另核实启动进程加载的是安装目录下的 runtime。不要卸载全局 Java。 |
| 工作站 | 验证托盘、桌面及登录启动快捷方式，重复打开不会产生第二个轮询器。检查 Genesis 未登录、已登录、会话不匹配和多会话提示。无真实重登条件时标记未测 |
| 取图 | 确认原 IDE 进程已正常退出，使用现有已授权配置。先只读，通过硬板页面对可用样例 `gc2432533a0cam / pcs` 发起一次 READ_PCS，核对任务号、图层显示和工作站回执。无页面访问条件时分别报告检测和登记结果 |
| 停止与升级 | 空闲时退出、重开，确认配置保留。测试环境执行中点暂停或安全退出，确认当次任务对账结束后停止。再次安装同版本，确认设置及历史任务仍在 |
| 激活与写入 | 有专用测试绑定时才验证 HTTPS 激活和重启解密。演示模式验证不能代替正式激活。默认不执行 WRITE_PANEL，验证实际写入另需明确授权和隔离测试库。绝不修改源 Job |
