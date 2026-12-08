# 科研真实场景功能缺口 · 增量设计

> 版本：2026-12-08 · 架构师：高见远
> 范围：只做设计，**不改任何业务代码**。本文引用的每个代码事实都附文件路径与行号。
> 范围外：其余 Bug、定位类问题（已另行处理）。

---

## 0. 阅读须知：三个必须先接受的现状约束

在设计任何方案前，我先核实了三件会直接封死某些「看起来很自然」的实现的事实。**它们不是取舍，是硬约束**，方案必须绕开。

### 0.1 `dim_stay.stay_seq` 是死列，不能用来排「首次停留」

- DDL 有这一列：`deploy/sql/mysql/004_p1_dims.sql:84`、`deploy/sql/dm/004_p1_dims.sql:106`（`stay_seq SMALLINT`）
- **但全仓库没有任何一处写入它**：`CoreDimLoader.STAY_INSERT_COLUMNS`（`src/main/java/com/ccr/core/CoreDimLoader.java:63-67`）的 13 列里没有 `stay_seq`；`grep -rn "stay_seq\|staySeq" src/` 在 Java 侧零命中。

**后果**：任何「首次 ICU 停留」的定义都**不能**依赖 `stay_seq`，必须由 `in_depart_time` 现算。这是本设计里唯一必须新增的时间序表达式。

### 0.2 窗口函数不可用（MySQL 5.7 兼容是硬约束）

`TopicUnionService` 类注释 `src/main/java/com/ccr/web/topic/TopicUnionService.java:33-34` 原文：

> **为什么不用 `ROW_NUMBER()`**：仓库把 MySQL 5.7 兼容当硬约束，而窗口函数在 5.7 里不存在。

**后果**：「每位患者只保留一次」不能写成 `ROW_NUMBER() OVER (PARTITION BY patient_id ORDER BY in_depart_time)`。必须用**相关子查询 + `MIN()`** 的写法（见 §1.4.3），且该写法必须在 DM8 与 MySQL 双方言下都成立。

### 0.3 `ResearchQueryService.cohort` 的 `FROM` 被三处覆盖率查询共用

`ResearchQueryService.cohort` 里 `from` 字符串（`src/main/java/com/ccr/web/ResearchQueryService.java:397-400`）不只用于计数与取数，还被 `diagCovered`（:442-447）、`obsCovered`（:466-470）、`labCovered`（:471-475）三条 `SELECT COUNT(*) ... + from` 复用。

**后果**：如果把「分析单位/索引病例」实现成 `from` 的一部分（改 `FROM` 或加 `JOIN`），**三条覆盖率查询的分母会跟着一起变**，而它们的文案（`cohort.html:1719` 「本队列主要诊断覆盖 X/Y 条停留」）写死了「条停留」。这是本设计里最容易埋雷的一处，§1.4.2 给出规避方式。

---

# 缺口一：分析单位与索引病例

## 1.1 问题界定

研究者要回答的是「我的分母到底是几个人 / 几次住院 / 几条停留」。当前系统的状态是：

| 事实 | 位置 |
|---|---|
| `total` 是 `dim_stay` 行数（停留数） | `ResearchQueryService.java:413-416`，`SELECT COUNT(*) AS stays` |
| `patientTotal` 是 `COUNT(DISTINCT s.patient_id)` | `ResearchQueryService.java:414`，`:420` |
| 两者出自**同一条 SQL**（防自相矛盾） | `ResearchQueryService.java:402-415` 的注释明确说明 |
| 前端两个数并排显示，但**没有让用户选** | `cohort.html:2268-2288` 的 `countText` / `countUnit` |
| `cohort.html:2250` 注释已自陈「两者不是同一个量」 | —— |
| 漏斗分母固定是「`del_flag='0'` 且入科时间非空」的停留数 | `ResearchQueryService.java:603-607` |
| 漏斗逐级累加，末步必然等于 `total` | `ResearchQueryService.java:578-580`、`:619-631` |

**缺口的准确形状**：系统把「停留数」和「患者数」两个数都算出来了，但**没有把「用哪个当分母」这件事变成一个用户可声明、可复现、可进研究包的决定**。研究者在课题目的里写「首次入住 ICU」，系统不反对也不执行——它只会给出「1,306 条停留 · 1,183 例患者」，然后由研究者自己去论文里挑一个数写。

对脓毒症 / AKI / 机械通气这类研究，这不是显示问题：**分母选错，结论的方向都可能反**。

## 1.2 语义定义（本节是整份设计的地基）

### 1.2.1 分析单位三档

| 单位 | 键 | 去重口径 | 分母含义 |
|---|---|---|---|
| `stay`（ICU 停留） | `dim_stay.id` | 不去重 | 行数 = 停留条数 |
| `admission`（住院次） | `dim_stay.encounter_id` | 按 `encounter_id` 去重 | 住院次数 |
| `patient`（患者） | `dim_stay.patient_id` | 按 `patient_id` 去重 | 人数 |

**默认值必须是 `stay`，不能是 `patient`。** 理由：现有 `total` 就是停留数，漏斗分母也是停留数，三条覆盖率的分母还是停留数。默认值若改成 `patient`，所有存量课题、已出包、所有历史数字会在升级当天集体变样，而它们各自都「看起来正常」。

### 1.2.2 索引病例四档（`indexCase`）

| 取值 | 语义 | 适用范围 |
|---|---|---|
| `none` | 不取索引，每条符合条件的记录都算一行 | 任意单位 |
| `first_stay` | 该键下**按入科时间最早**的那条 ICU 停留 | 任意单位 |
| `first_eligible` | 该键下**先筛条件、再在命中者中取最早** | 任意单位 |
| `first_per_admission` | 每个住院次内最早的那条停留 | 仅 `patient` 单位有意义 |

### 1.2.3 最关键的一处：「先筛条件再取索引」vs「先取索引再筛条件」

这是本设计唯一一处**绝对不能含糊**的语义差别。两者给出不同的人：

设某患者有 3 次 ICU 停留：

| 停留 | 入科 | SOFA | 条件：SOFA ≥ 8 |
|---|---|---|---|
| S1 | 2024-01 | 4 | 不命中 |
| S2 | 2024-06 | 11 | 命中 |
| S3 | 2025-03 | 9 | 命中 |

| 策略 | 该患者是否入组 | 入组的是哪条 | 分母 |
|---|---|---|---|
| **先取索引再筛条件**（`first_stay`） | **否** | 索引 = S1（最早），SOFA=4 不命中 | 0 人 |
| **先筛条件再取索引**（`first_eligible`） | **是** | 索引 = S2（命中最早） | 1 人 |

**两者相差一个人，而这不是 bug，是两个不同的研究设计。** 真实文献里两种都存在：

- 「首次入住 ICU 的脓毒症患者」→ 先取索引再筛（`first_stay`）。研究问题是「首次 ICU 暴露」。
- 「入 ICU 后首次发生 AKI 的患者」→ 先筛再取索引（`first_eligible`）。研究问题是「首次发病事件」。

**设计决定：必须把这两者做成两个显式选项，不许合成一个，也不许由单位推断。**
理由：如果只给一个「首次」开关，系统必须替用户猜一个，而猜错的表现是「分母少了 30%」——页面上没有任何迹象能让人发现这个错误。只有把两种都摆出来、并且在 UI 上写清差别，用户才能核对。

### 1.2.4 多次停留的处理规则（`patient` 单位）

研究者明确问了：一位患者 3 次 ICU 停留时，选「患者」单位该取首次、取最重、还是随机？

**设计决定：默认取「按入科时间最早」，即 `indexCase=first_stay` + `unit=patient`，取该患者最早的那次停留。不做「取最重」，不做随机。**

理由分三层，每层都足以单独支撑这个决定：

1. **「取最重」会引入选择偏倚，且方向可预测。** 「最重」= SOFA/APACHE 最高的那次。用最高 SOFA 选出的患者，其 SOFA 分布必然高于真实人群，而 SOFA 正是这类研究最常见的结局预测因子。**它会把暴露与结局之间的关联人为放大**，而放大多少无法从数据本身看出来。KDIGO 同理。这不是「更保守」或「更激进」，是系统性偏倚。

2. **随机不可复现，而本平台的第一原则是可复现。** `research_project.cohort_filter` 的存在理由（`deploy/sql/mysql/015_research_project.sql:33-35`）是「同样的条件在不同时间跑出的队列不同，论文必须能复现当时那一批患者」。随机选一条则需要额外固定随机种子；即使固定了种子，`RAND()` 在 MySQL 与 DM8 的实现不同（后者不保证同种子同序列），双方言一致性会破。

3. **「首次」是唯一有临床共识的默认。** 首次暴露是队列研究的标准入组方式，STROBE 流程图也要求写清「如何处理同一患者的多次入组」。取首次既可辩护、又可复现、又与 `indexCase` 的 `first_stay` 共用同一个定义——**一个定义只出现一次**，不必为「患者单位」另写一套规则。

**但必须允许用户显式改成 `first_eligible`。** 理由见 §1.2.3：确有研究需要「先筛条件再取最早」。默认给可辩护的那个，不默认给另一个。

### 1.2.5 `admission` 单位的特殊约束

`dim_stay.encounter_id` 与 `dim_encounter.id` 对应（`deploy/sql/mysql/004_p1_dims.sql:78`、`dim_encounter` 定义在同文件 `:50-71`）。选 `admission` 单位时：

- 「每位患者只保留一次」**不适用**（一个患者本就可以有多次住院，那是这个单位的意义）。此时 `indexCase` 只能是 `none` / `first_stay` / `first_eligible`；传 `first_per_admission` 必须报 400，不能静默忽略——静默忽略会让用户以为「每住院只算一次」生效了，而实际是「每个住院都算了」。
- 反之，选 `patient` 单位时 `first_per_admission` 才有意义（它的语义是「该患者每次住院各取最早一条，再在患者层面合并」）。选 `stay` 单位时传 `first_per_admission` 同样报 400。

