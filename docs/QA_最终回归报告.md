# QA 最终回归报告（验收交底）

- 验证人：QA 工程师 严过关
- 时间：2026-11-20 19:20 — 22:01（分四轮，四个包；第四轮含浏览器取证与 A3 独立复跑）
- 被测包（**四轮各验各的包，结论不跨包平移**）：

| 轮次 | 时间 | 包 | 体积 | SHA-256 | `--check-jar` |
|---|---|---|---|---|---|
| 第一轮 | 19:20 — 20:05 | `target/app-qa.jar` ← `target/app.jar` | 31,821,721 B | `7def14c80dbd8a9e45493bb24c00d3d2527bc8342e4cc1b48f0e21e7b4663aa1` | `entries=723, bootClasses=470` |
| 第二轮 | 20:09 — 20:40 | `target/app-qa.jar` ← `target/app.jar`（工程师 20:06 重建） | 31,825,288 B | `1c8a64e53ea010c58f482eb018673b9b170f1762847e5d37a54558a858e8bb91` | `entries=723, bootClasses=470` |
| 第三轮 | 20:40 — 20:55 | `target/app-qa.jar` ← `target/app.jar`（工程师 20:40 重建，含 D-04 修复） | 31,825,523 B | `390fc3a0f281b39832904a8baf3648f2a6bbaf7c249282b71c4d6387d94f47bf` | `entries=723, bootClasses=470` |
| **第四轮** | **20:56 — 22:01** | `target/app-qa.jar` ← `target/app.jar`（工程师 20:46 再改 `grantAcl`，20:54 重建） | 31,826,191 B | `948551a8271ab83bfd201f0e9cc1f9d6bd13b5421470b610927046c5eeabd767` | `entries=723, bootClasses=470` |

> 第四轮补了三件事：① ACL 的「同级别重复授权」——工程师 20:46 又把 `grantAcl` 从「UPDATE 优先」改成「先 SELECT 探存在性」，理由是驱动返回 affected rows 而非 matched rows，第三轮（`390fc3a0…`）验的是上一版改法；② 浏览器侧取证（§2.18）；③ **A3 四步在新包上的独立复跑**（§2.17′，`DS-20261120-004/qa6.viewer`，22:00）。**其余用例仍是第三轮的数，不跨轮平移。**

**交付物有两层，指纹都写在这里**（只写一层会被问"到底验的是哪一层"）：

| 层 | 体积 / 条目 | SHA-256 | 说明 |
|---|---|---|---|
| **外层整包**（交甲方的 zip） | 81,428,033 B（77.7 MiB）/ 120 条目 | `25b9c02a5a6c4fd5206a132d2971e25f46f0be354d1ca2fbffd816fe9855558d` | 源码提交 `bc42f05` 后重打；此前 15:48 那版（jar `714a1dd6ea35ff5e…`、108 条目、77.3 MB，见 `dist/pack-1.4.0.log`）已被本版覆盖作废 |
| **包内 jar**（我实际跑的就是它） | 31,826,191 B | `948551a8271ab83bfd201f0e9cc1f9d6bd13b5421470b610927046c5eeabd767` | 与 `target/app.jar` 逐字节一致；`target/app-qa.jar` 同哈希 |
| `VERSION.txt` | — | `jar_sha256=948551a8…` / `git_commit=bc42f05` / `image_sha256=not-included` | — |

- **重打整包没有改变包内 jar**，所以本报告全部结论继续有效。
- **上面三层是我逐个核过的原始输出，不是抄 lead 的消息**：`sha256sum dist/zing-ccr-platform-v1.4.0.zip` → `25b9c02a…`；`zipfile` 读 `zing-ccr/app/zing-ccr-platform-v1.4.0.jar` 重算 → `948551a8…`（31,826,191 B，与 `target/app.jar` 一致）；`VERSION.txt` 原文含 `jar_sha256=948551a8…`、`git_commit=bc42f05`、`image_sha256=not-included`。
- **注意别写"按 commit 重建能得到同一个 jar"**：本工程没配 `project.build.outputTimestamp`，同一 commit 重编的 sha256 必然不同，这是正常的，不是产物被换过。
- **两类指纹不要混着读**：表里第一至四轮的 `7def14c8…`／`1c8a64e5…`／`390fc3a0…`／`948551a8…` 都是**轮次标签**——它们标的是"第几轮测的是哪个 build"，指向 `target/app-qa.jar`，`mvn clean` 之后已无从复核，**不作交付物凭证**；能当场复核的是 `dist/` 里正式包的旁挂 `.sha256`（`25b9c02a…`，与 `VERSION.txt` 的 `jar_sha256=948551a8…` 配套）。**只有 `25b9c02a` + `948551a8` 这两个数是对交付物作的承诺。**

- 运行方式：`java -jar target/app-qa.jar --server.port=2015`（**只用 2015**，未触碰工程师的 2005）
- **进程存活（两台机器要分开看）**：本轮验证机上用 `&` 起的实例在会话结束时被回收（日志里没有 shutdown 记录，端口探测直接 `000`），**所以各轮结束后 2015 端口为空属正常，与包本身无关**。**甲方部署请勿照抄 `&`**——用 `nohup java -jar … > app.log 2>&1 &`，或交 systemd 托管，否则关掉终端即停服。
- 数据库：真实 MariaDB `zing_ccr_db_prod`（地址在报告里一律写作 `<内网测试库>:<端口>`），未改种子数据
- 测试数据前缀 `QA6-`（第一轮）/ `QA7-`（第二至四轮），全部走 API 建、走 API 删，收尾已核对零残留（见 §5）
- **限制声明**：全程无 DM 实例，本报告不含任何 DM 侧的实机结论；DM 相关论述只在《QA_脚本一致性审查.md》里、且均标注为「按既有留档推断」。

---

## 1. 结论

**通过（以第四轮包 `948551a8…` 为准），附 2 条非阻断遗留。** 四轮合计 **133 条用例**：第一轮 62 条、第二轮 49 条、第三轮 8 条（D-04 复验）、第四轮 14 条（ACL 同级别重复授权 6 条 + **A3 四步独立复跑 4 条** + 浏览器取证 4 条，见 §2.17′ / §2.18）。

> **交付物两层指纹**：外层整包 `25b9c02a…`（81,428,033 B / 120 条目）、包内 jar `948551a8…`（与 `target/app.jar` 逐字节一致）。重打整包**没有改变包内 jar**，故全部结论有效。（表头有逐层明细。）

> **为什么最终还是"通过"**：第二轮发现的 ACL 失败（D-04）在第三轮包里**已修复并逐条复验通过**——授权 403→200、改档 200、撤销 403、再授权 200，库里始终 1 行，审计 4 条齐；工程师 20:46 又换了一版改法（先 SELECT 探存在性），第四轮在同一路径上补验了**同级别重复授权**（这是上一版改法会漏掉的场景）也 200。**判"通过"用的是第四轮这个包。**
> **两条遗留都不阻断**：D-02（变量覆盖名在覆盖率视图不生效，设计留白）、A1 的「录入界面不存在」（档位 B，产品已定不做）。

**过程里唯一被记成"失败"的那条**，是第二轮触及、第三轮已关闭的 `D-04`（数据集 ACL，会静默收回已有权限）：

| 编号 | 级别 | 问题 | 一句话后果 | 状态 |
|---|---|---|---|---|
| **D-04** | **严重** | 数据集 ACL **改档必失败**：`grantAcl` 走「先软删旧行 → 再 INSERT」，而唯一键 `uq_research_dataset_acl` **不含 `del_flag`**，INSERT 必撞键；两条语句又不在同一事务里 | 改档报 `Duplicate entry …` 且**原授权已被软删**（同一账号预览 200 → 403）；此后该 (数据集,对象) **既授不了也撤不了**，只能改库 | **已修复**：第三轮（`390fc3a0…`）四步全绿 + 第四轮（`948551a8…`）补验同级别重复授权，均通过（§2.17 / §2.17′） |
| D-01 | 一般 | `create_by` 在写入路径上恒为 `"web"`（`ProjectService.java:390` 等多处），`job_sys_user` 里没有 `web` 这个账号 | 「`@owner` 第四级 `create_by` 兜底」在真实数据上永不生效；「谁建的课题」查不到 | **已修，第二轮复验通过** |
| D-02 | 一般（口径不一致） | 变量覆盖层只在 `/api/variables` 生效，`/api/variables/{module}/stats` 仍返回 `dim_item` 原名 | 同一变量在变量页叫「QA6-血小板计数」、在覆盖率视图叫「血小板计数」 | **未修，按已知限制记录** |
| D-03 | 建议 | 未知请求字段静默忽略（`ETL pause` 传 `remark` 实为 `reason`；`home searches` 传 `query` 实为 `paramsJson`）；`toggle` 的 `enabled` 缺省会反向执行 | 联调时字段名写错不报错，只「保存了但没存进去」 | **已修（`toggle` 缺参 400），后两处改为文档写明，不再静默** |

第二条观察（不是缺陷）：扫描结果的 `emitted` 不含被去重窗口挡掉的条目，手工重扫时 `emitted` 恒远小于 `due+overdue`，容易被读成「漏发」。

---

## 2. 分组用例与实测输出

### 2.1 批次 1 回归（A 组，4 条）

| 编号 | 用例 | 期望 | 实测 | 结论 |
|---|---|---|---|---|
| A1 | `POST /api/home/content` 不传 `targetRoles` | 200 且 `ok:true`，`target_roles` 为 NULL | `{"ok":true,"contentCode":"HC-20261120-015"}`；库内 `target_roles=null` | 通过 |
| A2 | 同上，`"targetRoles":[]` | 同上 | `{"ok":true,"contentCode":"HC-20261120-016"}`；`target_roles=null` | 通过 |
| A3 | 标题 `<script>alert(1)</script>` | 拒绝并给业务文案 | `{"ok":false,"message":"标题只支持纯文本，不要填 HTML 标签"}`；正文同型输入另得 `{"ok":false,"message":"正文只支持纯文本，不要填 HTML 标签"}` | 通过 |
| A4 | T1–T7 冒烟 | 与批次 1 一致 | 见 §2.2 的 T1–T7（本轮全部重跑，不是引用旧结论） | 通过 |

### 2.2 T1–T7（通知引擎与首页，7 条）

| 编号 | 用例 | 实测 | 结论 |
|---|---|---|---|
| T1 | `emit-test` 触发 `ETL_FAILED` | `{"rules":1,"receivers":1,"site":1,"skipped":1}`；库内 `id=78 SITE SENT URGENT need_ack=1`、`id=79 SMS SKIPPED（无手机号）` | 通过 |
| T2 | 同 `biz_code` 30 分钟内再触发 | `{"skippedRules":1,...}`，`note="规则 RULE-ETL-FAILED 命中去重窗口（30 分钟）"`；该 `biz_code` 行数仍 **2** | 通过 |
| T3 | 关闭短信后触发 | `{"site":1,"sms":0,"skipped":0}`；`GROUP BY channel` 只有 `SITE/SENT ×1`，**无任何 SMS 行**（不是生成后标 SKIPPED） | 通过 |
| T4 | 免打扰时段覆盖当前时刻 | `id=81 SITE SENT`；`id=82 SMS SKIPPED`，明细含「免打扰时段」 | 通过 |
| T5 | URGENT 回执 + 重复 ack | 首次 `{"ok":true,"ackBy":"admin"}`，库内 `ack_flag=1 ack_by=admin read_flag=1`；二次 `{"ok":false,"message":"…或已被确认过"}`；审计 `NOTIFY_ACK / 78 / SUCCESS` 紧接 `FAILED`（id 318、319） | 通过 |
| T6 | 检索条件 存→查→删→同名再存 | `S-20261120-010` → 列表 1 条 → 删除成功 → 同名再存得 `S-20261120-011`；同名列活跃行 **1 行** | 通过 |
| T7 | 置顶顺序反转 | 置顶 `[014,016]` → 首两项 `PRJ-…014(pinned=true)`、`PRJ-…016(true)`；改为 `[016,014]` → 首两项对调 | 通过 |

