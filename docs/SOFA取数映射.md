# SOFA 取数映射（item_code 对照）

> 状态：算法已实现并测试；**取数层待事实表落地**　日期：2026-10-30
> 对应任务：T4.1　依据：方案 §5.1、§6.2；实测数据来自 `tools/dm-probe/` 留档

本文只解决一件事：**SOFA 六项各自从哪张表的哪个 item_code 取数**。
算法本身在 `com.ccr.derived.SofaCalculator`，已用 38 项边界用例锁定。

---

## 0. 一个必须先纠正的认知偏差

方案 §5.1 的映射表写的是 `param_IBPm` / `param_set_FiO2` / `param_VTe` 这类前缀。
**实测库里是 `oi_` 前缀。**

`tools/dm-probe/vent2.txt` 的 `dict-resp` 小节直接来自 `config_observe_item`：

```
item_code=oi_fio2             item_name=FiO2          item_unit=%
item_code=oi_FiO2(设定值)      item_name=FiO2(设定值)   item_unit=%
item_code=oi_pjy              item_name=无创平均压     item_unit=mmHg
item_code=oi_ycpjy            item_name=有创平均压     item_unit=mmHg
item_code=oi_yll              item_name=24小时尿量     item_unit=ml/日
item_code=oi_GCSpf            item_name=GCS           item_unit=
```

按 `param_` 去查会全部落空——**而这不会报错，只会让六项全部变成"缺项"**，
最终输出一堆 `missing_item_count=6` 的评分。这类失败很隐蔽：DQ 会报"缺失率高"，
看起来像临床没测，实际是映射写错了前缀。

> `param_` 可能是 `measure` 模块或其他版本系统的前缀。**未实测确认前不要混用**，
> 列为待确认项 Q7。

---

## 1. 六项映射（实测证据分级）

| SOFA 项 | 来源表 | item_code | 单位 | 证据强度 |
|---|---|---|---|---|
| **呼吸** P/F | `fact_bloodgas` | PaO2：**待确认** | mmHg | ⚠️ 见 §2 |
| | `fact_observation` | `oi_fio2` / `oi_FiO2(设定值)` | `%` | ✅ 实测 |
| **凝血** 血小板 | `fact_lab` | `lis_item_name LIKE '%血小板%'` | ×10³/µL | ✅ 实测（按名称过滤） |
| **肝** 胆红素 | `fact_lab` | `lis_item_name LIKE '%胆红素%'` | µmol/L | ✅ 实测（按名称过滤） |
| **循环** MAP | `fact_observation` | `oi_pjy`（无创）/ `oi_ycpjy`（有创） | mmHg | ✅ 实测 |
| **循环** 升压药 | `fact_medication` | `name LIKE '%去甲%'` 等 | µg/kg/min | ⚠️ 需按浓度折算，见 §3 |
| **神经** GCS | `fact_observation` | `oi_GCSpf`（另有 `oi_gcs_nicu`） | 分 | ⚠️ 两个 code 同名，见 §2.2 |
| **肾** 肌酐 | `fact_lab` | `lis_item_name LIKE '%肌酐%'` | µmol/L | ✅ 实测 |
| **肾** 尿量 | `fact_output` | `oi_yll` | ml/日 | ✅ 实测 |

### 1.1 覆盖率（`vent.txt` / `finalendpoint.txt` 实测，B 院 3,657 次停留）

| 项 | item_code | 记录数 | 停留数 | 停留覆盖率 |
|---|---|---|---|---|
| FiO2（设定值） | `oi_FiO2(设定值)` | 112,080 | 1,020 | 27.9% |
| 无创平均压 | `oi_pjy` | 711,905 | 3,637 | 99.5% |
| 有创平均压 | `oi_ycpjy` | 122,805 | 570 | 15.6% |
| 24 小时尿量 | `oi_yll` | 46,704 | 3,239 | 88.6% |
| GCS | `oi_GCSpf` | 50,978 | 3,563 | 97.4% |
| 机械通气（任一参数） | 7 项并集 | — | 816 | 22.3% |
| 乳酸 | LIS 名称过滤 | 40,067 | 2,945 | 80.5% |
| 肌酐 | LIS 名称过滤 | 14,212 | 2,945 | 80.5% |

**关键读数**：FiO2 覆盖率仅 27.9%，意味着**呼吸项在约七成停留上会是缺项**。
这不是实现缺陷，是数据现状。研究导出必须按 `researchUsable()` 过滤，
否则「完整度 ≥5/6」的队列会小得超出预期。

---

