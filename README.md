# genesis4j-connector

**客户电脑安装**　请看 [Windows 安装、签名与实机验收](WINDOWS.md)。在 Windows 构建机运行 `.\packaging\windows\build.ps1` 生成单个安装 EXE。安装包包含私有 Java 21，客户只需已有的 Genesis 10 和可用的拼板助手接口。安装后用托盘窗口配置和激活。下文的 JAR、IDE 和命令行步骤保留给开发调试。

第一次接触工程，建议先读 [代码导读 GUIDE.md](GUIDE.md)，跟着模拟任务走一遍取图、校验、上传和回执处理。现场安装和接口配置见本文。

## 从硬板混拼结果导入 Genesis

在 Windows 工作站配置本地物理库后，Gateway 可选启用 `WRITE_PANEL`。按当前方案新建独立 Job，原生复制 PCS 并建立可编辑的 SET 和 Panel。启用条件、联调和异常核查见 [在线导入操作说明](WRITE_PANEL.md)。默认关闭回写，原取图配置继续有效。

## 原始工程预览

在已配置本机 Gateway 的项目根目录，从 IDEA 运行 `ConnectorApplication`。将以下内容填入程序参数，工作目录与常驻进程分开。

```text
--spring.profiles.active=genesis-lan --preview --job=gc2432533a0 --step=raw --connector.work-dir=./work/preview-check
```

`--preview` 是单次本地只读操作，不领任务、不上传、不写回 Genesis。成功后查看工作目录中的 `preview-*/manifest.json` 和对应 INFO 文件。若配置未使用本机 genesis-lan profile，保留自己的 Gateway 连接参数即可。切换为 `--read` 执行原生产试读。两种模式互斥，生产失败不会自动切换到预览。

在线预览由 Mac 单独下发 `PREVIEW_PCS`，只支持 GATEWAY。原 `READ_PCS` 及 SCRIPT 流程保持生产约束。联调前请阅读 [Mac 端预览接口说明](PREVIEW.md)。

客户工作站上的硬板拼板连接器，采用 Java 21、Spring Boot 3.5.12。进程不监听业务端口，主动向主平台请求任务，每个工作目录串行处理一条任务。浏览器退出不影响运行。

**联调范围**　桌面版和命令行共用连接器逻辑。真实网关响应、INFO 格式、工程库授权和 Windows 凭据保护要在工作站验证。单独的 JAR 需要 Java 21，安装版自带运行环境。两种方式均不分发 Genesis、客户图纸或账号。

## 1　Windows 先做本地试读

1. 准备 Java 21 和已能登录、能打开样件的 Genesis 10。在 Genesis 中确认实际 Job 和 Step。只有一组 Gerber 时，先由 CAM 工程师完成导入、层映射、真实外框和钻孔资料核对。
2. 把 JAR 和 `application-example.yml` 放到例如 `D:\zyiip-connector`。在 Genesis 所在的交互用户会话中打开 PowerShell，并进入该目录。沿用现场运行网关需要的环境变量。
3. 复制模板，填写 `connector.genesis.command` 中的实际可执行文件绝对路径。`connector.work-dir` 选该账户独占的本地目录，Gateway 路径参数只允许英文字母、数字、下划线、点、连字符和盘符、目录分隔符。不要与客户工程库混用。

```powershell
java -version
Copy-Item .\application-example.yml .\application.yml
java -jar .\genesis4j-connector-0.1.0.jar --probe
```

`--probe` 调用配置中的 `gateway.exe WHO`。看输出 `sessions`，把目标会话原样填入 `connector.genesis.session` 后重试。首次会话名不匹配会列出识别到的会话并返回失败。`sessionReady=true` 表示找到该会话。`seatStatus=UNKNOWN` 表示 WHO 不能证明有可用读取许可。没有会话时先在同一窗口直接运行现场的 `gateway.exe WHO` 核对路径、环境变量和登录状态。

```powershell
java -jar .\genesis4j-connector-0.1.0.jar --read --job=demo_a --step=pcs
```