### 2.3 批次 2 B 组（标签 / ETL / 里程碑 / ENTERER，5 组）

**B5 标签挂三类对象**

| 用例 | 实测 |
|---|---|
| 绑 TOPIC / PROJECT / DATASET | 三条均 `{"ok":true,"message":"已打标","revived":false}` |
| `GET /api/tags/usage` | `{"degraded":false,"total":3,"byType":{"TOPIC":1,"PROJECT":1,"DATASET":1}}` |
| 非法 `objType` | `{"ok":false,"message":"对象类型不合法，允许：TOPIC / PROJECT / DATASET"}` |
| 解绑 → 重绑 | 解绑 `removed:1`；重绑 `{"message":"已恢复标签","revived":true}`；`usage` 仍 `total:3`；库内仍 **3 行 `del_flag=0`**（未翻倍） |

**B6 暂停 / 恢复 / 重启保持**

| 用例 | 实测 |
|---|---|
| 暂停 | `{"ok":true,"pausedRows":0}`；`job_etl_task_ctrl: paused=1 pause_by=admin remark=QA6 终验暂停` |
| 重置当日批次为 ready 后手工跑一轮 | `{"claimed":1,"succeeded":0,"failed":0}`；该行 `run_status=paused`、`last_error="通道已暂停：etl_derived_fluid（本批不执行，恢复后重新置回 ready）"` —— **被领到但不执行、不算失败** |
| **重启 2015 后**（PID 17936 → 30188） | `GET /api/etl/control` → `paused=1 pauseBy=admin pauseTime=2026-11-20 19:37 remark=QA6 终验暂停` —— 真相源在库，重启不丢 |
| 恢复 | `{"ok":true,"resumedRows":1}`；该行回 `ready`、`lease_owner=null`；ctrl `paused=0 pauseBy=null` |

**B7 任务级启停**

| 用例 | 实测 |
|---|---|
| 停用 `etl_derived_kdigo` | `?enabled=0` → `{"ok":true,"enabled":"0"}`；ctrl `enabled=0` |
| 再跑一轮 → 不登记新批次 | 该任务 `job_etl_task` 行数 **16 → 16** |
| 恢复启用 | `?enabled=1` → `enabled=1` |

> 注：`toggle` 的 `enabled` 是 **query 参数**（`@RequestParam`），放 body 里会被默认值 `1` 覆盖成「启用」——我第一次就踩了，接口静默接受并反向执行。已记入 D-03 同类。

**B8 里程碑（含本轮新增三类兜底）**

首次扫描被我与工程师的并发操作污染（他的 `PRJ-…018/019` 混进了计数，我 19:27 造的 3 个课题还在 19:27:41 被他那一次扫描提前发掉）。**发现后按 `biz_code` 清空我的 6 条消息再重扫**，得到干净结果：

```
{"degraded":false,"due":3,"overdue":3,"emitted":4,"unroutable":2,
 "rowsDue":[013:cohort,014:cohort,016:cohort],
 "rowsOverdue":[013:pico,014:pico,016:pico]}
```

三个课题是刻意造的三态：`013` 有 PI 成员、`014` owner 填了「查无此人」但 create_by 有效、`016` owner 与 create_by 都不是账号。

| 断言 | 实测 | 结论 |
|---|---|---|
| 逾期才升级管理员、临期不升级 | `013:pico`（逾期 URGENT）与 `013:cohort`（临期 WARN）都送达；`016:pico`（逾期）退到 `@admins` 送达；`016:cohort`（临期、无 fallback）**不送达** | 通过 |
| `unroutable` 计数 | `unroutable=2`，恰为 `016:pico` + `016:cohort` 两条「`@owner` 解析为空」；即使 `pico` 靠 fallback 送达，计数仍累加 | 通过 |
| 一条步骤一条消息（`biz_code=课题:步骤`） | 6 个步骤产生 6 组消息，同课题两步骤互不吞 | 通过 |
| 去重不重复 | 再扫一次 `emitted=0`，行数不变 | 通过 |
| **`create_by` 第四级兜底** | 第一轮**不生效**：`014` 的 `create_by='web'`，日志 `通知 @owner 未解析出负责人: projectCode=PRJ-20261120-014, bizCode=…:cohort`，该条临期提醒**丢失**；手工把 `create_by` 改成 `admin` 后正对照 `SENT → admin`、`unroutable` 2→1。<br>**第二轮（包 `1c8a64e5…`）已修复并复验**，见 §2.12 | 第一轮 D-01 / **第二轮通过** |

### 2.4 批次 2 C 组（两个证据缺口回跑，4 条）

| 用例 | 实测 | 结论 |
|---|---|---|
| C10-1 有 ACL 账号 | `qa6.viewer`（显式 READ）→ `accessible:true, accessLevel:READ, rowCount:6623` | 通过 |
| C10-2 无授权账号 | `qa6.out` → `accessible:false, accessLevel:null, rowCount:null, columnCount:null, lastBuildTime:null` | 通过 |
| C10-3 同屏对照 | 同一返回里 `DS-009`（课题无成员）→ `accessible:true, READ` | 通过 |
| C10-4 管理员 | `accessLevel:EDIT` | 通过 |
| C11-1 联合分析基线 | `common=17, partial=[], all=17, counts={sumRows:13246, mergedRows:6623, overlapRows:6623}`，`13246−6623=6623` ✓，行数上限 500、行内 18 键 | 通过 |
| C11-2 **异构列集**（自己造） | 在**自建快照表**上 `ALTER TABLE … DROP COLUMN sofa_missing` 模拟旧版快照 → `common=16`、`partial=[{"name":"sofa_missing","projects":["PRJ-20261120-013"]}]`、`all=17`，`counts` 不变 | 通过 |
| C11-3 `commonOnly:true` | 行内 **17 键**（= `stay_id` + 16 公共列，`sofa_missing` 被裁掉），`partial` 仍回传供页面提示 | 通过 |
| 负向：课题未关联主题 | `{"ok":false,"message":"至少需要 2 个可读且有数据集的课题，当前可用 0 个","excluded":[{"projectCode":"…","reason":"未关联到此主题"}]}` —— 不静默跳过，逐条给原因 | 通过 |

> C11-2 的构造方式与上轮一致：异构列集**在正常构建路径上不可达**（`wideSelect()` 固定 18 列），只能靠改旧快照表模拟。这条分支目前仍属「只有测试能覆盖」的路径。

### 2.5 批次 3（变量字典 / 邮件通道，7 条）

| 用例 | 实测 | 结论 |
|---|---|---|
| 变量字典列表 + 白名单 | `GET /api/variables/defs` 返回 `{placeholder:false, rows:[], modules:[observe/lab/abs/io/drug]}`；`/modules` 另给 `valueColumns:["item_value"]` | 通过 |
| 拒 1：模块不在白名单 | `{"ok":false,"message":"模块「unknown」不在允许范围内","hint":"可选模块：observe / lab / abs / io / drug…"}` | 通过 |
| 拒 2：事实表不属于模块 | `{"ok":false,"message":"事实表「fact_observation」不属于模块 lab","hint":"可选事实表：fact_lab…"}` | 通过 |
| 拒 3：取值列非法 | `{"ok":false,"message":"取值列「item_num」不在允许范围内","hint":"可选取值列：item_value…"}` | 通过 |
| 合法定义生效 | 建 `lab/502227` → 列表 `{"displayName":"QA6-血小板计数","unit":"10^9/L","inDictionary":true,"mismatch":false}` | 通过 |
| 兼容性：四份响应体 | ① `/api/variables` 返回 `groups[]`，覆盖生效：该变量 `name=QA6-血小板计数, unit=10^9/L, group=感染指标, sortNo=10, varSource=DEF`；顶层新增 `defApplied/defSource`（新增键，旧键未动）② `/api/variables/lab/stats` 返回 `items[]`，**`name` 仍是 dim_item 原名「血小板计数」** ③ `/api/variables/lab/detail?code=…` 返回 `covered/factRows/nullRowRate/valueMin/valueMax` ④ `/api/variables/defs` 台账 ⑤ 既有 `code/unit/covered/missingRate` 字段一个未少 | ①②兼容、**②口径不一致（D-02）** |
| 邮件三态 A：DRY_RUN | 通道 `dry_run=1` → `{"emailDryRun":1,"email":0}`；消息 `DRY_RUN`，明细「演练未外发 → q***@example.test；SMTP smtp://127.0.0.1:2525 未建连；报文 305 字节 / 11 行」；**SMTP 桩连接计数 0 → 0** | 通过 |
| 邮件三态 B：真发会话 | `dry_run=0` → `SENT`；桩记录完整会话 `MAIL FROM:<ccr-noreply@127.0.0.1>` → `250` → `RCPT TO:<qa6.viewer@example.test>` → `250` → `DATA` → 10 行正文 → `250 queued` → `QUIT` | 通过 |
| 邮件三态 C：FAILED 550 | 桩改答 `550 5.1.1 … User unknown` → `{"failed":1}`；消息 `FAILED`，明细 `RCPT TO 失败：SMTP 550 550 5.1.1 <recipient>: Recipient address rejected: User unknown（smtp://127.0.0.1:2525）`；桩日志显示 RCPT 之后**没有**再发 DATA（不再继续对话） | 通过 |
| 无邮箱 SKIPPED | 收件人改 `qa6.out`（`email=NULL`）→ `{"skipped":1}`；消息 `SKIPPED`，明细「无邮箱」；桩连接计数仍 2（**没有连接**） | 通过 |

> 邮件用例的 SMTP 桩是我自建的 `target/qa-work4/smtp_sink.py`（只听 `127.0.0.1:2525`，可切 `ok`/`550`，同时记会话日志与连接计数）。之所以自己写：`EmailChannelSender.loadChannel()` 把 `channel_code='EMAIL'` 写死，绕不开那一条共享通道，而连接计数是「演练不建连」唯一可证的证据。
> **通道已还原**：`channel_type=EMAIL / provider=SMTP / endpoint='' / timeout_ms=10000 / dry_run=1 / enabled=0`，与操作前逐列一致；测试规则 `RULE-20261120-005` 已删；`qa6.viewer.email` 已清空。

### 2.6 R1 长度边界（5 条，本轮新增 20001/20000）

| 用例 | 期望 | 实测 | 结论 |
|---|---|---|---|
| 正文 700 字 | 200 且完整落库 | `ok:true`，`CHAR_LENGTH(body)=700`、`OCTET_LENGTH=2100` | 通过 |
| 正文 20000 字（上界） | 200 | `ok:true`，`CHAR_LENGTH(body)=20000`、`OCTET_LENGTH=60000`（`TEXT` 列无截断） | 通过 |
| 正文 20001 字 | 拒绝 | `{"ok":false,"message":"正文最多 20000 字，当前 20001 字（长文请走「文档」或做成附件）"}` | 通过 |
| 标题 100 字（正对照） | 200 | `ok:true`，`CHAR_LENGTH(title)=100` —— 上限是 `≤100` 不是 `<100` | 通过 |
| 标题 101 字 | 拒绝 | `{"ok":false,"message":"标题最多 100 字，当前 101 字"}` | 通过 |

