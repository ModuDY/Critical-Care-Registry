# 装机验证作业单：A 院（MariaDB）`install.sh` 一键安装

| 项 | 内容 |
|---|---|
| 作业编号 | OPS-2026-11-02-03 |
| 目标站 | A 院，MariaDB 10.5.6，实例 `read_only=0` / `lower_case_table_names=0` |
| 目标 | **`install.sh` 在真实库上跑通一次**：建表 38 张 → 服务启动 → 健康检查 UP → 7 页可登录 |
| 用到脚本 | `deploy/install.sh`（不是 `run.sh`；本单不含 Docker） |
| 前置 | 已有 `zing_icu_db_prod` / `zing_doctor_db_prod` 只读账号；`zing_ccr_db_prod` **库已建、表未建** |
| 预计耗时 | 首次约 40–60 分钟（含排查） |

> **与 B 院作业单的区别**：那份是「达梦 + Docker + `run.sh`」，本单是「MariaDB + `java -jar` 直连 + `install.sh`」。
> 两份的**验收标准相同**，但启动方式、目录约定、方言取值完全不同，不要混用命令。

> **今天不做的事**：不跑数据装载。原因同 `DBA作业单-观测全量装载.md`：A 院观测 1,812 万行按实测约
> 845 行/秒需 6 小时，必须走夜间窗口。本作业只验证「程序能在这台机器上跑起来」。

---

## 0. 已在本机验证过的部分（不用重复排查）

| 项 | 结果 |
|---|---|
| 单测 | **985 项全过** |
| 仓库门禁 | 4/4 通过（命名、行尾、版本、涉密） |
| `mvn package` | 成功，`target/app.jar` 29.2 MB |
| `install.sh` 语法 | `bash -n` 通过 |
| SQL 拼接校验 | 通过：`SET NAMES` 在首位，1 建库 / **34 建表** / 4 索引，文件间无粘连 |
| 达梦占位符替换 | 通过（`AUTHORIZATION <RESEARCH_RW_USER>` → 实际账号，残留 0） |
| 无库模式启动 | `--deployment.skip-db-checks=true` 启动成功，健康检查 UP |
| 7 页 + 登录 | 未登录 302；登录后 7 页全部 200 |

**没验证过的（本作业要验证的就是这一条）**：`install.sh` 在真实 MariaDB 上把 38 张表真正建出来。
此前所有验证都在「不连库」的前提下完成，`001`→`014` 的执行段**一次都没真实跑过**。

---

## 1. 前置检查（逐条过，缺一条就别往下走）

| # | 检查 | 命令 | 不满足怎么办 |
|---|---|---|---|
| 1 | Java 21 | `java -version` | 脚本会拦。装 OpenJDK 21（低版本报 `UnsupportedClassVersionError`） |
| 2 | 后端产物 | `ls -lh target/app.jar` | 约 29–30 MB。没有就 `mvn -o clean package -DskipTests` |
| 3 | 科研库可连 | `telnet <DB_HOST> 3306` | 先解决网络/防火墙，别指望脚本报得比 telnet 更清楚 |
| 4 | 科研库可写 | 见下方 SQL | 库已建但要确认当前账号能建表 |
| 5 | 库内确实没表 | 见下方 SQL | 若有残留表，**必须先清干净**（脚本不幂等，见 §6） |

**检查 4/5 的 SQL**（在能连库的机器上执行，只读 + 只数表，不改任何数据）：

```sql
-- 4) 当前账号能否在该库建表（返回 1 即可写）
SELECT 1;

-- 5) 该库现有几张表。期望 0；若不是 0，见 §6 的清理步骤
SELECT COUNT(*) AS existing_tables
  FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = 'zing_ccr_db_prod';

-- 附带确认：方言与大小写敏感（脚本按小写裸写表名，此项必须为 0）
SHOW VARIABLES LIKE 'lower_case_table_names';
```

> **为什么必须确认「表数为 0」**：`install.sh` 是 fail-closed 的——探到已有业务表就跳过建表，
> 探不到就停手。若库里有**半成品表**（上次失败留下的），它既不会重跑也不会清空，
> 而是停在要么「跳过」要么「报错」的中间态，后面启动才发现缺表。所以先把状态弄清楚。