## 1.3 方案选项与取舍

### 方案 A：把分析单位/索引做成 `CohortFilter` 的新字段（**采纳**）

在 `CohortFilter` record 尾部追加两个字段（`analysisUnit` / `indexCase`），由 `CohortFilterParser` 解析、`CohortFilterSql` 编译。

**为什么采纳**：

- **口径自动跟着所有下游走。** `CohortFilterSql.compile` 有 9 个调用点（`DatasetBuilderService:176`、`Table1Service:105`/`:434`、`ChartService:109`、`VariableService:608`、`PackConsistencyChecker:1322`、`ResearchQueryService:389`/`:612`）。写进 `CohortFilter` 就等于写进这 9 处，**漏一处的风险从「人工记得改」降为「编译器提醒」**。
- **`filter_json` 天然携带它。** `research_project.cohort_filter` 与 `research_dataset.cohort_filter` 存的就是 filter_json 原文（`ProjectService:489`、`DatasetBuilderService:150`）。单位/索引进了 filter_json，就自动进了课题快照、数据集登记、研究包回显——**不需要给三张表各加一列**。
- **它就是筛选条件的一部分，不是另一套口径。** 用户的操作是「在队列页选了单位」，而队列页的产出物就是 filter_json。

### 方案 B：给 `research_project` / `research_dataset` 各加两列（**否决**）

**为什么否决**：

- **会出现「条件一处、口径另一处」的分叉**，而这正是本仓库反复在消灭的失效形态。`deploy/sql/mysql/032_project_cohort_batch.sql:16-21` 的注释已经写清了这条教训——批号无法靠 `cohort_filter` 自带，是因为它在 SQL 里不是 WHERE 的一部分；**而分析单位恰恰就是 WHERE 的一部分**，它比批号更适合进 filter_json。
- 漏斗（`/api/cohort/funnel`）与队列（`/api/cohort`）是两个接口、只收 `filter` 参数（`ApiController:119-131`、`:143-157`）。加列的话，漏斗要么不知道口径（分母错）、要么得多收一个参数（口径来源与队列不同源）。

### 方案 C：前端算（**否决**）

前端用 `rows` 去重算人数。**`cohort.html:2256-2258` 的注释已经写明为什么不能这么做**：`rows` 只是当前页（默认 50 条），算出来是「本页有几个人」，47 与 1,183 摆在一起没人看得出前者是错的。**同理，「首次停留」也不能在前端算**——那需要全量排序后取每组首条，前端拿不到全量。

### 方案 D：新增独立接口 `/api/cohort/by-unit`（**否决**）

**为什么否决**：会与 `/api/cohort` 并存两套条件解析。`ApiController:136` 的注释说得很直白——两个接口共用 `compileSteps` 才能保证「漏斗末步剩余必然等于队列 total」。再加一个接口就要再维护一次这个等式。

## 1.4 数据模型与 SQL

### 1.4.1 不新增表、不新增列

这是方案 A 的直接收益。`dim_stay` / `dim_encounter` / `dim_patient` 已有全部所需列（`patient_id`、`encounter_id`、`in_depart_time`）。**唯一需要新增的是一条时间序表达式**，写在 `CohortFilterSql` 里。

### 1.4.2 落到哪一层：WHERE 谓词，不是 `FROM` / `JOIN`

**这是本设计最关键的一处实现约束**，理由来自 §0.3。

`ResearchQueryService.cohort` 的 `from`（:397-400）被三条覆盖率查询复用。分析单位与索引病例**必须编译成 WHERE 谓词**，这样：

- 计数（`:412`）、取数（`:493`）、覆盖率（`:442`/`:466`/`:471`）**全部自动跟着变**，四条 SQL 的分母永远同源；
- `compile` 返回的 `Compiled` 结构（`CohortFilterSql.java:28-37`）不用改，`params` 顺序规则不变；
- 漏斗（`ResearchQueryService.funnel`）只需把 `compileSteps` 产出的条件列表**再加一步**（见 §1.4.5），末步仍必然等于 `total`。

**覆盖率文案必须同步改**：`cohort.html:1719` 写死了「条停留」，`cohort.html:1713-1714` 的注释也明确了这一点。单位切换后这个文案必须跟着单位走，否则会出现「覆盖 800/1000 例患者」这种量纲错误——而它看起来完全正常。

### 1.4.3 核心 SQL：双方言都成立的「取首条」

不能用窗口函数（§0.2）。用**相关子查询 + `MIN()`**：

```sql
-- ① 索引病例：first_stay / first_eligible（unit=patient 时按 patient_id 分组）
--    「该键下，入科时间最早的那条停留」= 不存在同键且更早的停留
NOT EXISTS (
    SELECT 1 FROM zing_ccr_db_prod.dim_stay s2
     WHERE s2.patient_id  = s.patient_id      -- unit=patient 时
       AND s2.del_flag    = '0'
       AND s2.in_depart_time IS NOT NULL      -- 与漏斗分母同口径（:605）
       AND s2.in_depart_time < s.in_depart_time
)
```

**为什么是 `NOT EXISTS(... 更早 ...)` 而不是 `s.in_depart_time = (SELECT MIN(...))`**：

- `MIN()` 写法在**入科时间并列**时会让该患者出现多行 → 队列人数凭空变大，且不报错。`NOT EXISTS` 在并列时两条都保留，同样会多行——**所以必须再加 tie-breaker**（见下）。
- `NOT EXISTS` 不引入额外列、不改变行粒度，与 `CohortFilterSql` 全类「只用 EXISTS，绝不 JOIN」的既有纪律一致（`:88-90`、`:135-137`、`:256-259` 三处注释都是这条）。

**tie-breaker（并列时必须确定性收敛）**：

```sql
AND ( s2.in_depart_time < s.in_depart_time
      OR ( s2.in_depart_time = s.in_depart_time AND s2.id < s.id ) )
```

`s.id` 是主键（`deploy/sql/mysql/004_p1_dims.sql:104`），唯一，故 `NOT EXISTS` 在并列时**恰好只留一条**。这与 `CohortFilterSql.orderBy`（`:590`）已有的 `, s.id ASC` tie-breaker 是同一套纪律。

**双方言**：本谓词只用到 `= / < / AND / NOT EXISTS / IS NOT NULL`，**没有方言分支**。这是刻意选的写法——`CohortFilterSql` 里所有需要方言分支的地方（`hoursSinceIn` `:437`、`losDaysExpr` `:541`、`nextDay` `:557`）都是因为用到了 `TIMESTAMPDIFF` / `DATE_ADD` 这类函数。不用函数就没有分支，也就没有「DM 侧静默丢条件」的风险（`deploy/sql/dm/015_research_project.sql:6-9` 记的正是这个教训）。

### 1.4.4 「先筛条件再取索引」的 SQL 形态

`first_eligible` 与 `first_stay` 的差别**只在 `NOT EXISTS` 子查询里有没有带上筛选条件**：

```sql
-- first_eligible：子查询里要带同一组筛选条件
-- 【为什么必须把条件在子查询里重写一遍，不能只在子查询里判时间】
-- 「先筛条件再取索引」的定义就是「在该键下、满足条件的那些停留里取最早」。
-- 若子查询不带条件，得到的仍是「该键下所有停留里最早的那条」，
-- 那与 first_stay 完全等价——两个选项就变成了同一个，
-- 而用户会以为自己在用两种不同的口径。
NOT EXISTS (
    SELECT 1 FROM zing_ccr_db_prod.dim_stay s2
     WHERE s2.patient_id = s.patient_id
       AND s2.del_flag   = '0'
       AND s2.in_depart_time IS NOT NULL
       AND ( s2.in_depart_time < s.in_depart_time
             OR ( s2.in_depart_time = s.in_depart_time AND s2.id < s.id ) )
       AND ( <把 compileSteps 编出的条件整体复制进来> )   -- ← 关键
)
```

**这一处的实现风险必须写清楚**：子查询里的条件片段是 `compileSteps` 编出来的，**带 `?` 占位符**。复制进子查询意味着 `params` 要按顺序追加第二遍，错位不会报错、只会把条件绑到另一个值上（`CohortFilterSql.java:400-402` 的注释已经警告过这个失败模式）。因此：

> **实现纪律：`first_eligible` 的参数列表必须是「外层 params + 子查询 params」的拼接，且子查询片段必须在 `compileSteps` 里就地生成（`Condition.fragments()` 与 `Condition.params()` 一一对应），绝不允许在 `ResearchQueryService` 里重新拼一遍条件。**

`compileSteps` 是条件定义的唯一来源（`CohortFilterSql.java:62-67`）——这条既有保证必须延伸到这个子查询上。

### 1.4.5 漏斗数字如何变化

漏斗（`ResearchQueryService.funnel` :592-664）逐级累加 `compileSteps` 的条件。分析单位/索引病例**必须作为漏斗的一个独立步骤出现**，而不是混进某一步。

**为什么必须是独立一步**：漏斗的语义是「这一步排掉多少人」（`ResearchQueryService:562-571`）。索引去重排掉的人**与任何一条临床纳排标准都无关**——它排掉的是「同一患者的第 2、3 次停留」。若把它混进第一条临床条件，用户会看到「年龄 18 岁以上排除 30 人」，而真相是那 30 人里有 25 个是重复停留、只有 5 个是年龄不符。**这会让「哪条标准砍得最狠」这个漏斗唯一的用途失效。**

漏斗的步骤顺序必须是：

```
基数（del_flag='0' 且入科非空）
  → 各条临床纳排条件（顺序不变）
  → 「分析单位/索引病例」（新增一步，标签见下）
  → 末步剩余 = 队列 total
```

