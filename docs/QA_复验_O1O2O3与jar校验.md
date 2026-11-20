# QA 复验报告：jar 完整性校验 + O1/O2/O3 修复

- 复验人：QA 工程师 严过关
- 时间：2026-11-20 18:44 — 18:52
- 被测包：`target/app-qa.jar`（复制自 `target/app.jar` 18:34，31,815,669 B）
  - SHA-256：`ef3a4b5fe82a4124e08e05c7dd69c12be7a4c4c894b84d1128f3291f014409fe`
  - 独立复核：`Main-Class: org.springframework.boot.loader.launch.JarLauncher`、`Spring-Boot-Version: 3.3.5`、`BOOT-INF/` 条目 598 个（**不是瘦包**）
- 实例：`java -jar target/app-qa.jar --server.port=2015`，PID 38224，日志 `target/qa-b3.log`；**只用 2015，未连接 2005（工程师 PID 34768）**
- 测试数据前缀 `QA4-`，已清理（§6）

## 结论：4 项全部通过；复验中撞出 1 条新的同类缺口（O4，一般）

| 编号 | 项目 | 结果 |
|---|---|---|
| 1 | 成品 jar 完整性校验 | 通过 |
| 2 | O1 数据集删除级联 `research_dataset_acl` | 通过 |
| 3 | O2 课题删除级联 `research_project_step` + 扫描 `EXISTS` 兜底 | 通过（三态全验） |
| 4 | O3 `/api/etl/run` 前端执行中处理 | 通过（截断场景实测） |
| O4 | **新发现**：删课题不级联 `research_project_member` | 一般，待定 |

---

## 1. jar 完整性校验

```
$ node tools/pack.js --check-jar
  D:\work\ResearchDataBase\target\app.jar
  [完成] jar OK: entries=721, bootClasses=468, manifest=JarLauncher
```

我另外用最原始的办法独立复核了一遍（不信任单一工具的输出）：

| 检查 | 结果 |
|---|---|
| 文件大小 | 31,815,669 B（瘦包那次是 1,663,031 B，差 19 倍，一眼可分） |
| `unzip -p ... META-INF/MANIFEST.MF` 的 `Main-Class` | `org.springframework.boot.loader.launch.JarLauncher` ✓ |
| `BOOT-INF/` 条目数 | 598（`pack.js` 的判据是 `BOOT-INF/classes/com/ccr/` > 300，实际 `bootClasses=468`）✓ |

**这条对我最有用**：我上次是 `cp` 完才发现拿到的是 1.66MB 瘦包，只能等打包跑完重来。现在 `pack.js` 在收包前强制 `verifyJar()` 且失败即 `exit(1)`，我这边的 `cp` 前置动作也就有了保障。

## 2. O1 数据集删除级联 ACL

```
POST /api/datasets/DS-20261120-007/acl {"granteeType":"USER","grantee":"qa4.viewer","accessLevel":"READ"}
  → {"ok":true,"message":"已授权 qa4.viewer 为 READ"}
  库内：DS-20261120-007 | qa4.viewer | READ | del_flag=0

DELETE /api/datasets/DS-20261120-007
  → {"datasetCode":"DS-20261120-007","droppedTable":"research_ds_ds20261120007_20261120184521"}

库内：DS-20261120-007 | qa4.viewer | READ | del_flag=1 | del_time=2026-11-20 18:45:44
```
修复前同一操作后 `del_flag` 仍是 `0`（见《QA_批次2验证报告》§3 O1），现在随删除同一时刻置 1，且 `del_time` 与删除动作同秒。**通过。**

## 3. O2 课题删除级联步骤 + 扫描兜底（三态）

按工程师给的复验口径逐条跑：

**① 正对照（课题在）**
```
POST /api/projects/PRJ-20261120-012/steps/pico/plan   {"planDate":"2026-11-19"}
POST /api/projects/PRJ-20261120-012/steps/cohort/plan {"planDate":"2026-11-21"}
POST /api/projects/steps/milestone-scan
  → {"overdue":1,"due":1,"emitted":2}
  通知 id=50 URGENT SITE biz_code=PRJ-20261120-012:pico
  通知 id=51 WARN   SITE biz_code=PRJ-20261120-012:cohort
  通知表 23 → 25
```

**② 删课题后**
```
DELETE /api/projects/PRJ-20261120-012 → {"deleted":1}
research_project_step：cohort/pico 两行 del_flag=1，del_time=2026-11-20 18:46:26   ← O2 修复点
POST /api/projects/steps/milestone-scan → {"overdue":0,"due":0,"emitted":0}
通知表仍 25（无新增）
```

**③ 孤儿行兜底（绕过删除逻辑，直接复活步骤行）**
```
UPDATE research_project_step SET del_flag='0' WHERE project_code='PRJ-20261120-012'   -- 2 行
（此时课题已软删，步骤行 plan_date 仍是 19/21 号、done_time 为空）
POST /api/projects/steps/milestone-scan → {"overdue":0,"due":0,"emitted":0}
通知表仍 25；biz_code LIKE 'PRJ-20261120-012%' 仍只有正对照那 2 条
```
**三态全部符合预期。** 第③条是关键：`EXISTS (SELECT 1 FROM research_project p WHERE p.project_code = s.project_code AND p.del_flag='0')` 真的挡住了孤儿行，而不是靠"删除时顺手清干净"这一条侥幸。

