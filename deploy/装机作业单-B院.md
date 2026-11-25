# 装机作业单：B 院（达梦）单容器部署

| 项 | 内容 |
|---|---|
| 作业编号 | OPS-2026-11-02-02 |
| 目标站 | B 院，达梦 DM8 8.1.4.80 |
| 目标 | **服务能启动、7 个页面能打开、登录可用** |
| 不包含 | 数据装载（另行安排夜间窗口，见 §9） |
| 前置 | 院方服务器已装 Docker，能获取 `eclipse-temurin:21-jre-alpine` |
| 预计耗时 | 首次约 1–2 小时（含拉基础镜像与排查） |

> **今天不做的事**：不跑全量数据装载。观测 888 万行、LIS 等大表都涉及长时间连生产库，
> 必须走夜间窗口（见 `DBA作业单-观测全量装载.md` 的同类约束）。
> 本作业只验证「程序本身能在这台机器上跑起来」。

---

## 0. 已在本机验证过的部分（可以放心）

为了避免把「已知能跑」的问题重复排查，这些已经实测通过：

| 项 | 结果 |
|---|---|
| 单测 | 975 项全过 |
| 仓库门禁 | 4/4 通过（命名、行尾、版本、涉密） |
| `mvn package` | 成功，`target/app.jar` 29.2 MB |
| **无库模式启动** | `--deployment.skip-db-checks=true` 启动成功，健康检查 `UP` |
| **7 个页面** | 未登录全部 302 到登录页；登录后 `dashboard/cohort/variables/quality/datasets/projects/settings` 全部 200 |
| **登录** | `admin` + 默认 `zing@123`（部署时若设了 `CCR_ADMIN_PASS` 则用该口令）返回 200 + HttpOnly cookie（账号来自 `job_sys_user` 表） |

> 无库模式的启动成功是本次新增的修复。此前这个开关<b>从来没真正可用过</b>：
> ETL 通道在构造期要求 schema 非空，启动自检又要求 url 非空，
> 而无库模式的前提恰恰是这些值为空。详见 §10。

---

## 1. 前置检查（5 项）

| # | 检查 | 命令 | 不满足怎么办 |
|---|---|---|---|
| 1 | Docker 可用 | `docker version` | 装 Docker；无外网则需先准备基础镜像 |
| 2 | 能取到基础镜像 | `docker pull eclipse-temurin:21-jre-alpine` | 内网无外网时：在有网的机器 `docker save` 后 `docker load` |
| 3 | 有构建源码 | 交付包内含 `pom.xml`、`src/`、`deploy/` | — |
| 4 | 有 JDK 21 或 Maven | `java -version` / `mvn -v` | 用于 `mvn package`；也可在有 JDK 的机器上先打好 jar 再拷过来 |
| 5 | 达梦连通 | `telnet <DM_HOST> <DM_PORT>` | 先解决网络与防火墙 |

**检查 2 的离线方案**（院方常见约束）：

```bash
# 在一台有外网的机器
docker pull eclipse-temurin:21-jre-alpine
docker save eclipse-temurin:21-jre-alpine -o temurin21.tar

# 拷到院方服务器
docker load -i temurin21.tar
```

---

## 2. 构建

在源码根目录执行：

```bash
# 1) 打 jar（跳过测试，测试已在本机跑过 975 项）
mvn -o clean package -DskipTests
#    产物：target/app.jar（约 29 MB）
#    无外网时去掉 -o 会尝试联网；本地仓库完整时 -o 更快

# 2) 构建镜像
#    版本号从 pom.xml 派生，不手写
APP_VER=$(node tools/check-version.js --print-version)
docker build -f deploy/Dockerfile \
  -t zing-ccr-platform:v${APP_VER} \
  --build-arg APP_VERSION=${APP_VER} .
```

**为什么用 `v1.0.0-SNAPSHOT` 而不是 `v1.0.0`**：
装机测试阶段大概率还要改代码。`v1.0.0` 按《打包与版本管理规范》意味着「出包即定版、内容不可再变」，
那是正式交付的语义。用 `-SNAPSHOT` 后缀如实表明「这是测试镜像」，
避免以后出现「同一个 v1.0.0 两个不同内容」这种无法追溯的情况。

构建成功的判据：