## 2. 三处必须实测确认后才能上线的点

### 2.1 PaO2 的 item_code 完全未知（阻塞呼吸项）

探针留档里**没有任何 PaO2 的 `item_code` 实测**。
方案 §5.1 说 PaO2 来自 `fact_bloodgas`（源表 `patient_abs_record_item`），
但该表的 `item_code` 清单从未被采集过。

**这不影响算法**——`SofaCalculator.resp()` 只要两个数，
无论 PaO2 从血气表还是 LIS 来。但**取数 SQL 无法编写**。

待办：跑一次只读勘查，取 `patient_abs_record_item` 的 `item_code` 分布。
在此之前呼吸项只能是缺项。

### 2.2 `oi_GCSpf` 是「GCS 总分」还是「GCS 分项」未确认

`oi_GCSpf` 名称是 `GCS`（`vent2.txt` 实测），3,563 个停留有记录，看起来就是总分。
但同日还有 `oi_gcs_nicu`（`vent.txt` 实测，名称同为 `GCS`）。

两个 code 名称相同、来源不同，**必须确认哪个是 E/V/M 三项之和**。
若取到的是分项（如仅 E 项 1–4），`SofaCalculator.cns()` 会把所有患者算成 4 分
（因为 1–4 < 6），造成全库神经系统重度异常——**且分数看起来完全合理**。

待办：抽样 20 条，看取值分布是 3–15 还是 1–4/1–6。

### 2.3 `oi_yll` 是「24 小时尿量」还是「单次尿量」未确认

`item_unit` 是 `ml/日`（实测），名称是「24小时尿量」，指向日总量。
但 `fact_output` 若按事件粒度落地（每次排尿一条），`oi_yll` 可能仍是单次值。

`SofaCalculator.renal()` 的尿量阈值是「24 小时总量 <500 / <200」，
若误用单次值，几乎所有患者都会是 4 分。

待办：确认该 item 是否已按日聚合；若否，需在派生层先做 24h 求和。

---

## 3. 升压药剂量折算（循环项的最大坑）

`fact_medication` 取自 `patient_advice_execute`，实测字段（`vaso2.txt`）：
`drug_now_speed`（泵速）、`drug_speed_unit`（实测为 `ml/h`）、药品名。

**泵速是 ml/h，不是 µg/kg/min。** SOFA 的 3/4 分完全依赖后者：

```
µg/kg/min = (ml/h × 浓度 µg/ml) / 60 / 体重 kg
```

三个分母都容易出问题：

| 分量 | 实测情况 | 影响 |
|---|---|---|
| 浓度 | 在药品名里，如「5%葡萄糖注射液 45ml+重酒石酸去甲肾上腺素注射液…」 | 需从药名解析，格式不统一 |
| 体重 | 方案 §5.1 提到 `standard_weight` | **缺失时不能默认 70kg 静默代入** |
| 泵速填充率 | 实测 74.4%（6,956/9,348） | 四分之一无泵速 |

**裁定**：
- 浓度解析失败 → 该项记为缺项，**不按默认浓度估算**
- 体重缺失 → 缺项，**不用 fallback 70kg**
- 有药无剂量 → `SofaCalculator.cardio()` 已返回 `null`（不猜 3 分还是 4 分）

> 方案 §2.1 记录 doctor 侧用了 `weight_source = fallback70` 的兜底，
> 这正是它 SOFA 不可信的原因之一。自研版本明确不复制这个做法。

---

## 4. 单位换算（已封进算法，取数层不要重复做）

| 项 | 源单位 | 算法期望 | 换算 |
|---|---|---|---|
| FiO2 | `%`（21–100） | 小数（0.21–1.0） | 由 `SofaCalculator.fio2Fraction()` 处理 |
| 胆红素 | µmol/L | mg/dL | 算法内 ÷17.1，**取数层不要先转** |
| 肌酐 | µmol/L | mg/dL | 算法内 ÷88.4，同上 |
| 血小板 | ×10³/µL | 同 | 无需换算 |

**换算只在一处做。** 若取数 SQL 先转一次、算法再转一次，数值会差 17 倍或 88 倍，
而且不会有任何报错。调用时显式传 `Unit.SI` 或 `Unit.CONVENTIONAL` 声明来源单位，
不传则返回 `null`（缺项）——宁可缺项，不要猜单位。

### 4.1 浮点误差已处理

`205.2 / 17.1` 在 IEEE 754 下得 `11.999999999999998`，会让恰好 12.0 mg/dL 的值
从 4 分掉到 3 分。`309.4 / 88.4` 同理。
算法内用 `toMgDl()` 把结果保留 6 位小数消除该误差，
并由 `SofaCalculatorTest$Liver.siUnit` 等用例锁定。

