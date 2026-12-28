# genesis4j-connector 代码导读

用户在硬板拼板页面点“通过 Genesis 获取”后，谁去找工程，拿回来的又是什么？

**平台创建任务，工作站上的连接器主动领取任务，调用本机 Genesis 导出图层，再把文件和清单传回平台。** 在当前 AI 演示流程中，AI 服务负责解析图形、计算覆铜率和求解排版，页面展示结果。连接器不监听业务端口。用户确认导入后，已启用回写的工作站会按方案在新的 Genesis Job 中建立两级阵列。

- 初次看代码，先[跑一笔模拟取图](#first-run)，再[沿着一笔任务读代码](#walkthrough)。
- 准备在 Windows 联调，先看[启动与配置](#startup)，现场命令和完整接口见 [README](README.md)。
- 已有任务号，直接查[工作目录](#files)、[中断恢复](#recovery)和[排查表](#troubleshooting)。

<a id="first-run"></a>
## 1. 没装 Genesis 也能跑第一笔取图

准备 **JDK 21 和 Maven**。在包含 [pom.xml](pom.xml) 的工程根目录执行以下命令，先确认 `mvn -version` 显示的 Java 版本为 21。

```sh
mvn -version
mvn "-Dtest=ConnectorTest#lanDemoDoesNotUseDeviceOrTokenAndUploads" test
```

如果 Maven 仍使用旧版 Java，把当前终端的 `JAVA_HOME` 指向 JDK 21 后再检查。macOS 上已安装 JDK 21 时，可执行 `export JAVA_HOME=$(/usr/libexec/java_home -v 21)`。看到 `Tests run: 1` 和 `BUILD SUCCESS` 就跑通了这笔模拟取图。

也可以在 IDEA 里以 Maven 项目打开 `pom.xml`，选择 JDK 21，进入 [ConnectorTest.java](src/test/java/com/cxy/genesis/connector/ConnectorTest.java)，在 `lanDemoDoesNotUseDeviceOrTokenAndUploads` 方法旁点 Debug。测试会创建临时目录和本机回环 HTTP 服务，启动 [FakeGenesis.java](src/test/java/com/cxy/genesis/connector/FakeGenesis.java) 模拟现场进程。不需要改配置、激活设备或连接客户网络。

**先看懂这笔任务。** 测试平台下发任务 `t1`，要求读取工程 `sample` 的单板 `pcs`。模拟工程含顶铜、底铜和钻孔层。可以在以下位置打断点，按顺序观察。

| 停在哪里 | 展开哪个变量 | 应该看到什么 |
| --- | --- | --- |
| `TaskRunner.claim` 创建 `Task` 时 | `data` | `operation=READ_PCS`、`attemptNo=1` 和 `target.job=sample` |
| `Gateway.read` 取得 `layers` 后 | `matrix`、`layers` | `top`、`bot`、`drill` 对应顶铜、底铜、钻孔 |
| `TaskRunner.execute` 调完 `CamExport.validate` 后 | `output` | 基准点 `[12.5, 4]`，7 份 INFO，每份有大小和摘要 |
| 测试方法中执行完 `--once` 后的第一条断言 | `root`、`uploadedManifest`、`reported` | 上传 7 份 INFO 和 1 份清单，结果为 `SUCCEEDED`，回执在 `task-t1-1/receipt.json` |

测试结束时 JUnit 会清理临时目录。想打开生成的文件，在最后一个断点查看 `root` 指向的路径。在线任务有租约，长时间停在断点可能超时。想慢慢读图层解析代码，可调试 `localCommandWritesOnlyLocalManifest`，它走本地试读流程，不涉及续租。

示例里的 `sample/pcs` 和 `original/raw` 都是测试数据，现场请使用 Genesis 中实际存在的名称。

<a id="walkthrough"></a>
## 2. 沿着一笔任务读代码

| 代码里的词 | 读这笔任务时怎么理解 |
| --- | --- |
| Job / Step | Job 是 Genesis 工程，Step 是工程内的一份图形或组合。一个 Job 可包含多个 Step |
| PCS / SET | PCS 指单块板，SET 是多块单板组成的交付单元。`pcs` 只是常见的 Step 名 |
| Matrix / Layer | Matrix 是工程的层表和 Step 列表。Layer 是其中一层，例如顶铜、底铜或钻孔 |
| Profile / Datum | Profile 描述板框和内部挖空，Datum 是计算位置的基准点，未必在板框左下角 |
| Feature / Symbol | Feature 是线、弧、焊盘等图元。Symbol 定义光圈形状，例如一个焊盘使用的圆形或自定义图形 |
| INFO / manifest.json | INFO 是从 Genesis 导出的文本数据，清单记录每份文件的用途和位置 |

```mermaid
sequenceDiagram
    participant UI as 硬板拼板页面
    participant API as 平台或 AI 演示服务
    participant C as 工作站连接器
    participant G as Genesis Gateway
    C->>G: 1. WHO 查询当前会话
    G-->>C: 可见会话列表
    C->>API: 2. 发送设备心跳并登记可用操作和工程库
    API-->>C: runtimeProfileId
    UI->>API: 3. 提交 Job、Step 和取图方式
    C->>API: 4. claim 主动领取一笔任务
    API-->>C: 任务号、租约、目标工程和输出要求
    C->>G: 5. 分次查询矩阵、Step、板框、图层和刀具
    G-->>C: 状态码及工作目录内的 INFO 文件
    C->>C: 6. 校验工程、图层和文件，记录进度
    C->>API: 7. 逐份上传 INFO，再上传清单
    API-->>C: 文件引用与摘要
    C->>API: 8. 提交取图结果及清单引用
    API-->>C: receiptId
    UI->>API: 9. 查询处理进度并获取图层图片
    API-->>UI: 处理状态、图层图片及可用的统计数据
```

图中以首次登记成功后的生产取图为例。工作站空闲时会重复领任务，平台返回 HTTP 204 表示当前没有任务。页面和连接器分别访问平台，关闭页面不会停止常驻连接器。

### 先看流程，再看协议细节

| 顺序 | 打开源码 | 带着这个问题读 |
| --- | --- | --- |
| 1 | [ConnectorApplication.start](src/main/java/com/cxy/genesis/connector/ConnectorApplication.java) → [Station.validate](src/main/java/com/cxy/genesis/connector/Station.java) | 启动参数走哪条分支？本地目录、工程库和平台地址如何检查？ |
| 2 | [Poller.tick](src/main/java/com/cxy/genesis/connector/Poller.java) → [Cam.probe](src/main/java/com/cxy/genesis/connector/Cam.java) | 为什么先查旧任务？工作站满足什么条件才登记能力、开始领单？ |
| 3 | [TaskRunner.claim / run](src/main/java/com/cxy/genesis/connector/TaskRunner.java) → [Task.validate](src/main/java/com/cxy/genesis/connector/Task.java) | 这笔任务是否发给当前工作站？租约何时到期？ |
| 4 | `Cam.execute` → [Gateway.read / layers](src/main/java/com/cxy/genesis/connector/Gateway.java) | Job 和 Step 如何组成查询？哪一层算顶铜、底铜或钻孔？ |
| 5 | [CamExport.validate / profile](src/main/java/com/cxy/genesis/connector/CamExport.java) | 如何防止错工程、漏层、刀具表缺失和板框不闭合？ |
| 6 | `TaskRunner.upload / transfer` → [CamApi.upload](src/main/java/com/cxy/genesis/connector/CamApi.java) | 本地文件如何变成平台引用？清单为何最后上传？ |
| 7 | `TaskRunner.finish / recover` → [Json.save](src/main/java/com/cxy/genesis/connector/Json.java) | 文件传完后断网，重启如何知道平台有没有接收结果？ |

第一次跟流程，优先看 `TaskRunner.run`。遇到 `state` 时把它理解为“这笔任务做到哪一步了”，遇到 `task.ticket()` 时理解为“本次请求需要带给平台的任务身份字段”。后者与设备登录令牌用途不同。

<a id="startup"></a>
## 3. 启动与配置

### 先分清三个选择

1. **本次进程做什么**由命令行决定。下表中的模式参数互斥。
2. **怎样调用现场程序**由 `connector.genesis.mode` 决定。`GATEWAY` 直接调用本机会话，`SCRIPT` 通过约定的 JSON 文件与现场适配程序交换数据。
3. **怎样连接平台**由 `connector.lan-demo` 和 `api-base` 决定。本地探测和试读不联系平台。

| 程序参数 | 联系平台 | 去哪里看结果 |
| --- | --- | --- |
| `--probe` | 否 | 看 `sessionReady`。Gateway 的 `seatStatus=UNKNOWN` 表示还需通过实际读取验证席位和权限 |
| `--read --job=demo_a --step=pcs` | 否 | `local-*/manifest.json`，按生产规则试读 |
| `--preview --job=demo_a --step=raw` | 否 | `preview-*/manifest.json`，只支持 Gateway |
| `--activate` | 是 | 正式环境首次激活，Windows 交互终端输入一次性码，保存 `device.dpapi` |
| `--once` | 是 | 先处理旧任务，有旧任务则本轮结束。否则至多领一笔，空闲时正常退出 |
| 不带上述参数 | 是 | 持续探测、登记、轮询。看到“工作站 … 已登记”后可从页面发起取图 |

### 从模拟测试切到 Windows 实机

1. 确认 Genesis 已登录，能手动打开要读的 Job 和 Step。保留现有可用配置。首次配置可将 [application-example.yml](application-example.yml) 复制到项目根目录，命名为 `application.yml`。项目内置的 [默认配置](src/main/resources/application.yml) 只提供工作目录、轮询间隔、入口模式和超时等基础值。
2. IDEA 选择 JDK 21，运行 `com.cxy.genesis.connector.ConnectorApplication`，工作目录设为工程根目录。填写 `library-ids`、`genesis.command` 和 `work-dir`。Gateway 只配一个工程库，输出目录使用不含空格和中文的独立路径，例如 `D:/cam/work`。
3. 在 Program arguments 填 `--probe`。第一次若会话不匹配，从日志里的 `sessions` 复制实际值到 `connector.genesis.session`，再试一次。`station-id` 是平台工作站编号，两者用途不同。
4. 将参数换为 `--read --job=demo_a --step=pcs`，替换成现场实际名称。打开日志里的目录，核对清单和每层图形。如果常驻进程仍在运行，为这次试读追加 `--connector.work-dir=D:/cam/local-check`，避免共用同一个目录锁。
5. 对照 [README 的接入说明](README.md) 核对 `id`、`site-id`、`station-id`、`library-ids`、`genesis.entry-ref` 和接口地址。切换回在线工作目录，移除本地试读参数，再启动常驻进程。

**正式接入**使用 HTTPS。由 [Device](src/main/java/com/cxy/genesis/connector/Device.java) 调用 Windows 当前用户的 DPAPI 保护设备凭据，激活和运行要用同一账户。`CamApi.bearer` 按需换取内存中的短期令牌，业务请求收到 401 最多重试一次。不要把激活码、设备密钥或令牌写入配置和日志。

**局域网演示**显式配置 `lan-demo: true`，使用独立工作目录。当前只接受 `http://192.168.x.x:端口/api/ai/genesis-demo/v1` 或相同路径的 `127.0.0.1` 地址。该分支明文传输，不发送设备令牌，仅用于隔离的联调网络。不要执行 `--activate`。

## 4. 同一份工程，为什么能预览却不能生产取图？

| 平台操作 | 现场入口 | 读取依据与结果 |
| --- | --- | --- |
| `READ_PCS` 生产取图 | Gateway 或已声明支持的 SCRIPT | 按正式工程资料校验，返回工程、文件清单和生产引用。不会自动改为预览 |
| [`WRITE_PANEL` 导入版型](WRITE_PANEL.md) | 配置本地物理库的 Gateway | `PanelLayout` 校验并计算锚点，`PanelWriter` 保护源工程、建新 Job 和回读，`PanelBatch` 生成本地脚本并核对逐条命令结果 |
| `PREVIEW_PCS` 原稿预览 | 仅 Gateway | 按当前 Step 的实际图层读取，可附推断结果，清单和成功回报都带 `previewOnly=true` 和 `warnings` |
| `VERIFY_PANEL` 方案复核 | 仅已声明支持的 SCRIPT | 先取拼板坐标并核对方案与快照，再由现场程序返回人工意见。`SUCCEEDED` 表示取得结论，`verdict=REJECT` 仍代表驳回 |

**生产路径。** `Gateway.layers` 从矩阵中找 `board` 下的 `signal`、`power_ground`、`mixed` 电气层。按从顶到底的层序，首层为顶铜，存在多个电气层时末层为底铜，中间为内层。现场要确认矩阵顺序。`CamExport.validate` 会重新读矩阵核对层清单，检查正式板框、顶铜、钻孔及对应刀具表等。连接器检查导出资料，下游还会校验可渲染性和覆铜数据。

**预览路径。** [RawPreview.layers](src/main/java/com/cxy/genesis/connector/RawPreview.java) 按 `gLAYERS_LIST` 取当前 Step 的层，再回查矩阵。测试工程 `original/raw` 的 `cmp`、`sld`、`drl` 都归在 `misc`，预览可以按名称识别候选顶铜、候选底铜和钻孔参考图。同一工程走生产规则会得到 `CAM_TOP_COPPER_MISSING`。出现两个顶铜候选时，两者都保留为原始层，提示歧义。

如果读到了 `profile.info` 但里面没有有效轮廓，[PreviewOutline.derive](src/main/java/com/cxy/genesis/connector/PreviewOutline.java) 会在顶铜、底铜和钻孔参考图中找共同的正极性直线段。只有找到唯一、简单、闭合的环才写出 `candidate.info`。断线、多环或自交都不强行补框。推断结果只供查看，不写回 Genesis。预览协议详见 [PREVIEW.md](PREVIEW.md)。

<a id="files"></a>
## 5. 拿到任务号后，怎样读工作目录？

以下是模拟生产任务 `t1` 第一次执行涉及的文件。实际层数和文件编号随矩阵变化。

```text
work/
├── station.lock          同一目录的进程锁，文件存在不代表仍被占用
├── pending.json          尚未对账时保留，对账结束后删除
└── task-t1-1/            task-任务号-尝试号
    ├── matrix.info       工程内的 Step 名、图层名、层序、类型、极性
    ├── step.info         本次 Step 的基准点和源阵列信息
    ├── profile.info      板框，含外环、内环或弧段
    ├── layer-0.info      顶铜图元
    ├── layer-1.info      底铜图元
    ├── layer-2.info      钻孔图元
    ├── tools-2.info      对应钻孔层的刀具表
    ├── stdout            最后一次外部命令的标准输出
    ├── manifest.json     全部导出文件的清单
    └── receipt.json      平台回执或本地记录的过期结论
```

**找某一层，先查 `manifest.json` 里的 `files`。** 文件名下标取自矩阵原行号，`layer-1.info` 仅在这个样例里代表底铜。在线上传后，该条目的关键字段如下，示例省略了摘要和大小等字段。

```json
{
  "role": "BOTTOM_COPPER",
  "layerId": "bot",
  "sequence": 2,
  "unit": "mm",
  "format": "GENESIS_INFO",
  "fileRef": "ref-layer-1.info"
}
```

- 本地试读用 `file` 指向同目录的文件。在线上传时，`TaskRunner.transfer` 先申请 `uploadId`，再 PUT 二进制内容并核对摘要，清单副本用 `fileRef` 替换 `file`。原始 INFO 仍保存在工作目录。
- 全部 INFO 传完后才写入并上传清单，结果报文携带 `manifestRef` 和 `manifestSha256`。生产结果额外给出 `profileRef`、`topCopperRef` 和首个 `drillRef`。**查底铜请使用 `files[].role == BOTTOM_COPPER`，不要依赖 `bottomCopperRef`。**
- `actual.datumMm` 是工程基准点。`sourceToPcs` 描述源坐标到单板坐标的变换。例如同为毫米时，`(15, 6)` 减去 `(12.5, 4)` 得到 `(2.5, 2)`。Gateway 已按毫米导出 INFO。`sourceInstances` 记录源工程已有的阵列，单片可以是空数组。

<a id="recovery"></a>
## 6. 断线重启后为什么先对账？

一笔任务有三项重要标识。`taskId` 对应任务，`attemptNo` 区分第几次派发，`leaseId` 表示平台给这次执行的临时授权。授权有截止时间，平台可以续期或要求停止。

- `Poller` 在轮询中探测 Genesis，探测间隔约 30 秒。设备心跳另行调度，间隔 30 秒，报告工作站是否可用和当前阶段。
- `TaskRunner.run` 在执行任务时每隔约 20 秒发任务心跳续租。平台要求停止或到期未续上时，向执行线程发出中断信号。
- 常驻模式下，收到本单回执后立即尝试领取下一单。无任务、工作站未就绪、处理恢复记录或本轮异常时再等 `poll-interval`（默认 5 秒）。同一 Genesis 会话逐单取图，AI 可以同时渲染上一单。`--once` 仍只处理一轮。

正常取图依次经过 `RUNNING`、`UPLOADING`、`REPORTING`，最后回到 `IDLE`。进程把关键进度写入 `pending.json`。下一轮或重启后，`TaskRunner.recover` 先向平台查询原任务，再决定下一步。

| 平台和本地记录 | 连接器会怎么做 |
| --- | --- |
| 平台已有同一次尝试的 `receiptId` | 补写本地回执，避免重复上报 |
| 没有对应回执，任务已重派、租约不匹配或到期 | 本地记录 `STALE_ATTEMPT`，停止旧尝试 |
| 租约有效，已有 `result` | 直接补交结果 |
| 租约有效，有 `export` 但没有 `result` | 按文件名和 SHA-256 核对 `uploaded`，复用已传引用，补传剩余文件 |
| 租约有效，仅有原任务，缺少 `export` 和 `result` | 回报 `CAM_EXECUTION_UNCERTAIN`，请现场核实，不重复调用 Genesis |
| 暂时无法查询平台 | 保留待对账记录。常驻模式后续再试，`--once` 报错退出 |

**排查时保留原工作目录。** 不要手工删除 `pending.json`、改写 INFO 或复用旧任务目录。`finish` 会先写 `receipt.json`，再删除待处理记录。需要重派时由平台增加尝试号。工作目录含客户工程数据，排查时优先提供任务号、错误码和脱敏后的必要字段。

<a id="troubleshooting"></a>
## 7. 按现象排查

| 现象 | 先看哪里 |
| --- | --- |
| `STATION_ALREADY_RUNNING` | 检查是否有另一个进程正在使用相同 `work-dir`。试读可指定独立目录 |
| `CAM_SESSION_UNAVAILABLE` | 用同一 Windows 登录用户执行 `--probe`，核对实际 WHO 会话和 `genesis.session` |
| 本机读通，页面仍未就绪 | 排除仍带 `--probe` 或 `--read` 启动。核对接口地址、设备与工程库标识、登记日志和 `operations` |
| `CAM_STEP_NOT_FOUND` | 打开 `matrix.info`，检查 `gCOLstep_name` 是否包含输入的 Step，注意大小写 |
| `CAM_TOP_COPPER_MISSING` | 核对 `gROWcontext` 和 `gROWlayer_type`。只有原稿时可单独发起预览，生产工程需由 CAM 人员确认层属性 |
| `CAM_MISSING_TOOL` 或 `CAM_EMPTY_TOOL` | 检查对应钻孔层是否导出了有效的 `tools-*.info`，以及 `forLayer` 是否指向这层 |
| `CAM_ARTIFACT_CHANGED` | 先保留现场，检查原文件是否被移动、替换或改写。不要手工修改摘要重传 |
| `WAITING_OPERATOR` | 这是需要人工处理的任务状态。用任务号找日志中“等待现场处理”后的具体 `code` |
| 回执为 `SUCCEEDED`，页面却没有图或提示覆铜数据不完整 | 用同一个任务号核对清单里的板框、双面铜、钻孔和刀具，再查 AI 端解析及前端完整性判断 |

**最后一种情况要分段看。** 在当前联调的 `zyiip-ai` 工程中，`GenesisReads.finish` 接收结果后异步调用 `GenesisImage.render`。成功接收文件时，页面可能还在 `RENDERING`。生产取图要等到 `READY`，原稿预览对应 `PREVIEW_READY`。前端 `zyMaster` 工程的 `hardPanelization/genesis.ts` 中，`complete` 还会检查图片加载、图元缺失以及生产板框面积和两面覆铜数据，`canProceed` 只允许完整的生产任务进入下一步。

## 8. 继续调试时选哪个测试？

在工程根目录运行 `mvn test` 可以执行全部模拟测试。若只想跟一条分支，在 IDEA 中直接运行对应方法，或按第一节的 `类名#方法名` 格式指定测试。

| 想验证的情况 | 测试方法 |
| --- | --- |
| 只做本机试读，不上传 | `ConnectorTest.localCommandWritesOnlyLocalManifest` |
| 原稿可预览，生产取图仍被拒绝 | `ConnectorTest.rawJobCannotPassProductionAndModesAreExclusive` |
| 预览回执丢失后恢复，保留预览标识 | `ConnectorTest.rawPreviewUploadsAndRecoversWithoutProductionReferences` |
| 候选板框有断点、多个环或自交 | [RawPreviewTest](src/test/java/com/cxy/genesis/connector/RawPreviewTest.java) 的 `noSyntheticBoundsForOpenAmbiguousOrCrossingEdges` |
| 上传中断、回执丢失、进程意外退出 | `ConnectorTest` 的 `resumeAfterInterruptedUpload`、`simulateGatewayAndRecoverLostReceipt`、`restartAfterCrashNeverInvokesCamAgain` |
| 复核任务执行成功，工程师驳回 | `ConnectorTest.scriptReviewRetainsRejection` |

模拟测试覆盖进程调用、文件解析和平台协议。Windows 账户激活、真实 Gateway 输出、客户工程库访问权限和现场图形核对需要在目标工作站验证。
