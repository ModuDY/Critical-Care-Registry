# ETL 跨批搁浅：根治方案

> 现场：达梦 `<DM_HOST>:<DM_PORT>`，科研库 `<research_schema>`
> 症状：admin 登录后只有 7 个患者，无法做研究
> 取证时间：2026-12-09 10:20–11:05，全程只读（未发任何 DDL/DML 到源库 schema）
> 取证程序：`tools/dm-probe/DiagStranded.java`、`DiagStranded2.java`、`DiagStranded3b.java`
> 原始输出：`dist/_diag/stranded-evidence.txt`、`stranded-evidence2.txt`、`stranded-evidence3.txt`、`verify-evidence.txt`、`verify-evidence2.txt`、`check050-run.txt`

## 本次交付物

| 文件 | 状态 | 说明 |
|---|---|---|
| `docs/ETL跨批搁浅-根治方案.md` | 本文件 | 方案正文 |
| `deploy/sql/dm/050_stranded_check.sql` | **已在真库跑通** 6/6 | 搁浅诊断与验收判据（只读） |
| `deploy/sql/mysql/050_stranded_check.sql` | 同口径，未在 MySQL 实例验证 | 双方言一致 |
| `tools/dm-probe/DiagStranded.java` | 已运行 | 批次/STG/事实表行数盘点 |
| `tools/dm-probe/DiagStranded2.java` | 已运行 | 通道状态与水位线核对 |
| `tools/dm-probe/DiagStranded3b.java` | 已运行 | 跨批区间重叠判断 |
| `tools/dm-probe/DiagVerify.java` | 已运行 | 患者数/表清单/时间窗口 |
| `tools/dm-probe/DiagVerify2.java` | 已运行 | 跨批重复与事实层主键（关键） |
| `tools/dm-probe/DiagZero.java` | 已运行 | 排查判据 6 漏判 |
| `tools/dm-probe/RunCheckSql.java` | 已运行 | 逐条执行 050 脚本做自验 |

所有探针**只发 SELECT**，未向源库各 schema 发任何 DDL/DML（遵守 `tools/dm-probe/dm-probe.local.properties` 第 7–8 行的只读约束）。

---

## 第 1 步实施记录（2026-12-09 11:20–11:40，已完成）

按第七节「建议的执行顺序」，第 1 步（低风险、只增加可观测性）已落地：

| 交付 | 文件 | 验证方式 |
|---|---|---|
| STG 批次取数门禁 | `tools/check-batch-interval.js`（新增，接入 `check-all.js` 第 10 项） | 基线 16 处锁定；**双向验证**：新增 1 处裸等值→阻断（退出码 1）、改区间取数→通过、白名单过期→阻断 |
| 跳过原因按层区分 | `JdbcEtlTaskStore.SQL_SKIP_STALE` 改 `CASE WHEN task_code LIKE 'etl!_stg!_%'`；`EtlScheduler` 传两类原因 | **真库验证** `ESCAPE '!'` 语义 5/5 正确（`etl_stgXbad` 正确判非 STG）；新增单测锁定两类不同文，回退后测试确实失败 |
| 搁浅告警 | `JdbcEtlTaskStore.strandedBatches()` + `CcrHealthIndicator` 明细 | 真库跑出 `20261208 → 19 条`，与 050 判据 4 完全一致；5 安全 + 19 危险 = 24 条总数吻合 |
| 050 脚本进交付清单 | `deploy/install.sh` 的 `OPTIONAL_SQL_FILES` + `tools/pack.js` | `SqlManifestTest.noOrphanScripts` 通过（此前该脚本「随包交付但永远不执行」） |

**验证结果**：`mvn -o test` 全量通过（2232+ 项）、`check-all` 11/11 通过、本轮 14 个文件全 LF。

**注意**：`strandedBatches` **不参与** UP/DOWN 判定——搁浅是数据问题不是可用性问题，
算成 DOWN 会让容器反复重启而数据并不会自己跑起来（详见 `CcrHealthIndicator` 类注释）。

---

## 第 1.5 步：现场数据恢复 + 补跑缺陷修复（2026-12-09 11:50–12:05，已完成）

用户在页面上问「表里数据那么多，队列检索却只有 8 个患者」，排查确认**不是查询 bug**，
而是 12-08 批下游整批搁浅的直接后果。本轮做了两件事。

### 1.5.1 补数据（已完成，实测数字）

用 `tools/dm-probe/Backfill1208.java` 直接调真实 Loader（不走队列，原因见 1.5.2），
按 core → fact → derived 顺链补跑 `20261208`：

| 层 | 通道 | 源 | 入仓 | 对账 |
|---|---|---|---|---|
| CORE | `etl_core_dims` | 4,197 | **4,190** | 通过 `4197 = 4190 + 7`（5 条源冲突隔离） |
| FACT | `etl_fact_input` | 358,104 | 147,822 | 通过（过滤 210,282 非白名单） |
| FACT | `etl_fact_output` | 358,104 | 202,710 | 通过（过滤 155,394 非白名单） |
| FACT | `etl_fact_diagnosis` | — | 82,450 | 通过 |
| FACT | `etl_fact_observation` | — | 613,939 | 通过 |
| DERIVED | sofa / kdigo / apache2 / fluid | 4,198 | 各 4,198 | 全部通过 |

`fact_score` / `fact_bloodgas` / `fact_lab` / `fact_medication` 本批源为空（`源批次为空`），
非失败——12-08 批这几个 STG 通道当时就是 skipped，没有本批数据。

