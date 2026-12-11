# 「主要诊断」识别口径改造：实现设计（2026-12-11）

> 上游任务：队列页「主要诊断覆盖 0/148」。
> 性质：**实现设计 + 只读实测取证**，本文档不含业务代码改动。
> 版本基线：v1.10.0（`ce3434a` 消费水位线 + `35339fc` STG 批号索引）。
> 取证方式：全部行号来自本会话直接读源码；全部数字来自 `tools/dm-probe/*.java`
> 对 `jdbc:dm://<B院生产库>:<PORT>` 的**只读 SELECT**（`conn.setReadOnly(true)`，无 DDL/DML）。

---

## 零、一页版结论

| 问题 | 答案 |
|---|---|
| 根因 | `FactDiagnosisMapper.java:70` 写死 `TYPE_NAME_PRIMARY = "主要诊断"`；`:403` 用它判 `is_primary`；`FactDiagnosisLoader.java:487-490` 用它筛 winner 候选。本库该取值 **0 行**（`diag_type_name` 的 18 个取值里没有「主要诊断」） |
| 有没有第二条独立成因 | **没有**。候选竞争链逐层复现：STG→dim_stay 2,741 → 加住院窗 2,735 → `dim_encounter` 缺行 0。82,564 行入表而 0 行 final，唯一原因就是类型判据命中 0 |
| 改造形态 | 把「主要诊断」从写死字符串改为**可配置的类型优先级列表**（`diagnosis.primary-type-priority`），支持按 `name`（A 院）或 `code`（B 院）指定 |
| 落地到挑选 | 类型优先级成为 `pickFinalPrimary` 的**第一排序键**；现有三键（`diag_time DESC, src_sort_no ASC, src_record_id DESC`）降为**同类型内的 tie-breaker** |
| A 院行为 | **不变**（§4 给出构造性证明，不是断言） |
| B 院修好后 | `is_primary_final='1'` 覆盖 **2,735 / 2,735** 个住院（= encounter 上界）；脓毒队列 **148 / 148** 条停留 |
| 必须让谁看 | 院方信息科：**"你们 HIS 到底把主要诊断记在哪个字段"**（§11）。本设计是**排序兜底**，不是真正的「识别」 |

---

## 一、口径改造方案

### 1.1 为什么必须是"可配置的类型优先级"，而不是换一个写死的字符串

实测这台库的 `diag_type_name` 取值域（`fact_diagnosis`，82,564 行）：

| `diag_type_code` | `diag_type_name` | 源表 `stg_diagnosis` 行数 |
|---|---|---|
| 6 | 初步诊断 | 40,535 |
| 2 | 出院诊断 | 28,058 |
| 1 | 入院诊断 | 14,359 |
| 3 | 门(急)诊诊断 | 5,574 |
| 9 | 补充诊断 | 4,497 |
| 13 | 当前诊断 | 3,553 |
| 7 | 修正诊断 | 1,609 |
| 11 | 损伤中毒诊断 | 930 |
| 8 | 确定诊断 | 634 |
| 5 | 病理诊断 | 277 |
| 4 | 死亡诊断 | 145 |
| 55 | 补充诊断2 | 37 |
| 56 | 补充诊断3 | 9 |
| 10 | 鉴别诊断 | 4 |
| 12 | 术前诊断 | 4 |
| 52 | 结算诊断 | 1 |
| 14 | 术后诊断 | 1 |
| A | 其它诊断 | 1 |
| (null) | (null) | 1,359 |
| —— | **主要诊断** | **0** |

换成任何一个写死的中文串（比如 `"出院诊断"`）都能在本院跑通，但**下一个院再换一套名字就又归零**，
而且归零的表现与「本院没采到诊断」**外观完全一致**（列是空的、覆盖率是 0、对账平衡）。
这一条是本设计的核心动机：**不允许「口径靠猜」**。

同时 `diag_type_code` 实测是**稳定编码**（`code → name` 一对一，交叉表零例外），
所以配置必须同时接受「名称」与「编码」两种写法：
A 院有『主要诊断』这个**名称**、编码未知；B 院编码稳定、名称各异。

### 1.2 配置项

**前缀**：`diagnosis`（顶层，不挂在 `etl:` 下）。

不挂 `etl:` 的理由：`etl:` 段是**资源闸门**（并发/批大小/时间窗），由 `EtlProperties.java:66` 的
`validate()` 校验；本项是**数据语义**（「什么算主要诊断」），必须与 `etl.concurrency` 这类
资源参数分开，否则 `etl.validate()` 的报错信息会把两种性质的问题混在一起印给运维。

**配置类**：`src/main/java/com/ccr/config/DiagnosisProperties.java`

```java
@ConfigurationProperties(prefix = "diagnosis")
public class DiagnosisProperties {
    /** 类型优先级：下标即 rank（0 起，越小越优先） */
    private List<TypeRule> primaryTypePriority = defaultPriority();

    public static class TypeRule {
        private String name;   // 源 diag_type_name，如「主要诊断」
        private String code;   // 源 diag_type_code，如 "2"
    }

    /** @return 1 起的 rank；0 表示不在列表内（= 不参与竞争） */
    public int rankOf(String diagTypeName, String diagTypeCode);

    /** 用于拼 SQL IN 列表，与 rankOf 同源 */
    public List<String> configuredNames();
    public List<String> configuredCodes();

    public List<String> validate();   // 供 StartupVerifier 调用
}
```

### 1.3 默认值（必须两家医院都成立）

```yaml
diagnosis:
  # 「主要诊断」的类型优先级。按顺序取第一条命中的类型；列表外的类型一律不当主要诊断。
  #
  # 【为什么既有 name 又有 code】
  #   A 院：源 diag_type_name='主要诊断'（4,613 条），编码未知 → 只能按 name 配
  #   B 院：编码稳定（2=出院/4=死亡/8=确定/7=修正/1=入院…），名称各异 → 按 code 配
  #   两条路径并存，同一份默认值在两家都成立：A 院命中第 1 条即停；
  #   B 院第 1 条命中 0 行，自然落到第 2 条。
  #
  # 【为什么不把「初步诊断(code=6)」放进来】
  #   它是入院印象，不是最终结论，却占源表 40,535 行（49%）、覆盖 2,697/2,735 个住院。
  #   一旦纳入且排在前面，winner 会退化成「入院第一印象」——实测临床合理率仅 27/104
  #   （见 §附录 A.3）。排除它之后覆盖率仍是 2,735，一分不差（因为它总是与其它类型并存）。
  primary-type-priority:
    - name: "主要诊断"      # A 院
    - code: "2"            # 出院诊断    —— 病案首页的最终结论
    - code: "4"            # 死亡诊断
    - code: "8"            # 确定诊断
    - code: "7"            # 修正诊断
    - code: "1"            # 入院诊断
    - code: "13"           # 当前诊断
    - code: "9"            # 补充诊断
    - code: "3"            # 门(急)诊诊断
    - code: "5"            # 病理诊断
    - code: "11"           # 损伤中毒诊断
    - code: "10"           # 鉴别诊断
    - code: "12"           # 术前诊断
    - code: "14"           # 术后诊断
    - code: "55"           # 补充诊断2
    - code: "56"           # 补充诊断3
    - code: "52"           # 结算诊断
```

**排序理由（逐条可答辩）**：

| rank | 类型 | 为什么在这个位置 |
|---|---|---|
| 1 | 主要诊断（name） | A 院的显式声明，最高优先。A 院命中即停，行为与改造前完全一致 |
| 2 | 出院诊断(2) | 病案首页的**最终结论**，是「本次为什么住院」的正式答案。B 院实测占 winner 的 2,294/2,735（83.9%） |
| 3 | 死亡诊断(4) | 终局结论，但**不能排在出院之前**：死亡诊断是「根本死亡原因」，与「主要诊断」不是同一个概念（如「多发伤」死亡而主诊断是「失血性休克」）。它只在无出院诊断时兜底（实测 3 个住院） |
| 4 | 确定诊断(8) | 病理/检验已确证的结论，比「入院印象」可靠 |
| 5 | 修正诊断(7) | 后出的更正；单条修正不足以代表整次住院，但它比入院诊断更接近最终结论 |
| 6 | 入院诊断(1) | 收治理由，通常与主诊断一致（实测兜底命中 378 个住院） |
| 7–17 | 其余 | 按「离最终结论的距离」递减排列。全部纳入是必要的：只用前 5 类会漏掉 21 个住院（2,714 vs 2,735，见 §附录 A.4 场景 D） |

**显式排除**（不在列表内，按设计永不参与竞争）：

| 类型 | 排除理由 |
|---|---|
| 初步诊断(6) | 入院第一印象。占源表 49%，纳入会把它变成事实上的「主要诊断」 |
| 其它诊断(A) | 实测仅 1 行，覆盖 0 个住院（`enc_with_other = 0`），配了也是死规则 |
| (null) | 1,359 行类型为空，无可判 |

### 1.4 解析与校验逻辑

`DiagnosisProperties.validate()`（返回错误列表，由 `StartupVerifier` 汇总后拒绝启动，
与 `EtlProperties.java:66` / `DqProperties.java:52` 同一形态）：