```bash
docker images | grep zing-ccr-platform
# 期望 < 400 MB
```

---

## 3. 准备配置

```bash
mkdir -p /opt/ccr/{config,data,logs}

# B 院专用样例（三项必填已按实测值预填，只需替换主机名与账号）
cp deploy/application.b-dm.example.yml /opt/ccr/config/application.yml
vi /opt/ccr/config/application.yml
```

**需要替换的占位符**（全部替换完，否则启动报「仍含未替换的占位符」）：

| 占位符 | B 院实测值 |
|---|---|
| `<DM_HOST>` / `<DM_PORT>` | 达梦实例地址与端口 |
| `<ICU_SCHEMA>` | `zing_icu_db_prod` |
| `<DOC_SCHEMA>` | `zing_doctor_db_prod` |
| `<ICU_READONLY_USER>` / `<DOC_READONLY_USER>` | 院方提供的只读账号 |
| `<RESEARCH_RW_USER>` | 科研库读写账号 |

**以下两项已经填好，不要改**：

| 配置 | 值 | 改错的后果 |
|---|---|---|
| `lis-sofa-codes` | `200050` / `100010` / `100210` | 填成 A 院那组会抽到 0 行，且对账仍显示「通过 0 = 0」 |
| `research.schemas.*` | `zing_ccr_db_prod` | 必须以 `ZING_CCR_` 开头，且不得与 icu/doctor 同名 |

> `observe-source` 已随代码删除（2026-11），不是配置项。5 张模块表统一取
> `_record`（实测 B 院 `_record` 带 `item_unit` 与 `del_flag`，且有业务键唯一键），
> 不存在「按站点二选一」这个决策。

**口令不写进配置文件**：

```bash
cat > /opt/ccr/ccr.env <<'EOF'
ICU_PWD=实际口令
DOC_PWD=实际口令
RESEARCH_PWD=实际口令
CCR_DEID_KEY=至少32字节随机串
EOF
chmod 600 /opt/ccr/ccr.env

# 生成 CCR_DEID_KEY（如果没有现成的）
openssl rand -base64 32
```

> `CCR_DEID_KEY` **建库后不可更换**。换了等于全部患者标识重新脱敏，历史数据全部断链。

---

## 4. 初始化数据库

在 `deploy/sql/dm/` 下按编号顺序执行 **001 到 019，一个都不能少**（17 份脚本、38 张表）。
017/018/020 是可选脚本，**不要**在这个阶段执行（见各文件头说明）：

```bash
ls deploy/sql/dm/
# 001_schemas.sql              建库
# 002_p1_identity.sql          crosswalk
# 003_etl_queue.sql            任务队列
# 004_p1_dims.sql              维表
# 005_p2_facts.sql             事实表
# 006_p3_derived.sql           派生表
# 007_stg_events.sql           STG 事件类
# 008_stg_pipeline_lab.sql     STG 检验类
# 009_stg_advice_tube_patient.sql
# 010_stg_score.sql
# 011_etl_checkpoint.sql       断点续跑
# 012_table_stat.sql           统计快照
# 013_sys_user.sql             平台登录账号（含初始管理员）
# 014_fact_revision.sql        修订层（改值前的旧值）
# 015_research_project.sql     科研项目/数据集/导出
# 016_research_export.sql      导出任务
# 019_etl_watermark.sql        增量抽取水位线（**漏了则第一次增量抽取直接失败**）
#
# 可选脚本，本阶段不要执行：
# 017_perf_index.sql           大表建索引（低峰期按需）
# 018_factor_batch_dedup.sql   一次性数据修复（含真实 DELETE）
# 020_fact_pk_drop_batch.sql   存量库升级：事实表主键去 load_batch
```

**执行前必须先做一件事**：把 `001_schemas.sql` 里的 `<RESEARCH_RW_USER>` 替换成实际账号
（全量替换即可，仅此一处）。

**漏执行的后果**（除 013 / 014 外都不报错，只是能力静默缺失）：

