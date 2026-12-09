# 通知模块三缺口：实现规格（2026-12-09）

> 上游：`docs/design/notify-gap-design-2026-12-08.md`（方案取舍与 10 条规则真伪矩阵）
> 性质：**实现规格**，本文档不含业务代码。
> 核实方式：所有行号来自 2026-12-09 会话内直接读源码。

## 零、先修正一条错误结论：缺口 3 不成立

2026-12-08 的设计文档把「按事件类型的优先级覆盖」列为待办，理由是
「用户可把 `ACCESS_DENIED` 等安全告警调成静默，这是真实运维风险」。
**2026-12-09 核实后确认这个风险不存在**，既有代码已经做对了：

1. `NotifyPrefService.channelEnabled`（:397-404）对 `SITE` **恒返回 true**；
   `site_enabled` 被刻意锁死为 `'1'`（`NotifyPrefService:144-146`、`:234` 写入时强制 `'1'`），
   代码注释写着「站内信是留痕底线，给了开关就一定会被关掉」。
2. 免打扰与 `min_level` 两个过滤点都带 `!SiteChannelSender.CODE.equals(channel)` 前置条件
   （`NotifyEngine:637-641`），**只作用于短信/邮件，站内不受限**。
3. `RULE-ACCESS-DENIED` 只配了 `'SITE'`（`034_notify.sql:171`）。

三者叠加：**越权告警走站内 → 站内用户关不掉、免打扰压不住、级别下限压不住 → 必然送达**。

**结论：不做缺口 3。** 原计划的 `bypass_quiet` / `bypass_min_level` 两个字段
等于重复实现已有行为，还会在 `job_notify_rule` 上留两个几乎恒为 `'0'` 的死列。

若将来确实需要（例如新增走短信的安全告警），再按需加；但**现在加是净负债**。

---

## 一、缺口 1：伦理审批到期提醒（真缺口，做）

### 现状

- 字段齐全：`deploy/sql/dm/042_project_ethics.sql` 的 `ethic_status` / `ethic_no` /
  `ethic_pi` / `ethic_approve_date` / `ethic_expire_date` / `ethic_revision` / `consent_waiver`。
- 读写链路已通：`ProjectService.java:265` 写、`:394` 读 `ethicExpireDate`、`:665-675` 日期校验。
- **无扫描、无规则**：`MilestoneScanner:257-264` 只扫 `research_project_step`；
  `notify/` 目录下 `ethic` **0 命中**；全仓 `ethic_expire` 只出现在 `ProjectService` / `ApiController`（读写，不是提醒）。

### 方案：独立 `EthicScanner`

不扩展 `MilestoneScanner`。理由：批件过期是**合规红线**（过期即不得继续使用该伦理批件做研究），
级别与频率都应高于普通里程碑，不该与里程碑共用 `dedup_minutes=1440` 的一天一次。

### 文件清单

| 文件 | 动作 | 说明 |
|---|---|---|
| `src/main/java/com/ccr/schedule/EthicScanner.java` | **新建** | 扫 `research_project.ethic_expire_date` |
| `deploy/sql/dm/048_ethic_notify_rules.sql` | **新建** | 建规则种子 + 存量库 UPDATE |
| `deploy/sql/mysql/048_ethic_notify_rules.sql` | **新建** | 同上，双方言 |
| `deploy/install.sh` | 改 | `SQL_FILES` 加 048、份数注释 41→42 |
| `tools/pack.js` | 改 | `expected` 加 048 |
| `src/test/java/com/ccr/schedule/EthicScannerTest.java` | **新建** | 见下 |

**不需要动** `KEY_TABLES` / `KEY_TOTAL`（048 不建表，只 INSERT/UPDATE 规则）。

### 扫描 SQL（照抄 `MilestoneScanner:257-264` 的 EXISTS 兜底范式）

`research_project` 自身就是课题表，所以不需要 JOIN，**但仍要 `del_flag='0'`**：

```sql
SELECT project_code, project_name, ethic_expire_date, ethic_status
  FROM {db}.research_project
 WHERE del_flag = '0'
   AND ethic_expire_date IS NOT NULL
   AND ethic_status IN ('approved')          -- 只有已批件才谈过期
   AND ethic_expire_date >= ? AND ethic_expire_date <= ?   -- DUE 窗口
   ORDER BY ethic_expire_date, project_code
```

逾期区间（`ethic_expire_date < today`）单独一条 `overdue` 查询，与里程碑一致。

**为什么加 `ethic_status IN ('approved')`**：`ethic_status` 默认 `'not_submitted'`，
未提交/驳回的课题 `ethic_expire_date` 若有值（脏数据或历史遗留）不该催办。

### 事件与规则

| 事件类型 | 规则 code | level | need_ack | dedup_minutes | 收件人 |
|---|---|---|---|---|---|
| `ETHIC_DUE` | `RULE-ETHIC-DUE` | `WARN` | `'0'` | `1440` | `@owner,@members` + `receiverFallback=@admins` |
| `ETHIC_OVERDUE` | `RULE-ETHIC-OVERDUE` | `URGENT` | `'1'` | `1440` | 同上 |