| # | 校验 | 级别 | 为什么必须拦 |
|---|---|---|---|
| 1 | 列表为空或 null | **阻断** | 空列表 = `is_primary_final` 恒 `'0'`，**正是本次要修的那个形态**。允许它存在等于把 bug 装进配置 |
| 2 | 条目同时给了 `name` 和 `code` | **阻断** | 同一个类型拿到两个 rank，优先级含义不确定 |
| 3 | 条目两者都为空白 | **阻断** | 这是一条**永不命中**的规则。它不报错、不影响其它规则，只会让"我配了 5 条"变成实际 4 条 |
| 4 | `code` 含空白或长度 > 8 | **阻断** | 与 `stg_diagnosis.diag_type_code` 的实际宽度（实测 1–2 字符）不符，几乎肯定是手滑 |
| 5 | `name` 长度 > 150 | **阻断** | 超过 `fact_diagnosis.diag_type_name` 列宽（`FactDiagnosisMapper.java:90` 的 `MAX_DIAG_TYPE_LENGTH`），永远匹配不到 |
| 6 | 列表内重复项（同名或同码） | 仅 WARN 日志 | 以首个（最高 rank）为准。重复通常是复制粘贴，不影响正确性，不该阻断启动 |
| 7 | 二进制/不可打印字符 | **阻断** | 从 Word 粘进来的全角引号、零宽空格是最常见的"看起来一模一样但匹配不到" |

**解析规则（唯一入口 `rankOf`）**：
1. `diagTypeName` / `diagTypeCode` 先 `trim()`（与 `FactDiagnosisMapper.java:372-378` 的口径一致：
   源侧存在 `' 主要诊断 '` 这种带空白的形式）。
2. `code` 比较**忽略大小写**（实测存在 `'A'` 这一个字母编码）。
3. 按列表顺序返回第一个命中的 `rank`（1 起）；都不命中返回 `0`。
4. **`name` 与 `code` 的比较不区分先后**：同一个条目里二选一已由校验 #2 保证。

**启动期日志**（`StartupVerifier` 校验通过后打印，供现场对账）：
```
diagnosis.primary-type-priority 共 17 条：1=name:主要诊断 2=code:2 3=code:4 …
```
这一行是「现场配的和实际生效的是不是同一份」的唯一凭据。`install.sh` 现场作业单会引用它。

### 1.5 为什么不用其它线索（全部实测反证，不是推测）

| 线索 | 实测 | 判定 |
|---|---|---|
| `diag_type`（TINYINT 1/2） | `diag_type=1→diag_kind_name='西医'` 95,670 行；`=2→'中医'` 4,478 行；`=2` 覆盖初步(3,441)/入院(807)/补充(93)/出院(92)/门急诊(35) **全部类型** | **不是主/次标志，是西医/中医体系标记**。不可用作判据 |
| `diag_level` | 69,974 行**无一非空** | 源注释写"01主要/02次要"但从未写入。按它判得 0 条 |
| `src_sort_no` | 全库 = 1（101,566 行，单一取值） | 无区分度。仍保留为第 3 排序键（其它院可能有值） |
| `patient_diagnosis_rel` | **0 行**（表空） | 不可用 |
| `patient_info.out_hospital_diagnosis` | 4,237 行**全空** | 不可用 |
| `patient_doc_out_hospital_case` | **0 行** | 不可用 |
| `patient_info.diagnosis_content`（CLOB） | 4,233/4,237 非空，但**全是单个短诊断名**（「肺部重症感染」「肺炎」），含「主要」字样 **0 行**；与 winner 一致率仅 112/5,455 | **不是主要诊断字段，也不是诊断列表** |

### 1.6 「同一类型内部有没有主次顺序」——决定性发现

若「出院诊断是按主次顺序录入的」，那么类型内 `diag_time ASC` 就能拿到真主诊断。
**实测不支持这个假设**：

- 同一住院的出院诊断平均 **9.6 条**（28,046 行 / 2,910 停留）；
- 同一住院内 `diag_time` 有 1 个取值的仅 175 个住院，2 个取值的 246 个，3–43 个的合计 2,000+ 个
  —— 类型内部有**真实时序**，但时序反映的是"什么时候录的"，不是"哪个是主"；
- 按 `diag_time DESC`（现口径）挑，脓毒队列 104 住院挑出的是「脑动脉粥样硬化」「高钠血症」
  「超声心动图异常」「前列腺钙化灶」——**并发症/既往症，不是主诊断**；
- 按 `diag_time ASC` 挑，挑出「重症肺炎」「脓毒血症」「肝脓肿」「肺部感染」，
  但临床合理率**也只有 27/104**（DESC 是 19/104）。

**结论：这台库的源数据里没有可靠的主诊断语义。** 本设计因此是一个**排序兜底**（best-effort），
不是「识别」。这一点必须写进页面文案与论文口径（§11），不能靠"挑得还行"混过去。

因此**不引入类型内方向配置**（YAGNI：27 vs 19 不是信号，且会破坏 A 院的既有行为）。
若院方后续确认"出院诊断第一条即主诊断"，追加方式见 §11.2。

---

## 二、优先级如何落地到 `pickFinalPrimary`

### 2.1 现在的三键 vs 改造后的四键

**改造前**（`FactDiagnosisLoader.java:177-183`，三键）：

```
diag_time DESC  →  src_sort_no ASC  →  src_record_id DESC
```

**改造后**（四键，新键插在**第一位**）：

```
type_rank ASC  →  diag_time DESC  →  src_sort_no ASC  →  src_record_id DESC
```

| 键 | 作用域 | 变化 |
|---|---|---|
| `type_rank` | **跨类型**：决定"出院诊断永远压过入院诊断，无论时间" | **新增，第一优先** |
| `diag_time DESC` | 只在该 rank 内部生效 | 语义收窄：从"全局最晚"变成"同类型内最晚" |
| `src_sort_no ASC` | 同上 | 语义收窄；实测全库=1，实际上不参与 |
| `src_record_id DESC` | 同上 | 保留原职：**定序兜底**（前三键全相同时结论必须确定，否则两次装载挑出不同行） |

### 2.2 这也是一处**有意的语义变更**，必须写清

改造前 `diag_time DESC` 是最强键，意味着「一条 late 的补充诊断可以顶掉出院诊断」。
改造后**类型优先于时间**。实测这台库的影响：出院诊断成为 83.9% 住院的 winner
（2,294/2,735），而改造前若只放开类型、仍让时间做主，会把大量「补充诊断」挑成主诊断
（补充诊断 4,497 行、覆盖 2,647 个住院，时间普遍晚于出院诊断）。

**这不是回归，是修正**：一次住院的「主要诊断」由它在**病案首页的类别**决定，
不由"最后被录入"决定。原来的 `DESC` 之所以看着能用，是因为 A 院的候选集**只有**
『主要诊断』这一类，同一类内比较时间才勉强合理。

### 2.3 代码落点

| 位置 | 现状 | 改造 |
|---|---|---|
| `FactDiagnosisLoader.java:485-487` | `WHERE diag_type_name = ?` | `WHERE (diag_type_name IN (?,…) OR diag_type_code IN (?,…))`，两个 IN 列表由 `DiagnosisProperties.configuredNames()/configuredCodes()` 生成 |
| `:489-490` | `ps.setString(1, TYPE_NAME_PRIMARY)` | 按列表逐项 bind |
| `:536-537` | `new PrimaryCandidate(encounterId, srcRecordId, diagTime, sortNo)` | 加第 5 个分量 `typeRank`（`rankOf()` 求得） |
| `:177-183` | `FINAL_PRIMARY_ORDER` 三键 | 首位插 `Comparator.comparingInt(PrimaryCandidate::typeRank)` |
| `:885-887` | `record PrimaryCandidate(long, String, Instant, Integer)` | 加 `int typeRank` + 4 参兼容构造器（`typeRank = UNRANKED = 999`），**9 处既有测试调用点不必改**（见 §5） |
| `FactDiagnosisMapper.java:403` | `TYPE_NAME_PRIMARY.equals(diagTypeName)` | `rankOf(diagTypeName, diagTypeCode) > 0` |

**关键约束：候选 SQL 的成员判定与 `is_primary` 的判定必须同源。**
两处都只能调 `DiagnosisProperties`，不许各写一份逻辑。理由：
若 SQL 用一套、Mapper 用另一套（例如 SQL 里 `IN` 了 `初步诊断` 而 `rankOf` 返回 0），
会出现「winner 落在一条 `is_primary='0'` 的行上」——`is_primary_final` 与 `is_primary`
不再是子集关系，页面上看不出问题，但 §6 判据 5 会红，而**排查方向会被完全带偏**。

**必须保留的既有约束**（改 SQL 时最容易顺手改坏的两条）：
1. **不加 `load_batch = ?`**（`FactDiagnosisLoader.java:452-472` 的整段理由）：
   winner 是**住院级派生属性**，跨批次累积的表里按本批过滤会让同一住院出现两行 `'1'`。
2. **窗外候选不进竞争**（`:531-535`）：winner 只能出自"会真正入表"的行，
   否则该住院一条 `'1'` 都没有，而 `filtered` 会把它归类为"正常形态"。

### 2.4 调用时序