**标签文案**（会原样进 STROBE 流程图，必须自解释）：
- `unit=patient, index=first_stay` → 「每位患者仅保留最早一次 ICU 停留」
- `unit=patient, index=first_eligible` → 「每位患者仅保留最早一次符合条件 ICU 停留」
- `unit=admission, index=none` → 「每次住院保留一条（按住院次去重）」
- `unit=stay, index=none` → **不产生步骤**（与现状完全一致，漏斗零变化）

**基数是否要跟着单位变？** 这是个必须明示的设计选择。

**设计决定：基数保持「全部可用停留」不变，去重作为最后一步出现。**

理由：漏斗的解释力来自「逐级累加、边际排除量」（`ResearchQueryService:569-571`）。若把基数改成「全部可用患者」（`COUNT(DISTINCT patient_id)`），前几步的「排除 N 人」就变成了混合量纲——「年龄排除 30」是按停留算的，「SOFA 排除 120」也是按停留算的，而基数是人数。**同一个漏斗里两种量纲，差额无法相加，`consistent()` 校验（`:638`）也会失去意义。** 去重放最后一步，漏斗全程同量纲，「各步排除之和 + 末步剩余 = 基数」这个恒等式继续成立。

## 1.5 接口契约

### 1.5.1 不新增端点，新增两个 filter 字段

`GET /api/cohort`（`ApiController:119-131`）与 `GET /api/cohort/funnel`（`:143-157`）的**签名不变**，新语义走 `filter` JSON：

```json
{
  "analysisUnit": "patient",
  "indexCase": "first_eligible"
}
```

**为什么走 filter 而不是新查询参数**：`filter` 会被原样存进 `research_project.cohort_filter`（`ProjectService:489`）与 `research_dataset.cohort_filter`（`DatasetBuilderService:150`）。新查询参数进不了这两个字段，课题与数据集就记不下口径。

### 1.5.2 Parser 校验规则（`CohortFilterParser`）

`KNOWN_FIELDS`（`CohortFilterParser.java:39-53`）必须加这两个字段——**不加会 400**（`:151-156` 的未知字段检查是硬报错，这是对的，不能为了兼容而放宽）。

| 规则 | 行为 |
|---|---|
| `analysisUnit` 缺省 | `stay`（与现状一致，存量 filter_json 零影响） |
| `indexCase` 缺省 | `none` |
| 取值不在枚举内 | 400，报文列出全部合法取值（照 `:312-313` 的既有写法） |
| `unit=stay` 且 `indexCase≠none` | **400**，明说「stay 单位已是最细粒度，无需索引去重」 |
| `unit=admission` 且 `indexCase=first_per_admission` | **400**，明说该组合无意义（§1.2.5） |
| `unit=patient` 且 `indexCase=none` | **400**（产品裁决 Q4），明说「选了患者单位就必须声明如何去重」；前端同时禁用该组合 |

**最后一条为什么从「允许 + 提示」改成「拦」**（2026-12-08 产品裁决 Q4）：`unit=patient` 的含义是「分母是人数」，而 `index=none` 的含义是「不去重、每条停留各算一行」。两者组合时，**「分析单位」这个名字承诺的东西与实际算出来的东西不一致**——用户选了患者单位，分母却仍是停留数。这等于把口径决定权交给系统默认，而默认是什么恰恰是本缺口要消灭的东西。

### 1.5.2.1 `isEmpty()` 必须包含单位与索引（**实现前必读**）

`CohortFilter.isEmpty()`（`CohortFilter.java:303-320`）是「有没有筛选条件」的**唯一判据**，被 6 处消费，其中一处会造成静默错误：

| 调用点 | 行为 | 若单位/索引不进 `isEmpty()` 的后果 |
|---|---|---|
| `VariableService.java:600` | `if (f.isEmpty()) return new Scope(..., Compiled("", List.of()), true)` | **直接返回空 WHERE**，即全库 |
| `WhereCheck.java:116` | 走空条件分支，比对 manifest 的 `(无附加条件)` | 「按患者去重的包」与「全库包」被判成一致 |
| `ResearchQueryService.java:675`、`:819`、`:823` | note 文案说「未设置筛选条件」 | 与实际口径矛盾 |
| `ChartService.java:130`、`PackBuilder.java:505`/`:749` | 口径回显为空 | 包里不记去重口径 |

**`unit=patient, index=first_stay` 且无任何临床条件时**：`compile` 编得出 `NOT EXISTS` 谓词，但 `isEmpty()` 若仍为 `true`，`VariableService:600` 会**丢掉整个索引谓词**，分母退回全部停留，而页面显示「全库口径」。两个接口都 200、都自洽，只有并排看才矛盾——这是本项目反复在挡的那类失效。

**因此：`isEmpty()` 必须包含单位与索引。** 即 `unit=stay && index=none` 之外的任何组合都让 `isEmpty()` 返回 `false`。

**这条同时与 Q4 裁决自洽**：拦掉 `patient+none` 后，`unit=patient` 必然配一个非 none 的索引，于是 `unit=patient` 时 `isEmpty()` 恒为 `false`——不需要额外分支。

### 1.5.3 响应新增字段

`/api/cohort` 响应在 `total` / `patientTotal`（`ResearchQueryService:530-531`）之外新增：

```json
{
  "analysisUnit": "patient",
  "indexCase": "first_eligible",
  "unitTotal": 812,
  "unitLabel": "例患者",
  "unitNote": "分析单位=患者；每位患者仅保留最早一次符合条件 ICU 停留。"
}
```

**`total` / `patientTotal` 的语义不变**（`ResearchQueryService:409-410` 明确要求「别改 total 的语义」）。`unitTotal` 是**第三个数**，就是「按用户选定的单位与索引算出来的分母」。

**为什么保留三个数而不是把 `total` 改成 `unitTotal`**：`total` 被前端 `cohort.html:2270`、`:2389`、`:2567`、`:2852`、`:2865` 多处使用，且 `DatasetBuilderService` / `Table1Service` / `PackConsistencyChecker` 都建立在「`total` = 停留数」之上。改语义会让所有历史数字失去可比性，而三个数并排能让用户自己看出关系。

**`total` 与 `unitTotal` 的关系必须被验证，但判据依索引档位而不同**（2026-12-08 修正：此处原文写的统一不等式是错的）：

| 组合 | 恒等式 / 不等式 | 为什么 |
|---|---|---|
| `unit=patient, index=first_stay` | `unitTotal ≤ patientTotal` | 索引在条件**之前**定，患者被索引砍掉一部分 |
| `unit=patient, index=first_eligible` | **`unitTotal == patientTotal`（恒等）** | 索引在条件**之后**定，每个命中条件的患者恰好留一条 |
| `unit=admission, index=*` | `unitTotal ≤ total` | 住院数不超过停留数 |
| 任意组合 | `unitTotal ≤ total` | 去重只会减少行 |

**为什么 `first_eligible` 必须是恒等而不是不等式**：`patientTotal` 是 `COUNT(DISTINCT s.patient_id)`，它在**全部临床条件之后**计数（`ResearchQueryService:414`）。而 `first_eligible` 的 `NOT EXISTS` 子查询里带同一组条件（§1.4.4），条件已在这条 SQL 的 WHERE 里——所以「命中条件的患者数」与「命中条件且留下首次的患者数」必然相等。

**这两条判据是验证「先筛还是先索引」实现对不对的最强手段**，比看数字直观得多，应写进单测：

- 若 `first_eligible` 的实现漏了子查询里的条件（退化成 `first_stay`），`unitTotal` 会**小于** `patientTotal` → 断言失败，立刻暴露。
- 若 `first_stay` 的实现误把条件复制进了子查询，`unitTotal` 会**等于** `patientTotal` → 断言失败。

**前端不要写死 `unitTotal ≤ patientTotal`**：那会在 `first_eligible` 下恒真、在 `first_stay` 下正确，但它无法发现「两种策略实现成了同一个」这种错误，而那正是 §1.2.3 说「必须做成两个显式选项」要防的事。

## 1.6 前端落点

| 位置 | 改动 |
|---|---|
| `cohort.html` 筛选表单 | 在「按项目筛」分组（`:198-272`）**之后**、「fbar 按钮栏」（`:274-277`）**之前**，新增一个 `fgroup`：「分析单位与索引病例」 |
| `cohort.html` `collect()`（`:1201`） | 追加两个字段；`unit=stay && index=none` 时**不传**（与 `:1210-1212` 「单项不传无作用字段」的既有纪律一致，避免 filter_json 里留下不起作用的字段） |
| `cohort.html` `chipSpecs()`（`:1317`） | 加两枚 chip；`clear` 要同时复位单位与索引 |
| `cohort.html` `countText` / `countUnit`（`:2268`/`:2281`） | 大号数字改显示 `unitTotal`，单位小字用 `unitLabel`，次级文字保留 `total` / `patientTotal` |
| `cohort.html:1719` 诊断覆盖率文案 | 「条停留」改为按 `unitLabel` 动态 |
| `cohort.html` `renderFunnel`（`:1506`） | 末步标签照常渲染，无需特殊处理 |
| `cohort.html` `renderCoverageStrip`（`:1930`） | 分母说明同步单位 |

**UI 必须当场解释「先取索引再筛」与「先筛再取索引」的差别**（§1.2.3）。这不是可选的 tooltip——这两个选项人数不同，用户选错时没有任何页面上现象能提醒他。建议在两个单选旁各放一行 12px 说明文字，并在选定后于结果区显示一句「当前口径：……」。

## 1.7 对现有功能的影响

