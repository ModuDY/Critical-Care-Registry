# QA 脚本一致性审查：达梦（DM8）vs MySQL/MariaDB

- 审查人：QA 工程师 严过关
- 审查时间：2026-11-20 18:40 — 19:10
- 审查方式：**只读**。脚本未做任何修改；未在任何数据库执行 DM 脚本（无可用的 DM 实例），结论来自逐列文本对照 + 项目既有实测留档（`deploy/T1.1执行记录模板.md`、`docs/重症科研数据库工程方案.md` §17.6）
- 审查范围：`deploy/sql/mysql/` ↔ `deploy/sql/dm/` 的 **033、034、035、036** 四对脚本
  - 033 `job_home_pref` / `job_home_saved_search` / `job_home_content`
  - 034 `job_notify_pref` + `job_notify_message` 四列 ALTER + `job_sys_user` 两列 ALTER + 两条里程碑规则种子
  - 035 `research_tag_bind` / `research_topic_dataset` + 老表迁移
  - 036 `job_etl_task_ctrl` + `research_project_step.plan_date` ALTER + 索引

**核对手段**：写了一个只读解析脚本（`target/qa-work3/cmp_sql.py`），把两版的 `CREATE TABLE` 块解析成「列名/类型/NOT NULL/DEFAULT/内联注释 + 约束名 + 索引名与列序 + `COMMENT ON`」的结构化数据后逐项比对，而不是靠肉眼扫。逐表统计（列数、唯一键数、索引数、注释覆盖率）由 `target/qa-work3/stats.py` 输出；种子数据的字符串字面量另做集合比对。

> **⚠ 本报告有两个时点，读的时候请注意：**
> - **§1–§8 是首轮（18:40 时点）的审查结论**，当时 R1 / R2 / D1 / D2 都还没修。为保留"当时发现了什么"的痕迹，原文未改写。
> - **§9 是复验（19:20 时点）**：工程师已落实 R1 / R2 / D1 / D2 并冻结 038，我用升级后的 `cmp38.py` 重跑了 5 对脚本（033/034/035/036/038）。**R1、R2、D1、D2 四条已全部关闭**；同时新查出 4 条 038 注释截短与 2 条文档/口径问题。**结论以 §9 为准。**

---

## 1. 结论

**四对脚本结构完全同构，没有阻断项，也没有「MySQL 有列而 DM 完全没有」的情况。**

- 6 张表：**列名、列顺序、列数全部一致**；类型映射全部等价（`BIGINT AUTO_INCREMENT` ↔ `BIGINT IDENTITY(1,1)`、`TEXT` ↔ `CLOB`、`TIMESTAMP` ↔ `TIMESTAMP`、`CHAR(1)` ↔ `CHAR(1)`）；`NOT NULL` 与 `DEFAULT` 全部一致。
- **约束名全部显式且一致**（`uq_job_home_pref_username`、`uq_job_home_saved_search_code/_name`、`uq_job_home_content_code`、`uq_job_notify_pref_username`、`uq_research_tag_bind`、`uq_research_topic_dataset`、`uq_job_etl_task_ctrl_code`），DM 侧没有依赖系统生成名。
- **索引逐条对上且列序一致**：`idx_job_home_saved_search_user(username, search_type, sort_no)`、`idx_job_home_content_effect(content_type, enabled, effect_start_time, effect_end_time)`、`idx_research_tag_bind_tag(tag_code, obj_type)`、`idx_research_tag_bind_obj(obj_type, obj_code)`、`idx_research_topic_dataset_ds(dataset_code)`、`idx_job_etl_task_ctrl_state(enabled, paused)`、`idx_job_notify_message_ack(receiver, need_ack, ack_flag)`、`idx_research_project_step_plan(plan_date)`。
- **列注释覆盖率 MySQL / DM 均为 100%**，`COMMENT ON TABLE` 6 张表齐全；文字逐条一致，**仅 036 有 2 处 DM 侧文字被截短**（一般，见 §3）。
- **种子数据**：033 一条公告、034 两条里程碑规则、035 老表迁移，两版字段值逐字相同（034 的 DM 版把一条多行 `VALUES` 拆成两条 `INSERT`，字面量集合比对 26/26 相同，属方言写法差异，不计差异）。
- DM 脚本中**没有残留 MySQL 方言**：无 `ENGINE=`、无 `CHARSET`、无内联 `COMMENT`、无建表内 `KEY`、无 `AUTO_INCREMENT`、无 `UNSIGNED`（grep 命中的都是文件头注释里"不要这么写"的说明文字）。

