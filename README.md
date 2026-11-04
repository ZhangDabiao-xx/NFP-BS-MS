# NFP-BS-MS

本项目求解带优先级约束的矩形与不规则图形排样问题。运行路径分为互不干扰的基准链与 Agent 优化链：基准结果始终可重复，Agent 结果始终单独留存并接受验证。

## 代码主干

```text
BaselinePackingApplication
  -> PackingPipeline
     -> NfpStitchingRouter        # 按几何非矩形数量分流
        -> BatchBlockStitcher    # 旧路线，保留原算法
        -> LargeScaleNfpStitcher # 大规模有界 NFP 组块
     -> NFPToBeamSearchBridge     # 生成 material.csv / workpiece
     -> PriorityFirstPacker       # 优先件先排、普通件填充、全局重排

AgentOptimizationApplication
  -> nfp     -> NfpAgentExperiment -> NfpAgentOptimizer
  -> packing -> PackingAgentWorkflow
```

`org.example.nfp` 只负责几何与 NFP 组块；`org.example.beamsearch` 只负责矩形优先级排样；`org.example.agent` 只包含明确触发的优化实验与代码优化闭环。两个可视化类独立读取结果，不参与求解主干。

## 基准启动入口

`org.example.application.BaselinePackingApplication` 是 Maven 默认入口，也是唯一的基准入口。它不会读取或调用任何 Agent。

```powershell
mvn exec:java
mvn exec:java '-Dexec.args="data/inputData2/Cabinet1.json"'
mvn exec:java '-Dexec.args="data/inputData2/Cabinet1.json data/custom-nfp data/custom-packing"'
```

输入可以是一个 JSON 案例或案例目录。传入三个参数时，第二、第三个参数分别是 NFP 与排样输出目录；桥接文件写入 `<packingOutputDirectory>/material/<案例名>/`。无参数或只传输入时，结果使用混排入口顶部的 `NFP_OUTPUT_DIRECTORY` 和 `PACKING_OUTPUT_DIRECTORY`，默认分别为 `data/irrectangle/test1_300s/NFP` 与 `data/irrectangle/test1_300s/Packing`；三个参数仍可覆盖输入、NFP 输出和排样输出。入口启动时打印实际绝对路径。

## 公平比较的全局排样计时

手动修改 `PackingRuntimeConfig.GLOBAL_PACKING_TIME_SECONDS`（当前 300 秒）。纯矩形与混合排样共用一个单调时钟截止时间，覆盖下界计算、优先初排/优化、普通件插入、普通件初排/优化。NFP 阶段单独计时，不占该排样预算。

混排优先阶段软配额为 `T × LBp / LBall`，比例上限为1。两个下界分别针对拼接后优先组块和全部组块的外接矩形，按实际副本数和各自允许旋转方向计算，取面积、DFF及适用时BM下界的最大值。下界仅用于配额，不新增优化器的下界停止条件，也不代表原始多边形案例的全局下界。下界预计算计入全局时间并从优先配额扣除；优先优化使用配额减去下界预计算和优先初排实际耗时后的非负剩余时间。优先初排同时受全局时限和单板束搜索最多1秒约束，不受软配额限制。插入阶段为后续普通初排保留时间，普通初排和优化使用全局剩余时间；没有普通件时跳过插入。纯矩形入口不新增配额预计算，继续使用完整预算。优先和普通初排均保留单板1秒束搜索上限（`PackingRuntimeConfig.INITIAL_BOARD_TIME_SECONDS`）；单板到时继续后续板，全局到时停止整个案例。无进展时的原有贪心兜底仍受全局时限约束。

各阶段到达全局时间后停止后续搜索；完整解可能来不及产生。`total.txt`、控制台和 `run-report.json` 区分 `TIMEOUT`、是否已有完整解、超时阶段及未排数量。部分布局只供诊断，不是完整可行解，不能用更少的板数参与排名。已有完整解而优化到时的案例会同时记录 `TIMEOUT` 和 `complete=true`。

所有新输出时间均为秒：`total.txt` 和控制台列出 NFP、五个排样子阶段、初排/优化累计、总排样时间、NFP 加排样合计与全局设置值。报告版本 1.3 使用 `timingSeconds`，监控时间字段使用 `...Seconds`；旧结果不改写，读取程序需要按版本识别。结果整理及写盘允许在停止搜索后完成；`Running time` 另含运行器输入输出开销，不属于搜索预算。

## 普通件插入与完整解时间保护

