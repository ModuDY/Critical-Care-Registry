# 补数与派生重算 runbook（A 院 MariaDB / B 院 DM8）

> **本 runbook 由只读核查得出，未执行任何写操作。**
> 核查过程中所有 SQL 均为 `SELECT`（唯一的例外是把查询结果写到仓库外的临时文本文件，
> 不属于数据库写操作）；没有执行补数、重算、DDL、`DELETE` / `UPDATE` / `INSERT`，
> 没有修改任何 config、Java 或 SQL 源文件，没有改动口令。
> 连接凭据一律取自 `config/application.yml`、`config/application.b-dm.yml`
> 与 `tools/dm-probe/dm-probe.local.properties`，本文档不重复任何口令或内网地址。

---

## 1. 核查范围与通道

| 项 | 内容 |
|---|---|
| 核查时间 | 2026-11-17 约 10:17–10:33（服务端 `NOW()` 与本机时间一致） |
| A 院通道 | 项目现成探针 `tools/dm-probe/SqlProbe.java`，`jdbc:mariadb://` 前缀，**生产库放行开关** `-Dallow.prod=true`；服务端版本 `10.5.6-MariaDB` |
| B 院通道 | DM8 驱动 + `dm-probe.local.properties` 中已配置的转发串，经 JDBC 只读 `SELECT`。院方原始地址按 `config/application.b-dm.yml` 注释在本机 VPN 下不可达，本次走配置里已写好的转发地址，**未改任何配置** |
| 库范围 | A 院科研库 `zing_ccr_db_prod`（事实 / STG / 派生 / 断点同库）；B 院同名 schema |
| 输出去向 | `C:/Users/11515/AppData/Local/Temp/` 下的临时 txt，仓库内未新增中间文件 |

> **只读闸门说明**：`DmEnv` 默认拒绝连接非本机实例，必须显式 `-Dallow.prod=true`。
> 这是保护性设计，不是配置错误；本轮只在核查时放行，探针本身只执行 `executeQuery`。

---

## 2. 只读核查实测结果

### 2.1 `fact_observation` 总量与批次

```sql
SELECT COUNT(*) AS fact_total, SUM(del_flag='0') AS fact_valid,
       MIN(item_time) AS mn_item_time, MAX(item_time) AS mx_item_time
  FROM zing_ccr_db_prod.fact_observation;
```

| 指标 | 实测值 |
|---|---|
| 总行数 / 有效行数（`del_flag='0'`） | **2,652,361 / 2,652,361** |
| `item_time` 范围 | 2024-10-24 08:00:00 ~ 2025-03-12 07:00:00 |
| 不同 `stay_id` / `src_record_id` | 576 / 2,652,361（事实行本身不重复） |
| 按 `load_batch` 分组 | 只有 `20261107`：2,652,361 行（其它批次数为 0） |

盘点里的基线是 **155 万 / 1,812 万（8.6%）**。当前是 **2,652,361 / 18,282,930 = 14.51%**：
行数比盘点的 155 万多约 110 万，与盘点记载「11-10 补数在 2,652,361 行处被越界脏值打断」完全吻合——
也就是说那次中断写进去的行**还在库里**，检查点也停在那里，没有回滚、也没有继续。

### 2.2 STG 有效行与对账差额

```sql
SELECT COUNT(*) AS stg_total, SUM(del_flag='0') AS stg_valid,
       SUM(src_del_flag='0') AS src_valid
  FROM zing_ccr_db_prod.stg_observe_module_item_record;
```

| `load_batch` | STG 行数 | 有效（`del_flag='0'`） | 源侧未删（`src_del_flag='0'`） |
|---|---:|---:|---:|
| 20261107 | **18,282,930** | 18,282,930 | 18,282,930 |
| 20261106 | 18,254,082 | 18,254,082 | 18,254,082 |
| 20261105 | 18,252,867 | 18,252,867 | 18,252,867 |
| 20261101 | 18,219,883 | 18,219,883 | 18,219,883 |
| full-20261101 | 18,123,679 | 18,123,679 | 18,123,679 |
| **合计** | **91,133,441** | 91,133,441 | 91,133,441 |

- 按**本次应补的批次 `20261107`** 对账：18,282,930 − 2,652,361 = **差 15,630,569 行**。
- 若误把五个批次一起当分母：91,133,441 − 2,652,361 = 88,481,080 行。
  **这不是补数目标**——五个批次是同一批源数据的五次重复抽取，不能相加当覆盖分母。