| 功能 | 影响 | 必须同步改吗 |
|---|---|---|
| **数据集构建**（`DatasetBuilderService:176`） | `compile` 自动带上新谓词，宽表行数按单位去重 | **否，自动跟随** |
| **Table 1**（`Table1Service:105`/`:434`） | `selectSql`（`:256`）走同一个 `where`，Table 1 的 `total`（`:152`）变成按单位去重后的人数 | **否，自动跟随**；但 `note` 文案（`:156`）需说明单位 |
| **研究包**（`PackConsistencyChecker`） | `whereClause` 进了 `compute_fingerprint`（`PackConsistencyChecker:243`），单位变化会改指纹——**这是正确的** | **否，自动跟随** |
| **口径声明**（`PackTextWriter.BINDING_NOTE_TEMPLATE:110-118`） | 模板是 `static final` 常量，`bindingNote`（`:129`）是唯一生产入口，且 `PackDeterminismGuardTest` 断言两处逐字相同（`:106-108`） | **必须由产品决策**：见开放问题 Q3 |
| **变量覆盖率**（`VariableService:608`、`ApiController:198-211`） | 走 `compile`，自动跟随 | **否** |
| **图表**（`ChartService:109`） | 同上 | **否** |
| **`research_project.cohort_filter`** | 新字段进 JSON 原文，课题快照自动记录口径 | **否** |
| **漏斗**（`ResearchQueryService.funnel`） | 需要在 `compileSteps` 末尾追加一步 | **是** |
| **三条覆盖率文案**（`cohort.html:1719` 等） | 分母量纲变了，文案写死「条停留」 | **是** |

**`compute_fingerprint` 的行为说明**：`whereClause` 是指纹的第一个输入（`PackConsistencyChecker:243`）。单位/索引进了 `whereClause`，故**同一批数据、同一批算法、仅单位不同 → 指纹不同**。这是正确的——两份包的分母不同，指纹本就该不同，`RECIPIENT_NOTE`（`PackTextWriter:136-140`）会把差异导向 `algorithm_versions` 等三项，而单位差异不在那三项里。**这一点必须写进 `WhereCheck` 的说明文案，否则收到两份包的人会得出错误结论。** 列入开放问题 Q3。

---

# 缺口二：伦理与方案变更流程

## 2.1 问题界定与代码事实

### 2.1.1 课题表的确切位置与列定义

**课题表在 `deploy/sql/dm/015_research_project.sql:11-35` 与 `deploy/sql/mysql/015_research_project.sql:18-57`，表名 `zing_ccr_db_prod.research_project`。**

两版逐列一致（DM 版 `:2` 自陈「仅自增写法与表选项不同」）。伦理相关只有**一列**：

| 列 | 类型 | 约束 | 位置 |
|---|---|---|---|
| `ethic_no` | `VARCHAR(128)` | **可空**，无默认 | DM `:21` / MySQL `:40` |

后续被 `032` 补过两列（`snapshot_batch`、`cohort_bind_time`），见 `deploy/sql/dm/032_project_cohort_batch.sql:22-31` / `deploy/sql/mysql/032_project_cohort_batch.sql:34-41`。**伦理侧至今没有任何追加脚本。**

### 2.1.2 「留空也能存」的确切链路

| 环节 | 位置 | 事实 |
|---|---|---|
| 前端输入框 | `projects.html:66-67` | `<input id="pEthic" maxlength="128" placeholder="医院伦理办核发">`，**无 `required`** |
| 前端取值 | `projects.html:541` | `ethicNo: document.getElementById('pEthic').value.trim()` |
| 后端新建 | `ProjectService.java:352` | `String ethic = trim(body.get("ethicNo"));` —— **trim 后直接进 INSERT，无校验** |
| INSERT | `ProjectService.java:378-382` | `ethic_no` 是第 7 个参数（`:390`） |
| 列表展示 | `projects.html:404-405` | `p.ethicNo ? 显示 : 显示 '—'` |
| 工作台展示 | `workspace.html:530` | `'伦理批件 <b>' + escape(p.ethicNo \|\| '未填') + '</b>'` |
| **课题更新** | `ProjectService.update` `:433-557` | **不处理 `ethicNo`**。`:532-533` 的「没有可更新的字段」报文列出的可改字段是 `stage / progress / description / cohortFilter+cohortSize / projectStatus` |

**第 7 条是研究者没提但必须报的事实：`ethicNo` 只能在建题时写一次，之后无法修改——`PUT /api/projects/{code}` 根本不认这个字段。** 真实课题的伦理批件号几乎总是立项后才拿到，这个字段在当前系统里对大多数课题将永远为空。

### 2.1.3 审计与权限的现状

| 事实 | 位置 |
|---|---|
| `AuditService.write(actor, actorRole, action, kind, target, detail, ip, result)` | `src/main/java/com/ccr/web/auth/AuditService.java:67-101` |
| **写失败不抛异常**（审计是旁路证据） | `AuditService.java:24-27`、`:97-100` |
| `detail` 超长截断到 2000 | `AuditService.java:91` |
| 动作码白名单 `actions()` | `AuditService.java:159-164`，15 项 |
| 动作码列注释 | `deploy/sql/mysql/027_rbac.sql:98-102` |
| `RolePolicy.Capability` 现有 **13 项** | `src/main/java/com/ccr/web/auth/RolePolicy.java:40-104` |
| `RolePolicy.can` 是显式 switch | `RolePolicy.java:146-174` |
| `PROJECT_WRITE` 只给 PI | `RolePolicy.java:153` |
| 建题/改题走 `requireWriter`（WRITE），**不是** `PROJECT_WRITE` | `ApiController:374`、`:400` |
| 403 自动写 `ACCESS_DENIED` 审计 | `src/main/java/com/ccr/web/auth/DeniedAuditAdvice.java:116` |

**关键发现：`PROJECT_UPDATE` 与 `PROJECT_DELETE` 在白名单里（`AuditService.java:162`）但全仓库零调用点**（`grep -rn "PROJECT_UPDATE\|PROJECT_DELETE" src/main/java/` 只命中 `AuditService.java:162` 与 `RolePolicy.java` 的能力定义）。也就是说**当前改课题、删课题都不留审计**。这直接影响缺口二的方案：伦理字段变更要审计，就得先补上「课题变更写审计」这条链路，而不是只加一个动作码。

## 2.2 方案选项与取舍

### 2.2.1 伦理字段：加列 vs 新表

**方案 A：`research_project` 加 8 列 + 新建 `research_project_ethic_revision` 追加表（采纳）**

- 「当前状态」类字段（伦理状态、批件号、批件日期、有效期、方案版本、伦理负责人、数据使用范围）→ 加在 `research_project` 上，因为它们是课题的**当前属性**，列表页要按它们筛选。
- 「历史记录」类（修订记录）→ 新表追加，因为它们是**流水**。

**方案 B：全部塞进一张新表（否决）**

否决理由：列表页要按伦理状态筛选（研究者明确要求「后续无法审计或筛选」）。若伦理状态在新表里，筛选需要 `JOIN` 或子查询，而 `research_project` 已有 `idx_research_project_stage (stage, project_status)` 这样的复合索引（`deploy/sql/mysql/015_research_project.sql:56`），加列可复用现有索引前缀；新表则要额外维护关联，且 `ProjectService.list`（`:91-125`）已是一条平铺 SELECT，改成 JOIN 会让「课题列表」这个最基础的接口依赖第二张表是否存在。

**方案 C：全部加列，修订记录存一个 JSON 列（否决）**

否决理由：修订记录是**要审计、要按时间看、要能筛选「改过几次」**的数据。塞进 JSON 后，「这个课题改过几版方案」只能整列读出来在应用层数，且无法加约束、无法索引。`research_project_step` 的 `evidence_json`（`deploy/sql/mysql/029_project_step.sql:43`）已经有明确注释警告不要把 JSON 当结构化数据用。

### 2.2.2 修订记录：覆盖式 vs 追加式

**方案：追加式（保留全部修订）。**

研究者明确问了这个问题，理由也已经在需求里：修订记录本身就是要审计的对象。覆盖式只存当前版本的话，「方案从 v1 改到 v3，中间 v2 是什么」永远无法回答，而伦理申报与论文方法学恰好要回答这个。

`research_project_step` 是**覆盖式**的（`deploy/sql/mysql/029_project_step.sql:57-62`：一步一行，重复确认走 UPDATE，「这里记的是当前是否成立，不是流水账；需要流水账的是 `job_audit_log`，两者不要混成一张表」）。**修订记录不是「当前是否成立」，它是流水账**——所以它不进 `research_project_step`，也不模仿它的唯一键设计。

## 2.3 数据模型

### 2.3.1 `research_project` 新增列（脚本 `042_project_ethics.sql`，双方言成对）

| 列 | 类型 | 可空 | 默认 | 说明 |
|---|---|---|---|---|
| `ethic_status` | `VARCHAR(24)` | NOT NULL | `'not_submitted'` | 伦理状态，见 §2.3.3 |
| `ethic_no` | `VARCHAR(128)` | 保留可空 | — | **已存在**（DM `:21` / MySQL `:40`），不改类型 |
| `ethic_approve_date` | `DATE` | 可空 | NULL | 批件日期 |
| `ethic_expire_date` | `DATE` | 可空 | NULL | 有效期至 |
| `consent_waiver` | `VARCHAR(24)` | NOT NULL | `'unknown'` | 知情同意状态，见 §2.3.4 |
| `protocol_version` | `VARCHAR(32)` | 可空 | NULL | 方案版本号，如 `v1.0` |
| `ethic_pi` | `VARCHAR(64)` | 可空 | NULL | 伦理负责人 |
| `data_use_scope` | `VARCHAR(500)` | 可空 | NULL | 数据使用范围 |

**为什么 `ethic_status` 要 `NOT NULL DEFAULT 'not_submitted'` 而不是可空**：

存量课题的 `ethic_no` 全是 NULL，而「NULL 是什么意思」这个问题必须只有一个答案。`032` 对 `snapshot_batch` 的处理（`deploy/sql/mysql/032_project_cohort_batch.sql:29-33`）给了一个反例——它保留 NULL 并要求读取侧在口径里明说「当时未记录」，因为那里的 NULL 承载了真实历史信息（迁移前确实没记）。**伦理状态不一样：迁移前没记，是「不知道」，而「不知道」不是一种伦理状态。** 给它一个明确取值 `not_submitted`（未提交）比留 NULL 好，因为列表页要按它筛选，NULL 在 SQL 里不能等值匹配（`WHERE ethic_status = 'not_submitted'` 筛不出 NULL 行）。