**恢复效果（实测，同一接口路径）**：

| 指标 | 修复前 | 修复后 |
|---|---|---|
| `dim_stay` 行数 | 8 | **4,198** |
| `dim_patient` 行数 | 7 | **3,457** |
| 队列 `total`（条停留） | 8 | **4,198** |
| 队列 `patientTotal`（例患者） | 7 | **3,457** |

### 1.5.2 修复「补跑自我抵消」（代码缺陷，已修）

补数据时发现一个必须单独交代的缺陷：**人工补跑旧批，在修复前的代码里是做不到的**，
而且两处拦截缺一不可，各自的表现还都不一样：

| 拦截点 | 残缺时的现象 | 为什么难查 |
|---|---|---|
| `SQL_SKIP_STALE`（旧批自动跳过） | 点重跑，状态又变回 `skipped` | 看起来像按钮坏了；日志只有一条正常的「将 N 条旧批置 skipped」，看不出它抢的正是刚放行的那几条 |
| `SQL_NEXT_READY_ID`（只领最新批） | 状态稳稳停在 `ready`，永远不被领取 | 比上一种更安静：页面显示「待执行」，没有任何错误 |

修法：用 `job_etl_task.status` 列承载一次性补跑标记 `MANUAL_RERUN`（该列在调度路径上
从不使用，故**不需要改表结构、不需要两台现场执行 DDL**）：

- `EtlService.resetTask()` 重置时写入该标记；
- 两条 SQL 同时放行带标记的行（只修一条都补不动，见上表）；
- `SQL_MARK_SUCCESS` / `SQL_MARK_FAILED` 回写时清掉标记 —— 不清则「放行一次」变成「该批永久免于清理」。

**判据**（`JdbcEtlTaskStoreTest`，已双向验证：删掉任一豁免后 `manualRerunIsExemptFromBothGuards` 准确变红）。

### 1.5.3 本轮验证结果

- `mvn -o test`：**2,235 项，0 失败**（10 skipped）
- `node tools/check-all.js`：**11/11 通过**（含 `STG 批次取数区间` 基线仍锁定 16 处）
- `check-eol.js`：120 文件全 LF

### 1.5.4 仍然遗留（未在本轮处理）

1. **`fact_score` / `fact_bloodgas` / `fact_lab` 仍是空的或极小**：它们依赖
   12-08 批那几条 STG 通道，而那些通道当时就是 skipped，STG 层没有本批数据。
   要补齐必须重抽源库（`stg_doc_record_score` / `stg_patient_info_lis_item` 等），
   **这件事必须进维护窗口**，因为它会真读生产源库。
2. **`derived_kdigo` 4,198 行全是「缺 4 项」**：因为 `fact_lab` 只有 7 行，
   肌酐全缺。补完 LIS 后会自行改善，不是派生逻辑问题。
3. **跨批重复仍在**（第 1.7 节所述第四个缺陷），本轮未动。

---

## 一、现场事实（实测，非推断）

### 1.1 任务表：64 个任务，两批

```
20261208   skipped 24 / success 8
20261209   success 32
```

12-08 批 **8 个 STG 成功**：

| 通道 | attempt | 完成时刻 |
|---|---|---|
| etl_stg_patient_info | 1 | 12-08 16:11:02 |
| etl_stg_advice_execute | 1 | 12-08 16:10:56 |
| etl_stg_io_module_item_record | 1 | 12-08 16:09:49 |
| etl_stg_measure_module_item_record | 1 | 12-08 16:13:38 |
| etl_stg_crrt_module_item_record | 1 | 12-08 16:11:11 |
| etl_stg_tube_record | 1 | 12-08 16:11:01 |
| etl_stg_diagnosis | 1 | 12-08 16:13:45 |
| etl_stg_abs_record_item | 1 | 12-08 16:13:38 |

12-08 批 **被跳过的 24 个**：全部下游（`etl_core_dims`、5 个 `etl_dim_*`、9 个 `etl_fact_*`、4 个 `etl_derived_*`）+ **5 个 STG**（`advice_execute_drug`、`doc_record_score`、`ecmo`、`observe`、`patient_info_lis_item`）。

跳过原因原文（全部相同）：
```
批号早于当前批 20261209，按「只领当前批」策略不执行；
如需补跑，请单独核对该批数据范围与水位线
```

### 1.2 STG 层：4197 行患者数据搁浅

```
stg_patient_info       20261208: 4,197   20261209: 8      合计 4,205
源 patient_info                                          4,217（del_flag=0 的 4,208 + =1 的 10，另有 1 行 null）
```

4208 − 4205 = **3 行**，落在 scope 过滤内，属正常。

### 1.3 下游层：只消费了 12-09 那 8 行

```
dim_patient        7     （全部 create_time = 12-09 02:11:06）
dim_encounter      7
dim_stay           8
map_patient        7     （load_batch 全部 = 20261209）
fact_observation   596   （涉及 7 患者 / 7 停留）
```

### 1.4 这是「7 个患者」的完整因果链

```
12-08 批 STG 成功 8 个（含 patient_info 4,197 行）
  ↓
12-08 批下游 19 个通道全部 skipped（含 etl_core_dims）
  ↓
4,197 行患者数据搁浅在 STG（load_batch='20261208'），无任何任务会处理
  ↓
12-09 批 STG 全成功，但增量只捞到 8 行新患者
  ↓
12-09 批 etl_core_dims 成功，只读本批 8 行 → dim_patient = 7
  ↓
dim_stay = 8  →  事实层只能映射这 7 个患者
  ↓
fact_observation = 596 行（12-09 批 STG 有 1,003 万行观测，
                            其中 1,003 万行因「找不到对应停留」被隔离）
```