- STG 当前数据没有逻辑删除行，`del_flag='0'` 与总数相同，所以「排除 del_flag」没有改变分母。

### 2.3 断点 `watermark=116073729` 是否仍有效

```sql
SELECT task_code, load_batch, watermark, loaded_count, del_flag, update_time
  FROM zing_ccr_db_prod.job_etl_checkpoint;
```

| task_code | load_batch | watermark | loaded_count | update_time |
|---|---|---:|---:|---|
| `etl_fact_observation` | 20261107 | **116073729** | 2,652,361 | 2026-11-10 02:03:18 |
| `etl_fact_observation` | full-20261101 | 2364689 | 315,305 | 2026-11-01 23:45:10 |

断点指向的那一行确实存在，且续跑区间完整：

| 项 | 实测 |
|---|---|
| `stg.id = 116073729` | `load_batch=20261107`，`src_record_id=1899512158977310722`，`item_code=oi_qny`，`item_time=2025-03-12 00:00:00`，`del_flag=0`，`src_del_flag=0` |
| 本批 STG id 范围 | 112,590,375 ~ 136,543,579 |
| `id <= watermark` 的本批行数 | 2,660,000 |
| `id > watermark` 的本批行数 | **15,622,930**（最小 id = 116,073,730） |
| 检查点 `loaded_count` | 2,652,361（与 fact 实际行数逐位相等） |

**结论：续跑起点有效**，重跑命令会从 `id > 116073729` 开始，不会重复已落库的 265 万行。
**但要留意 7,639 行的差额**：断点之前 STG 有 2,660,000 行，实际入库 2,652,361 行，
差 2,660,000 − 2,652,361 = **7,639**。这很可能是映射/隔离规则过滤掉的合法行，
但**本轮只读核查无法证明它是被过滤而不是被漏掉**。续跑从 `id > watermark` 开始，
永远不会回头处理这 7,639 行；开工前应由熟悉映射的人确认这个差额的性质，
确认方法见 §4.5 的第 6 条 SQL。

### 2.4 派生三表现状（批次累积现象仍在，且已扩大）

| 表 | 总行数 | 有效行 | 不同 `stay_id` | 批次 | 每批行数 |
|---|---:|---:|---:|---:|---:|
| `derived_sofa` | 66,230 | 66,230 | 6,623 | **10** | 6,623 |
| `derived_apache2` | 66,230 | 66,230 | 6,623 | **10** | 6,623 |
| `derived_kdigo` | 66,230 | 66,230 | 6,623 | **10** | 6,623 |

实际批次号（三表完全一致）：
`full-20261101, 20261108, 20261109, 20261111, 20261112, 20261113, 20261114, 20261115, 20261116, 20261117`。

- **「每个 stay 十批都有行」的现象仍在**：三表各自 `COUNT(DISTINCT load_batch)=10` 的 stay 都是 **6,623 / 6,623**（100%）。
  盘点时是 3 批，现在已经累积到 10 批 —— `DerivedLoadTemplate` 只删自己那一批，
  历次装载的行都留在表里，且似乎每天都有人在跑。
- **跨批取值不一致仍在**（同一 stay 跨 10 个批次取不同值）：
  `derived_sofa.sofa_total` **1,406** 例、`derived_apache2.total_score` **1,796** 例、`derived_kdigo.stage` **133** 例。
  这解释了为什么读取侧必须先钉批次：`COUNT(DISTINCT)` 只能收住「数了几个人」，
  收不住「每个人的值取自哪一次装载」。

SOFA 六项齐全数（按批次）：

| 批次 | 有分值行数 | 六项齐全 stay |
|---|---:|---:|
| full-20261101 | 6,623 | 0 |
| 20261108 | 6,623 | 0 |
| 20261109 | 6,623 | 38 |
| 20261111 ~ 20261117（每批） | 6,623 | **321** |

盘点里的「2,371 例」是当时时间窗修复后的另一个口径，与当前「每批有分 6,623 / 六项齐全 321」
**不是同一个计数**，不能直接相减当作回归。执行 §4.4 判据前请先确认「2,371」的定义，
否则会出现「已经 6,623 了却还在等 2,371」的误判。

### 2.5 `score_time` / `item_time`：装载时刻缺陷当前**已不存在**