另外两条**不是两版不一致、但值得单独立项**的风险（§4、§5）：

| 编号 | 级别 | 问题 |
|---|---|---|
| R1 | 严重（对中文列） | DM 侧 `VARCHAR(n)` 沿用 MySQL 的**字符数**，未按项目契约 ×3；`LENGTH_IN_CHAR=0` 下容量只有 1/3。最紧的一列是 `job_home_content.body`：MySQL 容 2000 字符，DM 只容 **666 个汉字** |
| R2 | 一般 | 033、034 的种子是裸 `INSERT ... VALUES`，与 `tools/db-init/DbSeedIdempotentTest` 立下的「种子必须 `INSERT ... SELECT ... WHERE NOT EXISTS`」规则冲突；重跑 init 会撞唯一键。两版写法一致，故不是方言差异 |

---

## 2. 逐表对照表

> 「一致」表示该表上述 8 个核对项（表名列名/类型/可空与默认/唯一键与主键/索引/注释/种子/长度）全部核对通过。

| 脚本 | 表 | 差异项 | MySQL 写法 | DM 写法 | 风险等级 | 建议改法 |
|---|---|---|---|---|---|---|
| 033 | `job_home_pref` | — 一致（16 列 / 1 唯一键 / 0 索引 / 注释 16-16） | — | — | — | — |
| 033 | `job_home_saved_search` | — 一致（17 列 / 2 唯一键 / 1 索引 / 注释 17-17） | `params_json TEXT NOT NULL` | `params_json CLOB NOT NULL`（等价映射） | — | — |
| 033 | `job_home_content` | 长度风险（见 R1） | `title VARCHAR(200)`、`body VARCHAR(2000)` | `title VARCHAR(200)`、`body VARCHAR(2000)`（字符数未 ×3 → 汉字容量 66 / 666） | 严重 | 按项目契约改 `VARCHAR(600)` / `VARCHAR(6000)`；**须与 028/030 一并统一**，见 §4.3 |
| 033 | 种子（公告 HC-20261120-001） | 非幂等（见 R2）；字段值一致 | 裸 `INSERT ... VALUES`（7 个字面量） | 裸 `INSERT ... VALUES`（7 个字面量，逐字相同） | 一般 | 改 `INSERT ... SELECT ... WHERE NOT EXISTS`（两版同步） |
| 034 | `job_notify_pref` | — 一致（18 列 / 1 唯一键 / 0 索引 / 注释 18-18） | — | — | — | — |
| 034 | `job_notify_message`（新增 4 列） | — 一致 | `need_ack CHAR(1) DEFAULT '0' NOT NULL`、`ack_flag CHAR(1) DEFAULT '0' NOT NULL`、`ack_by VARCHAR(64)`、`ack_time TIMESTAMP NULL`，各带内联 COMMENT | 同左四列，逐列 `ALTER ... ADD COLUMN` + `COMMENT ON COLUMN`，注释文字逐字相同 | — | — |
| 034 | `job_sys_user`（新增 2 列） | — 一致 | `mobile VARCHAR(32)`、`email VARCHAR(128)`，可空、不建索引，注释同 | 同左，两列分两条 `ALTER`（DM8 不支持逗号多列） | — | — |
| 034 | `idx_job_notify_message_ack` | — 一致 | `(receiver, need_ack, ack_flag)` | 同左，独立 `CREATE INDEX` | — | — |
| 034 | 种子（2 条里程碑规则） | 非幂等（见 R2）；字段值一致 | 一条多行 `INSERT`（26 个字面量） | 拆成两条 `INSERT`（合计 26 个字面量，逐字相同） | 一般 | 改 `WHERE NOT EXISTS`（两版同步） |
| 035 | `research_tag_bind` | — 一致（14 列 / 1 唯一键 / 2 索引 / 注释 14-14） | — | — | — | — |
| 035 | `research_topic_dataset` | — 一致（14 列 / 1 唯一键 / 1 索引 / 注释 14-14） | — | — | — | — |
| 035 | 老表迁移 `research_topic_tag_rel → research_tag_bind` | — 一致，且**两版都幂等** | `INSERT ... SELECT ... WHERE NOT EXISTS (...)` | 同左（逐字相同，含注释里"不用 INSERT IGNORE / ON DUPLICATE KEY，DM8 报 -2007"的理由） | — | — |
| 036 | `job_etl_task_ctrl` | — 一致（19 列 / 1 唯一键 / 1 索引 / 注释 19-19） | — | — | — | — |
| 036 | `job_etl_task_ctrl.paused` | 注释被截短 | `'是否暂停：1 暂停（当前批次不执行、不算失败）/ 0 正常；与 enabled 语义不同，见文件头'` | `'是否暂停：1 暂停（当前批次不执行、不算失败）/ 0 正常；与 enabled 语义不同'`（丢了"见文件头"） | 一般 | 补回"见文件头" |
| 036 | `job_etl_task_ctrl.pause_by` | 注释被截短 | `'暂停操作人登录名；与 pause_time 一起构成悬停提示「暂停于 11-20 14:03，操作人 admin」'` | `'暂停操作人登录名；与 pause_time 一起构成悬停提示'`（丢了示例） | 一般 | 补回示例；DM 侧没有别的字段文档，注释被截短就是文档丢失 |
| 036 | `research_project_step.plan_date`（新增列） | — 一致 | `DATE NULL` + 内联 COMMENT | `DATE NULL` + `COMMENT ON COLUMN`，文字逐字相同 | — | — |
| 036 | `idx_research_project_step_plan` | — 一致 | `(plan_date)` | 同左 | — | — |

