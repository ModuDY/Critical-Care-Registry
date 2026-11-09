# Phase 4 ｜科研方向管理模块落地设计

> **设计人**：数据工程师 洗澄明
> **上游依据（两条线，缺一条就会漏一层）**：
> **① 数据侧** —— `docs/科研方向设计_v2_数据可行性审计.md`（**1,093 行 / v2.4，29 条更正**，2026-11-07 实测）、`docs/探针缺陷清单_方言与写法.md`（241 行）、`docs/科研方向设计_v1_选题精炼.md`、`docs/应用场景与通用模块切分.md`
> **② 验收侧（v2.4 追加）** —— `docs/科研方向设计_v4_识别策略设计.md`（**952 行**，§5 的 **12 项「必须有」+ 5 条「不得做」**）
> **代码基线**：本轮已读 `MetricRegistry` / `CohortFunnel` / `CohortFilter` / `CohortFilterSql` / `ScalarQuery` / `QueryDialect` / `RuntimeDialect` / `VariableCatalog` / `ManifestService` / `ProjectService` / `ApiController` / `PageController` / `HypothesisTest` / `015_research_project.sql` / `021_dataset_manifest.sql`
>
> **一句话定位**：本模块不是「再做一个课题登记表」，而是**把"这个方向到底能不能做"从一次性的离线审计，变成平台上一个随时可查、可核对、可随链路状态自动变色的判据**。
>
> **⚠ 关于上面"两条上游线"这件事本身（v2.4 补记）**：本文档 v1/v2 只对着**审计**写，写完才发现识别策略 §5 给了 12 项验收判据，逐项核下来 **6 项没有落实**（M3 / M5 / M7 / M10 / M11 / M12，`grep` 七个关键词全为 0）。**其中 3 项是一句话就能补的（M7/M10/M11 属"已实现、未强制"），3 项真要写代码（M3/M5/M12）。****根因不是遗漏，是"审计问数据能不能支撑、识别策略问算出来的能不能验收"，两者射程不同。** 逐项对账见 **§8.1**，缺口的落地契约见 **§8.2**，排期见 **§7 第 7–12 步**。
>
> **本文档 v1 写于审计 v2.1（713 行 / 23 条更正），v2 已同步至审计 v2.4（1,093 行 / 29 条更正）。同步期间发现本文档自己有 3 处判断被审计的 P4/P7 实跑推翻（其中一处会导致 D8 从黄被错判为红），逐条更正并保留原句，见 §10 对照表。**
>
> **本设计撰写期间审计侧发生了一次自我推翻（v2 → v2.1）**：审计初稿误把 `information_schema.TABLE_ROWS` 当精确行数，导致「导管源表 1,867,698 行」这类数字低于真值 25.2%。平台侧若照抄这个写法做覆盖率分母，会**把每一个源侧覆盖率系统性低估四分之一**。故本文档在三条原则之外**新增第 4 条原则**（见 §1 原则 4），并把「行数一律 `COUNT(*)`」提为硬约束。
>
> **同一轮复审还翻出第二类问题：覆盖率合格 ≠ 变量可用。** A 院 D2 的「评估间隔」覆盖率 97.4%（`fact_score` 覆盖 3,265/3,351），但其中 **98.48%–98.73% 的评估落在 4h 整点 0 秒、相邻间隔 89.88%–95.54% 恒为 240 min**——即暴露变量几乎无方差。这类「伪变量」完全藏在覆盖率数字背后，故本文档在 `research_direction_variable` 里加了 4 个「值形态」字段（§2.2）与 `blockingDegenerate` 清单（§3.1），并新增 `DegenerateValueDetector`（§4）。
>
> **v2.4 又新增两类必须落成字段的东西（本版已并入）**：① **「整点占比」判据**——审计发现 A 院 6 张表整点占比 97.72%–99.99%，这类变量只能做「是否发生」，不能做「间隔/时长/速率」，故 `degenerate_risk` 增加第四个取值 `scheduled_backfill`（§2.2、§3.1）；② **「源表是流、STG 是快照」**——源侧行数在几分钟内就会变（`patient_tube_record_item_history` 两天涨 64 万行），故 `measured_at` 从「审计建议」升为 **NOT NULL 且必须与 `probe_ref` 成对**（原则 5）。

---

## 0. 先讲清楚现在为什么做不了

`projects.html`（389 行）已有完整表单：`projectName / ownerName / stage / progress / ethicNo / description`（`projects.html:37-63`），`ApiController` 也有 `GET/POST/PUT/DELETE /projects` 四个接口（`ApiController.java:169-192`），后端 `research_project` 表建齐了 20 个字段（`015_research_project.sql`）。

**但没有任何一处回答「这个课题该不该立」**。原因不是缺表单，是缺三样东西：

| 缺什么 | 现状 | 后果（可举实例） |
|---|---|---|
| **① 变量覆盖率的数据结构** | `research_project` 有 `cohort_filter` 但只有「框住了哪批人」，没有「每个变量有几例、分母多少、可信度几档」 | 研究者填「液体平衡轨迹研究」，平台无法告诉他 `derived_fluid.net_avg = −5,677.9 ml`（审计 §1-②），他会在做完 3 个月统计后才发现暴露方向是错的 |
| **② 链路状态与可行性的联动** | `CohortFilter` 有 `sofaMin/kdigoMin` 等 10 个指标字段（`CohortFilter.java:35-51`），但不知道这些派生表**当前批次是否 failed** | 20261107 批次全线 failed（`audit/audit-snap.txt` §3），队列仍能筛出 1,807 例——**筛得出来，但不是现在这条流水线能产出的**，而平台对此零提示 |
| **③ 判据的出处** | 维度判定（绿/黄/红）只存在于一份 **1,093 行**的 md 里，且是人工审计（其中 **29 条是更正**，含 1 条整条自我推翻、8 处行数由估计值改回精确值、3 处在 v2.4 被 P4 实跑推翻） | 三个月后没人记得「D6 为什么红」，重开会重新争一遍，或更糟——凭印象说「应该能做」。更麻烦的是：那份 md **一共有 4 个版本（v2 → v2.4），v2 初稿里有 9 处数字在后续版本里被自己推翻了**（8 处行数 + 更正 10 整条 + 更正 27–29 三条），若只靠人读，读到的可能是任何一个旧版 |

**所以本模块的第一性目标**：**把审计结论落成表，把表的数字由探针实时填，把探针的口径钉在 `load_batch` 上。**

---

## 1. 五条不可妥协的设计原则（每条都对应一次实测事故）

> **原则数量从 4 增至 5（v2.4）**：前四条写于审计 v2.1；**原则 5 来自审计 §0.5c 的第七条纪律（源表是流、STG 是快照）**。它不是原则 4 的补充，是**原则 4 的反面**——原则 4 说「`TABLE_ROWS` 是估计值，必须换 `COUNT(*)`」，而原则 5 说「换成 `COUNT(*)` 也还不够，因为真值在动」。这两条必须并存，否则会得出「查一次 `COUNT(*)` 就永久正确」的错误结论。

### 原则 1：覆盖率必须「按批」算，且批次是参数而不是隐含默认

**事故**：审计 §0.4 实测 A 院 `stg_abs_record_item` **全表 7,717,402 行 / 5 批**，单批 `full-20261101` 仅 1,535,408 行（**5.03×**）；`stg_tube_record` 4 批 3,433,752 vs 单批 853,857（**4.02×**）。任何不带 `load_batch` 的 `COUNT(*)` 都会把管路日虚增 4 倍。

**设计约束**：
- 覆盖率的每一项都带 `load_batch` 列，**不允许 NULL**（NULL 只能出现在 `value_count` 等度量列）。
- 计算服务**不接受"用最新批"作为默认值**：调用方必须显式给出 `load_batch`，或显式传 `ALL_BATCHES`——传后者时返回结果必须附带 `batch_scope=all` 标记，前端渲染成红色角标「多批合计，可能重复计数」。
- 这一条与 `ManifestService.loadBatches()` 的现有做法一致（只取 `run_status='success'` 的批次），复用同一判据。

### 原则 2：链路状态必须由 `job_etl_task` 推导，不许人工填（三值推导 → 五值落库）

**事故**：v1 记「`derived_fluid` 0 行 / 尚无产物」，实测 A 院有 6,623 行（人工批 `20261106225000`）而 B 院**表根本不存在**（审计 §1-②）。人工填的状态会同时错两边——把有数据的说成没数据，把表不存在说成 0 行。

**设计约束**：`link_status` 只存**推导结果与推导依据**，不存人工判断。推导先落到三值，再按"产物来自哪条通道"细分：

| 推导出的三值 | 条件（代码，非人工） | 落库的五值 |
|---|---|---|
| `stable` | 该表最近一条 `job_etl_task.run_status='success'` **且** 当前 `COUNT(*) > 0` | `stable` |
| `snapshot` | 该表 `COUNT(*) > 0` **但**最近批次 `failed`（附 `load_batch` 与 `create_time`） | 再分两档 ↓ |
| 　└ 历史成功批产物 | 该 `load_batch` 在 `job_etl_task` 里有 `run_status='success'` 记录 | `snapshot_scheduled`（如 `derived_sofa`，`load_batch = full-20261101`） |
| 　└ 人工批产物 | 该 `load_batch` 在 `job_etl_task` 里**查无记录** | `snapshot_manual`（如 `derived_fluid`，`load_batch = 20261106225000`，比 failed 窗口 `20261107 01:00:21` 晚 **21 小时 54 分**） |
| `absent` | **源库与目标库都**查无此表（`information_schema` / `ALL_TABLES`），**或** 表存在但源侧与入仓都 `COUNT(*) = 0` | `absent` |
| **`absent_in_target`（v2.4 新增第五值）** | **源库有表且有行、但目标库无同名表**（实测：`patient_tube` 源 43,624 行 / `stg_patient_tube` 目标库不存在） | `absent_in_target`＋`gap_class='G'` |

> **v2.4 为什么必须补第五值**：v1 把 `absent` 定义成「表不存在**或** `COUNT(*) = 0`」，这会把「**目标库没这张表，但源库有 43,624 行**」错判成 `absent`（= 源里没有）⇒ D8 会从黄直接变红，因为读者会以为拔管数据根本不存在。而实测它存在，只是**整表从未被搬进 STG**。**这一类缺口属于 `gap_class='G'`（我们没搬），不是 `L`（源里没有）**——审计 §0.3 的整条纪律就是「L 与 G 不许混写」，这里踩的是同一个坑，只是发生在平台代码里。
>
> `absent_in_target` 在界面上的渲染规则：**必须显示「源侧有 X 行 / 目标库无此表 / 补齐动作 = 新建一路 STG 通道」**，不能用「无数据」三个字糊过去。

> **命名已与 v4 M2 对齐**：`stable` / `snapshot_scheduled` / `snapshot_manual` / `absent` / `absent_in_target`——**v4（识别策略）的 M2 验收判据、本文件的落库枚举、接口 `byLinkStatus` 三处必须字面一致**。v4 还多了一条硬约束：**`absent_in_target` 不得落成 `L`、不得落成「无数据」**，必须强制 `gap_class='G'`；本文件的 §1 与 §5 已各写一遍，v4 是第三遍——**同一条纪律在三个文件里各写一遍不是冗余，是防止任何一处被单独改掉。**
>
> **五值全上，不做"只落 1–4 再事后补 5"**（team-lead 2026-11-07 裁决）：M7 的用途恰恰是「把异常形态全列出来」，**若枚举缺一档，遇到未分类时界面就是空白——空白即静默，静默就是 D5 的全部研究对象**。故：**枚举 5 值一次上齐 + 未分类时校验器告警**（不允许沉默落库）。

**注意第三值的两档为什么必须分开**：它们对论文的意义完全不同——`snapshot_scheduled` 的历史成功批产物**可以通过重跑同一份代码复现**（只是当前批次坏了），而 `snapshot_manual` **连重跑路径都没有**（调度里没有这个批号，参数与 `git_commit` 也无 manifest 记录，见审计 §7 第 3 条）。把两者混成一个 `snapshot`，等于把「可复现但暂时断链」和「无法复现」写成同一状态，而后者是审稿人一击必中的点。

人工批这一档必须在界面上显式标注「**此数据不来自调度通道，无法通过重跑复现**」，否则会被当成和调度产物同等可靠。

### 原则 3：判据必须能追到「哪一次探针、哪一个批次、哪一行输出」

**事故**：v1 与 `开发任务清单` 里 SOFA 完整度有**两套互斥数字**（120/2,821/3,682 vs 145/1,894/1,010/197/52/3,325），两套都自称实测（审计 更正 13）。根因是换批重跑后旧值没作废机制。

**设计约束**：每条覆盖率行带 `probe_ref`（探针名 + 输出文件 + 行号）+ `measured_at`。界面展示时这两个字段与数值**同屏**，不能折叠。旧值不删除，但 `measured_at` 早于当前批次的自动渲染为删除线 + 「已过期」角标。

### 原则 4：行数一律 `COUNT(*)`，不允许出现 `TABLE_ROWS` / `NUM_ROWS` 这类估计值（复审新增）

**事故**：审计 v2 初稿引 `audit/audit-src.txt`（该探针的 A 院行数取自 `information_schema.TABLE_ROWS`，即 InnoDB 统计估算），把 16 张源表标为「精确」。v2.1 用 `COUNT(*)` 复测，**偏差恒为低估，范围 −0.8% ~ −25.2%，中位 −21%，16 张里 12 张超过 −10%**：

| 表 | `TABLE_ROWS` 估计 | `COUNT(*)` 精确 | 偏差 |
|---|---|---|---|
| `patient_tube_record_item` | 1,867,716 | **2,498,074** | **−25.2%** |
| `patient_abs_record_item` | 1,161,186 | **1,551,356** | **−25.2%** |
| `patient_tube` | 33,140 | **43,608** | −24.0% |
| `patient_tube_record` | 669,266 | **872,845** | −23.3% |
| `patient_crrt_module_item_record` | 634,834 | **817,646** | −22.4% |
| `patient_ecmo_module_item_record` | 54,971 | **63,859** | −13.9% |
| `patient_info_diagnosis` | 64,486 | **69,558** | −7.3% |

