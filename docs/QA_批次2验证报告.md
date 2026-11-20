# QA 批次 2 验证报告

- 验证人：QA 工程师 严过关
- 验证时间：2026-11-20 18:10 — 18:35
- 被测对象：`target/app-qa.jar`（= `target/app.jar` 批次 2 快照，非批次 3）
  - 大小 31,768,684 B，`Main-Class: org.springframework.boot.loader.launch.JarLauncher`，`Spring-Boot-Version: 3.3.5`，`Implementation-Version: 1.4.0`
  - SHA-256：`7a99d0d6b185926838fc71f930872fb2820f97a70035b11e95d0be49163bda24`
  - **与《QA_批次1回归报告》所测包为同一二进制**（哈希一致），故批次 1 的 T1–T7 结论对该包继续有效
- 隔离实例：`java -jar target/app-qa.jar --server.port=2015`，日志 `target/qa-b2.log` / `target/qa-b2b.log`
  - 首启 PID 19764（18:10:40 启动自检通过）；为验证「暂停态重启后仍在」中途重启一次，PID 19764 → **38740**（18:20 启动自检通过）
  - **全程只用 2015，未连接 2005**
- 数据库：`<内网测试库>:23306 / zing_ccr_db_prod`（只读复核用 `tools/db-run/DbRun`）
- 测试数据前缀：`QA3-`；未触碰 `T2-`、未触碰种子数据

---

## 1. 结论

**批次 2 通过（Functional Pass），附带 2 条一般级、1 条建议级观察项，无阻断。**

- B 组功能 5–9：**全部通过**，含「ETL 暂停态重启后仍在」这一条只有重启才能证明的项。
- C 组两个证据缺口：**全部取到现场输出**，两条都是实测 API 返回，不是代码推断。
  - 缺口 6（数据集无权限分支）：两个账号各一次返回，`accessible:false` 时 `rowCount/columnCount/lastBuildTime` 全部为 `null`，不是"灰掉"而是"不下发"。
  - 缺口 7（联合分析部分列）：**`partialColumns` 已取到非空输出**。但必须说明——正常构建路径产不出异构列集，本次是用「自有快照表模拟旧版本快照」造出来的（见 §4.3 卡点说明），这部分结论请按"分支可达、正常路径不可达"理解。
- D 组核对 12–13：**全部通过**（43 张关键表一张不缺；`/api/home/prefs` 正常 `degraded:false`）。
- A 组回归（D1 两种入参 + 标题校验）：**通过**，在本包上重跑一次确认未回退。

### 1.1 缺陷与观察项

| 编号 | 级别 | 问题 | 影响 |
|---|---|---|---|
| O1 | 一般 | 删除数据集时**不清理 `research_dataset_acl`**，同一处代码却级联清理了 `research_tag_bind` 与 `research_topic_dataset` | 已软删的数据集仍留着 `del_flag='0'` 的授权行；目前无害（dataset_code 不复用），但属"授权记录与实际资产不一致"的证据链瑕疵 |
| O2 | 一般 | 删除课题时**不级联 `research_project_step`**，而同一逻辑级联了 `research_tag_bind` | 已删课题留下孤儿步骤行（`del_flag='0'`）。因 `plan_date` 已被清空，不会误发里程碑提醒，但在"步骤进度"类统计里存在无主行 |
| O3 | 建议 | `POST /api/etl/run` 同步执行，实测一轮 >30s（curl `-m 30` 截断无响应体） | 前端无进度反馈会长时间转圈；并发点击只回 `已有手动执行在进行中`，建议按钮置 loading 或改异步+轮询 |

> O1、O2 都是本次清理阶段实测撞出来的（不是读代码猜的），复现步骤见 §3.1 / §3.2。

---

## 2. 用例表

### A. 批次 1 回归（同包复核）

| 编号 | 用例 | 预期 | 实际输出 | 结论 |
|---|---|---|---|---|
| A1 | `POST /api/home/content` 不传 `targetRoles` | 200 且 `ok:true` | `{"ok":true,"message":"已保存运营内容：HC-20261120-011","contentCode":"HC-20261120-011"}` | 通过 |
| A2 | 同上 `"targetRoles":[]` | 200 且 `ok:true` | `{"ok":true,"message":"已保存运营内容：HC-20261120-012","contentCode":"HC-20261120-012"}` | 通过 |
| A3 | 标题 `<script>alert(1)</script>` | `ok:false` 且文案含"标题只支持纯文本" | `{"ok":false,"message":"标题只支持纯文本，不要填 HTML 标签"}` | 通过 |
| A4 | T1–T7 冒烟 | 与批次 1 回归一致 | 本轮未重跑：本包 SHA-256 与《QA_批次1回归报告》完全一致（`7a99d0d6…`），该报告结论直接适用 | 通过（引用同包结论） |