派生表本身没有 `item_time` 列，可比的临床时点有两个：
`dim_stay.in_depart_time`（DDL 规定 `score_time` 应等于它，即窗口起点）和
`fact_observation.item_time`（观测发生的真实时点）。装载时刻在 `create_time` 列。

全表核对（三表各 66,230 行全部 JOIN 上 `dim_stay`）：

| 表 | `score_time = in_depart_time` | `score_time = create_time` | `score_time` 范围 | `create_time` 范围 |
|---|---:|---:|---|---|
| derived_apache2 | **66,230 / 66,230** | 0 | 2020-11-03 16:39 ~ 2026-10-31 21:44 | 2026-11-01 23:08 ~ 2026-11-17 01:05 |
| derived_kdigo | **66,230 / 66,230** | 0 | 同上 | 2026-11-01 23:06 ~ 2026-11-17 01:05 |
| derived_sofa | **66,230 / 66,230** | 0 | 同上 | 2026-11-01 23:09 ~ 2026-11-17 01:05 |

抽查 3 例（取有观测事实的 stay，逐字段对照；`derived_apache2` 与 `derived_kdigo` 取值逐位相同）：

| stay_id | score_time | in_depart_time | fact 最早 item_time | fact 最晚 item_time | create_time |
|---:|---|---|---|---|---|
| 301 | 2024-10-06 08:00:00 | 2024-10-06 08:00:00 | 2024-11-08 08:00:00 | 2024-11-18 14:00:00 | 2026-11-17 01:05:35 / 01:05:31 |
| 302 | 2024-09-25 14:29:31 | 2024-09-25 14:29:31 | 2024-11-04 08:00:00 | 2024-12-28 14:00:00 | 同上 |
| 303 | 2024-09-24 21:27:30 | 2024-09-24 21:27:30 | 2024-11-04 08:00:00 | 2024-12-29 10:00:00 | 同上 |

**结论：`score_time` 现在记的是入科时点（临床窗口起点），不是装载时刻；
盘点中「Apache2 全表 score_time 恒等于 23:08:08」的缺陷在当前数据中已不复现。**
`score_time` 早于采样 `item_time` 是预期的（入科后才开始产生观测），
不应把「score_time 等于某条观测的 item_time」当成判据；正确判据是
`score_time = dim_stay.in_depart_time` 且 `score_time <> create_time`。
`derived_apache2` 的分档/窗口缺陷是否已在数据侧修好，**无法从这两列判定**，
仍须按原计划重算并对照重算前后的分数分布。

### 2.6 B 院 DM8（连通，已只读核查）

| 项 | 实测 |
|---|---|
| 连通性 | 通（经配置中的转发串；院方原始地址本机仍不可达，未测试） |
| `fact_bloodgas` 行数 | **0**（仍然为空，与盘点一致） |
| `fact_medication` 行数 | 223,360 |
| 其中 `item_id IS NOT NULL AND item_id <> 0` | **0**（填充率 **0%**，与盘点一致） |

> 说明：血气与药品两项在 B 院仍是数据缺口，不能靠派生重算补出来。

**药品 `item_id` 全空不是装载器缺陷，是字典缺失的预期行为。** 代码侧已明确：
`FactMedicationLoader.readItems()` 读 `dim_item WHERE source_module='drug'`，
该字典（`config_drug`，实测 14,983 行）**只在 A 院存在**；B 院查不到字典时
不抛异常、只 warn，因为 `item_id` 列本就允许 NULL，事实层以
`drug_code / drug_name` 为准（A 院行级命中 97%，余 3% 是配方串，永远对不上）。
见 `FactMedicationMapper` 类注释与 `FactMedicationLoader:301` 的 warn 文案。

因此处置顺序是（**先确认院方，再动数据**）：

1. 院方确认 B 院是否需要按项目名分组的报表。不需要 → `item_id` 为空不影响
   `drug_code / drug_name` 的可用性，无需处理，不要为了填满而填 0（那会把
   「未命中字典」伪造成「未知项目」，静默改数据）。
2. 需要 → 先把 `config_drug` 字典同步到 B 院，再跑 `etl_dim_drug_items`
   （任务码见 `DimItemEtlConfig:38`，即 `FactMedicationLoader:304` warn 里
   点名的那个），最后**重跑 B 院 `fact_medication`**——字典是装载时一次性
   读入内存的，只补字典不会回填已落库行的 `item_id`。
3. 重跑前需院方确认 B 院本院库的写入窗口与对账口径（本轮只读核查未写任何数据）。