`demo_a/pcs` 只是示例，按实际工程名替换。两条命令均无需主平台和激活码。成功时在 `work-dir/local-*/` 得到 `manifest.json` 及本次 INFO 文件。失败也保留已产生的文件供对照。先核对实际库、Step、外框、内槽、基准点、非对称焊盘、顶底铜、孔表和孔位。请勿直接把钻孔参考图当作生产钻孔层。

### 局域网联调（可选）

仅在隔离的演示网络，配合已限定本机来源 IP 的 AI 演示服务使用。用 JDK 21 在 IDE 中运行 `com.cxy.genesis.connector.ConnectorApplication`，保留上一步读通的 `connector.genesis` 配置，覆盖以下运行参数。示例中需替换 AI 主机地址，双方设备标识和库必须一致。

```text
--connector.lan-demo=true
--connector.api-base=http://192.168.1.10:20010/api/ai/genesis-demo/v1
--connector.work-dir=C:/cam-demo/work
```

常驻运行时去掉 `--probe`、`--read`、`--once` 和 `--activate`。确认出现工作站已登记，再从硬板页面发起一次新任务，用任务 ID 对照本机目录和图层响应。此模式只接受 192.168 网段或 127.0.0.1 的演示接口，直接使用明文 HTTP，不调用设备激活、令牌或 DPAPI。演示结束后停止进程，恢复原工作目录和 HTTPS 配置，移除联调参数。默认设备认证流程如下。

## 2　接入主平台

1. 由管理员在主平台登记设备、现场、工作站、可读工程库和操作权限，生成一次性激活码。将分配的 `id/site-id/station-id/library-ids`、`entry-ref` 及真实 HTTPS `api-base` 写入 `application.yml`。示例域名不能用于联网。
2. 用将来运行连接器的 Windows 用户执行激活。按提示隐藏输入一次性码。`--once` 只对账或领一次任务，未派单返回 204 时正常退出。无参数为常驻模式。

```powershell
java -jar .\genesis4j-connector-0.1.0.jar --activate
java -jar .\genesis4j-connector-0.1.0.jar --once
java -jar .\genesis4j-connector-0.1.0.jar
```

