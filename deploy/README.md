# 单容器部署

对应《重症医学临床科研数据平台工程方案》**§3.5**（单容器形态约束）与 **§16.1**（部署规格）。

镜像 / 服务名：`zing-ccr-platform`；容器名：`ccr`。

> **镜像 tag 不写死**，由 `pom.xml` 版本派生并以 `--build-arg APP_VERSION` 注入。
> 命名与升号规则见《[打包与版本管理规范](../docs/打包与版本管理规范.md)》。
> 因 `run.sh` 要求显式传 tag，启动须写成 `IMAGE=zing-ccr-platform:v1.0.0 sh run.sh`。

**一个镜像 + 一份配置 + 三个外挂卷。** 同机 / 分机、方言差异全部由配置与运行时探测决定，镜像本身完全一致。

## 文件

| 文件 | 作用 |
|---|---|
| `install.sh` | **一键安装**：环境检查 → 生配置与密钥 → 建库建表 → 起服务 → 等健康检查 |
| `../tools/pack.js` | **打包出交付包**（9 道闸门，产出 `dist/*.zip` + `.sha256`） |
| `Dockerfile` | 运行镜像（仅 jar + 前端静态资源；从仓库根目录构建） |
| `entrypoint.sh` | 容器内启动前置检查，失败即 `exit 1` |
| `application.example.yml` | 配置样例，**含占位符，实施时须替换** |
| `run.sh` | 宿主机启动脚本，带内存/CPU 限流 |
| `sql/<dm\|mysql>/001_schemas.sql` | DBA 首次创建单一科研库 `zing_ccr_db_prod`（DM 侧需替换账号占位符） |
| `sql/<dm\|mysql>/002_*.sql` 及后续脚本 | 按编号创建 crosswalk、任务队列、维表、事实表、派生表和 STG 表 |

## 打包出交付包

```bash
node tools/pack.js              # 正式出包（要求 pom.xml 已定版，无 -SNAPSHOT）
node tools/pack.js --dev        # 开发期试打包（允许 -SNAPSHOT，包名带 -dev）
```

产物在 `dist/`：`zing-ccr-platform-v<版本>.zip` 与同名 `.sha256`。

出包脚本会依次过 9 道闸门，**任何一道不过就中止，不产生半成品**：

| # | 闸门 | 为什么必须挡 |
|---|---|---|
| 1 | 版本一致性 | `-SNAPSHOT` 不许交付；包名与 pom 版本必须一致 |
| 2 | 仓库门禁 | 命名 / 行尾 / 涉密已有问题时，包也不该出 |
| 3 | 构建 + 驱动完整性 | jar 内缺 mariadb / dm 驱动时，无客户端现场就装不上 |
| 4 | 编译 `DbInit.class` | `.gitignore` 排除了 `*.class`，不显式编译则包内无 JDBC 兜底通道 |
| 5-6 | 结构 + SQL 13 份齐全 | 少一份脚本会静默少表，装完才发现 |
| 7 | VERSION.txt / sha256.txt | **在压缩前生成**，否则进不了包 |
| 8 | 打包 | 自写 ZIP 写入器（UTF-8 标志位），`jar` 命令会把中文名压成乱码 |
| 9 | 解压回验 | 真解一次，确认关键文件与中文文件名在 zip 里没丢没坏 |

包内结构（严格按《打包与版本管理规范》§2.3）：

```
zing-ccr-platform-v1.0.0/
├── setup.sh                    ← 一键入口（= install.sh + 自动带参数文件）
├── install.sh                  ← 实际安装逻辑
├── ccr-install.conf.example    ← 参数模板，现场填这一个文件即可
├── VERSION.txt / sha256.txt
├── app/zing-ccr-platform-v1.0.0.jar
├── config/application.example.yml  application.b-dm.example.yml
├── sql/{mysql,dm}/001~012.sql
├── tools/db-init/{DbInit.java,DbInit.class}
└── docs/
```