### B. 批次 2 功能

| 编号 | 用例 | 预期 | 实际输出 | 结论 |
|---|---|---|---|---|
| B5-1 | 同一标签绑 TOPIC | `ok:true`、`revived:false` | `{"ok":true,"message":"已打标","revived":false,"objType":"TOPIC","objCode":"T-20261120-002"}` | 通过 |
| B5-2 | 同一标签绑 PROJECT | 同上 | `{"ok":true,"message":"已打标","revived":false,"objType":"PROJECT","objCode":"PRJ-20261120-010"}` | 通过 |
| B5-3 | 同一标签绑 DATASET | 同上 | `{"ok":true,"message":"已打标","revived":false,"objType":"DATASET","objCode":"DS-20261120-004"}` | 通过 |
| B5-4 | `/api/tags/usage` 三类各 1 | `byType` 三键各 1、`total=3` | `{"tagCode":"TAG-20261120-001","degraded":false,"total":3,"byType":{"TOPIC":1,"PROJECT":1,"DATASET":1}}` | 通过 |
| B5-5 | 非法 `objType` | 明确报错、不静默 | `{"ok":false,"message":"对象类型不合法，允许：TOPIC / PROJECT / DATASET"}` | 通过 |
| B5-6 | 解绑后重绑 | `revived:true` 且计数不翻倍 | 解绑 `{"ok":true,"message":"已移除标签","removed":1}`；重绑 `{"ok":true,"message":"已恢复标签","revived":true,…}`；usage 仍 `total:3 / TOPIC 1 PROJECT 1 DATASET 1` | 通过 |
| B6-1 | 暂停通道 | `paused='1'` 落库 | `POST /api/etl/pause` → `{"ok":true,"message":"已暂停任务 etl_derived_fluid（本批 0 条置为 paused）","pausedRows":0}`（该批当时已 success，故 0 条） | 通过 |
| B6-2 | 重置当日批次为 ready | `reset:1` | `{"id":117035,"reset":1}`；库内 `run_status=ready, attempt_count=0` | 通过 |
| B6-3 | `POST /api/etl/run` → 该批 `paused` | 被领到但不执行、置 paused | `{"skipped":false,"enqueued":0,"claimed":1,"succeeded":0,"failed":0,…}`；库内 `run_status=paused`，`last_error`=「通道已暂停…恢复后重新置 ready」 | 通过 |
| B6-4 | **重启 2015 后暂停态仍在** | `GET /api/etl/control` 仍 `paused=1` | 重启（PID 19764→38740）后重新登录，控制页：`etl_derived_fluid enabled=1 paused=1 pauseBy=admin pauseTime=2026-11-20 18:16 remark=QA3 验证批次2 暂停` | 通过 |
| B6-5 | 恢复后回 ready | `paused=0`，任务行回 `ready` 且租约清空 | `{"ok":true,"message":"已恢复任务 etl_derived_fluid（1 条回到 ready）","resumedRows":1}`；库内 `ready / lease_owner=null`；控制页 `paused=0`、`pauseBy=null` | 通过 |
| B7-1 | 停用通道 | `enabled='0'` 落库 | `{"ok":true,"message":"已停用任务 etl_derived_kdigo（不再登记新批次，历史保留）","enabled":"0"}`；`job_etl_task_ctrl: task_code=etl_derived_kdigo enabled=0 paused=0` | 通过 |
| B7-2 | 再跑一轮 → 该任务不增行 | `job_etl_task` 行数不变 | `etl_derived_kdigo` 行数 16 → **16**；`POST /api/etl/run` 返回 `{"enqueued":0,"claimed":0,…,"note":"本轮没有可执行的任务…"}` | 通过（见下方注） |
| B7-3 | 停用不影响已在队列的行 | 先重置为 ready 的行仍被领走执行 | 重置 `{"id":117033,"reset":1}` 后跑一轮，该行 `run_status=success, attempt_count=1`（既没有因停用被丢弃，也没有新增行） | 通过 |
| B8-1 | 排期昨天/明天各一步骤 | 各 1 条 | `POST /steps/pico/plan {"planDate":"2026-11-19"}` → `{"planDate":"2026-11-19","planDateCleared":false}`；`cohort` → `2026-11-21` | 通过 |
| B8-2 | 扫一次 → 1 OVERDUE + 1 DUE | `overdue=1, due=1, emitted=2` | `{"degraded":false,"due":1,"overdue":1,"emitted":2,"windowDays":7,"scannedAt":"2026-11-20T18:15:40"}`；`rowsOverdue=[{PRJ-20261120-010,pico,2026-11-19}]`、`rowsDue=[{PRJ-20261120-010,cohort,2026-11-21}]`；通知表 20 → 22 行 | 通过 |
| B8-3 | `bizCode` 为"课题:步骤"粒度 | 同课题两步骤两条、互不吞 | `id=35 URGENT SITE MILESTONE biz_code=PRJ-20261120-010:pico 标题=步骤已逾期：立题三项 SENT`；`id=36 WARN SITE MILESTONE biz_code=PRJ-20261120-010:cohort 标题=步骤即将到期：队列快照 SENT` | 通过 |
| B8-4 | 再扫一次不新增 | `emitted=0`、通知行数不变 | `{"degraded":false,"due":1,"overdue":1,"emitted":0,"scannedAt":"2026-11-20T18:15:49"}`；通知行数仍 22 | 通过 |
| B9-1 | ENTERER `/api/auth/status` | `DATA_ENTRY=true`、`WRITE=false` | `{"roleLabel":"数据录入员","role":"ENTERER","capabilities":{"USER_MANAGE":false,"PROJECT_WRITE":false,"PROJECT_DELETE":false,"DATASET_BUILD":false,"DATASET_DELETE":false,"EXPORT":false,"PACK_CREATE":false,"ETL_RUN":false,"ACL_MANAGE":false,"WRITE":false,"DATA_ENTRY":true}}` | 通过 |
| B9-2 | ENTERER 写接口 | 403 | `POST /api/projects` → 403 `该操作需要科研人员或管理员权限。当前角色：数据录入员`；`POST /api/etl/run` → 403 `该操作限管理员。当前角色：数据录入员` | 通过 |
| B9-3 | ENTERER 读接口 | 200 | `GET /api/topics` 200（`stats.total=4`）；`GET /api/projects/PRJ-20261120-010` 200；`GET /api/home/prefs` 200 | 通过 |
| B9-4 | 越权留审计 | `ACCESS_DENIED` | `job_audit_log id=200 actor=qa3.enterer actor_role=ENTERER action=ACCESS_DENIED target_type=POST target_code=/api/projects result=DENIED`；`id=202 … target_code=/api/etl/run` | 通过 |
| B9-5 | 角色下拉含"数据录入员" | 有该选项 | `src/main/resources/static/app/admin.html:51 <option value="ENTERER">数据录入员</option>`；`:113-119` 角色能力卡片说明"仅数据录入一项能力…不会显示录入入口" | 通过 |
| B9-6 | 无灰色录入按钮 | 不存在 disabled 的录入按钮 | 全量 grep `录入`：前端仅 `admin.html:51/95/100/113/116/118/119` 与 `js/app.js:258-259`（角色名映射与注释），**没有任何录入按钮/菜单项**，`CCR.NAV` 中亦无录入入口 | 通过 |
| B9-7 | ENTERER 存个人通知偏好 | （未列入要求，实跑观察到） | `PUT /api/notify/prefs` → 200 `{"ok":true,"message":"偏好已保存"}`，审计 `NOTIFY_PREF_SAVE … SUCCESS` | 符合预期（个人偏好属自助项，不属 `WRITE` 能力） |