| 漏掉的脚本 | 后果 |
|---|---|
| 003 | ETL 任务队列不存在，调度器每轮报错 |
| 004~010 | 对应层的装载全部失败 |
| **011** | 长装载中断后必须从头再来（6 小时的工作作废） |
| **012** | 首页退回对 8 GB 表做 `COUNT(*)`，每次打开都读盘全表扫描 |
| **013** | `job_sys_user` 不存在 → **登录直接失败**（账号存在这张表里，不再写死在代码中） |
| **014** | 修订层表缺失 → 改值前的旧值无法落库，DB 报「表不存在」，不影响当前值统计 |
| **019** | `job_etl_watermark` 不存在 → **第一次增量抽取直接失败**；且这是唯一「会报错」的漏项，其余漏项多为静默缺失 |
| **020** | 只有存量库升级才需要执行；漏跑不会被建表复核发现，但**启动自检会拒绝启动**（事实表主键仍含 load_batch） |

> DM8 的 `001` 不支持 `IF NOT EXISTS`，重跑会报「模式已存在」。这是正常的，
> 说明库已建好，直接执行后续脚本即可。

---

## 5. 启动

```bash
IMAGE=zing-ccr-platform:v1.0.0-SNAPSHOT sh deploy/run.sh
```

`run.sh` 会强制要求 `IMAGE` 显式传入、检查配置与 `ccr.env` 存在，并带上
`--memory 4g --cpus 2`（同机部署必须限流，否则 ETL 会拖慢临床业务）。

**跟着日志看这 9 行就够判断成败**：

```bash
docker logs -f ccr
```

```
INFO  deployment.mode=colocated
INFO  dialect=dm  (DM DBMS 8.1.4.80)
INFO  icu  : DAMENG @ <host>, create=...
INFO  research: 指纹一致 → 同实例 ✅
INFO  research schema 校验通过: zing_ccr_db_prod（四层共库）
INFO  ETL 调度已启动：窗口 01:00–06:00，轮询 60s，已注册通道 N 个
WARN  # deployment.skip-db-checks 必须为 false（出现即配置错了）
INFO  Started CcrApplication in X seconds
```

健康检查：

```bash
curl -s http://127.0.0.1:2003/actuator/health
# {"status":"UP",...}
```

> 健康检查不只看端口通。`ccrHealth` 要求「目标库执行 SELECT 1 成功」
> **且**「调度线程存活」两项同时成立才算 UP——否则数据停更几天都没人发现。

---

## 6. 验收（5 条，逐条打勾）

> **口令口径**：013 SQL 写入的是默认 `admin / zing@123`；部署时若设置了 `CCR_ADMIN_PASS`，
> `install.sh` 会在建库后把它覆盖为部署口令。**上线前必须改口令**——默认值写在交付包内，
> 拿到包的人都知道。验收时用实际部署时设定的口令登录，不要照抄默认值。

| # | 判据 | 怎么验 |
|---|---|---|
| 1 | 容器在跑且健康 | `docker ps` 显示 `healthy`；`curl /actuator/health` 返回 `"status":"UP"` |
| 2 | 未登录被拦 | 浏览器打开 `http://<host>:2003/app/dashboard`，应跳到登录页 |
| 3 | 登录成功 | `admin` / 部署时设定的 `CCR_ADMIN_PASS`（未设置则为默认 `zing@123`），进入后能看到用户名 |
| 4 | **7 个页面都能打开** | dashboard / cohort / variables / quality / datasets / projects / settings |
| 5 | 日志无 ERROR 堆栈 | `docker logs ccr 2>&1 \| grep ERROR` 应为空（除已知的占位提示） |

第 4 条中 **projects 页显示「占位数据」是预期的**——项目管理模块还没建表（任务 T5.1 未完成）。
它会显式标注 `placeholder:true`，不会伪装成真实数据。

**首页没有数据也是预期的**：本次不装载数据，KPI 会显示 0 或「尚未装载」。
能打开、不报错，就是本作业通过。

---

## 6.1 首轮 ETL 必须验「库里真进了数据」（v1.4.6 新增）

> **这一节是踩出来的，不是预防性的。** 2026-11-25 首轮，13 个 STG 通道
> 64 秒全部「执行完成」，日志里每一条都写着**对账通过**，而库里**一行都没有**。
> 页面显示「无数据」，没有任何 ERROR。只看任务状态会得出「跑成功了」的结论。

### 为什么会这样

