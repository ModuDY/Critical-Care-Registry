# QA 批次 1 新增代码 · 静态排查报告

- 排查人：QA 工程师 严过关（Edward）
- 时间：2026-11-20
- 方式：只读静态审查（未修改任何源码、未启动实例、未连库）
- 范围（严格限定 4 个文件）：
  - `src/main/java/com/ccr/web/home/HomeService.java`（1014 行）
  - `src/main/java/com/ccr/web/home/HomeRecommendation.java`（141 行）
  - `src/main/java/com/ccr/web/notify/NotifyEngine.java`（700 行）
  - `src/main/java/com/ccr/web/notify/NotifyPrefService.java`（317 行）
  必要时只读查看了调用它们的 `HomeController` / `NotifyController` 以确认鉴权位置（未计入排查范围，仅作判据）。

**结论摘要**：发现 1 个阻断级空值链（即已提报的 D1，源码尚未修复）、1 个严重级静默降级（免打扰偏好读失败被 `log.debug` 吞掉）、5 个一般级问题（静默吞异常 2 处、无事务多写 3 处）、4 条建议。未发现 SQL 注入；写接口的后端鉴权完整，除两处按显示名匹配的可见性边界外无越权。

---

## 1. 同类空值链式调用

先固化 6 个工具方法的空值契约（`HomeService`）：

| 方法 | 行号 | 空值行为 |
|---|---|---|
| `joinCsv` | 919-921 | **list 为 null 或 empty 时返回 null** |
| `pickList` | 891-904 | 恒返回 `List`（非 null） |
| `trim` | 939-941 | 入参 null 返回 null（透传） |
| `str` | 927-937 | 入参 null 返回 null（透传） |
| `tsOrNull` | 973-989 | 空串/非法格式返回 null |
| `num` | 962-971 | 恒返回 int（有默认值） |

逐个核对所有链式解引用点（`.toUpperCase()` / `.trim()` / `.substring()` / `.compareTo()`）：

| 文件:行号 | 问题 | 触发条件 / 后果 | 严重度 |
|---|---|---|---|
| `HomeService.java:404` | `joinCsv(pickList(...)).toUpperCase()`——`joinCsv` 空列表返回 null，直接解引用 | 请求不传 `targetRoles` 或传 `[]`（管理页“面向角色留空=所有人”的默认操作）→ NPE → POST/PUT `/api/home/content` HTTP 500。**且该行位于 408 行 `try` 之外，异常不会被 `saveContent` 的 catch 转成 `{ok:false}`** | 阻断（同动态报告 D1，源码仍未修复） |
| `HomeService.java:380` | `coalesce(trim(str(body,"contentType")), "ANNOUNCE").toUpperCase()` | 安全：`coalesce` 的兜底值是非空常量 | 无问题（已核对） |
| `NotifyEngine.java:157` | `coalesce(str(rule.get("level")), "INFO").toUpperCase()` | 安全：同上 | 无问题（已核对） |
| `HomeService.java:533-537` | `String.valueOf(b.get("lastActiveTime"))` 把 null 变成字面量 `"null"`，再参与倒序比较 | 当课题的 `update_time`/`last_build_time`/`create_time` **三者全为 null** 时，`"null"` 字符序大于 `"2026-…"`，该课题会被排到“最近活跃”列表**最前面**。正常新建/更新过的课题不会命中，属历史脏数据场景 | 建议 |

其余 `str(...)` / `ts(...)` 结果均只用于 `Map.put` 或经 `nullToEmpty` / `coalesce` / `later` 处理；`pinnedRaw instanceof List` 做了类型判断；`order.indexOf` 的取值集合与 `pinned` 同源，不会得到 -1 参与排序。`HomeRecommendation` 内部对 `candidates`、`myProjectCodes`、`myTopicCodes`、`myOwnerNames`、`topicCodes`、`lastActiveTime` 全部做了 null 判断，未发现空值链。

---

## 2. 越权与 SQL 拼接

### 2.1 鉴权（结论：写接口后端校验完整）

- 运营内容 4 个写接口（`POST /content`、`PUT /content/{code}`、`DELETE /content/{code}`、`GET /content/all`）在 `HomeController:83-121` 全部先 `requireAdmin(req)`（`HomeController:183-190`，基于 `RolePolicy.Capability.USER_MANAGE`），只靠前端隐藏按钮的情况不存在。
- 偏好与检索条件接口不判 ADMIN，但服务层全部以**会话 username** 为条件，未接受 body 中的 username 覆盖：
  - `savePrefs`：`HomeController:60-69` → `HomeService:134,174-187`（`WHERE username = ?` 传会话用户）；
  - `saveSearch`：`HomeService:694,714-740`（INSERT 的 username 取会话用户）；
  - `updateSearch` / `deleteSearch`：`HomeService:758-803, 811-821`（`WHERE search_code = ? AND username = ?`）。传入他人的 `search_code` 会命中 0 行并返回“不存在或不属于当前账号”，无 IDOR。