插入阶段一次性生成轻量候选类型顺序，保持原面积与尺寸评分以及稳定排序的平局顺序，不为每次选择重新创建全部 `GeneralBlock`。每个类型仍按“成功则继续下一副本，失败则换类型”处理。先在当前空闲矩形中尝试直接放置，保持既有物品坐标不变；无可行空隙时，再把当前板全部物品和候选一起做单板重排。单板验证最多构造一张板，实际剩余数量为零时可提前返回；贪心估分不能替代完整放置检查。失败或达到插入截止时间时保留原板和准确的剩余数量。

在进入插入阶段时计算普通件矩形面积下界 `Lo = ceil(普通件矩形总面积 / 板面积)`，保留 `min(全局剩余时间, Lo × 单板初排时间 × ORDINARY_INITIAL_RESERVE_FACTOR)`。系数在 `PackingRuntimeConfig` 手动设置，默认 `2.0`。插入软截止为全局截止减去保留时间；到达软截止转入普通初排，不标记全局超时。该估计不是额外板数下界，也不是完整解的数学保证。

`run-report.json` 增加 `insertionMonitoring`：候选池构造次数、候选尝试/面积拒绝次数、直接插入和重排成功次数、单板重排次数、各项实际秒数、保留初排时间和停止原因。`total.txt` 与控制台同步打印摘要。纯矩形入口和 NFP 求解不经过这些插入改动。

验证脚本 `src/test/python/benchmark_insertion.py` 对工业十二案例和 ALClass 十二案例重放同一份冻结 NFP 输出，使用修改前后两个程序、相同的 600 秒排样预算和 JVM 参数。重放不重算 NFP，NFP 时间列为零，单独衡量排样修改。输出目录为 `data/verification/insertion-20261103`，每个案例保存两版本原始输出、校验结果及插入监控；完整性和 `(Np,Nb)` 必须一起比较，不能以未排完的板数声称改进。

下界配额对照使用同一脚本加 `--families industrial --seconds 300`，结果单独写入 `data/verification/quota-lower-bound-300s-20261104`，不覆盖前次600秒插入实验。运行 `summarize_insertion.py <结果目录> --comparison allocation` 独立检查几何、数量和方向并汇总。`run-report.json` 的 `priorityTimeAllocation` 记录两个下界、配额比例和计算秒数，`timingSeconds.allocationLowerBounds` 单列预计算开销；`total.txt`与控制台同步输出。

## 大规模不规则物品的独立 NFP 路线

`NfpRoutingConfig` 集中配置路线和新路线资源限制。默认 `AUTO`，原始物品中**几何非矩形数量严格大于 95** 时采用新路线，未超过时调用原 `BatchBlockStitcher.stitchCase`。该统计不含规则矩形，也不是拼接后的块数。原十二个工业案例均未超过阈值；直接调用 `BatchBlockStitcher` 仍执行原算法，纯矩形入口不经过此分流，Agent 不会因分流启用。

| 参数 | 默认值 | 含义 |
| --- | ---: | --- |
| `MODE` | `AUTO` | 可设 `LEGACY`、`LARGE_SCALE` 强制路线；也可用 JVM `-Dnfp.route=LEGACY` |
| `IRREGULAR_THRESHOLD` | 95 | 严格大于此值启用新路线 |
| `BEAM_WIDTH` | 4 | 每层保留的搜索节点数 |
| `TOTAL_TIME_SECONDS` | 300 秒 | 新路线组块搜索预算，独立于排样预算 |
| `ROOT_TIME_SECONDS` | 5 秒 | 每个根的搜索预算 |
| `CACHE_ESTIMATED_BYTES` | 64 MiB | 新缓存的保守估算容量上限，同时最多 4096 条 |

新路线逐根提交：根节点最多保留 `w²` 个子节点，其余父节点各保留 `w` 个，流式合并为下一层的最优 `w` 个。父节点不与子节点竞争下一层名额；另外保存合法的历史最佳组块，避免较差的末层覆盖较好的中间结果。只有提交组块后才从可用物品中移除其成员，其他分支不能提前占用物品。初步物品筛选分别保留根阶段 32 件、后续阶段 16 件；每对物品最多采样 512 个位置、保留 2 个合法放置；每块最多 20 件。这些参数可通过不可变 `Settings` 显式传入。

此路线用候选截断换取时间和内存可控，不保证复现旧路线的组块或取得同等解质量。它复用原评分和精确几何检查，但不会构造所有旋转、位置和全部可用物品组合。缓存仅保存平移归一化的基础 NFP 轮廓，采用 LRU 淘汰，不引用搜索节点。完整 `Block` 只在有界候选集合中保留；它们仍包含几何副本，不能把缓存容量误认为整个 JVM 的堆占用上限。

搜索到时后提交已经找到的合法最佳块，剩余物品保留为单件，继续后续排样。几何运算之间协作检查时间；当前一次不可中断几何运算、必要的覆盖验证和结果写出可能产生少量超时。输出前重新核对原始 ID 恰好出现一次、优先级一致、刚体变换、原允许方向、板材可容纳性、组内不重叠及连通性。验证失败直接报错，不把错误组块传入排样。