**没有差异的表**：`job_home_pref`、`job_home_saved_search`、`job_notify_pref`、`research_tag_bind`、`research_topic_dataset`、`job_etl_task_ctrl`（结构部分）——共 6 张，均已逐项查过。

---

## 3. 差异明细（可直接照着改的）

### D1（一般）036 `paused` 注释丢了一句
```
MySQL: 是否暂停：1 暂停（当前批次不执行、不算失败）/ 0 正常；与 enabled 语义不同，见文件头
DM   : 是否暂停：1 暂停（当前批次不执行、不算失败）/ 0 正常；与 enabled 语义不同
```
建议：DM 侧补回 `，见文件头`。理由不是"文字要一致"，而是 DM 里 `-- 行注释不进系统视图`（033 文件头自己写了这条），现场查字段含义只认 `ALL_COL_COMMENTS` —— 注释被截短就是**文档真的丢了**，恰好丢的还是"两者语义不同"这条最容易搞混的提示。

### D2（一般）036 `pause_by` 注释丢了示例
```
MySQL: 暂停操作人登录名；与 pause_time 一起构成悬停提示「暂停于 11-20 14:03，操作人 admin」
DM   : 暂停操作人登录名；与 pause_time 一起构成悬停提示
```

### D3（无差异，仅记录口径）034 的多行 VALUES 拆分
MySQL 用一条 `INSERT ... VALUES (...),(...)` 写两条规则；DM 拆成两条单行 `INSERT`。**这不是缺陷**——DM8 虽然支持多行 VALUES，但拆开没有代价（两条都在同一脚本、同一事务外顺序执行），且避免了方言差异。字面量集合比对：26 / 26 完全相同，含 `channel_codes='SITE'`、`receivers='@owner,@members'`、`dedup_minutes=1440`、`level`（DUE=WARN / OVERDUE=URGENT）、`sort_no`（50 / 60）。

---

## 4. 【重点】R1：VARCHAR 长度没有 ×3

### 4.1 事实

项目自己的契约写得非常明确：

- `docs/事实层与DQ列契约.md:62`：**「DM 侧长度一律是 MySQL 侧的 3 倍，因 `LENGTH_IN_CHAR=0`（按字节计）」**
- `deploy/sql/dm/004_p1_dims.sql:5`：**「中文列一律 VARCHAR(目标字符数 × 3)：LENGTH_IN_CHAR=0，VARCHAR(128) 仅存 42 汉字」**
- `docs/开发任务清单.md:27`：B 院实测 `LENGTH_IN_CHAR=0 / UNICODE_FLAG=1 / COMPATIBLE_MODE=4`，与 DDL 按"字符×3"声明的假设一致
- `docs/重症科研数据库工程方案.md:2187`：`LENGTH_IN_CHAR` 目标值 1、**实际 0**，标注「❌ 已实际发生」
- 同文件 2214 行：`CHAR(1)` 在 DM 上存不下 1 个汉字（`-6169`）

