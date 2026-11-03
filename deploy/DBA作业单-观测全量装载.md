# DBA 作业单：A 院 `fact_observation` 全量装载 + 修订层

| 项 | 内容 |
|---|---|
| 作业编号 | OPS-2026-11-02-01 |
| 目标实例 | A 院 MariaDB 10.5.6（`<MY_HOST>:<MY_PORT>`） |
| 目标库 | `zing_ccr_db_prod`，表 `fact_observation`、`fact_observation_revision` |
| 前置批次 | `full-20261101`（STG 观测已抽取完成，18,123,679 行） |
| 预计耗时 | **主作业 6–16 小时**（视实例当时 IO 负载，见 §10）；**修订层另加 1–3 小时**（§8） |
| 执行窗口 | **20:00 – 次日 08:00**，必须连续 |
| 可中断性 | 主作业**可中断**，重跑即从断点继续；**修订层不续跑**，中断需整批重来（§8.3） |
| 作业性质 | 只读源库 `stg_observe_module_item_record` 与 `patient_*_module_item_history`，只写目标库 |

> 本作业单**不涉及** B 院（达梦侧观测已装完：8,546,220 行，对账平衡，26 分钟）。
>
> **两段作业，先主后修订**：先把 `fact_observation`（当前值）装完，再跑修订层（改值前旧值）。
> 两者数据不重叠，技术上互不依赖；先装主表是为了尽早看到体征填充率是否恢复，
> 而修订层不跑不影响任何统计结果——它只用于敏感度分析与审计追溯。

---

## 1. 为什么要单独做这次作业

`fact_observation` 是 STG 1,812 万行的落点，目前只装了约 31 万行。直接后果是
APACHE II 的体温/血压/心率/呼吸四项填充率只有 5.6%，页面上的质量指标看起来像
「取数写错了」，实际是**数据还没装完**。

装完之后需要重跑两个派生层（§7），APACHE II 与 SOFA 的体征项才会补齐。

**为什么交给 DBA 在夜间做，而不是开发侧顺手跑：**

2026-11-01 曾在业务时段连续跑了几小时全量装载，把本实例的 IO 打满
（`innodb_buffer_pool_size` 仅 128MB，而 `fact_observation` 数据+索引 922MB、
`stg_observe_module_item_record` 4.6GB、`innodb_io_capacity=200`），
**影响到了科室业务系统的使用**。这是本项目最高优先级的约束：
此后所有批量装载只在 20:00–08:00 执行。

工具里已内置两道闸门，白天启动会被直接拒绝（`exit 2`），不是靠人自觉。

### 1.1 修订层是这次一并要做的第二段

护士改数时，源系统把旧值追加进 `patient_observe_module_item_history`，并在
`_record` 里原地更新。**只取 `_record` 会让「改之前记的是什么」永久消失**——
A 院实测被改写掉的旧值约 130 万行（observe 1,295,515 / io 162,015），
而且这些旧值的 `del_flag` 仍是 0，不会有任何迹象提示「少了东西」。

所以本次多装一张 `fact_observation_revision`，只保存**被改写掉的那些版本**，
最新版本（= 当前值）仍由 `fact_observation` 承载，两者不重复。

| 模块 | record | history | 旧值上限 | 是否纳入 |
|---|---|---|---|---|
| observe | 13,851,032 | 15,146,547 | 1,295,515 | ✅ |
| io | 977,302 | 1,139,317 | 162,015 | ✅ |
| measure | 7,561,818 | 7,489,020 | —（history 反而少 72,798） | ❌ 覆盖不全 |
| crrt / ecmo | 634,834 / 54,987 | 661,485 / 57,601 | 26,651 / 2,614 | ❌ 无字典，取不到 `item_id` |

实际覆盖 observe + io 两模块，约 146 万行，**占全部旧值的 98%**。
measure 之所以排除：它的 history 比 record 还少 7.3 万行，
意味着「改成现在的值之前是什么」有一部分根本不在 history 里；
建进来会得到一张看似完整、实际有洞的表，比没有更危险。

---

## 2. 前置检查（5 项，缺一项就不要开始）

