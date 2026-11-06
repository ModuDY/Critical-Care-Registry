# 事实层与 DQ 列契约

> 状态：`fact_observation` 已按本文落地；§5 待修清单未处理　日期：2026-10-30
> 目的：T3.1/T3.2（事实层）与 T3.3（DQ 规则）由不同的写入方并行推进，
> 两边对列名、类型、长度的假定必须一致，否则 DQ 会在生产上以「Unknown column」失败，
> 而报表看起来只是「没有异常」——这正是方案 §6.3 记录的 73% 指标 ERROR 的成因。

本文只定**交集列**：DQ 规则引用到的列，以及事实表之间必须共用的骨架列。
其余列各自按方案 §4.3 落地，不在本文约束范围。

---

## 0. 依据与边界

| 依据 | 用途 |
|---|---|
| 《工程方案》§4.3、§6.2、§11 | `fact_observation` DDL、6 项 DQ 的 SQL、方言铁律 |
| 《表与字段命名规范》 | 列名词汇、时间后缀、布尔写法 |
| `deploy/sql/{dm,mysql}/004_p1_dims.sql` | 已落地的 `dim_*` 实际结构 |
| `deploy/sql/{dm,mysql}/005_p2_facts.sql` | 已落地的 `fact_observation` 实际结构 |
| `src/main/resources/dialect/**/dq_*.sql` | DQ 规则**当前的**列假定 |

本文不改动 DQ SQL 的语义，只负责让事实层按 DQ 已有的假定建表，并修掉已发现的不一致。

---

## 1. DQ 规则 → 列依赖矩阵

DQ 规则已经写好（7 个模板，双方言），它们假定了以下列。事实层建表**必须**满足。

| DQ 检查 | 依赖的表.列 | 现状 |
|---|---|---|
| `outcome_mapping_error` | `dim_stay.outcome`、`dim_stay.src_stay_id`、`stg_patient_info.id`、`stg_patient_info.out_vest_type` | ⚠️ `stg_patient_info` 未建；详见 §3.1/§3.2 |
| `obs_out_of_range` | `fact_observation.item_value`、`.source_type`、`dim_item.val_min/.val_max/.is_number` | ⬜ 待建 |
| `obs_orphan_stay` | `fact_observation.stay_id`、`dim_stay.id` | ⬜ 待建 |
| `obs_time_outside_stay` | `fact_observation.item_time`、`dim_stay.in_depart_time/.out_depart_time` | ⬜ 待建 |
| `device_vs_nurse_divergence` | `fact_observation.stay_id/.item_id/.item_time/.item_value/.source_type` | ⬜ 待建 |
| `sofa_missing_rate` | `derived_sofa.missing_item_count` | ⬜ 未定义，见 §3.7 |

---

## 2. `fact_observation` 列契约（冻结）

按方案 §4.3 DDL，列名与类型**不再变动**。其余事实表沿用同一骨架。

| 列 | 类型（MySQL / DM） | 约束 | DQ 依赖 | 说明 |
|---|---|---|---|---|
| `stay_id` | `BIGINT` / `BIGINT` | NOT NULL | ✅ 3 项 | → `dim_stay.id` |
| `patient_id` | `BIGINT` / `BIGINT` | NOT NULL | | → `dim_patient.id` |
| `encounter_id` | `BIGINT` / `BIGINT` | NOT NULL | | → `dim_encounter.id` |
| `item_id` | `BIGINT` / `BIGINT` | NOT NULL | ✅ 2 项 | → `dim_item.id` |
| `item_time` | `TIMESTAMP` / `TIMESTAMP` | NOT NULL | ✅ 2 项 | 源临床时点，**不是**入库时间 |
| `store_time` | `TIMESTAMP` / `TIMESTAMP` | | | 入库时间，与临床时点区分 |
| `item_value` | `DECIMAL(12,4)` / 同 | | ✅ 3 项 | 源 `varchar(500)` 的数值部分；非数值为 NULL |
| `item_json_value` | `VARCHAR(255)` / `VARCHAR(765)` | | | 选项类项目（Checkbox/Radio）与非数值文本 |
| `item_unit` | `VARCHAR(32)` / `VARCHAR(96)` | | | 患者级来源优先，字典兜底 |
| `source_type` | `VARCHAR(16)` / `VARCHAR(48)` | NOT NULL | ✅ 2 项 | **取值域见 §3.4** |
| `del_flag` | `CHAR(1)` / 同 | DEFAULT `'0'` | | 源 `del_flag=1` 不入仓，故恒为 `'0'` |
| `src_record_id` | `VARCHAR(32)` / `VARCHAR(96)` | NOT NULL | | 源记录标识，保证同刻合法测量可并存 |
| `load_batch` | `VARCHAR(32)` / `VARCHAR(96)` | NOT NULL | | 与 `job_etl_task.load_batch` 同值 |

> DM 侧长度一律是 MySQL 侧的 3 倍，因 `LENGTH_IN_CHAR=0`（按字节计）。
> 两列看起来不同，实际字符容量相同，**不是不一致**，改动时须成对改。

主键：`(stay_id, item_id, item_time, source_type, src_record_id)`。
**不设 `id` 代理键**（命名规范 §3.1 例外条款）。

已落地：`deploy/sql/{dm,mysql}/005_p2_facts.sql`（仅 `fact_observation`）。

### 2.1 其余事实表的骨架一致性

`fact_output` / `fact_input` / `fact_bloodgas` / `fact_medication` / `fact_procedure` / `fact_score`
**必须复用上表的 13 列中除表特异列外的全部骨架列**，不得改名。
差异只在：