而 033 / 034 / 035 / 036 的 DM 版**全部沿用 MySQL 的字符数**，一个都没 ×3。

### 4.2 本批次受影响的列（只有中文列才有风险）

| 表.列 | MySQL | DM | DM 实际容量（`LENGTH_IN_CHAR=0`，UTF-8 汉字 3 字节） | 实际会不会炸 |
|---|---|---|---|---|
| `job_home_content.body` | VARCHAR(2000) | VARCHAR(2000) | **666 个汉字** | **会**。公告正文写 700 字在 MySQL 正常、在 DM 报截断错 |
| `job_home_content.title` | VARCHAR(200) | VARCHAR(200) | 66 个汉字 | **可能**。标题 67–200 字之间 MySQL 收、DM 拒 |
| `job_home_saved_search.search_name` | VARCHAR(128) | VARCHAR(128) | 42 个汉字 | **可能**。用户命名，长的如「SOFA≥8 且 LOS>7 天且仅男性非计划入院」约 24 字，还有余量 |
| `job_etl_task_ctrl.task_name` | VARCHAR(128) | VARCHAR(128) | 42 个汉字 | 不太会。通道中文名都很短 |
| `job_etl_task_ctrl.remark` | VARCHAR(500) | VARCHAR(500) | 166 个汉字 | 不太会。暂停原因是短句 |
| `job_home_pref.pinned_projects / hidden_cards / focus_topics` | VARCHAR(1000/500/1000) | 同 | ASCII 编码串 | 不会 |
| `research_tag_bind.obj_type/obj_code/tag_code`、`research_topic_dataset.topic_code/dataset_code` | VARCHAR(16/64) | 同 | ASCII `T-…` / `PRJ-…` / `DS-…` | 不会 |
| 所有 `del_flag/enabled/is_default` `CHAR(1)` | CHAR(1) | CHAR(1) | 只存 `'0'/'1'`（ASCII） | 不会（**注意**：若哪天有人往这些列写汉字，DM 直接 `-6169`，MySQL 会静默截断——这是既有 schema 的共性，不是本批引入） |

**为什么这条重要**：后端对 `title` / `body` **没有任何长度校验**（`HomeService.saveContent` 只查非空与 `<`），所以应用层不会替 DM 挡住 100 字标题或 700 字正文。现场表现会是"MySQL 院用得好好的，DM 院一贴长公告就报错/截断"，而且报错信息是底层截断码，不像业务错误。

### 4.3 但改之前必须先定一件事（这条比改法本身重要）

**这类列在已上线的 028 / 030 里也是 1:1，没有 ×3**：

| 已上线脚本 | 列 | MySQL | DM |
|---|---|---|---|
| 028 | `research_topic.topic_name` | VARCHAR(128) | VARCHAR(128)（42 汉字） |
| 028 | `research_topic.topic_desc` | VARCHAR(1000) | VARCHAR(1000) |
| 028 | `research_topic_tag.tag_name` | VARCHAR(64) | VARCHAR(64)（21 汉字） |
| 030 | `job_notify_rule.rule_name / title_template / content_template / remark` | 128 / 200 / 2000 / 500 | 同（未 ×3） |

也就是说，项目里存在**两套并存的口径**：

- 临床数据层（004/005/006/007–009）：严格 ×3（例：`item_name` MySQL `VARCHAR(128)` ↔ DM `VARCHAR(384)`）
- 研究侧（028/030/033/035/036）：**1:1**

所以 R1 不是"033 写错了"，而是**研究侧整套脚本与《事实层与DQ列契约》第 62 行那条"一律 ×3"的契约不一致**。要改就三选一，需要 team-lead 拍板：

1. **按契约改，且整族一起改**（033/035/036 + 已上线的 028/030 + 后续 038）：一次性对齐，但已上线脚本要出增量 `ALTER`（改列宽在 DM 上是 `ALTER TABLE ... MODIFY`，比加列风险高，需要单独脚本 + 回归）；
2. **按契约只改 033/034/035/036**：新库按 ×3，老库 1:1，**同一列族两套宽度**——不推荐，比现状更难解释；
3. **承认现状，把契约改成"研究侧 1:1，且长文本列不用 VARCHAR 承载"**：最小代价，但要显式记录"DM 院公告正文上限 666 汉字"这条现场约束，并且最好把 `body` / `content_template` 这类真会写长的列改成 `CLOB`（与 `params_json TEXT → CLOB` 同一做法，就没有长度上限了）。