> B7-2 的注：`job_etl_task` 在 `(task_code, load_batch)` 上有唯一键，`enqueue` 本身幂等，所以"停用后不增行"即使在未停用时也不会增行——这一项按字面验证通过。停用语义的强证据来自另外两处：控制页 `enabled=0` 落库 + 代码路径 `EtlScheduler.enqueueBatch()`（`if (disabled.contains(code)) continue;`）。**若要拿到"停用确实阻止了登记"的强证据，需要删掉当日某通道的任务行再跑一轮，那会破坏 ETL 历史，我没有做。**

### C. 两个证据缺口（实测输出）

| 编号 | 用例 | 预期 | 实际输出 | 结论 |
|---|---|---|---|---|
| C10-1 | 有 ACL 账号查 `/api/topics/{code}/datasets` | `accessible:true` 且有 `rowCount` | 账号 `qa3.acl`（对 DS-004 有 USER/READ）：`{"datasetCode":"DS-20261120-004",…,"rowCount":6623,"columnCount":18,"lastBuildTime":"2026-11-20 18:12:43","accessible":true,"accessLevel":"READ"}` | 通过 |
| C10-2 | 无任何授权账号查同接口 | `accessible:false`、`rowCount=null` | 账号 `qa3.out`（无 ACL、非课题成员、该课题已有 1 名成员）：`{"datasetCode":"DS-20261120-004","relationType":"CORE","datasetName":"QA3-数据集A","buildStatus":"ready","rowCount":null,"columnCount":null,"lastBuildTime":null,"accessible":false,"accessLevel":null}` | 通过 |
| C10-3 | 同主题内的对照组 | 有成员但未配成员名单的课题对登录用户只读 | 同一返回里 `DS-20261120-005`：`"rowCount":6623,…,"accessible":true,"accessLevel":"READ"`（该课题无成员 → 只读放行），与 DS-004 形成同屏对照 | 通过 |
| C10-4 | ADMIN 视角 | `EDIT` | `DS-20261120-004 … "accessible":true,"accessLevel":"EDIT"` | 通过 |
| C11-1 | 联合分析基线（两数据集列集相同） | `partial` 为空 | `common=17`（18 列中 `stay_id_key` 作为合并键被排除）、`partial=[]`、`all=17`、`counts={sumRows:13246, mergedRows:6623, overlapRows:6623}` | 通过 |
| C11-2 | 造异构列集 → `partialColumns` 非空 | `common`=交集、`partial` 标注"只在哪些课题存在" | `common=16`；`partial=[{"name":"sofa_missing","projects":["PRJ-20261120-010"]}]`；`all=17`；`counts={sumRows:13246, mergedRows:6623, overlapRows:6623}`；行对象 18 键 | 通过 |
| C11-3 | `commonOnly:true` 只出公共列 | 行内只剩公共列 | `{"commonOnly":true}` → `common=16`、`partial` 仍回传（供页面提示）、`all=17`、行对象 **17** 键（= `stay_id` + 16 公共列，`sofa_missing` 已被裁掉） | 通过 |
| C11-4 | `mergedRows ≤ sumRows`、`overlapRows = sumRows − mergedRows` | 等式成立 | 见 C11-2：`13246 − 6623 = 6623` ✓ | 通过 |
| C11-5 | 同一 `stay_id` 两课题都出现只算一行 | 合并行数 = 去重后患者数 | 把 A 课题重建成"仅男性"子集（4,027 行）后：`counts={sumRows:10650, mergedRows:6623, overlapRows:4027}`，`10650 − 6623 = 4027` ✓；SQL 独立复核 `a_rows=6623, b_rows=6623, merged(DISTINCT)=6623, 两表 JOIN 命中=6623` | 通过 |

