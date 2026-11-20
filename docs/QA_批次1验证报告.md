# QA 批次 1（P0）独立验证报告

- 验证人：QA 工程师 严过关（Edward）
- 验证时间：2026-11-20 17:13 – 17:22（Asia/Shanghai）
- 被测构建：`target/app.jar`（复制为 `target/app-qa.jar` 后独立启动，未重新构建）
- 验证实例：`java -jar target/app-qa.jar --server.port=2015`，日志 `target/qa.log` / `target/qa2.log`
- 数据库：真实 MariaDB `<内网测试库>:23306 / zing_ccr_db_prod`
- 约束遵守：未运行任何 `mvn` 命令、未修改任何源码、未使用 2005 端口；所有请求 `--noproxy '*'` 打 2015 端口。

---

## 1. 结论

**不通过。**

**阻断项 1 条**：`HomeService.saveContent()` 在「面向角色」为空（含未传、传空数组）时对 `joinCsv()` 的 `null` 返回值调用 `.toUpperCase()`，抛 NPE，接口返回 **HTTP 500**。这恰好是「建一条全员可见公告」的主路径——管理页 `admin.html` 的「面向角色」留空即表示“所有人”，默认操作必然 500。因此「运营内容新建 → 生效期可见 → 过期下线」这条 P0 验收链路的**新建入口不可用**。

除此之外，通知引擎、去重、渠道开关、免打扰留痕、回执幂等、检索条件“删后同名再存”、置顶顺序反转均按预期工作；权限隔离与 fail-safe 设计经代码审查与实际调用确认成立。

---

## 2. 用例表

