# Genesis 10 Gateway 跨工程复制与两级拼板实测

2026-12-28 · Windows · Engineering Toolkit 10.00，Gateway V10.0 (04Feb13) · JDK 21.0.12 · 实测基线 790ecc1

## 结论

**本地 Gateway 验证通过。** 在一个全新 Job 中原生复制 5 个独立 PCS，创建 5 个 SET 和一张 404.4 × 443.7 mm 的 Panel。保存、关闭并重开目标后，Panel 仍含 5 个 SET，共 38 片。五个源 Job 的 36 对 INFO 和 77 个持久化文件前后完全一致。

本目录提供同包 Java 手工入口和 Python 编排脚本。在线连接器没有注册 WRITE_PANEL，任务协议留待 Mac 端设计。以下沿用实测数量、方向和部分命令参数，用 A 至 E 替代型号，省略客户图形、完整排版、真实库名、Job 名、会话与本机路径。随附 example.json 为独立虚构算例，尺寸与实测不同。

## 各阶段验收

| 阶段 | 结果 | 观察 |
|---|---|---|
| A 现场基线 | Gateway 通过 | 单会话、单库，初始打开列表为空。每个源只有 pcs，无子 Step、自定义符号。READ_PCS 读取五套基线 |
| B 新建与重开 | Gateway 通过 | 新名查重，建 Job 后读回空矩阵。建四层矩阵和 cal，保存重开，外框 220 × 100 mm |
| C 跨工程复制 | Gateway 通过 | 先 A 后 C，按指定目标名复制，不需改名、签出源或导入导出。副本有独立几何，不依赖外部 Job |
| D 单型号 SET | Gateway 通过 | A 的 12 片与 C 的 6 片逐片放置。四向校准确定角度正向 |
| E 双型号 Panel | Gateway 通过 | panel_pair 含 A、C 两个 SET，18 片。C 首片中心实测 (77.255950, 172.725000) mm，最终 0° |
| F 混拼 Panel | Gateway 通过 | 依次加入 B、D、E，逐次复查此前所有 PCS。原生 S&R 表可查看和编辑，未对验收片位做二次改动 |
| G 保存重开 | Gateway 通过 | 复查目标 13 个 Step、5 个 PCS 共 40 份 INFO、两个层级的数组和五套源。cal、panel_pair 是独立验证 Step，不计入 38 片 |
| 图形取证 | 部分通过 | 原生 disp_snapshot 返回 30001。停止该命令，复核目标后改用 Windows 窗口截图检查矩阵、两面铜、钻孔、内槽和阵列表 |

### 五个源的保护结果

| 代号 | PCS 数 | PCS 相对 SET 逆时针 | SET 相对 Panel 逆时针 | 最终逆时针 | 刀具规格数 | INFO 一致 | 源文件一致 |
|---|---:|---:|---:|---:|---:|---:|---:|
| A | 12 | 0° | 90° | 90° | 3 | 7/7 | 15/15 |
| B | 6 | 0° | 90° | 90° | 16 | 7/7 | 15/15 |
| C | 6 | 270° | 90° | 0° | 12 | 7/7 | 15/15 |
| D | 8 | 270° | 90° | 0° | 6 | 8/8 | 17/17 |
| E | 6 | 0° | 0° | 0° | 9 | 7/7 | 15/15 |

- INFO 前后逐文件比较大小与 SHA-256，含 Matrix、Step、Profile、顶底铜、钻孔、TOOL 和 D 的 ROUT。保留全部原始图元行。持久化文件比较相对路径、长度、SHA-256、修改时间，界面核对结束后再次确认。没有针对源的签出、保存、关闭、改名或解锁命令。
- 当前版本的 INFO 会把源加载入内存。打开列表中只允许同会话的预期工程，源 pcs 的 editor_group 必须为 -1。WHO 只表明会话存在。库清单、可访问目录和 Gateway Job 列表需另行核对。
- 现场没有运行中的在线轮询，无需停启。该账号具备本次新建、复制、编辑和保存权限。未验证并发操作或其他权限组合。

## 现场命令及参数

[ReadPcs.java](ReadPcs.java) 经 Station.validate(false)、Cam.probe、Cam.execute、Gateway.read 和 CamExport.validate 复用 READ_PCS。写入由 [LabStage.java](LabStage.java) 经 Cam.run 和 Gateway 的 COM script_run 执行本地受控 C shell 批次。逐条读取 STATUS 和 READANS。批量复验时逐条匹配当批的实体、单位、参数及新文件路径，再交由 Java 校验。命令依据为本机 helps/line 下的 get、editor、script 和 odbcomm 中的 gateway_iface.csh、sync 示例。