**§4.3 卡点说明（必须看）**：C11-2 的异构列集**不是构建路径产出的**。`DatasetBuilderService.wideSelect()` 的列集是写死的 13 个基础列 + `MetricRegistry` 逐项 + `sofa_missing`，任何一次构建都是 18 列，因此"两个数据集列集不同"在**当前版本的正常使用中不可能出现**。我造法如下（**只动本次 QA 自建的快照表，无源码改动**）：

```sql
-- 模拟"旧版本构建的快照"：早期宽表没有 sofa_missing 这一伴随列
ALTER TABLE zing_ccr_db_prod.research_ds_ds20261120005_20261120181250 DROP COLUMN sofa_missing;
```

之后 `GET /api/topics/{code}/union` 才走到 `alignColumns` 的 partial 分支。**结论：`partialColumns` 分支代码可达且输出符合设计，但正常构建路径不可达；若未来不引入列集演进（如按变量子集裁剪宽表），这条分支在产线上永远不会被触发。**

### D. 顺带核对

| 编号 | 用例 | 预期 | 实际输出 | 结论 |
|---|---|---|---|---|
| D12 | `install.sh` 的 `KEY_TOTAL=43` 与库内表 | 43 张一张不缺 | 解析 `deploy/install.sh` 的 `KEY_TABLES` 得 **43** 项；库内 `zing_ccr_db_prod` 实有 **69** 张表；**清单中 43 张全部存在，缺失 0 张**；`pack_extra_figures`（并行线 037）既不在清单也不在库，符合"不是我们的" | 通过 |
| D13 | `/api/home/prefs` 正常返回 | `degraded:false`、无"请确认脚本已执行" | `{"defaultPage":"dashboard","pinnedProjects":[],"hiddenCards":[],"focusTopics":[],"note":"尚未保存过偏好，当前为默认首页","degraded":false,"cardKeys":["ANNOUNCE","PROMO","MY_PROJECTS","RECOMMEND","KPI","TREND"],"defaultPages":[…14 项]}` | 通过 |