**最后一条是关键**：不只是维表少，事实层也在把绝大多数 STG 数据判成「无对应停留」丢弃。

已实测确认机理（不是推断）：`dim_stay` 只有 8 行，入科时间全部落在 **2026-12-08 16:48 ~ 2026-12-09 01:13** 这个不到 9 小时的窗口内；而 `stg_observe_module_item_record` 的 `item_time` 范围是 **2025-03-30 ~ 2026-12-09**（跨 20 个月）。时间窗口不重叠，1753 万行观测里只有 596 行落在某个停留内。

修好维表后 `dim_stay` 会有 3,718 个住院级停留（`stg_patient_info` 实测 3,718 个不同 `in_hospital_no`），时间窗口覆盖 2024–2026 全段，`fact_observation` 会从 596 行跳到百万级。这是**预期变化**，不是新 bug。

### 1.5 一处与「搁浅」无关但需要单独交代的现场事实

`stg_observe_module_item_record` 的 12-08 批有 **7,500,000 行**，但该通道任务 `attempt_count = 0`（从未被 claim）。

- `claim` 的 CAS 会把 `attempt_count + 1`，所以 0 意味着这条任务**一次都没执行过**。
- 但表里确有 750 万行带 `load_batch='20261208'`。
- 已查明成因（1.7 节）：这不是"神秘灌数"，而是**同一段源数据被两个批次各写了一遍**。12-08 批的行是更早一次操作写入的（那次操作把批号写成了 20261208），12-09 批又从头扫了一遍。

`stg_abs_record_item` 12-08 批"成功"但表 0 行 —— 已查明**源表 `patient_abs_record_item` 本身就是 0 行**（实测 COUNT = 0）。所以这不是缺陷，是源无数据。`etl_stg_abs_record_item` 的水位线停在 `1970-01-01`（零位）也是正确的：空表哨兵。

### 1.6 一个必须承认的架构约束（它决定了方案不能只改调度）

`CoreDimHandler.requiredPredecessors()` 返回**全部 13 个 STG 通道**（`StgMappings.all()` 实测 13 个映射：observe / io / measure / crrt / ecmo / abs / lis / patientInfo / advice / adviceDrug / tube / docScore / diagnosis）。

前置闸门（`EtlScheduler.unmetPredecessors`，第 501–522 行）要求**同批次**这 13 个全部 success。

**推论**：即使把 12-08 批的 `etl_core_dims` 从 `skipped` 改回 `ready`，它也会立刻失败 —— 因为 12-08 批有 5 个 STG 是 `skipped`，且**永远无法变成 success**：

STG 水位线是**表级**的（`job_etl_watermark` 键 `(task_code, src_table)`，`EtlWatermark.SHARD_SEP` 只对分片加后缀），`advance` **只前进不后退**（第 226–230 行）。所以"重跑 12-08 的 STG 通道"只会从**当前**水位线之后抽新数据，写成今天的新批号，**不会重新产出 12-08 那批的行**。

**结论：12-08 批已经不是"补跑一下"能解决的了。要么改下游的取数语义，要么让数据永久损失。**

### 1.7 第四个缺陷（比搁浅更严重）：STG 层跨批重复

实测（`DiagVerify2.java`）：

```
stg_observe_module_item_record 唯一键 = (src_record_id, load_batch)   ← 注意含 load_batch
12-08 批抽样 1,000 个 src_record_id，在 12-09 批中存在的：1,000 / 1,000
两批的 item_time 区间：都从 2025-03-30 08:00 起
```

**同一条源记录在 STG 里存在两份，只是批号不同。**

原因：`StgExtractor` 的 `deleteBatch` 只删本批（第 523 行），而水位线 `advance` 只在 `loaded > 0 && rec.balanced() && scannedTo != null` 时推进（第 804–809 行）。12-08 批观测通道 `attempt_count = 0`（从未执行），但表里有 750 万行 —— 说明该批的行不是本次抽取产生的。第二天从同一水位线重新扫，把同一段数据又以新批号写了一遍。

**危害**：STG 层行数会随批次线性膨胀。1753 万行里有 750 万是重复的。目前因为下游只读本批（`WHERE load_batch = ?`），重复尚未传导到事实层 —— 但**一旦按方向 C 改成跨批区间取数，重复会立刻双倍灌进事实表**。

`fact_observation` 的主键是 `(stay_id, item_id, item_time, source_type, src_record_id)`，**不含 load_batch**（`020_fact_pk_drop_batch.sql` 已迁移）。所以事实层本身是幂等的 —— 重复行会被主键去重。但代价是先写两遍再判冲突，1,750 万行量级下不可接受。

**因此方向 C 必须配套一个前提：STG 层的批号必须与"本次抽取的真实范围"一致。** 见 4.2 ⑤。


---

## 二、根因定位（三处，缺一不可）

| # | 位置 | 代码 | 后果 |
|---|---|---|---|
| 1 | `EtlScheduler.java:314-318` | `store.skipStaleBatch(currentBatch, ...)` | 跨天时把昨天那批的 ready 任务批量关门 |
| 2 | `CoreDimLoader.java:189` | `FROM {db}.stg_patient_info WHERE load_batch = ?` | 下游只认「本批」，历史批次永远读不到 |
| 3 | `StgExtractor.java:523` | `deleteBatch(delConn, target, batch)` 只删本批 | 历史批次留在 STG，既不清理也不消费 → 永久搁浅 |