| 编号 | 用例 | 预期 | 实际输出（关键字段 / SQL 行） | 结论 |
|---|---|---|---|---|
| T1 | `POST /api/notify/emit-test` 触发 `ETL_FAILED` | 新增 `channel='SITE'、send_status='SENT'` 行 | 响应 `{"rules":1,"receivers":1,"site":1,"sms":0,"skipped":1}`；DB：`id=12 SITE URGENT SENT need_ack=1`、`id=13 SMS URGENT SKIPPED detail='[RULE-ETL-FAILED] 无手机号'` | 通过 |
| T2 | 同 `biz_code` 30 分钟内再触发 | 不新增消息行 | 响应 `skippedRules=1`，`note="规则 RULE-ETL-FAILED 命中去重窗口（30 分钟）"`；`SELECT COUNT(*) … biz_code='QA1-EMIT-1'` 仍为 **2** | 通过 |
| T3 | `PUT /api/notify/prefs` 关闭短信后触发 | 不产生 SMS 行（不是生成后标 SKIPPED） | 偏好保存 `{"ok":true}`；触发 `{"site":1,"sms":0,"skipped":0}`；DB `GROUP BY channel` 只有 `SITE/SENT ×1`，**无任何 SMS 行** | 通过 |
| T4 | 免打扰时段覆盖当前时刻后触发 | SITE=SENT；SMS=SKIPPED 且明细含“免打扰” | `id=15 SITE SENT`；`id=16 SMS SKIPPED`，`send_detail` 原始字节 `…E5858DE68993E689B0E697B6E6AEB5` = “免打扰时段” | 通过 |
| T5 | URGENT 消息回执 + 重复 ack | `need_ack=1`；首次 ack 置 `ack_flag=1` 并写审计；重复 ack 失败 | `id=15 need_ack=1`；首次 `{"ok":true,"ackBy":"admin","ackTime":"2026-11-20 17:14:48"}`，DB `ack_flag=1, ack_by=admin, read_flag=1`；二次 `{"ok":false,"message":"…已被确认过"}`；`job_audit_log` 出现 `NOTIFY_ACK / 15 / SUCCESS` 与随后 `FAILED` 两行 | 通过 |
| T6 | 保存检索条件 → 列表可查 → 删除消失 → 同名再保存 | 再保存成功，库内仍只有 1 行 | 首次 `S-20261120-001`；`GET ?type=cohort` 返回 1 条；删除后返回 `rows:[]`；同名再存返回 `S-20261120-002`；`SELECT … WHERE search_name='QA1-S1'` → **1 行（id=2, del_flag=0）** | 通过 |
| T7 | 置顶课题顺序反转 | `GET /api/home/projects` 首项随置顶顺序变化 | 置顶 `[B,A]` → 返回 `[(PRJ-…003,pinned=true),(PRJ-…002,true),…]`；置顶 `[A,B]` → 返回 `[(PRJ-…002,true),(PRJ-…003,true),…]` | 通过 |
| T8 | 管理员建公告（有效期覆盖今天）→ 普通用户可见；改 `effect_end_time` 到昨天后不可见 | 可见 → 不可见，且接口不报错 | **新建（不传 targetRoles，即“所有人”）→ HTTP 500**，见 D1。带 `targetRoles` 绕过后：VIEWER 会话 `GET /api/home/content` 可见 `["QA2-面向只读公告","首页已支持个性化"]`；过期后同会话 `HTTP=200`、`announces=["首页已支持个性化"]`、`degraded=false`；`/content/all` 显示 `state="已过期"` | **失败（新建主路径 500）**；过期下线子逻辑本身通过 |
| X1 | `emit` fail-safe：未知事件名 | 不抛异常、不 5xx | `POST emit-test {"eventType":"NOT_A_REAL_EVENT"}` → `HTTP 200`，`{"ok":false,…,"note":"未知事件类型：…"}` | 通过 |
| X2 | 去重边界：`dedup_minutes=0` 不去重；`=1` 时阈值内去重、阈值外不去重 | 与注释一致 | dedup=0 同 bizCode 连触两次 → 2 行；dedup=1 阈值内第二次 `skippedRules=1`、仍 1 行；把该行 `create_time` 回拨 2 分钟后重触 → 新行，**2 行** | 通过 |
| X3 | 偏好持久化（重新登录取新 token） | 偏好仍生效 | 新 cookie 下 `GET /api/notify/prefs` 仍为 `quietStart=00:00, quietEnd=23:59, smsEnabled=1`；触发结果仍为 `SITE SENT + SMS SKIPPED` | 通过 |
| X4 | 权限：非 ADMIN 调 `emit-test`、`GET /content/all` | 403 而非 200 | VIEWER 会话两接口均 `HTTP 403`（`该操作限管理员。当前角色：只读`）；`GET /api/notify/rules` 亦 403；无 cookie → `HTTP 401`；VIEWER 对 admin 的消息 `POST /notify/15/ack` → `{"ok":false}`（不能替他人确认） | 通过 |
| X5 | 无手机号收件人触发短信规则 | 该渠道 `SKIPPED:'无手机号'`，不得出现 SENT | admin 无手机号，`ETL_FAILED` 的 SMS 行 `send_status=SKIPPED`、明细“无手机号”，同事件无 SMS/SENT 行；补充正向：给 `qa1.sms` 配手机号且通道 `dry_run=1` → `send_status=DRY_RUN`，明细“演练未外发 → 138****1234”，**不是 SENT** | 通过 |
| X6 | XSS：标题/正文填 `<script>alert(1)</script>` | 拒绝或转义，不能原样落库后渲染 | 正文：`{"ok":false,"message":"正文只支持纯文本，不要填 HTML 标签"}`；标题：**未校验**，落库为 `HEX=3C7363726970743E616C6572742831293C2F7363726970743E`，`GET /api/home/content` 原样返回该字符串（现有三处前端均用 `CCR.escape` 渲染，当前未直接执行） | 部分失败，见 D2 |
| X7 | 新表缺失时降级 | `degraded:true` 且 HTTP 200 | 按要求未删表实测；代码审查确认：`HomeService.prefs/banner/content/contentAll/searches/projects/recommendations`、`NotifyPrefService.get/load`、`NotifyEngine.emit` 均为 `catch → degraded=true + 200`，无 500 分支 | 代码审查通过（未动态验证） |

---

## 3. 独立发现的缺陷

### D1【阻断】运营内容新建/编辑在“面向角色”为空时 NPE → HTTP 500

- 位置：`src/main/java/com/ccr/web/home/HomeService.java:404`
  ```java
  String roles = joinCsv(pickList(body, "targetRoles", List.of())).toUpperCase();
  ```
  `pickList` 返回空列表 → `joinCsv` 返回 `null` → `.toUpperCase()` NPE。
- 影响：`POST /api/home/content` 与 `PUT /api/home/content/{code}` 共用该逻辑。
  1. 管理页 `admin.html` 的“面向角色”留空即代表“所有人”，提交 `targetRoles: []`，**默认操作必 500**；
  2. API 调用方不传 `targetRoles` 同样 500；
  3. 直接后果是 PRD HM-03「新增公告 → 生效期可见 → 失效后自动下线」在**第一步就中断**。