**但这有一个必须明示的迁移语义风险**：存量课题可能有的已经拿到批件但没填。默认成 `not_submitted` 会让它们在筛选里显示「未提交」，而真相是「已批准但没登记」。**因此迁移脚本必须同时把「`ethic_no` 非空」的行置为 `approved`**（批件号存在即视为已批准），并把这个推断写进脚本注释与迁移报告。列入开放问题 Q5。

**DM8 侧 `DATE` 类型**：`research_project_step.plan_date` 已经用过（`deploy/sql/dm/036_etl_ctrl.sql:59`），DM8 支持 `DATE`，无方言问题。

### 2.3.2 新表 `research_project_ethic_revision`（追加式修订记录）

| 列 | 类型 | 可空 | 说明 |
|---|---|---|---|
| `id` | `BIGINT IDENTITY(1,1)` / `AUTO_INCREMENT` | NOT NULL | 主键 |
| `project_code` | `VARCHAR(64)` | NOT NULL | 课题编码，**不建外键**（照 `029:34-36` 的既有理由：课题可软删而修订记录须留痕） |
| `revision_no` | `INT` | NOT NULL | 该课题的第几次修订，从 1 递增 |
| `revision_type` | `VARCHAR(24)` | NOT NULL | `protocol`（方案修订）/ `ethic`（伦理变更）/ `both` |
| `protocol_version` | `VARCHAR(32)` | 可空 | 修订后的方案版本号 |
| `ethic_status` | `VARCHAR(24)` | 可空 | 修订后的伦理状态（快照） |
| `ethic_no` | `VARCHAR(128)` | 可空 | 修订后的批件号（快照） |
| `change_note` | `VARCHAR(1000)` | NOT NULL | 改了什么、为什么改 |
| `effective_date` | `DATE` | 可空 | 生效日期 |
| `del_flag` / `del_by` / `del_time` | 同既有约定 | NOT NULL / 可空 | 审计字段全套 |
| `create_by` / `create_time` / `update_by` / `update_time` / `tenant_id` / `sort_no` / `status` | 同既有约定 | — | 审计字段全套 |

**约束**：`CONSTRAINT uq_ethic_rev UNIQUE (project_code, revision_no)`。

**为什么唯一键里不含 `del_flag`**：照 `research_project_step` 的既有处理（`deploy/sql/mysql/029_project_step.sql:60-62`）——修订记录**不允许撤销后重开同一序号**，撤销就是撤销，重开必须是下一个序号。伦理修订不是「完成/未完成」的两态，它是一条不可改写的时间线。

**DM8 与 MySQL 必须逐列一致**：`deploy/sql/dm/015_research_project.sql:6-9` 的教训（两版列名或类型不同 → 同一 Java 实体在一侧静默丢字段）必须遵守。

### 2.3.3 伦理状态取值（`ethic_status`）

| 取值 | 中文 | 批件号必填？ |
|---|---|---|
| `not_submitted` | 未提交 | 否 |
| `pending` | 待审 | 否 |
| `approved` | 已批准 | **是** |
| `rejected` | 已驳回 | 否 |
| `withdrawn` | 已撤回 | 否 |
| `exempt` | 豁免 | 否（但须填豁免依据） |
| `waived` | 免知情同意 | 否 |

### 2.3.4 知情同意状态（`consent_waiver`）

| 取值 | 中文 |
|---|---|
| `unknown` | 未记录（默认） |
| `required` | 需知情同意 |
| `waived` | 免知情同意 |
| `exempt` | 豁免 |

**为什么 `consent_waiver` 与 `ethic_status` 分开两列而不是合成一个枚举**：`ethic_status=approved` 与 `consent_waiver=waived` 是**正交**的——一个已批准的课题既可能要求知情同意、也可能免除。合成一个枚举就必须列出 7×4=28 种组合，而其中大部分组合没有独立含义，且「已批准且免知情同意」这种最常见的组合在枚举里会变成一个冗长的值。`CohortFilter.MatchMode` 被三处共用（`CohortFilter.java:163-168`）体现的正是本仓库「同一个语义只定义一次」的纪律——这里同理，两个正交的语义就该是两列。

### 2.3.5 必填策略（本节是缺口二最需要产品决策的部分）

**当前：留空也能存（`ProjectService:352` 无校验）。要不要改？**

**设计建议：分三层，不做「一刀切必填」。**

**第一层：`ethic_status` 永远有值（`NOT NULL DEFAULT 'not_submitted'`）。**
建题时不选就是 `not_submitted`。这不阻碍任何探索——「探索性预分析」类课题本来就是 `not_submitted`，它有了一个合法状态，而不是逼用户瞎填批件号。

**第二层：`ethic_status='approved'` 时，`ethic_no` 必填（服务层强校验，400）。**
理由：`approved` 是一个**断言**——「伦理委员会批准了这个课题」。断言必须带证据。批件号是唯一的可核验证据。

**为什么这一层拦得住，而「全局必填」拦不住**：全局必填会把「还没有批件的预分析」逼到两个坏结局——要么瞎编一个号（污染数据，且无法追查），要么课题建不出来（阻碍真实研究）。**只有「状态为已批准」与「必须有证据」绑定，才能既不阻碍探索、又不让已批准课题缺证据。**

**第三层：已批准课题缺证据的存量处理——不自动降级，但要显式可见。**
`ethic_status='approved'` 而 `ethic_no` 为空的存量行（迁移会产生，见 §2.3.1）不应自动改成 `not_submitted`（那会把「已批准」这个历史事实抹掉）。应在列表页显示为警示状态（如「已批准·缺批件号」），并在审计里留一条迁移记录。

**「豁免 / 免知情同意」要不要拦批件号？** 建议**不拦**。理由：豁免与免知情同意的伦理决定通常也有文件，但不一定有「批件号」这种形式；且 `exempt` 本身已经是一种状态证据。要求填一个不存在的编号会逼出假数据。**这一条列入开放问题 Q6，由产品确认。**

### 2.3.6 方案版本与修订记录

**`protocol_version` 存当前版本（覆盖式），修订历史存 `research_project_ethic_revision`（追加式）。**

**两者必须成对写入**：新增一条修订记录时，同一条事务里更新 `research_project.protocol_version` / `ethic_status` / `ethic_no`。理由与 `ProjectService.update` 对 `cohort_filter` + `cohort_size` 的处理同源（`:467-479`：「只记人数无法复现队列，只记条件无法确认当时框住了多少人」）——**只记当前版本不记修订，得到的是一个无法解释的版本号**；只记修订不更新当前值，列表页会显示过期状态。

**课题详情页呈现**（`workspace.html`，伦理信息当前在 `:530` 只显示一行）：
- 当前状态区：`ethic_status` + `ethic_no` + `ethic_approve_date` + `ethic_expire_date` + `consent_waiver` + `protocol_version` + `ethic_pi` + `data_use_scope`
- 修订记录区：按 `revision_no` 倒序的表，每行显示类型、版本号、状态、生效日期、变更说明、创建人
- 「新增修订」表单：类型 + 新版本号 + 新状态 + 变更说明 + 生效日期

## 2.4 接口契约

### 2.4.1 `PUT /api/projects/{code}` 扩展（`ApiController:396-403`）

`ProjectService.update`（`:433-557`）当前**不认 `ethicNo`**（§2.1.2）。新增可改字段：`ethicStatus` / `ethicNo` / `ethicApproveDate` / `ethicExpireDate` / `consentWaiver` / `protocolVersion` / `ethicPi` / `dataUseScope`。

**语义保持「传什么改什么」**（`:426-430` 的既有语义，前端依赖它只传一个字段）。

**`ethicNo` 必须支持清空**（传空串 → 置 NULL）。理由：批件号填错要能改。但 `ethicStatus='approved'` 时清空必须被第二层规则拦（§2.3.5）。

### 2.4.2 新增端点：修订记录

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| `GET` | `/api/projects/{code}/ethics/revisions` | 课题成员（照 `ApiController:411-416` 的 `requireProjectMember`） | 返回修订列表，按 `revision_no` 倒序 |
| `POST` | `/api/projects/{code}/ethics/revisions` | 见 §2.6 | 新增一条修订，**同事务**更新课题当前值 |

**为什么单独端点而不是塞进 `PUT /api/projects/{code}`**：`PUT` 的语义是「改当前值」，修订是「追加历史」。混在一起会让「只想改一下有效期」也产生一条修订记录，而 `ProjectService.update` 的 `any` 标志（`:531`）与「传什么改什么」的语义会被破坏。

**响应**（`GET`）：
```json
{
  "projectCode": "PRJ-20261104-001",
  "revisions": [
    { "revisionNo": 2, "revisionType": "protocol", "protocolVersion": "v2.0",
      "ethicStatus": "approved", "ethicNo": "IRB-2026-042",
      "changeNote": "…", "effectiveDate": "2026-11-20",
      "createBy": "zhang", "createTime": "2026-11-20 10:12:03" }
  ],
  "total": 2
}
```

### 2.4.3 列表页筛选

`GET /api/projects`（`ApiController:308-314`）新增可选参数 `ethicStatus`。

`ProjectService.list`（`:91-125`）当前是一条平铺 SELECT（`:98` 的列清单已含 `ethic_no`）。新增 `WHERE ethic_status = ?` 与列清单扩展；`due` 参数已有先例（`:91`），`ethicStatus` 照同一写法。**筛选必须在服务端做**——`projects.html:524-526` 的注释已经说明理由：「前端筛会漏……那一步可能不在当前这一页的行里」。

**DM8 与 MySQL 的 `WHERE` 写法一致**，无需方言分支。

## 2.5 审计

### 2.5.1 新增动作码（必须加进 `AuditService.actions()` `:159-164` 的固定清单）