| # | 检查项 | 命令/方法 | 不满足怎么办 |
|---|---|---|---|
| 1 | 建表脚本已执行 | 见下方 SQL，应能查到 `job_etl_checkpoint` 与 `fact_observation_revision` | 分别执行 `deploy/sql/mysql/011_etl_checkpoint.sql`、`014_fact_revision.sql` |
| 2 | 磁盘余量 ≥ 4 GB | `df -h` / 实例所在盘的剩余空间 | 先清理或扩容。主作业约产生 1 GB 数据+索引，修订层再加约 300 MB，另需 undo/binlog 余量 |
| 3 | JDK 21 可用 | `D:\work\app\JDK\bin\java.exe -version` 应显示 `21.x` | 装 JDK 21；本项目 class 文件版本为 65 |
| 4 | 配置文件就位 | `tools/dm-probe/dm-probe.local.properties` 存在且 `my.url` 指向 A 院 | 见 §3.2 |
| 5 | 两段作业都已编译 | `out\` 下有 `ObsOnly.class` 与 `RevOnly.class` | 见 §3.3 |

检查 1 的 SQL（只读，秒级）：

```sql
SELECT table_name FROM information_schema.tables
 WHERE table_schema = 'zing_ccr_db_prod'
   AND table_name IN ('job_etl_checkpoint', 'fact_observation_revision');
-- 期望 2 行
```

> 少 `job_etl_checkpoint`：主作业仍能跑，但**失去断点续跑**——中断一次就得从头再来。
> 本作业预计 6 小时以上，没有续跑等于「大概率装不完」，所以请先补表。
>
> 少 `fact_observation_revision`：主作业不受影响，**修订层会直接报「表不存在」**。
> 补执行 `014_fact_revision.sql` 即可，不需要重跑主作业。

---

## 3. 准备运行环境

代码目录按 `d:\work\ResearchDataBase` 举例，实际路径以交付包为准。

### 3.1 生成类路径文件

`tools/dm-probe` 下的工具依赖主工程的编译产物与 Maven 本地仓库里的 jar。
类路径文件**不入库**（内含本机绝对路径），需要在目标机现场生成：

```powershell
cd d:\work\ResearchDataBase

# 1) 编译主工程（产出 target/classes）
mvn -o -DskipTests compile

# 2) 生成依赖类路径（83 个 jar，约 8 KB）
mvn -q -o dependency:build-classpath "-Dmdep.outputFile=tools/dm-probe/runtime-cp.txt"
```

`-o` 是离线模式。若本机没有完整本地仓库，去掉 `-o` 让它联网下载一次。

### 3.2 配置连接参数

```powershell
cd d:\work\ResearchDataBase\tools\dm-probe
Copy-Item dm-probe.local.properties.example dm-probe.local.properties
notepad dm-probe.local.properties
```

填 `my.url` / `my.user` / `my.pwd` 三项（A 院）。`dm.*` 三项本次用不到，但文件里
必须留着占位，否则 `DmEnv` 在类初始化时不会报错、只在用到时才报——留着更省事。

`my.url` 必须带这些参数：

```
my.url=jdbc:mariadb://<MY_HOST>:<MY_PORT>/?connectTimeout=8000&socketTimeout=15000&useSsl=false&allowPublicKeyRetrieval=true
```

> **不要调大 `socketTimeout`。** 装载池（`getEtl()`）在代码里已单独放宽到 7 小时，
> 站点配置的 15 秒是给页面查询用的。改这里不会加速，只会让页面接口在库卡住时挂得更久。

`dm-probe.local.properties` 已在 `.gitignore` 中，**不会被提交**。

### 3.3 编译装载工具

两段作业各有一个入口，都要编译：

```powershell
cd d:\work\ResearchDataBase\tools\dm-probe
$depCp = (Get-Content runtime-cp.txt -Raw).Trim()
$cp = "d:/work/ResearchDataBase/target/classes;$depCp"

javac -encoding UTF-8 -sourcepath . -cp $cp -d out ObsOnly.java
javac -encoding UTF-8 -sourcepath . -cp $cp -d out RevOnly.java
```

`-sourcepath .` 会自动带上同目录的 `DmEnv.java` 与 `ProdGuard.java`，不用逐个列出。
编译成功会在 `out\` 下生成对应 `.class`（含内部类）。

---

## 4. 白天自检（可选，约 10 秒）

正式作业前若想确认环境通、映射对，可以在**任何时段**跑 1 块样本。
样本模式只处理 2 万行、不写检查点、不清理旧数据、不做全表 `COUNT(*)`，
对源库的压力与一次普通页面查询同级：

```powershell
$depCp = (Get-Content runtime-cp.txt -Raw).Trim()
$cp = "out;d:/work/ResearchDataBase/target/classes;$depCp"