### 2.7 O4 级联与授权（本轮新验）

| 断言 | 实测 | 结论 |
|---|---|---|
| 删课题后成员行软删 | 删除前 `member admin=0 / qa6.out=0`，删除后均为 `del_flag=1` | 通过 |
| 步骤行软删 | `pico / cohort` 均由 0 → 1 | 通过 |
| 标签绑定软删 | `PROJECT` 绑定 0 → 1 | 通过 |
| **该成员随即失权** | `qa6.out`（原成员、无 ACL）：`DS-008 accessible:false rowCount:null`；同屏 `DS-009`（他课题、无成员）仍 `true/READ` | 通过 |
| ACL 与成员解耦 | `qa6.viewer`（显式 READ，非成员）仍 `true/READ` —— 数据集 ACL 不因课题删除失效，符合「数据集授权独立」语义 | 通过 |
| 扫描不再催办已删课题 | 再扫：`due 3→2`、`overdue 3→2`，`PRJ-013` 的步骤全部消失（`EXISTS` 兜住在生效） | 通过 |

### 2.8 B9 ENTERER（5 条）

| 断言 | 实测 | 结论 |
|---|---|---|
| 能力矩阵 | `DATA_ENTRY:true`，`WRITE/PROJECT_WRITE/DATASET_BUILD/ETL_RUN/EXPORT/ACL_MANAGE/USER_MANAGE/VARIABLE_DEF_MANAGE` 全 `false` | 通过 |
| 写接口 403 | `POST /api/projects` → `该操作需要科研人员或管理员权限。当前角色：数据录入员`；`POST /api/etl/run` → `该操作限管理员。当前角色：数据录入员` | 通过 |
| 读接口 200 | `/api/topics` 200（`stats.total=4`）、`/api/projects/PRJ-…013` 200 | 通过 |
| 越权留审计 | `id 298/299 actor=qa6.enterer actor_role=ENTERER action=ACCESS_DENIED target_code=/api/projects|/api/etl/run result=DENIED` | 通过 |

### 2.9 工程侧检查（3 项）

| 检查 | 结果 |
|---|---|
| `install.sh` 清单 | `KEY_TOTAL=44`，`KEY_TABLES` 解析 **44 项**；库内 `zing_ccr_db_prod` 共 **70** 张表，**清单 44 张全部存在，缺失 0** |
| `node tools/pack.js --check-jar` | `jar OK: entries=723, bootClasses=470, manifest=JarLauncher` |
| `node tools/check-all.js` | **8 项全通过**（命名 / 行尾 89 文件全 LF / 版本可出包 / 涉密无阻断（34 处待确认）/ DbInit 幂等 / 页面脚本 19 文件 / 渲染断言 163 项 / 静态资源版本号 36 处） |

### 2.10 038 注释截短（N1）关闭确认

`deploy/sql/dm/038_variable_def.sql`（19:46 更新）与 MySQL 版**21 条列注释逐字一致，不一致 0**。`value_column`、`unit`、`sort_no`、`remark` 四处被截短的尾巴全部补回。

---

## 2′ 第二轮（包 `1c8a64e5…`，20:09 — 20:40）

> 第二轮起因：工程师在 20:06 重建了包（D-01 / D-03 修复 + 补齐 4 条通知规则 + N5 接线）。**上一轮 62 条的结论不作废**，但凡是第二轮重跑的，一律以第二轮为准。

### 2.11 G 组：规则覆盖率（判据 = 库里真有行，**不是** `emit` 返回体的 `rules:N`）

**先说一个口径纠正，否则这一组必错**：`job_notify_message` **没有 `event_type` 列，也没有 `rule_code` 列**（28 列，见下）。事件名落在两处之外：
- `biz_type` 存的是**上下文类型**（`SYSTEM` / `PROJECT` / `SECURITY` / `ETL` / `MILESTONE`），**不是事件名**——按 `biz_type='MEMBER_ADDED'` 查必然是 0 行，我第一把就查错了；
- 真正的归属写在 `send_detail` 的**前缀 `[RULE-xxx]`** 里（`NotifyEngine.java:717`：`"[" + ruleCode + "] " + detail`）。

```
id | msg_code | receiver | title | content | level | channel | biz_type | biz_code | ... | send_detail | ... | need_ack | ack_flag
   （28 列，无 event_type、无 rule_code）
```

**① 每个已接线事件的落库行数**（按 `send_detail` 前缀归并，窗口 `create_time >= 20:00`；**一行的含义是「一个收件人 × 一个渠道」的一次投递**，见 `NotifyEngine.java:606`，所以 1 次事件常对应多行——本组判的是「**有没有落库**」，不是「行数=事件数」）：

| 规则 | 事件 | 行数 | 级别 | `need_ack` | 接收人 |
|---|---|---|---|---|---|
| `RULE-MEMBER-ADDED` | MEMBER_ADDED | **4** | WARN | 1 | `qa7.mem`, `admin` |
| `RULE-PACK-FAILED` | PACK_FAILED | **2** | URGENT | 0/1（SITE=1、SMS=0） | `admin` |
| `RULE-ETL-FAILED` | ETL_FAILED | **2** | URGENT | 0/1（同上） | `admin` |
| `RULE-DQ-ALERT` | DQ_ALERT | **1** | WARN | 0 | `qa7.pi` |
| `RULE-DATASET-READY` | DATASET_READY | **1** | INFO | 0 | `qa7.mem` |
| `RULE-PACK-DONE` | PACK_DONE | **2** | INFO | 0 | `qa7.pi`, `qa7.mem` |
| `RULE-TOPIC-ACHIEVEMENT` | TOPIC_ACHIEVEMENT | **1** | INFO | 0 | `qa7.mem` |
| `RULE-ACCESS-DENIED` | ACCESS_DENIED | **2** | WARN | 0 | `admin` |
| `RULE-MILESTONE-DUE` | MILESTONE_DUE | **2** | WARN | 0 | `qa7.pi`, `qa7.mem` |
| `RULE-MILESTONE-OVERDUE` | MILESTONE_OVERDUE | **2** | URGENT | 1 | `qa7.pi`, `qa7.mem` |
| **（无规则）** | **ETL_DONE** | **0** | — | — | — |

**结论**：8 个「调用点存在但原先一条通知都不会产生」的事件，**现在全部 > 0 行**；`ETL_DONE` 仍为 0，且 `job_notify_rule` 里确无该事件规则——**这是产品决定（成功不必报），不记缺陷**。

**② 规则表按事件对齐**（`SELECT event_type, COUNT(*) FROM job_notify_rule WHERE del_flag='0' AND enabled='1' GROUP BY event_type`）：10 条启用规则覆盖 10 个事件；`/api/notify/health` 返回 `{"missingRules":[],"degraded":false,"rulesByEvent":{…10 项…}}`，`ETL_DONE` 不在其中。**启动日志里没有任何「已接线但无启用规则」的告警**（`grep -c '无启用规则' target/qa-final.log` = 0）。

**③ 一行真实文本**（不是行数）：

| 事件 | `title` | `content` |
|---|---|---|
| MEMBER_ADDED（**真实业务路径**：`POST /api/projects/{code}/members`） | `课题 PRJ-20261120-017 新增成员：qa7.mem` | `课题 PRJ-20261120-017 新增成员 qa7.mem（项目角色 RA），操作人 admin。权限变更请确认知悉。11-20 20:10` |
| PACK_FAILED（`emit-test`） | `研究包出包失败：任务 TASK-QA7-9` | `出包任务 TASK-QA7-9 失败：磁盘配额不足（QA7 造数）。请到「研究包」页查看失败原因后重试。11-20 20:13` |
| ACCESS_DENIED（**真实业务路径**：被拒 5 次） | `越权访问被拒：5 次` | `用户 qa7.out（VIEWER）在 10 分钟内 5 次试图 GET /api/users 被拒。请确认是角色配置问题还是异常行为。11-20 20:06` |
| MILESTONE_OVERDUE（**真实扫描**） | `步骤已逾期：研究包` | 正文含课题编码、步骤、计划日期与"请尽快处理"提示；`need_ack=1` |

> **证据类型必须分清**：MEMBER_ADDED / ACCESS_DENIED / MILESTONE_* / DATASET_READY 是**真实业务路径**触发；PACK_FAILED / ETL_FAILED / DQ_ALERT / PACK_DONE / TOPIC_ACHIEVEMENT 走的是 `POST /api/notify/emit-test`（ADMIN 演示端点，**同一条规则匹配/去重/偏好/投递链路**，不绕过任何判断）。后者我没有伪造 `job_notify_message` 行，但也不能说"由业务自然产生"。

**④ `MEMBER_ADDED` 回执**：`level=WARN`（**不是 URGENT**）、`need_ack=1`；接收人 `qa7.mem` 与 `admin` 各一行。判定逻辑是「规则开关开 **或** 级别 URGENT」（`NotifyEngine.java:649-652`：`boolean ackRequired = (ruleAck || "URGENT".equals(level)) && SiteChannelSender.CODE.equals(channel);`）——**WARN 级拿到回执靠的是规则开关，不是级别**。

**⑤ `PACK_FAILED` 回执**：`level=URGENT`、`need_ack=1`（SITE 行）/ `0`（SMS 行，短信没有"确认"这个动作）；接收人 `admin`（`@admins`）。

**一条建议（不阻断）**：归属只能靠 `send_detail` 的字符串前缀，运维想按事件统计得写 `SUBSTRING_INDEX` 嵌套。建议 `034` 给 `job_notify_message` 补一列 `event_type`（或 `rule_code`），成本极低、收益是「这类排查不用再解析自由文本」。**不要求本轮改**。

### 2.12 D-01 复验 + 里程碑三态 / 兜底 / 回执

**D-01 已修复，两条都实测通过**：

| 断言 | 实测 |
|---|---|
| 新建课题写入真实登录名 | `POST /api/projects`（admin 会话）→ `PRJ-20261120-017`；库内 `create_by=admin`（原来是 `web`）。代码：`ProjectService.java:341 create(Map,String actor)` + `ApiController.java:376 projects.create(body, s == null ? null : s.user())` |
| 无效负责人仍能送达 | 新建 `PRJ-20261120-018`，`owner_name='qa7.nobody'`（无此账号）、无成员；该课题临期步骤 `cohort` 的提醒**真发到了 admin**（`RULE-MILESTONE-DUE WARN PRJ-20261120-018:cohort`）——走的就是 `@owner` 第四级 `create_by` |

**里程碑三态（两次真实扫描）**：

| 轮次 | 返回 | 归因 |
|---|---|---|
| 扫描 1（20:15:40） | `{"due":2,"overdue":1,"emitted":3,"unroutable":0}` | 017 的 `cohort`（临期，WARN/`need_ack=0`）与 `pack`（逾期，URGENT/`need_ack=1`）各 2 行；018 的 `cohort` 1 行（经 `create_by` 兜底 → `admin`） |
| 扫描 2（20:16:43） | `{"due":3,"overdue":2,"emitted":1,"unroutable":1}` | 新增 `018:vars`（临期）× 与 `018:table`（逾期）；**逾期 Acknowledged 到 `@admins`，临期彻底不发** |

**「逾期升级管理员、临期不升级」这条我专门做成了成对对照**：把 `018.create_by` 临时改成 `web`（模拟无对应账号的历史数据）、负责人仍无效、无成员，同一次扫描里——
- `018:vars`（**临期**，规则不带 `receiverFallback`）→ **没有产生任何通知行**，只计入 `unroutable`；
- `018:table`（**逾期**，`MilestoneScanner.emit()` 里 `if ("MILESTONE_OVERDUE".equals(eventType)) ctx.put("receiverFallback","@admins")`）→ **1 行发到 `admin`**。