### E. 未验证（按 team-lead 指示不做动态验证）

| 编号 | 用例 | 状态 | 说明 |
|---|---|---|---|
| E1 | 偏好表不可读 → 抑制外发（fail-closed） | 未做动态验证，按**交叉证据**记录 | 工程师已用 `RENAME TABLE job_notify_pref → job_notify_pref_t2bak` 取到现场输出（SITE `SENT` + SMS `SKIPPED:'通知偏好不可读，已抑制外发'`）；我的代码审查与之一致（`NotifyEngine.deliver` 对 `pref.unreadable()` 且非 SITE 渠道落 `SKIPPED`）。改共享表名风险高于收益，不做 |

---

## 3. 缺陷与观察项（复现步骤）

### O1（一般）删除数据集未清理 `research_dataset_acl`

**复现**
1. ADMIN 对 `DS-20261120-004` 授权 `qa3.acl` 为 READ → `{"ok":true,"message":"已授权 qa3.acl 为 READ"}`
2. `DELETE /api/datasets/DS-20261120-004` → `{"datasetCode":"DS-20261120-004","droppedTable":"research_ds_ds20261120004_20261120181240"}`
3. 查库：`SELECT * FROM research_dataset_acl` → `DS-20261120-004 | USER | qa3.acl | READ | del_flag=0`（**授权行仍活跃**）

**代码位置**：`DatasetBuilderService.drop()`（约 770–805 行）级联软删了 `research_tag_bind` 与 `research_topic_dataset`，**未软删 `research_dataset_acl`**（`grep research_dataset_acl DatasetBuilderService.java` 无命中）。

**后果**：授权记录与实际资产不一致。当前无害（`dataset_code` 递增不复用，`datasetAccess` 也只会被现存数据集问到），但属于"删了资产还留着谁能看"的证据链瑕疵；若将来支持按 ACL 批量审计/导出授权清单，会出现指向不存在数据集的幽灵条目。

**建议**：与同处两条级联保持一致，补一句 `UPDATE research_dataset_acl SET del_flag='1' … WHERE dataset_code=? AND del_flag='0'`（同样单独 try，035/024 未执行时不阻断删除）。

### O2（一般）删除课题未级联 `research_project_step`

**复现**
1. 课题 `PRJ-20261120-010` 上排期 `pico`/`cohort`（随后清空 `plan_date`）
2. `DELETE /api/projects/PRJ-20261120-010` → `{"projectCode":"PRJ-20261120-010","deleted":1}`
3. 查库：`SELECT * FROM research_project_step WHERE project_code='PRJ-20261120-010'` → **2 行 `del_flag=0`**（`plan_date=null, done_time=null`）

**代码位置**：`ProjectService` 删除路径级联了 `research_tag_bind`（约 1215–1228 行），但未见对 `research_project_step` 的软删。

**后果**：孤儿步骤行。本次无害——`MilestoneScanner.scan()` 要求 `plan_date IS NOT NULL`，空排期不会误发提醒（这是我特意先清空再删的原因）。但"步骤进度 N/5"这类统计若按 `project_code` 关联已软删课题，会统计到无主数据。

**需产品确认**：若"课题软删后保留步骤作为结题证据"是有意设计，请在 029 契约里写明；否则应级联软删。