---

## 2. 准备参数（一次性填清，避免反复试）

先把这几个值抄到一张纸/一个文件上，**不要边跑边猜**：

| 变量 | 含义 | A 院取值 |
|---|---|---|
| `DB_DIALECT` | 方言 | `mysql` |
| `ICU_URL` | ICU 源库 | `jdbc:mariadb://<HOST>:<PORT>/zing_icu_db_prod?useSsl=false` |
| `ICU_SCHEMA` | ICU 库名 | `zing_icu_db_prod` |
| `DOC_URL` / `DOC_SCHEMA` | 医生站源库 | `jdbc:mariadb://.../zing_doctor_db_prod` |
| `RESEARCH_URL` | 科研库（**会被写**） | `jdbc:mariadb://.../zing_ccr_db_prod` |
| `*_USER` / `*_PWD` | 三类账号口令 | 院方提供 |
| `LIS_*_CODE` | LIS 三项 | **A 院默认已是** `502227` / `502330` / `502338`，不用改 |

> `OBSERVE_SOURCE` 已随代码删除（2026-11），本单不再需要填。
> 5 张模块表统一取 `_record`：实测五张都有业务键唯一键
> `(patient_id, item_code, item_time)`，本身就是当前值；`_history` 缺
> `item_unit` / `del_flag` / `update_time`（observe、measure 只有 10 列）且不是全量。
> 给 A 院算出来的效果与旧口径不同：**不再保留护士改值前的旧值**。
> 若科研上需要改值历史，那要另立「修订层」项目，不能靠改这个开关拿到。

---

## 3. ⚠️ 先处理两个「会挡住第一次运行」的现场状态

这两点是本机核对脚本时发现的真实情况，不是理论风险：

### 3.1 `config/application.yml` 已存在但 url 为空

脚本的规则是 **配置已存在就沿用、绝不覆盖**（避免重装冲掉现场配好的地址）：

```
沿用已有配置 ...（本次不覆盖；如需重配请先备份再删除该文件）
```

所以如果机器上已经躺着一份**url 为空的配置**，它就一直被沿用，第 3 步直接停手：

```
[失败] 无法确定 research 连接串（配置里 datasources.research.url 为空）
```

**处理**：把库地址补进参数文件后**直接重跑**即可。脚本现在会只补那几行 url，
其余手改内容（`deployment.mode`、pool、logging）原样保留，并自动备份一份
`application.yml.bak-<时间戳>`。

想彻底重来时才手工删：

```bash
cd /path/to/zing-ccr
mv config/application.yml config/application.yml.bak-$(date +%Y%m%d%H%M) 2>/dev/null
# 然后跑脚本，它会重新生成一份填好参数的
```

### 3.2 无 `mysql` 客户端时走 JDBC 通道，而它依赖的 class 被 gitignore

本机核对结果：`.gitignore` 里有两条规则同时命中它——

```
.gitignore:5   *.class                  tools/db-init/DbInit.class
.gitignore:30  tools/db-init-classes/   tools/db-init-classes/DbInit.class
```

后果：**如果交付包是按 git 内容打的，包里不会有 `DbInit.class`**。此时
- 机器上有 `javac`（`install.sh` 会现场编译 `DbInit.java`）→ 正常；
- 机器上只有 **JRE（没有 `javac`）** → 三个通道全断，脚本报
  「无任何可用的数据库通道」并退出。

**装机前必须确认**（本作业的关键前置）：

```bash
# 三选一满足即可
command -v mysql   && echo "通道A: 有客户端"
command -v javac   && echo "通道B: 可现场编译 DbInit"
ls tools/db-init/DbInit.class tools/db-init-classes/DbInit.class 2>/dev/null && echo "通道B: 已有 class"
```

> 全都不满足时**先别跑脚本**，直接走 §5 的「DBA 手工建表 + `--skip-db`」路径，
> 那条路不依赖任何数据库客户端。

---