```mermaid
sequenceDiagram
    participant Sched as EtlScheduler
    participant L as FactDiagnosisLoader
    participant CS as ConsumeStart
    participant Props as DiagnosisProperties
    participant DB as research DB (zing_ccr_db_prod)
    participant PK as pickFinalPrimary
    participant M as FactDiagnosisMapper

    Sched->>L: load(loadBatch)
    L->>CS: resolve(etl_fact_diagnosis, stg_diagnosis)
    CS-->>L: from（已消费水位线，首次为空串）
    L->>DB: countSource(from, loadBatch)
    L->>DB: readStays() → Map<srcStayId, StayRef>
    L->>DB: readEncounters() → Map<encounterId, EncounterWindow>
    Note over L: stays/windows 为空 → 抛错（早于删除，见 :222-238）
    L->>Props: configuredNames() / configuredCodes()
    Props-->>L: [主要诊断] / [2,4,8,7,1,…]
    L->>DB: SELECT src_patient_id, src_record_id, diag_time, src_sort_no,<br/>diag_type_name, diag_type_code FROM stg_diagnosis<br/>WHERE (name IN … OR code IN …)   ← 不带 load_batch
    DB-->>L: 候选行（全表；改造前该条件是『主要诊断』= 0 行）
    loop 每个候选
        L->>L: 解析停留 → 无则跳过
        L->>Props: rankOf(name, code) → rank
        L->>L: window.contains(diagTime)? 否 → 跳过
        L->>L: candidates.add(PrimaryCandidate(enc, recId, time, sortNo, rank))
    end
    L->>PK: pickFinalPrimary(candidates)
    PK->>PK: merge(encounterId, 四键比较)
    PK-->>L: Map<encounterId, winnerSrcRecordId>
    alt candidates 为空且源行 > 0
        L->>L: log.error("类型优先级一条都没命中，请核对 diagnosis.primary-type-priority")
    end
    L->>DB: deleteBatch(from, loadBatch)
    L->>M: new FactDiagnosisMapper(stays, windows, finalPrimary, loadBatch, props)
    loop 每 5,000 行
        L->>M: map(SourceRow, loadedAt)
        M->>Props: rankOf(name, code) → is_primary
        M->>M: winner == srcRecordId → is_primary_final
        L->>DB: DELETE 业务键 + INSERT（同事务）
        L->>DB: demoteStaleFinal(touchedEncounters)
    end
    L->>DB: advanceConsumed(etl_fact_diagnosis, stg_diagnosis, loadBatch)
```

页面侧（改造后不变，只是分子终于非零）：

```mermaid
sequenceDiagram
    participant U as 研究者（cohort.html）
    participant Q as ResearchQueryService
    participant DB as fact_diagnosis

    U->>Q: POST /api/cohort（含 diagnosisKeywords=["脓毒症"]）
    Q->>DB: COUNT(*) FROM dim_stay + EXISTS(diag_name LIKE '%脓毒%')
    Note over Q: 148 条停留（改造前后都一样，<br/>CohortFilterSql:529 匹配全部类型，不看 is_primary）
    Q->>DB: COUNT(*) … AND EXISTS(is_primary_final='1')
    DB-->>Q: 148（改造前 0）
    Q-->>U: diagnosisCoverage {covered:148, total:148, percent:100}
    Q->>DB: SELECT MAX(dg.diag_name) … AND is_primary_final='1')
    DB-->>Q: 「脓毒血症」等
    Q-->>U: 列表「主要诊断」列（改造前全是「—」）
```

---

## 三、`is_primary` 与 `is_primary_final` 的语义重定义

### 3.1 现状盘点（谁在用）

| 列 | 写入点 | **读取点** |
|---|---|---|
| `is_primary` | `FactDiagnosisMapper.java:403-404` | **全仓 0 处**。`CohortFilterSql.java:505` 的注释明确写「**不匹配 is_primary**」；`ResearchQueryService` 只用 `is_primary_final`；`Table1Variables.java:219-232/310-328` 只用 `diag_name`；前端 `cohort.html` 不含该字段 |
| `is_primary_final` | `FactDiagnosisMapper.java:409-410` | 3 处：`ResearchQueryService.java:497-502`（覆盖率分子）、`:563-565`（列表「主要诊断」列）、`:1120-1145`（`cohortRow` 取该列） |

**`is_primary` 目前是一个零消费方的列，且在本库恒为 `'0'`。**
（`dcrit.out` A 段实测：82,564 行，`is_primary='1'` **0 行**。）

### 3.2 重定义

| 列 | 改造后语义 | 消费方 | 为什么保留 |
|---|---|---|---|
| **`is_primary`** | **「这一行属于本次口径认定的主要诊断候选类型」**（`rankOf > 0`），一次住院可多条 | 暂无页面消费方；**有装载期与运维诊断消费方** | 见 3.3 |
| **`is_primary_final`** | 「本次住院在候选中按四键挑出的**唯一** winner」，每次住院至多一行 | 覆盖率分子、列表「主要诊断」列 | 语义不变，只是候选集来源从"写死字符串"变成"配置列表" |

**`is_primary_final ⊆ is_primary` 是一条硬不变式**（§6 判据 5 守它）。

### 3.3 `is_primary` 该保留还是删掉？——保留，并给它一个真用途

三个选项：

| 方案 | 代价 | 判定 |
|---|---|---|
| A. 删列 | 改 026 两侧 DDL + 存量库 `DROP COLUMN` 迁移 + `INSERT_COLUMNS` 17→16 + `bind` 下标全改 + §5 里 4 条测试重写。**风险最高的一类改动**（本项目出过"插一列整体错一位"的事故，`FactDiagnosisLoader.java:133-140` 就是为这次事故写的） | ✗ 收益（省一个 CHAR(1)）与风险完全不对等 |
| B. 保留旧语义（源侧 `'主要诊断'` 声明） | 零代码。但本库**永久恒为 `'0'`** —— 一个永远为 0 的布尔列，下一个人一定会去"修"它（最可能的修法是让它等于 `is_primary_final`，那就真的冗余了） | ✗ 留一个已知会误导读者的列 |
| C. **重定义为"候选标记"** | 一次 `rankOf` 调用，无 DDL 结构变更（只改注释，§7 的 052） | ✓ **采纳** |

**方案 C 的真实价值（不是"给列找个活干"）**：

它把这次事故的**失效信号**变成可查的：

```sql
-- 一次查询区分两种「主要诊断列全空」的成因
SELECT SUM(CASE WHEN is_primary='1'   THEN 1 ELSE 0 END) AS candidate_rows,
       SUM(CASE WHEN is_primary_final='1' THEN 1 ELSE 0 END) AS final_rows,
       COUNT(DISTINCT CASE WHEN is_primary='1' THEN encounter_id END) AS candidate_enc
FROM zing_ccr_db_prod.fact_diagnosis WHERE del_flag='0';
```

- `candidate_rows = 0` → **配置的类型一条都没命中**（本库改造前的形态：0 / 0）
- `candidate_rows > 0 && final_rows = 0` → **窗过滤或停留解析把候选全吃掉了**（另一类 bug）
- 两者都 > 0 → 口径通了

改造前这两种成因在页面上**完全同形**（都是「—」+ 覆盖率 0），只能靠人读 ETL 日志。
这一列是唯一能在**数据层**把它们分开的东西。

### 3.4 同时补一道装载期自曝（这才是"0/148 没被发现"的真修法）

`FactDiagnosisLoader.java:543-544` 现在只有一条 INFO：`主要诊断候选 N 行，覆盖 M 次住院`。
0 行时它照样是 INFO，混在几百行日志里没人看。改造后：

| 条件 | 级别 | 文案要求 |
|---|---|---|
| `candidates.isEmpty() && source > 0` | **ERROR** | 必须点明是**配置**问题，并打印当前配置的 17 条规则与源表的实际取值域提示 |
| `finalPrimary.isEmpty() && tally.loaded > 0` | **ERROR** | 点明"有行入表但一行 final 都没有"，附 `is_primary` 计数，指向 §3.3 的两分法查询 |
| 正常 | INFO | 追加「各 rank 命中住院数 top5」，供现场核对配置是否按预期生效 |

理由：**下一个院换第三套命名时，这条 ERROR 是唯一会主动喊出来的东西。**
覆盖率 0/148 会显示在页面上，但要有人正好打开那一页、并且知道"0 不正常"。
装载期 ERROR 会进 ETL 任务日志与 `RULE-ETL-FAILED` 通知链路。

---

## 四、兼容性：A 院行为不变的**证明**（不是断言）

### 4.1 命题

设 A 院某次住院 `E` 在改造前的候选集为 `C_old = {行 | diag_type_name='主要诊断' ∧ 窗内 ∧ 停留可解析}`，
改造后的候选集为 `C_new`，winner 分别为 `w_old = argmin_{C_old}(三键)`、`w_new = argmin_{C_new}(四键)`。
**求证：对每一个 `C_old ≠ ∅` 的住院，`w_new = w_old`。**

### 4.2 证明

1. **`C_old ⊆ C_new`**：默认配置第 1 条是 `name: "主要诊断"`（§1.3），
   `rankOf` 对 `diag_type_name='主要诊断'` 的行返回 `1`（> 0，属候选）。
   改造后 SQL 的成员判定正是 `rankOf > 0`（§2.3 同源约束），故 `C_old` 的每一行都在 `C_new` 里。
2. **`C_old` 内所有行的 `type_rank` 都等于 1**：`rankOf` 返回**首个**命中的 rank（§1.4 规则 3），
   而第 1 条规则就命中，故不会再往下走到 `code: "2"` 等条目。
3. **同 rank 内比较 = 三键比较**：四键比较器在第 1 键相等时，
   余下三键与 `FINAL_PRIMARY_ORDER`（`:177-183`）**逐位相同且顺序相同**。
4. 由 1–3：`argmin_{C_new}(四键)` 若落在 `type_rank=1` 的某行上，则它就是 `argmin_{C_old}(三键)`；
   若落在 `type_rank>1` 的行上，说明 `C_old` 为空 —— 与前提 `C_old ≠ ∅` 矛盾。