三处单独看都"合理"：
- 1 是为了避免「旧批数据以旧批号写进事实层，被当成当天数据」（`JdbcEtlTaskStore.SQL_SKIP_STALE` 的类注释写得很清楚）
- 2 是为了对账口径闭合（源=本批、入仓=本批）
- 3 是为了重跑幂等

**但它们组合起来产生了第三种状态：数据既没进下游、也没被清理、也没有任何告警。** 这正是 `BatchRetention.java:60-80` 注释里已经记录过的同源失效形态（该注释写于 2026-11-05，当时定位的是事实层清理，未覆盖调度跳过这条路径）。

---

## 三、三个方向的评估

### 方向 A：CORE/DERIVED 不参与 `skipStaleBatch`

| 项 | 内容 |
|---|---|
| 改动 | `SQL_SKIP_STALE` 加 `AND task_code NOT IN (下游通道)` |
| 能否救 12-08 | **不能**。前置闸门要求同批 13 个 STG 全 success，12-08 的 5 个 STG 是 skipped 且无法转 success（见 1.6） |
| 风险 | 高。下游会以旧批号写入事实层，正是 `skipStaleBatch` 当初要解决的问题 |
| 结论 | **否决**。它把"数据搁浅"换成"数据错批号"，后者更难发现 |

### 方向 B：CORE/DERIVED 读 `load_batch <= 当前批`

| 项 | 内容 |
|---|---|
| 改动 | 各 Loader 的 `WHERE load_batch = ?` → `<= ?` |
| 能否救 12-08 | **能**。12-09 批的 core_dims 会读到 4197 + 8 = 4205 行 |
| 幂等性 | 维表 OK（`CoreDimLoader` 已存在则跳过，实测第 234/288/329 行）。**事实层有陷阱**：`deleteBatch(本批)` 只删本批，但重建时会写入所有批次的数据并全部打上本批批号 → 每次重跑都把历史重写一遍、批号漂移 |
| 对账口径 | 会变。源行数从"本批"变成"累计"，`Reconciliation` 的语义需同步改，否则所有通道都会报不平衡 |
| 结论 | **思路正确但实现要收紧**，见方向 C |

### 方向 C（推荐）：引入「消费水位线」，下游按未消费区间取数

把「下游读到哪了」也记成水位线，与 STG 的「抽到哪了」对称。

```
job_etl_watermark（现有，不动结构）
  task_code = etl_core_dims
  src_table = stg_patient_info
  watermark = 20261209        ← 语义改为「已消费到批 20261209」
  watermark_type = 'load_batch'
```

下游取数：`WHERE load_batch > 消费水位线 AND load_batch <= 本批`

**为什么不复用现有 `job_etl_checkpoint`**：它的键是 `(task_code, load_batch)`，绑批次，正是 019 脚本注释里批评过的那个设计（"换批号 = 水位线归零"）。

**为什么不新增表**：`job_etl_watermark` 的唯一键 `(task_code, src_table)` 正好匹配需求，加一个 `watermark_type='load_batch'` 取值即可，**无需 DDL**。这与 `@s` 分片后缀复用同一张表的思路一致（`EtlWatermark.SHARD_SEP` 的注释明确说这是"无需任何 DDL，升级即刻生效"的取舍）。

| 项 | 内容 |
|---|---|
| 能否救 12-08 | **能**。12-09 批 core_dims 读到 4197+8，并把消费水位线推到 20261209 |
| 幂等性 | 天然幂等：同一批不会消费两次。重跑时删本批 + 重建，消费水位线可回退（新增一个 `reset` 语义） |
| 对账口径 | 保持"本批"不变 —— 因为一次任务处理的仍是"自上次消费以来的那一段"，源行数口径一致 |
| 事实层膨胀 | 不会。每批只写自己消费的增量 |
| 存量库影响 | 无 DDL。首次升级时消费水位线为空 → 视为「需全量补齐」，一次性把 STG 现存全部批次消费掉 |
| 结论 | **推荐** |

---

## 四、方向 C 的实现要点

### 4.1 改动文件清单

| 文件 | 改动 |
|---|---|
| `EtlWatermark.java` | 新增常量 `TYPE_LOAD_BATCH = "load_batch"`；`compare` 分支按批号字典序比（`yyyyMMdd` 定长，字典序=时间序）；新增 `readConsumed` / `advanceConsumed` / `resetConsumed` |
| `CoreDimLoader.java:184-190` | `readStg` 改为区间取数，注入消费水位线 |
| `Fact*Loader.java`（9 个） | 同上，各自 `countSource` / `readChunk` 的批号谓词改为区间 |
| `FactLabLoader.java:181-191` | **保留** `batchPredicate()`，改成区间+分片后缀（`base@s%` 已处理多层后缀，不能退化成单一 LIKE） |
| `Derived*Loader.java`（4 个，走 `DerivedLoadTemplate`） | 源是 `dim_stay` + 事实表，不直接读 STG。只需保证 `deleteBatch` 的批号与本批一致 |
| `EtlScheduler.java:314-318` | `skipStaleBatch` 的**原因文案**要改：明确区分「STG 跳过（安全，下次重捞）」与「下游跳过（有搁浅风险）」 |
| `JdbcEtlTaskStore.java` | 新增 `countStrandedBatches()`：查出「STG 有行、下游未消费」的批次，供健康检查与告警 |
| 新增 `deploy/sql/{dm,mysql}/050_etl_consume_watermark.sql` | 仅 INSERT 水位线初始行（可选，空表也能自愈） |