& 'D:\work\app\JDK\bin\java.exe' -Dallow.prod=true '-Dfile.encoding=UTF-8' `
  -cp $cp ObsOnly A full-20261101 --limit 1 --yes
```

期望输出（2026-11-02 00:07 实测）：

```
[ProdGuard] ObsOnly 已确认，开始执行（...）——样本模式，结果不能当作该批次装载完成的依据
✅ 源=20000 入仓=19580 过滤=420 隔离=0  8 s（8S）
对账通过：20000 = 19580（入仓）+ 420（过滤 420 / 隔离 0）
     · 420 行：过滤：患者 <id> 无 ICU 停留记录，不属于 ICU 白名单
     · 样本模式：仅处理 1 块（上限 1），未做全表对账；此结果不能当作该批次装载完成的依据
```

**自检通过的标准**：出现 `对账通过`，且结果文件 `obs-only-A-sample.txt` 里
「入仓 + 过滤 + 隔离 = 源」。

若在业务时段（08:00–20:00）跑**全量**（不带 `--limit`），会被直接拒绝：

```
拒绝启动：ObsOnly
原因：现在是业务时段（08:00–20:00），批量连库会拖慢科室业务系统
```

这是预期行为，不是故障。

> `-Dallow.prod=true` 是 `DmEnv` 的生产库闸门放行开关：`my.url` 指向非本机地址时
> 默认拒绝连接。它是「这道命令确实要连院内生产库」的显式声明，不是可以省掉的形式。
> 若改用环境变量 `CCR_ALLOW_PROD=1`，注意它一次设置会长期生效，忘了取消就再没有护栏——
> 请用命令行参数。

### 4.1 修订层的自检只能用 SQL，没有样本模式

`RevOnly` **刻意不提供 `--limit`**：修订层的幂等靠「按 `load_batch` 先清空再插入」，
样本模式若只跑一部分患者，会先删掉整批再只补回一小块——数据静默变少，而对账照样平衡。
所以白天想确认映射对不对，用下面这条只读 SQL 抽查一个患者即可（走 `patient_id` 索引）：

```sql
-- 任选一个在 record 里有数据的患者（LIMIT 不扫全表）
SELECT patient_id FROM zing_icu_db_prod.patient_observe_module_item_record LIMIT 1;

-- 把 <PID> 换成上面的值。看这个人有多少业务键存在多个版本
SELECT item_code, item_time, COUNT(*) AS 版本数
  FROM zing_icu_db_prod.patient_observe_module_item_history
 WHERE patient_id = '<PID>'
 GROUP BY item_code, item_time
HAVING COUNT(*) > 1
 ORDER BY 版本数 DESC
 LIMIT 20;
```

- **返回若干行** → 说明该患者确有改数，修订层会有数据可装，映射方向正确。
- **返回 0 行** → 该患者没被改过数，换一个再试；不代表全库没有旧值。
- 若连换 5 个患者都是 0 行，请**先不要跑修订层**，把患者 ID 与结果反馈给开发侧——
  那说明这批数据里确实没有被改过的记录，跑下去只会得到一张空表；
  也可能意味着取数口径需要复核，不应靠试跑来确认。

---

## 5. 正式执行（20:00 之后）

```powershell
cd d:\work\ResearchDataBase\tools\dm-probe

$depCp = (Get-Content runtime-cp.txt -Raw).Trim()
$cp = "out;d:/work/ResearchDataBase/target/classes;$depCp"

& 'D:\work\app\JDK\bin\java.exe' -Dallow.prod=true '-Dfile.encoding=UTF-8' `
  -cp $cp ObsOnly A full-20261101 --yes
```

**这条命令要跑 6 小时以上，请放在服务器会话里执行**
（`Start-Process` 重定向到文件，或 `nohup`/`screen`），不要在 RDP 窗口里挂着跑——
断线会带走进程。

建议的启动方式：

```powershell
Start-Process -FilePath 'D:\work\app\JDK\bin\java.exe' `
  -ArgumentList '-Dallow.prod=true','-Dfile.encoding=UTF-8','-cp',$cp,
                'ObsOnly','A','full-20261101','--yes' `
  -WorkingDirectory 'd:\work\ResearchDataBase\tools\dm-probe' `
  -RedirectStandardOutput 'obs-run.log' -RedirectStandardError 'obs-run.err' `
  -WindowStyle Hidden