5. 故 `w_new = w_old`。∎

### 4.3 这个证明能被"跑起来验证"，不是纸面推理

`tools/dm-probe/DiagPrimarySimProbe.java` 的场景 E（`dpsp.out` 第 4 段）
已经在**没有任何候选属于『主要诊断』的库**上验证了配置形态本身可用：

```
scenario E_name_first  enc_with_winner = 2,735 / enc_total = 2,735
```

而 A 院的验证方式（**上线前必须做，不能只信 §4.2**）：

| 步骤 | SQL / 操作 | 通过标准 |
|---|---|---|
| 1 | 部署前在 A 院库执行 `SELECT diag_type_name, COUNT(*) FROM stg_diagnosis GROUP BY 1 ORDER BY 2 DESC;` | 必须出现『主要诊断』这一行（预期 4,613 量级） |
| 2 | 记录基线：`SELECT COUNT(DISTINCT encounter_id) FROM fact_diagnosis WHERE del_flag='0' AND is_primary_final='1';` | 记下数字，**这就是 A 院的上界**（不是 2,735，A 院的基数不同） |
| 3 | 升级 + 重算（§7）后执行同一句 | **必须与步骤 2 相同**。不同即 §4.2 的前提被破坏（最可能：A 院默认配置里第 1 条应改成大小写/全半角变体） |
| 4 | `SELECT diag_type_code, COUNT(DISTINCT encounter_id) FROM fact_diagnosis WHERE is_primary_final='1' GROUP BY 1;` | 应**只有一个取值**（全部来自『主要诊断』那一类）。出现第二个取值 = 部分住院落了兜底，需人工看这些住院的源数据 |

### 4.4 反过来的兼容性：B 院改造前 0、改造后 2,735

B 院不存在"回退"风险（0 → 2,735 只可能变好），但有一条**必须防的过度修复**：
把 `初步诊断(6)` 加进列表。§6 判据 4 专门守它（`code='6'` 必须在 winner 分布里**缺席**）。

---

## 五、对既有测试的影响（逐文件逐断言）

### 5.1 `src/test/java/com/ccr/core/FactDiagnosisMapperTest.java`（636 行）

| 用例 | 行号 | 改造后 | 处理 |
|---|---|---|---|
| `isPrimaryOnlyForMainDiagnosisTypeName` | `:91-110` | **必红** | 断言「只有 `'主要诊断'` 是 `'1'`，`'其它诊断'/'门诊诊断'/'入院初诊'/'损伤和中毒的外部原因'/'根本死亡原因'` 全部 `'0'`」。改造后 `主诊断` 仍 `'1'`（配置第 1 条），但这 5 个串里若有一个落在配置内就会红；更要紧的是**它把 A 院的取值域写死进了断言**（B 院的取值是「门(急)诊诊断」而非「门诊诊断」）。改写为：默认配置下 `'主要诊断'→'1'`；`'其它诊断'→'0'`；`'初步诊断'→'0'`（**显式守住"排除初诊"这条取舍**） |
| `nullDiagnosisTypeNameIsNotPrimary` | `:112-120` | 绿（`null` 不在任何列表内） | 追加反向用例：`name=null` 但 `code="2"` → 必须 `'1'`（B 院主路径） |
| `diagLevelNeverDecidesPrimary` | `:122-135` | 绿 | 补一句断言：`diag_level='01'` + `code='6'`（初诊）→ 仍 `'0'`，守住"不借其它列" |
| `diagTypeNameTrimmedBeforePrimaryDecision` | `:354-368` | 绿（trim 在 `rankOf` 之前） | 追加 `' 2 '`（带空白 code）→ `'1'` |
| `onlyWinnerIsPrimaryFinal` | `:374-395` | 绿（默认配置含 `'主要诊断'`） | 保留；补一条「`rank` 压过 `diag_time`」用例（见下） |
| `noFinalWhenEncounterHasNoPrimary` | `:397-416` | 绿（`'其它诊断'` 不在配置内） | 保留，注释里的"源侧没给主要诊断这个类别"改为"没有任何行的类型在优先级列表内" |
| **`pickFinalPrimaryOrdering`** | `:418-451` | **绿但覆盖不足** | 4 参构造返回 `typeRank=UNRANKED`，所有候选同 rank → 三键行为一字不变。**必须新增**：`rank=1, time=T1` vs `rank=2, time=T2` → 必须选 `rank=1`（这是新口径**唯一**的行为证明，缺了它等于新逻辑零测试） |
| **`finalPrimaryIsUniqueAcrossBatches`** | `:510-541` | **必红** | 静态断言 `loader.contains("WHERE diag_type_name = ?")`（`:521`）——SQL 改成 `IN (...)` 后不成立。**改写时必须保住它的本意**：仍要断言 `assertFalse(loader.contains("WHERE load_batch = ? AND diag_type"))`（跨批次唯一性的守卫）、`demoteStaleFinal`、`AND src_record_id <> ?`、`tally.demoted`、`!window.contains(diagTime)`。**不要**改成断言新的 SQL 串（那是把实现细节钉死，下一次改 SQL 又红） |
| `insertColumnsMatchDdl` | `:457-491` | 绿 | 17 列不变；它只比列名不比注释，故 026 注释变更（§7）不影响它 |
| `missingWindowHandlingIsConsistentBetweenLoaderAndMapper` | `:543-569` | 绿 | 无影响（`OPEN_ENDED` 口径未变） |
| `filteredIsExpectedToBeTheMajority` | `:571-597` | 绿 | 无影响 |
| 类注释 | `:23-44` | **必改** | 第 28 行「`is_primary` 的唯一判据是源 `diag_type_name='主要诊断'`」与第 36-38 行排序描述都会变成错的。**注释错比代码错更贵**——本项目已有多次"注释里写过时数字"的教训（`FactDiagnosisLoader.java:516-522`） |

### 5.2 `src/test/java/com/ccr/config/DiagnosisPropertiesTest.java`（**新建**）

参照 `EtlPropertiesTest.java:22-28` 的形态（默认值必须自洽 + 校验必须点到具体键）：

| 用例 | 断言 |
|---|---|
| 默认值可用 | `new DiagnosisProperties().validate()` 为空 |
| 默认值覆盖两家院 | `rankOf("主要诊断", null) == 1`；`rankOf("出院诊断", "2") == 2`；`rankOf("初步诊断", "6") == 0` |
| 大小写 | `rankOf(null, "a") == rankOf(null, "A")` |
| trim | `rankOf(" 主要诊断 ", null) == 1` |
| 空列表 | `validate()` 非空，且消息含 `diagnosis.primary-type-priority` |
| name+code 同时给 | `validate()` 非空，且点名第几条 |
| 两者都空 | `validate()` 非空 |
| 超长 name | `validate()` 非空 |
| **默认值必须在"两院并存"下都成立** | 用 §附录 A.1 的 18 个真实取值构造断言：**每一个**取值都必须落在"命中 rank"或"显式排除"之一，不允许"没人管"的取值 |

### 5.3 其它测试文件

| 文件 | 影响 |
|---|---|
| `src/test/java/com/ccr/startup/StartupVerifierTest.java:38` | **编译必红**：`new StartupVerifier(...)` 是 7 参构造，加 `DiagnosisProperties` 后变 8 参。同步改一处即可 |
| `src/test/java/com/ccr/startup/SqlManifestTest.java:397-410`（`commentScriptCountMatchesArray`） | **必红**：`install.sh:472` 的 `# 43 份建表脚本` 与 `SQL_FILES` 实际长度（43）必须同步改为 44。**红是好事**——它证明清单守卫生效 |
| `SqlManifestTest.java:225-240`（pack.js `expected` vs install.sh `SQL_FILES`） | 新增 `052_diag_primary_semantics.sql` 必须**两处同时登记**，漏一处红 |
| `SqlManifestTest.java:196-209`（`KEY_TOTAL`） | **不受影响**（`KEY_TOTAL=49` 数的是表，052 不建表） |
| `SqlManifestTest.java:129-157`（可选脚本登记） | 不受影响（052 进 `SQL_FILES` 自动执行，不进 `OPTIONAL_SQL_FILES`） |
| `src/test/java/com/ccr/web/cohort/CohortFilterTest.java` | 不动。它断言的是「诊断筛选匹配全部类型、不看 `is_primary`」（`:601-624`），改造后依然成立，且**必须保持成立**（否则"按病种提队列"会退化成"只匹配主诊断"，漏掉把糖尿病写在其它诊断里的病人） |
| `src/test/java/com/ccr/web/stats/Table1GuardTest.java:243/:287` | 不动（只断言 `Table1Variables` 里出现 `fact_diagnosis`） |
| `src/test/java/com/ccr/core/ConsumeWatermarkTest.java` | 不动（方向 C 的产物，与本改造正交） |

### 5.4 一个容易漏的点

`FactDiagnosisEtlConfig.java:30` 的 `new FactDiagnosisLoader(registry::getEtl, db, mysql)` 是
**唯一的生产构造点**，但 `FactDiagnosisMapperTest.java:498-501` 也直接 `new FactDiagnosisLoader(...)` 两次。
若给 `FactDiagnosisLoader` 加构造参数 `DiagnosisProperties`，这两处测试也要改。
**建议**：`DiagnosisProperties` 由 `FactDiagnosisEtlConfig` 注入进 Loader 构造函数（**必填**，
构造期 `Objects.requireNonNull`），测试侧传 `new DiagnosisProperties()`（默认值）。
不要做成 `setter` 或可选参数——可选就意味着有一条路径会用"没有配置"的状态跑，那正是本 bug 的形态。