| 表 | 差异 |
|---|---|
| `fact_output` / `fact_input` | 无差异，靠 `dim_item.source_module='io'` 区分 |
| `fact_lab` | **无 `stay_id`**（住院级），用 `check_time` 替代 `item_time`；增 `raw_value` / `comparator` / `parse_status` / `lis_item_code` |
| `fact_bloodgas` | 沿用骨架，`item_time` 取血气采样时间 |
| `fact_medication` | 用 `execute_time` 替代 `item_time`；增 `advice_id` / `group_id` / `drug_code` / `drug_dose` + `drug_dose_unit` / `speed` + `speed_unit` |
| `fact_procedure` | 用 `start_time` / `end_time` 区间，无 `item_time` |
| `fact_score` | 用 `score_time`；增 `score_code` / `score_value` / `score_json` |

> **`item_time` 不是通用时点列名。** 检验用 `check_time`、医嘱用 `execute_time`、评分用 `score_time`。
> 下游派生层必须按表选列，不能假定 `item_time` 到处都有。

### 2.2 `fact_lab` 已落地：解析器的三项约定

已落地：`deploy/sql/{dm,mysql}/005_p2_facts.sql` 的 `fact_lab`（15 列），
配套解析器 `src/main/java/com/ccr/core/LabValue.java`。

方案 §4.4 规则 2/3 只说了"要拆符号与数值、不能丢弃、不能用宽松正则"，
以下三点是本实现补定的口径，**未在方案中给出，需在评审时确认**：

| 约定 | 取值 | 理由 |
|---|---|---|
| `comparator` 取值域 | `'<'` `'<='` `'>'` `'>='`（`=` 归入无符号 NULL） | 等号不改变数值含义，单列只会让下游多一个分支；全角 `≤ ≥` 在解析时归一为半角 |
| `parse_status` 取值域 | `numeric` / `below_limit` / `above_limit` / `text` / `empty` / `overflow_scale` / `overflow_range` | 后两种单列是因为它们最易被静默吞掉：解析成功拿到数，但 `DECIMAL(12,4)` 装不下 |
| 精度判定 | 先去尾随零再判小数位 | LIS 常把 `5` 输出成 `5.00000`，按字面小数位判会把大量正常值误标溢出 |

> `overflow_scale` / `overflow_range` 与 `NUMERIC` 必须分开，否则 `0.123456` 入库时
> 会被数据库静默截断成 `0.1235`，数值被改且无痕迹——这正是本项目反复出现的失效模式。
> 因此 `LabValue` 提供两个出口：`itemValue()` 保留原始数值供追溯，
> `storableValue()` 才可写入 `item_value` 列，不可存时返回 null。

**跨语言契约已加守护**：`FactLabDdlTest` 断言 DDL 的 `CHECK` 取值域与
`LabComparator` / `LabParseStatus` 逐字一致。只靠人工同步的话，
新增一个枚举值时忘记改 DDL，入库会报"CHECK 约束冲突"——这条错误信息完全不指向真实原因。

### 2.3 `fact_bloodgas`：时点在上级，项目名随版本变过

| 事项 | 实测结论 |
|---|---|
| 时间列 | 明细表 `patient_abs_record_item` **21 列无任何时间列**；时点回填上级 `patient_abs_record.simple_time`（采样时间） |
| 为什么不用 `report_time` | 上午抽血、下午出报告，用报告时间会让整条血气的时间轴后移，与同时刻其他观测对不上，P/F 比值也跟着偏 |
| 关联键 | 上级 `record_no` ↔ 明细 `record_id`。**不能用 `p.id = record_id`**：`id` 是 19 位雪花 ID、`record_id` 是 16 位业务单号，两者不同域，实测 0 行命中 |
| 性能 | 不能用标量子查询：`record_no` 无索引，实测 200 行 8.1 秒，全量外推约 17 小时。改 JOIN 上级表后降为一次哈希连接 |
| 去重 | 上级 `record_no` 有重复（最多 3 次），须先按 `record_no` 聚合再 JOIN，否则血气指标计数翻倍 |
| JOIN 丢行 | 源有效 1,536,256 行 → JOIN 后 1,534,541 行，少 1,715 行孤儿明细。**这 1,715 行必须计入「明确过滤数」**，否则对账出现无法解释的差额 |

**取数项只能按 `item_code` 映射，不能按 `item_name`**：源侧同一 code 有三种名称形态（软件版本差异）。

## LIS 表（8,125 万行）的取数口径

LIS 是 SOFA 凝血/肝/肾三项与 KDIGO 的唯一来源，也是全库最大的表。
本轮为它引入「取数范围（scope）」与「分片」两个概念，理由全是实测逼出来的。

### scope ≠ 有效性过滤

- `sourceFilter` 回答「哪些行**无效**」（`del_flag=0`）
- `scopeFilter` 回答「哪些行**与本课题无关**」（只有血小板/总胆红素/肌酐三项）

若把白名单混进 `sourceFilter`，一次只抽 352 万行的任务会对账报
「7,773 万行被过滤」——数字巨大、每次都在，所有人很快学会无视它。
对账一旦被习惯性忽略，它真正抓到问题（如少搬 88% 那次）时也没人看了。
故 `hasScope()` 为真时对账分母改为 scope 内行数，范围外行数**另作独立字段**
如实报告、不进等式。

### 三项编码只能按 code 取，不能按名称 LIKE

| 指标 | A 院 code | 易混的近邻 |
|---|---|---|
| 血小板计数 | `502227` | `502228` 血小板比容 |
| 总胆红素 | `502330` | `502331` 直接 / `502332` 间接 |
| 肌酐 | `502338` | — |

名称带 `Δ*` 前缀（院方软件版本标记），同一 code 可能有多种名称形态。
`LIKE '%胆红素%'` 会同时命中直接与间接，把三项混成一项；
且该模式不走索引，实测必然 Socket timeout。

### 必须按 code 分片，不能 `IN` 三项

```
单项 code + 时间窗 + del_flag=0  → 各 9 秒级成功（140万/103万/108万）
IN 三项  + 时间窗 + del_flag=0  → Socket timeout
```

执行计划显示 `IN` 把 `ref` 变 `range`（预估扫 776 万行），回表量放大数倍后
撞上 A 院约 15 秒的单语句窗口。分片让每片保持 `ref` 形状，
且每片成为独立任务边界：单独提交、单独对账、单独重跑。