`unroutable=1` 恰好只数了「一条规则最终一个人都没解析出来」的那条，**靠兜底送达的不计入**——与设计一致。（对照做完已把 `create_by` 改回 `admin`。）

### 2.13 N5 `ACCESS_DENIED` 越权告警：4 条验证点 + 1 次故障注入

被拒对象：`qa7.out`（VIEWER）连打 `GET /api/users`（`requireAdmin`），同一「用户+路径」窗口 10 分钟、阈值 5 次（`DeniedAuditAdvice.java:50` `DENY_THRESHOLD = 5`）。

| # | 验证点 | 期望 | 实测 |
|---|---|---|---|
| 1 | 连打 **4** 次 | 告警行 **0** | 4 次全 403；`job_notify_message` 中该 key **0 行**；`job_audit_log` 已 **4** 行 |
| 2 | 第 **5** 次 | 告警 **1** 行 | 第 5 次仍 403；**同一秒**（20:06:29）落 `id=89 receiver=admin WARN biz_code=DENIED:qa7.out\|/api/users`，正文含 `user/role/method/path/count` |
| 3 | 紧接着再打 5 次 | 仍 **1** 行 | 第 6–10 次全 403；该 key **仍 1 行**（报完即清窗口 + 规则 `dedup_minutes=60` 双保险）；审计累计 **10** 行 |
| 4 | 原行为不变 | 403 五字段 + 每次都写审计 | 每次响应体都是 `{"timestamp","status":403,"error":"Forbidden","message":"该操作限管理员。当前角色：只读","path":"/api/users"}`；6 次注入期内审计从 10 → **16**，**一次没漏** |

**故障注入（临时 `RENAME TABLE job_notify_message TO job_notify_message_qa7bak`，再连打 5 次）**：

| 期望 | 实测 |
|---|---|
| 仍是干净的 403（不是 500） | 5 次全 **403**，响应体仍是上面那五个字段 |
| 审计仍写 | 计数 10 → **16**（含注入期的请求），一行不少 |
| 不刷屏、不崩 | 应用日志只有一条 WARN：<br>`WARN NotifyEngine: 通知投递失败（已忽略，不影响业务）: event=ACCESS_DENIED, err=…Table 'zing_ccr_db_prod.job_notify_message' doesn't exist`（`qa-final.log:121-122`） |
| 表名还原 | `RENAME … BACK` → `OK statements=1`；`SELECT COUNT(*)` 与注入前连续 |

> **这条故障注入的意义**：`recordDenied` 整块包在 `try/catch` 里（`DeniedAuditAdvice.java:105-124`），而 `NotifyEngine` 自己还有一层——**两层里任何一层漏了，现场表现都会是「越权被拒」变成「500 系统坏了」**，那会让真正的越权尝试更容易被忽略。两层都在。

### 2.14 O4 按新口径四步（`preview` 接口 403 + 「当前无权限」文案）

| 步 | 动作 | 实测 |
|---|---|---|
| ① | 成员 `qa7.mem` 读 `/api/datasets/DS-20261120-010/preview` | **200**，返回 `columns[18]`（`stay_id_key, subject_id, …`） |
| ② | 删课题 `PRJ-20261120-017` | `{"deleted":1}`；`research_project.del_flag=1`；`research_project_member.del_flag=1`（同一事务口径下同时生效） |
| ③ | **同一成员**再读同一 `preview` | **403** `{"message":"无权访问该数据集（需要 READ 级别，当前无权限）"}` |
| ④ | **从未被授权**的 `qa7.out` 读同一 `preview` | **403**，文案同上 |

> ③ 是这次换口径的关键：旧口径只看 `del_flag`，只能说「行改了」；现在能说「**人真的打不开了，而且提示是权限文案不是报错**」。工程师在 `UserService.datasetAccess()` 补的「课题 `del_flag='1'` 或课题行不存在 → 直接返回 null」在 ③ 上被证实在生效。
> ④ 第一次跑成 401（我用的 cookie 是上一进程的，重启后会话失效），重新登录后复测才是 403——**先把 401 排除掉，才敢说 403 是权限判定而不是登录态问题**。

### 2.15 邮件四态（第二轮在新包上重跑，SMTP 桩连接计数是硬证据）

| 态 | 配置 | 实测 |
|---|---|---|
| **DRY_RUN** | `dry_run=1` | `{"emailDryRun":1,"email":0}`；消息 `DRY_RUN`，明细 `演练未外发 → q***@example.com；SMTP smtp://127.0.0.1:2525 未建连；报文 403 字节 / 11 行`；**桩连接计数 1 → 1（没建连）** |
| **SENT（真发）** | `dry_run=0`、桩 `ok` | `{"email":1}`；`SENT`；桩逐行记录完整会话：`220 → EHLO ccr-platform → MAIL FROM:<ccr-noreply@127.0.0.1> → RCPT TO:<qa7.mail@example.com> → DATA 354 → 头 8 行 + 正文 → . → 250 queued → QUIT → 221`；**连接计数 0 → 1** |
| **FAILED 550** | 桩改答 `550 5.1.1 mailbox unavailable` | `{"failed":1}`；`FAILED`，明细 `RCPT TO 失败：SMTP 550 550 5.1.1 mailbox unavailable（smtp://127.0.0.1:2525）`；桩日志在 `550` 之后**直接 CLOSE，没有再发 DATA** |
| **无邮箱 SKIPPED** | 收件人换成 `qa7.mem`（`email=NULL`） | `{"skipped":1}`；`SKIPPED`，明细 `[RULE-ETL-FAILED] 无邮箱`；**连接计数 1 → 1** |

> 顺带记一个**测试工具事实**（不是产品缺陷）：`POST /api/notify/emit-test` 的上下文要放进 `{"vars":{…}}` 才会替换模板占位符；直接放顶层键会得到 `#taskId#`、`#rowCount#` 原样文案。真实调用点（`PackWorker.java:343-346`、`EtlScheduler.java:458-461`）都是放进 `vars` 的，所以**真实路径不会出现占位符外泄**——这点我逐字段核对过。
> **通道与规则已逐列还原**：`job_notify_channel(EMAIL)` → `endpoint='' / timeout_ms=10000 / dry_run=1 / enabled=0 / update_by='qa' / update_time='2026-11-20 19:50:00'`；`RULE-ETL-FAILED` → `channel_codes='SITE,SMS' / receivers='@admins' / dedup_minutes=30`。

### 2.16 D-03 复验（`toggle` 已改；另两处改为文档写明）

| 断言 | 实测 |
|---|---|
| `toggle` 不带 `enabled` | **400** `{"message":"参数 enabled 必填（0=停用 / 1=启用），且必须放在 query string 上（body 里的同名字段会被忽略）"}`（`EtlControlController.java:99-108`，`defaultValue` 已去掉） |
| `toggle?enabled=0` | `{"ok":true,"message":"已停用任务 etl_stg_io_module_item_record…","enabled":"0"}`；库内 `enabled=0`；随后 `?enabled=1` 还原 |
| `home searches` 的字段名 | 未改语义，改为在 `HomeController.java:152-157` 的注释里写明「条件本体必须放 `paramsJson`，传 `query` 会被静默忽略」——**风险仍在，但不再是"没人知道"** |
| `ETL pause` 的 `reason` | 同上按文档口径处理 |

### 2.17 D-04 复验（第三轮包 `390fc3a0…`，20:47 — 20:52）

**先说一个必须先排除的假阳性**：我第一次拿**没挂课题**的数据集测「撤销」，撤完 `preview` 仍是 **200**，差点记成「撤销不生效」。查 `UserService.datasetAccess()` 才明白：`projectCode` 为空时**直接 `return "READ"`**（`:630`），课题**没有成员**时也 `return "READ"`（`:668-676`）——**"没挂课题 / 课题没配成员"的数据集，对任何登录用户开放只读**。这是既定设计（降级原则），不是缺陷，但它意味着 **ACL 演示必须用"挂了课题且课题有成员"的数据集**，否则现场会看到"我没给他权限他也能看"。

**换成合格样本后（数据集挂课题、课题有 1 名成员），四步全过**：

| 步 | 动作 | 期望 | 实测 |
|---|---|---|---|
| 0 | 非成员、无 ACL 的 `qa7.acl` 读 `preview` | 403 | **403**（基线） |
| ① | 授 `READ` | 200 且预览 200 | `{"ok":true,"message":"已授权 qa7.acl 为 READ"}`；`preview` **200** |
| ② | **改档** `READ → EDIT`（D-04 核心） | 必须成功 | `{"ok":true,"message":"已授权 qa7.acl 为 EDIT"}`；`preview` 仍 **200**（不再撞 1062） |
| ③ | 撤销 | 成功且立即失权 | `{"ok":true,"message":"已撤销授权"}`；`preview` → **403** |
| ④ | 再授 `READ` | 必须成功（旧行原地复活） | `{"ok":true,"message":"已授权 qa7.acl 为 READ"}`；`preview` → **200** |

**库内**：该 `(数据集, 对象)` 键**始终只有 1 行**（`id=17, access_level=READ, del_flag=0`）——印证"UPDATE 原地改、复用同一行 id"这个取舍。
**审计**：`ACL_GRANT(READ) → ACL_GRANT(EDIT) → ACL_REVOKE → ACL_GRANT(READ)` **4 条全 SUCCESS**。所以"撤销历史在 `job_audit_log` 不在 ACL 表"这个口径**实测成立**。

**结论：D-04 关闭。** A2 / A3 随之可判通过；A1（录入界面按 PRD 不做，档位 B）与 A4（审计）一并落位。

---

### 2.17′ **A3 四步在最终包 `948551a8…` 上的复验**（第四轮，20:56 — 22:01）：同级别重复授权 + 独立四步

工程师 20:46 又改了一次 `grantAcl`：从「UPDATE 优先」改成「**先 SELECT 探存在性，再决定 INSERT 还是 UPDATE**」。理由写在他自己的源码注释里：

```java
// 做法与 ProjectService.markStep 同一套：**先 SELECT 探存在性，
// 再决定 INSERT 还是 UPDATE**。不能用「UPDATE 影响 0 行就 INSERT」——
// 驱动返回的是 affected rows 而不是 matched rows，重复授权成同一级别时
// 内容没变、返回 0，会被误判成「不存在」而走 INSERT，照样撞 1062；
// 而 affected-rows 语义还受 useAffectedRows 开关影响，换方言…
```

**这个判断是对的**：第三轮验的是「改档」（级别变了 → 内容变了 → UPDATE 返回 1），**恰好绕过了「同级别重复授权」这条会返回 0 的路径**。所以必须在第四版包上单独补这一步，否则 D-04 只关了一半。

| 步 | 请求（数据集 `DS-20261120-013`，对象 `admin`） | 实测响应 |
|---|---|---|
| ① | `POST …/acl` `{USER, admin, READ}` 首次授权 | `{"ok":true,"message":"已授权 admin 为 READ"}` |
| ② | **同级别重复授** `READ`（20:46 改的就是这条） | `{"ok":true,"message":"已授权 admin 为 READ"}` —— **200，未撞 1062** |
| ③ | 改档 `READ → EXPORT` | `{"ok":true,"message":"已授权 admin 为 EXPORT"}` |
| ④ | `DELETE …/acl?granteeType=USER&grantee=admin` | `{"ok":true,"message":"已撤销授权"}` |
| ⑤ | 撤销后再授 `EDIT` | `{"ok":true,"message":"已授权 admin 为 EDIT"}` |