```

### 5.1 它会做什么

```
1. 读 job_etl_checkpoint，看本批是否已有断点
   ├─ 有   → 从 watermark 之后继续，不删已装载数据
   └─ 没有 → DELETE 本批旧数据（分块、每块 2 万行），然后从 id=0 开始
2. 每批读 2 万行 STG → 映射 → 写入 fact_observation → 提交
3. 提交成功后写检查点（watermark = 已落库的最大源 id）
4. 全部跑完 → 清掉检查点 → 写 obs-only-A.txt
```

**本次作业的起点**：该批次已有一个断点
（`watermark=2364689`，`loaded_count=315,305`，2026-11-01 23:45 写入）。
所以第一次执行会**直接从第 2,364,689 号源记录之后续跑，不会删除已有数据**。
日志首行会是：

```
fact_observation 断点续跑：批次 full-20261101 从源 id > 2364689 继续（不重跑已提交部分）
```

只有检查点被清掉（例如有人手工执行了 `CleanCheckpoint`）时，才会走「先删旧数据」那条分支。
那种情况下删除阶段本身就要约 48 分钟——历史实测：1,932,538 行、22:46:10 → 23:34:26。

### 5.2 观察进度

工具**中途不打印**（只在结束时写结果文件）。进度看检查点表这一行：

```sql
SELECT watermark, loaded_count, update_time
  FROM zing_ccr_db_prod.job_etl_checkpoint
 WHERE task_code = 'etl_fact_observation'
   AND load_batch = 'full-20261101';
```

`watermark` 是已落库的最大源 id，`update_time` 每批刷新（约 8 秒一次）。
粗略百分比用它与本批最大 id 的比值：

```sql
SELECT MAX(id) FROM zing_ccr_db_prod.stg_observe_module_item_record
 WHERE load_batch = 'full-20261101';
```

> **不要在装载期间跑 `CheckpointProbe`**：它附带一次
> `SELECT COUNT(*) FROM fact_observation`，在百万行表上本身就是一次全表扫描，
> 会把刚被装载占满的 buffer pool 再挤一遍。上面两条 SQL 都走索引，代价可忽略。

进度判断的实用做法：每隔 30 分钟查一次 `watermark`，看它是否在推进。
**推进慢**是实例 IO 的客观限制（实测 300–850 行/秒），**不推进**才是问题。

---

## 6. 中断怎么办

**中止**：`Stop-Process -Name java`（或结束对应 PID）。
已提交的批次不会丢，检查点保留在最后一个提交位置。

**恢复**：原命令原样再跑一次，**不需要任何额外参数**：

```powershell
& 'D:\work\app\JDK\bin\java.exe' -Dallow.prod=true '-Dfile.encoding=UTF-8' `
  -cp $cp ObsOnly A full-20261101 --yes
```

日志里会出现：

```
fact_observation 断点续跑：批次 full-20261101 从源 id > 2364689 继续（不重跑已提交部分）
```

最多重做最后一批（2 万行，约 1 分钟）。**宁可重做，不可跳过**是这部分的硬约定。

历史两次中断都不是这次作业的配置问题，且都已修复：

| 中断时刻 | 报错 | 原因 | 状态 |
|---|---|---|---|
| 第 1840 秒 | `Connection is closed` | Hikari `maxLifetime` 默认 30 分钟（含抖动 1800–1845s），按连接年龄回收 | 已把 ETL 池调到 7 小时 |
| 第 5687 秒 | `Socket error` | 网络/服务端断连 | 已加断点续跑，重跑即续 |

所以**再断一次也不用紧张**，按上面重跑即可。但请把 `obs-run.err` 留下，
`Socket error` 反复出现说明链路本身需要排查。

---

## 7. 完成后的收尾（必须做，否则页面数字仍是旧的）

装载成功后 `obs-only-A.txt` 应显示 `✅`，且

```
源=18123679 入仓=... 过滤=... 隔离=... 
对账通过：源 = 入仓 + 过滤 + 隔离
```

此时 `fact_observation` 是完整的，但派生层还是按旧数据算的。
**按顺序**重跑两个派生（APACHE II 依赖观测、SOFA 依赖观测的 MAP）：