---

## 5. 交付状态

| 部分 | 状态 | 位置 |
|---|---|---|
| 六项打分算法 | ✅ 已实现 | `com.ccr.derived.SofaCalculator` |
| 缺失项语义 + 版本化字段 | ✅ 已实现 | `com.ccr.derived.SofaScore` |
| 边界值用例（38 项） | ✅ 全绿 | `SofaCalculatorTest` / `SofaScoreTest` |
| `derived_sofa` DDL 双方言 | ✅ 已落地 | `deploy/sql/{dm,mysql}/006_p3_derived.sql` |
| **取数 SQL（STG/CORE → DERIVED）** | ⬜ **阻塞** | 依赖 §2 的三项确认 + `fact_lab` / `fact_bloodgas` 落地 |
| 与 doctor 记录双算比对 | ⬜ | 依赖取数 SQL |

> 换句话说：**算法可用、可测、可复现；但还没有数据喂给它。**
> 阻塞点不在 T4，在 T3（事实层）与 §2 的三个实测确认。

---

## 6. 新增待确认项

| # | 事项 | 影响 | 建议做法 |
|---|---|---|---|
| Q7 | `param_` 前缀是否存在（与 `oi_` 并存于不同模块？） | 前缀写错会让六项全变缺项且不报错 | 查 `config_measure_item` 等字典表 |
| Q8 | PaO2 的 item_code | 呼吸项无法取数 | 查 `patient_abs_record_item` 的 item_code 分布 |
| Q9 | `oi_GCSpf` 是总分还是分项 | 分项误当总分会让全库神经项算成 4 分 | 抽样 20 条看取值域 |
| Q10 | `oi_yll` 是否已按日聚合 | 单次值当 24h 总量会让肾项普遍 4 分 | 看单停留单日记录条数 |
| Q11 | 尿量 24h 窗口的起点 | 与 `window_rule` 绑定，不同起点结果不同 | 随 `window_rule` 一并定死 |

### 6.1 勘查脚本已就绪

`tools/dm-probe/DmSofaProbe.java` 一次性覆盖 Q7–Q11，全为只读 SELECT。
运行方式见 `tools/dm-probe/README.md`。

**当前状态：脚本已写好并通过编译，但尚未运行** —— 本机缺少
`dm-probe.local.properties`，`DM_URL` / `DM_USER` / `DM_PWD` 环境变量也未设置。

跑完后把 `sofa-probe.txt` 的内容按下面五项逐条回填即可解锁取数 SQL：

| 输出小节 | 回答什么 | 回填到 |
|---|---|---|
| `[abs-dict]` / `[pao2-in-lis]` / `[pao2-in-observe]` / `[pao2-by-name]` | PaO2 到底在血气表还是 LIS，code 是什么 | Q8 |
| `[gcs-range]` / `[gcs-values]` | 取值是 3–15 还是 1–4/1–6 | Q9 |
| `[urine-per-day]` / `[urine-values]` | 单日条数是否普遍为 1，量级是日总量还是单次 | Q10 / Q11 |
| `[param-prefix]` / `[oi-prefix]` / `[param-named]` | `param_` 是否真实存在 | Q7 |
| `[weight-field]` / `[speed-units]` / `[vaso-names]` | 升压药折算的分母与浓度可解析性 | §3 |

### 6.2 脚本里的三个语法取舍（都因为 DM 上未实测）

| 写法 | 为什么不用更自然的写法 |
|---|---|
| `TO_CHAR(ITEM_TIME,'YYYYMMDD')` 分组 | `CAST(... AS DATE)` 在 DM 上没实测过；`smoke.txt` 只验过 `DATE_FORMAT` 通过、`DATE_SUB` 报 `-2007` |
| `SUBSTR(ITEM_CODE,1,6) = 'param_'` | `LIKE 'param\_%' ESCAPE '\'` 的 `ESCAPE` 子句未实测；且 `_` 在 LIKE 里是单字符通配符，不转义会误匹配 |
| 先 `DatabaseMetaData.getColumns` 自查列名 | 留档里 `patient_abs_record_item` 只记过 `item_unit` 一列，直接假设 `PATIENT_ID` 存在可能整条 SQL 失败 |

> 这三处不是过度谨慎。勘查脚本本身若因语法问题跑不出结果，
> 就得再连一次库排查——而连库需要人工配合，成本远高于多写两行保守代码。