B 院 DM8 的 `ALL_TABLES.NUM_ROWS` 则基本精确（−0.1% ~ −0.2%）。**同一条口径在双院不可通用**，这本身就是不能在本模块里自己拼 SQL 的理由。

**设计约束**：
- **禁止**任何代码路径读 `TABLE_ROWS` / `NUM_ROWS` / `SHOW TABLE STATUS` / `information_schema.TABLES.DATA_LENGTH` 作为覆盖率分子分母。`LinkStatusService` 的 `absent` 判定可以用 `information_schema` **判断表是否存在**（存在性判断不受估算偏差影响），但**不得**用它取行数。
- `denominator_n` / `value_n` 必须是 `COUNT(*)` / `COUNT(col) WHERE col IS NOT NULL` 的精确结果；`value_n IS NULL` 表示「未测」，**不得用估计值填充**。
- 该约束写进服务层断言：若 `link_evidence` 中出现 `TABLE_ROWS` 字样，直接抛错。
- 因 A 院源侧表量级在 80 万 ~ 250 万，`COUNT(*)` 有成本。折中做法：**覆盖率只对 `fact` / `derived` 层实时算**（6 张 fact 单表最大 `fact_output` **674,885** 行、4 张 derived 均 **6,623** 行，`COUNT(*)` 毫秒级）；源侧（`stg_` / `patient_*`）行数只作为「规模参考」静态存 `remarks`，且必须标「`COUNT(*)` @ measured_at」，**不参与任何绿黄红判定**。审计里 D7/D8 的源侧规模只是佐证，判据是停留级分母（A 3,099 / B 2,526），不受此影响。

---

### 原则 5：源侧行数必须带「取样时刻 + 是否活跃写入」，因为源是流、STG 是快照（v2.4 新增）

**事故**：审计 §0.5c 实测 `patient_tube_record_item_history` 在 `audit-src.txt` 里记 **1,850,372 行**（`TABLE_ROWS` 估计），而本轮 `COUNT(*)` 是 **2,499,475**，**差 +35.1%**；十分钟后再测是 **2,499,482**（+7 行）；`MAX(record_time)` 恰等于探针执行那一刻（2026-11-07 16:48），最近 5 天每天新增 3,078–4,086 行。**这不是「估计不准」，是「真值在动」——两种错误的修法完全不同：前者换 `COUNT(*)` 就解决，后者只能把时点钉死。**

**注意这条与原则 4 是两件不同的事，不能合并**：原则 4 说的是 `TABLE_ROWS` 在 A 院**恒低估**（中位 −21%）；而这张表是**因为采得早而低估 35%**，方向相反。若只写「禁用 `TABLE_ROWS`」，会误以为「换成 `COUNT(*)` 就永久正确」，而实际 `COUNT(*)` 隔十分钟就不一样了。

**设计约束**：
- `measured_at` **NOT NULL**，且与 `probe_ref` **必须成对出现**（约束成 `CHECK (measured_at IS NOT NULL AND probe_ref IS NOT NULL)`，或服务层成对校验）。本期文档 v1 里 `measured_at` 只是"建议字段"，v2 升为强制。
- 覆盖率行若来自**源侧表**（`patient_*` / `stg_*`），额外增加一列 `source_is_live TINYINT`（0 = 近静态 / 1 = 实时写入），前端在该行显示「**源侧行数在动，此值仅代表 {measured_at} 这一刻**」。
- **活跃写入的判定也必须是可核对的，不是人工填的**：若 `MAX(record_time)` 与取样时刻相差 < 60 分钟，判 `source_is_live = 1`。这一条实测有效——`patient_tube_record_item_history` / `_item` / `_record` 三张全部命中，而 `patient_tube`（主档，43,624 行）未命中、`stg_tube_record`（日切快照，`MAX(record_time)` 停在当天 04:50）也未命中。
- **反过来说，这条纪律给了 `link_status` 一个正面判据**：STG 四批的 `MAX(record_time)` 是 `11-05 04:59 / 11-06 05:00 / 11-07 04:50 / 11-01 09:30`——**每天 05:00 前后切一刀、逐日推进**，证明 STG 的日切快照真的在跑；而 fact/derived 层 38 次运行零成功（原则 2）。⇒ `LinkStatusService` 应把 `lastSuccessEndTime` 的推进情况作为 `stable` 的附加证据，**这样「哪一层活着、哪一层死了」在界面上就能分开看**。

---

## 2. 表结构（3 张新表，全 `research_` 前缀）

> 命名遵循 `docs/表与字段命名规范.md`：全小写、主键 `id`、时间字段 `_time` 结尾、审计字段全套。`research_` 是研究层合法前缀（规范 §2.2）。

### 2.1 `research_direction` —— 方向卡片

```sql
CREATE TABLE zing_ccr_db_prod.research_direction (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    direction_code    VARCHAR(32)   NOT NULL,          -- D1 / D1b / D2 / ... / D10
    direction_name    VARCHAR(255)  NOT NULL,
    -- 判定：green/yellow/red。三值，不允许其他值（用 CHECK 或在服务层枚举校验）
    verdict           VARCHAR(16)   NOT NULL,
    -- 判定依据：一句话，必须点名「哪个变量 + 什么覆盖率 + 出处」
    verdict_basis     VARCHAR(2000) NOT NULL,
    -- 距分析就绪层数：0=可直接跑 1=有fact缺变量 2=连STG都不稳 3=源数据不存在(L)
    readiness_layers  TINYINT       NOT NULL,
    -- 开工前必须补什么：结构化，JSON 数组，每项 {"gap":"G1","target":"fact_observation 118→3351","owner":"平台组"}
    must_fix          TEXT,
    -- 若按现状硬做会错在哪：必须写方向（允许为空仅当 verdict=green）
    error_direction   VARCHAR(2000),
    -- 主要风险 + 是否依赖未完成装载（审计 §6 第 1-3 条的强制声明）
    main_risk         VARCHAR(2000),
    depends_on_loading TINYINT      DEFAULT 0 NOT NULL,
    -- 关联课题（research_project.project_code），一个方向可能对应多个课题
    project_code      VARCHAR(64),
    -- 上游文档引用：文件名 + 章节
    source_doc        VARCHAR(255),
    assigned_team     VARCHAR(64),
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0' NOT NULL,
    del_by            VARCHAR(32),
    del_time          TIMESTAMP     NULL,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP     NULL,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP     NULL,
    sort_no           INT,
    status            VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_direction_code UNIQUE (direction_code),
    KEY idx_research_direction_verdict (verdict, readiness_layers)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='科研方向卡片（含绿黄红判定与开工前置）';
```

**为什么 `verdict` 只存三值而 `error_direction` 单独成列**：v1 的教训是「把条件写成 `if 装载不达预期则方向作废`这种模糊句，就等于没写判定」。审计里 D3/D6 转红的真正价值在于**点名了错误方向**（D3「把没算静脉输液当成液体偏负」、D6「把 74 例游标切片当通气率 2.2%」）。这两条若混进 `verdict_basis`，就会被压在长段落里没人读。

### 2.2 `research_direction_variable` —— 变量覆盖率行（本模块的核心）

```sql
CREATE TABLE zing_ccr_db_prod.research_direction_variable (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    direction_code    VARCHAR(32)   NOT NULL,
    -- ---------- 定位：到表到列，不许只写"某表" ----------
    table_name        VARCHAR(64)   NOT NULL,           -- derived_fluid / fact_observation / dim_stay ...
    column_name       VARCHAR(64),                      -- net_24h_ml / oi_tiyen ... 整表级指标可为空
    -- ---------- 覆盖率：分子分母必须分开存，不许只存百分比 ----------
    -- 分母口径：stay / encounter / row。这一列决定了数字能不能比
    denominator_scope VARCHAR(16)   NOT NULL,
    -- v2.4 新增：同一个 scope 下有多个「都对但不同」的规则，必须再细分
    -- 实例：D7 的 CRRT 停留四口径 —— 572 不过滤 / 569 落维表 / 566 加队列窗 / 423 上机登记
    -- 若只存 scope='stay' 而不存 rule，界面上「CRRT 使用率」会在 12.6% 与 16.9% 之间摇摆且看不出原因
    denominator_rule  VARCHAR(32)   DEFAULT 'default' NOT NULL,  -- 注意：UNIQUE 键里不许可空（MySQL 的 NULL 不参与唯一约束）
    denominator_n     BIGINT        NOT NULL,           -- 分母实测值（如 A 院统一前提 3351）
    value_n           BIGINT,                           -- 分子实测值（如 net_24h 非空 2779）
    -- 覆盖率不落库，由 value_n / denominator_n 实时算：落库会与两个数脱钩
    -- ---------- 口径三要素 ----------
    load_batch        VARCHAR(32)   NOT NULL,           -- 原则 1：不许 NULL
    batch_scope       VARCHAR(16)   DEFAULT 'single' NOT NULL,  -- single / all
    cohort_window     VARCHAR(64),                      -- in_depart_time>=2024-10-14 / >=2026-01-01
    hospital          VARCHAR(8)    NOT NULL,           -- A / B。原则：绝不跨院套用
    -- ---------- 链路状态（原则 2：三值推导 → 五值落库） ----------
    link_status       VARCHAR(16)   NOT NULL,           -- stable / snapshot_scheduled / snapshot_manual / absent / absent_in_target
    link_evidence     VARCHAR(1000),                    -- "etl_derived_fluid failed 20261107; 本批为人工批 20261106225000"
    -- ---------- 取值形态（复审新增：防"伪变量"；v2.4 补第四档） ----------
    -- 审计更正 19 的教训：A 院 98.48–98.73% 的评估落在 4h 整点、间隔 89.88–95.54% 恒 240 min
    -- 覆盖率 97.4% 的变量，方差可能为零。覆盖率合格 ≠ 可作暴露
    distinct_value_n  BIGINT,                           -- COUNT(DISTINCT col) 在本队列内
    modal_value       VARCHAR(255),                     -- 众数取值（如 "240" min）
    modal_share       DOUBLE,                           -- 众数占比（如 0.9554）
    -- v2.4 新增第五列：整点占比。审计第五条纪律把它提为一句话判死一个变量的规则
    -- 判据：SECOND=0 AND MINUTE=0 的行占比 > 90% ⇒ 只能做「是否发生」，不得做「间隔/时长/速率」
    hhmm_share        DOUBLE,                           -- 整点 0 分 0 秒的行占比（如 0.9772）
    degenerate_risk   VARCHAR(24),                      -- none / near_zero_variance / constant / scheduled_backfill
    degenerate_evidence VARCHAR(500),                   -- "A 98.5% 落 4h 整点，间隔 89.9–95.5% 恒 240 min"
    -- ---------- 可信度与缺口分类（L/G 必须分列，审计 §0.3） ----------
    confidence        VARCHAR(8),                       -- high / medium / low / none
    gap_class         VARCHAR(8),                       -- L(源无) / G(我们没取) / LINK(链路) / NULL(无缺口)
    gap_code          VARCHAR(16),                      -- G1 / G2 / G3 / G5 / G6 / G7 / L2 / L3 / L7 ...
    -- ---------- 降级阈值：来自审计 §3.3 的 Data Contract ----------
    -- 低于此值则该变量须降级为"仅报告覆盖率"，不得进入主分析
    degrade_threshold DOUBLE,
    degrade_action    VARCHAR(255),                     -- "降级为纯描述，不做班次分层检验"
    -- ---------- 可核对性（原则 3 + 原则 5） ----------
    -- v2.4：两者必须成对（CHECK 或服务层校验），因为源表是「流」，行数十分钟就会变
    probe_ref         VARCHAR(255)  NOT NULL,           -- "audit/audit-counts.txt §2"
    measured_at       TIMESTAMP     NOT NULL,           -- 原则 5：NOT NULL，不许"大概昨天"
    source_is_live    TINYINT       DEFAULT 0 NOT NULL, -- 1 = 实时写入（MAX(record_time) 距取样 <60min）
    remarks           VARCHAR(1000),
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0' NOT NULL,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP     NULL,
    PRIMARY KEY (id),
    -- 一个方向的同一变量在同一院/同一批只能有一行，防止重复计数
    CONSTRAINT uq_dir_var UNIQUE (direction_code, table_name, column_name, hospital, load_batch, cohort_window, denominator_rule),
    -- 原则 5：可核对性两字段必须成对
    CONSTRAINT ck_dir_var_provenance CHECK (probe_ref IS NOT NULL AND measured_at IS NOT NULL),
    KEY idx_dir_var_dir (direction_code),
    KEY idx_dir_var_gap (gap_class, gap_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='方向-变量覆盖率矩阵（分子分母分列，含链路状态与缺口分类）';
```

**下列五组字段为什么必须存在，而不是合并**：