血气同理：源表 `patient_abs_record_item` 在 B 院本身 0 行，属模块是否接入的
业务决策，代码侧无可修之处。

---

## 3. 执行前置条件（务必逐条确认）

1. **只打算执行时才做以下动作。** 本 runbook 的作者没有执行过任何一步写操作。
2. **时间窗口**：`backfill-night.sh` 在 22:00–06:00 之外直接拒绝（退出码 3）；
   `ProdGuard` 另有一条 08:00–20:00 业务时段禁令，派生工具还要求显式 `--yes`。
   两道闸门不同：白天确实要跑只能 `FORCE=1` + 协调院方 IO 窗口，不能悄悄绕过。
3. **编译产物**：`tools/dm-probe` 下的探针依赖主工程编译产物，
   `target/classes` 必须存在且是**当前 HEAD** 编译出来的（含 `FactObservationLoader`、`DerivedSofaLoader` 等）。
4. **依赖类路径**：`tools/dm-probe/runtime-cp.txt` 必须存在（本机绝对路径，故不入库）。
   现场生成方式（在项目根目录执行）：

   ```bash
   mvn -o -DskipTests compile
   mvn -q -o dependency:build-classpath "-Dmdep.outputFile=tools/dm-probe/runtime-cp.txt"
   ```

   本地 Maven 仓库不全时去掉 `-o` 联网拉一次。缺 `target/classes` 会报 `ClassNotFoundException`，
   缺 `runtime-cp.txt` 会在 `$(cat ...)` 处直接报文件不存在。
5. **连接参数**：`tools/dm-probe/dm-probe.local.properties`（已 gitignore）中的
   `my.url / my.user / my.pwd / dm.url / dm.user / dm.pwd` 必须指向目标院区；
   A 院 URL 前缀必须是 `jdbc:mariadb://`，写成 `jdbc:mysql://` 会在连接前就 `No suitable driver found`。
6. **生产库放行**：探针需要 `-Dallow.prod=true` 或 `CCR_ALLOW_PROD=1`；
   批量工具还需要 `--yes` 逐次确认。
7. **开工前留底**：把 §4.5 的 6 条 SQL 各跑一遍，把结果存到运行记录里。
   没有"前值"的补数事后无法证明改善了多少。

---

## 4. 执行顺序与命令

> 以下命令均为**写操作**，只有完成 §3 的全部确认、并处于协调好的夜间窗口后才可执行。
> 工作目录统一为 `tools/dm-probe`。

### 4.1 第一步：补 `fact_observation`（约 6 小时）

```bash
bash tools/dm-probe/backfill-night.sh 20261107
```

白天且已协调院方 IO 时：

```bash
FORCE=1 bash tools/dm-probe/backfill-night.sh 20261107
```

脚本做三件事：①查 STG 批 `20261107` 行数（应为 18,282,930，查不到立即停）；
②`Backfill --task fact_observation --batch 20261107 --allow-long`（写检查点、可从 `watermark=116073729` 续跑）；
③`Backfill --task derived_sofa --batch <当日>`。

**因此第③步会顺手重算一次 SOFA，且批号是当天日期而不是你选的批号。**
若希望三表同批、批号可追溯，建议给第③步显式指定批号（见 §4.2），
或者接受脚本的自动批号并在后续两步沿用同一个值。不要出现脚本写 `20261117`、
手工写 `20261117-r1` 这种"差一个后缀"的情况。

### 4.2 第二步：派生三表重算（依赖第一步完成）

依赖链：

```
fact_observation 补数完成（检查点清空 / 对账通过）
        ├──> derived_sofa      （读 fact_observation 的 MAP 等体征 + fact_lab + fact_bloodgas + fact_score）
        ├──> derived_apache2   （读 fact_observation 的体温/血压/心率/呼吸 + fact_lab + fact_score）
        └──> derived_kdigo     （不读 observation，但本轮要修旧窗口/尿量口径，必须一起重算）
```

即：**先补数，再 sofa，再 apache2 / kdigo**（后两者之间没有相互依赖，可先后跑）。

```bash
# 在 tools/dm-probe 下；BATCH 用与脚本第③步相同的值，例：20261117
java -Dallow.prod=true -Dfile.encoding=UTF-8 -cp ".;../../target/classes;$(cat runtime-cp.txt)" \
  SofaOnly    A 20261117 --yes
java -Dallow.prod=true -Dfile.encoding=UTF-8 -cp ".;../../target/classes;$(cat runtime-cp.txt)" \
  Apache2Only A 20261117 --yes
java -Dallow.prod=true -Dfile.encoding=UTF-8 -cp ".;../../target/classes;$(cat runtime-cp.txt)" \
  KdigoOnly   A 20261117 --yes
```