## 4. 一键安装（推荐路径）

### 4.1 首次跑，建议先用 `--no-start` 把库建对

```bash
cd /path/to/zing-ccr

DB_DIALECT=mysql \
ICU_URL="jdbc:mariadb://<HOST>:<PORT>/zing_icu_db_prod?useSsl=false" \
ICU_USER=<ICU_READONLY_USER> ICU_PWD='<口令>' ICU_SCHEMA=zing_icu_db_prod \
DOC_URL="jdbc:mariadb://<HOST>:<PORT>/zing_doctor_db_prod" \
DOC_USER=<DOC_READONLY_USER> DOC_PWD='<口令>' DOC_SCHEMA=zing_doctor_db_prod \
RESEARCH_URL="jdbc:mariadb://<HOST>:<PORT>/zing_ccr_db_prod" \
RESEARCH_USER=<RESEARCH_RW_USER> RESEARCH_PWD='<口令>' \
bash deploy/install.sh --no-start
```

**这一步期望看到的输出**（关键 5 行）：

```
[1/5] 环境检查 ...            → [完成] Java 版本 21 / 后端产物 ... （约 30M）
[2/5] 生成外挂配置与脱敏密钥  → [完成] 已生成配置 ...（mysql 方言）
[3/5] 初始化科研库 ...        → [完成] 建表脚本执行完成
                                [完成] 建表后复核通过（18 张代表性表均存在，17 份脚本都已生效）
[4/5] 已按要求不启动服务
```

> 口令含特殊字符（`@ # $ !`）时**必须用单引号包住**，否则被 shell 解释掉。

### 4.2 库建对了，再启动服务

```bash
bash deploy/install.sh --skip-db
```

`--skip-db` 表示「库已经好了，别再碰它」，只做启动 + 等健康检查。

---

## 5. 备选路径：DBA 手工建表，脚本只负责启动

适用两种情况：① 无任何数据库客户端/JDBC 通道；② 运维规范要求 DDL 由 DBA 执行。

**DBA 侧**（在能连库的机器上，按编号顺序，**001 → 019 一个不能少**）：

```bash
cd deploy/sql/mysql

# ⚠️ 不要加 -D zing_ccr_db_prod：001 的职责就是建这个库，
#    库若还不存在，客户端会在连接阶段报 1049 Unknown database，001 根本跑不到。
#    本项目各份脚本全部用「库名全限定」写法，不带 -D 是安全的。
#
# ⚠️ 这份清单必须与 install.sh 的 SQL_FILES 一致（SqlManifestTest 会校验）。
#    017/018/020 是可选脚本，本阶段**不要**执行。
for f in 001_schemas.sql 002_p1_identity.sql 003_etl_queue.sql \
         004_p1_dims.sql 005_p2_facts.sql 006_p3_derived.sql \
         007_stg_events.sql 008_stg_pipeline_lab.sql 009_stg_advice_tube_patient.sql \
         010_stg_score.sql 011_etl_checkpoint.sql 012_table_stat.sql \
         013_sys_user.sql 014_fact_revision.sql 015_research_project.sql \
         016_research_export.sql 019_etl_watermark.sql; do
  echo "== $f"
  mysql -h <HOST> -P <PORT> -u <RESEARCH_RW_USER> -p < "$f" || { echo "失败于 $f，停止"; break; }
done
```

**建完复核（期望 38）**：

```sql
SELECT COUNT(*) FROM information_schema.TABLES
 WHERE TABLE_SCHEMA = 'zing_ccr_db_prod' AND TABLE_NAME LIKE '%';   -- 期望 38
```

> 38 = 001 建库（无表）+ 002~016、019 共 17 份脚本里的 38 条 `CREATE TABLE`。
> 若少了 `job_etl_watermark`，第一次增量抽取会直接失败（水位线表）。
> 若少了 `job_sys_user`，直接后果是**登录失败**——账号存在那张表里。

**应用侧**：

```bash
bash deploy/install.sh --skip-db      # 跳过建库建表，只起服务
```

---

## 6. ⚠️ 失败后怎么重来（这是本项目最容易踩的坑）