以下是现场日志的**脱敏节选**，尖括号为待绑定的标识。不能整段直接重放。每个阶段的可执行顺序、目标限制和返回值检查见 [stage.py](stage.py)、[write.py](write.py)、[verify.py](verify.py) 和 [sr.py](sr.py)。

### 建库内新 Job 与目标矩阵

~~~text
gateway.exe WHO
gateway.exe <session> "COM script_run,name=<unique_script_path>,params="
COM get_version
COM list_open_jobs,file=<new_file>
COM info,out_file=<new_file>,write_mode=replace,units=mm,args= -t root -d JOBS_LIST -m SCRIPT
COM create_entity,job=,is_fw=no,type=job,name=<J>,db=<DB>,fw_type=form
COM is_job_open,job=<J>
COM info,out_file=<new_file>,write_mode=replace,units=mm,args= -t matrix -e <J>/matrix
COM matrix_add_layer,job=<J>,matrix=matrix,layer=cmp,row=1,context=board,type=signal,polarity=positive
COM matrix_add_layer,job=<J>,matrix=matrix,layer=sld,row=2,context=board,type=signal,polarity=positive
COM matrix_add_layer,job=<J>,matrix=matrix,layer=drill,row=3,context=board,type=drill,polarity=positive
COM matrix_add_layer,job=<J>,matrix=matrix,layer=cutout,row=4,context=board,type=rout,polarity=positive
COM matrix_layer_drill,job=<J>,matrix=matrix,layer=drill,start=cmp,end=sld
~~~

J 是随机短名。库及同名检查通过后只允许一次创建，回读空矩阵并绑定实际库、会话、Job 和目录身份。创建后本机 is_job_open 返回 yes。若返回 no 才需显式 open_job。校准 Step 按下节相同的编辑步骤设置矩形，先完成一次保存重开。

### 原生复制与 SET

**copy_entity 会覆盖同名目标。** 每次先查实际 Matrix、磁盘、打开列表和源编辑器。只有目标 Step 未占用时才复制。示例为 C，实际 source_name 均为 pcs。

~~~text
COM copy_entity,type=step,source_job=<source_C>,source_name=pcs,dest_job=<J>,dest_name=<pcs_C>
COM save_job,job=<J>
COM create_entity,job=<J>,is_fw=no,type=step,name=<set_C>,db=<DB>,fw_type=form
COM editor_group,job=<J>,is_step=yes,name=<set_C>
COM open_entity,job=<J>,type=step,name=<set_C>,iconic=no
COM editor_group,job=<J>,is_step=yes,name=<set_C>
AUX set_group,group=$grp
COM units,type=mm
COM get_units
COM editor_group,job=<J>,is_step=yes,name=<set_C>
AUX set_group,group=$grp
COM profile_rect,x1=0,y1=0,x2=288.6,y2=132.4
COM editor_group,job=<J>,is_step=yes,name=<set_C>
AUX set_group,group=$grp
COM sr_tab_add,line=0,step=<pcs_C>,x=9.0750000,y=122.8440490,nx=1,ny=1,dx=0,dy=0,angle=90,mirror=no,flip=no
~~~

open_entity 的返回组号保存为 grp，0 有效，-1 表示没有打开的编辑器。每次使用编辑器命令前核对 editor_group，再以 AUX 绑定。示例只列首片，其他片位按各自坐标逐条追加。复制后会校验副本再继续。编辑结束时按同一分组规则执行 editor_page_close，并保存目标。

### Panel 与重开复核

Panel 同样先建 Step、打开编辑器、核对组和毫米单位。下列节选省略重复的组检查和另四个 SET 实例。line=0 追加一行。

~~~text
COM create_entity,job=<J>,is_fw=no,type=step,name=panel,db=<DB>,fw_type=form
COM open_entity,job=<J>,type=step,name=panel,iconic=no
COM units,type=mm
COM profile_rect,x1=0,y1=0,x2=404.4,y2=443.7
COM sr_tab_add,line=0,step=<set_C>,x=142.4000000,y=145.1000000,nx=1,ny=1,dx=0,dy=0,angle=270,mirror=no,flip=no
COM editor_page_close
COM save_job,job=<J>
COM close_job,job=<J>
COM is_job_open,job=<J>
COM open_job,job=<J>
COM is_job_open,job=<J>
COM info,out_file=<new_file>,write_mode=replace,units=mm,args= -t step -e <J>/panel
COM info,out_file=<new_file>,write_mode=replace,units=mm,args= -t step -e <J>/panel -d PROF
COM info,out_file=<new_file>,write_mode=replace,units=mm,args= -t layer -e <J>/<pcs_C>/cmp -d FEATURES
COM info,out_file=<new_file>,write_mode=replace,units=mm,args= -t layer -e <J>/<pcs_C>/drill -d TOOL
~~~