| 字段 | 若合并/省略会发生什么 |
|---|---|
| `denominator_scope` + `denominator_n` + `value_n` | 只存 `coverage_rate=0.42` 会后无法回答「42% 的 42% 是谁的 42%」；审计里 D3 的 `net_24h 42.0%` 分母是 6,623，而 `fact_score 97.4%` 分母是 3,351——**同一个百分比界面上看起来可比，实际不可比** |
| `hospital` | 审计确有跨院误用风险：`SOFA取数映射.md` §1.1 的 27.9% 是 B 院 3,657 分母，若被读到 A 院会得出完全相反结论（审计 §0.3 明令「绝不拿 A 院覆盖率当 B 院用」） |
| `gap_class` 与 `gap_code` 分列 | 审计 §0.3 的核心纪律：「L（源不存在）与 G（我们没装）混写，会把能做的题误判成做不了」。D3 是 **G（静脉输液在 fact_medication）+ LINK（B 表不存在）**，D6 的 Pplat 是 **L**，若不分类，运维不知道该去修链路还是去谈院方接入 |
| `degrade_threshold` | v1 有大量「若 <30% 则降级」散落在正文里（D3 第 2 条、D7 第 2 条），没有一处落成字段，导致每次重跑都要人工回读一遍文档 |
| `distinct_value_n` + `modal_share` + `degenerate_risk` | **这是 v2.1 复审新增的一组，也是本文档最该防的一类错**。审计更正 19 实测：A 院 D2 的「评估间隔」变量覆盖率 97.4%、完全合格，但 **98.48%–98.73% 的评估落在 4h 整点 0 秒，相邻间隔 89.88%–95.54% 恒为 240 min**（`audit/audit-fix3.txt` §1、`audit-fix4.txt` §2）——即「覆盖率达标、方差为零」。若平台只报覆盖率，研究者会把它当暴露变量放进模型，然后得到一个「暴露无变异所以必然不显著」的结果，并错误地解释成「间隔与谵妄无关」。**覆盖率分母里必须有一列回答「这个变量到底变不变」。** 另：`degenerate_risk = near_zero_variance` 时，`degrade_action` 必须写明替代指标（D2 的替代是「网格依从率 + 每停留最长漏评」，两院都已实测） |

### 2.3 `research_direction_sap` —— SAP 模板（最后一步才做，见 §7 第 6 步）

```sql
CREATE TABLE zing_ccr_db_prod.research_direction_sap (
    id                BIGINT AUTO_INCREMENT NOT NULL,
    direction_code    VARCHAR(32)   NOT NULL,
    -- 设计层级：descriptive / association / quasi_causal / causal
    -- 依据 v1 §6 第 3 条：本文正式候选上限是"描述性/关联/口径敏感性"，任何"准因果"须先出示外生冲击
    design_level      VARCHAR(24)   NOT NULL,
    -- 主终点：必须显式声明是否用死亡（B 院 death 20 且 5 个月为 0，审计 §6 第 5 条）
    primary_endpoint  VARCHAR(255)  NOT NULL,
    uses_death_endpoint TINYINT     DEFAULT 0 NOT NULL,
    -- 事件数校验：MIN_GROUP_N=10。uses_death_endpoint=1 时本列必须 >=10，否则服务层拒绝
    min_group_n_est   INT,
    -- 敏感性维度：JSON 数组，如 [{"dim":"sofa_threshold","variants":["<","<="]}]
    sensitivity_axes  TEXT,
    -- 缺失处理策略：当0 / 整项排除 / 已知项之和（v1 D1 的三种）
    missing_policy    VARCHAR(32),
    -- 冻结数据集绑定
    dataset_code      VARCHAR(64),
    -- 该 SAP 所依据的 manifest 证据是否完整
    evidence_ok       TINYINT       DEFAULT 0 NOT NULL,
    created_from      VARCHAR(64),                      -- "audit_v2 §3.3" 生成来源
    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0' NOT NULL,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP     NULL,
    PRIMARY KEY (id),
    KEY idx_dir_sap (direction_code, design_level)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='方向统计方案模板（与冻结数据集/manifest 绑定）';
```

**`uses_death_endpoint` + `min_group_n_est` 为什么必须成对校验**：审计实测 A 院统一前提内死亡 166 例，但**SOFA 完整度 ≤1 项的子集里只有 5 例死亡 < `MIN_GROUP_N=10`**；B 院总死亡 20 例且 **2026-06/07/08/09/10 连续 5 个月为 0**。`HypothesisTest.MIN_GROUP_N = 10` 已在平台里（`.workbuddy/memory/2026-11-07.md`），但只在统计模块生效，**在方案阶段没人拦**。这张表就是在方案阶段拦。

---

## 3. 接口设计

### 3.1 覆盖率看板（核心接口）

```
GET /api/directions
  → [{ code, name, verdict, readinessLayers, mustFix[], linkStatusSummary, dependsOnLoading }]

GET /api/directions/{code}/variables?hospital=A&cohortWindow=after_20241014
  → { directionCode, hospital, cohortWindow,
      variables: [
        { table, column, denominatorScope, denominatorRule, denominatorN, valueN, coverageRate,
          loadBatch, batchScope, linkStatus, linkEvidence,
          distinctValueN, modalValue, modalShare, hhmmShare, degenerateRisk, degenerateEvidence,
          confidence, gapClass, gapCode,
          degradeThreshold, degraded: bool, degradeAction,
          probeRef, measuredAt, sourceIsLive: bool, stale: bool }
      ],
      summary: { variableCount, byConfidence: {high,medium,low,none},
                 byLinkStatus: {stable,snapshot_scheduled,snapshot_manual,absent,absent_in_target},
                 byGapClass: {L,G,LINK,none},
                 byDegenerateRisk: {none,near_zero_variance,constant,scheduled_backfill},
                 canStart: bool, blockingGaps: ["G1","G2"],
                 blockingDegenerate: ["D2.fact_score.gap_min"] } }
```

> **v2.4 接口变更三处**：① `denominatorRule`（D7 四口径必需）；② `hhmmShare`（第五条纪律落字段）；③ `sourceIsLive`（原则 5，源是流）；④ `byLinkStatus` 与 `byDegenerateRisk` 各多一值（`absent_in_target` / `scheduled_backfill`）。**这四处不是"加字段"，是"少了任何一个都会让某类误判在界面上看不出来"**：没有 `denominatorRule` → 两个正确的 CRRT 使用率数会互相覆盖；没有 `hhmmShare` → D3 的「小时摊分不可做」在界面上毫无痕迹；没有 `sourceIsLive` → 用户以为源侧行数是恒定事实；没有 `absent_in_target` → D8 被判成「源里没有」。

**`degraded` 与 `stale` 由服务端算，不由前端算**：`degraded = coverageRate < degradeThreshold`；`stale = measuredAt < 该表最近成功批次的 end_time`。前端只渲染标记，避免两处实现分叉（这是 `MetricRegistry` 注释里点明的教训：「任何一处漏改都不会报错，只会让新指标填了但不生效」）。

**`degenerateRisk` 四条判定规则（服务端，v2.4 由三条增至四条）**：

| 值 | 规则 | 处理 |
|---|---|---|
| `constant` | `distinct_value_n = 1`（本队列内真恒值） | **该变量不得进模型**，`canStart=false` 不成立但 `blockingDegenerate` 必列它 |
| `near_zero_variance` | `distinct_value_n ≤ 3` **或** `modal_share ≥ 0.90` | 允许进模型但必须走替代指标；`degrade_action` 为空时对外返回 400 |
| **`scheduled_backfill`（v2.4 新增）** | **`hhmm_share > 0.90`**（整点 0 分 0 秒的行占比） | **只能用于「是否发生」类判断，禁止用于「间隔 / 时长 / 速率」类计算**。若该变量被声明为间隔型暴露，服务层直接返回 400 |
| `none` | 其余 | 正常 |

**为什么第四条必须单独成一档、不能塞进 `near_zero_variance`**（这是审计 v2.4 第五条纪律的直接落地）：`near_zero_variance` 讲的是「值的分布窄」，`scheduled_backfill` 讲的是「时间戳的相位假」。两者可以同时成立也可以各自独立——**A 院 `fact_score.score_time` 是两者都成立（整点 97.72% + 间隔恒 240 min），而 `fact_output.item_time` 整点占比 99.99% 但值本身分布并不窄**。若合成一档，第二种情况会被漏掉，而它恰恰是 D3 液体平衡「小时摊分」不可做的真正原因。

**判定表的实测底数（可直接作为 `hhmm_share` 的基线灌进去，`audit-fix29/30/31`）**：

| 表.列 | 整点占比 | 判定 |
|---|---|---|
| `fact_output.item_time` | **99.99%** | 🔴 `scheduled_backfill` |
| `fact_input.item_time` | **99.99%** | 🔴 `scheduled_backfill` |
| `fact_observation.item_time` | **99.23%** | 🔴 `scheduled_backfill` |
| `fact_score.score_time` | **97.72%** | 🔴 `scheduled_backfill` |
| `stg_crrt_module_item_record.item_time` | **79.50%** | 🟡 临界（未过 90%，可作逐小时序列，但方法学须写「相位以整点为主」） |
| `fact_medication.execute_time` | **3.42%** | 🟢 像测量值 |
| `stg_tube_record.record_time` | **4.68%** | 🟢 像测量值 |
| `fact_bloodgas.item_time` | **0.04%** | 🟢 像测量值（检验类） |
| `fact_lab.check_time` | **0.03%** | 🟢 像测量值（检验类） |

> **最后两行是这条规则的关键反证**：`fact_lab` 与 `fact_bloodgas` 的整点占比只有 0.03% / 0.04%，秒值分布均匀铺满 0–59——**证明 A 院的时间戳系统本身能记到秒**。所以 97.72% / 99.99% 不是「系统精度不足」，是**护理文书按班次整点回填**。若平台把这一类一律标成「精度低」，会误导运维去修 ETL，而实测 **STG 层与源侧占比完全相同（79.50% vs 79.50%、4.68% vs 4.68%），修 ETL 救不了**。

**这里的分寸要拿准**：`blockingDegenerate` **不阻断方向开工**（D2 仍是绿，因为「三联评估」这个题目本身可做），它阻断的是「把这个变量当主暴露」。所以它是与 `blockingGaps` 并列但语义不同的一张清单——**`blockingGaps` 说「现在做不了」，`blockingDegenerate` 说「现在做会算错」**。审计里 D2 的教训正是后者：覆盖率 97.4% 完全够，但按间隔做检验会得到「暴露无变异所以无关」的伪结论。

### 3.2 实时复核（联动队列引擎）

```
GET /api/directions/{code}/recheck?hospital=A
  → 对每个变量实时重算 denominator_n / value_n，返回与已存值的三列对比：
     { table, column, storedValue, freshValue, delta, verdictFlip: bool }
```

**必须做这个接口的理由**：审计里 `derived_fluid` 人工批在 failed 窗口后 21 小时 54 分才生成，若看板不重算，用户看到的永远是过期快照。`verdictFlip=true` 时（如 A 院 `fact_observation` 从 118 装到 3,351），D1/D6 的判定**必须自动从红转黄**——这正是 v1 §6 第 2 条要求的「四件事任何一件与本文假设不符，对应方向判定要立刻改」。

**重算必须用精确 `COUNT(*)`，且必须带 `load_batch` 过滤**（原则 1 + 原则 4）。重算 SQL 的形状固定为：

```sql
-- 形如（以 A 院 fact 层为例）
SELECT COUNT(*) AS denom,
       COUNT(col) AS numer
FROM zing_ccr_db_prod.<table>
WHERE del_flag = '0'
  AND load_batch = ?            -- 必填，不接受 NULL
  AND stay_id IN (SELECT stay_id FROM ...)   -- 队列窗，见 cohort_window
```

**三个明确禁止**：① 不得写成 `SELECT TABLE_ROWS FROM information_schema.TABLES`（估计值，见原则 4）；② 不得省略 `load_batch`（A 院 STG 4–5 批并存，`stg_abs_record_item` 全表 7,717,402 vs 单批 1,535,408 = 5.03×）；③ 不得在 `stg_`/`patient_*` 源表上做实时重算（量级 80 万–800 万，会拖死看板；源侧只静态存 `remarks` 里的一次性 `COUNT(*)`）。

**实现上直接复用 `ScalarQuery` / `QueryDialect`**（已存在，`ScalarQuery.java` / `QueryDialect.java` / `RuntimeDialect.java`），因为它已经处理了 MariaDB 与 DM8 的方言差异——审计过程中我被 DM8 反复咬，且这四类坑在 `docs/探针缺陷清单_方言与写法.md` §1–§4 已逐条留档（56 条 `FAILED` 行 / 19 个留档）：

| 坑 | 症状 | 正确写法 |
|---|---|---|
| `SUM(x IS NOT NULL)` | DM8 报「无效的参数定义」（9 条 `FAILED`） | `SUM(CASE WHEN x IS NULL THEN 0 ELSE 1 END)` |
| `CONVERT(date, ts)` | A 院 MariaDB 报 `Unknown data type: 'score_time'`（SQL Server 是「类型在前」签名） | `DATE(ts)` 或 `CAST(ts AS DATE)` 或 `CONVERT(ts, DATE)`，三者实测同值 |
| 不带 schema 前缀 | DM8 `c.setSchema` 无效，报「无效的表或视图名」 | 必须写全 `ZING_CCR_DB_PROD.<table>` |
| schema 前缀写错（用 `zing_ccr_db_prod` 查 `patient_*` 源表） | 报「Table doesn't exist」，**会制造「A 院无 CRRT / 无血气源」的假结论** | 源表在 `zing_icu_db_prod`。该错误在 `audit/audit-proc.txt` 里真实发生过，若直读该留档会把 D7、D1 按 L 类判死 |

这几条**不该在新代码里重踩一遍**，故 `LinkStatusService` 与 `recheck` 的 SQL 一律经 `ScalarQuery`，不允许手拼字符串。

### 3.3 判定变更（带审计轨迹）

```
PUT /api/directions/{code}/verdict
  body: { verdict, basis, mustFix[], errorDirection, changedBy, reason }
  → 写入 research_direction；同时往 research_dataset_manifest 同款的不可变证据表追加一条变更记录
```

**变更必须留痕**：审计已经证明同一件事会被记成两套数字（SOFA 完整度 更正 13），根因就是没有「谁在什么时候把判定从绿改成黄、依据是什么」的记录。

### 3.4 SAP 生成

```
POST /api/directions/{code}/sap
  body: { designLevel, primaryEndpoint, usesDeathEndpoint, sensitivityAxes[], missingPolicy }
  → 服务层校验：
     1. usesDeathEndpoint=1 → minGroupNEst 必须 >= 10（HypothesisTest.MIN_GROUP_N）
     2. designLevel ∈ {quasi_causal, causal} → 返回 400，要求出示外生冲击来源（v1 §6 第 3 条）
     3. 该方向 blockingGaps 非空 → 返回 400 并列出 gap 清单，附带「补完前生成的 SAP 不可用于伦理申报」
```