- 复现步骤：
  1. `POST /api/auth/login {"username":"admin","password":"zing@123"}`；
  2. `POST /api/home/content`，body：
     ```json
     {"contentType":"ANNOUNCE","title":"QA1-公告有效","body":"纯文本公告 QA1",
      "effectStart":"2026-11-20 00:00:00","effectEnd":"2026-11-21 00:00:00","sortNo":20}
     ```
     （不传 `targetRoles`，或传 `"targetRoles":[]`）
  3. 实际：
     ```
     HTTP/1.1 500
     {"status":500,"error":"Internal Server Error",
      "message":"Cannot invoke \"String.toUpperCase()\" because the return value of
      \"com.ccr.web.home.HomeService.joinCsv(java.util.List)\" is null",
      "path":"/api/home/content"}
     ```
- 证据：两次独立复现（未传、传空数组），均 500；带 `targetRoles:["ADMIN",…]` 时同一请求 200。
- 根因/修复方向（供工程师参考，本次未改动代码）：对 `joinCsv(...)` 结果做空值归一（空串），或让 `joinCsv` 对空列表返回 `""`；`targetRoles` 为空按 schema 约定存 `NULL`（全员可见）。

### D2【一般】运营内容标题未做纯文本校验，可原样存储 `<script>`（潜在存储型 XSS）

- 位置：`HomeService.java:384-391`，仅对 `body` 做 `indexOf('<')` 拒绝，`title` 只校验非空。
- 证据：
  - 请求 `{"contentType":"ANNOUNCE","title":"<script>alert(1)</script>","body":"xss-title","targetRoles":["ADMIN",…]}` → `{"ok":true,"contentCode":"HC-20261120-003"}`；
  - DB `HEX(title)=3C7363726970743E616C6572742831293C2F7363726970743E`；
  - `GET /api/home/content` 原样返回 `<script>alert(1)</script>`。
- 当前风险受限于前端：`dashboard.html`、`admin.html`、`notify.html` 渲染时均调 `CCR.escape`，所以**现有页面不执行**。但 033 脚本与 PRD 明确「纯文本、不存 HTML」，body 已拒绝而 title 放行属于防线不一致；任何后续页面/导出/第三方消费方若用 `innerHTML` 直出该字段，即变为可用 XSS。
- 建议：title 复用 body 的同一条纯文本校验（或统一做 HTML 转义后再落库），使“纯文本”约束对称。

### D3【建议】`emit` 返回值中的 `sms` 计数把 DRY_RUN 也算作成功

- `NotifyEngine.deliver` 对 `SENT` 与 `DRY_RUN` 同样 `n.sms++`。本次实测 `PACK_FAILED` 触发返回 `"sms":1`，但 DB 实际是 `send_status=DRY_RUN`（未外发）。
- 影响：现场/联调看 `emit-test` 响应会以为“短信已发出”，而短信通道 `dry_run=1` 时并未外发。留痕本身正确（DRY_RUN 有明细），只是响应计数语义容易误读。
- 建议：响应区分 `smsSent` 与 `smsDryRun`，或在 `note` 中显式说明“短信为演练”。

### D4【建议】去重按 `biz_code` 判重时耦合了 `biz_type`，跨调用方可能漏去重

- `isDuplicate` 条件含 `AND (biz_type = ? OR biz_type IS NULL)`。若同一 `bizCode` 被不同 `bizType` 的入口触发（例如 `emit-test` 默认 `SYSTEM`、真实 ETL 传 `ETL`），窗口内不会互相命中。
- 本次 T1/T2 使用同一 `bizType` 时行为正确；真实调用点均固定 `bizType`，风险低，仅作一致性提醒。建议要么只按 `biz_code` 判重，要么在文档中明确“bizCode 需按 bizType 命名空间唯一”。

---

## 4. 代码审查发现（只列真问题）