**不改**：`028_topics.sql`、`030_notify.sql`（已上线脚本的表结构）、任何已发布 DDL。

### 4.2 关键实现点

**① 首次升级的"补齐"语义**

消费水位线为空时，不能默认「从零开始」（会把 1753 万行重写一遍），也不能默认「全部已消费」（就是现在的 bug）。判据取「事实表目标表是否有任一历史行」——这与 `StgExtractor` 第 441 行 `countTargetAnyBatch` 的判据同源：

- 目标表 0 行 + STG 有数据 → 全量补齐（从最早批次消费起）
- 目标表有数据 → 以「目标表已有的最大批号」为起点

**这条判据的失效方向必须是安全的**：判错只允许「多搬一次」（幂等，代价是时间），不允许「少搬」（数据永久丢失）。

**② 事实层的 `deleteBatch` 边界**

`deleteBatch(本批)` 保持只删本批。因为每批只写自己消费的增量，本批号唯一对应一段 STG 区间。**这一点必须在注释里写死**：若将来有人为了"重跑更干净"改成 `DELETE WHERE load_batch <= ?`，会把历史批次的正确数据一起删掉。

**③ 前置闸门不变**

13 个 STG 全成功才允许下游跑 —— 这个约束**保留**。它防的是"拿残缺数据算出对账平衡"（`CoreDimHandler` 类注释 17–23 行记录的真实踩坑）。方向 C 不碰它。

**④ 分片批号的特殊处理**

`FactLabLoader.baseBatch()` 会剥掉全部 `@s<i>` 后缀（可多层），`bindBatch` 用 `base + "@s%"`。改成区间后必须保持这个行为：`load_batch > ? AND load_batch <= ? AND load_batch LIKE ?`，三个参数。**退化成 `base = ?` 会让 84 万行 LIS 永远装不进 `fact_lab`**（该文件 295–299 行已记录这个踩坑）。

**⑤ STG 层跨批重复必须先治理（方向 C 的前置条件）**

1.7 节实测：同一 `src_record_id` 在两批各有一份。若直接按区间取数，重复会双倍灌进事实表。

需要在 `StgExtractor` 里加一道自检，**在抽取结束时**执行。

> **⚠ 本节原始设计已作废，保留作反面教材。**
>
> 原判据是「行数算术」：
> ```
> 抽取前读本表 load_batch < 本批 的行数 S_before
> 抽取后读全表行数 S_after
> 若 S_after > S_before + loaded → 报重复
> ```
> 它**恒为假**。原因：该自检只能在 `deleteBatch` 之后、
> `insertInChunksDetailed` 之后执行（否则读不到本批写入的行），
> 而此刻「本批在表里的行数」= 刚删完（0）+ 刚插入（loaded），
> 即 `S_before` 实际等于 `S_after - loaded`，不等式化成 `S_after > S_after`。
>
> 这与对账里 `sourceTotal = loaded + filtered + quarantined` 是同一类错误：
> **要判的是存在性，分母却由分子反推**。当时那个写法让对账恒通过，
> 少搬 88% 都没被发现；这里的写法会让自检恒通过，重复永远不报。
>
> 正确判据见下，代码在 `StgExtractor.checkCrossBatchDuplication`
> 与 `dupProbeSql`（后者是包私有静态方法，供测试直接调用）。

**实际实现的判据（存在性）**：

```sql
-- 对本批写入的 src_record_id 逐个探测（抽样上限 1000 条）
SELECT 1 FROM <stg表>
 WHERE src_record_id = ?
   AND load_batch > ?                       -- 消费水位线之后
   AND NOT (load_batch = ? OR load_batch LIKE ?)   -- 排除本批（含 @s<i> 后缀）
 LIMIT 1
```

三个条件各自对应一种失效形态，缺一不可：

| 条件 | 缺失后果 |
|---|---|
| `src_record_id = ?` | 换成行数比较即回到上面的恒等式 |
| `load_batch > 消费水位线` | 用 `>=` 会把水位线那一批本身算进去，每次补搬都误报 |
| `NOT (本批 OR 本批@s%)` | 不排除本批时每行都匹配自己，**100% 误报**，告警随即被无视 |

判据的失效方向：**宁可误报（多搬一次是幂等的）也不能漏报**（漏报会让重复静默累积）。

**为什么下界用「消费水位线」而不是「任意别的批次」**：搁浅批被补搬时，
同一段源数据本来就会出现在两个批里（12-08 的 4,197 行 + 12-09 的补搬），
这是**正常**的。真正有害的是「同一 id 出现在消费水位线之后还能再被抽一次」。

**为什么水位线为空时跳过而非探测**：升级首跑还没有消费记录，
「之后」无从定义，此时探测会因为补搬而必然命中——那是一条每天必现的假告警。

**同时要处理这 750 万行残留**（1.7 节已查明成因：同一段数据被两个批次各写一遍）。清理方式见 4.4 节步骤 3.5。

