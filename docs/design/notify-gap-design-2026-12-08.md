# 通知与提醒模块：现状核实与缺口设计

> 日期：2026-12-08
> 范围：`src/main/java/com/ccr/web/notify/`、`src/main/java/com/ccr/schedule/MilestoneScanner.java`、`deploy/sql/{dm,mysql}/030_notify.sql`、`034_notify.sql`
> 性质：**只读核实 + 设计取舍**，本文档不含业务代码改动。

## 一、现有实现规模

| 项 | 实测 |
|---|---|
| Java 类 | 9 个（`notify/` 下 8 个 + `schedule/MilestoneScanner`），约 3975 行 |
| 表 | `job_notify_rule` / `job_notify_message` / `job_notify_channel` / `job_notify_pref` |
| 规则种子 | 10 条（`030_notify.sql` 5 条 + `034_notify.sql` 5 条） |
| 通道 | 站内（SITE）、短信（SMS）、邮件（EMAIL），`ChannelSender` 三实现 |
| 前端 | `notify.html` 约 1587 行 |

需求文档里的能力**约 90% 已实现并接线**，不需从零开发。

## 二、逐条规则真伪核实（关键产出）

判据：规则 `receivers` 里的占位符能否在 emit 的 ctx 里解析出真人。
`NotifyEngine.resolveReceivers`（`:444`）从 **ctx 顶层** 取 `projectCode`（`:451`）；
取不到时 `@owner`/`@members` 走到 `:463` 记 note「缺少 projectCode，已跳过」，
最终 `:292` 判 receivers 为空 → `unroutable++` → **0 条送达**。

| # | 规则 | receivers | emit 点 | ctx 顶层有 projectCode | 判定 |
|---|---|---|---|---|---|
| 1 | RULE-MILESTONE-DUE | `@owner,@members` | `MilestoneScanner:342` | ✅ `:330` | 能发 |
| 2 | RULE-MILESTONE-OVERDUE | `@owner,@members` | 同上 | ✅ + `receiverFallback=@admins` `:334` | 能发（含兜底） |
| 3 | RULE-MEMBER-ADDED | `@members,@admins` | 成员变更处 | 由 topic/project 上下文带 | 能发 |
| 4 | **RULE-PACK-DONE** | `@owner,@members` | `PackService:417` | ❌ **缺** | **发不出** |
| 5 | RULE-PACK-FAILED | `@admins` | `PackService` | 不需要 | 能发 |
| 6 | RULE-ETL-FAILED | `@admins` | `EtlScheduler:467` | 不需要 | 能发 |
| 7 | RULE-DATASET-READY | `@members` | `DatasetBuilderService:222` | ✅ `:215` | 能发 |
| 8 | **RULE-DQ-ALERT** | `@owner` | `DqRunner:124` | ❌ **缺** | **发不出** |
| 9 | RULE-ACCESS-DENIED | `@admins` | `DeniedAuditAdvice:171` | 不需要 | 能发 |
| 10 | RULE-TOPIC-ACHIEVEMENT | `@members` | 成果登记处 | 由 topic 上下文带 | 能发 |

**结论：10 条里 2 条真发不出去（PACK_DONE、DQ_ALERT）。**

### 缺口 A：RULE-PACK-DONE 收件人永远为空

- 事实：`PackService.java:404-417` 的 ctx 只有 `bizType/bizCode/datasetCode/packCode/actor/vars`，**无 `projectCode`**。
- 规则配的是 `@owner,@members` → 解析必空 → 0 送达。
- 讽刺点：同一文件里 `RULE-PACK-FAILED` 的种子 remark **自己写明了这个坑**
  （"ctx 里只有 taskId/errorMsg，没有 projectCode，配 @owner 会永远解析为空"），
  但 PACK_DONE 那条种子没写同样的警告，于是重犯了。
- 数据基础：`research_dataset.project_code` 存在（可空，`015_research_project.sql:44`），
  `PackSpec` 无 projectCode 字段（record 第 7 位是 `note`）。