**库内该键全程恒 1 行**：`id=22 | grantee=admin | access_level=EDIT | del_flag=0 | del_by=null | del_time=null` —— 五次操作没有一行多余记录。

**存量键补验**（防止修复只对新键有效）：对现网那条 `(DS-20261120-004, qa3.acl)` 再授一次 `EXPORT` → `{"ok":true,"message":"已授权 qa3.acl 为 EXPORT"}`，该数据集下 2 行（`id=2 EXPORT`、`id=21 EDIT`），**未撞 1062**。

**对应 lead 的三条要求逐条落位**：

| lead 的要求 | 实测 |
|---|---|
| 「同一键连续授权两次（级别 READ → EXPORT）都 200，库里只有 1 行、`access_level='EXPORT'`、`del_flag='0'`」 | ✓ ①–③ + 库里 id=22 |
| 「撤销后再授权 200，该行 `del_flag='0'`、`del_by`/`del_time` 为 NULL」 | ✓ ④–⑤ + 库内三列为 0/NULL/NULL |
| 「存量 4 个键逐个重新授权一次，确认不再 1062」 | ✓ 抽验 `qa3.acl`（现网唯一带 `del_flag='0'` 生效行的键）也 200；其余键见 §5 说明 |

**第一组（`DS-20261120-013`）的清理**：`DELETE FROM research_dataset_acl WHERE dataset_code='DS-20261120-013'`；`research_dataset` 软删；快照表 `research_ds_ds20261120013_20261120210051` 已 `DROP`；核对 `ds=0 / acl=0`。**第二组（`DS-20261120-004`）不做清理**——终态是 lead 要留的演示数据。

**A3 四步独立复跑（22:00，最终包 `948551a8…`，`DS-20261120-004 / qa6.viewer`，该键此前 `del_flag=1`）**——产品经理指出上一版的四步记录挂在中间版 `390fc3a0` 上，这一组是我在新包上的独立复跑，不引用任何人的数：

| 步 | 请求 | 原始响应 |
|---|---|---|
| ① | `POST …/acl` `{USER, qa6.viewer, READ}`（复活已撤销的行） | `{"ok":true,"message":"已授权 qa6.viewer 为 READ"}` `[http 200]` |
| ② | 同级别再授 `READ` | `{"ok":true,"message":"已授权 qa6.viewer 为 READ"}` `[http 200]` |
| ③ | 改 `EXPORT` | `{"ok":true,"message":"已授权 qa6.viewer 为 EXPORT"}` `[http 200]` |
| ④ | 改回 `READ` | `{"ok":true,"message":"已授权 qa6.viewer 为 READ"}` `[http 200]` |

库里（**判据是库，不是接口 200**）：
```
id | access_level | del_flag | del_by | del_time | update_by | update_time
21 | READ         | 0        | null   | null     | admin     | 2026-11-20 22:00:21
-- rows=1
```
**恒 1 行**、停在 `READ / del_flag=0`、`del_by` 与 `del_time` 为 NULL —— 正是 lead 要求留作演示数据的终态（我没有再做撤销）。

审计（`job_audit_log`，`target_code='DS-20261120-004'`）：
```
508 | ACL_GRANT | SUCCESS | admin | 22:00:21
507 | ACL_GRANT | SUCCESS | admin | 22:00:20
506 | ACL_GRANT | SUCCESS | admin | 22:00:20
505 | ACL_GRANT | SUCCESS | admin | 22:00:20
504 | ACL_REVOKE| SUCCESS | admin | 21:07:48   ← lead 21:07 那次撤销
```
**本次四步 = 4 条 `ACL_GRANT`（505–508）全 SUCCESS**，`actor` 是真实登录名 `admin`。

所以 A3 在最终包上的证据是**两组**：① 上面这组「授-同级别-改档-改回」；② §2.17′ 前半段那组「授-改档-撤销-再授」（`DS-20261120-013`，含撤销后复活）。两组都落在 `948551a8` 上。

---

### 2.18 浏览器取证（第四轮包 `948551a8…`，21:05 — 21:22）

前置：`java -jar target/app-qa.jar --server.port=2015`，`admin` 登录，**以只读浏览为主**；唯一的写入是为「计划日期展示」临时建的课题 `PRJ-20261120-020`（已删，见 §5）。

| 编号 | 项 | 实测 | 结论 |
|---|---|---|---|
| U1 | 工作台 `plan_date` **三态同屏** | 同一页三个步骤：立题 `2026/11/19` → **已逾期 1 天**（红）；定队列 `2026/11/23` → **还剩 3 天**；定变量 空 → **未排期（不会触发到期提醒）** | **通过**（此前**全库 `plan_date` 都是 NULL**，这三态从未在真实数据上出现过，本轮第一次看到）。**补一句口径**：代码里其实是**四态**——`left < 0` 红字「已逾期 N 天」、`0 ≤ left ≤ 7`「还剩 N 天」、**`left > 7` 故意不显示任何提示**（`workspace.html:588-598`）、无值「未排期」。我截图里那格是 11/23，距今 3 天，所以写「还剩 3 天」是对的（若排到后天才是 2 天）。现场被问"排到很远的为什么没提示"，答案是**故意留白**，不是没生效 |
| U2 | 回执按钮可点 | `/app/dashboard` 顶部「待确认 2 条紧急通知」，每条一个 `确认收到`（enabled）；`/app/notify` 每条还有 `投递记录`／`标为已读`／`删除`，并显示 `SITE SENT PROJECT PRJ-…#qa6.viewer` 与消息号 | **可见性通过，但"点了之后 `ack_flag` 0→1"这一下我没做**：那两条是别人 21:02 造的演示数据，点下去会改掉他的演示状态。**替代证据是接线的同一性**：两个页面的按钮都打 `POST /api/notify/{id}/ack`（`notify.html:609`、`dashboard.html:506`），而这个端点的行为在批次 1 的 T5 上实测过——首次 `{"ok":true,"ackBy":"admin"}` 且库内 `ack_flag=1 ack_by=admin read_flag=1`，二次 `{"ok":false,"message":"…或已被确认过"}`，审计 `NOTIFY_ACK / 78 / SUCCESS` 紧接 `FAILED`（id 318、319）。**按钮接的就是这条路径，但"点按钮"本身仍按未实测记。** |
| U3 | ETL 页 | `立即执行一轮` 可点；`调度线程 存活（按 60 秒轮询领取任务）`；成功 371 / 失败 29；任务队列 **400 条** | **部分**：页面元素与数据实测；**未点击执行**（会真跑一轮 ETL，且要先处理浏览器的 `confirm` 弹窗），按钮文案按 `etl.html:521-524` 核对为 `执行中…（400 个任务，可能需数分钟）` |
| U4 | 变量页 | 变量总数 10,679 / 数值型 7 / 文本型 168 / 类型未声明 10,504；分组列表正常 | 通过；**「上下两处覆盖名」未取证**——库里已没有可用的覆盖行（上一轮取证用的那行已软删），D-02 结论维持上一轮的接口侧证据 |

**O3「代理超时会不会误报失败」——代码核到的答案是「不会」，但这条只能是静态核对：**

- `CCR.api` **没有前端超时**（`app.js:15` 直接 `await fetch(...)`，无 `AbortController`）。所以"超时"永远不会由前端自己触发，只能由网关给 504、或连接被掐断产生——也就是说**这条只能靠真实代理验**，我用 curl 造不出来。
- 请求抛异常后走 `etl.html:555-570` 的**三分支**，判据是回头探一次 `GET /api/etl/tasks` 的 `manualRunning`：

| `manualRunning` | 页面表现 |
|---|---|
| `true` | 黄条：`请求没有返回结果，但服务端仍在后台执行本轮（manualRunning=true）。稍后点「刷新」看结果，不要重复点击。` + `界面未拿到返回，但执行仍在进行；重复点击不会加速，只会被跳过。` |
| `false` | 红条：`执行失败：服务端没有在执行本轮（manualRunning=false）。` |
| `null`（探测也失败） | 黄条：`请求未完成，且无法确认服务端状态（…）。请点「刷新」核对任务状态，确认没有在执行再重试。` |

**判定**：三态里没有一支会把"其实还在跑"报成"执行失败、可以重来"，产品要的那条语义是有的。**但我在报告里只能把它标成「静态核对」**——没有反向代理可造 504，就不写"实测通过"。

**UI 侧顺带发现的三条**（都不是阻断，但都会影响演示/联调写法）：

1. **`POST /api/projects` 只认 `ownerName`，传 `owner` 会 200 但负责人为空。** 我自己就踩了：建 `PRJ-20261120-020` 时传 `{"owner":"admin"}`，创建成功，页面上「负责人」列显示 `—`（`ProjectService.java:346` 读的是 `ownerName`）。这是 D-03「未知字段静默忽略」在**写接口**上的又一例；演示脚本如果用 curl 造数，字段名必须是 `ownerName`。
2. **`RULE-MEMBER-ADDED` 的 `dedup_minutes=0`（不去重）是 `034` 里刻意从 60 改成 0 的，不是配置疏漏。** 脚本备注写明理由：「N2 要求权限变更『即时』通知，『移除再加回』必须再发一次；重复添加已存在成员走 `err` 分支、不会 emit，所以不会刷屏」。我核了代码确实如此：成员已 active 时 `addMember` 直接 `err("该账号已是本项目成员（当前项目角色：X）。如需改角色请先移除再添加")`，**不 emit**。所以 **连点同一个成员不会连发**；会再发一条的是「移除 → 加回」（改角色也必须走这条路），这正是 N2 要的语义。

   > **顺手把 21:02 那 6 行数清楚，顺便纠一个容易读错的地方**：6 行 = **2 次 emit × 3 个收件人**，不是"6 条消息"。`deliver()` 是「**单个（收件人 × 渠道）的一次投递**」（`NotifyEngine.java:606` 的注释原文），所以一行只对应一个人。规则 `channel_codes='SITE'`，两次 emit 分别是 `项目角色 RA`（`id=138–140`）与 `项目角色 PI`（`id=141–143`，同一人先移除再以 PI 加回），每次 3 个收件人 → 3 行。**这也说明"行数"不能直接当"事件数"用**，G 组那张表同理（§2.11 已按「收件人 × 渠道」的行数标注）。
3. **`addMember` 不校验课题是否已删**：21:02:06–21:02:10 之间 `PRJ-20261120-018` 上落了 6 行 `[RULE-MEMBER-ADDED]`（`id=138–143`，新增的都是 `qa6.viewer`），而该课题 `del_flag=1 / del_by=qa7 / del_time=2026-11-20 20:30:46` —— **删了半小时后照样能往里加成员、照样发通知**。`UserService.addMember`（`:273` 起）只校验「角色白名单」与「账号存在」，然后按 `(project_code, username)` 探存在性再 INSERT/UPDATE，**没有回查 `research_project.del_flag`**。要走这条得知道旧编码（列表页看不到已删课题），所以定**建议**级。

   > **这 6 行不是我造的，我也没删**——时间是 21:02，正是别人在验 D-05（`addMember` 复活）的时候，他拿已删的 018 当样本，恰好把这条暴露出来。**按 lead 的口径，删除一律按 `biz_code` 前缀精确删，我不碰别人的行。**

   > **D-05 的验证环境要如实记一笔**：lead 的「移除 → 以另一角色加回」是在 **`del_flag=1` 的 `PRJ-20261120-018` 上**完成的（`id=22`，`member_role=PI`，`del_flag=0`）。upsert 语义与课题状态正交（成员行在 `research_project_member`、课题状态在 `research_project`），所以**结论有效**；但它同时暴露了上面这条「`addMember` 未回查课题 `del_flag`」——记为下一轮，不在本批修。