---

## 六、判据：怎么证明修好了（修复被回退时必红）

> 全部判据只读，跑在 `zing_ccr_db_prod`（科研目标库）。
> 基数说明：**2,735 = `fact_diagnosis` 里有诊断行的住院数（上界）**；
> **148 = 脓毒队列的停留数（`dim_stay` 行数）**。
> 这两个数**不是同一个量纲**，任何"相差 109"式的跨层相减都无意义
> （详见 `ResearchQueryService.java:1000-1030` 的既有告诫）。

### 判据 1（核心）：`is_primary_final` 从 0 变成 2,735，且"至多一行"成立

```sql
SELECT COUNT(DISTINCT encounter_id) AS enc_with_final,
       COUNT(*)                     AS final_rows
FROM zing_ccr_db_prod.fact_diagnosis
WHERE del_flag = '0' AND is_primary_final = '1';
```

| | `enc_with_final` | `final_rows` |
|---|---|---|
| 修复前（实测 `dcrit.out` A 段） | **0** | **0** |
| 修复后（预期） | **2,735** | **2,735** |
| 回退（把 `TYPE_NAME_PRIMARY` 写死回来） | 0 | 0 |

**两个数必须相等**，这本身是 026 表头承诺的「每次住院至多一行」（`deploy/sql/dm/026_fact_diagnosis.sql:60-61`
的列注释）。`final_rows > enc_with_final` 说明 `demoteStaleFinal` 失效了。

**为什么上界是 2,735 而不是 3,474**：`dim_encounter` 共 3,474 行，其中 739 个住院在
`fact_diagnosis` 里一行都没有（源侧没录诊断 / 全部落在住院窗外）。给这 739 个住院变出一个
winner 只能靠伪造。**判据要求"等于 2,735"而不是"接近 100%"，就是为了让伪造无法通过。**

### 判据 2（队列页口径）：脓毒队列 148 / 148

```sql
SELECT COUNT(*) AS stays_total,
       SUM(CASE WHEN EXISTS (
             SELECT 1 FROM zing_ccr_db_prod.fact_diagnosis dg
             WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0'
               AND dg.is_primary_final = '1') THEN 1 ELSE 0 END) AS stays_covered
FROM zing_ccr_db_prod.dim_stay s
WHERE s.del_flag = '0'
  AND EXISTS (SELECT 1 FROM zing_ccr_db_prod.fact_diagnosis dg
              WHERE dg.encounter_id = s.encounter_id AND dg.del_flag = '0'
                AND dg.diag_name LIKE '%脓毒%');
```

| | `stays_total` | `stays_covered` |
|---|---|---|
| 修复前（现场症状） | 148 | **0** |
| 修复后（预期） | 148 | **148** |
| 回退 | 148 | 0 |

> 这条是端到端的：`stays_total` 由 `CohortFilterSql.java:529-534` 的筛选算出（它匹配**全部**诊断类型，
> 改造前后都是 148），`stays_covered` 由 `ResearchQueryService.java:497-502` 的覆盖率分子算出。
> 两者同时对上，才说明「筛选能命中」与「显示能取到」不再是两回事。

### 判据 3：winner 必须能追溯到一条真实的 STG 行（防伪造）

```sql
SELECT COUNT(*) AS orphans
FROM zing_ccr_db_prod.fact_diagnosis dg
WHERE dg.del_flag = '0' AND dg.is_primary_final = '1'
  AND NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.stg_diagnosis sg
                  WHERE sg.src_record_id = dg.src_record_id);
```

**预期 0。** 非 0 说明 winner 是"造"出来的（例如按 encounter 随便填了个名字），
那种修复能让判据 1、2 全绿，却会把错误的诊断写进论文。

### 判据 4：winner 的类型分布必须与配置**逐项**一致（防过度修复 + 反校验配置生效）

```sql
SELECT diag_type_code, diag_type_name, COUNT(DISTINCT encounter_id) AS enc_cnt
FROM zing_ccr_db_prod.fact_diagnosis
WHERE del_flag = '0' AND is_primary_final = '1'
GROUP BY diag_type_code, diag_type_name
ORDER BY enc_cnt DESC;
```

**预期结果（8 行，合计 2,735）**：

| `diag_type_code` | `diag_type_name` | `enc_cnt` |
|---|---|---|
| `2` | 出院诊断 | 2,294 |
| `1` | 入院诊断 | 378 |
| `7` | 修正诊断 | 26 |
| `3` | 门(急)诊诊断 | 17 |
| `8` | 确定诊断 | 15 |
| `13` | 当前诊断 | 3 |
| `9` | 补充诊断 | 1 |
| `4` | 死亡诊断 | 1 |

**必须同时成立的三条**：
1. **第一行是 `2`（出院诊断）**，且 `2,294 / 2,735 = 83.9%`。如果第一行是 `6`（初步诊断），
   说明列表里混进了初诊 → 只是把 bug 换了个方向（`2,697` 个住院会拿到"入院第一印象"）。
2. **`6`（初步诊断）必须缺席**。用 `ELSE 999` 兜底实现时它会以 2,697 个住院冲到第一行。
   这条判据把"我是按配置列表挑的"和"我是兜底随便挑的"分成两个可区分的世界。
3. **合计 = 2,735**，且与判据 1 的 `enc_with_final` 相等。

> 这条判据与「类型内方向」无关：无论出院诊断内部用 `DESC` 还是 `ASC`，类型分布几乎不变
> （实测两种方向下出院诊断都是 2,294）。它守的是**类型列表是否生效**，不是内容对不对。

### 判据 5：`is_primary_final ⊆ is_primary`（两个标志不脱钩）

```sql
SELECT COUNT(*) AS final_without_candidate
FROM zing_ccr_db_prod.fact_diagnosis
WHERE del_flag = '0' AND is_primary_final = '1' AND is_primary <> '1';
```

**预期 0。** 配套正向基线：

```sql
SELECT COUNT(DISTINCT encounter_id) AS candidate_enc
FROM zing_ccr_db_prod.fact_diagnosis
WHERE del_flag = '0' AND is_primary = '1';
```

**预期 2,735**（= `dptp.out` D 段的 `enc_with_candidate`）。

> **行数不写死**：`is_primary='1'` 的行级总数（类型在列表内的所有行）本会话**没有实测落盘**，
> 故此处只给住院级 2,735。上线后实测记入 `docs/`，不要凭估算填一个数进来
> —— 本项目已撤过一次"溯源不到探针输出"的数字（`ResearchQueryService.java:1035-1040`）。

### 判据 6（人工，无法自动化）：抽检 10 例的内容合理性

自动化最多只能做到「27/104 临床合理」（§附录 A.3），剩下必须人工核对。抽样 SQL：

```sql
SELECT encounter_id, diag_type_name, diag_name, diag_time
FROM zing_ccr_db_prod.fact_diagnosis
WHERE del_flag = '0' AND is_primary_final = '1'
  AND encounter_id IN (SELECT encounter_id FROM zing_ccr_db_prod.fact_diagnosis
                       WHERE del_flag = '0' AND diag_name LIKE '%脓毒%')
ORDER BY encounter_id
FETCH FIRST 10 ROWS ONLY;   -- MySQL: LIMIT 10
```

**通过标准**：10 例里至少 6 例的 winner 与「本次住院的收治原因 / 病案首页主诊断」一致，
且**不得**出现当前 DESC 口径的典型错误（「前列腺钙化灶」「超声心动图异常」「脑动脉粥样硬化」
这类既往症/检查异常被当成主诊断）。

### 判据 7：回退检测（把修复"拆掉"必须让上面几条红）

| 回退动作 | 会红 |
|---|---|
| 把 `rankOf` 改回 `TYPE_NAME_PRIMARY.equals(name)` | 判据 1（0）、2（0）、4（0 行） |
| 把类型列表的成员判定改成 `ELSE 999` 兜底 | 判据 4 第 2 条（`code=6` 出现，2,697） |
| 让 SQL 加 `AND load_batch = ?` | 判据 1（`final_rows > enc_with_final`，跨批次两行 `'1'`） |
| 去掉 `demoteStaleFinal` | 判据 1（同上） |
| 去掉窗外候选过滤（`:531-535`） | 判据 1（部分住院 0 行 `'1'`，总数 < 2,735） |
| winner 用 `MAX(diag_name)` 之类的 SQL 直接造 | 判据 3（orphan > 0） |
| `is_primary` 与 `rankOf` 不同源 | 判据 5（final_without_candidate > 0） |

---

## 七、存量库升级：`is_primary_final` 必须重算（否则修了也不生效）

### 7.1 这是最容易漏掉的一步

`is_primary` / `is_primary_final` 是**装载期写入**的列，不是查询期现算的
（`FactDiagnosisMapper.java:56-59` 写明了为什么不现算）。升级后：

- 新代码只影响**新消费的批次**；
- 已入库的 82,564 行的两个 flag **仍是 `'0'`**；
- `demoteStaleFinal` 只会**降级**，不会把 `'0'` 升成 `'1'`；
- `readFinalPrimary` 虽然按**全表** STG 挑 winner（不按批），但结果只写给"本批写入的行"。

**结论：只升级 jar 而不重算，队列页仍然是 0/148，而所有判据都红 —— 且看起来像"代码没生效"。**