## 4. O3 `/api/etl/run` 执行中处理（截断场景）

前端改动静态核对（`static/app/etl.html`）：
- `btn.disabled = true` + 文案 `执行中…（N 个任务，可能需数分钟）`（521–524 行）
- 常驻提示 `已在后台执行，请勿关闭本页。一轮可能持续数分钟，…`（527 行）
- 出错分支先读 `manualRunning`：true → "仍在后台执行中（manualRunning=true）。稍后点「刷新」看结果，不要重复点击。"；false 才报失败（558 / 564 行）
- 判据来源是 `GET /api/etl/tasks` 的 `manualRunning`（`EtlService:61` → `scheduler.isManualRunning()`）

后端三段实测：

| 时刻 | 动作 | `manualRunning` |
|---|---|---|
| 空闲 | `GET /api/etl/tasks` | `false` |
| 制造工作量 | `POST /api/etl/tasks/117035/reset` → `{"reset":1}` | — |
| 故意截断 | `curl -m 5 -X POST /api/etl/run` → **exit 28，无响应体** | 立刻查 → **`true`** |
| 约 18s 后 | 轮询 `GET /api/etl/tasks` | `false`，且 `117035` 已 `success`（attempt_count +1） |

也就是说"客户端超时但服务端仍在跑"这个真实场景，前端能拿到 `true` 并给出"仍在后台执行中 / 不要重复点击"的提示，而不是报失败让运维再点一次。**通过**（浏览器 UI 未做真机点击，只做了接口态 + 代码路径核对，如实标注）。

## 5. 复验中撞到的两件事

### 5.1 正对照第一次跑出 `emitted=0`（不是回归，是夹具差异）
第一次扫描返回 `{"overdue":1,"due":1,"emitted":0}`，我没当成功也没当回归，先查日志：

```
INFO NotifyEngine: 通知 @owner 未解析出负责人: projectCode=PRJ-20261120-012
```

原因：里程碑规则的收件人是 `@owner,@members`，而我新建的课题既无 owner 也无成员 → 收件人解析为空 → 一条都不发（`emit` 返回 false）。补 `POST /api/projects/…/members {"username":"admin","memberRole":"PI"}` 后立刻变成 `emitted:2`。

**这条不算缺陷**（接口的 `overdue/due` 与 `emitted` 两个数分得很清楚，能看出"扫到了但没发出去"），但值得记一笔现场含义：**课题没配负责人/成员时，里程碑提醒不会发出，系统只在服务端日志留一行**。若希望现场"配了计划日期就一定能收到提醒"，需要一个兜底收件人（如 `@admins`）——**这是产品口径问题，不是 bug，请 team-lead 判断要不要提**。

### 5.2 【O4，一般，新发现】删课题不级联 `research_project_member`
O2 修的是 `research_project_step`，但同一处 `ProjectService` 只清了两张表：

```
ProjectService.java:1221  UPDATE research_tag_bind   SET del_flag='1' … WHERE obj_type='PROJECT' …   ✓
ProjectService.java:1237  UPDATE research_project_step SET del_flag='1' …                              ✓（本次新增）
（无 research_project_member）
```

实测：删掉 `PRJ-20261120-012` 后
```
research_project_member：PRJ-20261120-012 | admin | PI | del_flag=0   ← 仍活跃
```

**后果**：孤儿成员行。数据集是独立资产、删课题不会连带删数据集（设计如此，`TopicService` 注释里也写了"数据集不该因主题分类错了而消失"），所以**只要该课题曾建过数据集且数据集还在，这条孤儿成员行就仍在给"已删课题的成员"授权 READ/EDIT**（`UserService.datasetAccess` 按 `dataset_code → project_code → member_role` 判定）。这与 O2「孤儿步骤行会被扫描兜底挡住」不同：成员行没有兜底，它是直接生效的授权依据。

**建议**（任选其一，需要产品口径）：
- 要么与 step/tag_bind 一致，删课题时一并软删成员行；
- 要么明确"成员资格随课题软删仍保留"是设计意图，并在 `research_project_member` 的注释里写清（当前注释没有提这件事）。

清理时我已把这条成员行手工置 `del_flag=1`。

## 6. 清理

| 对象 | 处理 | 活跃残留 |
|---|---|---|
| 数据集 `DS-20261120-007`（QA4-O1复验数据集） | `DELETE`（宽表已 DROP） | 0 |
| 其 ACL 行（qa4.viewer READ） | 随数据集删除自动软删（O1 修复生效） | 0 |
| 课题 `PRJ-20261120-012` | `DELETE` + 步骤行 / 成员行按需补软删 | 0 / 0 |
| 账号 `qa4.viewer` | `PUT {"status":"DISABLED"}` | 0 活跃 |

**有意保留**：2 条里程碑通知（`id=50/51`，正对照证据，指向已删课题）。其余基线：`research_topic` 活跃 3、`research_topic_tag` 活跃 5、`job_notify_message` 25 行（原 23 + 本次 2）。

## 7. 复验未覆盖

- O3 的**浏览器真机点击**（按钮置灰、文案、刷新后提示不消失）未做，只核对了接口态 `manualRunning` 与前端代码路径。
- 本次未重跑批次 2 全量用例：本包含批次 3 改动，但复验只针对 O1/O2/O3 与 jar 校验。若批次 3 收口需要全量回归，我另外排一轮。