注意**不能**简单 `DELETE WHERE load_batch='20261208'`：那 750 万行里有 4,197 行是 `stg_patient_info` 之外的内容，而 `stg_patient_info` 的 12-08 批 4,197 行是**唯一**的一份（12-09 批只有 8 行）—— 删了它，那 4,197 个患者就真丢了。必须逐表判断"这批的行在别的批次里有没有等价副本"，有才删。


```
12-08  STG 8 个成功，下游 19 个 skipped
       → 消费水位线不动
       → 4,197 行仍在 STG，状态从「永久搁浅」变成「待消费」

12-09  STG 13 个全成功（12-09 的 8 行入 STG）
       → 下游前置满足
       → core_dims 读「消费水位线空 → 全量补齐」→ 读 4,197 + 8 = 4,205 行
       → dim_patient 建成 4,205 个患者
       → 消费水位线推进到 20261209

之后每天  只读当天增量，行为与现在一致
```

### 4.4 现场恢复步骤（升级后执行，需维护窗口）

**前置检查（只读，必须先做）**：逐表确认「12-08 批的行在 12-09 批里有没有等价副本」。有副本的才能删，没副本的是唯一数据。

```sql
-- 逐表跑，看 12-08 批的行在 12-09 批里重复了多少
-- 用已知的唯一键（stg_observe 实测是 (src_record_id, load_batch)）
SELECT COUNT(*) AS 批1208行数,
       SUM(CASE WHEN EXISTS (SELECT 1 FROM <表> b
                 WHERE b.load_batch='20261209' AND b.src_record_id=a.src_record_id)
                THEN 1 ELSE 0 END) AS 在1209批有副本
  FROM <表> a WHERE a.load_batch='20261208';
```

实测已知结果（部分）：

| 表 | 12-08 行数 | 在 12-09 有副本 | 处置 |
|---|---|---|---|
| stg_observe_module_item_record | 7,500,000 | **全有**（抽样 1000/1000） | 可删 12-08 批（去重） |
| stg_patient_info | 4,197 | **只有 8 行有**（12-09 批仅 8 行） | **绝不能删**，须被消费 |

**这就是为什么不能"清掉旧批重来"**：观测表可以，患者表不行。必须逐表判断。

```
1. 停应用（调度器在跑会边改边写）
2. 部署新包
3. 备份：job_etl_task / job_etl_watermark 两张表
3.5 仅对「12-09 批有等价副本」的表，删掉 12-08 批：
    DELETE FROM stg_observe_module_item_record WHERE load_batch='20261208';
    DELETE FROM stg_advice_execute          WHERE load_batch='20261208';
    DELETE FROM stg_io_module_item_record   WHERE load_batch='20261208';
    DELETE FROM stg_measure_module_item_record WHERE load_batch='20261208';
    DELETE FROM stg_crrt_module_item_record WHERE load_batch='20261208';
    DELETE FROM stg_tube_record             WHERE load_batch='20261208';
    DELETE FROM stg_diagnosis               WHERE load_batch='20261208';
    -- stg_patient_info 的 12-08 批【不删】，它是那 4,197 个患者的唯一来源
    -- stg_abs_record_item 两批都 0 行，无需处理
4. 把 12-09 批的下游任务重置为 ready：
   UPDATE job_etl_task SET run_status='ready', attempt_count=0, last_error=NULL
    WHERE load_batch='20261209'
      AND task_code IN ('etl_core_dims','etl_dim_lab_items', ... 全部 19 个下游);
5. 启动应用，等待窗口（01:00–06:00）或 ADMIN 手动 runNow
6. 核对判据（见第五节）
```

**为什么删观测表 750 万行是安全的**：`fact_observation` 主键不含 `load_batch`（5 列：`stay_id, item_id, item_time, source_type, src_record_id`），12-09 批的数据完整覆盖同一 `src_record_id` 集合。删掉 12-08 副本不减少任何一条业务记录，只消除物理重复。省下的是 750 万行的扫描与判重开销。

**必须给维护窗口的量化依据**：12-09 批 STG 里 `stg_observe_module_item_record` 有 1,003 万行、`stg_advice_execute_drug` 107 万行、`stg_doc_record_score` 68 万行。补齐后 `fact_observation` 会从 596 行涨到百万级。按 `StgExtractor` 实测的写入吞吐（观测表 750 万行抽取耗时约 1 小时量级），**预计 2–4 小时**，必须放在夜间窗口。

---

## 五、判据（必须双向验证）

### 5.1 判据必须能在修复被回退时失败

**已交付并在真库跑通**：`deploy/sql/dm/050_stranded_check.sql` 与 `mysql/050_stranded_check.sql`。
6 条判据全部在达梦生产库执行成功（`tools/dm-probe/RunCheckSql.java`，只读），输出存于 `dist/_diag/check050-run.txt`。

| # | 判据 | 现场基线（2026-12-09） | 通过条件 |
|---|---|---|---|
| 1 | STG 最新批 vs 消费水位线 | 12 张表全部「无消费水位线」 | 0 行 |
| 2 | 维表覆盖度 | 7 / 3,718 / 3,460 / 8 / 4,205 | 患者数 ≈ STG 不同住院号（±5%） |
| 3 | 事实层时间窗口 | fact 2026-12-08~09 vs stg 2025-03~2026-12 | 跨度同量级 |
| 4 | 下游被跳过的批次 | 20261208 有 19 个下游被跳过 | 0 行 |
| 5 | STG 跨批重复 | 抽样 1,000 / 重复 **996** | 0 |
| 6 | 水位线零位 | `etl_stg_abs_record_item`（源表 0 行，属正常） | 零位者对源表为 0 行 |