矩形桥接器只能表达基准方向和额外 90 度。新路线输出前会整体旋转组块到原本允许的方向，并将方向集合收敛为 `[0]` 或 `[0,90]`；例如原 `[90,180]` 整体转 90 度后变为 `[0,90]`，原 `[0,270]` 整体转 270 度后变为 `[0,90]`。成员的相对角、平移向量和点集同步变换，不能只改方向标签。不可表达的额外方向可以舍弃，但绝不扩张原允许方向。旧路线不调用此适配，不修改既有桥接器行为。

每个案例额外输出 `<案例名>.nfp-report.json`，记录 NFP 时间（秒）、20 毫秒采样的已用堆峰值、基础 NFP 调用次数、缓存命中/淘汰和峰值条目数、候选规模、停止原因和验证结果。`peakCacheEstimatedBytes` 是新缓存容量估算，不是实测 retained size；旧缓存未做字节估算，报告为 `null`。旧路线未运行新验证器时，`coverageAndGeometryValidated=false` 表示未验证，不表示验证失败。

### 可复现的验证与比较

算法单元测试与既有回归测试一起执行：`mvn test`。原十二案例的参考文件必须在修改前使用冻结的旧程序生成，保留原始文件、SHA-256 和输入哈希。之后使用以下脚本验证强制旧路线逐字节一致，不会重新生成或覆盖参考结果：

```powershell
python src/test/python/verify_nfp_legacy.py --java "D:/java/jdk17/bin/java.exe" `
  --jar target/JsonShapeVisualizer-1.0-SNAPSHOT.jar `
  --output data/verification/legacy-recheck
```

ALClass 对照使用独立 JVM、相同 2 GiB 堆、每 JVM 一个活动处理器及相同 Serial GC；默认两个不同案例并行，成对路线在同一案例内顺序运行、交替先后。以下实验参数仅影响实验 JVM，**不修改正式排样的 600 秒或初排单板 1 秒限制**：

```powershell
python src/test/python/benchmark_nfp.py --java "D:/java/jdk17/bin/java.exe" `
  --jar target/JsonShapeVisualizer-1.0-SNAPSHOT.jar `
  --output data/verification/alclass-new-comparison `
  --nfp-seconds 60 --packing-seconds 600 --workers 2
```

脚本拒绝覆盖已有实验目录。`protocol.json` 保存预算、JVM 参数、程序及输入哈希；每案例每路线保存控制台、NFP 组块/指标、完整排样输出和 `measurement.json`；汇总为 `comparison.csv`。仅完整且通过排样校验的解填写 `(Np,Nb)`，其中 `Np` 为含优先件板数、`Nb` 为总板数。优化到时但已有完整解仍可填写目标值；初排或 NFP 未完成则留空。强制旧路线达到实验 NFP 预算时停止并标记超时，不接续部分组块；新路线可通过单件兜底形成完整组块。这是受限资源下的可解性比较，旧路线超时不能解释为新路线的解质量更优。

全部案例结束后，可运行 `python src/test/python/summarize_nfp_benchmark.py <实验目录> --plot` 生成中文 `report.md`、数值 `summary.json` 及矢量 PDF/SVG 四联图。绘图需要 `reportlab`；汇总本身不需要额外 Python 包。图中分别展示 NFP 时间、采样堆峰值、缓存峰值条目和完整解板数，明确标注旧路线的时间截断；`--allow-partial` 仅用于中途检查布局，会显示未完成标记。

已用堆峰值为采样观测，可能漏过短时分配峰值；强制外部终止时仅保留最近心跳的观测下界并标记测量不完整。原始日志和单次测量不应用来声称统计显著性。论文实验应在独占机器上使用 `--workers 1`，报告硬件、JVM 和多次重复结果；有时限截断的旧路线时间和内存不能作为其自然完成值或用于精确加速比。

## 混合排样收敛统计

在 `BaselinePackingApplication` 顶部集中设置三个参数：

- `ENABLE_CONVERGENCE_STATISTICS`：默认 `false`，只有设为 `true` 才采集和写出统计文件；
- `CONVERGENCE_SAMPLE_INTERVAL_MS`：默认 `1000` 毫秒，在局部尝试结束后按实际时间采样；
- `CONVERGENCE_OUTPUT_DIRECTORY`：默认 `data/irrectangle/packingConvergence1`，可修改为其他目录。

启用后，每个案例输出 `<统计目录>/<案例名>/priority_optimization.csv` 和
`ordinary_optimization.csv`。两阶段分别从零计时，不包含 NFP、初始排样和普通件插入。
除常规采样外，初始点、历史最高评分刷新、成功减板和最终点始终保留，因此行间隔不一定相等。
没有对应优化阶段时，该 CSV 写入 `skipped` 行，评分留空。纯矩形入口及原有无配置调用不启用此功能。

新 CSV 绘图使用秒列 `elapsed_s` 作横坐标（历史 `elapsed_ms` 不改写），`score_u_squared`（当前评分）或
`best_score_u_squared`（历史最好评分）作纵坐标。历史最好评分适合画阶梯图；当前评分为稀疏采样值，不能视为全部提交的精确轨迹。评分为整体矩形利用率的平方：
`U = S / ((Nb - 1 + min(Uj)) * W * H)`，`score = U * U`。
面积统一采用传入优化阶段的矩形面积（NFP 拼接块的外接矩形），单位为平方毫米；
分子 `S` 为该阶段固定的全部输入矩形面积，各板 `Uj` 同样使用矩形占用面积，最低利用率板作为计算上的末板。
CSV 总面积列名为 `total_rectangle_area`；评分列保持不变，时间列改为秒单位的 `elapsed_s`，绘图读取器须识别新列名。
最终排样报告中的真实多边形利用率统计保持不变，因此其数值不必与收敛 CSV 相同。
旧 CSV 仍为原面积口径，不能通过改列名转换；需要重新求解才能生成矩形口径的收敛数据。
搜索中仅缓存数值，整个案例结束后统一写盘；采样步长很小时会增加统计开销。

## Agent 启动入口

`org.example.agent.AgentOptimizationApplication` 是唯一的 Agent 启动入口，必须显式指定模式：

```powershell
# NFP Agent：对案例或案例目录生成独立的受限候选实验
mvn exec:java -Dexec.mainClass=org.example.agent.AgentOptimizationApplication `
  '-Dexec.args="nfp data/inputData2/Cabinet1.json 4"'

# Packing Agent：基于已有的 baseline 排样结果执行“决策 -> 修改 -> 编译/重跑验证”闭环
mvn exec:java -Dexec.mainClass=org.example.agent.AgentOptimizationApplication `
  '-Dexec.args="packing data/BA06_Packing/Cabinet1"'