### 游标必须是 check_time，不能是 id

实测同一 code、同一时间窗内 `id` 与时间**毫无相关**：

```
ORDER BY id ASC  前三行 check_time = 2026-06 / 2026-10 / 2025-04
ORDER BY id DESC 首行   check_time = 2026-02
```

`id` 是 32 位随机 UUID 而非自增序列。按它推进既无法利用索引顺序
（每批都要扫并排序整个 range，最终 Socket error），也不代表真实进度。
`check_time` 在 `idx_pili_lic_ct` 内，分片固定 code 后天然有序。

### 批量必须降到 5,000

```
INSERT ... SELECT ... ORDER BY check_time LIMIT 50000 → 34.5 秒（超窗口）
INSERT ... SELECT ... ORDER BY check_time LIMIT  5000 → 3.3 秒
```

源侧要做 range 扫描再回表取 20 多列，单行代价远高于本库表之间的搬运。
其余表保持默认 50,000——全局调小会让本来 1 分钟搬完的表变成 10 分钟。

### del_flag 只能在 CORE 层过滤

同一数据、同行数，唯一差别是 WHERE 里有没有 `del_flag`：

| code | 无 del_flag | 带 del_flag=0 | 倍数 |
|---|---|---|---|
| 502227 | 1.3 秒 | 334 秒 | 260× |
| 502330 | 3.1 秒 | 241 秒 | 77× |
| 502338 | 2.6 秒 | 232 秒 | 90× |

行数完全相同（如 1,403,661），说明该表几乎没有已删除行——
过滤什么都没排除，却要付 200 秒以上。故 `del_flag` 原样搬到
`stg.src_del_flag`，由 `FactLabLoader.readChunk` 在 STG 上过滤，
被排除的行计入对账「明确过滤」（`countSrcDeleted`）。

### 清理必须分批 + 独立连接

- 单条 `DELETE` 15 万行 → Socket timeout；`LIMIT 20000` 约 1–2 秒。
  清理失败意味着抽取连第一条 INSERT 都进不去，残留行留在表里，
  下次重跑撞 `uq_stg_lis_src` → 无法自愈的循环（本轮踩了三次）。
- 清理若用外层连接（它持有「清理→搬完整表」的事务）→
  与内层每批新连接争同一批行 → `Lock wait timeout exceeded`（实测）。
  故清理用独立连接并立即提交，外层连接显式 `setAutoCommit(true)`。
- STG 补 `idx_stg_lis_batch (load_batch, id)`：`uq_stg_lis_src` 把 `load_batch`
  放在第二列，按批号查询用不上它，而该表满后 350 万行、每片都要按批号清 2 次。

### 真机验证结果

分片 0（血小板）实测落库 19.5 万行，逐项核对：

| 检查项 | 实测 | 判断 |
|---|---|---|
| 分片隔离 | 只有 `502227`，无其它 code | ✅ |
| 时间窗 | 2024-10-01 ~ 2025-08-06，顺序推进 | ✅ |
| 数值范围 | 0.0 – 990.0 | ✅ 血小板真实范围 |
| 吞吐 | 约 6,300 行/分钟 | 单片约 3.7 小时 |

## 装载层的三处真机缺陷（本轮定位并修复）

1. **主键不含 `load_batch`，与「同批幂等」承诺自相矛盾。**
   原 `fact_bloodgas` 主键 `(stay_id,item_id,item_time,source_type,src_record_id)`、
   `fact_score` 主键 `(stay_id,score_code,score_time,src_record_id)` 都不含批号，
   而装载器清理只 `DELETE ... WHERE load_batch=?`。换一个批号重跑时，
   同一源行的业务键完全相同 → 直接撞主键。
   实测：`e2e-bg-20261101` 残留 9,474 行让 `prod-20261101` 整批在第一条 INSERT
   就报 `Duplicate entry`。两侧 DDL 已把 `load_batch` 加进主键，批号天然隔离。

2. **单连接跨批存活会被服务端切断。**
   104 万行 × 每批 5,000 = 208 批，全部复用同一个 `Connection`。
   A 院 MariaDB 单连接总生命周期过长即断开（`Connection is closed` / `Socket timeout`）。
   改为**每批读、写各用新连接**，批量降到 2,000，与 `StgExtractor` 早已采用的口径一致。

3. **清理不能单条 DELETE。**
   重跑时本批已有 57 万行，一条 `DELETE ... WHERE load_batch=?` 必然撞上
   约 15 秒的单语句窗口，而它失败意味着整个装载连第一批都进不去。
   改为带 `LIMIT 20000` 分批删，每批都在窗口内。

## 页面接口的两处判据错误（同轮修正）

- **评分解析「成功」不是 `parse_status='ok'`。** 实测成功取值有四种：
  `coded`(228,719) / `numeric`(271,138) / `text`(68,287) / `coded_partial`(47)；
  失败只有 `empty`(2,346) / `out_of_range`(3)。按 `'ok'` 判定会得到
  「0 / 570,540 通过」——看起来像全表数据不可用，实际只是判据写错。
  修正后为 568,191 通过 / 2,349 不通过。

- **SOFA「完整」不能放宽到「缺项 ≤1」。** 实测缺项分布是 4 项=120、
  5 项=2,821、6 项=3,682——全部 ≥4，因为只有呼吸与神经两项有数据。
  「≤1 项」阈值永远得 0，会让人误以为「差一点就够」，
  而不是「四项数据根本没装载」。改为按六项齐全判定，让 0 如实指向真实原因。

### 血气两处口径（实测确认，均为本轮）

- **采样时间缺失不用报告时间顶替。** 面板三项中有 2,129 张单无
  `simple_time`，这些单全都有 `report_time`，看似“有替代值”。
  量化后：报告时间平均滞后 **28 分钟**、最长 **820 分钟（13.7 小时）**。
  PaO2/FiO2 靠时间窗与同一时刻的 FiO2 配对，偏移 13.7 小时会把两个不同
  时刻的数相除——得到假氧合指数且不报错。故一律隔离。