- 通知偏好与回执同理：`NotifyController.savePrefs` 用 `s.user()`；`ack` 的 SQL 带 `receiver = 当前用户`（属 `NotifyService`，不在本次范围，仅确认调用契约）。

### 2.2 SQL 拼接（结论：未发现注入）

- 所有用户可控值均走 `?` 占位：`contentAll(type)` 的 `content_type = ?`（`HomeService:317-319`）；`searches(type)` 的 `search_type = ?`（`HomeService:658-660`）；`content(role)` 的角色匹配参数 `"%,"+role+",%"` 也是 `?`（`HomeService:263`）；`contentCode`/`id` 均以 `?` 传入（`HomeService:420-443`、`NotifyEngine:512-518`）。
- 唯一的字符串拼接是**表名/列名/前缀**：`HomeService.nextCode(j, table, column, prefix)`（852-867）与 `NotifyEngine.nextMsgCode` 的 `head`（529-544）。前者的三个实参全部是代码内常量（`"job_home_content","content_code","HC-"` 等），不来自请求；后者 `head` 由 `LocalDate` 生成。**不构成注入面**。

### 2.3 越权/可见性边界

| 文件:行号 | 问题 | 触发条件 / 后果 | 严重度 |
|---|---|---|---|
| `HomeController.java:80` + `HomeService.java:260-263` | 运营内容角色过滤使用**原始 role 字符串**，未走 `RolePolicy.normalize` | 历史账号 `role='RESEARCHER'` 在其他入口被归一化为 `RA` 并享有 RA 权限，但这里用 `"RESEARCHER"` 去匹配 `target_roles`。管理员发布“面向 RA”的公告后，**旧 RESEARCHER 账号看不到**（功能缺失，非越权） | 一般 |
| `HomeService.java:482-497`、`579-581` | “我的课题/推荐”用 `p.owner_name = username OR p.owner_name = displayName` 判定归属，而 `owner_name` 是**显示名** | 两个账号 `display_name` 相同（如都叫“张伟”）时，会互相看到对方负责的课题。属按显示名建模的固有代价，但当显示名不唯一时是真实的越权可见 | 建议 |

---

## 3. 降级吞异常

| 文件:行号 | 问题 | 触发条件 / 后果 | 严重度 |
|---|---|---|---|
| `NotifyPrefService.java:86-90` | `load()` 捕获 `Exception` 后**只 `log.debug`**，然后返回 `Pref.defaults`（全渠道开、INFO、无免打扰） | 偏好表存在但查询失败（列名写错、权限不足、连接抖动）时，用户配置的**免打扰与级别下限被静默忽略**；`config/application.yml` 的 `com.ccr` 级别是 `INFO`，`debug` **不会落日志**，现场完全无痕。表现是“设了免打扰，半夜仍然外发”。当前 SMS 为 `dry_run=1` 掩盖了外发后果，网关接入后升级为严重 | 严重 |
| `HomeService.java:827-836` | `displayNameOf()` `catch (Exception)` 后 `return null`，**不打任何日志** | 读取 `job_sys_user.display_name` 失败时，非管理员的“我的课题”会退化为只按 `p.owner_name = username` 匹配。若 `owner_name` 存的是显示名，用户自己负责的课题会**从列表消失**，而响应仍是 `degraded:false`，无任何提示 | 一般 |
| `HomeService.java:109-118 / 224-229 / 289-294 / 343-348 / 544-548 / 627-631 / 675-680` | 7 个读方法统一 `catch (Exception)` → `degraded:true`，并把原因**固定写成“请确认 033_home.sql 已执行”** | 任何非缺表错误（列名拼错、权限不足、数据超长、甚至本类内部的 NPE/ClassCastException）都会被报告成“表没建”。运维会去重跑脚本，而真实错误被掩盖；接口仍 200 + 空数据。例：`projects()` 的子查询依赖 `research_dataset`，该表缺失时报的却是“课题表不可读…（请确认 015/027）”。**`(List<?>) cur.get(...)` 这类强转若抛 ClassCastException，也会被吞成“表不可读”** | 一般 |
| `NotifyEngine.java:402-411` | `loadContacts()` 捕获 `DataAccessException` 后按“无联系方式”处理 | `mobile/email` 列缺失或查询失败时，所有短信行落 `SKIPPED:'无手机号'`。真实原因是“联系方式读不到”，给运维/用户的结论却是“用户没填手机号”，排查方向被带偏。注释承认这是刻意取舍，故不升为一般 | 建议 |
| `NotifyEngine.java:638-641` | `enrichVars()` 捕获 `DataAccessException` 后仅 `log.debug` | 模板变量补名失败时通知照发，正文保留 `#projectName#` 占位符（设计已声明这是预期行为），影响观感不影响送达 | 建议（可接受） |

