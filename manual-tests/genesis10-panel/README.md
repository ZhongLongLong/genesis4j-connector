# Genesis 10 混拼手工验证

[实测报告和命令参数](REPORT.md) · [入口](run.py) · [虚构样例](example.json)

此目录独立于 src/main 和 src/test。普通 Maven 构建、单测和在线轮询不会加载这里的入口。测试沿用连接器同包 Java 类，Python 负责本地校验、批次编排和证据记录。没有 HTTP 写入口、任务协议或上传操作。

## 默认离线运行

从本目录执行以下命令。Python 3.12 只用标准库。默认只检查示例、计算布局和运行保护反例，不需要 Genesis、JDK 或环境变量。

~~~powershell
python -B run.py
python -B -m unittest -v test_offline
~~~

仓库中的样例全部虚构，不含客户原始资料。实测采用上一轮本地私有输入。整理后使用保存的现场 INFO 和执行记录离线核对过命令、坐标与 Java 读取路径，没有重复创建实机工程。

## 真机复跑条件

使用已登录的 Windows 工作站、JDK 21、Python 3.12 和 Maven。先在项目根目录执行 `mvn package`，再返回本目录。入口从唯一的 Spring Boot 可执行 JAR 解出依赖，独立编译当前源码和两个测试类。工作目录在已忽略的 target/panel-lab 下。不要在保留测试证据期间执行 mvn clean。

只在获准新建测试 Job 的隔离环境运行。工作目录使用不含空格的 ASCII 路径。确认没有其他派单、脚本、用户编辑器和待处理对话框，保证验证期间独占会话。程序要求预检时打开工程列表为空，不会替你保存、关闭、解锁或签出既有工程。

在同一 PowerShell 会话中自行提供以下变量，不将实际值写入仓库。

| 环境变量 | 含义 |
|---|---|
| GENESIS_ROOT | Genesis 安装根目录绝对路径。仅适配其下 e100/misc/gateway.exe、sys/dblist 和 fw/jobs 的现场结构 |
| GENESIS_DB | 实际单库小写名称，需与 dblist 唯一条目及路径一致。仅验证了 ACCESS 为空的结构 |
| GENESIS_SESSION | 已确认的唯一 Gateway WHO 会话 |
| PANEL_FIXTURE | 仓库外的私有 JSON 绝对路径。格式参考 example.json。原样示例不能直接用于写入 |

输入是本次五型号实验的固定结构，不能直接接入外部提交的任务。model 是三位数字代号，job 是本机已存在的源 Job，小写字母、数字、下划线。五套源必须不同，Step 都为 pcs。按 sets 数组顺序对应报告的 A、B、C、D、E，片数依次为 12、6、6、8、6。A 用于校准，长宽不超过 30 mm。C、D 相对 SET 逆时针 270°，其他为 0°。D 需要四个独立 ROUT 内槽，其他板只有两面铜和钻孔。

- pcsSize 为源板框包围盒宽高，size 为未旋转的 SET 宽高。pieces 的每行是中心 X、中心 Y、逆时针角度。
- panel.size 为 Panel 宽高，edge 为四周最小边距，gap 为 SET 最小间距。placements 每行是型号代号、旋转后左下角 X 和 Y、逆时针角度。
- first 是该型号首片在最终 Panel 中的独立预期中心 X、Y 和逆时针角度。全部长度用 mm，坐标轴向右、向上。禁止从不可信输入拼接命令。
- 如果沿用原始任务书中的 JSON，需要自行在仓库外添加 pcsSize 和 first。两项数据应来自独立量测和参考值。

## 操作顺序

1. 运行 `python -B run.py` 核对私有布局。再运行 `python -B run.py --prepare` 做只读预检。该步骤新建随机运行目录，打印完整路径，读取源工程并生成 before 和 source-inventory.csv。INFO 可能将源工程加载到内存。
2. 核对预检与目标名。仅在确认测试库和会话独占后运行 `python -B run.py --write aip_xxxxxx`，将占位符替换为**刚刚预检**输出的目录末段。只有这个模式会新建并保存工程。它会重新核对源摘要、会话、库、目标、编辑器组和重复片位。每个运行名只允许一次写入尝试，测试 Job 保留供复核。
3. 成功后自动重开、回读并比较。异常立即停写，先查看 commands.log、各阶段的 plan.json 与 result，确认没有未结束脚本或弹窗。**不要重复执行写命令，不要直接运行现场生成的 C shell 文件。** 如中途停止且尚未生成 returned 和 after，待会话可安全读取后运行 `python -B run.py --review aip_xxxxxx`，仅复查源并生成审计记录。该入口不会自动覆盖或删除工程。

## 代码与证据

| 文件 | 作用 |
|---|---|
| ReadPcs.java、lab.py | Station 与 Cam 本地探测、真实 READ_PCS、摘要、Gateway 子进程记录 |
| LabStage.java、stage.py | 调用 Cam.run、绑定本地脚本、限制命令、检查每条结果和完成标记 |
| write.py、verify.py | 创建目标、保护源、编辑组核对、层映射、逐次复制和回读 |
| layout.py、sr.py | 角度校准、锚点换算、创建 SET 和 Panel、逐片展开验证 |
| evidence.py、audit.py | 图形范围、现场清单、命令审计与误差汇总 |

before 和 after 保存源 INFO，source-diff.csv 记录全部源差异，writes.csv 记录写操作范围。reopen 为重开后的直接查询，checked 为连接器复验。placements.csv、landmarks.csv、bounds.csv 分别为片位、特征重构和图形范围。GUI 截图是人工补充证据。所有运行文件只应留在本机。