- **同一 `record_no` 跨患者共用，必须隔离而非挑一个。**
  实测 114 个重复 `record_no` 中 **114 个（100%）患者不一致**，
  影响 480 条面板明细。STG 的聚合子查询只能给出
  `MAX(patient_id)`，照它归属就是「把 A 的化验挂到 B 名下」，
  且行数完全对得上、不报任何错。因此 STG 额外铺平
  `abs_patient_count = COUNT(DISTINCT patient_id)`，事实层见 `>1` 即隔离。

| 指标 | item_code | 源侧曾用名 |
|---|---|---|
| PaO2 | `502842` | 病人温度校正氧分压 / `PO2ct` |
| FiO2 | `11010272` | 吸氧浓度 / `FiO2` |
| Lac | `505845` | 全血乳酸 / `LA` |

按名称匹配只会命中当前版本那一小部分，历史数据整段丢失且**不报错**。

### 2.4 `fact_score`：`score_value` 不是总分

按契约原样建表会静默丢掉 **99.99% 的 GCS 数据**，因为源列语义与列名不符：

| 评分 | 实测内容 | 条数 | 非纯数值占比 |
|---|---|---|---|
| GCS | `E4VTM3` 这类**分项编码串**（E/V/M，V 可为 `T`=插管） | 229,040 | 229,009（99.99%） |
| CAM | `无谵妄` 等文本 | 68,326 | 68,324（99.99%） |
| RASS | `-5` ~ `4`，纯数值 | 63,380 | 0 |
| CPOT | `0` ~ `7`，纯数值 | 202,508 | 0 |

因此 `fact_score` 并列三列：`score_text`（源原文，永不修剪）、`score_value`（解析值，非数值为 NULL）、`parse_status`（区分 NULL 原因）。只留 `score_value DECIMAL` 的话，报表只会显示「该院没有 GCS 数据」——空而不是错误。

其余实测：

- 时点不在明细表（13 列无时间列），`score_time` 回填上级 `patient_doc_record.record_time`；实测 1,039,905 行**全部命中且全非空**，`doc_record_id` 无重复。
- `score_code` 取上级 `doc_code`：`Z_ICU_GCS`(22.6 万) / `Z_ICU_SCORE_CPOT`(20.0 万) / `Z_ICU_SCORE_YYNSPF`(15.6 万) / `Z_ICU_ZWPF_CAM`(6.6 万) / `Z_ICU_RASS`(6.2 万) 等。
- **GCS 的分项编码必须解析，且要按 `doc_code` 分组统计**。按 `doc_code` 实测（A 院）：

  | doc_code | 形态 | 样例 | 条数 |
  |---|---|---|---|
  | `Z_ICU_GCS` | 分项编码串 | `E4V5M6` | 228,583（99.78%，纯数值仅 31 条） |
  | `Z_ICU_RASS` | 纯数值 −5..4 | `-2` | 63,380 |
  | `Z_ICU_SCORE_CPOT` | 纯数值 0..7 | `0` | 202,552 |
  | `Z_ICU_ZWPF_CAM` | 中文文本 | `无谵妄` / `谵妄` | 68,346 |
  | `Z_ICU_SCORE_YYNSPF` | 纯数值 0..6 | `1` | 157,040 |

  **一个曾经得出的错误结论**：若不分 `doc_code` 对所有评分一起统计"非数值"，会看到 48 万条 `0`、1.6 万条 `-1`，
  误以为 GCS 大范围污染。实际上那些 `0` 属于 CPOT、`-1` 属于 RASS，各自完全合法。
  **分组是判断真假脏数据的前提。**

- **GCS 的特殊形态必须全部处理，不能只认最常见那个。**全量扫 229,478 条后按 `ScoreParseStatus` 归类的实际分布：

  | 状态 | 条数 | 占比 | 典型取值 |
  |---|---|---|---|
  | `CODED` | 229,021 | 99.801% | `E4V5M6`、`E4VTM3`、`E4VDM6`、`ECVTM1` |
  | `EMPTY` | 373 | 0.163% | 空串 |
  | `CODED_PARTIAL` | 47 | 0.020% | `E4VT`(12)、`E4M6`(5)、`VTM3`(4)、`M1` |
  | `NUMERIC` | 28 | 0.012% | `15`、`10` |
  | `TEXT` | 5 | 0.002% | `镇静` |
  | `OUT_OF_RANGE` | 3 | 0.001% | `16` |
  | `MALFORMED` | 1 | 0.000% | `EundefinedMundefined` |
  | `UNKNOWN` | **0** | — | 无 |

  **`UNKNOWN` 必须为 0**——它的含义是"归纳的形态分类有缺口"，非 0 就得回去补解析器。

  **三个曾经判错的点：**
  1. 一度认为 `16` 是把 `E4V5M6` 当数字 CAST 产生的假象。看 json 才发现源系统自己就把
     `totalScore` 存成了 `"16"`，json 为 `{"item1":"4","item2":"6","item3":"6"}`
     ——语言项被录成 6（上限是 5），**是真的越界数据**。
  2. 初版正则只认 `T`，把 `E4VDM6`(237 条) 与 `ECVTM1`(93 条) 判为无法解析。
     原因是只看取值 TOP40，237 条排不进前 40。D/C 是 ICU 标准 GCS 记法，不是脏数据。
  3. 初版只允许缺 M，导致 `E4M6`(5 条)、`VTM3`(4 条)、`E1`、`M1` 等缺 E 或缺 V 的记录
     被判成 `MALFORMED`。全量扫一遍才看到 `MALFORMED` 有 32 条而 `CODED_PARTIAL` 只有 16 条
     ——同一种"录入不完整"落进两个桶，DQ 会把 31 条正常录入误报成程序缺陷。
     修复后 `CODED_PARTIAL` 47 条、`MALFORMED` 只剩 1 条（`EundefinedMundefined`）。