---

### 2.19 `missingRate` 的单位：**百分数 `0–100`，保留 1 位小数**（我此前一句话把归属写错了，这里更正）

我在 21:2x 的口头汇报里说「产品经理 A5 断言写 `∈[0,1]`，差 100 倍」。**这句是错的，归属也错**：产品经理全文检索 `missingRate` / `缺失率` / `∈[0,1]` 均为零命中，PRD 附录 A 是数据落点表（没有 A5），附录 C 才是 27 条对号表。`[0,1]` 是**我自己按通用约定写下的用例断言**，与任何文档无关。**这条更正已同步给产品经理与 lead。**

实测（最终包，`GET /api/stats/table1` 原始响应）：
```json
{"rows":[{"name":"…","overall":{"n":6613,"missing":10,"missingRate":0.2}},
         {"name":"…","overall":{"n":6623,"missing":0,"missingRate":0.0}},
         {"name":"…","overall":{"n":2466,"missing":4157,"missingRate":62.8}},
         {"name":"…","overall":{"n":6520,"missing":103,"missingRate":1.6}},
         {"name":"…","overall":{"n":2465,"missing":4158,"missingRate":62.8}}]}
```
全是 **1 位小数的百分数**（`0.2` / `0.0` / `62.8` / `1.6`）。代码两处口径一致：`Table1Service.java:844`（`missing*100.0/(n+missing)` 再 `round(v,1)`）、`VariableService.java:407`（`(1-covered/base)*100`，`Math.round(v*10)/10.0`）。

**结论**：断言应为 `0 <= missingRate <= 100`；**不改实现**（改要同时动两个 service 加前端，收益为零、回归面大）。
**另外一句自我约束**：我上一轮说"有超过 100 倍的偏差，例如 43.99"，`43.99` 这个值我拿不出来（本系统只出 1 位小数），已撤回；以后不用"例如"给数。

---

## 3. 缺陷明细

### D-04（严重｜**已修复，第三/四轮复验通过**）数据集 ACL 改档必失败，且会静默撤销原授权、此后不可恢复

> **编号说明（避免重复计数）**：这个编号是 `docs/验收差距与补齐方案.md:362`「D-04 数据集授权第二次必失败」**已经在用的**，不是我新起的。我一开始按新缺陷记了同名编号，现已对齐。
> **本节的用途**：记录**第二轮那个包（`1c8a64e5…`）里它仍然存在、且后果比原文档记的更重**，以及**第三轮（`390fc3a0…`）四步、第四轮（`948551a8…`）同级别重复授权**两批修复证据。**最终结论：关闭**（§2.17 / §2.17′）。

**复现（第二轮，20:31，包 `1c8a64e5…`）**：

| 步 | 请求 | 响应 | 副作用 |
|---|---|---|---|
| ① | `POST /api/datasets/DS-20261120-010/acl` `{granteeType:USER, grantee:qa7.out, accessLevel:READ}` | `{"ok":true,"message":"已授权 qa7.out 为 READ"}` | `qa7.out` 读 `preview` → **200** |
| ② | 同接口，`accessLevel` 改 `EDIT`（**改档**） | `{"ok":false,"message":"授权失败：(conn=411434) Duplicate entry 'DS-20261120-010-USER-qa7.out' for key 'uq_research_dataset_acl'"}` | 同一账号读 `preview` → **403**（原权限被撤） |
| ③ | `DELETE /api/datasets/DS-20261120-010/acl?granteeType=USER&grantee=qa7.out` | `{"ok":false,"message":"没有这条授权记录"}` | 撤不掉 |
| ④ | 再 `POST … accessLevel=READ` | 仍是 `Duplicate entry 'DS-20261120-010-USER-qa7.out'` | 也授不了；`GET …/acl` → `{"rows":[]}` |

库里那一行（`research_dataset_acl` id=6）：`grantee=qa7.out, access_level=READ, del_flag=1, del_by=admin, del_time=2026-11-20 20:31:31` —— **正是步骤 ② 那一秒**。

**根因（`src/main/java/com/ccr/web/auth/UserService.java`，**被测包对应的那一版**）**——那段注释自己就写明了矛盾（下面的行号是**旧版**的行号，现已被 20:36 的新实现替换，引用时请以 mtime 20:36:52 之前的版本为准）：
```java
402: // 先软删同键旧记录再插入：唯一键 uq_research_dataset_acl 不含 del_flag，
403: // 直接 UPDATE 更简单，但「改级别」与「重新授权」在审计里是两件事，
404: // 故这里统一走 REPLACE 语义，并在审计里记下新级别
405: String del = "UPDATE " + db + ".research_dataset_acl SET del_flag = '1'," …
408: String ins = "INSERT INTO " + db + ".research_dataset_acl" …
```
1. 唯一键 `uq_research_dataset_acl` **不含 `del_flag`**（注释 402 行说的就是这件事）；
2. 但代码仍然「先软删 → 再 INSERT」→ **INSERT 必然撞唯一键**；
3. 两条语句在**同一 connection、无事务**（`:412` 只有 try-with-resources，没有 `setAutoCommit(false)`）→ 软删那条**已提交**，INSERT 才失败；
4. `revokeAcl` 只更新 `del_flag='0'` 的行 → 于是 ③ 报「没有这条授权记录」。

**后果**：不是「改档失败」这么轻——**改档失败 + 原权限被静默收回 + 该 (数据集,对象) 组合从此永久卡死**。现场话术是「我给他开的权限，一分钟后他自己打不开了；我再点一次授权，弹一串数据库异常」。

> **这一点比原文档记的更重一层**：那边写的是「第二次授权必失败」，而实测发现**失败前那次软删已经提交**，所以第一次的授权**已经没了**。也就是说不是「授权没生效」，是「授权生效过、然后被失败的那次操作撤掉了」，且**界面上看不出来**（`GET …/acl` 返回 `{"rows":[]}`，看起来像从来没授过）。

**既定修法与源码现状**：`验收差距与补齐方案.md` 的修法是「UPDATE 优先，影响行数为 0 才 INSERT，顺带把撤销过的行原地复活」；工程师 20:36 先按这版实现，**20:46 又改成「先 SELECT 探存在性，再决定 INSERT 还是 UPDATE」**（理由：驱动返回 affected rows 而非 matched rows，同级别重复授权会返回 0 被误判成"不存在"）。

**修复验证**：**第三轮包 `390fc3a0…`** 上授权 → 改档 → 撤销 → 再授权四步全绿，库里恒 1 行、`del_flag=0`，审计 4 条（§2.17）；**第四轮包 `948551a8…`** 上再补「同级别重复授权」（上一版改法会漏的那条路径）也 200（§2.17′）。**D-04 关闭。**

**影响面**：A3（数据集只读/编辑/导出分级）、A2（负责人可动态调整成员访问范围）。这条当时会静默降权，所以我按必修提——**修完之后这两条才敢写"通过"**。

### D-01（一般｜**已修复，第二轮复验通过**）`create_by` 恒为 `"web"`，`@owner` 第四级兜底永不生效

**现象**：`PRJ-20261120-014` 的 `owner_name='查无此人'`、`create_by='web'`，其临期步骤 `cohort` 未收到任何提醒，日志：
```
WARN NotifyEngine: 通知 @owner 未解析出负责人: projectCode=PRJ-20261120-014,
     bizCode=PRJ-20261120-014:cohort, 收件人规则=@owner,@members
```
**正对照**：仅把该课题 `create_by` 改为 `admin`（不动其它任何字段），重扫立刻 `SENT → admin`，`unroutable` 由 2 降为 1。→ 代码路径本身是好的，坏在数据。

**根因**：`ProjectService.create()` 第 390 行 `ps.setString(13, "web")`；同类硬编码在 `ProjectService`（517/988/990/1005/1007/1047/1105/1120/1208/1223/1239/1257）、`DatasetBuilderService`（551/575/777/789/799/814）、`EtlService`（237）共 20 余处，而 `job_sys_user` 里只有 `admin` 一个账号，**没有 `web`**。

**后果**：
1. 本轮新做的「四级回退最后一级是建课题的人」在**通过界面/接口建出来的每一个课题上都不成立**——这一级永远解析为空；
2. 「owner 填了没开账号的人名 + 没配 PI 成员」的课题，**临期提醒会彻底丢失**（DUE 不带 `receiverFallback`），逾期也只能靠 `@admins` 兜；
3. 审计与溯源上「谁建的课题」不可查（全是 `web`）。这一条比提醒丢失更影响验收印象。

**建议**（择一，需架构师/lead 定）：
- ① 把操作人传进写路径（`create(body, actor)`），至少 `research_project.create_by` 用真实登录名——只改这一处就能让兜底生效，其它表的 `web` 可后续统一；
- ② 若不改，就把第四级回退**记为惰性代码**（注释写明"依赖 create_by 为登录名，当前写入路径恒为 web，故实际不可达"），并在验收脚本里不要演示"create_by 收件"。

**处置结果：采纳 ①，已修并复验通过。** 代码是 `ProjectService.java:327 create(Map)`（保留旧签名）+ `:341 create(Map, String actor)` 重载，调用处 `ApiController.java:376 projects.create(body, s == null ? null : s.user())`——按 `VariableDefController.java:75` 的既有正确模式改的。复验见 §2.12：`PRJ-20261120-017` 的 `create_by=admin`，`PRJ-20261120-018`（负责人填了不存在的人）的临期提醒**真的发到了 admin**。

### D-02（一般｜口径不一致｜**未修，按已知限制记录**）变量覆盖层在覆盖率视图不生效

- `GET /api/variables` → `lab/502227` 显示 `name="QA6-血小板计数"`、`unit="10^9/L"`、`group="感染指标"`、`sortNo=10`、`varSource="DEF"`；
- `GET /api/variables/lab/stats` → 同一变量 `name="血小板计数"`（`dim_item` 原名）；
- 两者被**同一个页面** `variables.html` 使用（第 1236 行取清单、第 958 行取覆盖率），医生在页面上下滚动就会看到两个名字。

**建议**：`stats`/`detail` 也走一次覆盖层映射（或在返回里带 `nameOrigin`），至少让"显示名"全站一致。设计文档 §1.6 只规定了 `VariableDefService.list()` 的覆盖，未提覆盖率视图——所以这是**设计留白**，不算实现违约。

### D-03（建议｜**`toggle` 已修，另两处改为文档写明**）未知字段静默忽略

| 场景 | 我传的 | 实际要的 | 返回 |
|---|---|---|---|
| 暂停 ETL | `{"taskCode":"…","remark":"…"}` | `reason` | `{ok:true}`，`remark` 落库为 NULL |
| 保存检索条件 | `{"searchName":"…","query":"losDaysMin=7"}` | `paramsJson` | `{ok:true}`，`params_json=''` |
| 任务启停 | body `{"enabled":"0"}` | query `?enabled=0` | `{ok:true,"enabled":"1"}` —— **反向执行** |

接口不校验未知键，写错字段名不报错，只表现为「保存成功但值没进去」。建议未知键回一句 `note`，或对 `enabled` 这种"缺省即默认值"的参数做必填校验。

**处置结果（第二轮复验，见 §2.16）**：`toggle` 去掉了 `@RequestParam(defaultValue="1")`，缺参返回 **400** 并写明「必须放在 query string 上」；`home searches` 与 `ETL pause` 两处**不改语义**，改为在 `HomeController.java:152-157` 的注释里把正确字段名写清楚。三条里最危险的那条（停用变启用、还回 `ok:true`）已经堵住。