- 方案一采用设备身份。主平台核销激活码并为每台设备签发独立的 `clientId/clientSecret`。建议激活码 10 分钟失效。连接器使用 [Windows 当前用户 DPAPI](https://learn.microsoft.com/en-us/windows/win32/api/dpapi/nf-dpapi-cryptprotectdata) 保护 `device.dpapi`，并绑定平台地址和三项设备标识。禁止把密钥放进 YAML、命令行或日志。
- 用设备凭据换取短期不透明令牌。建议有效期 1800 秒，剩余 300 秒时按需刷新，短有效期按 1/4 提前量刷新。令牌只保存在内存，业务请求遇 401 最多换一次再重试。设备撤销和令牌失效由平台控制。更换电脑或运行账户时吊销旧凭据并重新激活。
- 连接器只向已配置的 HTTPS 平台地址发请求。上传使用平台同源中转，不跟随重定向。客户自签 CA 应先由 IT 纳入该 JVM 的信任库。平台从设备身份解析企业并逐次检查租约、工作站和工程库授权。
- 同一工作目录只启动一个进程。每 30 秒独立发送设备心跳，空闲时按配置默认每 5 秒领任务，执行中每 20 秒续租。建议租期 90 秒，双方校时。工作站退出或探测失败时暂停领任务。Gateway 模式只能检查会话，锁屏、弹窗与许可占用需现场复测。
- `task-任务号-尝试号/` 保存本次产物与回执。`pending.json` 原子更新，重启后先查主平台。已接收只记回执，有效尝试按摘要补传，旧租约停止，执行结果不明转人工。平台重派必须增加 `attemptNo`。保留工作目录直到完成对账。图形、清单和日志不做自动清理，应限制该目录的 Windows 访问权限并约定归档和清理期限。

## 3　现场入口

### GATEWAY

默认入口直接调用安装包中对应的网关程序。单机和集中式都由本地授权会话访问工程。每个 Gateway 实例只绑定一个实际工程库。`libraryId` 是平台登记值，现场须确认该会话能唯一定位 Job。存在同名跨库歧义时使用能显式选库的 SCRIPT 入口。

| 查询 | 预期输出 |
|---|---|
| `WHO` | 可见的会话列表 |
| `-t matrix -e JOB/matrix` | `gCOLstep_name`、`gROWname`、`gROWcontext`、`gROWlayer_type`、`gROWpolarity` 及钻孔起止层 |
| `-t step -e JOB/STEP` | `gDATUMx/y` 和可用的 `gSR*` 源阵列行 |
| `-t step -e JOB/STEP -d PROF` | OB、OS、OC、OE 闭合轮廓，保留弧段与内环 |
| `-t layer -e JOB/STEP/LAYER -d FEATURES` | 各板层实际图元 |
| `-t layer -e JOB/STEP/LAYER -d TOOL` | 钻孔层工具表 |

除 WHO 外，网关参数为已登记的会话和一条固定结构的 `COM info,out_file=本次文件,write_mode=replace,units=mm,args= 查询`。本版假定命令返回状态 0，INFO 产生上述格式。未执行任何客户程序来验证这些假设。若现场输出不同，优先对照 `Gateway.java`、`CamExport.java` 和试读目录中最后一次的 `stdout`，按真实格式适配后再启用在线取数。连接器不会执行 INFO 文件内容，也不接受任务下发的命令或任意输出路径。

按矩阵 `board` 行顺序识别板层，首个 signal、power_ground 或 mixed 电气层按顶铜处理，有侧别信息则检查一致性。上线前必须确认矩阵为自顶向下。首版要求真实顶铜、钻孔图元、起止层和孔表，缺失时暂停。清单保存原始 INFO 引用，工程数据下游须能读取该格式。`sourceToPcs` 将源坐标转换到以基准点为原点的毫米坐标，INFO 已用 mm 导出，避免再次换算。首版不自动判定补偿、DFM 或生产放行。

### SCRIPT

将 `genesis.mode` 改为 `SCRIPT`，`command` 配置受信任的可执行程序和固定参数，例如 `['D:/CAM/bridge.exe']`。客户的适配程序须实现以下文件协议。连接器在参数末尾追加本次 `request.json`、`response.json` 绝对路径，工作目录为本次任务目录。默认单次命令超时 120 秒，可按现场复核耗时调整。

- 请求含随机 `callId` 和 `operation`。响应须退出码 0，回显 `callId`，成功返回 `status=SUCCEEDED`。业务响应还要原样返回 `taskId,attemptNo,operation`。失败返回 `code`，例如 `CAM_JOB_BUSY` 或 `CAM_SESSION_UNAVAILABLE`。
- `PROBE` 返回 `sessionReady,seatAvailable,operations` 和可选的 `build`。只声明已经实测的操作。
- `READ_PCS` 请求包含 `target,requiredOutputs`。成功返回 `actual{libraryId,job,step,sourceUnit,datumMm}`、`sourceInstances` 数组、`files` 数组。每个文件项含 `file,role,format=GENESIS_INFO,unit=mm`，文件名仅限本次目录内的 `字母数字下划线或短横线.info`。角色包括 PROFILE、MATRIX、TOP_COPPER、DRILL、TOOL 和矩阵内其余板层。图层再填 `layerId,originalName,sequence,polarity,side`，钻孔加 `startLayer,endLayer`，TOOL 加 `forLayer`。原始阵列行保留 `step,x,y,nx,ny,dx,dy,angle,mirror`。可用本地试读的清单对照。
- `VERIFY_PANEL` 仅由具备人工签认能力的 SCRIPT 声明。连接器按 `placementRef` 获取 `placements.items` 中的两级坐标，核对方案号和快照列表。现场工程师复核后返回 `planId,verdict,reviewer,note`。`verdict` 只接受 PASS 或 REJECT。未完成时返回 `CAM_REVIEW_PENDING`。任务执行成功和复核通过是两个独立结果。

## 4　主平台需配套的接口约定

下表为本工程采用的联调协议，路径相对 `api-base`。默认 POST，JSON 使用 UTF-8，响应直接返回对象，不包外层 `data`。除激活和换令牌外均带 `Authorization: Bearer ...`。所有文件引用为不含路径的标识。

| 路径 | 请求与响应 |
|---|---|
| `/activate` | `connectorId,siteId,stationId,activationCode` → 回显三个标识及 `clientId,clientSecret` |
| `/token` | `clientId,clientSecret` → `accessToken,expiresIn`，单位秒 |
| `/connectors/{id}/heartbeat` | 身份、版本、会话、席位及阶段 → `enabled` 布尔值 |
| `/capabilities` | 身份、入口、模式、工程库、操作列表及格式 → `runtimeProfileId` |
| `/tasks/claim` | 设备、工作站、能力、库、模式、`freeSlots=1` → 下方任务或 HTTP 204 |
| `/tasks/{t}/heartbeat` | 任务标识、租约、`phase` → `leaseExpiresAt` 或 `stop=true` |
| `/tasks/{t}/artifacts` | 任务标识、`artifactKey,role,size,sha256` → `uploadId` |
| `PUT /tasks/{t}/artifacts/{uploadId}` | 二进制流 → 平台验长、验摘要后返回 `fileRef,sha256` |
| `GET /tasks/{t}/placements/{placementRef}` | 返回 `planId,camSnapshotIds,placementRef,items`，含每款 PCS 到 SET 和 SET 到 Panel 坐标 |
| `/tasks/{t}/result` | 任务标识及成功结果或 `WAITING_OPERATOR,code` → `receiptId,status` |
| `GET /tasks/{t}` | `taskId,attemptNo,revision,status,leaseId,leaseExpiresAt`，已接收时带 `receiptId` |

派单示例中的过期时间需由平台动态签发。标识及 Job、Step、层名用英文字母、数字或下划线开头，可含点和短横线。特殊字符名称需先与现场约定映射。

```json
{
  "taskId": "CAM-01", "operation": "READ_PCS", "attemptNo": 1,
  "leaseId": "LEASE-01", "leaseExpiresAt": "2026-12-16T09:01:30+08:00",
  "connectorId": "C-01", "stationId": "WS-01",
  "runtimeProfileId": "CAM-STATION-01", "executionMode": "GATEWAY",
  "batchId": "HP-001", "revision": 3, "itemKey": "A-01", "traceId": "TRACE-01",
  "target": {"libraryId":"LIB-A","productCode":"A","job":"demo_a","step":"pcs"},
  "requiredOutputs": ["PROFILE","DATUM","MATRIX","TOP_COPPER","DRILL","LAYER_SET"]
}
```

已有 SET 且需要原阵列时追加 `SOURCE_INSTANCES`。复核任务改用 `operation=VERIFY_PANEL` 和 `executionMode=SCRIPT`，提供 `planId,camSnapshotIds,placementRef`。成功取数回传 `actual,sourceInstances,sourceToPcs,profileRef,topCopperRef,drillRef,manifestRef,manifestSha256`。完整层列表及全部钻孔层见清单。

平台按 `taskId + attemptNo + operation` 幂等处理结果，按同一尝试内的 `artifactKey + sha256` 去重附件。任务停止或换租约后拒绝旧提交。`GET` 仅在同一尝试处于 LEASED 或 RUNNING 且租约未到期时允许继续。

## 5　开发验证

在工程根目录使用 JDK 21 和 Maven 执行 `mvn clean package`。测试只在回环地址临时模拟主平台，以测试进程生成合成图形，覆盖认证重试、会话、试读、工程与矩阵、复核驳回、上传中断、文件变动、租约失效和回执丢失。生产 JAR 不包含测试程序。Windows 上的 DPAPI 激活、实际网关格式、真实主平台联调及工程师全层核对仍需单独验收。