- **神经项的完整取数链路已打通**（`CnsItemExtractor`），三处口径须知：

  | 环节 | 规则 | 为什么 |
  |---|---|---|
  | 窗口取值 | 24h 内**最差值**（总分最小），并列取较早 | 取最后一次会让「凌晨 8 分、傍晚 15 分」的患者记成 0 分，漏掉真实功能障碍 |
  | 越界处理 | `16` 剔除并计入 DQ，不参与比较 | 16 比任何合法值都"更差"，会稳定胜出后被 `cns(16)` 打成 4 分——录入错误变成"最重"评分 |
  | 缺项处理 | `E4V5` 剔除，不折算成 9 分 | 缺项折算会让漏填看起来"神志尚可" |
  | 分数同步 | `SofaScore.fillCns` 自动维护 `missingItems` | 手工维护时容易"分数 null 但缺失清单忘了加 cns"，`researchUsable()` 会误判为可用 |

  真实库端到端（43,007 个 `(患者,日)` 窗口）：42,924 个取到神经项（99.8%），
  越界剔除 3 条、无总分剔除 426 条；被选中的记录中**插管占 64%**（27,664/42,924）
  ——这正说明「把 T 当缺项丢弃」会让三分之二的 ICU 神经项凭空消失。

- **源库四处结构约束**（写取数 SQL 时必踩）：
  - `patient_doc_record` **没有 `stay_id`**，只有 `patient_id`；住院关联需另行映射。
  - `patient_doc_record_score` **没有时间列也没有分项列**，只有 `score_value` / `score_json_value`；
    时间必须取上级表 `record_time`（即 `fact_score.score_time` 的回填来源）。
  - **`patient_id` 与 `patient_info.id` 两种形态混存**：约一半 19 位雪花 ID、一半 32 位 UUID。
    只有雪花形态能关联停留（实测抽样 300 个评分患者，296 个匹配，98.7%）。
    `patient_api_id` 是 32 位 UUID，与文书 `patient_id` 完全不同域，拿它 JOIN 得 0 行。
  - **评分归属只能靠患者 + 时间窗**，不能靠流水号。实测 229,378 行中 99.93% 晚于入科时间，
    13.0%（29,812 行）出科时间为空（在院未出科），此时窗口右端须开放。

- **一个患者可能有多次入 ICU，评分归属必须按窗口逐个判定。**
  实测 `patient_info` 6,624 个停留只对应 3,329 个患者：3,328 人 1 次，**2 人 4 次以上**。
  用「一个患者一个窗口」的映射会让多次入科患者的评分全归到其中一次——
  行数对得上、归属错。若时点同时落进两个停留窗口（维表口径出错或时点错位），
  **隔离而不是选最早/最晚**：猜测的后果是归属错误且不报错。

- **评分六种形态，用一套逻辑硬套必然丢数据**（`ScoreValueKind` 按 `doc_code` 分派）：

  | 源 `doc_code` | 行数 | 形态 | 强行转数值的后果 |
  |---|---|---|---|
  | `Z_ICU_GCS` | 229,479 | 编码串 `E4VTM3`（99.80%） | 全部丢失 |
  | `Z_ICU_SCORE_CPOT` | 203,049 | 纯整数 0–7（99.76%） | — |
  | `Z_ICU_ZWPF_CAM` | 69,312 | 中文「无谵妄」「谵妄」（97.0%） | **丢 67,237 条，报表显示"该院没有谵妄评估"** |
  | `Z_ICU_RASS` | 63,943 | 纯整数 −5~+4（**负数**） | 符号丢失 → 深镇静与躁动混淆 |
  | `Z_ICU_SCORE_APACHE` | 7,512 | 纯整数总分 | — |
  | `Z_ICU_SCORE_SOFA` | 1,615 | 纯整数总分 | — |

  实测映射结果（每类取样 ≤40,000 行）：GCS 接受 99.64%、CPOT 99.71%、CAM 99.89%、RASS 99.90%；
  **APACHE 仅 51.53%**——其中 3,298 条（43.90%）的 `patient_id` 是 UUID 形态，
  与停留表的雪花 ID 不同域，属源系统主键生成规则不一致的固有缺陷，ETL 侧无法修复。

- **插管（V=T）按 1 分计入总分**。依据同一行的 `score_json_value`：
  `{"item1":"4","item2":"1","item3":"3","item22":"T","totalScore":"E4VTM3"}`
  —— 文本项 `item2` 存 `"1"`、展示项 `item22` 存 `"T"`，`E4VTM3` 的 `item2` 恒为 `"1"`（覆盖 45,216 条无一例外）。
  解析器见 `ScoreValueParser.gcsTotal()`。不要把 `T` 当"无法评分"返回 null：插管患者正是最需要记录的那批，
  丢他们会让 SOFA 神经项系统性缺失，而缺项在 SOFA 里按 0 分算，等于把最重的病人算成最轻。
- `score_json_value` 实测最长 756 字符，`score_value` 最长 150。

> 附带发现：方案 §2.1 说「APACHE II 88 条、SOFA 84 条，覆盖率 1.3%」指的是 **doctor 库**的 `patient_doc_apache2_score_record`。
> ICU 库的文书评分是**常规记录**，GCS 单项就有 22.6 万条。两处结论不矛盾，但引用覆盖率时必须说清是哪个库。

### 2.5 MySQL 分区语法：三种写法只有一种能建成

`fact_observation` 在 MariaDB 侧**曾经一直没建成**，而测试与命名门禁全绿——因为没有任何断言看分区语法。

| 写法 | 结果 |
|---|---|
| `RANGE (item_time)` + `('2025-01-01 ...')` | ❌ `1697 must have type INT` |
| `RANGE COLUMNS (item_time)`，列为 `TIMESTAMP` | ❌ `1659 not allowed type for this type of partitioning` |
| `RANGE COLUMNS (item_time)`，列改成 `DATETIME` | ✅ 能建成，但违反「时间列一律 TIMESTAMP」 |
| `RANGE (UNIX_TIMESTAMP(item_time))` + 整数边界 | ✅ 能建成，且保留 `TIMESTAMP` |