**批号选择的硬约束（容易踩）**：
- `DerivedLoadTemplate` 重装只删自己那一批（`DELETE ... WHERE load_batch = ?`），
  所以**复用已有批号是安全的**（等同覆盖那一批），而换新批号会让行数继续累加。
- 读取侧 `DerivedSnapshot.resolve()` 要求四张派生表**都存在同一批号**。
  `derived_fluid` 当前批次里最新的是 `20261117`，且工具链里没有 `FluidOnly`；
  若给三表用新批号（如 `20261117-r1`），四表交集里就没有它，
  resolve 会退回旧的 `20261117` —— **重算结果不会被页面/出包读到，且不会报错**。
  因此**优先复用 `20261117` 这个四表公共批号**，除非同时安排了 fluid 的同批装载。

派生重算只读写科研库自身、几分钟完成，但仍应在同一夜间窗口内做。

### 4.3 第三步：完成判据（可验证的数字）

| # | 判据 | 怎么验证 | 当前基线 |
|---|---|---|---|
| 1 | `fact_observation` ≥ **1,700 万** | §4.5 SQL 1 | 2,652,361 |
| 2 | 对 STG 有效行覆盖率 ≈ **100%** | §4.5 SQL 1+2：批次 `20261107` 两侧相等 | 14.51% |
| 3 | 检查点已清空（说明跑完而非中断） | §4.5 SQL 5 返回 0 行 | 1 行，watermark=116073729 |
| 4 | `derived_sofa` ≥ **2,371** 且六项齐全数上升 | §4.5 SQL 3 | 每批 6,623 行、有分 6,623、齐全 321 |
| 5 | `score_time` 与临床时点一致（不是装载时刻） | §4.5 SQL 4：不一致数 = 0，`score_time=create_time` 数 = 0 | 已全部一致（见 §2.5） |
| 6 | APACHE II 分档/窗口、KDIGO 肌酐窗口已按新代码落库 | 重算日志对账 + 分数分布对比（列级无法自证，须留档） | 旧批数据不可引用 |

判据 4 的「2,371」定义与当前库口径不同，见 §2.4；**开工前先确认口径**，
否则无论补数是否成功都无法判定。判据 5 当前已经满足，重算后要确认**没有退化**，
而不是把它当作本次才达成的目标。

### 4.4 对账 SQL（可直接贴进客户端）

**1. fact 总量与批次**

```sql
SELECT load_batch, COUNT(*) AS n, SUM(del_flag='0') AS valid
  FROM zing_ccr_db_prod.fact_observation
 GROUP BY load_batch ORDER BY n DESC;
```

**2. STG 有效行（按批次；覆盖分母只取目标批）**

```sql
SELECT load_batch, COUNT(*) AS n, SUM(del_flag='0') AS valid
  FROM zing_ccr_db_prod.stg_observe_module_item_record
 GROUP BY load_batch ORDER BY n DESC;
```

**3. SOFA 例数与六项齐全数（按批次）**

```sql
SELECT load_batch, COUNT(DISTINCT stay_id) AS stays,
       COUNT(DISTINCT CASE WHEN missing_item_count=0 THEN stay_id END) AS complete6
  FROM zing_ccr_db_prod.derived_sofa
 GROUP BY load_batch ORDER BY load_batch;
```

**4. `score_time` 是否为临床时点（三表通用，替换表名即可）**

```sql
SELECT 'apache2' AS t, COUNT(*) AS rows_all,
       SUM(d.score_time = s.in_depart_time) AS eq_indepart,
       SUM(d.score_time = d.create_time) AS eq_create
  FROM zing_ccr_db_prod.derived_apache2 d
  JOIN zing_ccr_db_prod.dim_stay s ON s.id = d.stay_id
 WHERE d.load_batch = '20261117';
-- 把 derived_apache2 换成 derived_kdigo / derived_sofa 再各跑一次
```

**5. 检查点是否清空**

```sql
SELECT task_code, load_batch, watermark, loaded_count, update_time
  FROM zing_ccr_db_prod.job_etl_checkpoint
 WHERE task_code = 'etl_fact_observation';
```