### 7.2 重算路径：把消费水位线清空，让区间取数把全表重写一遍

v1.10.0 的 `ConsumeStart.java:88-125` 给了现成的机制：水位线为空 → 从最早批次起 → 区间覆盖全表。
`deleteBatch` 会按 `load_batch > from AND <= 本批` 删干净（分块 20,000），然后重写。

**操作（作业单 `docs/1.11.0-升级作业单-主要诊断口径.md`，必须在 ETL 时间窗 01:00–06:00 内执行）**：

```sql
-- ① 记录回滚点（故障时可按此恢复"不重算"状态）
SELECT task_code, src_table, watermark, update_time
FROM zing_ccr_db_prod.job_etl_watermark
WHERE task_code = 'etl_fact_diagnosis';

-- ② 清空消费水位线（watermark 是 NOT NULL，用空串而非 NULL，见 019 的 DDL）
UPDATE zing_ccr_db_prod.job_etl_watermark
SET watermark = '', update_time = CURRENT_TIMESTAMP
WHERE task_code = 'etl_fact_diagnosis' AND src_table = 'stg_diagnosis';
```

然后手工触发一次 `etl_fact_diagnosis`，观察日志里必须出现：
```
etl_fact_diagnosis 首次消费：水位线为空，取 STG 最早现存批次 … 之前为下界
fact_diagnosis 清理批次区间 (, 2026xxxx) 的旧数据 82564 行
fact_diagnosis 主要诊断候选 （N）行，覆盖 2735 次住院
```

> 第三行里的**行数（N）不写死**：它 = 类型在优先级列表内的所有 STG 行落在住院窗内的部分，
> 本会话没有对这一项落盘实测。可复算的锚点是**住院级 2,735**
> （`dcrit.out` A/B 段与 `dptp.out` D 段的 `enc_with_candidate` 都是这个数），
> 行级数字请在现场装完后从日志抄回本文档，**不要凭估算补一个进来**
> —— `ResearchQueryService.java:1035-1040` 记着上一次这么做的代价。

**为什么不写一个"回填 flag"的 UPDATE 脚本**：
那需要在 SQL 里重算 winner（窗口过滤 + 类型优先级 + 四键 + DM8 无 `LIMIT`），
等于把 §2 的整套逻辑抄成第二份 SQL。本项目对"两份口径"的立场是明确的
（`FactDiagnosisMapperTest:543-569` 就守着这一条）。宁可重跑装载，也不要第二份实现。

### 7.3 代价与风险（必须写在作业单里）

| 项 | 量级 | 缓解 |
|---|---|---|
| `fact_diagnosis` 全表重写 | 82,564 行，delete 分块 20,000（5 轮）+ 17 块 insert | 在 01:00–06:00 窗口内，与其它 ETL 串行（`etl.concurrency=1`） |
| 期间队列表格为空 | 装载窗口内 `fact_diagnosis` 短暂为空 | 影响与现有"重跑单批"一致；已有先例（`020_fact_pk_drop_batch` 也是维护窗口操作） |
| `stg_diagnosis` 全表扫 | 101,566 行 | 需要 `051_etl_batch_index` 已执行（方向 C 配套，见 §附录 B） |
| 回滚 | 改回旧 jar + 再清一次水位线重跑 | 两个 flag 都退回 `'0'`，回到当前状态 |

---

## 八、文件清单

### 新建

| 路径 | 作用 |
|---|---|
| `src/main/java/com/ccr/config/DiagnosisProperties.java` | 类型优先级配置 + `rankOf` + `validate` |
| `src/test/java/com/ccr/config/DiagnosisPropertiesTest.java` | 默认值与校验的单测 |
| `deploy/sql/dm/052_diag_primary_semantics.sql` | 追平 `is_primary` 的列注释（仅 `COMMENT ON COLUMN`，无 DDL 结构变更） |
| `deploy/sql/mysql/052_diag_primary_semantics.sql` | 同上（`ALTER TABLE … MODIFY COLUMN`，逐字复制 026 定义只改 COMMENT） |
| `docs/1.11.0-升级作业单-主要诊断口径.md` | §7 的重算步骤、判据、回滚 |
| `docs/design/diag-primary-type-class-2026-12-11.mermaid` | 本设计的类图（不覆盖既有 `docs/class-diagram.mermaid`） |
| `docs/design/diag-primary-type-sequence-2026-12-11.mermaid` | 本设计的时序图（不覆盖既有 `docs/sequence-diagram.mermaid`） |

> **为什么不覆盖 `docs/class-diagram.mermaid` / `docs/sequence-diagram.mermaid`**：
> 那两份是研究包（Pack）模块的图，与本改造无关。覆盖等于删掉别人的文档。

### 修改

| 路径 | 改什么 |
|---|---|
| `src/main/java/com/ccr/core/FactDiagnosisMapper.java` | `:403` 换判据；`:49-60` 类注释重写两个 flag 的语义；`:120-140` 构造器加 `DiagnosisProperties` |
| `src/main/java/com/ccr/core/FactDiagnosisLoader.java` | `:485-490` 候选 SQL；`:536-537` 带 rank；`:177-183` 四键；`:543-544` 提级为 ERROR；`:885-887` `PrimaryCandidate` 加分量 |
| `src/main/java/com/ccr/core/FactDiagnosisEtlConfig.java` | `:30` 注入 `DiagnosisProperties` |
| `src/main/java/com/ccr/startup/StartupVerifier.java` | 构造器加 `DiagnosisProperties`；`validate()` 汇总点（`:79` 与 `:228` 两处） |
| `src/main/java/com/ccr/web/ResearchQueryService.java` | `:482-486` 的注释必须补一句：「分子是**按类型优先级推断**的那一条，不等同于病案首页主诊断」。代码不动 |
| `config/application.yml` | 新增 `diagnosis:` 段（生产实际配置） |
| `src/main/resources/application.yml` | 同上（开发默认，与 `etl:` 段相邻，`:117-123` 之后） |
| `deploy/application.example.yml` | 新增 `diagnosis:` 段 + 逐条注释（A/B 院差异说明） |
| `deploy/application.b-dm.example.yml` | 同上 |
| `deploy/sql/dm/026_fact_diagnosis.sql` | `:58-59` 的列注释改为指向 052 的一行指针（**不重抄长文本，避免两处漂移**） |
| `deploy/sql/mysql/026_fact_diagnosis.sql` | `:50-59` 表头段落 + `:83` 列注释，同上 |
| `deploy/install.sh` | `:472` `# 43 份建表脚本` → `44`；`:476` `SQL_FILES` 追加 052（`KEY_TOTAL`/`KEY_TABLES` 不动） |
| `tools/pack.js` | `:1174` `expected` 追加 `052_diag_primary_semantics.sql`（`optional` 不动） |
| `src/test/java/com/ccr/core/FactDiagnosisMapperTest.java` | 见 §5.1（4 处改、1 处新增用例、类注释重写） |
| `src/test/java/com/ccr/startup/StartupVerifierTest.java` | `:38` 构造器 7 参 → 8 参 |

---

## 九、任务列表（按实现顺序）

### T01 配置层与启动校验

**源文件**：
- `src/main/java/com/ccr/config/DiagnosisProperties.java`（新建）
- `src/main/java/com/ccr/startup/StartupVerifier.java`
- `src/test/java/com/ccr/startup/StartupVerifierTest.java`
- `config/application.yml`
- `src/main/resources/application.yml`
- `deploy/application.example.yml`
- `deploy/application.b-dm.example.yml`

**依赖**：无
**优先级**：P0

**验收判据**：
1. `DiagnosisProperties.validate()` 对 §1.4 的 7 类问题全部返回可读错误，且错误消息里**点名具体配置键**；
2. 默认值下 `rankOf("主要诊断", null)==1`、`rankOf("出院诊断","2")==2`、`rankOf("初步诊断","6")==0`；
3. 启动日志打印解析后的 17 条规则（`[rank]=name/code`）；
4. `mvn test -Dtest=StartupVerifierTest` 绿；
5. 4 份 yml 里 `diagnosis:` 段的键名与注释完全一致（含"A 院只配第 1 条即可"这句）。

### T02 判定与挑选（核心）

**源文件**：
- `src/main/java/com/ccr/core/FactDiagnosisMapper.java`
- `src/main/java/com/ccr/core/FactDiagnosisLoader.java`
- `src/main/java/com/ccr/core/FactDiagnosisEtlConfig.java`
- `src/main/java/com/ccr/web/ResearchQueryService.java`（仅注释）

**依赖**：T01
**优先级**：P0

**验收判据**：
1. 候选 SQL 为 `(diag_type_name IN … OR diag_type_code IN …)`，**不含 `load_batch` 条件**；
2. `FINAL_PRIMARY_ORDER` 四键，`type_rank` 在首位，余三键与改造前逐位相同；
3. `PrimaryCandidate` 保留 4 参构造（`typeRank = UNRANKED`），9 处既有测试调用点不改即可编译；
4. `candidates.isEmpty() && source > 0` 时打 **ERROR**，文案指向 `diagnosis.primary-type-priority`；
5. 候选非空时 INFO 打印「各 rank 命中住院数 top5」；
6. `FactDiagnosisMapper` 与 `FactDiagnosisLoader` 对"是否候选"的判定**只调 `rankOf`**（grep 无第二处类型比较逻辑）。

### T03 DDL 注释追平与清单同步