首跑把「源表现有数据」一律视为已完成，起点取源表当前最大值。在升级场景
（库里本来有数据）这是对的，避免重搬；但在**全新库**上等于一次性跳过全部历史，
而水位线已经停在表尾。对账之所以「通过」，是因为分母按空区间算也是 0，
`0 = 0 + 0` 等式天衣无缝。

### 判据：不看任务状态，数行数

```bash
# 连科研库（DM8 用 disql；连接串不要带 schema=，否则空库连不上）
disql SYSDBA/'<口令>'@<HOST>:<PORT>
```

```sql
-- ① 每条通道到底搬了多少（这一条就能识破「全部 0 行」）
SELECT task_code, load_batch, run_status,
       start_time, end_time
  FROM zing_ccr_db_prod.job_etl_task
 WHERE load_batch = TO_CHAR(SYSDATE,'YYYYMMDD')
 ORDER BY id;

-- ② 目标表真实行数（row_count 只信这个，不信 run_status）
SELECT 'stg_patient_info'              AS t, COUNT(*) FROM zing_ccr_db_prod.stg_patient_info
UNION ALL SELECT 'stg_observe_module_item_record', COUNT(*) FROM zing_ccr_db_prod.stg_observe_module_item_record
UNION ALL SELECT 'stg_patient_info_lis_item',      COUNT(*) FROM zing_ccr_db_prod.stg_patient_info_lis_item
UNION ALL SELECT 'stg_advice_execute',             COUNT(*) FROM zing_ccr_db_prod.stg_advice_execute
UNION ALL SELECT 'dim_stay',                       COUNT(*) FROM zing_ccr_db_prod.dim_stay;

-- ③ 水位线与目标表是否自相矛盾（v1.4.6 的自愈判据就是这个）
SELECT w.task_code, w.src_table, w.watermark, w.loaded_count
  FROM zing_ccr_db_prod.job_etl_watermark w
 ORDER BY w.task_code;
```

**通过判据**：② 里 `stg_patient_info` 应为数千行（等于源库 `patient_info` 行数），
`stg_observe_module_item_record` 应为千万量级。**只要有一条是 0，本条验收不通过。**

### 若发现全是 0（或部分为 0）

v1.4.6 起**不需要手工擦水位线**：代码会自愈——发现「目标表空而水位线有值」时
忽略该水位线、从零全量重搬，并在日志留一行 WARN：

```
stg_xxx 水位线=<某值> 但本表 0 行：该位置的数据并不在表里（历史被跳过的典型形态）。
本次忽略该水位线、从零全量重搬；水位线随后按本次真实进度重写
```

直接重启服务、等下一轮 ETL 即可。**但必须确认日志里出现了这行 WARN**——
没出现说明跑的还是旧版 jar。

> 旧版（≤ v1.4.5）没有自愈，必须手工清理：
> ```sql
> DELETE FROM zing_ccr_db_prod.job_etl_watermark;
> COMMIT;
> ```
> 清完重启。清之前先备份该表：`CREATE TABLE ... AS SELECT * FROM job_etl_watermark;`
> （水位线丢失的代价是下次全量重搬一遍，不会丢数据；但跑的时长要按全量估。）

---

## 7. 常见失败对照

