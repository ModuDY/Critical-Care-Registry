# QA 批次 1（P0）定向回归报告

- 回归人：QA 工程师 严过关（Edward）
- 时间：2026-11-20 18:00 – 18:03（Asia/Shanghai）
- 被测包：`target/app.jar`（31,768,684 B，17:59 完成 repackage；回归用副本 `target/app-qa.jar`，SHA-256 前 32 位 `7a99d0d6b185926838fc71f930872fb2`）
- 实例：`java -jar target/app-qa.jar --server.port=2015`（PID 27700，日志 `target/qa-regress.log`）；**全程未使用 2005**
- 数据：真实 MariaDB `<内网测试库>:23306 / zing_ccr_db_prod`；测试数据全部 `QA1-` / `qa1.` 前缀，回归后已清理
- 回归范围（按 team-lead 指定）：D1 两种入参 + T1–T7 + 工程师本轮修改的并发/事务/DRY_RUN 项

## 1. 结论

**通过。批次 1（P0）可以进入下一阶段。**

上一轮的 1 个阻断（空 `targetRoles` → 500）与 1 个一般级 XSS 缺口均已修复并实测通过；T1–T7 全部通过；本轮新增的事务修复在 4 并发首存下实测 4×200 且库内仅 1 行；DRY_RUN 计数已与真实发送拆分。

唯一未做动态验证的是「偏好表不可读 → 外发抑制」——需要在与工程师 2005 共享的库上 `RENAME TABLE`，风险高于收益，已做代码审查确认（见 §4）。

## 2. D1 修复验证（阻断项）

| 用例 | 请求 | 实际输出 | 结论 |
|---|---|---|---|
| D1-a 不传 `targetRoles` | `POST /api/home/content`，body 无 `targetRoles` | `{"ok":true,"message":"已保存运营内容：HC-20261120-009","contentCode":"HC-20261120-009"}`，HTTP 200；DB `target_roles=NULL` | 通过 |
| D1-b `targetRoles:[]` | 同上，`"targetRoles":[]` | `{"ok":true,"message":"…HC-20261120-010"}`，HTTP 200；DB `target_roles=NULL` | 通过 |
| D2 标题 XSS | `title="<script>alert(1)</script>"` | `{"ok":false,"message":"标题只支持纯文本，不要填 HTML 标签"}`，HTTP 200 | 通过 |
| null=全员可见 | RA 账号 `GET /api/home/content` | `['QA1-D1-缺省角色','QA1-D1-空数组','首页已支持个性化']` | 通过 |
| 过期下线 | 把 `HC-009` 改为 `2026-11-18 → 2026-11-19` 后 RA 再取 | `HTTP=200`，`['QA1-D1-空数组','首页已支持个性化']`，`degraded=false` | 通过 |

## 3. T1–T7 回归

| 编号 | 用例 | 实际输出（关键证据） | 结论 |
|---|---|---|---|
| T1 | `ETL_FAILED` 投递 | `{"site":1,"sms":0,"skipped":1,"smsDryRun":0}`；DB `id=29 SITE SENT need_ack=1`、`id=30 SMS SKIPPED`，明细字节 `E697A0E6898BE69CBAE58FB7`=“无手机号” | 通过 |
| T2 | 30 分钟去重 | 第二次 `skippedRules=1`，`note="…命中去重窗口（30 分钟）"`；该 bizCode 仍 2 行 | 通过 |
| T3 | 关短信后触发 | 偏好保存 ok；触发 `{"site":1,"sms":0,"skipped":0}`；DB 仅 `SITE/SENT ×1`，无 SMS 行 | 通过 |
| T4 | 免打扰（00:00–23:59） | `id=32 SITE SENT`、`id=33 SMS SKIPPED`，明细 `E5858DE68993E689B0E697B6E6AEB5`=“免打扰时段” | 通过 |
| T5 | 回执 + 幂等 | 首次 `{"ok":true,"ackBy":"admin"}`；二次 `{"ok":false,"message":"…已被确认过"}`；DB `id=32 need_ack=1 ack_flag=1 read_flag=1`；审计 `NOTIFY_ACK/32/SUCCESS` + `FAILED` | 通过 |
| T6 | 检索条件删后同名再存 | 保存 `S-…005` → 列表可见 → 删除后空 → 同名再存 `S-…006`；`search_name='QA1-R-S1'` 仅 1 行（`del_flag=0`） | 通过 |
| T7 | 置顶顺序反转 | 置顶 `[B,A]` → 返回 `[(…009,pinned),(…008,pinned),…]`；置顶 `[A,B]` → `[(…008),(…009),…]` | 通过 |