**6. 断点前方 7,639 行差额的性质（只读；确认是否合法过滤）**

```sql
SELECT COUNT(*) AS stg_before_wm
  FROM zing_ccr_db_prod.stg_observe_module_item_record
 WHERE load_batch='20261107' AND id <= 116073729;
-- 当前 2,660,000；减去 job_etl_checkpoint.loaded_count=2,652,361 得 7,639。
-- 需由装载映射负责人确认这 7,639 行是过滤/隔离还是漏装；续跑不会回头处理它们。
```

**7. 批次累积与跨批取值不一致（判断读取侧是否已钉批次）**

```sql
SELECT 'apache2' AS t, batch_cnt, COUNT(*) AS stays
  FROM (SELECT stay_id, COUNT(DISTINCT load_batch) AS batch_cnt
          FROM zing_ccr_db_prod.derived_apache2 WHERE del_flag='0'
         GROUP BY stay_id) x
 GROUP BY batch_cnt ORDER BY batch_cnt;

SELECT COUNT(*) AS stays_diff FROM (
  SELECT stay_id FROM zing_ccr_db_prod.derived_apache2 WHERE del_flag='0'
   GROUP BY stay_id HAVING COUNT(DISTINCT total_score) > 1
) y;
-- 当前：6,623 个 stay 全部有 10 批；1,796 例跨批取值不一致。
```

### 4.5 风险点与回滚思路

| 风险 | 表现 | 处置 |
|---|---|---|
| 补数被连接中断打断 | `Socket error` / `Connection is closed` | **原命令直接重跑**：检查点先写、数据后提交，续跑从 `watermark` 之后继续；不会重复已提交部分。切勿手工删检查点——那会让装载从头开始，历史实测删除 193 万行就要 48 分钟 |
| 检查点被误清 | 日志出现"从 id=0 开始"，且先删本批旧数据 | 立即停；旧数据已经按批删掉，只能重跑整批（6 小时+）。这是为什么 §3.7 要留底 |
| 断点前方 7,639 行被永久跳过 | 补数完成后覆盖率仍略低于 100% | 续跑只处理 `id > watermark`。若确认是漏装，需要单独处理这 7,639 行（属于新的补数决策，先报院方/负责人，不要顺手改断点） |
| 派生重算失败 | 某表本批行数远小于 6,623，或日志对账不平 | 加载器事务会回滚本批；**旧批次仍在表里**（只删本批）。读取侧回滚见下一条 |
| 回滚派生结果 | 新批数据已落库但不可信 | `DerivedLoadTemplate` 不删旧批，旧批数据仍在。把读取侧显式钉回旧批号（页面侧当前由服务内部 `DerivedSnapshot.resolve()` 自动选"四表公共批中最新"，需改为显式指定旧批，或重跑旧批覆盖）；**不要直接删新批**——那会抹掉证据且需要写权限审批 |
| 批号漂移 | 三表用了新后缀、`derived_fluid` 没有 | `resolve()` 取四表交集，会退回旧批，新结果对页面不可见且无报错。用同一个四表公共批号（当前 `20261117`） |
| 白天误跑 | 探针被 `DmEnv` 闸门拦下 | 这是保护生效，不要改闸门；协调窗口后用 `FORCE=1` / `--yes`，并留运行记录 |

**回滚的最小动作顺序**：停止后续步骤 → 记录当前各批行数 → 读取侧钉回旧公共批 →
确认 KPI / Table 1 数字回到前值 → 再由负责人决定是重跑覆盖还是清理新批。

---

## 5. 本轮未取到 / 无法判定的项

- **STG 断点前 7,639 行的性质**：只能算出差额，无法从只读数据判断是过滤、隔离还是漏装；
  需要装载映射负责人确认。
- **APACHE II 分档与 KDIGO 窗口是否已在数据侧修好**：列级 SQL 无法证明算法版本，
  必须在重算时留档日志/算法版本，并对比重算前后分数分布。
- **盘点中「2,371 例」的准确定义**：当前库任一 SOFA 批次有分例数是 6,623、六项齐全 321，
  两者都不能直接等同于 2,371；执行判据前需确认口径。
- **B 院院方原始地址的连通性**：按配置注释本机 VPN 不可达，本轮只测了配置里已写好的转发地址。
- 本轮**没有**执行补数、重算或任何数据库写操作；以上所有结论都是对当前库的一次只读快照。