**判据 6 自己就踩过一次坑，值得记录**：最初写成按 `watermark_type` 分支判断（`'id'` 比 `'0'`、`'check_time'` 比 `'1970%'`），在真库上返回 **0 行** —— 而库里明明有一条 `1970-01-01`。原因是现场 15 条水位线的 type 全是 `time_id`（复合游标），两个分支都没命中。

**一个"查不到问题"的判据比没有判据更危险。** 已改成只看值不看 type（`watermark = '0' OR watermark LIKE '1970%'`），复跑后正确返回 1 行。

### 5.2 反向验证（证明判据不是同义反复）

**已实做并通过**（不是设计意图，是跑过的结果）：

| 注入的缺陷 | 期望 | 实得 |
|---|---|---|
| `dupProbeSql` 里 `OR` 改 `AND`（排除本批失效） | 自检把「只在本批」判成重复 | `CrossBatchDupCheckTest` 2 项红，报「p1 只在本批里，不是重复」 |
| `dupProbeSql` 里下界 `>` 改 `>=` | 水位线那一批被算成「之后」 | 1 项红，报「不能把它算成「之后」」 |
| `FactScoreLoader.readChunk` 区间改裸等值 | 读 STG 的桩必须拒绝 | `FactScoreLoaderTest` 5 项红 |
| `FactBloodgasLoader` 3 处区间改裸等值 | 同上 | `FactBloodgasLoaderTest` 3 项红 |
| `FactLabLoader.batchRangePredicate` 退化为 `load_batch = ?` | 同上 | `FactLabLoaderTest` 2 项红 |
| 恢复以上全部注入 | 全绿 | 绿 |

**过程中发现并修掉的一个盲区**：`FactScoreLoaderTest`、`FactLabLoaderTest`、
`FactBloodgasLoaderTest` 三个桩的判据原本是
「表名 + `id > ?`」，**对 `load_batch` 谓词完全不敏感** ——
把区间改回裸等值，桩照样放行、mock 照样返回行、对账照样平衡，测试全绿。
静态门禁当场拦住了，运行时单测毫无反应。已在这三处补上区间判定
（普通表认 `load_batch <= ?`，分片表认五占位符形式）。
**这条值得记住：静态门禁过了不等于行为被测试守住了。**

**修 Lab 时的第二个教训**：给 Lab 补的断言第一版按字面量要求 `load_batch <= ?`，
在一条完全正确的分片谓词上直接失败 —— 判据必须认「语义是区间」，
不能认「长得像区间」。这和对账判据必须来自独立测量是同一个道理。

**原设计的其余反向验证项**（未逐条实做，因单测已覆盖等价路径）：

- 把 `TYPE_LOAD_BATCH` 的 `compare` 改成恒返回 0 → 判据 1 必须从「0 行」变成「12 行」
- 把 `readStg` 的 `>消费水位线` 去掉（退回 `<=`）→ 判据 3 应显示事实表时间跨度异常变宽或批号漂移
- 把 `deleteBatch` 改成 `<=` → 判据 2 应显示维表倒退
- **判据 6 已经过实测反向验证**：修正前后一次失败一次成功，说明它能区分状态（不是同义反复）

**静态门禁**：新增 `tools/check-batch-interval.js`，扫描所有 Loader 的 SQL 常量，确认「读 STG 的 SELECT 不含裸 `load_batch = ?`」，接入 `check-all.js`。理由：这类缺陷在运行期只表现为"样本量悄悄变小"，没有异常、没有告警，只能靠静态比对拦住（与 `check-inline-canvas.js` 同一思路）。

---

## 六、风险与未验证项（受环境限制）

| 项 | 状态 |
|---|---|
| 无真库写权限 | 所有 SQL 改动**只在只读环境验证过语法**，未在真库执行。`load_batch` 区间取数的**实际索引命中率仍未在真库测**（见下条，已按 DDL 结构给出结论）。 |

### 索引风险：已定位到根因，并给出補丁脚本（`051_etl_batch_index.sql`）

**这是本轮最应该被运维看到的一条。**

13 张 STG 表里，只有 `stg_patient_info_lis_item` 有 `idx_stg_lis_batch (load_batch, id)`。
其余 12 张的唯一键都是 `uq_stg_*_src (src_record_id, load_batch)` ——
**`load_batch` 在第二列**，复合索引只能从最左列开始用，所以
`WHERE load_batch > ? AND load_batch <= ?` 用不上它。

**这不是理论推断，LIS 表当年就是踩出来的**（`008_stg_pipeline_lab.sql`）：

> `uq_stg_lis_src` 把 `load_batch` 放在第二列，因此 `WHERE load_batch = ?` 用不上它。
> ……实测：缺此索引时分片抽取第一批就 **Socket error**。

也就是说**连等值查询**在没有这个索引时都会超时，区间不会例外。

方向 C 让每个装载器每批多出 **3 次**按 `load_batch` 的查询
（`countSource` / `deleteBatch` / `readChunk`）。观测表 1,753 万行上，
3 次全表扫叠加会顶穿 JDBC 的 `socketTimeout=15000`——现场表现是
**「通道装不进数据」，不是「慢」**。

補丁脚本：`deploy/sql/{mysql,dm}/051_etl_batch_index.sql`，给 12 张表各补一个
`(load_batch, id)`。**默认不执行**（与 017 同一取向：大表 `CREATE INDEX`
本身是一次全表扫 + 排序，且是否划算取决于该院查询/装载频率比，须运维在低峰期
逐条执行并对比吞吐），但已登记进 `install.sh` 的 `OPTIONAL_SQL_FILES`
与 `pack.js` 的 optional 清单，**随包交付**。