> 包里**绝不含** `config/application.yml` 与 `conf/ccr.env`（真实库地址、口令、脱敏密钥）。
> 出包脚本会显式检查这两项，出现即中止。

## 现场一键安装（推荐）

```bash
# 1) 校验完整性
sha256sum -c zing-ccr-platform-v1.0.0.zip.sha256

# 2) 解压
unzip zing-ccr-platform-v1.0.0.zip
cd zing-ccr-platform-v1.0.0

# 3) 填参数（只改这一个文件）
cp ccr-install.conf.example ccr-install.conf
chmod 600 ccr-install.conf
vi ccr-install.conf          # 填库地址、账号、口令；A 院 DB_DIALECT=mysql

# 4) 一键安装
bash setup.sh --env=ccr-install.conf
```

`setup.sh` 会自动带参数文件；同目录有 `ccr-install.conf` 时连 `--env` 都可省略。

常用变体：

```bash
bash setup.sh --env=ccr-install.conf --no-start   # 只建库建表 + 生配置，不启动
bash setup.sh --skip-db                          # 库已由 DBA 建好，只起服务
bash setup.sh --env=ccr-install.conf --init-db    # 确认是全新库，强制初始化
```

### 参数文件内容（A 院示例）

```bash
DB_DIALECT=mysql
ICU_URL=jdbc:mariadb://<HOST>:<PORT>/zing_icu_db_prod?useSsl=false
DOC_URL=jdbc:mariadb://<HOST>:<PORT>/zing_doctor_db_prod?useSsl=false
RESEARCH_URL=jdbc:mariadb://<HOST>:<PORT>/zing_ccr_db_prod?useSsl=false
ICU_SCHEMA=zing_icu_db_prod
DOC_SCHEMA=zing_doctor_db_prod
ICU_USER=<只读账号>
ICU_PWD='<口令>'
DOC_USER=<只读账号>
DOC_PWD='<口令>'
RESEARCH_USER=<读写账号>
RESEARCH_PWD='<口令>'
DEPLOY_MODE=colocated
LIS_PLT_CODE=502227
LIS_BIL_CODE=502330
LIS_CRT_CODE=502338
OBSERVE_SOURCE=history-dedup
```

> ⚠️ 两处**填错不报错、只让数据静默变化**的项：
> · `LIS_*_CODE` 三项必须一起换（A 院 502227/502330/502338，B 院 200050/100010/100210）
> · `OBSERVE_SOURCE` A 院必须 `history-dedup`，B 院必须 `record`

## 一键安装（不打包，直接用环境变量）

```bash
# A 院（MariaDB）：一次性提供库地址与账号
DB_DIALECT=mysql \
ICU_URL="jdbc:mariadb://<HOST>:<PORT>/zing_icu_db_prod?useSsl=false" \
ICU_USER=<ICU_READONLY_USER> ICU_PWD=<PWD> ICU_SCHEMA=zing_icu_db_prod \
DOC_URL="jdbc:mariadb://<HOST>:<PORT>/zing_doctor_db_prod" \
DOC_USER=<DOC_READONLY_USER> DOC_PWD=<PWD> DOC_SCHEMA=zing_doctor_db_prod \
RESEARCH_URL="jdbc:mariadb://<HOST>:<PORT>/zing_ccr_db_prod" \
RESEARCH_USER=<RESEARCH_RW_USER> RESEARCH_PWD=<PWD> \
bash deploy/install.sh

# B 院（达梦）：换方言与地址
DB_DIALECT=dm OBSERVE_SOURCE=record ... bash deploy/install.sh
```

| 参数 | 说明 |
|---|---|
| `--skip-db` | 跳过建库建表（DBA 已手工执行过 SQL 时用） |
| `--init-db` | 探测不到业务表时强制按全新库初始化 |
| `--no-start` | 只备好库与配置，不启动服务 |
| `DB_DIALECT` | `mysql`（A 院）/ `dm`（B 院）。不填时从已有配置的 JDBC 前缀反推 |
| `LIS_PLT_CODE` 等 | LIS 三项编码，默认 A 院值 502227/502330/502338；B 院须改 |
| `OBSERVE_SOURCE` | `record`（B 院）/`history-dedup`（A 院），默认后者 |