采用最后一种。分区列必须参与主键（MySQL 硬约束，已满足）。`FactPartitionDdlTest` 固化这三条约束。

---

## 3. 必须裁决的冲突（已发现的缺陷）

### 3.1 `src_stay_id` 的 join 类型风险（长度问题已排除）

| 位置 | 定义 | 实际字符容量 |
|---|---|---|
| `deploy/sql/dm/004_p1_dims.sql:82` | `dim_stay.src_stay_id VARCHAR(96)` | 96 字节 = 96 ASCII 字符 |
| `deploy/sql/mysql/004_p1_dims.sql:68` | `dim_stay.src_stay_id VARCHAR(32)` | 32 字符 |
| `deploy/sql/{dm,mysql}/002_p1_identity.sql` | `map_stay.src_stay_id VARCHAR(128)` | 128 字符 |
| 源 `patient_info.id` | `BIGINT` | 最长 19 位 |

**先说排除掉的**：DM 侧 `VARCHAR(96)` 与 MySQL 侧 `VARCHAR(32)` 按「×3」折算其实是**等价的**
（都以 32 个中文字符为准），不是 bug。`BIGINT` 最长 19 位，三者都放得下，不会截断。

**剩下的真实风险是 join 的类型语义**。DQ `outcome_mapping_error` 写的是

```sql
JOIN ICU_STG.stg_patient_info p ON p.id = s.src_stay_id
```

`BIGINT` 与 `VARCHAR` 直接比较。MySQL 会把 `varchar` 隐式转成数值：`'123abc'` → `123`，
于是静默匹配到 **id=123 的另一条停留**，不报错、不留痕。DM 的行为需实测，可能直接报类型错误。

**裁定**：join 条件两侧显式转换，写成 `CAST(p.id AS CHAR) = s.src_stay_id`。
这样比较发生在字符层面，`'123abc'` 不会命中等值，落进「源标识异常」需人工核查的集合。
长度差异（`map_stay` 128 vs `dim_stay` 32）保留不动——它不影响正确性，
统一长度只是整洁，不值得为此改已验证过的 DDL。

### 3.2 `dim_stay.outcome` 在 MySQL 侧长度不足

| 位置 | 定义 | 容量 |
|---|---|---|
| `deploy/sql/dm/004_p1_dims.sql:80` | `outcome VARCHAR(48)` | 48 字节（ASCII 即 48 字符） |
| `deploy/sql/mysql/004_p1_dims.sql:66` | `outcome VARCHAR(16)` | 16 字符 |

`StayOutcome.TRANSFER_HOSPITAL` 的取值 `transfer_hospital` 是 **17 个字符**。

- **DM**：`LENGTH_IN_CHAR=0`，`VARCHAR(48)` 是 48 字节，17 个 ASCII 字符占 17 字节，**够用**。
- **MySQL**：`VARCHAR(16)` 是 16 个字符，**不够**。严格模式报 `1406 Data too long`，
  非严格模式静默截断成 `transfer_hospita`（16 字符）。

截断后 DQ `outcome_mapping_error` 拿 `s.outcome` 与 `CASE` 结果比对，恒不相等——
这条 blocking 检查会在每次 ETL 后稳定命中，看起来像"映射逻辑写错了"，
实际是列宽不够。这类错误排查成本很高，因为方向从一开始就错了。

**裁定**：MySQL 侧改为 `VARCHAR(20)`。DM 侧同步改为 `VARCHAR(60)`，保持「×3」的折算习惯一致
（20 × 3 = 60），两库字符容量相同。

### 3.3 `outcome_mapping_error` 对 NULL 静默漏检

模板写的是 `WHERE s.outcome <> CASE p.out_vest_type ... END`。
`dim_stay.outcome` 可空，`NULL <> 'death'` 求值为 UNKNOWN，**不计入计数**。

也就是说：映射未回填（`outcome IS NULL`）的停留，这条 blocking 检查判它通过。
而这恰恰是最该拦的情况。

**裁定**：DQ 模板加入 `OR s.outcome IS NULL`。属于 DQ SQL 的修改，需 CodeBuddy 处理（见 §5）。

### 3.4 `source_type` 取值域未定死

方案 §4.3 写 `source_type VARCHAR(16) NOT NULL  -- device / nurse（源 is_auto）`，
但源 `is_auto` 只有 `0/1`，而 §4.3 的取数规则 4 又要求排除 `_api`（接口原始层）。
也就是说：如果某条观测只以 `_api` 形式存在、没有进 `_record`，它的 `is_auto` 是什么值、
该记 `device` 还是第三类，方案没说。

DQ 的两条规则只认 `'device'` / `'nurse'`，任何第三值都会同时从
`obs_out_of_range` 的 `WHERE source_type='device'` 与 `device_vs_nurse_divergence` 的
`CASE WHEN` 中漏掉——**且不会有任何报错**。

**裁定**：取值域冻结为二元 `device` / `nurse`。
`is_auto=1` → `device`；`is_auto=0` 或 `NULL` → `nurse`。
若后续确认存在第三种来源，必须同步改 DQ 模板，不得只在 ETL 里加值。
列为 Q6 待确认项。

### 3.5 `device_vs_nurse_divergence` 存在除零

```sql
AND ABS(dev_avg - nur_avg) / nur_avg > 0.3
```

`nur_avg = 0` 时行为因库而异：MySQL 在 SELECT 上下文里返回 NULL 并给一条 warning
（该行静默漏检）；DM8 与 Oracle 兼容，预期抛除零错误（整条检查失败）。
两种结果都不对——前者漏检，后者让这条检查永远显示"未执行"。
尿量为 0、引流量为 0 都是常见真实值，不是脏数据。

> **待实测确认**：DM8 除零行为未在本项目实测过，`tools/dm-probe/` 中无对应条目。
> 若 DM 实际返回 NULL，本条的影响就只是漏检，优先级可降。