只保存和重开本轮目标，未指定 override=yes。关闭后查 no，打开后查 yes。父层允许自身没有图元，必须展开实际子引用。

## 原点、角度与 Datum

计算一律用 mm，X 向右，Y 向上。输入角度逆时针为正。非对称单板四向校准确认本机 Genesis 正角为顺时针，写入或解读都用 `(360 - angle) % 360`。最终物理角度为两级逆时针角之和模 360。C 的 270° 与 90° 写成 90° 与 270°，合成 0°。

- PCS 输入 P 是目标轮廓包围盒中心。源轮廓中心 C 由最小和最大坐标取中点。D 是和 C 同坐标系的子 Step 锚点，R 是逆时针旋转。写入锚点 `P + R(a) × (D − C)`。若已使用 Datum 局部坐标，令 D 为零，不能重复减偏移。
- SET 输入 (X,Y) 是旋转后包围盒左下角，未旋转宽高 W、H。任意局部点 (u,v) 在 Panel 中的坐标如下。用锚点坐标代入即可。工艺边已计入 X、Y，不再加 10 mm。

| 逆时针角 | Panel 坐标 |
|---:|---|
| 0° | (X+u, Y+v) |
| 90° | (X+H−v, Y+u) |
| 180° | (X+W−u, Y+H−v) |
| 270° | (X+v, Y+W−u) |

本次五个源的 Datum 和 Profile 最小坐标均为零。**非零 Datum 只有数学推导和离线单测**，现场入口拒绝未标定的非零基准。未验证镜像、非直角、非单位阵列、子 Step 依赖或任意坐标系。

## 图层合并与几何验收

目标按五份 Matrix 的并集预建四行。依次检查名称、用途、层序、极性、钻孔跨度。cmp 顶铜、sld 底铜、drill 从 cmp 到 sld，第四行 cutout 为 ROUT。现场 ROUT 的跨度字段也返回 cmp、sld。所有 PCS 共享行定义，图元和刀具按子 Step 分开核对。只有 D 的 cutout 有四个闭合内槽，另四个副本的 cutout 无图元。刀号不跨 PCS 重新编号。异名映射、极性冲突或不明工具定义应停写并由 CAM 工程师确认。

- 每次新增 PCS 复核已有副本。比较完整几何行和 TOOL，保留板边延伸。属性文件会补齐默认值，将显式值逐项核对，额外项与校准 Step 的默认值对照，单列实体版本变化。没有通过缩放或裁切来调整排版。
- 现场以 gSRstep、gSRxa、gSRya、gSRangle、gSRmirror、gSRnx/ny、gSRdx/dy 和边界字段读取，另对照 gREPEAT。非空表中未单列 gSRflip。现有 Gateway.read 的 sourceInstances 使用 gSRx/y，正式适配需兼容字段差异，不能以缺失值代替零。此次 nx=ny=1，dx=dy=0。
- 重开后按来源和坐标匹配行，38 片全部通过。中心最大单轴差 0.000001 mm，包含 C 第 1 片 X。父层图形范围独立比较的最大差 0.0000125 mm，出现在 B 的最大 Y、C 的最小 Y、D 的最大 X。均低于本次传递判据 0.01 mm。A 的首排外框 Y 约 −0.00019 mm，按输入原样保留。
- 298 个特征点由真实副本和回读阵列重构。编辑器另抽查 76 个孔和 32 处内槽，其中两处孔放大确认。未另行导出平铺版进行精密测量。图形方向和可见性由截图辅助核对，误差取自数值回读。

## 失效处理与后续边界

直接通过 stdin 连发只读查询未获可靠回应，改用安装包有示例的 script_run。现场主验证记录的 76 次外层进程退出码均为 0，但子命令仍可失败。editor_page_close 后组号可能尚在，现场保护检查中止了一次取图，复核后才继续。每次均需核对脚本结束标记、每条 STATUS、READANS 和实际结果。对话框、超时、会话漂移或状态不明时停止写入，先只读核对，禁止盲重发。

可基于此验证设计在线任务。仍需由 Mac 端统一确定协议、身份与权限、请求幂等、独占会话、执行中断对账和复核状态。此次未生成工艺孔、MARK、补偿或分板路径，不能据此放行生产。

该报告可独立共享。实测运行目录中的命令日志、原始 INFO、源哈希、完整坐标、截图与环境资料仅在 Windows 留存。