**源文件**：
- `deploy/sql/dm/052_diag_primary_semantics.sql`（新建）
- `deploy/sql/mysql/052_diag_primary_semantics.sql`（新建）
- `deploy/sql/dm/026_fact_diagnosis.sql`
- `deploy/sql/mysql/026_fact_diagnosis.sql`
- `deploy/install.sh`
- `tools/pack.js`

**依赖**：T01（需要最终语义措辞定稿）
**优先级**：P1

**验收判据**：
1. 052 只含 `COMMENT ON COLUMN`（DM）/ `ALTER TABLE … MODIFY COLUMN`（MySQL），**无结构变更、无数据变更**，可重复执行；
2. 052 的注释文本与 `DiagnosisProperties` 的 Javadoc 措辞一致（同一份真相）；
3. `deploy/install.sh:472` 为 `# 44 份建表脚本`，`SQL_FILES` 含 052；`KEY_TOTAL=49` 未变；
4. `tools/pack.js` 的 `expected` 含 052，`optional` 未变；
5. `mvn test -Dtest=SqlManifestTest` 绿（三条：注释份数、pack↔install 对齐、KEY_TOTAL）；
6. `node tools/check-naming.js`、`node tools/check-install-hints.js` 绿。

### T04 测试、判据固化与升级作业单

**源文件**：
- `src/test/java/com/ccr/core/FactDiagnosisMapperTest.java`
- `src/test/java/com/ccr/config/DiagnosisPropertiesTest.java`（新建）
- `docs/1.11.0-升级作业单-主要诊断口径.md`（新建）
- `docs/design/diag-primary-type-class-2026-12-11.mermaid`（新建）
- `docs/design/diag-primary-type-sequence-2026-12-11.mermaid`（新建）

**依赖**：T02、T03
**优先级**：P0

**验收判据**：
1. §5.1 表中 4 处改写完成，**新增**「`rank` 压过 `diag_time`」用例（缺此用例视为未完成）；
2. `FactDiagnosisMapperTest` 类注释（`:23-44`）重写，不再出现"`diag_type_name='主要诊断'` 是唯一判据"；
3. `mvn test` 全绿（含 `ConsumeWatermarkTest` 等无关用例）；
4. 作业单含：§7 的两条 SQL、触发方式、日志期望、§6 全部 7 条判据、回滚方案、
   **以及"升级后不重算 = 仍 0/148"的显式警告**；
5. 作业单的判据数字与本文档**逐字一致**（2,735 / 148 / 2,294 / `code=6` 缺席）；
6. `node tools/check-all.js` 全绿。

### 任务依赖图

```mermaid
graph TD
    T01["T01 配置层与启动校验<br/>DiagnosisProperties + 4 份 yml + StartupVerifier"] --> T02
    T01 --> T03["T03 DDL 注释追平与清单同步<br/>052 ×2 + 026 ×2 + install.sh + pack.js"]
    T02["T02 判定与挑选（核心）<br/>Mapper + Loader + EtlConfig"] --> T04
    T03 --> T04["T04 测试、判据固化与升级作业单<br/>MapperTest + PropsTest + 作业单 + 2 份 mermaid"]
```

---

## 十、共享知识（给工程师）

1. **两个基数的量纲不同，永远不要相减**：
   `2,735` 是 `fact_diagnosis` 里有诊断行的**住院数**；`148` 是脓毒队列的**停留数**（`dim_stay` 行数）；
   `3,474` 是 `dim_encounter` 总行数；`4,214` 是 `dim_stay` 总行数。
   本项目已因这类混算撤过三处注释（`ResearchQueryService.java:1000-1040`）。

2. **`diag_type_code` 是稳定编码，`diag_type_name` 各院不同**：
   配置必须两者都能写。写配置时**优先用 code**（跨院稳定）；A 院那种"只有名称可靠"的情况才用 name。

3. **配置不热更新**：`@ConfigurationProperties` 在启动期绑定，改 yml 必须重启进程。
   不要试图加 `@RefreshScope` —— `FactDiagnosisLoader` 是单例 Bean，热刷新会让"这批用旧口径、下批用新口径"，
   而两份口径混在同一张表里从外观上无法分辨。

4. **不许在 SQL 里重算 winner**：
   DM8 不支持 `LIMIT`；MySQL 相关子查询的 `LIMIT` 极易写成扇出。两份实现必漂，
   且漂了以后表现是"页面和判据各说各话"。

5. **新增任何 sql 脚本必须同时改三处**：
   `deploy/install.sh` 的 `SQL_FILES` + `# N 份建表脚本` 注释、`tools/pack.js` 的 `expected`。
   漏一处 `SqlManifestTest` 会红——它红是好事，说明清单守卫生效，不要绕过。

6. **`is_primary` 与 `is_primary_final` 的判定必须同源**：两者都只能问 `DiagnosisProperties.rankOf`。
   任何一处另写一份类型比较逻辑，都会让 `is_primary_final ⊆ is_primary` 失效（判据 5 红），
   而现象（页面上诊断列有内容）完全正常 —— 属于"看起来对、判据红"的形态，排查方向极易被带偏。

7. **不要把 `初步诊断` 加进配置列表**，哪怕现场说"我们院主诊断就是入院第一条"。
   加了之后 2,697 个住院的 winner 变成入院第一印象（实测临床合理率 27/104），
   覆盖率会从 0 跳到 100%，**看不出任何异常**。这一条必须由配置校验或判据 4 的第 2 条兜住。

---

## 十一、待明确事项（必须由人工确认，不能靠代码猜）

### 11.1 核心未决问题：院方 HIS 到底把"主要诊断"记在哪个字段

**这是本设计唯一的前置假设，且本会话无法验证**（源库只读、且源库本身没有该语义）。

需要院方信息科/病案室回答的三个具体问题：

| # | 问题 | 为什么必须问 |
|---|---|---|
| Q1 | **病案首页的「主要诊断」写进 `patient_info_diagnosis` 的哪一行？** 是否就是 `diag_type_name='出院诊断'` 里按某种顺序排第一的那条？ | 若是，则类型内方向该用 `ASC` 而非 `DESC`（见 11.2）；若不是，则本设计的兜底语义就是目前能做到的上限 |
| Q2 | **是否存在 `diag_type_name='主要诊断'` 这类取值，只是本院没启用？** A 院实测 4,613 条，本院 0 条 | 若是"没启用"，则应推动院方补录，而不是靠推断；若"本院没有这个字段"，则推断是唯一路径 |
| Q3 | **`patient_info.diagnosis_content`（单条短诊断名）与病案首页主诊断是什么关系？** 实测 4,233 条非空、与结构化诊断一致率仅 112/5,455 | 若它就是主诊断，那才是**真正的**修复（准确率会从 27/104 跳到接近 100%），本设计只是过渡 |

**这三个问题的答案会影响设计的具体部分**（见 11.2 / 11.3）。在答案回来之前，
本设计按"最保守的兜底"实现，并在页面文案上**明示它是推断而非病案首页值**（§11.4）。

### 11.2 若 Q1 答"是（出院诊断第一条即主诊断）"→ 需要改哪部分

| 要改的 | 怎么改 |
|---|---|
| `DiagnosisProperties` | 加 `order-within-type`（`ASC` / `DESC`），或给 `TypeRule` 加 `withinOrder` 字段 |
| `FINAL_PRIMARY_ORDER` | 变成五键：`type_rank → within_order(diag_time) → sort_no → record_id` |
| 默认值 | `code:"2"` 条目配 `withinOrder: ASC`，其余 `DESC`（修正诊断仍是"后录的更准"） |
| 判据 4 | 类型分布不变，但**判据 6 通过标准提高**（10 例里至少 8 例一致） |
| A 院影响 | 零（第 1 条规则命中即停，走不到 `code:"2"`） |

`tools/dm-probe/DiagFinalDesignProbe.java` 已验证这个形态可算（`dfd.out`）：
ASC 口径下临床合理率 **27/104**（DESC 19/104）。**提升不大**，所以 11.2 单独做也不解决问题——
这是 11.3 存在的理由。

### 11.3 若 Q3 答"diagnosis_content 就是主诊断"→ 设计要换主线

那就不该用类型优先级，而应该：
1. 把 `diagnosis_content` 搬进 STG（新增 `StgMappings` 字段 + `stg_diagnosis` 加列 + 026 加列）；
2. winner 判定改为"能与 `diagnosis_content` 匹配上的那一条"；
3. 类型优先级降级为**匹配不上时的兜底**。

代价：`stg_diagnosis` 与 `fact_diagnosis` 都要加列（`INSERT_COLUMNS` 17 → 18），
触发本项目最忌讳的"插一列整体错一位"风险（`FactDiagnosisLoader.java:133-140`）。
**故必须等 Q3 有明确答案再做，不能先做后问。**

### 11.4 无论答案如何都要做的一件事：页面文案不能撒谎

`ResearchQueryService.java:1120-1145`（`:1144` 的 `row.put("diagnosis", …)`）现在写的是
「取的是**该次住院**的主要诊断」。
改造后这句必须改成能站住的说法，例如：

> 取该次住院诊断中**按类别优先级推断**的主要诊断（出院 > 死亡 > 确定 > 修正 > 入院 …，
> 同类别内取最晚录入）。**它不等同于病案首页填写的主要诊断**，用于队列展示与粗分组；
> 论文中的"主要诊断"请以病案首页为准。

**不这么写，产物会被当成"主诊断"直接写进论文**——那是比"显示 —"严重得多的后果
（`FactDiagnosisMapper.java:40-41` 已有同类告诫："填错了他会写进论文"）。