`ETHIC_OVERDUE` 用 `URGENT` + `need_ack=1`：批件已过期仍继续做研究是合规事故，必须有人认领。
`dedup_minutes=1440`（一天一次）而不是更密 —— 伦理到期不是「最后一刻才知道」的事，
提前 30 天进 DUE 窗口就足够，且过期后每天催一次已足够引起注意。

**DUE 窗口取 30 天**（不同于里程碑的 7 天）：伦理续批要走医院伦理委员会，流程以周计，
7 天窗口来不及走完流程。

### ctx 必须含的键（**踩过两次的坑**）

```java
ctx.put("bizType", "ETHIC");
ctx.put("bizCode", projectCode + ":" + ethicExpireDate);  // 一步骤一天一条地去重
ctx.put("projectCode", projectCode);                       // ★ 顶层！缺了通知静默丢弃
ctx.put("actor", "system");
ctx.put("receiverFallback", "@admins");                    // ★ 与 MilestoneScanner:334 一致
```

**`projectCode` 必须在 ctx 顶层**：`NotifyEngine.resolveReceivers:451` 只从顶层取，
放在 `vars` 里会解析为空 → `:292` 判空 → `unroutable++` → **0 条送达且无异常**。
`RULE-PACK-FAILED`（种子注释自述）、`RULE-PACK-DONE`（8e0a61d 修复）都栽在这里。

### 存量库迁移

`030` 的规则种子用 `INSERT ... WHERE NOT EXISTS`，**已部署的库不会重跑种子**，
所以 048 必须同时包含：
1. `INSERT ... WHERE NOT EXISTS`（给全新库）；
2. `UPDATE ... WHERE rule_code = ... AND (旧值条件)`（给存量库，幂等）。

范式参考 `034_notify.sql:186-192` 与 `047_notify_fix_dq_receivers.sql`。

### 测试要求

`EthicScannerTest`（纯逻辑，不起库）：
- 窗口内 → 产出 `ETHIC_DUE`；
- 已过期 → 产出 `ETHIC_OVERDUE`；
- `ethic_expire_date` 为 NULL / `ethic_status` 非 `approved` / `del_flag='1'` → 不命中；
- **ctx 顶层含 `projectCode`**（结构守卫，参照 `NotifyReceiverRouteGuardTest`）；
- 与 `MilestoneScanner` 互不干扰（各扫各的表）。

---

## 二、缺口 2：动态提醒频率（真缺口，做）

### 现状

`MilestoneScanner`：
- :67 `static final int DUE_WINDOW_DAYS = 7` 硬编码
- :133 `scheduleWithFixedDelay` 每天扫一次
- :189 `due = scan(day, day.plusDays(7), false)`
- :330 ctx 顶层有 `projectCode`（正确）
- :334 `MILESTONE_OVERDUE` 挂 `receiverFallback=@admins`（正确）
- 规则 `RULE-MILESTONE-DUE` 的 `dedup_minutes=1440`（一天一次）

**问题**：「还有 7 天」与「明天到期」提醒强度完全相同。科研团队对前者不会动作，
对后者必须动作 —— 现在只能靠用户自己看日期。

### 方案：按 daysLeft 分档 emit 不同事件类型 + 拆规则

**关键判断：分档必须靠"emit 不同 eventType"实现，不能只靠拆规则。**
因为 `NotifyEngine` 的去重键是 `eventType + bizCode`（`:385` 注释说明 bizCode 用
`projectCode:stepKey` 达到「一步骤一天一条」），如果三种紧迫度共用 `MILESTONE_DUE`，
改规则 `dedup_minutes` 无法区分「同一步骤的 7 天档和 1 天档」——
它们会被当成同一条被去重掉。

### 分档设计

| 事件类型 | 规则 code | 触发条件 | level | dedup | 收件人 |
|---|---|---|---|---|---|
| `MILESTONE_DUE` | `RULE-MILESTONE-DUE`（**改**） | `3 < daysLeft ≤ 7` | `INFO` | `1440` | `@owner,@members` |
| `MILESTONE_DUE_SOON` | `RULE-MILESTONE-DUE-SOON`（**新**） | `1 ≤ daysLeft ≤ 3` | `WARN` | `1440` | `@owner,@members` |
| `MILESTONE_DUE_TODAY` | `RULE-MILESTONE-DUE-TODAY`（**新**） | `daysLeft = 0` | `WARN` | `1440` | `@owner,@members` + fallback |
| `MILESTONE_OVERDUE` | 不动 | `daysLeft < 0` | `URGENT` | `1440` | `@owner,@members` + fallback |

**为什么 `dedup` 都保持 1440**：分档靠 eventType 已经把紧迫度区分开了，
再动 dedup 就是用「去重窗口」表达「提醒频率」——概念混用，后患无穷。
一天一次对每个档位都合理。