### O3（建议）`POST /api/etl/run` 同步执行耗时可能超客户端超时

**实测**：一次 `POST /api/etl/run`（32 通道）在 `curl -m 30` 下被截断无响应体；紧接着重试返回 `{"skipped":true,"skipReason":"已有手动执行在进行中"}`（说明服务端仍在跑），约 15s 后再试才回到正常返回。并发保护本身是对的，但前端若没有 loading 态与超时提示，运维看到的是"点了没反应"。

**建议**：按钮置 loading + 禁用，或把 `runNow` 改成异步提交 + 状态轮询（返回体里已有 `enqueued/claimed/succeeded/failed` 这几项，适合做进度）。

---

## 4. 关键证据摘录

### 4.1 ETL 暂停的完整生命周期（含重启）

```
18:16  POST /api/etl/pause {"taskCode":"etl_derived_fluid","reason":"QA3 验证批次2 暂停"}
       → {"ok":true,"message":"已暂停任务 etl_derived_fluid（本批 0 条置为 paused）","pausedRows":0,"taskCode":"etl_derived_fluid"}
18:16  POST /api/etl/tasks/117035/reset {}   → {"id":117035,"reset":1}   (run_status=ready)
18:16  POST /api/etl/run {}
       → {"skipped":false,"skipReason":null,"reclaimed":0,"enqueued":0,"claimed":1,
          "succeeded":0,"failed":0,"warning":"手动执行会立即读取生产源库…"}
       库内 id=117035 run_status=paused，last_error=「通道已暂停…恢复后重新置 ready」
18:19  taskkill PID 19764 → 端口释放 → java -jar 重启 → PID 38740（18:20 启动自检通过）
18:20  GET /api/etl/control
       → etl_derived_fluid enabled=1 paused=1 pauseBy=admin pauseTime=2026-11-20 18:16
         remark=QA3 验证批次2 暂停
18:21  POST /api/etl/resume {"taskCode":"etl_derived_fluid"}
       → {"ok":true,"message":"已恢复任务 etl_derived_fluid（1 条回到 ready）","resumedRows":1}
       库内 ready / lease_owner=null；控制页 paused=0、pauseBy=null
```

### 4.2 数据集无权限分支（同屏两账号）

```
qa3.acl（有 ACL）:
{"datasetCode":"DS-20261120-004","relationType":"CORE","datasetName":"QA3-数据集A","buildStatus":"ready",
 "rowCount":6623,"columnCount":18,"lastBuildTime":"2026-11-20 18:12:43","accessible":true,"accessLevel":"READ"}

qa3.out（无授权、非成员、该课题已有成员）:
{"datasetCode":"DS-20261120-004","relationType":"CORE","datasetName":"QA3-数据集A","buildStatus":"ready",
 "rowCount":null,"columnCount":null,"lastBuildTime":null,"accessible":false,"accessLevel":null}
```

### 4.3 联合分析部分列（列集不同的两个数据集）

```
POST /api/topics/T-20261120-002/union  {}
→ ok=true
  columns.common  = ["subject_id","gender","age_est","ward_name","in_depart_time","out_depart_time",
                     "los_days","admission_source","is_planned","is_readmit_48h","outcome",
                     "is_finalized","is_deceased","sofa_total","total_score","stage"]   (16)
  columns.partial = [{"name":"sofa_missing","projects":["PRJ-20261120-010"]}]
  columns.all     = common + ["sofa_missing"]                                          (17)
  counts          = {"sumRows":13246,"mergedRows":6623,"overlapRows":6623}
  projects        = [{PRJ-20261120-010 / DS-20261120-006 / rowCount 4027},
                     {PRJ-20261120-011 / DS-20261120-005 / rowCount 6623}]   ← 子集对照那次
  excluded        = []
```

`overlapRows` 的等式在被减数与减数不同的场景（子集对照）同样成立：`10650 − 6623 = 4027`，且 `4027 ≠ 6623`，可排除"重叠数恰好等于第一份数据集行数"的巧合。

---

## 5. 代码审查要点（与本轮实测对应）