1. **fail-safe 成立**：`NotifyEngine.emit` 方法体整段 `try/catch(Exception)`，异常只 `log.warn` 并返回 `degraded=true`，不向业务抛。8 个调用点（`PackService` 出包成功、`PackWorker` 出包失败、`EtlScheduler` 的 `emitFailed`/`emitDone`、`DatasetBuilderService`、`DqRunner`、`TopicService`、`UserService`）全部在外层再包一层 `try/catch`，且都未对 `emit` 返回值做“失败即抛”的处理。未发现任何会让出包/抽取/构建失败的 `emit` 分支。
2. **渠道关闭语义正确**：`deliver` 在 `!pref.channelEnabled(channel)` 时 `return`，不落任何行；与 T3 实测一致，未退化成 SKIPPED。
3. **免打扰/级别过滤只作用于非 SITE**：`inQuietHours` 与 `levelRank` 判断均带 `!SiteChannelSender.CODE.equals(channel)`，站内信恒发；`need_ack` 仅在 `URGENT && SITE` 置 1。与设计一致。
4. **降级分支齐全且合理**：首页 6 个读方法、通知偏好 `get/load`、`emit` 均有 `catch → degraded/默认值`，无 500 路径；`loadContacts` 在 `mobile/email` 列缺失时降级为“无联系方式”，不会阻断站内信。
5. **`saveSearch` 的“先复活再报错”写法正确**：唯一键 `(username, search_type, search_name)` 不含 `del_flag` 的坑已按正确方式规避（先 UPDATE 软删行），T6 实测删后同名再存成功且物理仅 1 行。`job_home_pref` / `job_notify_pref` 的 UPSERT 同样先 UPDATE 再 INSERT，逻辑一致。
6. **`ack` 失败也写审计**：Controller 每次 ack 调用都写 `NOTIFY_ACK`（失败写 `FAILED`）。这不算缺陷，但重复点击会产生成对 SUCCESS/FAILED 审计行；若审计量大，可考虑只在成功时写或合并。
7. **`nextMsgCode` 存在并发撞号可能，但已有兜底**：两次并发 COUNT 可能得到相同序号；`insertRow` 第二次尝试改用时间戳编码，通知不会静默丢失。属可接受设计。

---

## 5. 清理确认

测试数据均以 `QA1-` / `QA2-` / `qa1.` / `qa2.` 前缀标识；软删的消息计入 `del_flag='1'`，种子数据未改动。清理后 SQL 结果：

```
active_msgs  active_users  active_content  active_projects  active_rules  active_searches  home_pref  notify_pref
1            1             1               1                6             0                0          0
```

```
active_qa_users  active_qa_content  active_qa_rules
0                0                 0
```

对照基线：验证前 `job_notify_message` 总 2 行（其中 id=2 在我开始前已是 `del_flag='1'`，故活跃 1 行）、活跃用户 1、运营内容 1（种子公告）、课题 1、规则 6、检索条件 0、两张偏好表 0 行；清理后完全一致。

清理明细：
- 规则 `RULE-20261120-001/002/003`、运营内容 `HC-20261120-002/003/004`、检索条件 `S-20261120-002`、课题 `PRJ-20261120-002/003`：均通过 API 软删；
- 通知消息 12 行（`biz_code LIKE 'QA1-%'`）、账号 `qa1.viewer` / `qa1.sms` / `qa2.viewer`：SQL 软删；
- 我创建的 `job_notify_pref`(admin) 与 `job_home_pref`(admin) 两行：已物理删除（基线本无这两行）；
- **`job_audit_log` 中本次验证产生的 42 行审计未删除**——审计按设计不可篡改、用于追溯，且不属业务种子数据。
- QA 实例已停止，2015 端口无监听；2005 端口实例全程未受影响。

---

## 6. 未验证 / 说明

1. **新表缺失降级**：按要求未删表做破坏性验证，仅完成代码审查（见 X7），标注“代码审查通过，未动态验证”。
2. **公告最多 3 条截断**：不在批次 1 交付清单内，本次未覆盖。
3. **真实短信外发**：本版本无网关实现，`dry_run=1` 下按设计落 `DRY_RUN`，不存在“真发”路径，未验证。
4. **首页推荐/横幅/审计导出等相邻功能**：不在本次验证范围。
5. T8 中“把 `effect_end_time` 改到昨天”若保持 `effect_start_time` 为今天 00:00，会被接口的“失效时间必须晚于生效时间”校验拒绝（`{"ok":false,"message":"失效时间必须晚于生效时间"}`）。这是合理校验，不是缺陷；我改用“生效 2 天前 + 失效 1 天前”的合法过期窗口完成了过期下线验证。