---

## 4. 复用点（**不许新造第二套**）

审计过程中我读过这几个类，它们恰好各解决本模块的一块：

| 复用 | 复用什么 | 为什么不能自己写一套 |
|---|---|---|
| **`MetricRegistry`** | 指标 → (表, 列, 取值域) 的唯一声明点 | 注释明写「新增一个指标 = 在 `BUILTIN` 加一行」。若方向模块另维护一份 `direction → derived_sofa.sofa_total` 映射，两份就会分叉，而分叉不报错 |
| **`CohortFunnel`** | `consistent()` / `inconsistencies()` 的自洽性校验逻辑 | 审计 §3.3 的对账等式（`分子 + 过滤 + 隔离 = 分母`）与漏斗的自洽性是**同一种不变式**。`CohortFunnel` 已实现「剩余数不得大于上一步」「排除数须等于相邻两步之差」「末步 == finalCount」三条，直接复用其判断形式 |
| **`ManifestService.algorithmVersions()`** | 按 `MetricRegistry` 循环取 `algorithm_version/window_rule/baseline_rule` | 已有实现且注释强调「必须带上 window_rule 与 baseline_rule」。本模块的 `link_evidence` 直接引用它的输出，不重复查 |
| **`VariableCatalog.GRAINS`** | 模块 → (事实表, 键列, 维度表, 数值列, io_type) 六条粒度（`VariableCatalog.java:87-99`）：`observe`/`fact_observation`→`stay_id`、**`lab`/`fact_lab`→`encounter_id`**、`abs`/`fact_bloodgas`→`stay_id`、`io`/`fact_input`→`stay_id`(i)、`io`/`fact_output`→`stay_id`(o)、`drug`/`fact_medication`→`stay_id` | `direction_variable.table_name` 的合法性应校验「是否在 GRAINS 的白名单内」；否则前端能凭空引用 `fact_crrt` 这种不存在的表，页面看起来有数据实际全空。**注意 `fact_lab` 的键列是 `encounter_id` 而不是 `stay_id`**——审计时我正因为按 `stay_id` 写 `fact_lab` 的对账句，导致该表「查不出结果」，实际是键列用错（§7 第 7 条）。这一类错误由白名单校验直接拦住 |
| **`CohortFilterSql` + `ScalarQuery`** | 编译 WHERE 与执行标量查询、方言适配 | 见 §3.2 的 DM8 方言血泪 |
| **`HypothesisTest.MIN_GROUP_N`** | 最小分组样本 = 10 这一常量 | SAP 校验要用的正是**同一个常量**，不是另写一个 `const int MIN_N = 10`。审计实测：A 院统一前提内死亡 166 例，但 `derived_sofa` 缺项 ≤1 的子集里只有 **5 例**死 < 10；B 院总死亡 **20** 例且 2026-06/07/08/09/10 **连续 5 个月为 0**。若 SAP 侧写成硬编码 10，将来 `HypothesisTest` 调整阈值时会两处不一致 |
| **`research_dataset_manifest`** | 冻结数据集与证据包 | 方向卡片最终要绑到某个 `dataset_code`，manifest 已实现「取不到就 NULL 并记 missing」契约，直接引用 `evidence_ok` |

**新增两处服务**（这是本文档唯一要求新写的代码）：

**（1）`LinkStatusService`** —— `link_status` 五值推导（原则 2 的实现）：

```java
// 建议位置：com.ccr.web.etl.LinkStatusService（或挂在 EtlService 下）
// 职责：table → { status, evidence, lastSuccessBatch, lastSuccessEndTime, manualBatchDetected,
//                sourceExists, targetExists, sourceRowCount, targetRowCount }
// 判据分两段：① 调度侧（job_etl_task，判 stable / snapshot_scheduled / snapshot_manual）
//             ② 存在性侧（源 + 目标各查一次 information_schema + COUNT(*)，判 absent / absent_in_target）
```

> **⚠ v2.4 修正**：本段 v1 原文写「判据**完全来自** `job_etl_task`，**不查其它表**」。**这句话在加第五值之后是错的**——`absent_in_target`（源有行、目标库无表）**不可能**从 `job_etl_task` 推出来，因为那张任务表里根本没有"目标库没有这张 STG 表"这类记录。**第二段存在性判据是必需的，且它必须查两边**：
> - 只查目标库 ⇒ 目标库没有就判 `absent` ⇒ 把「源有 43,624 行」的 G7 缺口记成 L 类，D8 黄变红（这正是 v1 的原始错误）；
> - 只查源库 ⇒ 源里没有但目标库有旧快照时会判 `absent` 而非 `stale`。
>
> **口径纪律（§0.3 的 L/G 纪律在代码层的落地）**：`absent` 的唯一合法条件是**源库也没有**；`源库有 ∧ 目标库无表` ⇒ **必为 `absent_in_target` + `gap_class='G'`**。**这两条不能用一个 `COUNT(*) = 0` 覆盖**，因为「目标库没有这张表」与「目标库有表但 0 行」在语义上分属 G 类的两种不同修法（新建通道 vs 修抽取）。

**关键实现点 ①**：`manualBatchDetected` 的判定逻辑——**⚠ 本段 v1 的判据是错的，已被审计整条推翻，见 §8.3。** v1 原文是「若该表最新批次的 `load_batch` 不在 `job_etl_task` 里任何一条 `run_status='success'` 记录中，则判定为人工批」：

```sql
-- 【已废弃，勿照抄】v1 的人工批检测（伪码）
SELECT f.load_batch, COUNT(*) n, t.run_status
FROM <table> f LEFT JOIN job_etl_task t ON t.load_batch = f.load_batch
GROUP BY f.load_batch, t.run_status
-- v1 结论：若存在 run_status IS NULL 的批次 → snapshot_manual
```

**这条判据恰好判反**（审计 §0.6 ③）：按它，6 张 fact + 3 张 derived（用 `full-20261101`）会被**全部判成人工批**（这没错），但 `derived_fluid`（`20261106225000` 归一化后命中 `20261106`）会被判成**"调度批"**——**而它才是唯一一个真正的人工批**（它的 `create_time` 比 `etl_derived_fluid` 唯一的 failed 运行晚 **32,569 秒 / 9 小时 3 分**，failed 任务不可能产出数据）。**正确判据见 §8.3。**

**关键实现点 ②（v2.4 新增）**：存在性双向判据——`absent` 与 `absent_in_target` 的分界只能靠「两边各查一次」：

```sql
-- 伪码：判定 absent / absent_in_target 的唯一正确写法
-- 源库（MariaDB，schema 依院切换：A = zing_icu_db_prod，B 按院配置）
SELECT COUNT(*) FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = :srcSchema AND TABLE_NAME = :table;      -- srcExists
SELECT COUNT(*) FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = 'zing_ccr_db_prod' AND TABLE_NAME = :stgTable;  -- tgtExists
```

| srcExists | tgtExists | 落库值 | 附带的 UI 文字 |
|---|---|---|---|
| 0 | 0 | `absent` | 「源库与目标库均无此表」 |
| **1** | **0** | **`absent_in_target`** | **「源侧有 X 行 / 目标库无此表 / 补齐动作 = 新建一路 STG 通道」**（`gap_class='G'`） |
| 1 | 1 | 走 `stable`/`snapshot_*`/`stale` 三档 | 按调度判据 |
| 0 | 1 | `stale`（附原因「源表已下线，目标库为遗留批」） | 「目标库有旧批，源侧已无此表」 |

> **为什么必须写成双向四格**：v1 的实现是**只查目标库**并把「表不存在 **或** `COUNT(*) = 0`」都归 `absent`。这个写法有两个各自独立的错——
> ① 把「目标库没这张表」（G 类，我们没搬）与「源里也没有」（L 类，源头没有）合并 ⇒ **D8 被一个工程缺口判死**；
> ② 把「表存在但 0 行」与「表不存在」合并 ⇒ **修法完全不同**（前者修抽取逻辑，后者建通道），界面上却给同一句话。
>
> **「目标库没这张表」与「目标库有表但 0 行」是两件事，正如「某一张表没有」与「整个库没有」是两件事。** 本轮审计在这两个区分上各付过一次代价（v2 更正 27、§0.3）。

**（2）`DegenerateValueDetector`** —— 判定 `degenerate_risk`（原则 4 的孪生约束，防「伪变量」）：

```java
// 建议位置：com.ccr.web.research.DegenerateValueDetector
// 输入：(table, column, loadBatch, cohortSql)
// 输出：{ distinctValueN, modalValue, modalShare, hhmmShare, risk, evidence }
// 执行三条查询即可，不需要抽样：
//   ① COUNT(DISTINCT col)
//   ② GROUP BY col ORDER BY COUNT(*) DESC LIMIT 1
//   ③ 【v2.4 新增】整点占比（仅当 col 的类型是 TIMESTAMP/DATETIME 时才跑）：
//      SELECT SUM(CASE WHEN SECOND(col)=0 AND MINUTE(col)=0 THEN 1 ELSE 0 END)/COUNT(*) FROM ...
// 判定顺序：先看 ③（hhmm_share > 0.90 → scheduled_backfill），再看 ① ② （constant / near_zero_variance）
```

**为什么③必须排在①②之前**（v2.4）：`scheduled_backfill` 与 `near_zero_variance` **可以同时成立**，但它们的**后果不同**——前者禁的是「间隔/时长/速率」这一整类用法，后者禁的是「当主暴露」。若先判①②得出 `near_zero_variance` 就收工，**A 院 `fact_output.item_time`（整点 99.99% 但值分布不窄）会被判成 `none`**，而它恰恰是 D3「小时摊分」不可做的唯一原因。**判定顺序错一步，D3 那条红判定在平台上就消失。**

**为什么不能做成前端可选的开关**：`near_zero_variance` 这一类风险**在覆盖率上完全看不出来**。D2 的间隔变量覆盖率 97.4%、全表最高档，但 A 院 98.48%–98.73% 落在 4h 整点、间隔 89.88%–95.54% 恒 240 min。若检测是可选开关，它一定会被关掉；若它是必跑，成本只是每变量三次聚合（`fact_score` 最大 57 万行、`fact_output` 67.5 万行，均可接受）。

**③ 的一个实测限制必须写进代码注释**：`SECOND(col)=0 AND MINUTE(col)=0` 这个判据**只对「被抹平的时间戳」有效**，它测不出「日期级精度」（如 `DATE` 类型的列恒满足 `SECOND=0`）。所以只对 `TIMESTAMP` / `DATETIME` 跑，且要在 `evidence` 里连同 `MIN(dt) / MAX(dt) / 秒值分布是否铺满 0–59` 一起存 —— 审计实测 `fact_lab` 的秒值铺满 0–59（整点仅 0.03%），**这条反证才是「0.03% 是真测量」的依据，不是 0.03% 这个数本身**。

---

## 5. 页面设计（在 `projects.html` 上扩，不新开页）

现有 `projects.html` 的课题卡片（`projects.html:268-272` 有 `stage-sel` 下拉）+ 新建表单都保留。**新增一个「方向看板」区块**：

```
┌─────────────────────────────────────────────────────────────┐
│ 方向看板                          [按判定排序] [按层数排序]  │
├─────────────────────────────────────────────────────────────┤
│ ┌──────────────────────┐ ┌──────────────────────┐           │
│ │ D5  平台可复现性  ●绿 │ │ D2  三联评估      ●绿 │           │
│ │ 0 层 · 可直接开工     │ │ 1 层 · 样本 3265/3351 │           │
│ │ 变量 9 · 链路: 稳定    │ │ 变量 6 · 链路: 快照   │           │
│ └──────────────────────┘ └──────────────────────┘           │
│ ┌──────────────────────┐ ┌──────────────────────┐           │
│ │ D10 AKI 中心差异  ●黄 │ │ D3  液体平衡      ●红 │           │
│ │ 1 层 · 需写死队列窗   │ │ 2 层+口径错          │           │
│ │ ⚠ 结论需重写          │ │ ⚠ net_avg=-5677.9    │           │
│ └──────────────────────┘ └──────────────────────┘           │
└─────────────────────────────────────────────────────────────┘
```

点卡片进详情，详情页三个页签：

**页签 1「变量矩阵」** —— 直接是 `research_direction_variable` 的表格渲染，固定列顺序与审计 §3.2 一致：

| 变量 | 表.列 | 覆盖率（分子/分母） | 值形态 | 出处 | 可信度 | 链路状态 | 缺口 |
|---|---|---|---|---|---|---|---|

**「值形态」这一列是不可省的**（复审新增）：填 `distinctValueN / modalShare / hhmmShare`。规则：
- `none` → 显示「变」字灰标；
- `near_zero_variance` → 显示「**近零方差**」黄标 + 悬浮显示 `modalShare`（如「95.54% 为 240 min」）；
- `scheduled_backfill` → 显示「**排班补录**」橙标 + 悬浮显示 `hhmmShare`（如「97.72% 落 0 分 0 秒」）+ **自动附加一句「此变量只能做是否发生，不能做间隔/时长/速率」**；
- `constant` → 显示「**恒值**」红标 + 该行数值加删除线（等同不可用）。

> **为什么 `scheduled_backfill` 用橙而不是红**（v2.4 实测定下来的分寸）：它**不是不可用，是用途受限**。A 院 `fact_score.score_time` 整点 97.72%，但「网格依从率」「最长漏评估时长」「RASS↔CAM 同刻配对」三个量全部由它派生且真实可算（`audit-fix4` 已实测）。若标红，D2 会被误判为不可做，而它实际是**绿**。**用红色 = 把一个可做的方向判死，这是比漏报更贵的误判。**