脚本会在 `config/application.yml` 与 `conf/ccr.env` 生成外挂配置与脱敏密钥
（两者均已 `.gitignore`，**绝不入库**）。密钥建库后不可更换——
换掉会让 `map_patient` 里已生成的哈希全部对不上，历史患者标识失去关联能力。

### ⚠️ 本项目建表脚本不幂等

`sql/` 下 13 份脚本全部是**裸 `CREATE TABLE`，不带 `IF NOT EXISTS`**，因此**不可重复执行**。
`install.sh` 的探测逻辑是 **fail-closed**：无法判断「新库还是老库」时直接停手，不做任何写入。

失败后的正确处理是 `DROP DATABASE zing_ccr_db_prod` 后重跑，**不是**直接再跑一遍——
重跑会在第一条 CREATE 上报「已存在」然后停下，库停在半成品状态，
表现为应用启动时只报「某张表不存在」，看不出是装了一半。

## 部署步骤

```bash
# 1. 导入镜像（内网离线交付）
#    tar 名与 tag 均随版本变化，取交付包内 VERSION.txt 的值
docker load -i zing-ccr-platform-v1.0.0-image.tar

# 2. 一键安装（推荐；生配置、建库建表、起服务、等健康检查，见上节）
DB_DIALECT=mysql ICU_URL=... RESEARCH_URL=... bash deploy/install.sh

# —— 或手工分步 ——
# 2a. 准备配置与口令
mkdir -p /opt/ccr/{config,data,logs}
cp application.example.yml /opt/ccr/config/application.yml
vi /opt/ccr/config/application.yml      # 替换所有 <占位符>

cat > /opt/ccr/ccr.env <<'EOF'
ICU_PWD=xxx
DOC_PWD=xxx
RESEARCH_PWD=xxx
# 用密码学安全随机源生成，至少 32 字节；建库后不可更换
CCR_DEID_KEY=<至少32字节随机密钥>
EOF
chmod 600 /opt/ccr/ccr.env

# 2b. DBA 按目标库方言执行初始化（仅首次；脚本不会由应用自动执行）
#    DM8 先替换 001_schemas.sql 中的 <RESEARCH_RW_USER>（仅此一处，全量替换即可）
#    在 sql/<dm|mysql>/ 下按编号执行 001 及当前交付包内全部后续脚本（当前到 012）。
#    ⚠️ 002~013 共 12 份全是裸 CREATE TABLE，**不可重复执行**；
#       中途失败必须 DROP DATABASE zing_ccr_db_prod 后重来，不能直接重跑。
#    只执行 001/002 会让 ETL 因任务队列表或 STG 表缺失而失败。
#    漏执行 011 / 012 不会让启动失败，但会静默失去两项能力：
#      011_etl_checkpoint  断点续跑（长装载中断后必须从头再来）
#      012_table_stat      首页统计快照（页面回退到对全表 COUNT，会很慢）
#
#    单库方案：stg/core/derived/research 四个配置值均为 zing_ccr_db_prod，
#    四层靠 stg_ / dim_ / fact_ / derived_ / research_ / job_ 等表名前缀区分。
#    配置、建库和建表脚本统一裸写小写，不加双引号。
#    MySQL 侧 001 带 IF NOT EXISTS 可重跑；DM8 侧不支持该子句，重跑会报「模式已存在」。
#    后续建表脚本是否可重跑以各文件头部说明为准，不要盲目重复执行。

# 4. 启动（tag 必须与 docker load 后的实际镜像一致）
IMAGE=zing-ccr-platform:v1.0.0 sh run.sh
```

## 三项没有默认值的必填配置

以下三项**留空或填错都会让启动自检直接失败**，且失败原因各不相同。
它们不是「有默认值可以忽略」的选项——两院实测值完全相反或完全不同，
任何一处猜错都不会报错，只会让数据静默变化。