| 动作码 | 触发 | `target_type` | `detail` 内容 |
|---|---|---|---|
| `PROJECT_UPDATE` | 课题任何字段变更（**补上现有缺口**） | `PROJECT` | 变更前后的字段快照 |
| `PROJECT_DELETE` | 课题软删（**补上现有缺口**） | `PROJECT` | 课题编码 + 名称 |
| `ETHICS_UPDATE` | 伦理字段变更（**含 `ethicNo`**，产品裁决 Q8） | `PROJECT` | 变更前后：`ethic_status` / `ethic_no` / `ethic_approve_date` / `ethic_expire_date` / `consent_waiver` / `ethic_pi` / `data_use_scope` |
| `ETHICS_REVISION_ADD` | 新增修订 | `PROJECT` | `revision_no` + `revision_type` + `protocol_version` + 变更后状态 |

**`PROJECT_UPDATE` / `PROJECT_DELETE` 已经在白名单里（`AuditService.java:162`）但零调用点**（§2.1.3）。**这是本轮必须一并补的**——只加伦理动作码而不补课题变更审计，会让「改伦理状态」有记录而「改课题名称」没有，整体审计链仍然断。

**`ethicNo` 的修改必须写 `ETHICS_UPDATE` 而非只写 `PROJECT_UPDATE`**（产品裁决 Q8）：批件号是伦理凭据，它变了意味着课题的合规状态变了。它同时需要 `ETHICS_MANAGE` 能力（§2.6）。

### 2.5.2 `detail` 字段的写法纪律

`AuditService.write` 的 `detail` 超长截断到 2000（`:91`），且**写失败不抛**（`:24-27`）。故：

- `detail` 用 `字段=旧值→新值` 的紧凑格式，不写完整 JSON（课题描述可能 2000 字，会把关键字段挤出去）
- 伦理批件号**明文进 detail**：它是可公开的行政编号，不是患者数据
- `data_use_scope` 只记「是否变更 + 长度」，不记全文（它可能很长，且不含敏感信息但会挤占 2000 上限）

### 2.5.3 审计的写入位置

**必须在 `ProjectService` 内写，不能在 Controller 写。** 理由：`AuditService.write` 是独立的 INSERT（`AuditService.java:80-96`），与课题 UPDATE 不在同一事务里。若在 Controller 写，业务成功而审计失败（或反之）时无法判断。放在 Service 内至少保证「业务动作执行了才尝试写审计」，且能拿到变更前后的值（`ProjectService.update` 需要先 SELECT 旧值——**当前它不 SELECT，这是必须补的**，见任务 T03）。

## 2.6 角色能力

**设计建议：新增 `Capability.ETHICS_MANAGE`，只给 `PI`（与 `PROJECT_WRITE` 同级），`ADMIN` 自动有（`RolePolicy.can` `:148-150`）。**

**为什么不复用 `WRITE`**：`WRITE` 给 PI / RA / ANALYST（`RolePolicy.java:161`），而 `requireWriter` 是建题与改题的现行校验（`ApiController:374`、`:400`）。伦理状态是**课题能否对外发数据的合规凭据**，让 ANALYST 能改，等于让数据分析师能把自己的课题标成「已批准」。这与 `VARIABLE_DEF_MANAGE`（`:84-85`）和 `LITERATURE_MANAGE`（`:95-99`）的既有理由同源——**影响范围超出「我自己的研究动作」的操作，必须独立成项**。

**为什么不复用 `ACL_MANAGE`**：`ACL_MANAGE` 是「管成员与授权」（`RolePolicy.java:57`），与伦理合规无关。混用会让「谁能改伦理状态」这个问题只能靠读两个不相关能力的注释才能回答。

**但 `ETHICS_MANAGE` 会收窄现有权限**——今天 ANALYST 通过 `requireWriter` 走不到伦理字段（因为 `update` 不认这些字段），所以实际是**从「不能改」变成「不能改」**，不构成回退。**不过 `ProjectService.update` 一旦扩展字段（§2.4.1），若不同时加 `ETHICS_MANAGE` 校验，ANALYST 立刻就能改伦理状态。** 这两件事必须同一个任务完成，不能拆。

**`RolePolicy.can` 的 switch 必须显式给结论**（`RolePolicy.java:142-144` 的注释：「新增能力时编译器不会提醒你，但代码评审时这一屏能一眼看出每个角色给了什么」）。新增枚举项不加 case 会编译失败（switch 表达式穷尽性），这是好事。

**是否需要新增能力这一条列入开放问题 Q7**——它涉及权限收窄，按要求不自行拍板。

## 2.7 前端落点

| 位置 | 改动 |
|---|---|
| `projects.html:65-68` | `pEthic` 字段前后新增：`pEthicStatus`（下拉，7 项）、`pEthicApproveDate`（date）、`pEthicExpireDate`（date）、`pConsentWaiver`（下拉，4 项）、`pProtocolVersion`、`pEthicPi`、`pDataUseScope` |
| `projects.html:40-77` 表单栅格 | 现有 6 个 `field`；新增 7 个后需复查 `.fgrid` 换行（`projects.html:99-102` 的注释已警告过 5 字段换行问题） |
| `projects.html:536-543` payload | 追加新字段 |
| `projects.html:358` 表头 | 「伦理批件」列改为「伦理状态」，或加一列状态 tag |
| `projects.html:404-405` 单元格 | 显示状态 tag + 批件号；`approved` 且无批件号时显示警示 |
| `projects.html:87-91` `dueFilter` 旁 | 新增 `ethicStatusFilter` 下拉 |
| `projects.html:275` `load()` | 带上 `ethicStatus` 参数 |
| `workspace.html:530` | 伦理一行扩展为状态区 + 修订记录区 + 「新增修订」表单 |
| `projects.html:2290` 附近（`editRow`?） | `PUT` 提交路径需扩展（当前 `projects.html:428` 的 `method:'PUT'`） |

**必填校验放前端还是后端**：前端做「已批准但未填批件号」的即时提示（体验），**后端做强校验（`ProjectService`）**。前端校验只是为了少一次往返，`projects.html:531-534` 已有课题名称的前端校验先例，但 `ProjectService:343-345` 也做了服务端校验——两层都要有。

---

# 任务分解

## 任务总览

| ID | 名称 | 层次 | 依赖 | 优先级 |
|---|---|---|---|---|
| T01 | 项目基础设施（双方言 SQL 脚本 + 迁移） | 后端/DB | — | P0 |
| T02 | 缺口一后端：分析单位与索引病例（条件层） | 后端 | T01 | P0 |
| T03 | 缺口二后端：伦理字段、修订记录、审计、权限 | 后端 | T01 | P0 |
| T04 | 缺口一前端：单位/索引选择与分母展示 | 前端 | T02 | P0 |
| T05 | 缺口二前端 + 集成回归 | 前端/测试 | T03、T04 | P1 |

**为什么 T02 与 T03 都只依赖 T01**：两个缺口互不相干（一个改 `CohortFilterSql`/漏斗，一个改 `ProjectService`/审计/权限），唯一的交集是 `T01` 的 SQL 脚本编号必须连续。**T04 只依赖 T02**（前端不需要等伦理后端），T05 是收口。

## T01 · 项目基础设施（双方言 SQL 脚本 + 迁移）

- **层次**：后端/DB
- **依赖**：无
- **优先级**：P0
- **Source Files**：
  - `deploy/sql/dm/042_project_ethics.sql`（新建）
  - `deploy/sql/mysql/042_project_ethics.sql`（新建）
  - `deploy/sql/dm/043_ethic_revision.sql`（新建）
  - `deploy/sql/mysql/043_ethic_revision.sql`（新建）
  - `docs/design/research-gap-design-2026-12-08.md`（本文件，已落盘）

- **内容**：
  1. `042`：`ALTER TABLE research_project` 加 7 列（§2.3.1）；DM 用 `COMMENT ON COLUMN`（照 `deploy/sql/dm/032_project_cohort_batch.sql:25-26`），MySQL 用列内联 `COMMENT`（照 `deploy/sql/mysql/032_project_cohort_batch.sql:36`）。
  2. `042` 迁移：`UPDATE research_project SET ethic_status = 'approved' WHERE ethic_no IS NOT NULL AND del_flag='0'`（§2.3.1 的推断，**必须写进脚本注释**）；其余行落 `not_submitted`（列默认值）。
  3. `043`：建 `research_project_ethic_revision`（§2.3.2），DM 用 `IDENTITY(1,1)`、MySQL 用 `AUTO_INCREMENT` + `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4`（照 `deploy/sql/dm/015_research_project.sql:12` vs `deploy/sql/mysql/015_research_project.sql:19`）。
  4. **两版逐列一致**——这是 `deploy/sql/dm/015_research_project.sql:6-9` 明确的硬要求。
  5. **编号递增**：现有最大 041（`ls deploy/sql/mysql/` 确认），故从 042 起。**注意 `deploy/sql/mysql/` 缺 `039`**（DM 有 `039_v148_full_reload_prep.sql`），编号不连续是既有事实，不要顺手补。

- **验收**：两版脚本列名/类型逐字一致；`ALTER` 在已有数据上可执行；迁移后 `ethic_status` 无 NULL。

## T02 · 缺口一后端：分析单位与索引病例（条件层）

- **层次**：后端
- **依赖**：T01（无实质数据依赖，只是编号与节奏对齐；**可与 T01 并行**）
- **优先级**：P0
- **Source Files**：
  - `src/main/java/com/ccr/web/cohort/CohortFilter.java`（改：尾部追加 2 字段 + 2 枚举 + `describe()`/`isEmpty()`/`empty()`/`withKeyword()` 同步）
  - `src/main/java/com/ccr/web/cohort/CohortFilterParser.java`（改：`KNOWN_FIELDS` + 校验规则）
  - `src/main/java/com/ccr/web/cohort/CohortFilterSql.java`（改：`compileSteps` 末尾追加索引步骤 + `NOT EXISTS` 谓词 + tie-breaker）
  - `src/main/java/com/ccr/web/ResearchQueryService.java`（改：`cohort` 响应加 `unitTotal`/`analysisUnit`/`indexCase`/`unitLabel`/`unitNote`；`funnel` 无需改，步骤由 `compileSteps` 自动产出）
  - `src/test/java/com/ccr/web/CohortApiTest.java`（改：补用例）