```

NFP Agent 的实验产物写在 `BA06_Packing/<案例名>/llm/nfp-agent/`，不会覆写 baseline 的 NFP 或排样文件。Packing Agent 需要先有 baseline 运行生成的 `llm/run-report.json` 与 `material/<案例名>/` 桥接输入；每次候选修改都会写入独立 `llm/iteration-XX/` 目录，验证失败会恢复源码。

调用远程模型前，在 `src/main/java/org/example/agent/DeepSeekConfig.java` 中配置 API Key、URL 与模型。不要提交真实密钥。

## CLASSData 纯矩形入口

`org.example.application.RectanglePackingApplication` 独立处理 CLASSData 的纯矩形案例，不经过 NFP，也不改变不规则图形 baseline。入口顶部的三个常量用于配置：

- `INPUT_PATH`：CLASSData 根目录、编号子目录，或一个 `.txt` 案例；
- `OUTPUT_DIRECTORY`：结果根目录；
- `ALLOW_ROTATION`：所有矩形共用的 90° 旋转开关。

每个 `.txt` 的每行是两个矩形尺寸。程序从相同编号的 `material_XX.csv` 读取板材规格，将全部工件标记为优先件后复用现有优先件排样和全局重排优化。

该入口按完整案例计算一次矩形板数下界，并使用同一个 `ALLOW_ROTATION` 参数决定下界的旋转条件。
初始解达到下界时跳过全局重排；成功减板后达到下界时立即结束后续重排。默认使用面积、DFF 和适用时的 BM 下界，
不启用较耗时的 CCM_1。下界计算耗时单独记录，不扣减重排预算。`optimized.log`、`total.txt` 和
`llm/run-report.json` 会记录下界、旋转条件及停止原因。混合排样与 Agent 原有调用路径不启用此功能。
下界模块与独立验证方法见 [lb 说明](src/main/java/org/example/beamsearch/lb/README.md)。

```powershell
mvn exec:java -Dexec.mainClass=org.example.application.RectanglePackingApplication
```

## 可视化入口

```powershell
# NFP 拼接结果
mvn exec:java -Dexec.mainClass=org.example.nfp.visual.OutputDataVisualizer `
  '-Dexec.args="data/BA06_NFP data/NFPPicture1"'

# 排样结果
mvn exec:java -Dexec.mainClass=org.example.visualizer.PackingResultVisualizer `
  '-Dexec.args="data/BA06_Packing data/visualResult1"'
```

## 验证

```powershell
mvn clean test
mvn package
```