我的建议是 **3 的变体**：`job_home_content.body` 改 `CLOB`、`title` 保持 200（66 汉字对标题够用）、`search_name/remark/task_name` 不动。理由：这三列的实际取值远小于 42 汉字，为它们涨宽度只是让 schema 和 028/030 分叉；而 `body` 是唯一"用户会真的写很长"的列，用 CLOB 一次性解决，且**不需要动已上线脚本**。

---

## 5. R2：033 / 034 的种子不是幂等写法（两版一致）

`tools/db-init/DbSeedIdempotentTest` 的规则写得很清楚：**「种子数据 INSERT 必须幂等」，判据是"不得出现裸 `INSERT ... VALUES`"**，并已在 013 上落地（改成 `INSERT ... SELECT ... WHERE NOT EXISTS`）。

033 和 034 的新种子都是裸 `INSERT ... VALUES`：

| 脚本 | 种子 | 唯一键 | 重跑后果 |
|---|---|---|---|
| 033 | `HC-20261120-001` 一条公告 | `uq_job_home_content_code` | 撞唯一键，整轮 init `rc=1` |
| 034 | `RULE-MILESTONE-DUE` / `RULE-MILESTONE-OVERDUE` | `job_notify_rule.rule_code`（030 建的唯一键） | 同上 |

**两版写法完全相同**，所以这不是方言不一致，而是**与自有规则不一致**。而且 028/030 的种子也是裸 INSERT——说明这条规则事实上只在 013 上执行过。要不要补，取决于"现场是否会重跑 init"：如果 DbInit 每次都整轮跑一遍，这就是必踩；如果只在空库跑一次，风险很低。**我倾向于按规则改成 `WHERE NOT EXISTS`（两版同步，成本几乎为零）**，因为 013 那次踩坑的现场症状（219 条语句里 218 条"已存在，跳过"，只剩一条报唯一键冲突）非常难查。

---

## 6. 附加检查（超出脚本范围，但同属"DM 现场会不会炸"）

顺手查了新代码里是否写了 MySQL 专有 SQL —— **没有，全部规避了**：

| 检查项 | 结果 |
|---|---|
| `INSERT ... ON DUPLICATE KEY UPDATE` | 无。`EtlControlService:` 的 UPSERT 显式注释「先复活再插入，而不是 ON DUPLICATE KEY UPDATE」；`HomeService.savePrefs`（215–221 行）、`NotifyPrefService.save`（233–239 行）、`EtlControlService.ensureCtrlRow`（332 行）实测代码都是"先 `UPDATE`，0 行再 `INSERT`" |
| `REPLACE INTO` / `INSERT IGNORE` | 无 |
| `NOW()` / `CURRENT_TIMESTAMP` 在 SQL 里做时间判断 | 无。`HomeService:39`、`NotifyEngine:229` 都是**取服务端 `Timestamp` 显式比较**，注释写明「两种库的时区处理不同」 |
| `LIMIT 1` | 无。`TopicUnionService:459` 注释写明「方言差异（MySQL/DM8），改为全取后在 Java 取首个」 |
| `IFNULL` / `GROUP_CONCAT` / `DATE_FORMAT` / JSON 函数 | 在新代码路径中均无 |

这一项是本次审查里唯一的"完全干净"结论，值得记一笔：批次 2 的代码在方言安全上做得比脚本更严谨。

---

## 7. 未审查范围（明确说明，避免被当成"查过了"）

| 对象 | 状态 |
|---|---|
| `037_pack_extra_figures.sql` | 并行线的脚本，按 team-lead 指示不在本次范围 |
| `038_variable_def.sql` | 工程师仍在写（文件时间 18:05），按指示"写完再加"。**已于 19:20 补做同口径审查，见 §9** |
| 027 / 028 / 030 / 031（已上线） | 不在范围，但 §4.3、§5 因"整族口径"问题引用了它们的实际写法 |
| `job_notify_message` / `job_sys_user` / `research_project_step` 的**既有列** | 不在本批范围（这批只加了 4 / 2 / 1 列，新增列已逐列核对） |
| DM 侧实机执行 | **未执行**（无可用 DM 实例）。本报告所有"DM 会怎样"的判断依据是项目既有实测留档（`LENGTH_IN_CHAR=0`、`-2007`、`-6169`），不是我在 DM 上跑出来的。若院方部署前能拿到一次 DM 试跑窗口，建议优先验：① 033/035/036 建表能否一次通过；② 写一条 700 字中文公告到 `job_home_content.body`（验 R1）；③ 重跑一次 init 看种子是否撞唯一键（验 R2） |