- 方案：
  - **A1 补参数**：出包处按 `datasetCode` 反查 `research_dataset.project_code` 塞进 ctx 顶层。多一次 DB 查询；project_code 为空时仍不解析。
  - **A2 改收件人**：规则改 `@admins`。零代码，但课题成员收不到自己的包就绪通知，语义丢一半。
  - **A3 补参数 + fallback（推荐）**：A1 + `ctx.put("receiverFallback","@admins")`，与 `MILESTONE_OVERDUE:334` 的成熟做法一致；project_code 为空时退到管理员，不再静默丢通知。

### 缺口 B：RULE-DQ-ALERT 收件人与上下文不匹配

- 事实：`DqRunner.java:113-123` 的 ctx 只有 `bizType/bizCode/actor/vars`，**无 `projectCode`**。
- 根因不同：`DqRunner.run(conn, dialect, check, vars)` 本身是**全局质控扫描**，签名里根本没有课题维度——
  不是"忘了传"，而是**规则配错了对象**：质量告警被配成发给课题负责人。
- 方案：
  - **B1 改收件人（推荐，最小）**：`RULE-DQ-ALERT` 改 `@admins`，与 `ETL_FAILED` 一致。
  - **B2 加课题维度**：DqRunner 增加 projectCode 入参，按数据集所属课题发。改动链长（调用方、任务定义、重跑逻辑），且"全局质控"语义本身就不属于某个课题。
  - 结论：B1。DQ 是数据治理层告警，受众是管理员，不是某个 PI。

## 三、三个功能缺口的设计取舍

### 缺口 1：伦理审批到期提醒（真缺口）

**事实**：
- 字段齐全：`deploy/sql/dm/042_project_ethics.sql` 的 `ethic_status / ethic_no / ethic_pi / ethic_approve_date / ethic_expire_date / ethic_revision / consent_waiver`。
- 读写链路已通：`ProjectService.java:265` 写、`:394` 读 `ethicExpireDate`、`:665-675` 日期校验。
- **无提醒**：`MilestoneScanner.java:257-264` 只扫 `research_project_step`（`step_key + plan_date + done_time IS NULL + EXISTS 课题`），不看 `ethic_expire_date`；`notify/` 目录下 `ethic` **0 命中**。

**方案对比**：

| 方案 | 做法 | 隐患 | 成本 |
|---|---|---|---|
| **A 扩展 MilestoneScanner** | 在同一 scan 里加一段查 `research_project.ethic_expire_date` | 里程碑扫描器职责变宽；两者失效语义不同（步骤是"逾期"，伦理是"批件过期即违法"，优先级更高，混在一个 dedup 体系里会被 1440 分钟去重压制） | 小 |
| **B 独立 EthicScanner（推荐）** | 新建 `schedule/EthicScanner`，独立 cron、独立 dedup、独立事件类型 | 多一个调度线程；但可单测、可独立配频率 | 中 |
| C 复用 DQ/定时任务 | 塞进现有某个 scheduled 任务 | 职责更混乱，排查困难 | 小但技术债高 |

**推荐 B**，理由：伦理批件过期属于**合规红线**，提醒频率与级别都应高于普通里程碑（建议 `URGENT` + `need_ack=1`），
不应与里程碑共用 `dedup_minutes=1440`。

**必须注意的坑（`RULE-PACK-FAILED` 已踩过）**：emit ctx 顶层必须含 `projectCode`，否则 `@owner` 解析为空、通知静默丢失。

**SQL**：新增 `deploy/sql/dm/047_ethic_notify_rules.sql` + `mysql/047_ethic_notify_rules.sql`，
含 `RULE-ETHIC-DUE`（WARN，窗口内）与 `RULE-ETHIC-OVERDUE`（URGENT + need_ack，已过期）。

### 缺口 2：动态提醒频率（无临近加密）