**必须有的四个视觉规则**（每条对应一次审计事故）：
1. **链路状态五值五色，且 `snapshot_manual` 用虚线边框**（提示「无法通过重跑复现」）、**`absent_in_target` 用斜线纹理 + 警示色**（team-lead 2026-11-07 追加要求）。
   `derived_fluid` 的人工批 `20261106225000` 就是 `snapshot_manual` 这一档；`patient_tube`（源 43,624 行、目标库无 `stg_patient_tube`）就是 `absent_in_target` 这一档。
   > **`absent` 与 `absent_in_target` 的视觉差异不是审美问题，是判定问题**：两者文字只差一个后缀，读者极易看成一个。但语义完全相反——
   > - **`absent` = 源里没有**（L 类，**源头无解**，这个方向真的不能做）；
   > - **`absent_in_target` = 源里有、我们没搬**（G 类，**加一路 STG 通道就有**，这个方向能做）。
   >
   > **混看一次，D8 就从黄变红、一个能做的方向被判死。** 所以这两档在界面上必须**一眼分得出来**：
   > | | `absent` | `absent_in_target` |
   > |---|---|---|
   > | 底色 | 中性灰（"空"） | **警示色（琥珀）** |
   > | 纹理 | **纯色无纹理**（真空） | **斜线纹理**（"缺一块"） |
   > | 文字 | 「源库与目标库均无此表」 | **「源侧有 X 行 / 目标库无此表 / 补齐动作 = 新建一路 STG 通道」** |
   > | 可做性暗示 | 无（不可做） | **明确给出补齐动作**（暗示"可修"） |
   >
   > **"斜线"代表"缺一块可补"，"纯色空"代表"本来就没有"** —— 这条规则的目的是让读者**不看文字也能分清 L 与 G**，因为 L/G 纪律最容易被违反的地方不是代码，是看报表的时候。
2. **`gap_class` 用字母徽章 L / G / 链路，不用中文**——审计 §0.3 明确要求「表格必须用不同标记区分，不能混成缺数据一句话」。字母比中文短，表格才排得下。
3. **`stale` 的行整行灰化 + 数值加删除线**，并在行尾打「已过期（最近成功批 20261107 failed）」。
4. **`degenerate_risk ≠ none` 的行在「值形态」列给标签，且该标签点击后展开替代指标**。D2 的展开内容应当是审计已实测的两组替代：网格依从率（A GCS 89.78% / CPOT 73.74% / CAM 60.36% / RASS 55.57%）＋ 每停留最长漏评（A CAM 58.1h / 29.57%、RASS 42.5h / 21.71%；B CAM 19.2h / 26.58%、RASS 14.2h / 12.07%）。**只标「近零方差」不给替代指标是半成品**——研究者会问「那我该用什么」，答不上来就等于没做。

**页签 2「判定依据」** —— `verdict_basis` + `must_fix` + `error_direction` 三段平铺。`error_direction` 用警示色块（这是审计里最贵的一句话：「若按现状硬做，会错在哪里」）。

**页签 3「SAP」** —— 表单 + 校验提示。`usesDeathEndpoint` 勾选时立即显示「A 院统一前提死亡 166、B 院 20 且连续 5 月为 0；若做亚组分析须保证每组 ≥10」。

---

## 6. 与现有 `CohortFilter` 的边界（一处必须谈清的冲突）

`CohortFilter` 是一个 **record**，签名里硬编码了 **3 个指标 × (min,max) = 6 个区间字段**（record 共 17 个字段，`CohortFilter.java:35-52`）：
```java
Double sofaMin, Double sofaMax,
Double apache2Min, Double apache2Max,
Integer kdigoMin, Integer kdigoMax,
```
`MetricRegistry` 的注释把这件事列为「三处真实耦合」的第 1 条，且已给出解法：**「加第四个指标需要改 record、解析器、SQL 编译器、前端四处」**——注意是四改，不是加一行字段。

**本模块不引入第 4 个指标**，所以**不动 `CohortFilter`**。但方向看板需要表达「这个方向用到哪些筛选谓词」，做法是：

- `research_direction_variable` 只描述**变量覆盖率**，不描述筛选条件。
- 方向 → 队列的绑定走现有的 `research_project.cohort_filter`（已是 `filter_json` 快照）。
- 若某方向将来需要新指标（如 D6 需要「通气时长」作为筛选维度），**必须走 `MetricRegistry.BUILTIN` 加一行**，而不是在这里开一条旁路。

这条边界的意义：**审计里 D6 之所以红，恰恰是因为「通气时长」这个指标在平台里根本不存在，任何按它筛选都会静默返回 0 例**。把它做成旁路，等于绕开 `MetricRegistry` 的「不注册空表指标」保护（`MetricRegistry.java:96-101` 注释明写「注册表里出现一张空表的指标，会让筛选静默返回 0 例——那比没有这个指标更糟」）。

---

## 7. 落地顺序（按「能立刻止损」排，不按技术依赖排）

| 序 | 内容 | 工程量 | 为什么排这里 |
|---|---|---|---|
| **1** | `research_direction` + `research_direction_variable` 建表（MySQL + DM 双版）+ 把审计 §2 的矩阵**人工灌一次**作为基线数据 | 小（DDL + 一份 JSON 导入） | 不做这步，1,093 行审计结论三个月后就没人读了。灌基线不需要探针，先把判据固化下来。**灌基线时必须同时填 `degenerate_risk` 与 `hhmm_share`——审计里「近零方差」与「整点占比」的实测值都已在手（A 院 98.48–98.73% 落 4h 网格；六张表 97.72%–99.99% 整点），现在不填，等下一批数据变了就追不回来**。**同时注意：`denominator_rule` 也必须灌**——D7 的 566 / 423 两个数若不分开存，界面只会显示一个，另一个永久丢失 |
| **2** | `LinkStatusService`（`job_etl_task` → 五值状态 + 人工批检测 + 源/目标双向存在性） | 小-中 | 原则 2 的实现。**它一上线，看板立刻能回答「20261107 批次失败导致哪些方向降级」** |
| **3** | `GET /api/directions/*` + 详情页「变量矩阵」页签 | 中 | 复用 `ScalarQuery` 做 `recheck`，让数字活起来 |
| **4** | `DegenerateValueDetector`（`COUNT(DISTINCT)` + 众数占比 + **整点占比**） | 小 | **必须与第 3 步同时上线，不能延后**。理由：矩阵页签一旦上线，用户第一眼看到的必是覆盖率百分比，而百分比最高的变量恰恰可能是伪变量（D2）。先上覆盖率、后上值形态检测，中间这段时间的误读成本最高。**v2.4 追加：整点占比这一条查询必须与另两条一起上，不能作为"第二阶段"**——因为它是**唯一能判死 D3 小时摊分**的那条规则，延后上等于 D3 的红判定在平台上不存在 |
| **5** | `verdict` 变更留痕 + `stale` 检测 | 小 | 防「两套数字并存」重演 |
| **6** | SAP 表 + 生成接口 + 死亡终点校验 | 中 | 优先级最低，因为 Scheme 3 才是真正卡住的地方——**没有 SAP 也能开工，没有队列窗写死会做错** |
| **7** | **M11 两院并排（`site_id` 强制 + "合计行"禁止测试）** | 小 | **排在 6 之后但必须在任何"对外出数"之前**。理由：它是 §8.1 六项未落实里**唯一一条"加一条 `assert` 就能永久止住"的**，而其余五项都要动表结构或写新服务。**先做最便宜、且做错代价最大的那条**——一张能合并的报表会让整份标书写错，而这种错不会报错、只会被认为"更有代表性" |
| **8** | **M7 report 入口强制 SMD / Wilson / `descriptivelyOnly`** | 小 | **"已实现、被绕过"这一类必须早做**：它不改任何计算，只在出口加必填五字段与 `descriptivelyOnly=true ⇒ pValue=null`。**晚做的代价是"一半表格有 SMD、一半没有"的页面已经被人看过并引用过** |
| **9** | **M10 纳排漏斗卡片字段（复用 `CohortFunnel`）** | 小-中 | 与第 3 步（矩阵页签）同一入口。**样本量那一行是所有标书的第一段，也是审稿人第一个问的地方**——现在只能人肉写 4 个数，等于把 6,623→4,855→2,119→1,807 的正确性押在抄写不出错上 |
| **10** | **M3 `dataset_version` 冻结 + 两版并排** | 中 | **必须在"第一次换口径重跑"之前上线**，而不是"有空再做"。审计更正 26 就是没有这个机制造成的（两套自称实测的数字并存）；**平台一旦开始自动重跑，这个错会以天为单位复现** |
| **11** | **M5 分布形态断言层（F1–F7 七类，第 3 层拦截）** | 大 | **这是六项里唯一"真正的开发工作"**，其余五项都是加字段/加断言。但它也是**D5 主表的一整列**（7 类失效 × 3 层拦截的第三层现在没有代码）。**排在最后不是因为它不重要，是因为它必须等前 10 步把链路状态与值形态都落库之后才有输入可断言** |
| **12** | **M12 导出契约回归（`ChartExportGuardTest` 6 个 `@Nested` 全绿）** | 小 | 不是"新建"，是**"每加一个图表入口就跑一次"**。v4 §5 第 4 条「不得做」明写不得降级；**6 个 `@Nested` 是实数，不是 javadoc 里的 5 个**（代码注释陈旧） |

> **第 7–12 步的共同点（这是本节的结论）**：**六项未落实（⚠3 + ❌3）没有一项能靠"再来一次数据审计"补上。** 它们全是**报告/验收层**的东西——而本设计 v1/v2 是照数据审计写的，所以系统性缺了这一整层。**判断一份 Phase 4 设计完不完整的标准，不是"数据判据有没有搬进来"，而是"v4 §5 的 12 项能不能逐项打勾"。**

**明确不做**（避免范围膨胀）：
- ❌ 不做方向自动推荐（分数排序）。判定依据是「变量覆盖率的可核对事实」，不是可优化的目标函数；做成打分会让「黄」看起来像「接近能开工」，而实际它是「缺 G1，装 98.15% 的观测数据」这种硬缺口。
- ❌ 不做覆盖率的历史趋势图。数据集是快照，趋势会诱导「覆盖率在提升所以快能做」的错误推断，而实际是一次人工批就能让数字跳变。
- ❌ 不让前端直接读 `information_schema` 拼覆盖率。所有数字必须过 `LinkStatusService` + `ScalarQuery`，否则方言与批次两个坑都会重犯。
- ❌ **不用 `TABLE_ROWS` / `SHOW TABLE STATUS` 省查询**（原则 4）。省下的是一次 `COUNT(*)`，代价是把每个源侧覆盖率低估 25.2%。
- ❌ **不把 `degenerate_risk` 做成前端开关**。见 §4（2）——它一定会被关掉，而 D2 的伪变量恰恰藏在覆盖率最高的那一行。
- ❌ **不允许方向卡片出现「待定 / 视情况」这种判定值**。`verdict` 只有三值，`readiness_layers` 只有 0–3 四值。审计 §0.2 已经证明「写成条件式判定等于没写判定」。
- ❌ **不允许把 `absent` 用于「目标库没有但源库有」的情况**（v2.4）。必须落 `absent_in_target` + `gap_class='G'`。理由见 §1 原则 2——用错这一档，D8 会从黄被错判为红。
- ❌ **不允许把 `scheduled_backfill` 与 `near_zero_variance` 合并成一档**（v2.4）。它们的禁令范围不同：前者禁「间隔/时长/速率」整类用法，后者禁「当主暴露」。合并会让 `fact_output.item_time`（整点 99.99%、值分布不窄）被判成 `none`，从而让 D3 的红判定消失。
- ❌ **不允许在源侧表（`patient_*` / `stg_*`）上做实时 `COUNT(*)` 重算，也不允许把它们的行数当"恒定事实"展示**（v2.4，原则 5）。前者会拖死看板（80 万–800 万行），后者会误导（`patient_tube_record_item_history` 两天涨 64 万行）。源侧数字一律「静态存 + 带 `measured_at` + 标 `source_is_live`」。
- ❌ **不允许任何报表入口绕过硬约束**（v4 §5 五条「不得做」的落地形态，§8.2 补）：① 不得新增 ROC / KM / 校准 / 时间依赖模型；② **不得把"数据质量分"做成可排序的单一分数**（正确形态是 L / G / 临床未测三类分离）；③ 不得在 UI 把"人工装载"隐藏成"已就绪"；④ 不得降级 300dpi。
  > **② 为什么写成"不得做"而不是"建议不做"**：单一会掩盖"哪一类缺失"的差别，而这个差别**就是 D1 / D4 / D10 的全部内容**。一个 0–100 的分数会让「缺 G1（我们能装）」与「缺 L2（源头没有）」看起来一样糟，从而把一个能补的和一个补不了的做成同一档——**这正是本设计 §1 原则 2 五值、§2 两列 `gap_class`+`gap_code` 存在的理由。**
- ❌ **不允许"先上线再补判据"这类分期**（v2.4 追加一次）。本轮已有两次代价：§7 第 4 步若不与第 3 步同时上，D2 的伪变量会被当成可用变量；`absent` 若不一次补到五值，D8 会被错判成红。**判据的"暂缺"与"判错"在界面上长得一样。**

---

## 8. 本设计对审计结论的直接承接（对照表）