---

## 8. 复核用的可重复命令

```bash
# 结构逐列比对（列名/类型/可空/默认/注释/约束/索引）
python target/qa-work3/cmp_sql.py      # 无输出行 = 该表无差异

# 逐表计数（列数 / 唯一键 / 索引 / 注释覆盖率）
python target/qa-work3/stats.py

# DM 脚本是否残留 MySQL 方言
grep -n "ENGINE=\|CHARSET\|AUTO_INCREMENT\|^\s*KEY " deploy/sql/dm/03[3-6]*.sql
```

三个脚本都只读，不改任何文件。

---

## 9. 复验（19:20 时点）：R1 / R2 / D1 / D2 关闭 + 038 补审

- 触发：工程师 19:01 报「038 已冻结，你那条审查我全部落实了」
- 复验包指纹：`target/app-qa.jar` = `target/app.jar`，31,818,566 B，SHA-256 `ecd87cea34c133b14cec0af05539bef6de4f34e1072e5239ae77b6d53cc2e99d`，`node tools/pack.js --check-jar` → `jar OK: entries=722, bootClasses=469, manifest=JarLauncher`
- 复验手段：`target/qa-work3/cmp38.py`（`cmp_sql.py` 的升级版：VARCHAR 不再要求两版长度相等，改判「DM 是否恰好为 MySQL 的 3 倍」；`TEXT↔CLOB` 单独核对）+ `target/qa-work3/seedcheck.py`（逐脚本统计 `INSERT` / `WHERE NOT EXISTS` / 裸 `VALUES`）
- 范围：`033 / 034 / 035 / 036 / 038` 五对
- **重要限制（同首轮，不因复验而改变）**：我没有可用的 DM 实例，**没有在 DM 上执行过任何一条脚本**。§9 所有涉及 DM 行为的判断，依据是项目既有实测留档（`LENGTH_IN_CHAR=0`、`-2007`、`-6169`）与文本逐列对照，**不是实机结果**。工程师也确认他没在 DM 上跑过。院方部署前仍建议拿一次 DM 试跑窗口。

### 9.1 四条原问题的关闭情况

| 编号 | 首轮结论 | 复验证据 | 状态 |
|---|---|---|---|
| **R1** | DM 侧 VARCHAR 未 ×3，最紧的 `job_home_content.body` 只容 666 汉字 | `cmp38.py` 汇总：**受检 VARCHAR 79 列，`x3(契约)=79 / 1:1=0 / 异常=0`**。分布：033 的 30 列（pref 10 + saved_search 9 + content 11）、034 的 9 列、035 的 16 列（8+8）、036 的 10 列、038 的 14 列。`body` 已改 `MySQL TEXT ↔ DM CLOB`（`033 job_home_content.body  MySQL=TEXT  DM=CLOB`），`saved_search.params_json` 同为 `TEXT ↔ CLOB` | **已关闭** |
| **R2** | 033/034/038 类种子是裸 `INSERT ... VALUES`，重跑 init 撞唯一键 | `seedcheck.py`：`013/028/030/033/034/035` 两方言**每条的 `INSERT` 数 = `WHERE NOT EXISTS` 数**，裸 `VALUES` 命中 **0**；038 无种子。逐脚本：013(1/1)、028(8/8)、030(8/8)、033(1/1)、034(2/2)、035(1/1)，单方言合计 21 条 `INSERT`，两方言 42 条，**全部带 `WHERE NOT EXISTS`** | **已关闭** |
| **D1** | 036 `paused` 注释丢「，见文件头」 | `dm/036_etl_ctrl.sql:42` 与 `mysql/036_etl_ctrl.sql:37` 逐字一致；`cmp38.py` 对 036 的注释差异**已无输出** | **已关闭** |
| **D2** | 036 `pause_by` 注释丢示例「暂停于 11-20 14:03，操作人 admin」 | `dm/036_etl_ctrl.sql:44` 与 `mysql:39` 逐字一致（含示例全文） | **已关闭** |

