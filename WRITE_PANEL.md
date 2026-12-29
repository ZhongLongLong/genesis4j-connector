# Genesis 10 在线导入与 Windows 联调

目标是在硬板混拼结果里选择一个已发布的方案，点击「下载 DXF」右侧的「导入 Genesis」，在 Windows 生成一份可编辑的新 Job。一次导入只建立一种 Panel 版型。比如订单需要 100 张 Panel，目标工程内仍然只有一份 `panel` Step。

[Windows 手工实测报告](manual-tests/genesis10-panel/REPORT.md)记录了命令和坐标约定。在线实现走 Java 21 和现有连接器任务通道，无需运行手工实验脚本或安装 Python。**首次联调只用获准新建测试工程的隔离库。不要在源工程上编辑、保存、改名、解锁或删除任何内容。**

## 一、Windows 启用

1. 确保没有正在执行的任务，停止原有轮询进程。拉取连接器代码，使用 JDK 21 和 Maven 运行 `mvn test`。保留此前读通的 IDE 工作目录、账号、Gateway、会话、AI 地址和逻辑库标识。不要清理 `work-dir`，其中保留着生产取图回执。
2. 核对本地 `<安装根目录>/sys/dblist`。当前支持一条数据库记录，PATH 对应安装目录下的 `fw`，ACCESS 为空。源位于 `fw/jobs`，Gateway 命令为同一安装下的 `e100/misc/gateway.exe`，工作目录使用无空格的英文路径。确认工作站可创建和保存新的测试 Job。
3. 在本机 IDE 的 **Program arguments** 原有参数后追加 `--connector.genesis.panel-database=实际库名`，替换为 dblist 的 NAME 小写值。也可在原有 YAML 的 `connector.genesis` 下添加 `panel-database`。它和平台逻辑标识 `connector.library-ids` 分开配置。真实库名只保留在 Windows，不要提交。
4. 仅保留一个已登录会话。关闭其他工程和源编辑器，不要让其他脚本或人员同时操作。用上述配置加 `--probe` 运行一次，应看到 `sessionReady=true` 和 `WRITE_PANEL`。探测只能确认会话和本机开关，实际库及权限会在导入时核对。
5. 去掉 `--probe`，用原来的 IDE 启动配置常驻运行 `ConnectorApplication`，确认已在新版 AI 服务登记。演示结束后移除物理库参数并重启即可关闭回写。明文局域网演示仅限受控隔离环境。

## 二、页面操作与验收

- Mac 端启动更新后的 AI 服务和前端。沿用已读通的演示账号、连接器身份和网络配置。进入硬板拼板，按真实 Job 名和 `pcs` 生产取图，上传 SET PDF，核对每份图纸的 Job 后混拼。可直接使用保留原始取图记录的历史 Genesis 方案。原稿预览、未绑定 Genesis 的旧方案以及未达标候选不提供导入入口。
- 建议先选两个型号，确认版型尺寸、SET 数、PCS 数和方向后再导入。对称外形按已展示的角度回写，需人工核对方向。等待结果页显示新工程名、Step、数量与任务号。切换方案或刷新页面会按原方案恢复进度。
- 保存、重开、核对副本及两级阵列、复查源工程全部通过后，连接器自动关闭本次新建的目标 Job。回执中的 `reopened=true` 表示已重开验证。工程仍保存在库中，可在 Genesis 打开 `aip_XXXXXXXX / panel` 复核。编号按方案中首次出现的顺序分配。每个 `pcs_1`、`pcs_2` 等都是原生副本，对应 `set_1`、`set_2` 等，重复的 SET 实例引用同一个 Step。检查两级 S&R 可编辑、板框与预览一致、铜层和孔槽未变。
- 导入期间请保持会话独占，不要人工打开、编辑或关闭目标。两次关闭前都要核对目标身份、任务锁和各 Step 的编辑组。最终 `close-gate` 重查库、矩阵和会话，`close` 检查目标已关闭，并核对打开列表。连接器不会清理旧任务留下的 Job，也不会关闭源工程或用户另行打开的工程。人工复核结束后，请在下一次导入前确认没有未保存修改并关闭无关 Job。
- Genesis 10 的 `editor_page_close` 可能只隐藏页面。仅在本次任务首次重开前，允许新建 SET 和 Panel 保留由本次打开、逐次核对且关页后仍相同的编辑组（包括 0）。必须已保存、版型验证通过、`gIS_CHANGED=no` 且后续 Step INFO 摘要相同。组号释放后立即撤销记录，禁止跨任务或重开后复用。组号不能证明操作者身份，仍须独占会话。
- 再用五套 CAM 验证，只对照页面当前选中的方案。若使用和手工报告完全相同的版型，应为 404.4 × 443.7 mm、5 个 SET、38 片 PCS。普通方案可能只用部分型号或重复排布某些 SET。不能把手工样例数量当作固定结果。
- 此版支持源工程只有一个 `pcs`、无子阵列、无自定义符号或文件链接，Datum 及 Profile 最小坐标为零。双面板矩阵按顺序为正极性的 `cmp / sld / drill`，可选 `cutout`，钻孔和槽层跨度为 cmp 至 sld。SET 和 Panel 为矩形，禁止镜像。PCS 用真实轮廓复制，排布前保守检查外接框，嵌套异形片需人工处理。
- 成功只表示版型回读通过。未生成工艺孔、MARK、分板路径或补偿，仍需 CAM 人员复核，不能直接放行生产。

## 三、任务与安全边界

浏览器只按任务号和方案号请求 `POST /api/ai/hardPanelizationWorkflow/jobs/{id}/plans/{planId}/genesis`，同一路径 GET 查询。AI 核对当前企业、用户、发布结果和 SET 绑定后派发 `WRITE_PANEL`。方案在单实例演示服务中按任务和方案去重，取图接口不能触发回写。