| 审计条目 | 在本模块落成什么 |
|---|---|
| 链路状态三值推导（§0.1） | `link_status` 五值落库（多两档 `snapshot_manual` / `absent_in_target`）+ `LinkStatusService` 推导 |
| L/G/链路三分类（§0.3） | `gap_class` + `gap_code` 两列，界面上字母徽章 |
| 多批并存 5 批（§0.4） | `load_batch` NOT NULL + `batch_scope` + 「多批合计」红角标 |
| **第四条口径纪律：`TABLE_ROWS` 是估计值（§0.5，v2.1 新增）** | **原则 4**（行数一律 `COUNT(*)`）+ `link_evidence` 中出现 `TABLE_ROWS` 即抛错 |
| **第五条纪律：整点占比 > 90% = 排班补录（§0.5b，v2.4 新增）** | **`hhmm_share` 列 + `degenerate_risk` 第四值 `scheduled_backfill`** + 间隔型暴露直接 400 |
| **第七条纪律：源表是流、STG 是快照（§0.5c，v2.4 新增）** | **原则 5**（`measured_at` NOT NULL + `probe_ref` 成对 CHECK）+ `source_is_live` 列（`MAX(record_time)` 距取样 <60min 判 1） |
| **L / G / 链路三分类不许混写（§0.3）** | `gap_class` + `gap_code`；且 `link_status` 补第五值 **`absent_in_target`**（源有、目标库无，判 G 不判 L） |
| Data Contract 五检查（§3.3） | `degrade_threshold` + `degrade_action` + `denominator_scope` + **`denominator_rule`（v2.4 补：D7 四个分母口径）** |
| 「距就绪差几层」（§3.4） | `readiness_layers` TINYINT + 排序 |
| **29 条更正（§3.5，v2.1 由 17→23，v2.2 至 26，v2.4 至 29）** | `stale` 检测 + `verdict` 变更留痕；旧值不删但标过期 |
| **「间隔是伪变量」（更正 19 + §0.5b 第五条纪律）** | **`distinct_value_n` / `modal_value` / `modal_share` / `hhmm_share` / `degenerate_risk` 五列 + `DegenerateValueDetector`（三条查询，整点占比先判）+ `blockingDegenerate` 清单** |
| **「探针方言与写法缺陷」（缺陷清单 §1–§6，58 条 `FAILED` 分布在 35 个留档）** | §3.2 的四类方言对照表；所有 SQL 必经 `ScalarQuery`；`recheck` 禁止手拼字符串。**v2.4 追加一条：交付给平台组的 SQL 必须先对列清单核一遍**——§8 P4 那条查了 `patient_tube_id` / `del_flag` 两个在目标表不存在的列，照抄直接 `FAILED` |
| 死亡终点 / MIN_GROUP_N（§6） | `uses_death_endpoint` + `min_group_n_est` 成对校验，常量复用 `HypothesisTest.MIN_GROUP_N` |
| 依赖未完成装载（§6 第 1-3 条） | `depends_on_loading` + `depends_on_loading=1` 的方向在详情页顶部挂「该结论依赖未完成的装载，若装载不达预期则方向作废」 |

---

## 8.1 对 v4 §5「12 项必须有」的逐项承接（Phase 3 → Phase 4 的验收对账）

> ### ⚠️ 对下表的读法更正（2026-11-09 实测）：✅ 的依据是"本设计正文写了"，不是"代码里有了"
>
> 下表「本设计现状」列的 ✅，判定对象是**本设计文档的正文**——§8.2 末段那次自查用的命令是对**本文件** grep 七个关键词（`dataset_version` / `SMD` / `Wilson` / `descriptivelyOnly` / `SITE_ID` / `300dpi` / `pHYs`），**查的是"我写没写"，不是"代码有没有"**。这两件事在本项目里差得很远，实测如下：
>
> | 关键词 | `src/main` 命中 | `deploy/sql` 命中 | 下表原判 |
> |---|---|---|---|
> | `LinkStatusService` | **0** | — | M2 / M9 标 ✅ |
> | `link_status` | **0** | **0** | M2 标 ✅ |
> | `absent_in_target` | **0** | **0** | M2 标 ✅（五值） |
> | `gap_class` | **0** | **0** | M2 标 ✅ |
> | `DegenerateValueDetector` | **0** | — | M8 标 ✅ |
> | `manualBatchDetected` | **0** | — | M9 标 ✅ |
> | `ALL_BATCHES` | **0** | **0** | M1 标 ✅ |
>
> **对照组**：`MIN_GROUP_N` 13 处、`MetricRegistry` 26 处、`algorithmVersions` 10 处、`algorithm_version` 在 DDL 35 处——**这些都在**，所以"0 命中"不是命令写错。
>
> **⇒ 下表 ✅ 的六项里，代码真正落地的只有 M4（DDL 四列 + `ManifestService.algorithmVersions()`）与 M6（`com/ccr/stats/HypothesisTest.java:160` + `ChartController`）。** M1 是"库约束在、`ALL_BATCHES` 机制不在"，M2 / M8 / M9 **代码与 DDL 双双为零**。
>
> **⚠️ 下文 §8.3 有一句必须同步更正**：那里写"本模块**有** `manualBatchDetected` 这个方法，但它的判据是错的"——**实测该类与方法都不存在**。真实情况是"判据想清楚了，但还没有人去实现它"；这两者的后续动作不同：前者是改判据，后者是从零写。见 §8.3 该段内的更正框。

> **这一节存在的理由**：`docs/科研方向设计_v4_识别策略设计.md` §5 是 **Phase 3 交给 Phase 4 的正式接口**，共 **12 项「必须有」+ 5 条「不得做」**，原则是「只提必须有，不提怎么实现，但每项必须可判定（是/否）」。
>
> **本设计 v2 写完之后才拿到这一接口，逐项核了一遍，结果是 12 项里 **✅ 6 项已覆盖、⚠ 3 项已实现但未强制（M7 / M10 / M11）、❌ 3 项未实现（M3 / M5 / M12）**（见下表现状列）。** 缺口不是"我没想到"，是**上一版设计时只对着审计（v2）写，没对着识别策略（v4）写**——审计问「数据能不能支撑」，识别策略问「算出来的东西能不能被验收」，后者多出的那几项全是**报告形态**（冻结版本、SMD、两院并排、300dpi、注入断言），而报告形态恰恰不在数据审计的射程内。**这本身就是 §0 那个问题的第二个实例：判据分散在两份文档里，两份各自都自洽，合起来才看得见缺口。**

| # | v4 §5 要求（是/否判据） | 本设计现状 | 落点 |
|---|---|---|---|
| **M1** | `load_batch` 白名单（**不带白名单报错而非返回全量**） | **契约已覆盖；代码半落地**（DDL 有 `load_batch NOT NULL`，`ALL_BATCHES` 机制 0 命中） | §1 原则 1 + §2.2 `load_batch NOT NULL` + §3.2 调用约定（`ALL_BATCHES` 须显式传且回 `batch_scope=all` 红角标） |
| **M2** | `link_status` **五值** + manifest 记录 | **契约已覆盖（五值）；代码与 DDL 双零命中** | §1 原则 2 的五值表 + 双向四格存在性判据 + §2.2 `link_status VARCHAR(16)` |
| **M3** | `dataset_version` **冻结 + 复算入口**（换口径重跑后两版并排可取） | ❌ **未实现** | **§8.2 新增**：`research_direction_variable.result_version` + `research_direction_version_pair` 两版并排契约。**这不是"再加一列"，而是"审计的更正 26 那种事不会在平台上重演"的唯一机制** |
| **M4** | 四元组版本列**强制非空** | **已落地**（`algorithmVersions()` 在用，DDL 四列齐全） | §4 复用 `ManifestService.algorithmVersions()`（注释本身强调「必须带 `window_rule` 与 `baseline_rule`」）+ §2.3 四列 NOT NULL |
| **M5** | **分布形态断言层**（第三拦截层，F1–F7 每类一条注入断言） | ❌ **未实现** | **§8.2 新增**：断言层与 `DegenerateValueDetector` 不是一回事——后者是**体检**（事后看值形态），前者是**拦截**（写入时报警）。D5 的主表就是「7 类失效 × 3 层拦截」，**第 3 层现在没有代码** |
| **M6** | 拒算**可解释**（`MIN_GROUP_N=10` 触发须输出原因 + 替代量） | **已落地**（`MIN_GROUP_N` 在 `com/ccr/stats/HypothesisTest.java:160`，`ChartController` 在用） | §3.3 的 400 响应契约 + §4 复用 `HypothesisTest.MIN_GROUP_N`（不另写常量） |
| **M7** | Table 1 **保住 SMD + Wilson + `descriptivelyOnly`** | ⚠ **已实现、未强制**（代码在 `HypothesisTest` 一侧，**方向模块的报告入口不调用它**） | **§8.2 新增**：这三样是**已实现**的东西（v4 M7 标注「已有，须保住」），本设计的风险不是"没做"，是**"方向模块的报告入口绕过了它们"**。必须在 §3 的 report 接口上强制声明 |
| **M8** | **整点占比体检器**（一行命令出"这列能不能当间隔用"） | **契约已覆盖；代码零落地**（该类与 `near_zero_variance` 均 0 命中） | §4 `DegenerateValueDetector` 第 ③ 条查询 + **判定顺序必须先整点占比后方差**（§3.1 已写理由） |
| **M9** | **人工批检测器**（三条判据） | **契约已覆盖；代码零落地**（`manualBatchDetected` 0 命中） | §4 `LinkStatusService.manualBatchDetected` + §8.3 的三条判据补正（**须用审计 §0.6 末的三条并列，不是"批号不在 `job_etl_task` 里"这一条**） |
| **M10** | 纳排漏斗**四类自洽**（6,623→4,855→2,119→1,807） | ⚠ **已实现、未展示**（`CohortFunnel.consistent()` 已存在，**方向卡片不展示漏斗**） | **§8.2 新增**：本设计 §4 只复用了 `CohortFunnel.consistent()` 的**判断形式**，但方向卡片**没有任何一处展示这个漏斗**。D10/D4 的样本量那一行现在只能人肉写 |
| **M11** | **两院并排报告**（`SITE_ID` 恒保留、禁止「合计」行） | ⚠ **缺一条 `assert`**（不是没实现，是**允许被绕过**） | **§8.2 新增**：本设计 §3 的 report 接口**没有 `site_id` 强制约束**，而 v4 §4.4 已判定「两院不可合并」有 6 条判据。**一张能合并的报表 = 一个会写错的标书** |
| **M12** | **300dpi 导出保住**（`pHYs`=11811 px/m、288×216pt→1200×900px） | ❌ **未实现** | **§8.2 新增**：本设计完全没有导出契约。v4 已裁决「有」（T5.4 ✅、**6 个 `@Nested`**，不跟 javadoc 的"五个"） |

**覆盖统计（逐项点名、三分标注，不给概括）：✅ 6 项 / ⚠ 3 项 / ❌ 3 项。**
- **✅ 6 项（契约已覆盖）**：M1、M2、M4、M6、M8、M9 —— **但代码实测只有 M4、M6 落地**（见本节开头更正表）
- **⚠ 3 项（已实现、未强制）**：**M7**（SMD / Wilson / `descriptivelyOnly`——代码在 `HypothesisTest`，方向模块入口不调用）、**M10**（`CohortFunnel.consistent()` 已存在，方向卡片不展示漏斗）、**M11**（report 接口缺 `site_id` 约束，**允许被绕过**）
- **❌ 3 项（未实现）**：**M3**（`dataset_version` 冻结）、**M5**（分布形态断言层）、**M12**（300dpi 导出）

> **⚠ 为什么必须三分而不是两分**（team-lead 2026-11-07 裁决理由，我照抄并收下）：**M7 / M10 / M11 的"已完成程度"与 M3 / M5 / M12 完全不同——前者是"东西已在代码里、只是入口没强制"，后者是"真的没有"。** 混成一类 ❌ 会重犯 §8.1 自己定的"不给概括"的错：**把"少一句 `assert`"和"要写一个新服务层"标成同一档，读者要么低估前者（以为都要三个月）、要么高估后者（以为都只差一行）。**
>
> **三类各自的正确表述（总纲引用本表时必须用这套词，不得互换）**：
> | 标注 | 唯一合法表述 | 不得写成 |
> |---|---|---|
> | ✅ | **已覆盖** | — |
> | ⚠ | **已实现、未强制 / 未展示 / 缺一条 `assert`** | **"已完成"**（← 这一句会让 M11 永远不被排期） |
> | ❌ | **未实现** | "缺口"、"待补"（太软，看不出要写新代码） |

> **⚠ 这 6 项（⚠3 + ❌3）必须落到行，不能用"大部分已覆盖"这种概括**（审计 §9.3 的教训——用一句概括覆盖它没覆盖的范围）。**`grep` 实测本设计正文（**本节新增之前**，即 v2 交付原稿）的关键词出现次数：`dataset_version` **0** 次、`SMD` **0** 次、`Wilson` **0** 次、`descriptivelyOnly` **0** 次、`SITE_ID` **0** 次、`300dpi` **0** 次、`pHYs` **0** 次。** 七个关键词全为 0 ⇒ **这 6 项不是"覆盖得薄"，是"一个字都没有"。**
>
> **为什么这 6 项会一起漏掉，而不是零散漏掉**（这是本节最该留下的一句话）：**它们全部属于「报告形态」，没有一项属于「数据可得性」**。审计 v2 问的是「数据能不能支撑这个方向」，识别策略 v4 问的是「算出来的东西能不能被验收」。**前者靠查库，后者靠写导出与约束**——而本设计是照审计写的，所以凡是"审计里没提过"的判据，本设计一律没有。**与 §0 同一个病：判据分散在两份文档里，两份各自都自洽，合起来才看得见缺口。**

**6 项（⚠3 + ❌3）的补齐归属（不含含糊"后续补"）**：

| 缺口 | 三分标注 | 性质 | 是否属本模块职责 | 处理 |
|---|---|---|---|---|
| M7 SMD / Wilson / `descriptivelyOnly` | **⚠ 已实现、未强制** | 已实现，但方向模块绕过 | **是（只需在入口强制，不需重写）** | **§8.2 给 report 接口的必填声明** |
| M10 纳排漏斗 | **⚠ 已实现、未展示** | 已有 `CohortFunnel`，方向卡片未展示 | 是 | **§8.2 给卡片字段** |
| **M11 两院并排** | **⚠ 缺一条 `assert`** | report 接口缺 `site_id` 约束 | 是 | **§8.2 给接口签名 + 一条禁止测试。⚠ 排期上必须在"任何对外出数之前"**（见下） |
| M3 `dataset_version` 冻结 | **❌ 未实现** | 表结构（加两列 + 一张版本对表） | 是 | **§8.2 给契约，Phase 4 实施** |
| M5 断言层 | **❌ 未实现** | 服务层（写入前拦截，非查询时体检） | 是 | **§8.2 给三层的调用位置，Phase 4 实施** |
| M12 300dpi | **❌ 未实现** | 导出层，本模块完全未触及 | 是 | **§8.2 给"不降级"的验收方式** |