| 现象 | 原因 | 处理 |
|---|---|---|
| `application.yml 未挂载` | 卷没挂或路径错 | 检查 `-v /opt/ccr/config:/app/config:ro` |
| `application.yml 不可读` | 宿主机文件权限 600 | `chmod 0644` 或属主改 10001 |
| `/app/data 不可写` | 宿主机目录属主不对 | `chown -R 10001:10001 /opt/ccr/{data,logs}` |
| **启动自检失败：`datasources.icu.url 仍含未替换的占位符`** | 还有 `<...>` 没改 | 全文搜 `<` 逐个替换 |
| `datasources.icu.lis-sofa-codes 必须配置 3 个` | 漏填或填了 2 个 | 用 `200050` / `100010` / `100210` |
| 登录失败、日志报 `读取 job_sys_user 失败` | 漏执行 `013_sys_user.sql` | 补执行该脚本（含默认管理员 `admin` / `zing@123`），再试登录；若设了 `CCR_ADMIN_PASS`，还须按摘要 UPDATE `pwd_hash` 或重跑 `install.sh` |
| `schema 不存在或当前账号不可见` | 没执行 DDL，或账号无权限 | 先跑完 001–014 |
| `deployment.mode=colocated 但三个数据源指纹不一致` | 实际是分机部署 | 改 `mode: separated` |
| `research schema '...' 不是本系统自建对象` | 目标库名没以 `ZING_CCR_` 开头 | 必须是 `zing_ccr_db_prod` |
| `deid.hmac-key 未配置` 或长度不足 | `ccr.env` 缺 `CCR_DEID_KEY` | 补上至少 32 字节 |
| 反复重启、日志无输出 | 内存不足被 OOM kill | `docker inspect ccr --format '{{.State.OOMKilled}}'` |
| **ETL 全部「执行完成」但库里 0 行** | 首跑把历史当已完成跳过（≤ v1.4.5） | 见 §6.1。v1.4.6 起自愈；旧版需清 `job_etl_watermark` |
| **`etl_dim_lab_items` 报「编码 x 既不在源字典也不在 STG」** | lab 字典缺依赖声明（≤ v1.4.5），先于 LIS 抽取执行 | v1.4.6 起声明了依赖并降级不阻断；同时确认 `lis-sofa-codes` 与院方实际编码一致 |
| **`fact_lab` / `derived_kdigo` / `derived_apache2` 前置未成功** | 上面那条的连带 | 修好 lab 字典后同批重跑即可，不需要单独处理这三个 |
| 时区 WARN | 未传 `TZ` | `run.sh` 已带 `-e TZ=Asia/Shanghai` |

---

## 8. 停与重来

```bash
docker stop ccr && docker rm ccr        # 停
IMAGE=zing-ccr-platform:v1.0.0-SNAPSHOT sh deploy/run.sh   # 重起
```

配置改了就重起；镜像改了要重新 `docker build`。

**数据不会丢**：所有状态在外挂卷 `/opt/ccr/{data,logs}` 与达梦库里，容器本身无状态。

---

## 9. 本作业之后的事（不在今天范围内）

按依赖顺序，后续要做：

1. **夜间窗口跑数据装载**（01:00–06:00）。B 院观测 888 万行实测 26 分钟能装完，
   DM 实例 IO 明显好于 A 院。其余表见 `docs/开发任务清单.md` 的装载实录。
2. **B 院药品事实需在本院库重跑**。此前 75.7 万行被误写进 A 院库并已清理，
   所以「B 院药品已入仓」目前不成立。
3. **派生层重跑**：KDIGO 的尿量标准刚修掉一个静默失效缺陷
   （窗口恒 ≤6h，数学上够不到 2/3 期），分期分布需要重算才算定稿。

---

## 10. 本次装机前修掉的缺陷（供追溯）

**缺陷：无库模式（`skip-db-checks=true`）从来没有真正可用过。**

README 写着「跳过时仍可启动，只跳过连库部分」，但实测启动必失败，卡在两处：

```
① 源库与目标库名不能为空
   ← DimItemDictionaryLoader 构造期校验
   ← dimLabItemLoader Bean  ← etlScheduler 需要全部 EtlTaskHandler

② 启动自检失败（5 项）: datasources.icu.url 未配置 ...
   ← runWithoutDb() 把连接串与 schema 也当必填
```

两处都合理却互相矛盾：ETL 通道要在生产环境配错时早失败，
而无库模式的前提就是「还没有库，所以这些值为空」。

**这个缺陷长期没被发现的原因**：它只在「没有数据库的机器上启动」这一种场景暴露，
而开发机通常有库可连。于是开关写了、文档写了，却从没有人真正用它启动过一次。

修法：

| 位置 | 改动 |
|---|---|
| 新增 `@DbBoundEtlConfig` | 9 个 ETL 通道配置类在 `skip-db-checks=true` 时不注册 |
| `StartupVerifier.runWithoutDb` | 去掉 url / schema 非空校验，保留只读标志、占位符、目标库命名 |
| `SkipDbChecksStartupTest` | 4 个用例钉住：不得再要求连接串、仍校验库无关项、所有通道配置类都带注解、注解条件正确 |

修完后实测：`java -jar target/app.jar --deployment.skip-db-checks=true` 启动成功，
健康检查 `UP`，7 个页面登录后全部 200。