**裁定**：加 `AND nur_avg <> 0`。属 DQ SQL 修改。

### 3.6 DQ 模板硬编码 schema 名，与配置驱动冲突

`dq_*.sql` 里写死了 `ICU_CORE.` / `ICU_STG.` / `ICU_DERIVED.`，
而 `DataSourceProperties.Research.Schemas` 是可配置的（`stg/core/derived/research`）。
README 铁律 1 明确「代码与镜像内不允许出现 schema 名」。

**裁定**：模板中的 schema 前缀改为结构占位符，如 `{schema_core}.fact_observation`。
`SqlTemplate.SAFE_IDENTIFIER` 已接受 `ICU_CORE` 这种形态，技术上无需改动渲染逻辑；
`DqProperties.templateVars()` 增加四项 schema 变量即可。

### 3.7 `derived_sofa` 结构未定义，且缺版本化列

DQ 只引用 `missing_item_count`，但项目硬约束要求派生指标表必须记录
**算法版本、窗口规则、基线规则**，且历史批次不可覆盖。

**裁定**：`derived_sofa` 至少包含

| 列 | 类型 | 说明 |
|---|---|---|
| `stay_id` | `BIGINT` | → `dim_stay.id` |
| `score_time` | `TIMESTAMP` | **评分窗口起点 = 入科时间**；装载时刻由 `create_time` 承载，不得写进本列 |
| `sofa_total` | `INT` | 总分 |
| `resp_score` / `coag_score` / `liver_score` / `cardio_score` / `cns_score` / `renal_score` | `INT` | 六项分项，**缺项为 NULL，不写 0** |
| `missing_item_count` | `INT` | 缺失项数，DQ 依赖 |
| `resp_data` / `coag_data` / `liver_data` / `cardio_data` / `cns_data` / `renal_data` | `VARCHAR(255)` | 原始取值，供复核 |
| `algorithm_version` | `VARCHAR(32)` | 必填 |
| `window_rule` | `VARCHAR(128)` | 必填，如 `24h-worst` |
| `baseline_rule` | `VARCHAR(128)` | 必填 |
| `load_batch` | `VARCHAR(32)` | 必填 |

> `missing_item_count >= 2` 是 DQ 的判据，所以**分项缺失必须写 NULL 而非 0**。
> 方案 §6.3 记录的历史问题正是「null 仍给 0 分」，这条列契约就是为了让它无法再发生。

**已落地**：`deploy/sql/{dm,mysql}/006_p3_derived.sql`。相对上表有三处强化：

| 强化点 | 做法 | 依据 |
|---|---|---|
| 唯一键 | 含 `algorithm_version / window_rule / baseline_rule / load_batch` | §5.1 要求两套版本并行计算；只按 `(stay_id, score_time)` 唯一会让 `sofa2_2025` 覆盖 `sofa_1996`，老队列无法复现 |
| 缺项 NULL | 六项分项与总分全部可空 | §6.3「null 仍给 0 分」致缺 3 项者得 3 分、误跨 Sepsis-3 阈值 |
| 版本非空 | 三列 `NOT NULL` | 空版本号等于放弃可比性 |

> 上表的 `VARCHAR(255)` 在 DM 侧一律落 `VARCHAR(765)`（×3，`LENGTH_IN_CHAR=0`）。
> 列契约只写了逻辑容量，落地时按方言折算——这与 `dim_stay.outcome` 的 20/60 是同一条规则。

---

## 4. 交付顺序（避免互相踩）

| 顺序 | 状态 | 内容 | 依赖 |
|---|---|---|---|
| 1 | ✅ | 本文档：列契约冻结 | — |
| 2 | ✅ | `fact_observation` DDL 双方言（`005_p2_facts.sql`，T3.1 部分） | 本文档 §2 |
| 3 | ✅ | `check-naming.js` 的 `fact_*` 例外 | 步骤 2 |
| 4 | ✅ | 修 §3.1–§3.6 的 DDL / DQ SQL（列宽、NULL、CAST、除零、schema 占位符） | 本文档 |
| 5 | ⬜ | T2.5 建 `stg_patient_info`，保留源 `id` 作主键 | 步骤 4 |
| 6 | ✅ | `derived_sofa` DDL 双方言（`006_p3_derived.sql`），版本化三列参与唯一键 | 步骤 4 |
| 7 | ⬜ | 其余 5 张事实表 DDL（列清单待确认，见 Q5） | 步骤 4 |
| 8 | ⬜ | 建 `ICU_*` 四 schema（T1.1） | 需授权 |
| 9 | ⬜ | 连库跑 6 项 DQ，确认 0 项「未执行」 | 步骤 5–8 |

> 步骤 4 的修复只解决「检查逻辑写错」，**不代表 DQ 现在能跑**：
> 步骤 5–9 未完成时，6 项检查全部会以「表不存在」失败。
> 差别在于——现在失败是**可见且指向正确原因**的（`SQLState=42xxx` + 缺表提示），
> 不会像修之前那样静默判通过。

**步骤 5 的硬要求**：`stg_patient_info.id` 必须是源 `patient_info.id` 原值，
不得替换为代理键。否则 DQ `outcome_mapping_error` 的 join 直接断，
且 STG 失去「一对一可回溯源表」的语义。

---

## 5. 待修清单