`sql/` 下 17 份脚本是**裸 `CREATE TABLE`，不带 `IF NOT EXISTS`**，因此**不可重复执行**。
002 及其后共 16 份都不带 `IF NOT EXISTS`（只有 001 的 `CREATE DATABASE` 带）。

**失败的正确处理是彻底重来，不是再跑一遍**：

```sql
-- 1) 先看已经建成了哪几张（确认到底执行到哪一份）
SELECT TABLE_NAME FROM information_schema.TABLES
 WHERE TABLE_SCHEMA='zing_ccr_db_prod' ORDER BY TABLE_NAME;

-- 2) 彻底清空后重来（⚠️ 确认是科研库、确认里面没有你要留的数据）
DROP DATABASE zing_ccr_db_prod;
```

然后重跑：

```bash
bash deploy/install.sh --init-db      # 探测不到业务表时强制按全新库初始化
```

> **为什么不能直接重跑**：重跑会在第一条已存在的 CREATE 上报错并停下，
> 库停在**半成品**状态。而应用启动时只会说「某张表不存在」，
> 看不出是「装了一半」——这是最浪费排查时间的形态。

---

## 7. 启动与验收（5 条，逐条打勾）

服务日志：

```bash
tail -f logs/app-console.log
```

**判成败只看这 8 行**：

```
INFO  deployment.mode=colocated
INFO  dialect=mysql  (MariaDB 10.5.6)
INFO  icu    : MARIADB @ <host>, create=...
INFO  research: 指纹一致 → 同实例
INFO  research schema 校验通过: zing_ccr_db_prod（四层共库）
INFO  ETL 调度已启动：窗口 01:00–06:00，轮询 60s，已注册通道 N 个
WARN  # deployment.skip-db-checks 必须为 false（出现即配置错了）
INFO  Started CcrApplication in X seconds
```

健康检查（本机若无 `curl`，脚本会自动退化为端口探测）：

```bash
curl -s http://127.0.0.1:2003/actuator/health
# 期望 {"status":"UP",...}
```

> **口令口径**：013 SQL 写入的是默认 `admin / zing@123`；部署时若设置了 `CCR_ADMIN_PASS`，
> `install.sh` 会在建库后把它覆盖为部署口令。**上线前必须改口令**——默认值写在交付包内，
> 拿到包的人都知道。验收时用实际部署时设定的口令登录，不要照抄默认值。

| # | 判据 | 怎么验 |
|---|---|---|
| 1 | 进程在跑、健康 UP | `curl /actuator/health` 返回 `"status":"UP"` |
| 2 | 未登录被拦 | 浏览器开 `http://<host>:2003/app/dashboard`，应跳登录页 |
| 3 | 登录成功 | `admin` / 部署时设定的 `CCR_ADMIN_PASS`（未设置则为默认 `zing@123`），进后能看到用户名（账号在 `job_sys_user` 表，不是代码里写死的） |
| 4 | **7 页都能开** | dashboard / cohort / variables / quality / datasets / projects / settings |
| 5 | 日志无 ERROR 堆栈 | `grep ERROR logs/app-console.log` 应为空（除已知占位提示） |

第 4 条里 **projects 页显示「占位数据」是预期的**——项目管理模块还没建表（T5.1 未完成），
它会显式标注 `placeholder:true`，不会伪装成真实数据。

**首页 KPI 显示 0 或「尚未装载」也是预期的**：本作业不装载数据。

---

## 8. 常见失败对照（都是脚本真实报过的）