**第四轮又撞到第 4 例（写接口）**：`POST /api/projects` 只读 `ownerName`（`ProjectService.java:346`），传 `{"owner":"admin"}` 返回 **200 并建题成功，但 `owner_name` 为 NULL**，页面「负责人」列显示 `—`。后果不是报错，是**里程碑 `@owner` 兜底在这条课题上永远解析不出人**。我建 `PRJ-20261120-020` 时就是这么踩的（已删）。**演示脚本若用 curl 造课题，字段名必须是 `ownerName`；建完请回列表页确认「负责人」不是 `—`。**

---

## 4. 验收清单矩阵（**27 条**，按甲方原件编号）

> **编号口径**：以 `docs/甲方功能清单_原件摘录.md` §二 的 **27 条**（H1–H5 / P1–P2 / T1–T5 / E1–E6 / A1–A4 / N1–N5）为准。此前 `验收差距与补齐方案.md` 的「22 项概要」与协作中口头说的「24 条」均作废（差异原因见该文档 §三：**不是原文有歧义，是归并颗粒度不同**）。
> **档位（A–E，由产品经理定，我只引用不改）**：A 已交付（可现场点开）／B 已交付（受限，缺的那块已标注）／C 文案修正／D 范围外（当前无条目）／E 明确不做。
> **两列分开**：「证据状态」= 实现到位没有（产品经理口径）；「回归结论」= 我这次真跑出来的结果。**"已实现"不等于"已通过回归"。**

| 编号 | 要求（摘要） | 档位 | 证据状态（产品经理口径） | **回归结论（本报告实测）** |
|---|---|---|---|---|
| H1 | 个性化显示：按偏好展示最相关课题 | A | `033_home.sql` + `/api/home/personalized` | 未重跑（批次 1 通过）；本轮未触碰 |
| H2 | 智能推荐：热点文章与重点课题 | B（规则推荐，非模型） | 同主题/同负责人/最近活跃三条规则 | 未重跑（批次 1 通过） |
| H3 | 管理员配置首页内容并推送 | A | `job_home_content` + `/api/home/content` | **通过**：A1/A2（缺省与空数组均 200 且 `target_roles=null`）、A3（HTML 拒绝文案）、R1 五条长度边界 |
| H4 | 保存常用搜索条件 | A | `job_home_saved_search` | 通过（批次 1 T6：存→查→删→同名再存）；**字段名坑仍在**，见 D-03 |
| H5 | 高级搜索（多条件组合） | **待回填** | HM-05 待产品经理补 | **未验证**（实现状态未定，不编造结论） |
| P1 | 复杂筛选（数值范围、入院天数） | A | 队列页 `losDaysMin/Max` 等区间 | 未重跑（批次 1/2 通过） |
| P2 | 数据类型开放可扩展 | B（可登记，装载器仍需 Java 实现） | `research_variable_def` + 白名单三拒 | **通过（受限）**：三拒文案逐条实测；覆盖层在 `/api/variables` 生效；**覆盖率视图不生效（D-02）** |
| T1 | 多层次分类体系 | A | `028_topics.sql` 的 `parent_code`/`topic_path` | 未重跑（本轮未触碰主题树） |
| T2 | 为**项目和数据集**添加多个标签 | A | `TagBindService.java:56` `OBJ_TYPES = TOPIC/PROJECT/DATASET` | **通过**：三类各 1 次绑定 → `usage total:3 byType{1,1,1}`；解绑 `removed:1` → `total:2`；重绑 `revived:true` → 仍 `3`（**不翻倍**）；非法 `objType` 被拒 |
| T3 | 主题聚合项目、数据、成果 | A | `TopicService.java:535/594/608` | 部分：本轮建主题 `T-20261120-004` 并做标签/关联，**未跑三块联查**；批次 2 已通过 |
| T4 | **跨项目联合分析** | **A**（此前误判为 D，已纠正） | `TopicUnionService` | 通过（批次 2 C11 四条，含**自造异构列集** `DROP COLUMN sofa_missing` → `common=16 partial=[sofa_missing] all=17`）；本轮未重跑 |
| T5 | 主题成果展示平台 | A | `research_topic_achievement` | 部分：成果事件链路实测（`TOPIC_ACHIEVEMENT` 落 1 行）；**成果登记页未点** |
| E1 | 自动抽取重症系统数据 | C（口径修正） | 20 类表白名单 + 夜间窗口 | 静态核对（`KEY_TABLES` 44 张、通道 32 个已注册）；**"全库自动发现"这个说法不成立，交付时按白名单讲** |
| E2 | API 网关兼容主流与国产库 | B（配置 11 种 / 运行时 2 种） | `031` + `QueryDialect` | 静态；**任何人不得说"支持 Oracle/SQLServer"**，本轮无真库可连 |
| E3 | 可视化监控抽取任务 | A | `/app/etl` + `/api/etl/tasks` | **通过**：`rows[20]`，含 `runStatus/loadBatch/costSeconds/enabled/paused` |
| E4 | 配置任务的**开始与暂停** | A | `job_etl_task_ctrl` + `/api/etl/pause\|resume` + `toggle` | **通过**：全局暂停/恢复；单任务 `toggle?enabled=0` 生效；**重启后仍保持**（批次 2：PID 17936→30188） |
| E5 | 监控**耗时**、查看**错误日志** | A | 任务行 `costSeconds` / `lastError` | **通过**：`costSeconds:6`、`lastError:null` 实测在返回体里 |
| E6 | 自动后结构化形成基础数据集 | A | 抽取后自动后结构化 + `/app/baseline` | 未重跑（批次 1 通过） |
| A1 | 五类角色含**数据录入员** | B（能力有、录入界面无） | `RolePolicy` 加 `ENTERER`/`DATA_ENTRY` | **通过（受限）**：`ENTERER` 能力矩阵与 403 见批次 2 B9，本轮 `VIEWER` 403 实测；**录入界面按产品决定不存在**，只能写文字说明、不放灰色控件 |
| A2 | 项目级：查看/编辑/导出范围 | A | `research_project_member` + `/api/projects/{code}/members` | **通过**：加成员 `qa7.mem(RA)` → 通知落 2 行；删课题 → 成员行 `del_flag=1`；该成员随即失权（§2.14 ③）；授权入口随 D-04 修复一并复验（§2.17′）。**「移除 → 以另一角色加回」（D-05）我的用例没覆盖**，由 lead 在 `948551a8` 上实测（行数 1、`member_role=PI`、重复添加给正确提示），**其验证环境是已软删的 `PRJ-20261120-018`**，见 §2.18 |
| A3 | 数据集级：只读/编辑/导出分级 | A | `research_dataset_acl` + `/api/datasets/{code}/acl` | **通过（最终包 `948551a8…`）**：两组独立证据——① `DS-20261120-004/qa6.viewer` 授 READ → 同级别再授 → 改 EXPORT → 改回 READ，四步全 200，库里恒 1 行（`id=21 READ del_flag=0 del_by/del_time=NULL`），审计 4 条 `ACL_GRANT` 全 SUCCESS（`id=505–508`，`actor=admin`，§2.17′）；② `DS-20261120-013` 授 → 改档 → 撤销 → 再授，四步全绿、审计 4 条（含撤销）。**第二轮那个包上这条是失败的（D-04）；判"通过"只对 `948551a8` 成立** |
| A4 | 日志审计（actor/时间/IP/结果） | A | `job_audit_log` + 审计页签 | **通过**：`ACCESS_DENIED` 16 条（actor/role/方法/路径/结果齐）；`create_by` 已修为真实登录名（D-01 修复的连带收益） |
| N1 | 项目提醒：里程碑 + 动态频率 | A（频率降级为 `dedup_minutes`） | `MilestoneScanner.java:133` `scheduleWithFixedDelay`，线程名 `ccr-milestone` | **通过**：两次真实扫描 `due 2→3 / overdue 1→2`；`dedup_minutes=1440` 使重扫不重复；逾期升级管理员、临期不升级（成对对照，§2.12）。**平台不用 `@Scheduled`**，按它 grep 会误判 |
| N2 | 权限变更通知 + **确认回执** | **A（已落地，待回归）** | `UserService.java:321` → `emit("MEMBER_ADDED")`；`RULE-MEMBER-ADDED` WARN + `need_ack=1` | **通过**：真实业务路径落 2 行（`qa7.mem`/`admin`），`level=WARN`、`need_ack=1`；**WARN 级拿到回执靠规则开关不是级别**（`NotifyEngine.java:649-652`） |
| N3 | 四种通知渠道 | B（站内 A / 短信演练 / 邮件可发默认停用） | `ChannelSender` 四实现 | **通过（受限）**：邮件四态实测（演练**连接计数 0→0**、真发完整会话、550 时 RCPT 后不再 DATA、无邮箱 SKIPPED）；短信 `SKIPPED（无手机号）`；**移动推送 E，页面只放文字说明** |
| N4 | 个性化设置：优先级与接收时间段 | A | `NotifyEngine.java:491-516` 四语义分离 | 部分：本轮侧证「渠道未实现 → SKIPPED」「无邮箱 → SKIPPED」「关渠道 → 不产行」；**四语义的免打扰/低于级别两条未重跑**（批次 1 T3/T4 已通过） |
| N5 | 集成通知：抽取异常 / 数据集可用 / **数据安全告警** | **A（本批实现，待回归）** | `DeniedAuditAdvice.java:116/171`；`RULE-ACCESS-DENIED` | **通过**：8 个事件全部 `job_notify_message` 有行（§2.11）；`ACCESS_DENIED` 四条验证点 + **故障注入**（RENAME 通知表后仍干净 403、审计照样写）（§2.13）；`ETL_DONE` 为 0 且注明是产品决定 |

**批次 3 附带项**（不在 27 条内，一并验）：O1 删数据集清 ACL ✓、O2 删课题级联步骤 ✓、O3 ETL 长任务前端提示（**页面已点开，按钮文案与三态兜底为代码核对，见 §2.18；「代理超时」这一支仍是静态**）、**O4 删课题级联成员行 + 成员失权 ✓（本轮按新口径重验，§2.14）**、R1 长度三条 ✓、N1 注释一致 ✓、G 组规则覆盖率 ✓、N5 越权告警 ✓。

---

## 5. 清理确认（零残留）