| 关注点 | 结论 | 位置 |
|---|---|---|
| 标签绑定"先复活再插入" | 与实测 `revived:true/removed:1` 一致；`byType` 三键恒定补 0 | `TagBindService.bind/unbind/usage` |
| 三类对象绑定生命周期 | 主题/课题/数据集删除时**都会**级联软删 `research_tag_bind`（实测删完对象后 `usage` 归 0、标签可删） | `TopicService.delete:405`、`ProjectService:1215`、`DatasetBuilderService:782` |
| 暂停 vs 停用两个落点 | 与实测一致：`paused` 落 `job_etl_task_ctrl.paused` + 任务行 `paused`；`enabled` 只挡 `enqueueBatch` | `EtlControlService.pause/resume/toggle`、`EtlScheduler.enqueueBatch:530-535` |
| 暂停态跨重启 | 无内存标志，每次 tick 查库；实测重启后仍在 | `EtlControlService.pausedCodes()` |
| 里程碑 `bizCode` 粒度 | `projectCode + ":" + stepKey`，实测同课题两步两条互不吞 | `MilestoneScanner.emit()` |
| 里程碑"未排期≠逾期" | SQL 显式 `plan_date IS NOT NULL`；实测只出 2 条，未把无排期步骤算进来 | `MilestoneScanner.scan()` |
| ENTERER 能力矩阵 | `DATA_ENTRY=true` 且其余全 false，与实测 `capabilities` 完全一致 | `RolePolicy.capabilities` |
| 数据集无权限分支 | 只在 `accessible` 时下发 `rowCount/columnCount/lastBuildTime`，实测 `null` 而非 0 | `TopicService.datasets` |
| 联合分析列对齐 | `common`=交集、`all`=并集、`partial` 带 owners；`overlapRows` 夹到 ≥0 | `TopicUnionService.alignColumns/overlapRows` |
| 合并键选择 | `stay_id_key` 被 `RESERVED` 排除，只作合并键不进列集（故 18 列 → common 17） | `TopicUnionService.resolveSource` |

---

## 6. 清理确认（2026-11-20 18:35）

本次自建数据全部软删，**活跃残留 = 0**：

| 对象 | 清理方式 | 活跃残留 |
|---|---|---|
| 主题 `T-20261120-002`（QA3-验证主题） | `DELETE /api/topics/…`（级联 topics_projects / topic_dataset / tag_bind） | 0 |
| 标签 `TAG-20261120-001`（QA3-标签） | 解绑三类对象 → `DELETE /api/topic-tags/…` | 0 |
| 课题 `PRJ-20261120-010 / -011` | `DELETE /api/projects/…` + 步骤行软删 | 0 |
| 数据集 `DS-20261120-004 / -005 / -006` | `DELETE /api/datasets/…`（宽表已物理 DROP，实证 `information_schema` 查 `research_ds_ds202611200%` 返回 0 行） | 0 |
| 数据集授权行（qa3.acl @ DS-004） | 补软删（见 O1） | 0 |
| 运营内容 `HC-20261120-011 / -012` | `DELETE /api/home/content/…` | 0 |
| 账号 `qa3.acl / qa3.out / qa3.enterer` | `PUT /api/users/… {"status":"DISABLED"}`（保留账号行，与批次 1 清理惯例一致） | 3 行 `status=DISABLED`（非活跃） |
| ETL 控制行（`etl_derived_fluid` / `etl_derived_kdigo`） | 恢复 `paused=0 / enabled=1` 后清空 `job_etl_task_ctrl`（回到验证前的 0 行） | 0 |
| 里程碑排期 | `planDate:""` 取消排期后再删课题 | 0 |

**未清理（有意保留）**
- `job_notify_message` 新增 2 行里程碑通知（`id=35 / 36`，均指向已删课题）：作为"提醒确实发出去了"的现场证据保留，`del_flag=0`。
- `job_audit_log` 全部新增行（`ACCESS_DENIED` 2 条、`TAG_*`、`TOPIC_*`、`ETL_*`、`NOTIFY_PREF_SAVE` 等）：按要求保留。
- `job_etl_task` 今日批次的 `attempt_count` 因重置重跑各 +1（`117033 / 117035`），状态已回到 success，与验证前一致。

**种子基线复核（未被破坏）**：`research_topic` 活跃 3、`research_topic_tag` 活跃 5、`job_home_content` 活跃 1（系统通知）、`job_datasource` 活跃 2、`job_notify_rule` 活跃 7、`job_etl_task` 20261120 批次 32 行（31 success + 1 failed，与验证前同）。