| 现象 | 原因 | 处理 |
|---|---|---|
| `缺少后端产物（找过 app/app.jar 与 target/app.jar）` | 路径错，或 jar 正在被 Maven 重写（读到的是一瞬间的中间态） | 确认 `ls -lh target/app.jar` 约 30MB；等构建结束再跑 |
| `沿用已有配置（本次不覆盖）` + 启动报「源库与目标库名不能为空」 | 机器上有空的旧配置 | 按 §3.1 备份并删除后重跑 |
| `无任何可用的数据库通道` | 无 mysql 客户端、无 javac、无 DbInit.class | 按 §3.2 补通道，或走 §5 手工建表 |
| `无法探测 ... 是否已有业务表 ... 已停止（不做任何写入）` | fail-closed 生效：探不到库状态 | 确认库可连；确认是全新库则 `--init-db`；已有库则 `--skip-db` |
| `建表执行失败` + 日志里「已存在」 | 库里有残留表（上次失败没清） | 按 §6 `DROP DATABASE` 后 `--init-db` 重跑 |
| `建表后复核不通过：缺表: xxx` | 某份脚本没跑成（多半被前一个错误中断） | 看 `logs/` 下日志定位是哪份；按 §6 彻底重来 |
| 建库/建表超时（rc=124） | 数据库端在等元数据锁 | 另开窗口 `SHOW FULL PROCESSLIST;` 查 `Waiting` 行；等批算结束再重跑 |
| `deployment.mode=colocated 但三个数据源指纹不一致` | 实际是分机部署 | 配置改 `mode: separated` |
| `datasources.icu.lis-sofa-codes 必须配置 3 个` | 漏填/填错 | A 院用 `502227`/`502330`/`502338` |
| 登录失败、日志报 `读取 job_sys_user 失败` | 漏执行 `013_sys_user.sql` | 补执行该脚本（含默认管理员 `admin` / `zing@123`），再试登录；若部署时设了 `CCR_ADMIN_PASS`，还须按摘要 UPDATE `pwd_hash` 或去掉 `--skip-db` 重跑 |
| `deid.hmac-key 未配置` 或长度不足 | `conf/ccr.env` 缺 `CCR_DEID_KEY` | 补至少 32 字节；**建库后不可更换** |

---

## 9. 停与重起

```bash
# 直连模式（本单用这种）
kill "$(cat backend.pid)" 2>/dev/null            # 停
bash deploy/install.sh --skip-db                 # 重起（库不动）
```

`install.sh` 自己也会在启动前停旧进程，但它只杀「命令行同时含 java 与 app.jar」的进程，
不会误杀你在 `less`/`tail` 看这个 jar 的会话。

**数据不会丢**：库在生产实例上，应用本身无状态；`data/`、`logs/` 只是本地缓存与日志。

---

## 10. 本单明确不覆盖的内容

| 项 | 为什么不在本单 |
|---|---|
| 数据装载 | 需夜间窗口，A 院观测 1,812 万行约 6 小时 |
| 全量对账 | 依赖装载完成 |
| 派生层重算 | KDIGO 尿量口径刚修过缺陷，分期分布需重算后才算定稿 |
| Docker 路径 | 本机无 Docker；容器路径见 `装机作业单-B院.md` |
| 达梦方言 | 见 `装机作业单-B院.md`（那份含 `disql` 与 `<RESEARCH_RW_USER>` 替换） |

---

## 11. 一键自查清单（打印出来照着打勾）

```
[ ] 1. java -version           → Java 21
[ ] 2. ls -lh target/app.jar   → 约 30 MB
[ ] 3. telnet <DB_HOST> 3306   → 通
[ ] 4. 库内表数                 → 0（不是 0 先清）
[ ] 5. 数据库通道三选一         → 有 mysql 客户端 / 有 javac / 有 DbInit.class
[ ] 6. 旧空配置已备份删除       → config/application.yml 不存在
[ ] 7. LIS 三项                → 502227 / 502330 / 502338
[ ] 8. 口令含特殊字符已用单引号 → '<口令>'
[ ] 9. --no-start 跑通，看到    → [完成] 建表后复核通过（14 张代表性表均存在）
[ ]10. --skip-db 启动，健康检查 → "status":"UP"
[ ]11. 建表总数                 → 34（少一张先查是不是漏了 013_sys_user / 014_fact_revision）
[ ]12. 7 页 + 登录              → 全部 200，账号 admin（默认 zing@123 / 已设 CCR_ADMIN_PASS 时为部署口令）
[ ]13. 上线前口令               → 已设 CCR_ADMIN_PASS，不再用默认 zing@123
```