## 4. 本轮新增修复的针对性验证

| 项 | 验证方式 | 实际输出 | 结论 |
|---|---|---|---|
| 并发首存通知偏好 | 新账号 `qa1.reg`（无既有行），4 个并发 `PUT /api/notify/prefs` | 4 × `{"ok":true}` / HTTP 200；`job_notify_pref` 仍 **1 行** | 通过 |
| 并发首存首页偏好 | 同一新账号，4 个并发 `PUT /api/home/prefs` | 4 × `{"ok":true}` / HTTP 200；`job_home_pref` 仍 **1 行** | 通过 |
| 检索条件默认唯一（顺序） | 连续两条 `isDefault=true` | `is_default='1'` 计数 = **1** | 通过 |
| 检索条件默认唯一（并发） | 两条并发 `isDefault=true`（不同名） | 本次结果 `C1=0, C2=1`，仍只有 1 条默认 | 通过（见 §5 残余风险） |
| DRY_RUN 计数拆分 | 有手机号账号 + SMS 规则触发 | `{"sms":0,"smsDryRun":1,"note":"演练模式（未真实外发）…"}`；DB `send_status=DRY_RUN`，明细“演练未外发 → 138****5678” | 通过 |
| 偏好不可读 fail-closed | 未动态执行（避免共享库 `RENAME TABLE`）；代码审查 | `NotifyPrefService.load` 捕获后 `log.warn` + `Pref.unreadable()`；`NotifyEngine.deliver:451-455` 对非 SITE 渠道落 `SKIPPED("通知偏好不可读，已抑制外发")`，SITE 不受影响 | 代码审查通过，**动态未验证** |

## 5. 残余风险与观察（不阻断）

1. **并发 `isDefault` 的理论窗口**：两条事务各自“插入自己为默认 → 清除同组其他默认”。如果 T1 插入 A、T2 插入 B 之后，两边都以“当前读”执行清除，理论上可能把两条都清成 0。本次 2 并发实测结果为 1 条默认（未复现为 0），且该场景不是批次 1 的验收项；若要彻底消除，需对 `(username, search_type, is_default='1')` 做唯一约束或应用层锁。列此备查。
2. **打包曾短暂产出瘦包**：17:58 时 `target/app.jar` 只有 1,663,031 B 且无 `Main-Class`/`BOOT-INF`，17:59 才被 repackage 成 31,768,684 B 的可执行包。我第一次复制时拿到的就是瘦包，已重新复制并校验 `Main-Class: org.springframework.boot.loader.launch.JarLauncher` 后才启动。**不是产品缺陷**，但交付/部署脚本应校验最终产物含 `BOOT-INF`，避免把瘦包发出去。
3. 前端版本号 5.5 / 5.4 的差异按 team-lead 要求未计为缺陷。

## 6. 清理确认

```sql
-- 清理后
QA1 活跃残留：msgs=0  searches=0  contents=0  rules=0  projects=0  users=0
偏好表 job_notify_pref / job_home_pref：admin / qa1.* 均无行
种子对照：active_users=1  active_content=1  active_projects=1  active_rules=6  active_searches=0
```

- 通过 API 软删：运营内容 `HC-20261120-009/010`、规则 `RULE-20261120-004`、课题 `PRJ-20261120-008/009`；
- 通过 SQL 软删：`job_notify_message` 中 `biz_code LIKE 'QA1-%'`（6 行）、`job_home_saved_search` 中 `search_name LIKE 'QA1%'`（5 行）、账号 `qa1.%`（`qa1.reg` / `qa1.mobile`）；
- 物理删除我创建的偏好行（`admin` / `qa1.reg` / `qa1.mobile`），恢复基线 0 行；
- **未触碰任何 `T2-` 数据**：所有清理 SQL 的条件均限定 `QA1-` / `qa1.`；
- 2015 实例已停止（端口无监听），2005 全程未连接、未启动、未发请求。