> 附：首轮 D3（034 多行 `VALUES` 拆成两条 `INSERT`）是方言写法记录，不是缺陷，复验后仍成立。

### 9.2 038 `research_variable_def` 补审结论

**结构同构，无阻断、无「MySQL 有列 DM 没有」。**

| 核对项 | 结果 |
|---|---|
| 列名 / 列序 / 列数 | 两版均 **21 列**，顺序一致（`id … status`） |
| 类型映射 | `BIGINT AUTO_INCREMENT` ↔ `BIGINT IDENTITY(1,1)`；`TIMESTAMP` ↔ `TIMESTAMP`；`CHAR(1)` ↔ `CHAR(1)`；14 个 `VARCHAR` 全部 ×3（见下）；无 `TEXT` 列（本表没有大文本） |
| 可空性 / 默认值 | 一致：`var_code / display_name / module` NOT NULL；`enabled CHAR(1) DEFAULT '1' NOT NULL`、`del_flag CHAR(1) DEFAULT '0' NOT NULL`；其余可空 |
| 主键 / 唯一键 | `PRIMARY KEY (id)`；**约束名显式且两版相同**：`CONSTRAINT uq_research_variable_def_mc UNIQUE (module, var_code)` |
| 索引 | `idx_research_variable_def_state (enabled, module, sort_no)`，**列序一致**；DM 为独立 `CREATE INDEX` |
| 列注释 | 两版各 21 条、覆盖率 100%，`COMMENT ON TABLE` 齐全；**但有 4 处文字被截短**（见 9.3） |
| 种子 | **无种子**（038 一条 `INSERT` 都没有），R2 不涉及 |
| 方言残留 | 无 `ENGINE=` / `CHARSET` / 内联 `COMMENT` / 建表内 `KEY` / `AUTO_INCREMENT` / `UNSIGNED` |
| 真实库落地 | `zing_ccr_db_prod.research_variable_def` 已存在，`information_schema` 查到 **21 列**，类型 `varchar(64/128/32/8/500/16)`、`char(1)`、`int(11)`、`timestamp`、`bigint(20)`，列注释非空 —— 与 MySQL 版脚本一致 |

**14 列 ×3 明细**：`var_code 64→192`、`display_name 128→384`、`module 32→96`、`fact_table 64→192`、`value_column 64→192`、`unit 32→96`、`group_name 64→192`、`io_type 8→24`、`remark 500→1500`、`tenant_id 32→96`、`del_by / create_by / update_by 32→96`、`status 16→48`。

DM 版文件头第 5–9 行已写明「DM 侧按字节计，故一律 3 倍；两版列宽看起来不同，实际字符容量相同，**不是不一致**，改动时须成对改」，并引用了 `docs/事实层与DQ列契约.md §62` 与 `dm/004_p1_dims.sql` —— 与工程师给的口径一致，**这条按契约要求记，不作为不一致**。

### 9.3 新发现（本轮）

| 编号 | 级别 | 位置 | 问题 | 建议 |
|---|---|---|---|---|
| **N1** | 一般 | `deploy/sql/dm/038_variable_def.sql:47/48/52/53` | 4 条 `COMMENT ON COLUMN` 比 MySQL 版短，与首轮 D1/D2 **同型**（DM 里 `-- 行注释` 不进系统视图，注释被截短就是文档真的丢了）：<br>① `value_column` 丢「；事实表里统一叫 item_value」<br>② `unit` 丢「；同一指标出现两种单位时在这里定稿」<br>③ `sort_no` 丢「。分组内排序也用它」<br>④ `remark` 丢示例「，如「源库单位 ×10^9/L，统一折成 10^9/L」」 | 四条逐字补回。丢的两类信息恰好是最容易被误用的：`value_column` 到底能填什么、`unit` 该在哪定稿 |
| **N2** | 一般（文档） | `deploy/README.md:556` | 附录建议 `ALTER TABLE ... job_notify_message MODIFY (content VARCHAR(6000));  -- MySQL 2000`，但 **`dm/030_notify.sql:23` 里该列已经是 `CLOB`**（无长度上限）。照附录执行会把 CLOB **收窄**成 VARCHAR(6000)，且让现场库与 030 脚本定义分叉 | 删掉附录里 `job_notify_message.content` 这一行；同一段里 `job_notify_rule.content_template`（DM 仍 `VARCHAR(2000)`＝666 汉字）**该行保留**，那条是真需要的 |
| **N3** | 一般（口径报备，不需改脚本） | `deploy/sql/dm/` 已上线族 vs 本批族 | `tenant_id` 在 **027 / 028 / 030 / 031 的 DM 版是 `VARCHAR(32)`（1:1）**，在 **033 / 035 / 036 / 038 的 DM 版是 `VARCHAR(96)`（×3）**。同一列名在两族脚本里宽度不同 | 不是 033 写错，是 R1「研究侧整族口径」的延伸。`tenant_id` 实际存 ASCII 租户码，32 字节够用，**建议不改已上线脚本**，只在文档里记明「已上线族 1:1、本批族 ×3」的边界 |