```powershell
# 1) APACHE II（依赖 fact_observation + fact_lab + fact_score）
& 'D:\work\app\JDK\bin\java.exe' -Dallow.prod=true '-Dfile.encoding=UTF-8' `
  -cp $cp Apache2Only A full-20261101 --yes

# 2) SOFA（依赖 fact_score + fact_bloodgas + fact_observation）
& 'D:\work\app\JDK\bin\java.exe' -Dallow.prod=true '-Dfile.encoding=UTF-8' `
  -cp $cp SofaOnly A full-20261101 --yes
```

KDIGO **不需要**重跑：它依赖 `fact_lab` + `fact_output`，不读观测。

派生层只读写 `zing_ccr_db_prod` 自身，几分钟完成，压力远小于观测装载。
但仍请放在同一夜间窗口内做完。

### 7.1 判据（作业是否算成功）

| # | 判据 | 怎么查 |
|---|---|---|
| 1 | 检查点已清空（说明跑完了，不是中断） | §5.2 那条 SQL 返回 0 行 |
| 2 | 对账平衡 | `obs-only-A.txt` 有 `对账通过` |
| 3 | APACHE II 体征填充率上升 | §7.2 |
| 4 | 结果文件已留档 | `obs-only-A.txt`、`apache2-only-A.txt`、`sofa-only-A.txt` |
| 5 | **修订层已装完（第二段）** | `rev-only-A.txt` 有 `✅`，见 §8 |

### 7.2 体征填充率的核对 SQL（只读，走索引）

```sql
SELECT COUNT(DISTINCT stay_id) AS 有体征
  FROM zing_ccr_db_prod.derived_apache2
 WHERE temp_value IS NOT NULL;

SELECT COUNT(DISTINCT stay_id) AS 总例数
  FROM zing_ccr_db_prod.derived_apache2;
```

装载前应为 372 / 6,623（5.6%）。装完后若仍在 5% 量级，**不要重跑**，
把两个数字和 `obs-only-A.txt` 一起反馈给开发侧——那说明问题不在装载量，
而在观测数据本身（A 院 `oi_xinlv` 项 25,944 行里只有 3 行有数值，
是已知的采集侧问题）。

---

## 8. 第二段：修订层装载（主作业完成后再跑）

前置：§7 的派生层重跑已完成，或者至少确认主作业 `obs-only-A.txt` 已是 `✅`。
修订层与派生层互不依赖，但请放在同一个夜间窗口内做完——
它要读源 history 约 1,629 万行，是百万行级批量读，白天跑同样影响科室。

### 8.1 正式执行

```powershell
cd d:\work\ResearchDataBase\tools\dm-probe

$depCp = (Get-Content runtime-cp.txt -Raw).Trim()
$cp = "out;d:/work/ResearchDataBase/target/classes;$depCp"

& 'D:\work\app\JDK\bin\java.exe' -Dallow.prod=true '-Dfile.encoding=UTF-8' `
  -cp $cp RevOnly A full-20261101 --yes
```

预计 **1–3 小时**（读源 history 约 1,629 万行、写约 146 万行）。
同样建议用 `Start-Process` 放后台，避免 RDP 断线带走进程：

```powershell
Start-Process -FilePath 'D:\work\app\JDK\bin\java.exe' `
  -ArgumentList '-Dallow.prod=true','-Dfile.encoding=UTF-8','-cp',$cp,
                'RevOnly','A','full-20261101','--yes' `
  -WorkingDirectory 'd:\work\ResearchDataBase\tools\dm-probe' `
  -RedirectStandardOutput 'rev-run.log' -RedirectStandardError 'rev-run.err' `
  -WindowStyle Hidden
```

### 8.2 它会做什么

```
1. 校验 dim_stay 与 dim_item 已就绪（缺失直接抛错，不写任何数据）
2. 按 load_batch 清空 fact_observation_revision（幂等前提）
3. 对 observe、io 两个模块，依次：
   a. 用主键游标取患者清单（不做 DISTINCT，那会撞服务端语句时限）
   b. 逐患者读源 history（按 item_code, item_time, create_time DESC, id DESC 排序）
   c. 同一业务键的第一行是最新版本 = 当前值 → 跳过
      其余版本 = 旧值 → 映射后写入
   d. 一个患者一次事务提交