- `target` 包含逻辑库、由任务 UUID 前八位生成的新 Job 名和固定 Step `panel`。连接器不接受任意目标名。遇同名工程立即停止。
- `layout.version=1`，毫米，向右、向上为正，角度逆时针。`sets[]` 提供源 Job、Step、生产取图 readId、未旋转的 SET 宽高和各 PCS 外框中心及方向。`placements[]` 使用从零开始的 setIndex，坐标为 SET 旋转后左下角，已含工艺边。连接器按真实 Profile 尺寸换算锚点，转换为 Gateway 顺时针角。回读容差为 0.01 mm。
- Genesis 的 INFO 查询可能在内存里保留已取图的工程。当本张方案只选用部分型号时，AI 随任务单独发送 `excludedReads`，列出同一拼板任务中未上板的取图引用。只有预检时已加载、属于当前会话、能在本机核对生产取图回执与矩阵、只有 pcs 且编辑组为 -1 的这类工程才允许保留。它们不参与建层、复制、排版、保存或关闭。旧版 AI 未提供这些引用时仍按原规则拦截。
- 首次预检时无需提前打开源 Job。`before-scan` 核对库清单、打开列表和会话。若有未加载的入选源，`before-load` 仅对这些源执行只读 Matrix INFO，复查打开列表及矩阵摘要。`before-gate` 仍会复查全部入选源的编辑组，随后按原流程核对落选工程和完整取图快照。后续阶段发现源关闭时立即停写，不自动重放。
- 仅在第一步取图的工作站及原工作目录操作。连接器将原 `task-<readId>-1` 的 manifest 和 receipt 与本次全套 INFO 核对。写前查库、会话、目标重名和依赖，复制前重新检查目标矩阵及磁盘。编辑命令绑定本次打开的目标组。保存并重开后复核副本的板框、图元和刀具、两级片位和数量，以及源 INFO 和持久化文件摘要。
- 工作目录下 `task-<导入任务号>-1` 留存片位、脚本、分阶段 result、INFO 和最终 receipt。不要外发客户图形、会话或库路径。回传排障信息时提供任务号、目标 Job、错误码和最后完成的阶段即可。

## 四、异常处理

| 现象 | 处理 |
| --- | --- |
| 未声明 WRITE_PANEL | 核对新版代码、物理库参数、唯一会话、连接器登记和工作目录中的锁。 |
| CAM_SNAPSHOT_MISSING 或 CAM_SOURCE_CHANGED | 核查第一步工作站、读图任务清单及源工程。若已变化，重新生产取图并生成新方案。 |
| CAM_SESSION_BUSY（旧版） | 检查任务目录中的 `before-gate/open.txt` 和 `result`，若脚本未启动则核对 WHO。 |
| CAM_JOB_NOT_OPEN | 源在加载后仍不在打开列表中，或命令返回 Genesis 112002。核对当前会话、对应阶段的 open.txt 和 result，不能当作编辑组空闲。 |
| CAM_COMMAND_FAILED | 在本机日志按阶段和从零开始的序号定位命令。核对 result 中的 doneN、STATUS、READANS 和 run.csh 中的 startN。非零 STATUS 立即停下，原始应答仅留本机。 |
| CAM_SCRIPT_INCOMPLETE 或 CAM_SCRIPT_TIMEOUT | 前者表示记录格式或顺序不完整，后者表示等待约 45 秒后仍无完整结束标记。先查脚本、弹窗及目标实际状态，严禁自动重放。 |
| CAM_SESSION_CHANGED 或 CAM_JOB_OTHER_SESSION | 核对 Gateway WHO 只返回配置的会话，且打开列表中的工程均属于该会话。不要强制关闭他人编辑器。 |
| CAM_OPEN_LIST_INVALID 或 CAM_UNRELATED_JOB_OPEN | 对照 `open.txt` 检查每行是否为工程名和会话名两列。请现场人员核实本次任务以外的工程，确认无未保存工作后再处理。 |
| CAM_PCS_EDITOR_BUSY | 在相应阶段的 run.csh 与 result 中核对 editor_group 对应的行。-1 才表示未编辑，0 仍是有效编辑组。 |
| CAM_TARGET_EDITOR_BUSY | 目标编辑组占用、组号变化或关页后的保存状态无法确认。保留锁和现场，核实编辑器及未保存的工作。禁止按旧组号强制关闭或重发写入。 |
| CAM_TARGET_CLOSE_FAILED | 关闭后未得到 no，或最终打开列表与预期不符。核对目标 Job、对应阶段的 result 和 open.txt，按写入中断处理，勿重复派单。 |
| CAM_DATABASE_MISMATCH | 核实单库目录、打开的工程是否在该库、目标名是否冲突。 |
| CAM_LAYOUT_INVALID 或 CAM_MATRIX_UNSUPPORTED | 检查尺寸、重复片位、外接框冲突、基准和矩阵层序。不要靠缩放单板或跳过校验解决。 |
| FAILED 且明确提示未创建 | 排除前置问题后才可在同一方案重试。 |
| REVIEW_REQUIRED、任务中断、无完整回执或存在 panel-write.lock | 停止再次派单。保留 pending.json、锁及任务目录，核实脚本是否仍在执行、有无弹窗，按目标名只读核对实际工程及原始工程。写入未确认时不会自动重放或清理。 |

发生写入中断后，连接器会先尝试补报回执，再暂停新任务。仅在现场工程师确认所有脚本已退出、源工程完整且已记录目标状态后，停止进程，由现场负责人归档并移走 `panel-write.lock`，再恢复轮询。不要删除 `pending.json`。状态不明的旧方案保持锁定，禁止以新建任务规避核查。