**一处更正（我先前的说法有误，在此改正）**：我此前把 `job_notify_message.content` 记成「DM 侧 1:1，只容 666 汉字」。核对 `dm/030_notify.sql:23` 后确认 **DM 侧是 `CLOB`，没有长度上限**；真正受 666 汉字限制的是 `job_notify_rule.content_template`（DM `VARCHAR(2000)`）与首轮已修的 `job_home_content.body`。这条记错不影响 R1 的结论，但会影响现场判断该不该动 `content`，所以单独更正。

### 9.4 应用层实测（在 2015 实例上用最新包跑的，不是推断）

包：`ecd87cea…`（含 038）。数据前缀 `QA5-`，已软删清理。

| 用例 | 请求 | 实测结果 |
|---|---|---|
| 700 字公告（R1 的原始触发场景） | `POST /api/home/content` `{"contentType":"ANNOUNCE","title":"QA5-700字公告","body":"科"×700}` | **HTTP 200，`{"ok":true,"contentCode":"HC-20261120-013"}`**；库内 `CHAR_LENGTH(body)=700`、`OCTET_LENGTH(body)=2100` —— 700 个汉字完整落库，未被截断 |
| 标题边界 100 字（正对照） | `title` = `QA5-` + 96 个汉字 = 100 字 | **200，`ok:true`，`HC-20261120-014`** —— 上限是「≤100」，不是「<100」 |
| 标题 101 字（负向） | `title` = `QA5-` + 97 个汉字 = 101 字 | **`{"ok":false,"message":"标题最多 100 字，当前 101 字"}`** —— 与工程师给的文案逐字一致，含实际字数 |
| 通道部分更新不覆写 | 先造一条自有通道 `QA5-CH-PATCH`（`channel_type=EMAIL / provider=SMTP / timeout_ms=10000 / dry_run=1 / enabled=0` + 模板 + 掩码凭证），再 `PUT /api/notify/channels/QA5-CH-PATCH` 只带 `{"channelName":…,"endpoint":"qa5-new@example.com"}` | **只 `endpoint` 变了**；`channel_type=EMAIL`、`provider=SMTP`、`timeout_ms=10000`、`dry_run=1`、`enabled=0`、`body_template`、`credential=qa****9f2a` **全部保留** —— "缺字段保留原值"落实到位 |

**清理确认**：`QA5-CH-PATCH` → `del_flag=1`；`HC-20261120-013` / `HC-20261120-014` → `del_flag=1`。未触碰 `T2-` 前缀与他人数据，未改种子数据。

### 9.5 复验后仍存的三条（都不是阻断）

1. **N1** 038 的 4 处注释截短（一般，改法明确，5 分钟）。
2. **N2** README 附录里 `job_notify_message.content` 那一行会把 CLOB 收窄（一般，删一行即可）。
3. **N3** `tenant_id` 跨族宽度口径不统一（一般，报备，建议不改已上线脚本）。

**未在本轮覆盖**：`037_pack_extra_figures.sql`（并行线、不在范围）；批次 2 全量用例在含批次 3 改动的新包上未重跑（只做了 O1/O2/O3 定向复验与本节 9.4 四条）。

### 9.6 复验用的可重复命令

```bash
# 五对脚本结构比对（VARCHAR 按 3 倍判；输出「VARCHAR 列统计」「结构性问题合计」）
python target/qa-work3/cmp38.py

# 种子幂等写法（两方言逐脚本：INSERT 数 / WHERE NOT EXISTS 数 / 裸 VALUES 数）
python target/qa-work3/seedcheck.py

# 包完整性
node tools/pack.js --check-jar
```