补充说明：`NotifyEngine.emit` 的 `catch (Exception)`（205-211）只影响通知本身，返回 `degraded:true`，不向业务抛，符合红线，**不列为缺陷**。

---

## 4. 事务边界

范围内 **没有任何 `@Transactional` / `TransactionTemplate`**（已 grep 确认）。`JdbcTemplate` 无事务时为每条语句自动提交，因此下列“先 UPDATE 再 INSERT/再清默认”的写法在中途失败或并发时会留下半成品。

| 文件:行号 | 问题 | 触发条件 / 后果 | 严重度 |
|---|---|---|---|
| `HomeService.java:174-187` | `savePrefs`：`UPDATE` 0 行后 `INSERT`，两语句无事务，且**整段没有 try/catch** | 同一用户首次保存偏好时并发双击/重试：两个请求都 `UPDATE` 到 0 行，随后都 `INSERT`，第二个撞 `uq_job_home_pref_username` → `DuplicateKeyException` 未被捕获 → **HTTP 500**（而不是 `{ok:false}`）。任何其他 DB 异常也同样以 500 暴露 | 一般 |
| `HomeService.java:713-748` | `saveSearch`：复活/新增一条 → 再 `UPDATE` 清同组其他 `is_default`，多语句无事务（虽整体有 catch 返回 `fail`） | 新增/复活成功、清默认失败（锁超时、连接中断）时，该用户同类型下会留下**两条 `is_default='1'`**；之后“默认条件”取哪条取决于查询顺序。catch 只把错误返回给本次请求，已提交的前半段不会回滚 | 一般 |
| `NotifyPrefService.java:170-184` | `save`：`UPDATE` 0 行后 `INSERT`，无事务、无 try/catch | 与 `savePrefs` 同型：首次保存并发时撞 `uq_job_notify_pref_username` → `DuplicateKeyException` 冒到 Controller → **HTTP 500** | 一般 |

关于“偏好 + 审计”两表：`HomeController`/`NotifyController` 先写业务表、再调 `AuditService.write`，而 `AuditService.write:97-100` 对 `SQLException` **记 ERROR 后吞掉**。因此不会出现“审计失败导致业务 500”，但会出现“业务已成功、审计缺失”。这是 `AuditService` 类注释明确声明的设计取舍（审计为旁路证据），**不列为缺陷**，仅提示运维需从日志补齐。

---

## 5. 本轮未发现问题的检查项（避免误以为漏查）

- `HomeRecommendation` 全为纯函数，入参/候选字段均有 null 与空列表保护，排序含 `projectCode` 兜底，未发现 NPE 或不确定顺序。
- `NotifyEngine` 的 SQL 全部参数化；去重、收件人解析、模板渲染、落库重试的 null 路径均已有兜底（`hit` 判空、`result == null` 兜底、`clip/detail` 判空）。
- `NotifyPrefService` 的 `inQuietHours` 对 null/非法 HH:mm 均返回 false（宁可多发不静默），`Pref.channelEnabled` 对未知渠道返回 true 并最终落 `SKIPPED:'渠道未实现'`，逻辑自洽。
- 写接口没有“只靠前端隐藏按钮”的入口；四个文件的用户可控入参未发现字符串拼接进 SQL。

---

## 6. 建议的修复优先级（供工程师合并批次 2 前处理）

1. **阻断**：`HomeService:404` 空值归一（`joinCsv` 空列表返回 `""`，或调用处 `coalesce(..., "")` 后再 uppercase）——与动态报告 D1 同一处。
2. **严重**：`NotifyPrefService.load` 的 catch 至少 `log.warn`，并考虑在响应/投递明细中标记“偏好读取失败，按默认值发送”；不要让免打扰静默失效。
3. **一般**：`savePrefs` / `NotifyPrefService.save` 的 UPSERT 加 try/catch（或 `@Transactional` + 唯一键冲突转 `fail`）；`saveSearch` 的多语句加事务；`displayNameOf` 至少 `log.warn`；降级 note 不要再断言“某个脚本没跑”。
4. **建议**：`content()` 用 `RolePolicy.normalize(role)` 后再匹配；`rest.sort` 用 `nullToEmpty` 而不是 `String.valueOf`；`loadContacts` 失败时在明细里区分“读不到联系方式”与“无手机号”。