4. 对账：源 = 入仓 + 过滤 + 隔离，写 rev-only-A.txt
```

**进度怎么看**：`rev-run.log` 里每 500 个患者打一行
`模块 observe 进度：500/6623 患者（本层累计入仓 N 行）`。
中途也可以在库里数一次当前已入仓行数（走 `load_batch` 索引，不扫全表）：

```sql
SELECT COUNT(*) FROM zing_ccr_db_prod.fact_observation_revision
 WHERE load_batch = 'full-20261101';
```

### 8.3 中断怎么办 —— 与主作业不同

**修订层不支持断点续跑。** 它按患者推进，没有 STG 那样严格递增的游标，
硬做续跑很容易漏掉「中断时正在处理的那个患者」。

中断后的正确做法：**原命令原样再跑一次**。它会先按 `load_batch` 清空本批、
再从头装——这是幂等的，不会出现重复行，只是要重花那 1–3 小时。
所以**不要为了省时间在窗口快结束时启动它**。

### 8.4 判据

```sql
-- 1) 对账平衡：rev-only-A.txt 里有 ✅
-- 2) 入仓行数量级核对（A 院预期约 146 万，量级对即可，精确值以结果文件为准）
SELECT COUNT(*) FROM zing_ccr_db_prod.fact_observation_revision
 WHERE load_batch = 'full-20261101';

-- 3) 旧值确实早于当前值：随机看一条，record_time 应早于同业务键的最新版本
SELECT stay_id, item_id, item_time, record_time, superseded_time, item_value
  FROM zing_ccr_db_prod.fact_observation_revision
 WHERE load_batch = 'full-20261101'
 ORDER BY id DESC LIMIT 10;
```

`superseded_time` 是「这条旧值被哪一次改写取代」，应晚于 `record_time`。
若出现 `superseded_time` 早于 `record_time`，说明排序口径出了问题，请立即停止并反馈。

> **修订层为空也是一种结果**：如果 `rev-only-A.txt` 显示 `源=0`，
> 先按 §4.1 的 SQL 抽查几个患者。确实是 0 就如实记录——不代表作业失败。

### 8.5 这一层不要拿来做统计

`fact_observation_revision` 只用于敏感度分析（例如「护士改数是否影响 SOFA 评分」）
与审计追溯。**任何统计、任何队列、任何指标都必须基于 `fact_observation`**——
两者主键不同，混用会让同一时点的数据被重复计数。

---

## 9. 失败排查对照表

| 现象 | 原因 | 处理 |
|---|---|---|
| 启动即打印「拒绝启动：现在是业务时段」 | 未到 20:00 | 等到窗口内 |
| 启动即报 `拒绝连接院内生产库：my.url 指向非本机实例` | 缺 `-Dallow.prod=true` | 补上该参数 |
| `缺少连接参数 my.url` | 配置文件没建或键名写错 | 见 §3.2 |
| `ClassNotFoundException: org.mariadb.jdbc.Driver` | 类路径没带依赖，或 `-Dfile.encoding` 未加引号被 PowerShell 当变量 | 检查 `$cp` 拼接；`-Dfile.encoding=UTF-8` 必须加引号 |
| `检查点表 job_etl_checkpoint 不存在`（WARN） | 未执行 011 脚本 | 停机补表后重跑；已有数据不会丢 |
| `dim_item 没有 source_module=observe 的项目` | 观测字典未同步 | 先跑 `etl_dim_observe_items` 通道，再重跑本作业 |
| `Duplicate entry ... for key 'PRIMARY'` | 用 `--limit` 样本模式时未从断点之后取样（旧版本缺陷） | 升级到含本作业单的版本 |
| 装载中途 `Socket error` | 网络/服务端断连 | 原命令重跑，自动续跑 |
| 装载中途 `Connection is closed` | 连接被回收（`maxLifetime` 失效） | 原命令重跑；若反复出现，把 `obs-run.err` 交开发侧 |
| 修订层报 `Table 'fact_observation_revision' doesn't exist` | 未执行 014 脚本 | 补执行 `014_fact_revision.sql` 后重跑修订层，主作业无需重做 |
| 修订层报 `dim_item 里没有对应项目，已跳过`（WARN） | 该模块字典未同步 | 先跑 `etl_dim_observe_items` / `etl_dim_io_items` 通道，再重跑修订层 |
| 修订层报 `dim_stay 为空` | CORE 维表未建 | 先跑 `etl_core_dims` 通道 |
| 修订层 `rev-only-A.txt` 显示 `源=0` | 该批数据没有被改过的记录，或字典缺失 | 按 §4.1 抽查患者确认；字典缺失会同时打 WARN |
| 修订层跑到一半中断 | 连接中断 / 手工停止 | **不是续跑**：原命令重跑会先清空本批再从头装（§8.3） |