**事实**：`MilestoneScanner.java:67` `DUE_WINDOW_DAYS=7` 硬编码；`:133` `scheduleWithFixedDelay` 每天一次；`:189` `scan(day, day.plusDays(7), false)`；规则 `dedup_minutes=1440`。7 天内只在第 7 天提醒一次，之后每天一次，**不区分"还有 7 天"和"明天到期"**。

| 方案 | 做法 | 取舍 |
|---|---|---|
| **A 拆多条规则** | `RULE-MILESTONE-DUE-7D / 3D / 1D`，各自 `dedup_minutes` | 贴合现有规则引擎，**零 Java 改动**；但规则表膨胀，用户侧有三条规则要维护 |
| **B dedup 动态化** | 按 `daysLeft` 算 dedup：>3 天用 1440，≤3 天用 240 | 代码改动小；但"去重窗口"语义被用来表达"提醒频率"，属概念混用，后续难维护 |
| C 规则加频率字段 | `job_notify_rule` 加 `escalate_json`（如 `[{days:7,dedup:1440},{days:3,dedup:240}]`） | 最干净，但要改表 + 引擎 + 前端三处 |

**推荐 A**：现有引擎已支持 `receiverFallback`、`need_ack`、`dedup_minutes` 等表达力，拆规则能完全靠配置实现，
符合项目"能配置就不写代码"的既有取向（`ETL_DONE` 的注释就是这个态度）。
若日后规则条数成为负担，再演进到 C。

### 缺口 3：按事件类型的优先级覆盖

**事实**：`job_notify_pref` 只有全局 `min_level`（`NotifyEngine.java:641` 唯一过滤点：
`levelRank(level) < levelRank(pref.minLevel())` 即丢弃）；偏好字段为
`site_enabled / sms_enabled / email_enabled / min_level / quiet_start / quiet_end`。

**YAGNI 判断**：现有全局 `min_level` + 每条规则的 `level` 已经能表达"我不想要 INFO"。真正的痛点其实是**免打扰时段把紧急告警一起压掉**。所以：

- **不建议**做完整的"按事件类型覆盖优先级"（表结构、前端矩阵、引擎多一次查表，成本高、用得少）。
- **建议**做一件事：**安全/合规类事件强制不可静默**。
  - 具体：`ACCESS_DENIED`、`ETHIC-OVERDUE` 标记 `bypass_quiet`（免打扰时段仍发站内）、`bypass_min_level`（不受 `min_level` 压制）。
  - 实现：`job_notify_rule` 加两个 `CHAR(1)` 字段，`NotifyEngine` 在两处过滤点各加一个短路条件。
  - 理由：用户把安全告警调成静默是**真实的运维风险**，这条不能交给个人偏好决定。

## 四、待办优先级

| 优先 | 项 | 性质 | 建议 |
|---|---|---|---|
| P0 | RULE-DQ-ALERT 收件人改 `@admins` | 种子 SQL 一行 | 立即改，现在这条规则是死的 |
| P0 | RULE-PACK-DONE 补 projectCode + fallback | PackService + 种子 | 立即改 |
| P1 | 伦理到期提醒（EthicScanner + 047 双方言） | 新模块 | 本轮做 |
| P2 | 动态提醒频率（拆 3D/1D 规则） | 纯 SQL | 视用户意愿 |
| P3 | 安全类 bypass_quiet/bypass_min_level | 表 + 引擎 | 视用户意愿 |

## 五、明确不做

- 不做按事件类型的完整优先级矩阵（YAGNI）。
- 不改 `DqRunner` 的全局质控语义（B2）。
- 不动工作区另 66 个在途文件（网关/权限/研究数据录入，属另一批工作）。

---

## 附：本文档的核实方式

所有行号均来自 2026-12-08 会话内直接读取源码（`grep -n` / `sed -n`），非推测。
`NotifyEngine.resolveReceivers` 的四个分支（`:451` 取 projectCode、`:463` 缺 projectCode 记 note、
`:475` 调 resolveOwner、`:484` warn 日志）以及 `:292` 的空收件人分支均已逐行确认。