| 配置项 | 取值 | 填错的后果 |
|---|---|---|
| `datasources.icu.lis-sofa-codes` | 3 个 LIS 项目编码：血小板计数 / 总胆红素 / 肌酐 | 留空则 LIS 整表抽不出来（上亿行）；填成另一院的编码则**抽到 0 行，而对账仍显示「通过 0 = 0」**，`fact_lab` 永久为空且不报警 |
| `datasources.icu.observe-source` | `record` 或 `history-dedup` | 两院的 `_record` / `_history` 语义**相反**：A 院必须 `history-dedup`（否则丢改值前原始记录：crrt 21,461 组 / ecmo 2,449 组）；B 院必须 `record`（否则丢 `item_unit` 与 `del_flag`，血压 mmHg/kPa 混算、作废记录当有效） |
| `deid.hmac-key` | 至少 32 字节随机串，由 `ccr.env` 注入 | 启动即拒。**建库后不可更换**，换了等于全部患者标识重新脱敏，历史关联全断 |

**已实测的两院值**（按当前院选一组，不要混用）：

| 侧 | `lis-sofa-codes` | `observe-source` |
|---|---|---|
| A 院（MariaDB） | `502227` / `502330` / `502338` | `history-dedup` |
| B 院（达梦） | `200050` / `100010` / `100210` | `record` |

**如何确认 `observe-source` 该填哪个**（换新院时用）：

```sql
-- 看 _record 是否有 item_unit 与 del_flag 两列
SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS
 WHERE OWNER = '<ICU_SCHEMA>'
   AND TABLE_NAME = 'PATIENT_OBSERVE_MODULE_ITEM_RECORD'
   AND COLUMN_NAME IN ('ITEM_UNIT', 'DEL_FLAG');
-- 两列都有 → record；都没有 → history-dedup
```

> 判据为什么是这两列：`item_unit` 决定「不同单位的数值能不能放在一起比」，
> `del_flag` 决定「作废记录会不会被当成有效数据」。缺任一项，取 `record` 就是错的。

## 三条不可违背的约束

1. **配置必须外挂**，镜像内不含任何 IP / 库名 / 口令（§3.4.1）。`entrypoint.sh` 会强制检查，缺失即拒绝启动。
2. **时区必须设对**（`TZ=Asia/Shanghai`）。设错会让所有时序指标偏移 8 小时，且**不会报错**，属于静默数据污染。
3. **同机部署必须限流**（`--memory 4g --cpus 2`，`etl.concurrency=1`）。容器与院方数据库抢同一台机器，ETL 抢占会直接拖慢临床业务（§3.5.3）。

## 启动自检

容器启动后按序检查，任一失败退出（§16.1.3）：

| # | 检查 | 位置 |
|---|---|---|
| 1 | 配置存在、可读 | `entrypoint.sh` |
| 2 | 数据/日志目录可写 | `entrypoint.sh` |
| 3 | 前端资源非空 | `entrypoint.sh` |
| 4 | 三库连通 | 应用启动 |
| 5 | 方言判定（`dialect=dm\|mysql`） | 应用启动 |
| 6 | 只读标志校验 | 应用启动 |
| 7 | `mode` 与 server 指纹交叉校验 | 应用启动 |
| 8 | 源/目标 schema 存在性（缺失即退出，不自动建库） | 应用启动 |
| 9 | LIS 取数编码已配置（必须 3 个，按站点） | 应用启动 |

查看自检结果：

```bash
docker logs -f ccr
```

**成功标志**——日志应出现类似：

```
INFO  deployment.mode=colocated
INFO  dialect=dm  (DM DBMS 8.1.4.80)
INFO  icu  : DAMENG @ xxx, create=...
INFO  research: 指纹一致 → 同实例 ✅
INFO  research schema 校验通过: zing_ccr_db_prod（四层共库）
```

## 运行期健康检查

`/actuator/health` 由 `com.ccr.startup.CcrHealthIndicator` 提供，
**不只看进程活着**，还要两项同时成立才算 `UP`：