> 本作业单中的 `Apache2Only` / `SofaOnly` 与 `ObsOnly` 编译方式相同，
> 把 §3.3 命令里的文件名换成对应工具即可
> （`javac -encoding UTF-8 -sourcepath . -cp $cp -d out Apache2Only.java`）。
> `RevOnly` 已在 §3.3 里一并编译，不需要另外执行。

---

## 10. 实测数据（供估算与核对）

**A 院观测装载实测**

| 项 | 值 |
|---|---|
| STG 观测源行数 | 18,123,679 |
| 单批行数 | 20,000 |
| 单批耗时（池化连接，负载正常） | 约 8 秒 |
| 实测吞吐 | 300–850 行/秒（随 buffer pool 命中率波动） |
| 全量预估 | 6–16 小时 |
| 首次执行前的删除阶段 | 1,932,538 行 / 48 分钟 |
| 单批 2 万行的写入耗时（批量 5k→20k 对比） | 27,540 ms → 16,861 ms |

**为什么吞吐差这么多**：`innodb_buffer_pool_size` 仅 128MB，而
`fact_observation` 数据+索引 922MB、STG 观测表 4.6GB、`innodb_io_capacity=200`。
索引页不断被换出，每插一行都要读盘。这是实例的客观限制，
已排除分页走索引、O(n²)、批量大小、排序插入等原因。

**B 院同表对照**：8,886,460 行 / 26 分钟（DM 实例 IO 能力明显更好）。

**修订层规模实测（2026-11-03，information_schema 估算）**

| 项 | 值 |
|---|---|
| 源 history 行数（observe + io） | 15,146,547 + 1,139,317 = 16,285,864 |
| 旧值上限（history − record） | 1,295,515 + 162,015 = 1,457,530 |
| 预计入仓 | 约 146 万行（扣除白名单与停留窗口过滤后略少） |
| 写入耗时预估 | 1–3 小时（按主作业同口径吞吐折算） |
| 目标表体积 | 约 300 MB（数据+索引） |

---

## 11. 作业记录（执行完请填写并回传）

| 项 | 填写 |
|---|---|
| 实际开始时间 | |
| 首次是否需要删除旧数据、删了多少行 | |
| 是否中断过、中断时刻与报错 | |
| 续跑次数 | |
| 实际结束时间 | |
| 总耗时 | |
| `obs-only-A.txt` 的对账行（源/入仓/过滤/隔离） | |
| 检查点是否已清空 | |
| APACHE II 体征填充率（装载前 / 后） | / |
| **修订层开始 / 结束时间** | / |
| **`rev-only-A.txt` 的对账行（源/入仓/过滤/隔离）** | |
| **修订层是否中断过、重跑几次** | |
| 异常情况与处理 | |

---

## 附：本作业单涉及的全部文件

| 路径 | 用途 |
|---|---|
| `tools/dm-probe/ObsOnly.java` | 观测装载入口（第一段） |
| `tools/dm-probe/RevOnly.java` | 修订层装载入口（第二段） |
| `tools/dm-probe/ProdGuard.java` | 业务时段闸门（白天拒绝批量、放行 ObsOnly 样本） |
| `tools/dm-probe/DmEnv.java` | 连接参数与生产库闸门 |
| `tools/dm-probe/Apache2Only.java` / `SofaOnly.java` | 派生层重跑 |
| `src/main/java/com/ccr/core/FactObservationLoader.java` | 装载逻辑（断点续跑、样本模式） |
| `src/main/java/com/ccr/core/FactObservationRevisionLoader.java` | 修订层逻辑（按患者流式、幂等清批、对账） |
| `deploy/sql/mysql/011_etl_checkpoint.sql` | 检查点表 DDL |
| `deploy/sql/mysql/014_fact_revision.sql` | 修订层表 DDL |
| `deploy/sql/mysql/005_p2_facts.sql` | `fact_observation` DDL（含分区与索引说明） |