- **内容**：
  1. `CohortFilter` **尾部追加** `analysisUnit` / `indexCase` 两个字段。**必须追加在末尾**——`CohortFilter.java:60-64` 明确说明本 record 靠位置构造、插在中间会让参数静默错位。
  2. `empty()`（`:265-273`）与 `withKeyword()`（`:286-300`）必须同步带上新字段。`withKeyword` 的注释（`:294-297`）已警告漏字段会静默丢条件。
  3. `isEmpty()`（`:303-320`）：**单位/索引必须进 `isEmpty()`**——即 `unit=stay && index=none` 之外的任何组合都让 `isEmpty()` 返回 `false`。**这条必须写进代码注释**，否则后来者会顺手按「它是口径不是条件」把它排除，而 `VariableService:600` 会因此丢掉整个索引谓词（§1.5.2.1）。
  4. `describe()`（`:372-433`）：追加单位/索引回显文案（§1.4.5 的标签）。
  5. `CohortFilterSql.compileSteps`（`:69-245`）：**在 `return steps` 之前**追加索引步骤。**不得改 `compile`（`:525-533`）**——它由 `compileSteps` 拼成，这是「漏斗与队列不可能用不同口径」的保证（`:62-67`）。
  6. SQL 用 §1.4.3 / §1.4.4 的 `NOT EXISTS` + tie-breaker，**无方言分支**（只用了比较与 `EXISTS`）。
  7. `first_eligible` 的参数顺序纪律（§1.4.4）。
  8. `ResearchQueryService.cohort`：新增 `unitTotal` 计数。**必须与 `total`/`patientTotal` 同一条 SQL**（照 `:402-415` 的既有纪律，避免自相矛盾）。注意 `from`（`:397-400`）被三条覆盖率查询复用——新谓词进 WHERE 后它们自动跟随，**但要确认覆盖率文案的量纲同步在 T04 处理**。

- **验收**：
  - `unit=stay, index=none` 时**所有响应字段与改动前逐字节相同**（存量 filter_json 零影响）
  - 漏斗末步 `finalCount` == `cohort.unitTotal`（**这是最重要的一条**，它证明两个接口同源）
  - **分母判据按索引档位分别断言**（§1.5.3 修正后的判据，这是验证「先筛还是先索引」实现对不对的最强手段）：
    - `unit=patient, index=first_eligible` → `unitTotal == patientTotal`（**恒等，`assertEquals`**）
    - `unit=patient, index=first_stay` → `unitTotal ≤ patientTotal`
    - 任意组合 → `unitTotal ≤ total`
  - **同一患者 3 次停留、其中 2 次命中条件**：`first_stay` 与 `first_eligible` 给出**不同**的 `unitTotal`（§1.2.3 的例子作单测）——两者若算出同一个数，说明子查询漏了条件
  - 入科时间并列时 `NOT EXISTS` 恰好留一条
  - `unit=patient, index=none` → 400（Q4 裁决）
  - `unit=stay, index=first_stay` → 400；`unit=admission, index=first_per_admission` → 400
  - `unit=patient, index=first_stay` 且无临床条件时，`isEmpty()` 为 `false`（§1.5.2.1）

## T03 · 缺口二后端：伦理字段、修订记录、审计、权限

- **层次**：后端
- **依赖**：T01
- **优先级**：P0
- **Source Files**：
  - `src/main/java/com/ccr/web/ProjectService.java`（改：`list` 加列与筛选、`get` 加列、`create` 加字段与校验、`update` 加字段与校验 + **先 SELECT 旧值**、新增 `revisions` / `addRevision`、补审计写入）
  - `src/main/java/com/ccr/web/ApiController.java`（改：`PUT /projects/{code}` 加 `ETHICS_MANAGE` 校验、新增两个修订端点、`GET /projects` 加 `ethicStatus` 参数）
  - `src/main/java/com/ccr/web/auth/AuditService.java`（改：`actions()` 加 `ETHICS_UPDATE` / `ETHICS_REVISION_ADD`）
  - `src/main/java/com/ccr/web/auth/RolePolicy.java`（改：`Capability` 加 `ETHICS_MANAGE` + `can` 的 switch 显式给结论）
  - `src/test/java/com/ccr/web/` 下课题相关测试（改/新建）

- **内容**：
  1. `ProjectService.list`（`:91-125`）：SELECT 列清单（`:98`）加 7 列；加 `ethicStatus` 筛选参数（服务端筛选，照 `:91` 的 `due` 先例）。
  2. `ProjectService.get`（`:583-640`）：SELECT 列清单（`:587-589`）加 7 列；`:624` 附近补 `m.put`。
  3. `ProjectService.create`（`:341-424`）：加 7 个字段；**加第二层校验**（`approved` 必须有 `ethic_no`，§2.3.5）。
  4. `ProjectService.update`（`:433-557`）：加 7 个字段；**必须先 SELECT 旧值**（当前不 SELECT，无法做变更前后对比，也无法写有意义的审计 detail）；`:531-533` 的「没有可更新的字段」报文要同步更新。
  5. 新增 `revisions(code)` 与 `addRevision(code, body)`。`addRevision` **必须同事务**：INSERT 修订 + UPDATE 课题当前值。
  6. 审计：补 `PROJECT_UPDATE` / `PROJECT_DELETE`（现零调用点）+ 新增 `ETHICS_UPDATE` / `ETHICS_REVISION_ADD`。**写在 Service 内**（§2.5.3）。`detail` 格式照 §2.5.2。
  7. `RolePolicy`：`Capability` 加 `ETHICS_MANAGE`（`:40-104` 尾部追加），`can` 的 switch（`:151-173`）加 `case ETHICS_MANAGE -> "PI".equals(r);`。
  8. `ApiController`：`PUT /projects/{code}`（`:396-403`）的 `requireWriter` 之外**对伦理字段额外校验 `ETHICS_MANAGE`**。**这两件事必须同时做**（§2.6：拆开会让 ANALYST 立刻能改伦理状态）。

- **验收**：
  - `ethic_status='approved'` 且 `ethic_no` 空 → 400，报文说明「已批准必须登记批件号」
  - `not_submitted` 且全部伦理字段空 → 200（不阻碍探索性预分析）
  - `update` 传空串 `ethicNo` 能清空（非 approved 时）
  - 每次伦理变更产生一条 `ETHICS_UPDATE` 审计，detail 含变更前后值
  - 修订记录 `revision_no` 连续递增，唯一键挡住重复序号
  - ANALYST 改伦理字段 → 403 + `ACCESS_DENIED` 审计（`DeniedAuditAdvice:116` 自动写）
  - **AUDIT 写失败不影响业务成功**（`AuditService:24-27` 的既有纪律）

## T04 · 缺口一前端：单位/索引选择与分母展示

- **层次**：前端
- **依赖**：T02
- **优先级**：P0
- **Source Files**：
  - `src/main/resources/static/app/cohort.html`（改：新增 `fgroup` + `collect()` + `chipSpecs()` + `countText`/`countUnit` + 覆盖率文案 + `renderCoverageStrip`）
  - `src/main/resources/static/app/workspace.html`（改：课题队列口径展示，可选）
  - `src/main/resources/static/js/`（**仅在需新增通用组件时**；本轮建议不新增，保持单页自包含）

- **内容**：
  1. 在「按项目筛」分组（`cohort.html:198-272`）之后、「fbar」（`:274-277`）之前插入新 `fgroup`：「分析单位与索引病例」。
  2. 三个单位单选 + 四个索引单选，**每一项旁带一行 12px 说明**（§1.6：这两个选项人数不同，选错无页面现象可察觉）。
  3. **必须有一处文字解释「先取索引再筛」与「先筛再取索引」的差别**，并给出 §1.2.3 那种「S1/S2/S3」的例子。
  4. `collect()`（`:1201`）追加两字段；`unit=stay && index=none` 时**不传**（照 `:1210-1212` 的既有纪律）。
  5. `chipSpecs()`（`:1317`）加两枚 chip，`clear` 同时复位。
  6. `countText`（`:2268`）/ `countUnit`（`:2281`）：大号数字改 `unitTotal`，小字用 `unitLabel`，次级保留 `total`/`patientTotal`。**必须保留 `:2260-2263` 的「字段缺失时不显示」纪律**——`unitTotal` 是新字段，旧后端配新前端时拿不到。
  7. **新增不等式校验**（§1.5.3）：`unit=patient` 时 `unitTotal ≤ patientTotal ≤ total`。这是 `cohort.html:2253-2254` 「不做一致性校验」之外的**新**校验，理由是 `unitTotal` 走另一套去重逻辑。
  8. 覆盖率文案（`:1719` 的「条停留」、`:1713-1714` 的注释）改为按 `unitLabel` 动态。
  9. 浅色主题、动画全关（院内低配机）——新增控件不得引入 transition。

- **验收**：
  - 默认状态（`stay`+`none`）页面与改动前视觉一致
  - 切到 `patient`+`first_eligible` 后，大号数字变成人数，漏斗多出一步且标签正确
  - 覆盖率文案跟着单位变
  - `unitTotal` 缺失时（模拟旧后端）不显示 0 或「—」
  - 不等式违反时显示可见错误而不是静默

## T05 · 缺口二前端 + 集成回归

- **层次**：前端/测试
- **依赖**：T03、T04
- **优先级**：P1
- **Source Files**：
  - `src/main/resources/static/app/projects.html`（改：表单 7 字段 + 列表状态列 + 伦理筛选 + payload）
  - `src/main/resources/static/app/workspace.html`（改：伦理状态区 + 修订记录区 + 新增修订表单）
  - `src/test/java/com/ccr/web/stats/pack/PackDeterminismGuardTest.java`（改：确认单位变化后指纹与 `bindingNote` 行为，见 Q3 结论）
  - `docs/` 回归报告（新建）