| 检查项 | 判据 | 不满足的后果 |
|---|---|---|
| `researchDb` | 目标库执行 `SELECT 1`（3 秒超时） | 容器被编排层重启，而不是带着死掉的连接继续服务 |
| `etlScheduler` | 调度线程存活（`started && executor 未 shutdown`） | 同上 |

为什么必须查调度：这套系统的全部数据更新都靠夜间 ETL。若只检查端口通，
调度线程死掉后容器仍报健康，**数据停更几天都不会有人发现**。
开发模式（`deployment.skip-db-checks=true`）下返回 `UP` 并附 `note`
说明「此状态不代表生产可用性」，避免开发环境永远显示不健康。

## ETL 通道

调度器按 `requiredPredecessors()` 做拓扑排序，被依赖者先跑。当前通道：

```
etl_core_dims
  ├── etl_dim_lab_items / etl_dim_abs_items / etl_dim_observe_items / etl_dim_io_items
  ├── etl_stg_*（11 张 STG 抽取）
  ├── etl_fact_observation / fact_lab / fact_bloodgas / fact_score
  ├── etl_fact_input / etl_fact_output
  ├── etl_derived_sofa   （前置：fact_score + fact_bloodgas）
  └── etl_derived_kdigo  （前置：fact_lab + fact_output）
```

**所有装载通道都走 `DataSourceRegistry.getEtl()`，不走 `getResearch()`。**
站点配置的 `socketTimeout` 通常按页面查询定为 15 秒，而单批装载在负载下
会超过 15 秒——用 research 池会导致「装到一半 Socket error」。
这一条踩过两次，第二次表现为 `Connection is closed`（回滚时连接已断），
所以回滚也统一走 `SafeRollback`，不让回滚失败掩盖真正的主因。

**ETL 池还单独放宽了 `maxLifetime` 到 7 小时。** Hikari 默认 30 分钟
（含 0–2.5% 抖动，实际 1800–1845 秒），且它按<b>物理连接年龄</b>回收，
不管连接此刻是否正被某个批次使用。A 院观测装载实测就在第 1840 秒
报 `Connection is closed`——而服务端 `wait_timeout` 是 28800 秒、
`net_write_timeout` 是 60 秒，两个都不是 1840，唯一吻合的是 Hikari 默认值。

由于装载器按批号整批删除旧数据，失败后**不能续跑**，只能从头再来。
1,812 万行按实测约 845 行/秒需约 6 小时，每 30 分钟归零一次就永远装不完。
7 小时的取值同时满足两个约束：大于单次全量装载最坏耗时，小于服务端
`wait_timeout`（否则会留下「池里以为活着、服务端已断」的僵尸连接）。

## 常见启动失败

| 现象 | 原因 | 处理 |
|---|---|---|
| `application.yml 未挂载` | 卷未挂载或路径错 | 检查 `-v /opt/ccr/config:/app/config:ro` |
| `application.yml 不可读` | 宿主机文件权限 600 | `chmod 0644` 或属主改 10001 |
| `/app/data 不可写` | 宿主机目录属主不对 | `chown -R 10001:10001 /opt/ccr/data` |
| `deid.hmac-key 未配置` 或长度不足 | `ccr.env` 缺少有效 `CCR_DEID_KEY` | 注入至少 32 字节随机密钥并永久保管，不要在建库后更换 |
| 反复重启、日志无自检输出 | 内存不足被 OOM kill | 查 `docker inspect ccr --format '{{.State.OOMKilled}}'` |
| 时区 WARN | 未传 `TZ` | 补 `-e TZ=Asia/Shanghai` |

## 尚未验证

本目录产物**未经实际构建验证**（当前环境无 Docker）。已验证项：脚本语法、关键约束逐项检查、YAML 结构、无硬编码凭据。

**首次构建后必须实测**：镜像体积是否 < 400 MB、`HEALTHCHECK` 是否正常、非 root 用户能否读写外挂卷。