> **M11 为什么必须排在最前、且不能与其余五项并列**（team-lead 2026-11-07 裁决，这句话建议总纲原样引用）：
> **「一张能合并的报表会让整份标书写错，而这种错不会报错，只会被认为『更有代表性』。」**
>
> 它同时满足三个"优先做"的条件，其余五项都不满足全部：
> 1. **成本最低**（一条 `assert`，不需要新表、新服务、新导出）；
> 2. **做错的代价最高**（整份标书；且**不报错**）；
> 3. **不报错的错正好是 D5 的全部研究对象（静默失效）**——**一个允许"合计"行的报表，就是把静默失效制度化了。**
>
> 所以 §7 落地顺序里 M11 排第 7 步（紧接原有 6 步之后、任何对外出数之前），**不是排进"三个月后补"。**

## 8.2 六项未落实的落地契约（Phase 3 要"可判定"，本节给"判定条件"）

> **本节只写"必须满足什么"，不写"怎么实现"**——与 v4 §5 同一条原则。每一项都给出**一条可以写成测试的判据**，否则 Phase 4 交出来的东西无法验收。

**（1）M3 `dataset_version` 冻结 + 复算入口**

```sql
-- 加到 research_direction_variable：结果属于哪一个冻结版本
result_version   VARCHAR(32) NOT NULL,   -- 例：kdigo_2012|win=48h|bl=min7d|v1
result_frozen_at TIMESTAMP   NOT NULL,   -- 该版本结果冻结时刻
```

```sql
-- 新表：两版并排（换口径重跑后必须能同时取到旧版）
research_direction_version_pair(
  direction_code, version_a, version_b, metric_key,
  value_a DOUBLE, value_b DOUBLE, delta DOUBLE, delta_pct DOUBLE,
  comparable TINYINT,              -- 两版分母口径是否同一 scope，0 = 不可算 delta
  created_at
)
```

**验收判据（是/否）**：换 `window_rule` 重跑一次后，`GET /api/research/directions/{code}/versions?metric=` 返回 **≥2 行且 `version_a ≠ version_b`**，且旧版本**不被覆盖删除**。**任一版结果被新批覆盖、导致两版不可并排 ⇒ 验收失败。**

> **为什么这条比"再加一列"重要**：审计**更正 26** 就是「换批重跑后旧值没作废机制」直接造成的（`audit-snap.txt` 的 `LIMIT 5` 与 `etl-task-check.txt` 的 `LIMIT 40` 两套数字并存，两套都自称实测）。这个机制一旦不存在，**审计里已经犯过一次的错，平台会原样再犯一次**，而且这次是自动化的、更快。

**（2）M5 分布形态断言层（第三拦截层，与体检器不是同一件事）**

**必须区分两个东西 —— 这是本节最容易做错的地方**：

| | `DegenerateValueDetector`（体检） | **断言层（拦截，M5 要求）** |
|---|---|---|
| 时机 | 查询完成后，给看板标橙/红 | **写入 `derived_*` 之前**，不合格则拒绝写入 |
| 对象 | 单个变量的值形态 | **F1–F7 七类失效模式**（每类一条） |
| 失败后果 | 标风险，仍可查 | **数据不进库** |
| D5 里的角色 | 展示 | **7 类失效 × 3 层拦截矩阵的第 3 层** |

**三层的调用位置（这是"实现位置"但我只给层级，不给代码）**：
1. **第 1 层 = 前置对账**：`requiredPredecessors()` 前置任务未成功则不跑（**已存在，且正是它造成 38 次零成功**）；
2. **第 2 层 = 对账等式**：`分子 + 过滤 + 隔离 = 分母`，不等即 `failed`（**已存在**，`audit-fix16` §3 里 8 条 `对账未通过` 全是这一层触发的）；
3. **第 3 层 = 分布形态断言**：**不存在**。必须新增，至少对 F1–F7 每类一条可注入的断言。

**验收判据（是/否）**：注入 7 类失效各一例，**7 条断言必须各自报警，且 D5 的矩阵第 3 列由 `—` 变为有检出**。**任一类注入后无报警 ⇒ 验收失败**（因为 D5 的结论就是"失效能不能被 3 层检出"，第 3 层空的等于主表少一列）。

**（3）M7 SMD / Wilson / `descriptivelyOnly`（已实现，必须防"绕过"）**

这三样**已经是实现过的**（v4 M7 原文标注「已有，须保住」）。本模块的风险**不是"没做"，是"方向模块的报告入口绕过了它们"**。

**验收判据（是/否）**：
- report 接口的响应对每个 Table 1 单元格**必带** `{smd, wilsonLo, wilsonHi, pValue, descriptivelyOnly}` 五字段；
- **`descriptivelyOnly=true` 时 `pValue` 必须为 `null`**，且前端**不得渲染 p**；
- **`n < MIN_GROUP_N` 时不得返回 p**（复用 `HypothesisTest.MIN_GROUP_N`，不另写常量）。

> **为什么"绕过"比"没做"更危险**：没做会被 review 发现；绕过是**同一个页面上一半表格有 SMD、一半没有**，而读者只会看有数字的那一半。**D2 三次换主线全因"覆盖率合格但分布退化"，而 SMD 正是让退化显形的那个量。**

**（4）M10 纳排漏斗四类自洽（已有逻辑，卡片未展示）**

```sql
-- 方向卡片必须展示的漏斗（四类自洽）
-- 起点 → 每步排除（带原因码）→ 终点；每步满足：上一步 = 本步 + 排除
```

**验收判据（是/否）**：卡片 `sample_funnel` 字段返回 **≥4 步**，且 `CohortFunnel.consistent()` 返回 `true`；**A 院标准漏斗必须复现 `6,623 → 4,855 → 2,119 → 1,807` 四个数，逐步可对**。**任一步不自洽、或卡片只有"最终 N"没有中间步 ⇒ 验收失败。**（"只有最终 N"正是标书里最容易被审稿人问住的那一处：**你的 N 是怎么来的，答不上来。**）

**（5）M11 两院并排（`SITE_ID` 恒保留、禁止「合计」行）**

```java
// report 接口签名（强制性，不是可选参数）
ReportResponse build(Long directionId, @NotNull SiteScope scope);  // scope ∈ {A, B, BOTH_SIDE_BY_SIDE}
```

**三条验收判据（是/否）**：
1. `scope=BOTH_SIDE_BY_SIDE` 时，响应**每行必带 `siteId`**，不得缺省；
2. 响应中**不存在** `siteId in {ALL, TOTAL, 合计}` 的行 —— **写成一条断言测试，出现即红**；
3. 任何聚合量必须带 `denominatorScope + hospital`，**不允许跨院相加**。

> **这一条为什么必须写成测试而不是写成规范**：v4 §4.4 给了 6 条"两院不可合并"的判据（队列窗不同、数据存在性不同、结局结算不同、同名列含义不同、编码体系可能不同、记录密度不同）。**6 条判据靠人守一定失守，靠一条 `assert` 不会失守。** 而且"合计"行最容易被当成"更有代表性"——**它恰恰是最没有意义的那一行。**

**（6）M12 300dpi 导出不降级**

**v4 §0.0 已裁决"有"**（T5.4 ✅ 2026-11-07，`ChartExportGuardTest` **16 例 / 6 个 `@Nested`**，两条契约：`pHYs` = 11811 px/m 与 288×216pt → 1200×900 px）。**按 v4 §0.0 写"有"，不要跟 `ChartExportGuardTest` 的 javadoc 写"五个 `@Nested`"——实际是 6 个，代码注释陈旧。**

**验收判据（是/否）**：本模块新增的任何图表导出路径，`ChartExportGuardTest` **6 个 `@Nested` 全绿**、`refusesBelowTargetDpi` **仍拒绝低于 300 dpi**。**若为赶工用截图或降 dpi ⇒ 验收失败**（v4 §5 第 4 条「不得做」明写）。

## 8.3 M9 人工批检测器：三条并列判据（v1 的判据会判反，必须整条替换）

> **这一节是"已覆盖"这个结论的前提**。§8.1 把 M9 标为 ✅，**但那次打勾容易看漏一件事**：本模块**有** `manualBatchDetected` 这个方法，**但它的判据是错的**。**"有这个方法"不等于"判据对"** —— 如果把 §8.1 的 ✅ 当成"这块做完了"，平台上线后会把**唯一一个真正的人工批判成调度批**。**这正是"覆盖率合格 ≠ 变量可用"的同一个形态：有一个字段 ≠ 那个字段是对的。**
>
> **⚠️ 上面这句在 2026-11-09 实测后必须再降一级**：**`manualBatchDetected` 在 `src/main` 里 0 命中，`LinkStatusService` 这个类也不存在**。所以真实状态不是"有方法但判据错"，而是**"判据想清楚了，方法还没写"**。**这两件事的后续动作完全不同**：前者是改判据（改几行），后者是从零写一个类 + 新建 `link_status` 列 + 改接口（差一个量级）。**本节关于"判据会判反"的整段论证仍然有效且必须保留**——它决定的是"写的时候该用哪条判据"，而不是"已经写好了没有"。

**v1 判据为什么恰好判反（审计 §0.6 ③ 原文）**：v1 用的是「批号不在 `job_etl_task` 任何记录中 ⇒ 人工批」。但本库的批号有**两类**都在 `job_etl_task` 里查不到：
- `full-20261101` / `prod-20261101` / `lis-verify-20261101`（9 张表）—— 确实不在（**这一半判对了**）；
- `20261106225000`（`derived_fluid`）—— **归一化成 `20261106` 后命中了调度批号**，于是被判成"调度批"，**而它才是唯一真正的人工批**。

**⇒ 只用批号一条判据，会把 9 张"半自动装载"和 1 张"纯人工装载"混成两类，且正好分错边。**

**正确判据（三条并列，任一成立即判人工批；来自审计 §0.6 末，`audit-fix19` §1–§3）**：

| # | 判据（代码可判，非人工填） | 依据 | 实测落点 |
|---|---|---|---|
| **1** | 该表 `load_batch` **带非日期前缀**（`full-` / `prod-` / `lis-verify-`）**或长度 ≠ 8** | 调度侧只产生 8 位日期批号（`SELECT DISTINCT load_batch FROM job_etl_task` 实测仅 4 个，全部 8 位） | `full-20261101` / `prod-20261101` / `lis-verify-20261101` |
| **2** | 该表 `create_time` **早于**同名任务的最早 `start_time` | 数据不可能由尚未运行的任务产出 | `derived_sofa/kdigo/apache2` **早 3 天**（−265,865 s） |
| **3** | 该表 `create_time` **晚于**同名任务唯一一次运行的 `end_time`，**且该次运行 `failed`** | failed 任务不产出数据；晚于其结束时刻的写入只能来自非调度通道 | `derived_fluid` **晚 9 小时 3 分**（+32,569 s） |

> **判据 1 是最稳的**（一次 `SELECT DISTINCT load_batch` 就够，不依赖时间戳精度与时钟一致）；判据 2/3 专门用于 `load_batch` **恰好是 8 位**的漏网情况。**三条必须并列实现，不能"先用判据 1 兜住大部分"**——因为判据 1 兜不住的那一张（`derived_fluid`）恰恰是唯一真正的人工批。

**验收判据（是/否）**：把本库 9 张 fact/derived 表逐张喂进去，**输出 10/10 判为人工批**（9 张走判据 1、`derived_fluid` 走判据 3）；**若 `derived_fluid` 被判成「调度批」⇒ 验收失败**（= 仍在用 v1 判据）。**再加一条反向测试**：把 `derived_sofa` 的 `create_time` 人为改成晚于 `20261107` 批次，**必须由判据 2 判出"早于任务"这一档的相反情况**——即判据 2 与 3 是**两个方向**，不能只实现一个。

**断言失败时的 message 必须带 32,569（这条是判据本身，不是提示文案）**：

```java
// 测试断开言（伪码）—— message 里必须出现 32,569
assertEquals(SNAPSHOT_MANUAL, svc.status("derived_fluid"),
    "derived_fluid.create_time = 2026-11-06 22:54:05，比 etl_derived_fluid 唯一一次运行 "
  + "(2026-11-06 13:51:16, failed) 晚 32,569 秒（9 小时 3 分）。"
  + "failed 任务不可能在其结束 9 小时后产出数据 ⇒ 本批必为人工批。"
  + "若此处判成 snapshot_scheduled，说明仍在用 v1 判据「批号不在 job_etl_task 里」，"
  + "而 20261106225000 归一化后命中 20261106 —— 判据方向反了。");
```

> **为什么 32,569 必须进 message 而不是只写在文档里**：**它不是"晚了一点"，是"晚于一次失败运行 9 小时后还有数据"——这个时间差本身就是"数据不可能来自那次失败"的证明。** 测试红的时候，修的人第一眼需要的是这个差值，而不是回来看文档。**把判据的锚点写进断言，等于让测试自己承担解释职责**；只写在文档里，文档会被跳过，而跳过后最可能的动作是"把期望值改成 `snapshot_scheduled` 让它变绿"——**那就把这条测试变成了掩盖这个 bug 的工具**。

> **⚠ 平台侧第一条验收纪律（team-lead 2026-11-07 升格，写在此处作为全文档的引用点）**：
> **「`manualBatchDetected` 存在 ≠ 人工批判据对。方法与判据是两件事：方法存在只证明"有个地方在判"，不证明"判的方向对"。」**
>
> 这一条之所以是**第一条**而不是其中一条，因为它是本项目三次同型错误的收口形态：
> 1. **覆盖率合格 ≠ 变量可用**（97.4% 覆盖，方差近零 → 伪变量）——计量层面；
> 2. **断言/字段存在 ≠ 断言/字段对**（`link_status` 有 `absent` 但定义错 → D8 判死）——判据层面；
> 3. **方法存在 ≠ 判据方向对**（`manualBatchDetected` 有，但判反）——**实现层面**。
>
> **三次的共同点：界面上都有一个"看起来完成了"的东西，而它掩盖了一个反向的错误。** 所以验收时不能问"这个功能有没有"，必须问「**这个功能在反例上会输出什么**」。