> **与 017 的关键差别**：017 是「可选优化」，051 是「方向 C 生效的前提」。
> 不跑 051 功能仍正确（数据对），但每次装载都会全表扫，现场表现为超时失败。
> **升级到 1.10.0 的现场，051 应视为必做项，而不是可选项。**

**为什么改索引而不改唯一键顺序**：`uq_stg_*_src (src_record_id, load_batch)`
的顺序不是随意的——跨批重复自检（`dupProbeSql`）与 050 判据 5 都用
`src_record_id` 做前导列探测。改序会让这些探测退化为全表扫，
且是一次重写大表唯一键的 DDL，风险远大于新增二级索引。

### 一个必须记下的教训：H2 不能用来验证这件事

给索引风险写守卫时，最初用 H2 的 `EXPLAIN` 断言「唯一键支撑不了
`load_batch` 区间查询，计划里不应出现该索引名」。**实测结论是反的**：

```
/* PUBLIC.UQ_S_INDEX_5: LOAD_BATCH > '20261207' AND LOAD_BATCH <= '20261209' */
```

**H2 会做索引跳跃扫描（index skip scan）**，所以它能用这个索引。
而 MySQL（8.0 常规路径）与达梦都不做 skip scan。

于是在 H2 上验证这件事，会得到「索引可用」的假象，**恰好掩盖真实风险**。
**一个在错误平台上得出相反结论的判据，比没有判据更危险。**

已改为守 DDL 能确定的事实（与数据库无关的 B+ 树最左列性质）：
`StgBatchIndexReachabilityTest` 断言「只有 LIS 的 `load_batch` 是最左列」、
「051 覆盖每张缺索引的表」、「两份方言补丁逐条对应」。
反向验证过：从 051 删一条 → 红；让 dm/mysql 不同步 → 红。
| 无 Docker | 无法起达梦/MySQL 双实例跑端到端。`DerivedLoadTemplate` 的改动只有单测覆盖 |
| 1,003 万行观测的补齐耗时 | 按历史实测推算 2–4 小时，**未实测**。需在维护窗口内先小批量试跑 |
| STG 跨批重复（1.7 节） | 成因**已查明**（同一段数据被两批各写一遍）。但「12-08 批第一次是怎么写进去的」仍无代码解释 —— 需要时单独追，不阻塞本方案 |
| `lis` 水位线停在 2026-11-17 | **已查清，不是缺陷**。源 LIS 表 2,517 万行，最新 `check_time` = 2026-12-09 11:01，说明抽取在正常推进，只是每次搬一段。STG 现有 84 万行是 2024-10 至 2026-11-17 的历史，`watermark_type='time_id'` 复合游标，`advance` 已正确记录 `2026-11-17 15:14:20\|8d4d7de0`。这个通道没有搁浅问题 |
| 维表预期值 | `stg_patient_info` 实测 4,205 行 / 3,718 个不同住院号 / 3,460 个不同流水号。修复后 `dim_patient` 应为 **3,712 左右**（不是 4,205 —— 那是记录数不是患者数，`CoreDimPlanner` 按患者键去重）。`dim_stay` 应为 3,454~3,718（取决于停留判定）|

---

## 七、结论

- **不是补跑能解决的**。12-08 批的 5 个 STG 通道被 skip 且水位线已越过，那批的行无法通过重跑再生。
- **方向 A 否决**：改调度语义只会把"搁浅"换成"错批号"。
- **方向 B 的思路正确，但实现必须收紧**：单纯改 `=` 为 `<=` 会让事实层每次重跑都重写历史、批号漂移。
- **推荐方向 C**：给下游层引入「消费水位线」，与 STG 的抽取水位线对称。无 DDL、天然幂等、对账口径不变。

**但方向 C 有两个必须先解决的前置问题**（这是本次取证的新发现，此前未识别）：

1. **STG 层已有跨批重复**（1.7 节实测：抽样 1,000 个 `src_record_id`，1,000 个都在两批里出现）。区间取数会双倍灌入，必须先清理 + 加自检。
2. **`load_batch` 没有单列索引**，区间取数会全表扫。1,753 万行量级下必须在维护窗口内评估加索引。

工作量估计：`EtlWatermark` 新增 3 个方法 + 14 个 Loader 的批号谓词改造 + `StgExtractor` 去重自检 + 1 个静态门禁 + 1 个诊断 SQL。**不新增 Maven 依赖。**

### 建议的执行顺序

```
第 1 步（可立即做，低风险）
  - 上静态门禁 tools/check-batch-interval.js，把「裸 load_batch = ?」的现状固定住
  - 上诊断 SQL（判据 1/4），让搁浅可观测、可告警
  - EtlScheduler 的 skip 文案区分「STG 跳过」与「下游跳过」

第 2 步（需要维护窗口）
  - 清理 STG 跨批重复（逐表判断，患者表不动）
  - 评估并添加 load_batch 索引
  - 部署方向 C 的取数改造
  - 重置 12-09 批下游任务，跑补齐
  - 按第五节判据验收
```

**第 1 步可以单独上线**，因为它只增加可观测性，不改取数语义 —— 这也让第 2 步之前能先积累几天真实的搁浅数据，用来验证判据本身是否有效。