| # | 文件 | 改动 | 严重度 | 状态 |
|---|---|---|---|---|
| 1 | `deploy/sql/mysql/004_p1_dims.sql` | `dim_stay.outcome` → `VARCHAR(20)`（原 16，`transfer_hospital` 17 字符会被截断） | 高 | ✅ `6d78403` |
| 2 | `deploy/sql/dm/004_p1_dims.sql` | `dim_stay.outcome` → `VARCHAR(60)`，与 MySQL 保持 ×3 | 低 | ✅ `6d78403` |
| 3 | `src/main/resources/dialect/common/dq_outcome_mapping_error.sql` | `WHERE` 增加 `OR s.outcome IS NULL`；join 改 `CAST(p.id AS CHAR(32))` | 高 | ✅ `6d78403` |
| 4 | `src/main/resources/dialect/{dm,mysql}/dq_device_vs_nurse_divergence.sql` | 分母改 `NULLIF(nur_avg, 0)`，**不是** `AND nur_avg <> 0` | 中 | ✅ `6d78403` |
| 5 | `src/main/resources/dialect/**/dq_*.sql` | schema 前缀改占位符 `{schema_core}` 等 | 中 | 🔄 工作区 |
| 6 | `src/main/java/com/ccr/dq/DqTemplateVars.java` | 新增，统一组装四项 schema + 参数占位符 | 中 | 🔄 工作区 |
| 7 | `src/test/java/com/ccr/dq/DqRunnerTest.java` | `VARS` 改由 `DqTemplateVars.build` 生成；补五个用例 | 中 | 🔄 工作区 |

### 5.1 为什么要 `NULLIF` 而不是 `AND nur_avg <> 0`

我最初在契约里写的是「增加 `AND nur_avg <> 0`」，实施时改成了 `NULLIF(nur_avg, 0)`，
原因是前者**挡不住**：

```sql
WHERE dev_avg IS NOT NULL AND nur_avg IS NOT NULL AND nur_avg <> 0
  AND ABS(dev_avg - nur_avg) / nur_avg > 0.3
```

SQL 不保证 `WHERE` 子句的短路求值，优化器可以任意重排谓词。
`nur_avg <> 0` 与除法的先后顺序没有语言层面的保证，
DM8 与 Oracle 兼容，遇到 `x/0` 会直接抛错，整条检查变成「未执行」。

`NULLIF(nur_avg, 0)` 让分母变成 `NULL`，`x/NULL` 得 `NULL`，
比较结果 UNKNOWN 自然不计入——**不依赖求值顺序**，且两库行为一致。

### 5.2 回归用例（均做过反向验证）

| 用例 | 守住的行为 | 反向验证 |
|---|---|---|
| `StayOutcomeTest.longestOutcomeFitsColumn` | 直读两库 DDL，列宽必须容下最长 outcome | 改回 `VARCHAR(16)` 立即失败 ✅ |
| `DqRunnerTest.outcomeCheckHandlesNull` | 必须有 `IS NULL` 且与 `<>` 并列 | 移除后立即失败 ✅ |
| `DqRunnerTest.outcomeJoinCastsExplicitly` | join 必须显式 CAST | — |
| `DqRunnerTest.divergenceGuardsAgainstZeroDivisor` | 分母必须是 `NULLIF`，不能是裸 `nur_avg` | — |

> **`CAST` 必须带长度**：DM 沿用 Oracle 语义，裸 `CHAR` 按 `CHAR(1)` 处理，
> `'12345'` 被截成 `'1'`——等于用一个更隐蔽的错配替换掉原来的错配。
> 依据是 `tools/dm-probe/probe2.txt` 的 `cast-char3` 实测（`L=1`）。

---

## 6. 工具与规范的 `fact_*` 例外（已闭合）

我曾用最小样例实测 `tools/check-naming.js`，`fact_*` 会被判三处违规
（`stay_id` 作主键、缺 `id`、缺 10 个审计字段）。该问题已在
commit `463a6f5` 中修复，当前 `node tools/check-naming.js` 全部通过（10 个 SQL 文件）。

已落的规则（与本文档 §2 一致）：

| 规则 | `fact_*` 的处理 |
|---|---|
| 主键 | 必须声明复合 `PRIMARY KEY`，不要求 `id` |
| `stay_id` | 跳过「MIMIC 词汇作主键」判定 |
| 审计字段 | 只要求 `del_flag` + `load_batch` |
| 分区子句 | `PARTITION BY` 作为列块终止标记，避免 `PARTITION p_xxx` 被误读成列 |

《表与字段命名规范》§7 的检查项 4/5 也已同步补上例外说明，文档与工具一致。

> 这条例外的边界值得记住：**只免除「为了统一」的列（`id`、审计十件套），
> 不免除「为了正确」的列（复合主键、`del_flag`、`load_batch`）。**
> 前者加了只是风格一致，后者缺了会让重跑产生重复行、让源侧软删数据混进来。

---

## 7. 未决项（需院方/负责人确认）

| # | 事项 | 影响 |
|---|---|---|
| Q1 | 事实表是否分区 | ✅ 已决策：`005_p2_facts.sql` 已按 `PARTITION BY RANGE (item_time)` 落地，DM/MySQL 双方言一致 |
| Q2 | `item_value` 的 CAST 规则 | 源是 `varchar(500)`，需要唯一一种明确的十进制格式；无法解析时落 `item_json_value` 并打标，不在 ETL 里兜底 |
| Q3 | `src_record_id` 取哪个源列 | 现定为 `VARCHAR(32)`。必须实测源侧标识类型：若是 `BIGINT` 应改数值；若源单号含字母则 32 位可能不足 |
| Q4 | `derived_sofa` 的窗口规则取值 | `24h-worst` / `first-24h` / `daily-worst` 在学术上不等价，必须定死后写入 `window_rule` 列 |
| Q5 | 其余 5 张事实表的列清单 | 方案 §4.3 只给了 `fact_observation` 完整 DDL，其余仅文字规则。**已由实测推进一部分**：`fact_bloodgas` 与 `fact_score` 已按本节骨架 + 实测落 DDL（见 §2.3、§2.4）；`fact_output / fact_input / fact_medication` 仍在 `fact_observation` 骨架内，可直接落地；`fact_procedure` 需先确认源（方案 §L912 定为 measure/crrt/ecmo/tube 多源区间事件，不是单表，须单独设计） |
| Q6 | `source_type` 是否只有两值 | DQ 只认 `device` / `nurse`（§3.4）。若源侧确有第三种来源，两条 DQ 都会漏检 |
