# 原始工程预览 · Mac 端对接

## 1. 服务端派单

保持原设备、工程库、租约、续租、幂等和文件摘要校验。先让服务端能解析新操作，再重启 Windows 连接器。GATEWAY 在心跳、能力登记、领任务的 `operations` 中会同时包含 `READ_PCS` 和 `PREVIEW_PCS`。只把预览派给声明支持它的工作站。原始预览在网页上提供独立入口，直接传用户输入的 Job 和 Step，跳过产品型号映射。生产入口仍用 `READ_PCS`。

下面只列预览特有字段，沿用原任务其余字段，包括 taskId、runtimeProfileId、租约和设备身份。

```json
{
  "operation": "PREVIEW_PCS",
  "executionMode": "GATEWAY",
  "target": {"libraryId":"LIB-A","job":"gc2432533a0","step":"raw"},
  "requiredOutputs": ["DATUM","MATRIX","LAYER_SET"]
}
```

预览可省略 productCode。不要沿用生产必需项 PROFILE、TOP_COPPER、DRILL。任务表、缓存键、进度查询和重试都要区分操作类型，禁止预览结果被复用为生产快照。原任务若已失败，用新任务号重试。单次预览可能执行多次 Gateway 查询，服务端依照正常心跳续租，页面异步查询进度。

## 2. 文件与回执

继续用原 artifacts、PUT、result 和 receiptId 协议。预览成功回报含 `operation=PREVIEW_PCS`、`status=SUCCEEDED`、`previewOnly=true`、`warnings`、`actual`、`sourceInstances`、`sourceToPcs`、`manifestRef` 和 `manifestSha256`。按任务类型和 previewOnly 双重校验，缺失标记须拒收。预览无需生产 profileRef、topCopperRef、drillRef。失败仍按 WAITING_OPERATOR 和 code 处理。生产结果的必需引用校验保持不变。

清单也有 `previewOnly=true` 和 `warnings`。按 `files[].fileRef` 取原始 INFO，校验大小和 SHA-256。Windows 单次本地试读的同一位置用 `file` 表示本地文件名。按 artifactKey 区分同角色的多个文件。

| role | 预览处理 |
| --- | --- |
| MATRIX / STEP | 原始矩阵和 Step 信息，保留基准点。 |
| PROFILE | 仅当原始轮廓能通过校验时提供。 |
| CANDIDATE_PROFILE | 可选的推断板框，使用 OB/OS/OE 格式。始终标注待确认。 |
| TOP_COPPER / BOTTOM_COPPER | 铜层候选，origin=NAME 表示按名称推断，MATRIX 表示根据明确侧别识别。 |
| DRILL_REFERENCE | 仅显示钻孔参考图，不当作 DRILL、刀具或真实孔位。 |
| RAW_LAYER | 未识别或多义的图层，按 originalName 展示。 |
| SYMBOL | 自定义光圈的 FEATURES 定义，以 symbolName 为键。 |
| MANIFEST | 汇总文件，单独上传。 |

图层保留 context、type、side、polarity、sequence、layerId、originalName。side=none 表示原始资料未指定侧别，不能据此丢弃 origin=NAME 的预览。featureCount 是图元记录数，包含板框线及图纸标记，不代表孔数或铜面积。

## 3. 渲染与页面

- Windows 输出 GENESIS_INFO，坐标单位 mm。先建立 SYMBOL 字典，再解析 FEATURES。处理线、弧、面、焊盘及自定义光圈相对原点、旋转和镜像。所有层共用同一个坐标变换，勿重复缩放、勿自动镜像底面。禁止执行 INFO 里的脚本语句。
- 只要预览有可渲染图层就允许查看。板框优先用 PROFILE，其次 CANDIDATE_PROFILE。二者均无时仅按图形范围取景，不补造板框。原始图层含定位标记及尺寸线，参考图可单独切换全图。
- 界面始终显示“仅供预览，未通过生产校验”。显示名称推断、无有效板框、候选板框、空层、钻孔未核实等提示。缺失层按缺失展示，不生成假图。服务端与页面均禁止直接进入生产 SET、Panel、放行或生产复核。
- 预览只在三层均有图形、且顶铜、底铜和参考图存在唯一重合的简单闭合直线环时推断轮廓。方向和线段顺序可不同，坐标必须一致。复杂弧形、槽孔、轮廓断点、多义图层需要人工核对。不会用推断数据修改原工程。

## 4. 联调样板

用 `gc2432533a0/raw` 新建预览任务。预期看到 cmp、sld、drl 和候选板框。cmp、sld 为名称推断，drl 为参考图，预计 4 个自定义光圈。核对任务 ID、清单、回执及实际渲染图。对同一 Job 另发生产读取，应继续返回 CAM_TOP_COPPER_MISSING。