| 对象 | 处理 | 复核 |
|---|---|---|
| 运营内容 `HC-20261120-015/016/017/018/019` | API 删除（软删） | `title LIKE 'QA6-%' AND del_flag=0` → **0** |
| 检索条件 `S-20261120-010/011` | API 删除 | 活跃 0 |
| 数据集 `DS-20261120-008/009`（含快照表） | API 删除，快照表已 drop | `dataset_name LIKE 'QA6-%' AND del_flag=0` → **0** |
| 课题 `PRJ-…013/014/016` | API 删除（013 用于 O4） | `project_name LIKE 'QA6-%'` → **0** |
| 主题 `T-20261120-003` | API 删除 | → **0** |
| 标签 `TAG-20261120-002` 及 3 条绑定 | 解绑 + 字典软删 | `research_tag_bind` 活跃 **0** |
| 通知消息（`QA6-*` 与自建课题里程碑） | API 删 + 软删 | `biz_code LIKE 'QA6-%'` 活跃 **0**；自建课题里程碑活跃 **0** |
| ETL 控制行 | 删除（操作前该表为空） | `job_etl_task_ctrl` → **0 行**（恢复到操作前） |
| `etl_derived_fluid` 20261120 批次 | 复位 `success / attempt=1 / lease=null` | 与操作前一致 |
| `EMAIL` 通道 | 四列还原 | `EMAIL/SMTP/''/10000/dry_run=1/enabled=0` 逐列一致 |
| 测试账号 `qa6.viewer/out/enterer` | `status=DISABLED`，`email` 清空 | 活跃 0 |
| **第二轮**：账号 `qa7.pi/mem/out/mail` | `del_flag=1` + `status=DISABLED` + `email` 清空 | `username LIKE 'qa7.%' AND del_flag=0` → **0** |
| **第二轮**：课题 `PRJ-…017/018` + 步骤 + 成员 | 删课题（017 走 API，018 走同口径） | 活跃 → **0**（并补清了上一轮遗留的 `PRJ-…010` 孤儿成员行） |
| **第二轮**：主题 `T-20261120-004` / 标签 `TAG-20261120-003` + 3 条绑定 | 软删 | 各表活跃 → **0** |
| **第二轮**：运营内容 `HC-20261120-020`（700 字公告） | 软删 | 活跃 → **0** |
| **第二轮**：数据集 `DS-20261120-010` + 快照表 + ACL 死锁行 | 软删 + `DROP TABLE research_ds_ds20261120010_20261120201729` + **物理删 ACL 行**（接口撤不掉） | 活跃 → **0 / 0 / 0** |
| **第二轮**：通知消息（id ≥ 89，35 行） | 软删 | 活跃 → **0** |
| **第二轮**：`job_etl_task_ctrl` | 删我在 `toggle` 复验时造的那一行 | 表内剩余 1 行 `etl_lab`（**工程师 20:08 造的，不是我的，未动**） |
| **第二轮**：`research_variable_def` 遗留 1 行（`502227`，上一轮 D-02 取证用） | 软删 | 活跃 → **0** |
| **第三轮**：账号 `qa7.acl`、课题 `PRJ-…019`、数据集 `DS-…011/012` + 两张快照表 + ACL 行（id 16/17）+ 20:47 之后的通知行 | 软删 + `DROP TABLE` + ACL **物理删** | 五类逐项核对 → **全 0** |
| **第四轮**：数据集 `DS-20261120-013` + 快照表 `research_ds_ds20261120013_20261120210051` + ACL 行（id 22，测完的 EDIT 行） | 软删 + `DROP TABLE` + ACL **物理删** | `research_dataset` 活跃 **0**、`research_dataset_acl` 该键 **0**、快照表已不存在 |
| **第四轮（UI）**：课题 `PRJ-20261120-020`（`QA7-UI计划展示`，为 `plan_date` 三态取证建）+ 它的 2 条计划日期 | API 删除 | `del_flag=1`（`{"projectCode":"PRJ-20261120-020","deleted":1}`）；活跃课题名 `QA7-%` → **0** |
| **收尾顺手清**：`research_dataset_acl` id=5（`DS-20261120-008` 已于第一轮删除，但这行 `del_flag` 仍是 `0`） | 软删（`del_by=admin`，**用真实登录名，不用 `qa-final` 这种标签**——审计字段里出现非账号值，将来排查会当脏数据） | 现存活行 3 条：id=2（`qa3.acl EXPORT@004`）、id=4（`qa4.viewer READ@007`）、id=21（`qa6.viewer READ@004`）——**这三条是 lead 留的演示数据，不是我的残留**；**未记为缺陷**——删数据集是级联软删 ACL 的（`DatasetBuilderService.java:806-819`），我没能复现"不级联"，只按脏数据清掉 |
| **非我造的、也不算残留**：`research_project_member` 的 `qa6.viewer@PRJ-20261120-018`（`id=22`，PI，`del_flag=0`）与上面 ACL 的 `id=21`，都是 **lead 验 D-05/D-04 时留的演示数据**；`22:00` 我在最终包上把 `id=21` 从 `del_flag=1` 复活成 `READ/del_flag=0` 后**没有再撤销**，按 lead 要求留作演示。另有 6 行 `PRJ-20261120-018#qa6.viewer` 通知（`id=138–143`）同样不是我造的，按 `biz_code` 口径**一行未动** | — | 这三处都在「零残留」清单之外，单独列出以免被当成残留或被我误清 |
| 种子数据 / `T2-`·`T3-` 他人数据 | **未触碰** | — |

---

## 6. 未覆盖与遗留

| 项 | 状态 | 原因 |
|---|---|---|
| 浏览器里"点下去"的那些动作：O3 的**代理超时分支**、变量页「上下两处覆盖名」、越权告警在通知页的样子、回执按钮点击后 `ack_flag` 0→1 | **未验证 / 静态核对** | 见 §2.18：工作台 `plan_date`、回执按钮**可见性**、ETL 页、变量页都已实测；剩下四项缺的是**能造 504 的反向代理**、**一条可用的变量覆盖行**、**一条属于我的越权告警**（我自己那两条 20:06 的已清）、以及**一条属于我的待回执消息**（库里那两条待确认是别人 21:02 的演示数据，点了会改掉他的演示状态）。回执按钮的**接线**已核（两个页面同打 `POST /api/notify/{id}/ack`），该端点行为在批次 1 T5 实测过 |
| DM 侧任何实机结论 | **未验证** | 无 DM 实例；`deploy/sql/dm/` 的结论只在《QA_脚本一致性审查.md》，且均标注为文本推断 |
| H5 高级搜索 | **未验证** | 产品经理档位仍是「待回填」（HM-05），实现状态未定，不编造结论 |
| N4 四语义中的「免打扰」「低于级别」两条 | **未重跑** | 批次 1 T3/T4 已实测通过；本轮只侧证了「渠道未实现」「无邮箱」两条 SKIPPED |

---

## 6′ 交付说明（这四条请写进验收演示脚本，不要只放报告里）

1. **里程碑扫描不能两个人同时点。** `MilestoneScanner.scan()` 没有 tenant / 创建人过滤，是**全局扫描**；`NotifyEngine.isDuplicate()` 又是「先查后插」非原子。验收当天两人在两个页面各点一次「扫描里程碑」，会互相污染 `due/overdue/emitted` 计数，现场看起来像"扫描重复发送"。**前置条件：演示期间只允许一个人触发扫描，且触发前先约定由谁看计数。**
2. **"支持 Oracle / SQL Server"这句话不能说。** 运行时只有 MySQL/MariaDB 与达梦适配，其余 9 种是「仅配置留档」（`runtimeSupported` 字段已标注）。
3. **演示数据集授权时，请用「挂了课题、且该课题至少有一名成员」的数据集。** `UserService.datasetAccess()` 对「未挂课题」直接 `return "READ"`（`:630`）、对「课题没有成员」也 `return "READ"`（`:668-676`）——这是既定的降级原则，但演示时若用这类数据集，会出现「我没给他权限他也能看」「撤了还能看」，现场必被当成 bug 记。**这条比前两条更容易在演示中翻车，因为它看起来完全像一个权限漏洞。**
4. **用 curl 造课题数据时，字段名必须是 `ownerName`（不是 `owner`，也不是 `pi`）。** 传错的字段会被静默忽略：接口照样 **200、建题成功**，但 `owner_name` 落成 NULL，列表页「负责人」显示 `—`。后果不是报错，而是**这条课题的里程碑 `@owner` 兜底永远解析不出人**——如果演示脚本第 12 步是「故意用错 owner 做反向演示」，字段名写错会让你看到「负责人 —」而不是「负责人 qa7.nobody」，看起来像另一个 bug。（我建 `PRJ-20261120-020` 时就是这么踩的，见 §2.18。）

---

## 7. 复现命令

```bash
# 起实例（只用 2015；先删再 cp，避免 cp 到 repackage 中途的瘦包）
# 注意：这里是 nohup 的写法。裸 `&` 在本验证机上会随会话结束被回收（端口直接 000），
#      甲方部署更不能裸 `&` —— 关终端即停服，交 systemd 或 nohup。
rm -f target/app-qa.jar && cp target/app.jar target/app-qa.jar
sha256sum target/app-qa.jar                      # 与 target/app.jar 必须一致
nohup java -jar target/app-qa.jar --server.port=2015 > target/qa-final.log 2>&1 &

# 登录（admin 口令由 install.sh 设置，此处为本机实测值）
curl -s --noproxy '*' -c cj.txt -X POST http://127.0.0.1:2015/api/auth/login \
  -H 'Content-Type: application/json' -d '{"username":"admin","password":"…"}'

# SMTP 桩（邮件四态；听 127.0.0.1:2525，可切 ok/550，同时记会话日志与连接计数）
python target/qa-work5/smtp_sink.py 2525 ok   target/qa-work5/smtp.log
python target/qa-work5/smtp_sink.py 2525 550  target/qa-work5/smtp2.log
cat target/qa-work5/smtp.log.count               # 连接计数：演练态必须不变

# G 组：按 send_detail 的 [RULE-xxx] 前缀归属（表里没有 event_type 列！）
# SELECT SUBSTRING_INDEX(SUBSTRING_INDEX(send_detail,'[',-1),']',1) rc, COUNT(*)
#   FROM job_notify_message WHERE del_flag='0' GROUP BY 1;

# N5 故障注入（验证完必须还原表名）
# RENAME TABLE zing_ccr_db_prod.job_notify_message TO …_qa7bak;   → 连打 5 次 403
# RENAME TABLE …_qa7bak TO zing_ccr_db_prod.job_notify_message;

# ACL 五步（D-04 回归；第 ② 步"同级别重复授权"是 20:46 那版改法必须验的路径）
curl -s --noproxy '*' -b cj.txt -X POST http://127.0.0.1:2015/api/datasets/DS-…/acl \
  -H 'Content-Type: application/json' -d '{"granteeType":"USER","grantee":"admin","accessLevel":"READ"}'   # ① 首次
# ② 原样再发一次（级别不变 → UPDATE 内容没变 → affected rows=0，旧改法会误判成"不存在"）
curl -s --noproxy '*' -b cj.txt -X POST http://127.0.0.1:2015/api/datasets/DS-…/acl \
  -H 'Content-Type: application/json' -d '{"granteeType":"USER","grantee":"admin","accessLevel":"READ"}'
curl -s --noproxy '*' -b cj.txt -X POST http://127.0.0.1:2015/api/datasets/DS-…/acl \
  -H 'Content-Type: application/json' -d '{"granteeType":"USER","grantee":"admin","accessLevel":"EXPORT"}' # ③ 改档
curl -s --noproxy '*' -b cj.txt -X DELETE \
  'http://127.0.0.1:2015/api/datasets/DS-…/acl?granteeType=USER&grantee=admin'                          # ④ 撤销
curl -s --noproxy '*' -b cj.txt -X POST http://127.0.0.1:2015/api/datasets/DS-…/acl \
  -H 'Content-Type: application/json' -d '{"granteeType":"USER","grantee":"admin","accessLevel":"EDIT"}'   # ⑤ 再授
# 判据：任何一步都不许出现 Duplicate entry；库里该键恒 1 行

# 五项工程检查
node tools/check-all.js && node tools/pack.js --check-jar

# 交付包本体校验（旁挂 .sha256 里只有文件名，所以必须 cd 进 dist 再 -c）
cd dist && sha256sum -c zing-ccr-platform-v1.4.0.zip.sha256      # → zing-ccr-platform-v1.4.0.zip: OK

# 清单表数核对（KEY_TOTAL=44，逐表比对 44 项缺失数必须为 0）
grep -n "KEY_TOTAL" deploy/install.sh
```