### 11.5 其它待定（可并行推进，不阻塞实现）

| # | 事项 | 现状 | 建议 |
|---|---|---|---|
| 1 | 是否给 `is_primary` 加页面消费方 | 目前 0 处 | 本轮不加。等 §3.3 的两分法查询在现场真被用过一次再决定 |
| 2 | 是否把 `diag_type_name` 的取值域做成字典表 | 硬编码在 18 个字符串里 | 不做。字典表要维护、要各院配置，而 `diag_type_code` 已经是稳定编码了 |
| 3 | 源系统 2025 年才上线这件事要不要在队列页按年提示 | 已有（`ResearchQueryService.java:1040-1070` 的逐年实测） | 保留。改造后早年仍是 0，那句提示**更需要**保留——不然覆盖率从 0 涨到 100% 会让人以为"数据补全了" |
| 4 | A 院升级后若判据 4 出现第二个 `code` 取值怎么处理 | 未知 | 逐住院核对。最可能是 A 院部分住院的『主要诊断』被录成了『出院诊断』——那是源数据问题，应报给院方而非改配置 |

---

## 附录 A：实测数据（全部来自只读探针，可复现）

探针在 `tools/dm-probe/`，连接配置 `tools/dm-probe/dm-probe.local.properties`
（`dm.url=jdbc:dm://<B院生产库>:<PORT>`，`setReadOnly(true)`）。输出文件为 `*.out`。
**复现方式**：`java -cp <dm-jdbc.jar>:. DiagXxxProbe > dxxx.out`。

### A.1 `diag_type_name` × `diag_type_code` 取值域（`dptp.out` B/C 段）

见 §1.1 表格。关键结论：**`code → name` 一对一，零例外**（除 `null`）。
故配置里写 `code` 与写 `name` 指向同一个集合。

### A.2 `diag_type` 是西医/中医标记，不是主/次标志（`dptp.out` A 段）

```
diag_type  diag_kind_code  diag_kind_name  cnt
1          1               西医            95,670
2          2               中医             4,478
(null)     (null)          (null)          1,437
1          2               中医                 2
```

`diag_type=2` 覆盖初步(3,441)/入院(807)/补充(93)/出院(92)/门急诊(35)/损伤中毒(6)/补充2(3)/补充3(1)
—— **全部类型都有**，不具备"只标一条"的特性。判定：**不可用作主/次判据**。

### A.3 类型内排序方向与临床合理率（`dfd.out` 3/4 段）

| 口径 | 脓毒队列 104 住院中 winner 临床合理数 |
|---|---|
| 类型优先级 + 出院诊断内部 **DESC**（现口径的三键在类型内） | **19 / 104** |
| 类型优先级 + 出院诊断内部 **ASC** | **27 / 104** |

抽样对照（`dsw.out` vs `dfd.out` 第 2 段，同一批 encounter）：

| encounter | DESC 挑出 | ASC 挑出 |
|---|---|---|
| 23 | 脑动脉粥样硬化 | 重症肺炎 |
| 28 | 高钠血症 | 肺阴不足证 |
| 58 | 前列腺钙化灶 | 肝脓肿 |
| 85 | 多脏器功能衰竭 | 高血压脑出血 |
| 320 | 脓毒血症 | 泌尿道感染 |

**两边都不"对"**。这是 §1.6 结论的直接证据：源数据里没有可靠的主诊断语义。

### A.4 各场景的 winner 覆盖（`dpsp.out`，判据的预期数字来源）

| 场景 | 覆盖住院 | 说明 |
|---|---|---|
| 现状（写死『主要诊断』） | **0** / 2,735 | 本 bug |
| A 全类型兜底（`ELSE 999`） | 2,735 | 能把 0 变 2,735，但**判据 4 会红**（初诊冲到第一） |
| B 只允许优先级列表内（17 类，不兜底） | **2,735** | **本设计采用** |
| C 排除初步诊断后兜底 | 2,735 | 与 B 同 |
| D 最小 5 类（2/4/8/7/1） | 2,714 | 差 21 —— 证明"多配几类"是必要的 |
| E `name='主要诊断'` 优先 + code 兜底 | 2,735 | **A 院兼容形态** |
| 脓毒队列 148 停留 | 148 / 148 | 各场景都一样 |

反向验证：把初步诊断排第一 → 初步 2,697 / 出院 21 / 入院 14 / 当前 2 / 补充 1
（合计 2,735）。**证明判据能区分两种口径**，不是"怎么配都一样"。

### A.5 候选竞争链逐层（`dccp.out`，证明没有第二条独立成因）

| 层 | 剩余 encounter |
|---|---|
| STG 诊断关联 `dim_stay.src_stay_id` | 2,741（orphan 488 行） |
| 再加住院窗过滤 | **2,735** |
| `dim_stay` 的 encounter 在 `dim_encounter` 缺行 | **0** |

`dim_encounter` 3,474 行中 `admit_time` NULL 54 行、`discharge_time` NULL 2,674 行、
双 NULL 47 行 —— 但**缺行 = 0**，故 `OPEN_ENDED`（`FactDiagnosisMapper.java:185` 的常量、
`:195-205` 的 `contains`）不生效、不丢数据。
**82,564 行入表而 0 行 final 的唯一成因就是类型判据命中 0。**

### A.6 被排除的其它线索（`drel.out` / `dcont.out` / `dcm.out`）

| 表/字段 | 实测 |
|---|---|
| `patient_diagnosis_rel` | **0 行**（表空） |
| `patient_info.out_hospital_diagnosis` | 4,237 行**全空** |
| `patient_doc_out_hospital_case` | **0 行** |
| `patient_info.diagnosis_content` | 4,233 / 4,237 非空，长度全部 ≤ 50，含「主要」字样 **0 行**；与 structured 诊断匹配最高的是门急诊诊断 3,891、初步诊断 1,373；与 winner 一致率 112 / 5,455 |

### A.7 规模与分布基线（`dcrit.out`）

| 指标 | 值 |
|---|---|
| `fact_diagnosis` 行数 | 82,564 |
| 其中有诊断行的 encounter | 2,735 |
| 这 2,735 个里"有诊断名"的 | 2,735（100%） |
| `dim_encounter` 总行数 | 3,474 |
| `dim_stay` 总行数 | 4,214 |
| 其中"有任何诊断名"的停留 | 3,408（808 个停留完全没有诊断） |
| 脓毒队列停留 / 有诊断名 | 148 / **148** |
| 每住院诊断条数 | 中位数约 13，最大 > 40 |

`is_primary_final='1'` 修复前的现状：**0 行 / 0 个 encounter**。

---

## 附录 B：与既有机制的关系（避免误伤）

### B.1 方向 C（消费水位线，`ce3434a`）

| 关系 | 说明 |
|---|---|
| 正交 | 方向 C 决定"从哪一批开始读"，本改造决定"读完以后谁是主诊断" |
| 依赖 | §7.2 的存量重算**借用**了方向 C 的区间取数（清空水位线 → 从最早批次读全量） |
| 索引前提 | `stg_diagnosis` 的全表扫需要 `051_etl_batch_index.sql` 已执行（`deploy/install.sh:665` 的可选脚本）。**未执行时功能正确但每次装载全表扫**，观测表 1,753 万行会顶穿 `socketTimeout=15000` |
| 不冲突点 | 本改造的候选 SQL **不带** `load_batch` 条件（`FactDiagnosisLoader.java:452-472` 的硬约束），与方向 C 的区间条件**不共存于同一条 SQL**——它读的是全表 |

### B.2 `tools/check-batch-interval.js`

该门禁（`tools/check-all.js:104`）扫的是 STG 的**裸等值** `load_batch = ?`（方向 C 的守卫）。
本改造改的是 `diag_type_name = ?` → `IN (...)`，**不涉及 `load_batch`**，故不受影响。
但改 SQL 时不要顺手把 `load_batch` 条件加回来——那样既破坏 §2.3 的约束，也会让该门禁红。

### B.3 `BatchRetention.purgeOtherBatches`（`FactDiagnosisLoader.java:290-295`）

装载成功后清旧批次。本改造不影响它，但要注意：清完之后 `fact_diagnosis` 只剩一个批次的
`load_batch` 值，而 `is_primary_final='1'` 的行仍指向历史批次（`demoteStaleFinal` 刻意不改
`load_batch`，`:775-777`）。这是既有行为，不是本改造引入的。

---

## 附录 C：为什么"改配置就能适配各家医院"这句话是真话（自证）

设某新院 `H` 上线，`diag_type_name` 用的是第三套命名，例如「主诊断」「出院主诊断」「次要诊断」。
现场要做的事：

1. `SELECT diag_type_code, diag_type_name, COUNT(*) FROM stg_diagnosis GROUP BY 1,2 ORDER BY 3 DESC;`
2. 把病案首页的主诊断对应的那一两行写进 `diagnosis.primary-type-priority`；
3. 重启，看日志里那 17 条规则（或现场配的条数）；
4. 跑 §6 判据 1：`enc_with_final` 应等于"有诊断行的住院数"（各院自己量）。

**不需要改一行 Java 代码，不需要重新出包。**
唯一的失败模式是"配了但一条都没命中"——那会由 §3.4 的 **ERROR 日志**当场喊出来，
而不是像现在这样静默 0/148。

这就是选"可配置列表"而不是"换成另一个写死字符串"的全部理由。