- **内容**：
  1. `projects.html` 表单：在 `pEthic`（`:66-67`）处扩展 7 个字段；`payload`（`:536-543`）追加。
  2. `.fgrid` 换行复查（`projects.html:99-102` 的注释已警告 5 字段换行问题；现有 6 字段 + 7 = 13 个，需重新排 span）。
  3. 列表页：`projects.html:358` 表头改「伦理状态」；`:404-405` 单元格显示状态 tag + 批件号；`approved` 缺批件号时显示警示（§2.3.5 第三层）。
  4. 伦理状态筛选下拉（`projects.html:87-91` 的 `dueFilter` 旁）；`load()`（`:275`）带上参数。
  5. `workspace.html:530` 扩展为状态区 + 修订记录区 + 「新增修订」表单。
  6. 前端即时提示「已批准但未填批件号」（后端仍有强校验）。
  7. **集成回归**：
     - 存量课题（`ethic_no` 空）在列表页显示「未提交」而非「—」
     - 已批准课题缺批件号显示警示
     - 切换单位后：数据集构建 → Table 1 → 研究包 全链路数字自洽
     - **确认 `PackDeterminismGuardTest` 仍通过**（它断言 `indexMd` 与 `analysisConfig` 的 `bindingNote` 逐字相同，`PackTextWriter.java:106-108`）
     - 审计页动作下拉（`AuditService.actions()`）出现新动作码

- **验收**：两个缺口的端到端流程可走通；存量数据零破坏；全部既有测试通过。

---

# 需要产品决策的开放问题

> 以下问题涉及**科研口径**或**权限收窄**，架构师不自行拍板。
> **2026-12-08：Q1–Q9 已全部裁决，下表「裁决」列为最终结论，实现以它为准。**

| ID | 问题 | 裁决（2026-12-08） | 实现落点 |
|---|---|---|---|
| **Q1** | `unit=patient` 默认索引取「最早」还是「最重」？ | **取最早**（`first_stay`）。理由：可辩护、可复现、与 `indexCase` 共用定义 | §1.2.4 |
| **Q2** | 是否允许「取最重一次」作为第 5 个索引选项？ | **不做**。本轮只给四档；不为「可能有人要」付成本 | 枚举只 4 值 |
| **Q3** | `bindingNote` 是否加「分析单位不同也会改指纹」？ | **加**。改 `static final` 模板会改所有新出包字节，这是应该付的代价 | 见下方「Q3 实现注意」 |
| **Q4** | `unit=patient` + `index=none` 是否 400 拦掉？ | **要拦**（前端禁用 + 后端 400）。选了患者单位却不声明如何去重，等于把口径决定权交给系统默认 | §1.5.2 已改 |
| **Q5** | 迁移「`ethic_no` 非空 → `approved`」的推断可接受？ | **采纳**，但脚本注释必须写明「这是推断而非事实」；列表对「推断为 approved 但缺批件日期」显示警示，存量不自动降级 | `042` 脚本 + `projects.html` |
| **Q6** | `exempt` / `waived` 是否要求批件号？ | **不要求**。逼填不存在的编号会造假数据 | §2.3.5 |
| **Q7** | 新增 `ETHICS_MANAGE` 还是复用 `WRITE`？ | **新增，只给 PI 与 ADMIN**。复用则 ANALYST 能把课题标成「已批准」，审计链失去意义 | §2.6 |
| **Q8** | `ethic_no` 能否在 `PUT` 中修改？ | **能**，且修改要写 `ETHICS_UPDATE` 审计并需 `ETHICS_MANAGE` | §2.4.1、§2.5.1 |
| **Q9** | 是否加 `pre_analysis`（探索性预分析）状态？ | **加**，作为可选的显式声明，**不是新的必填门槛** | 见下方「Q9 待确认」 |

### Q3 实现注意（改模板时必须一起看）

`PackDeterminismGuardTest` 有 3 处与 `bindingNote` 相关：

| 位置 | 断言内容 | 改模板的影响 |
|---|---|---|
| `:292-306` `sameNoteInBothFiles` | 取 `bindingNote()` 成品，比对 INDEX.md 与 analysis-config.json 两处 | **自动跟随**，无需改 |
| `:325-329` `placeholderIsReplacedWithRealCode` | 断言 `bindingNote()` **就是** `String.format(TEMPLATE, code)`，「不得另加前缀或后缀」 | **自动跟随**（只要不改 `bindingNote()` 方法体） |
| `:629` | 取 `BINDING_NOTE_TEMPLATE.substring(0, 20)` 比对 JSON | **新句必须追加在模板末尾**——插在开头会让前 20 字变化，这条断言要改 |

**结论：新句追加到 `BINDING_NOTE_TEMPLATE` 末尾，三处断言均无需修改。**

### Q9 待确认（阻断 3，已上报主理人）

`pre_analysis` 与 Q5 迁移推断的交互未定：
1. `pre_analysis` 是否要求批件号？按 Q6 逻辑**不该要求**（它比豁免更没有凭据）。
2. `pre_analysis` → `approved` 转换时是否强制补批件号？按「仅 approved 强校验」**应该强制**。
3. **加了 `pre_analysis` 后「留空也能存」是否算解决**：默认 `not_submitted` + approved 强校验已能防止「已批准却缺证据」；`pre_analysis` 只是给明确知道自己在做预分析的人一个选项，**不构成新的必填门槛**。

**此三项不阻塞 T01**：`ethic_status` 是 `VARCHAR(24)`，枚举值在 Java 侧校验、不落 CHECK 约束，故 `042` 的列定义与迁移 `UPDATE` 与枚举取值解耦。

---

## 附：引用的事实清单（供复核）

| 事实 | 文件:行 |
|---|---|
| `total` / `patientTotal` 出自同一条 SQL | `src/main/java/com/ccr/web/ResearchQueryService.java:402-420` |
| `from` 被三条覆盖率查询复用 | `ResearchQueryService.java:397-400`、`:442`、`:466`、`:471` |
| 漏斗逐级累加、分母固定 | `ResearchQueryService.java:603-631` |
| 漏斗末步必然等于队列 total | `ResearchQueryService.java:578-580` |
| `countText` / `countUnit` | `src/main/resources/static/app/cohort.html:2268`、`:2281` |
| 前端注释自陈两数不是同一个量 | `cohort.html:2250-2254` |
| 覆盖率文案写死「条停留」 | `cohort.html:1713-1719` |
| `stay_seq` 在 DDL 但从不写入 | `deploy/sql/mysql/004_p1_dims.sql:84` vs `src/main/java/com/ccr/core/CoreDimLoader.java:63-67` |
| MySQL 5.7 兼容 → 禁用窗口函数 | `src/main/java/com/ccr/web/topic/TopicUnionService.java:33-34` |
| `compileSteps` 是条件唯一来源 | `src/main/java/com/ccr/web/cohort/CohortFilterSql.java:62-67` |
| `CohortFilter` 靠位置构造、必须尾部追加 | `src/main/java/com/ccr/web/cohort/CohortFilter.java:60-64` |
| `withKeyword` 漏字段会静默丢条件 | `CohortFilter.java:294-297` |
| `KNOWN_FIELDS` 未知字段硬报错 | `src/main/java/com/ccr/web/cohort/CohortFilterParser.java:39-53`、`:151-156` |
| `orderBy` 的 tie-breaker | `CohortFilterSql.java:590` |
| `compute_fingerprint` 输入顺序 | `src/main/java/com/ccr/web/stats/pack/PackConsistencyChecker.java:220-260` |
| `BINDING_NOTE_TEMPLATE` 是 static final | `src/main/java/com/ccr/web/stats/pack/PackTextWriter.java:110-118` |
| `bindingNote` 是唯一生产入口 | `PackTextWriter.java:129-133` |
| 课题表 DDL | `deploy/sql/dm/015_research_project.sql:11-35`、`deploy/sql/mysql/015_research_project.sql:18-57` |
| `ethic_no VARCHAR(128)` 可空 | `deploy/sql/dm/015_research_project.sql:21`、`deploy/sql/mysql/015_research_project.sql:40` |
| `pEthic` 输入框无 required | `src/main/resources/static/app/projects.html:66-67` |
| `create` 不校验 ethic | `src/main/java/com/ccr/web/ProjectService.java:352`、`:378-382` |
| **`update` 不认 `ethicNo`** | `src/main/java/com/ccr/web/ProjectService.java:433-557`（可改字段见 `:532-533`） |
| `AuditService.write` 签名与截断 | `src/main/java/com/ccr/web/auth/AuditService.java:67-101` |
| 审计写失败不抛 | `AuditService.java:24-27`、`:97-100` |
| `actions()` 白名单 15 项 | `AuditService.java:159-164` |
| `PROJECT_UPDATE`/`PROJECT_DELETE` 零调用点 | `AuditService.java:162`（白名单内）vs 全仓库 grep |
| `Capability` 13 项 | `src/main/java/com/ccr/web/auth/RolePolicy.java:40-104` |
| `can` 是显式 switch | `RolePolicy.java:146-174` |
| `WRITE` = PI/RA/ANALYST | `RolePolicy.java:161` |
| 建题/改题走 `requireWriter` | `src/main/java/com/ccr/web/ApiController.java:374`、`:400` |
| 403 自动写 `ACCESS_DENIED` | `src/main/java/com/ccr/web/auth/DeniedAuditAdvice.java:116` |
| 课题步骤表是覆盖式 | `deploy/sql/mysql/029_project_step.sql:57-62` |
| 现有最大 SQL 编号 041；MySQL 缺 039 | `ls deploy/sql/dm/`、`ls deploy/sql/mysql/` |