**为什么把 `RULE-MILESTONE-DUE` 从 `WARN` 降到 `INFO`**：现在 7 天档也是 WARN，
与 3 天档、今天到期档没有区别，降级后紧迫度才有梯度。
（注意：这是**改存量规则**，必须配 UPDATE 迁移。）

### MilestoneScanner 要改什么

1. `scan` 返回的行带上 `daysLeft` 计算结果（或在 emit 处按 `plan_date` 现算）；
2. emit 前按 daysLeft 决定 `eventType`（三档 + 逾期）；
3. `DUE_WINDOW_DAYS` **保持 7**（窗口不变，只是窗口内分档）；
4. `bizCode` **不需要带档位**（2026-12-09 实现前核实，修正了本节原先的判断）：
   - 去重键是 `eventType + bizCode`（`NotifyEngine:363-385`），三个档位用**不同 eventType**
     本身就已经互相隔离，不会被 1440 分钟窗口吞掉；
   - `bizCode` 保持 `projectCode + ":" + stepKey`（`:328` 既有写法）即可，
     加 tier 后缀反而让「同一课题同一阶段的提醒」在库里散成多行、查重时看不出是同一件事。
5. `receiverFallback` 只给 `DUE_TODAY` 与 `OVERDUE`（临期 4-7 天不该升级成全员打扰，
   照 `:332-334` 既有注释的判断）。

### 文件清单

| 文件 | 动作 |
|---|---|
| `src/main/java/com/ccr/schedule/MilestoneScanner.java` | 改（分档 emit、bizCode 带 tier） |
| `deploy/sql/dm/049_milestone_tiers.sql` | **新建**（种子 + 存量 UPDATE） |
| `deploy/sql/mysql/049_milestone_tiers.sql` | **新建** |
| `deploy/install.sh` | 改（加 049、份数 42→43） |
| `tools/pack.js` | 改（加 049） |
| `src/test/java/com/ccr/schedule/MilestoneScannerTierTest.java` | **新建** |

**不需要动** `KEY_TABLES`（049 不建表）。

### 测试要求

- daysLeft=7/4/3/1/0/-1 各自命中哪一档（边界值逐个断言）；
- 三档 eventType 的 `bizCode` 互不相同（防互相去重吞掉）；
- `receiverFallback` 只出现在 `DUE_TODAY` / `OVERDUE`；
- ctx 顶层含 `projectCode`。

---

## 三、共享约定（三处实现都要遵守）

1. **ctx 顶层必须放 `projectCode`**，放 `vars` 里等于没放。
2. **`receiverFallback` 语义**：本条规则一个收件人都解析不出时改发 `@admins`
   （`NotifyEngine:279-291`）。临期提醒**不放**（不升级成全员打扰），逾期/今天到期**要放**。
3. **规则种子必须配存量 UPDATE**：030/034 的 `INSERT ... WHERE NOT EXISTS` 对已部署库不生效。
4. **新增脚本三处同步**：`install.sh` 的 `SQL_FILES` + 份数注释、`pack.js` 的 `expected`。
   漏一处会被 `SqlManifestTest.noOrphanScripts` 或 `commentScriptCountMatchesArray` 判红。
5. **不建表就不动 `KEY_TABLES` / `KEY_TOTAL`**。
6. **变异测试纪律**（本项目已沉淀）：判据严格相等、expect 用裸值、期望数按非 skip 计、
   脚本末尾按判定退出码（`process.exit(1)`）；「看起来验过了实际没验」的
   total=0 判绿、恒真断言、陈旧 class 一律不接受。

## 四、实现顺序与依赖

```
缺口 1（伦理，048）──┐
                     ├── 都独立，可并行；但 install.sh / pack.js 是同一批文件的同一区域
缺口 2（频率，049）──┘
```

- **编号分配**：048 = 伦理规则；049 = 里程碑分档。047 已被 `8e0a61d` 占用。
- **`install.sh` / `pack.js` 冲突**：两个缺口都要改这两个文件的**相邻几行**。
  约定：**先完成的先提交，后完成的一方 `git diff` 后在对方基础上追加自己的行**
  （只加不删，份数注释按实际数组长度重算，不写死增量）。
- **建议顺序**：先缺口 1（伦理，合规价值更高、代码是新建、不动既有逻辑），
  再缺口 2（要改 `MilestoneScanner` 既有 emit 分支，风险更高）。
- **缺口 3 不做**（见第零节）。

## 五、明确不做

- 不做按事件类型的优先级矩阵（缺口 3 不成立，见第零节）。
- 不给 `job_notify_rule` 加 `bypass_quiet` / `bypass_min_level`（重复实现已有行为）。
- 不动 `DqRunner` 的全局质控语义（`8e0a61d` 已定：DQ 告警受众是管理员，不是某个 PI）。
- 不改 `site_enabled`（刻意锁死为 `'1'`，是留痕底线）。
- 不做 3 天窗口的伦理提醒（DUE 窗口取 30 天，伦理续批流程以周计）。