---

## 9. 这个模块对审计本身的反哺（为什么它不是"配套工具"）

写到这里需要说清一件事：本模块**不是**把审计结论搬进数据库就完事。它有一条反向价值——**把审计里靠人肉守的纪律变成代码强制，从而让下一次审计不必再犯同样的错**。

审计 29 条更正里，有 **6 条的根因是「口径没有被字段约束住」**，而不是「查不出来」（v2.4 由 5 条增至 6 条）：

| 根因 | 审计里的表现 | 本模块怎么强制 |
|---|---|---|
| 分母不可比 | D3 的 42% 分母是 6,623，D2 的 97.4% 分母是 3,351，界面上看着可比 | `denominator_scope` + `denominator_n` 必填，`UNIQUE` 键含 `hospital` 与 `cohort_window` |
| 估计值冒充精确值 | v2 初稿把 16 张源表 `TABLE_ROWS` 标为精确，偏差 −25.2% | 原则 4，`link_evidence` 含 `TABLE_ROWS` 即抛错 |
| 批次混淆 | 不带 `load_batch` 的 `COUNT(*)` 虚增 5.03× | `load_batch NOT NULL` + `batch_scope` + 前端红角标 |
| 覆盖率达标但不可用 | 「间隔」97.4% 覆盖、方差近零 | `degenerate_risk` 四值 + `hhmm_share` 列 + 必跑检测（不可开关） |
| 旧值不失效 | SOFA 完整度两套互斥数字并存（更正 13） | `stale` 检测 + `measured_at` vs 最近成功批 `end_time` |
| **同名同值不成立（v2.4 新增）** | D7 的「CRRT 使用率」有四个都对但不同口径的分母（572 / 569 / **566** / 423），差 153 停留 | **`denominator_rule` 列**（`module_item_stay` / `crrt_record_stay` / `row`），与 `denominator_scope` 分开存 |
| **流被当快照（v2.4 新增）** | `patient_tube_record_item_history` 两天涨 64 万行（1,850,372 估计 → 2,499,475 实测），十分钟内又 +7 | **原则 5**：`measured_at` NOT NULL + `probe_ref` 成对 CHECK + `source_is_live` 列 |

**反过来，本模块有三个事做不到，必须由探针侧承担**，否则平台会显示「数字很精确但来源是错的」：

1. **`src_patient_id` 装的是源停留号，不是患者号**（对 `dim_stay.src_stay_id` 命中 A 3,122/3,152、B 2,598/2,603；对 `patient_id` 命中 **0**）。这是**语义错误，不是覆盖率错误**——平台拿不到这个信息，只能由 `VariableCatalog.GRAINS` 里把键列写死。建议把 `stg_tube_record.src_patient_id` 在目录里重命名为 `src_stay_id` 语义别名，否则每个读它的人都会先踩一次。
2. **`del_flag = 2`（已拔管）在实测数据里不存在**。v1/v2 的「0/1/2」出自 `StgMappings.tube()` 注释，实测源两表只有 `{0,1}`、STG 单批 **100% 为 0**。平台侧若按 `{0,1,2}` 建取值域断言，**永远不会触发**（等于没有断言）。~~本模块的 `degrade_action` 只能写「拔管终点当前无观测载体，须先查 `patient_tube_record_item_history`（1,850,372 行）」，但**这个终点到底能不能做，取决于探针 P4 的结论**，平台说了不算。~~
   > **【v2 同步说明：这一段已被审计 P4 实跑推翻，本文档 v1 的判断是错的】** 上一句说「须先查 history 表」，暗示 history 里可能有拔管事件。**实测没有**：history **2,499,475 行 / 3,166 停留**，`tube_item_code` 只有八类观察项（`刻度/通畅/性状/颜色/臂围/型号/深度/引流`），**无 `take`/`draw`/`end` 任何编码**，`record_value` 含「拔/撤/脱」的行 **= 0**；另外 **6 张导管专用子表精确全为 0 行**（含名字最像的 `patient_tube_drawing_record`「拔管记录」）。
   > **更正后的正确写法**：`degrade_action` 应写「**拔管终点唯一载体是 `patient_tube`（78 列主档）的七列，但该表 `stg_patient_tube` 在目标库不存在——整表从未进 STG**」，`gap_class` 为 **G7（有源、没加工）**，不是 L 类。
   > **对平台的含义（这条比结论本身更重要）**：`link_status` 的推导**必须能表达「表在源库有、在目标库没有」这一档**，否则这类 G7 缺口会被错记成 `absent`（= 源里没有），从而让 D8 从黄变红。本文档 §1 原则 2 的五值里，`absent` 的定义曾是「表不存在**或** `COUNT(*) = 0`」——**这个定义会把「目标库没这张表但源库有 43,624 行」错判成 `absent`**。v2 修正：`absent` 只用于「**源库也没有**」，目标库没有而源库有 ⇒ 必须落到 `G` 类缺口并给出 `gap_code`。
3. **各 STG 通道的桥接命中率不一致**（导管 A 99.0%、B 99.8%），差异来源未知（是否与 A 院 `src_stay_id` 采用 32 位 hash、B 院用 19 位数字串有关）。本模块的 `Denominator_n` 只能如实呈现差异，**不能解释差异**。这需要探针 P7。

> **【v2 同步说明】本章还有一处判断需要收回**：v1 说「三个事做不到必须由探针侧承担，其中第 3 条需要探针 P7」。**P7 已跑完**：`patient_tube.patient_id` 命中 `dim_stay.src_stay_id` **3,287/3,326 = 98.8%**、命中 `dim_stay.patient_id` **1**、命中 `dim_encounter.in_hospital_no` **1**（`audit-fix22` §3）⇒ **桥接键已确认是「停留号」语义，且两条通道（`stg_tube_record.src_patient_id` 与 `patient_tube.patient_id`）同构**。所以「差异来源未知」这句在导管通道上已经不成立。**但平台侧仍应把键语义写进目录**：建议在 `VariableCatalog` 里把 `src_patient_id` 标注为 `src_stay_id` 语义别名——这一条 v1 判断正确，保留。
>
> **【v2 同步说明】另有两条 v2.4 新增内容必须并入本模块的字段设计，否则平台会重现同类错误**：
> ① **D7 的分母有四个都对但不同口径的数**（572 不过滤 / 569 落维表 / **566 加队列窗** / 423 上机登记）。⇒ `denominator_scope` 这个字段不够用，必须再细分 `denominator_rule`（`module_item_stay` / `crrt_record_stay` / `row`），否则界面上「CRRT 使用率」会在 12.6% 与 16.9% 之间摇摆而看不出为什么。
> ② **`is_not_plan_extubation` 实测 158 行 / 120 停留**（v1/审计 v2.3 曾写 132 例，是队列内口径；全表 158）。⇒ 灌基线时要用全表值与队列内值两个数，`cohort_window` 列区分。

**结论**：本模块的价值上限是「把已经查清的事固化下来并实时更新」，下限是「让人以为所有事都查清了」。**防下限的办法就是在每条覆盖率行强留 `probe_ref` 与 `measured_at`**——只要这两个字段在，界面上的每个数字都能被追回到某一行留档输出，包括追回到「这个数是探针写错了」。这是原则 3 存在的真正理由（v2.4 又把它升为**原则 5 的成对 CHECK 约束**，因为源表是流，光有字段没有强制等于没有）。

---

## 10. v2 同步说明：本文档与审计的版本对应关系

> 这一节存在的目的不是致谢，是**留一份「哪一版审计对应哪一版设计」的对照**。原因很实际：审计在 24 小时内从 v2 走到 v2.4（713 行 → 1,093 行，更正 17 → 29 条），而本文档 v1 写于 v2.1 时点。**如果下一轮审计再改，本文档若不同步，平台就会按旧判据灌基线数据。**

| 本文档版本 | 对应审计版本 | 关键差异 |
|---|---|---|
| v1 | v2.1（713 行 / 23 条更正） | 四原则；`degenerate_risk` 三值；`absent` 定义「表不存在或 0 行」 |
| **v2（本版）** | **v2.4（1,093 行 / 29 条更正）** | **五原则（+原则 5 流/快照）；`degenerate_risk` 四值（+`scheduled_backfill`）；`hhmm_share` 列；`denominator_rule` 列；`source_is_live` 列；`absent` 拆出第五值 `absent_in_target`** |

**v2 同步时发现本文档自身有 3 处判断被审计推翻，已逐条更正并保留原句（划删除线）**：

| # | 本文档 v1 的说法 | 审计 v2.4 实测 | 若不同步会怎样 |
|---|---|---|---|
| 1 | `del_flag` 那条：拔管终点「须先查 `patient_tube_record_item_history`（1,850,372 行）」 | history **2,499,475 行里无任何拔管事件**；6 张导管子表精确全 0 行；唯一载体是 `patient_tube` 七列，而 `stg_patient_tube` **目标库不存在** | 平台会把 D8 的 `link_status` 记成 `absent`（= 源里没有）⇒ **D8 从黄变红，一个能做的方向被判死** |
| 2 | `absent` 定义为「表不存在**或** `COUNT(*) = 0`」 | 这个定义**分不出「源里没有」（L）与「目标库没搬」（G）**，而 D8 正是后者 | 同上，且会把 §0.3 的整条 L/G 纪律在代码里重犯一遍 |
| 3 | 「各 STG 通道桥接命中率差异来源未知，需要探针 P7」 | **P7 已跑完**：两条通道同构（`patient_tube.patient_id` → `dim_stay.src_stay_id` 命中 3,287/3,326 = 98.8%） | 会继续把「键语义」当未解之谜，而它已确定是「停留号」 |

**还有一条不是"被推翻"而是"新增必须落字段"的**：审计 v2.4 的 D7 分母四口径（572 / 569 / **566** / 423）——这不是错误修正，是**「同一个 metric 有多个正确但不可互换的分母」这个现象第一次被实测出来**。所以本模块必须加 `denominator_rule`，否则平台会在设计阶段就把这个坑固化进表结构里。

## 10.1 与 v4「识别策略」的对应关系（本版新增的第二条上游线）

> **上面整张表只对了一条上游线（审计 v2）。本版实际有两条：数据侧依审计 v2.4，验收侧依识别策略 v4。** 这个事实本身值得留档，因为**只对一条线写出来的设计，缺的恰好是另一条线的那一层**（§8.1 的 6 项缺口全是这么漏的）。

| 本文档章节 | 上游出处 | 性质 |
|---|---|---|
| §1 原则 1–5、§2 表结构、§3.1 覆盖率看板 | 审计 v2.4（§0.1–§0.6、§2 矩阵、§5 更正） | **数据可得性** |
| §4 复用点、§5 页面 | 审计 v2.4 + 现有代码基线 | 数据可得性 |
| **§8.1 / §8.2 / §7 第 7–12 步** | **识别策略 v4（§5 的 12 项「必须有」+ 5 条「不得做」）** | **报告与验收形态** |

| 识别策略 v4 版本 | 对应时点 | 关键约束 |
|---|---|---|
| **v4（当前，952 行）** | 2026-11-07 | §5 的 **12 项 M1–M12**（本设计 v2 覆盖 6 项，见 §8.1）+ **5 条「不得做」**（本设计 §7「明确不做」已全部承接为 ❌ 条目）+ §4.4 的 6 条「两院不可合并」判据（对应 §8.2 的 M11 强制 `site_id`） |

> **口径冲突已裁决，此处只记结论**：`link_status` 的枚举档数在两份文档间曾不一致——v4 §5 M2 早期版本少于本设计的档数（少一档 `absent_in_target`），本设计 §1 原则 2 一开始即是五档。**team-lead 于 2026-11-07 裁决采用本设计的五值**（因为**少一档就分不出 L 与 G，而这是致命的**）；**v4 已由 `causal-analyst` 补齐至五值**（其 §5 M2 现明写「`link_status` 五值标记」并注明该档为后续补入）。**两份文档现口径一致，均以五值为准。**

**给下一轮的一句话**：**审计每升一版，本文档必须重新灌一次基线的 `degenerate_risk` / `hhmm_share` / `denominator_rule` 三列。** 这三列是本次同步里唯一「一旦填错、以后追不回来」的东西，因为它们记的是**变量在某一批数据上的形态特征**，而不是表结构——形态会随数据变，表结构不会。

**再加一句给 Phase 5**：**汇编时若要引用本设计的覆盖结论，必须引 §8.1 的 ✅6 / ⚠3 / ❌3 三分逐项表，不能引"大部分已覆盖"。** 因为那 6 项未落实里有 3 项（M7 / M10 / M11）是**"东西已存在、只是入口没强制"**（⚠ 档），**看起来最像"已经做完"，也最容易在汇编时被写成"已完成"**——**而这正是本标准档存在的理由：⚠ 不是 ❌ 的子类，是一个必须单独写清"差在哪一步"的状态。**

> **2026-11-09 追加（比上面这句更硬）**：**引用 ✅6 时必须同时写它的判定对象是本设计正文，不是代码。** 实测 `link_status` / `absent_in_target` / `gap_class` / `DegenerateValueDetector` / `manualBatchDetected` 在 `src/main` 与 `deploy/sql` 全为 0，**代码落地的只有 M4、M6**。**道理与上面那段完全相同**：⚠ 档"看起来像做完了"会被写成已完成，**✅ 档也一样**——只不过 ⚠ 档的错觉来自"东西在"，✅ 档的错觉来自"文档写了"。**前者骗过的是看一眼的人，后者骗过的是只读文档的人。**
