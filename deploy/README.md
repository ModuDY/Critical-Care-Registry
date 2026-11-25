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
node tools/pack.js --check-jar  # 只校验 target/app.jar 完整性，不发包
```

`--check-jar` 读 jar 的中央目录，断言三件事：`META-INF/MANIFEST.MF` 里
`Main-Class` 是 Spring Boot 启动器、`BOOT-INF/classes/com/ccr/` 条目数 > 300、
`BOOT-INF/lib/` 非空；任一不满足就退出码 1。**它只在 jar 真的坏了时才失败**，
失败文案会指向处置方式。

这条校验是踩出来的：一次打包过程中 `target/app.jar` 有几十秒是 1.66 MB 的
瘦包（依赖还没 repackage 进去、没有 `BOOT-INF`、没有 `Main-Class`），恰好在这个
窗口被复制出去当验证对象；更早一次是 `BOOT-INF/classes` 只有 377 个条目
（`DataSourceRegistry` 缺失），启动报 `NoClassDefFoundError`，靠人数条目才发现。
所以校验**不允许降级成警告** —— 这类问题漏到现场的表现是「启动即崩」。

产物在 `dist/`：`zing-ccr-platform-v<版本>.zip` 与同名 `.sha256`。

出包脚本会依次过 9 道闸门，**任何一道不过就中止，不产生半成品**：

| # | 闸门 | 为什么必须挡 |
|---|---|---|
| 1 | 版本一致性 | `-SNAPSHOT` 不许交付；包名与 pom 版本必须一致 |
| 2 | 仓库门禁 | 命名 / 行尾 / 涉密已有问题时，包也不该出 |
| 3 | 构建 + 成品完整性 + 驱动完整性 | 瘦包/半包会「启动即崩」；jar 内缺 mariadb / dm 驱动时，无客户端现场就装不上 |
| 4 | 编译 `DbInit.class` | `.gitignore` 排除了 `*.class`，不显式编译则包内无 JDBC 兜底通道 |
| 5-6 | 结构 + SQL 脚本齐全 | 少一份脚本会静默少表，装完才发现（份数以脚本内的 `expected` 清单为准） |
| 7 | VERSION.txt / sha256.txt | **在压缩前生成**，否则进不了包 |
| 8 | 打包 | 自写 ZIP 写入器（UTF-8 标志位），`jar` 命令会把中文名压成乱码 |
| 9 | 解压回验 | 真解一次，确认关键文件与中文文件名在 zip 里没丢没坏 |

包内结构（严格按《打包与版本管理规范》§2.3）：**顶层目录固定为 `zing-ccr`，不带版本号**（§2.4）。

```
zing-ccr/                       ← 固定名：升级 unzip -o 覆盖到同一个目录
├── setup.sh                    ← 一键入口（= install.sh + 自动带参数文件）
├── install.sh                  ← 实际安装逻辑
├── ccr-install.conf.example    ← 参数模板（也可不填，直接跑让脚本提问）
├── VERSION.txt / sha256.txt    ← 版本信息在这里，不在目录名里
├── app/zing-ccr-platform-v1.0.0.jar
├── config/application.example.yml  application.b-dm.example.yml
├── sql/{mysql,dm}/001~019.sql  ← 17 份自动执行（38 张表）+ 3 份可选
├── tools/db-init/{DbInit.java,DbInit.class}
└── docs/
```

> 包里**绝不含** `config/application.yml` 与 `conf/ccr.env`（真实库地址、口令、脱敏密钥）。
> 出包脚本会显式检查这两项，出现即中止。
> 这两个文件在**首次安装后**生成在包内，升级时随 `unzip -o` 原样保留。

## 现场一键安装（推荐）

```bash
# 1) 校验完整性
sha256sum -c zing-ccr-platform-v1.0.0.zip.sha256

# 2) 解压（-o 覆盖到已有的 zing-ccr/，不产生新目录）
unzip -o zing-ccr-platform-v1.0.0.zip
cd zing-ccr

# 3) 一键安装
bash setup.sh
```

`bash setup.sh` 会逐项询问库地址、账号、口令（**不用先手改任何文件**），
答完自动存到 `ccr-install.conf`，**下次重跑不再问**。

### 有参数文件时（无人值守）

```bash
cp ccr-install.conf.example ccr-install.conf
chmod 600 ccr-install.conf
vi ccr-install.conf          # 填库地址、账号、口令；A 院 DB_DIALECT=mysql
bash setup.sh --env=ccr-install.conf
```

同目录有 `ccr-install.conf` 时连 `--env` 都可省略。

### 升级（不产生新目录）

```bash
unzip -o zing-ccr-platform-v1.0.1.zip   # 覆盖到现有 zing-ccr/
cd zing-ccr && bash setup.sh --skip-db  # 库已建好，只换 jar 与配置
```

`config/`、`conf/`（含脱敏密钥）、`ccr-install.conf` 全部原样保留。
**`conf/ccr.env` 必须保留**：里面的 `CCR_DEID_KEY` 建库后不可更换。

常用变体：

```bash
bash setup.sh --env=ccr-install.conf --no-start   # 只建库建表 + 生配置，不启动
bash setup.sh --skip-db                          # 库已由 DBA 建好，只起服务
bash setup.sh --env=ccr-install.conf --init-db    # 确认是全新库，强制初始化
```

### 参数文件内容（A 院示例）

```bash
DB_DIALECT=mysql
# ⚠️ 值里有 < > 必须用单引号包住：本文件由 bash 解析，裸写的 < 会被当成重定向，
#    整个文件直接语法报错（而那时还没读到任何变量，报错看起来像"引号没配平"）。
ICU_URL='jdbc:mariadb://<HOST>:<PORT>/zing_icu_db_prod?useSsl=false'
DOC_URL='jdbc:mariadb://<HOST>:<PORT>/zing_doctor_db_prod?useSsl=false'
RESEARCH_URL='jdbc:mariadb://<HOST>:<PORT>/zing_ccr_db_prod?useSsl=false'
ICU_SCHEMA=zing_icu_db_prod
DOC_SCHEMA=zing_doctor_db_prod
ICU_USER='<只读账号>'
ICU_PWD='<口令>'
DOC_USER='<只读账号>'
DOC_PWD='<口令>'
RESEARCH_USER='<读写账号>'
RESEARCH_PWD='<口令>'
DEPLOY_MODE=colocated
# LIS 三项编码：必填，无默认值。缺失时脚本拒绝生成配置（不是警告，是停手）。
# A 院 502227/502330/502338；B 院 200050/100010/100210
LIS_PLT_CODE=
LIS_BIL_CODE=
LIS_CRT_CODE=
```

> ⚠️ **填错不报错、只让数据静默变化**的是 `LIS_*_CODE` 三项：
> 必须一起换（A 院 502227/502330/502338，B 院 200050/100010/100210）。
> 只改其中一两项会生成跨院混搭编码，抽到 0 行的项不报警。
>
> **自 2026-11 起这三项没有默认值了。** 原先缺省填 A 院编码，导致 B 院漏传时
> 配置"不是空的"、启动自检放行、服务照常起来，但 LIS 一行都抽不到，
> 对账还报「通过 0 = 0」。现在缺任何一项都会直接拒绝生成配置并列出缺哪项。
> 核对方法：`SELECT item_code,item_name FROM config_lis_item`，
> 确认名称后再填（易混编码见下方「LIS 项目编码为什么必须在部署时给定」）。
>
> `OBSERVE_SOURCE` 已随代码删除（2026-11）：5 张模块表统一取 `_record`，
> 不存在「按站点选 record 还是 history」这个决策，详见 T3.1。早期版本的
> 参数文件里若还留着这一行，删掉即可——脚本不再读取它。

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
DB_DIALECT=dm ... bash deploy/install.sh
```

| 参数 | 说明 |
|---|---|
| `--skip-db` | 跳过建库建表（DBA 已手工执行过 SQL 时用） |
| `--init-db` | 探测不到业务表时强制按全新库初始化 |
| `--no-start` | 只备好库与配置，不启动服务 |
| `DB_DIALECT` | `mysql`（A 院）/ `dm`（B 院）。不填时从已有配置的 JDBC 前缀反推 |
| `LIS_PLT_CODE` 等 | LIS 三项编码，**必填且无默认值**；缺失时拒绝生成配置 |

脚本会在 `config/application.yml` 与 `conf/ccr.env` 生成外挂配置与脱敏密钥
（两者均已 `.gitignore`，**绝不入库**）。密钥建库后不可更换——
换掉会让 `map_patient` 里已生成的哈希全部对不上，历史患者标识失去关联能力。

### 建表可重复执行（幂等）

`sql/` 下 17 份自动执行的脚本全是**裸 `CREATE TABLE`，不带 `IF NOT EXISTS`**
（达梦 8.x 不支持该子句，且同一份脚本要兼容两种方言，方言特性不能进 SQL）。
**幂等不在 SQL 里，而在 `tools/db-init` 的 `DbInit`**：建表/建索引/建序列/加列/列注释
在执行前先查元数据，对象已存在则跳过并打印「[DB] 表已存在，跳过: xxx」。
唯一的数据语句（013 的初始管理员）写成 `INSERT ... SELECT ... WHERE NOT EXISTS`。

> `ALTER TABLE ... DROP PRIMARY KEY, ADD PRIMARY KEY`（020 用的形态）**不在这套幂等分派里**，
> 所以 020 刻意不进 `SQL_FILES`，否则每次部署都会重建 7 张事实表。

**所以：中途失败或中断后，直接重跑 `install.sh` 即可，不需要 DROP 库。**
全新库 → 全部创建；已有库 → 全部跳过；半成品库 → 缺什么补什么。

判据不是「有没有报错」，而是**建完之后的逐表复核**：`install.sh` 会按 `KEY_TABLES`
单独查每一张关键表，缺表一律以非 0 退出。因此「跳过」与「没建成」在输出上完全可分，
不会出现「看起来成功、实际只建了一半」。

### 达梦：空模式必须先建出来（删库重建会撞上）

达梦驱动在**连接阶段**就校验 `schema` 是否存在，不存在直接报
`无效的模式名[zing_ccr_db_prod]` —— 这是**建连失败**，不是你账号或口令错了。
而建模式的那条 `CREATE SCHEMA` 在 `001_schemas.sql` 里，它需要先连上才能执行。

于是「库被删掉了」这件事会陷入死锁：

```
连接串带 schema= → 模式不存在 → 连不上 → 001 的 CREATE SCHEMA 跑不到 → 模式永远不存在
```

**`install.sh` 已经自己处理这一步**：建表前会用一个「不带 `schema=` 的引导连接串」
把模式先建出来（JDBC 优先、`disql` 次之），建完再回到带 `schema=` 的正常串。
所以正常情况下你不需要手工干预。

只有一种情况要人来做：建模式的账号没有 `CREATE SCHEMA` 权限。此时脚本会明确报错，
用任意能连库的客户端（`disql` / DM 管理工具）执行一次即可：

```sql
CREATE SCHEMA zing_ccr_db_prod AUTHORIZATION SYSDBA;
```

> **注意**：执行这句时用的连接**不能带 `schema=` 参数**，否则同样连不上。
> 也因为如此，`schema=` 不能从最终配置里删掉 —— 运行期有 SQL 靠默认模式定位
> （登录查询 `SELECT ... FROM job_sys_user` 就不带前缀），删了会把「连不上」
> 换成「登录失败」。

> 历史说明：早期版本刻意不做幂等，理由是「已存在就跳过会让失败后的重跑看起来成功」。
> 该担心成立的前提是「跳过之后分辨不出来」，而逐表复核恰好解决了这一点。
> 不做幂等的代价则全由现场承担：中断一次就只能人工 DROP 整个库。

## 部署步骤

```bash
# 1. 解压交付包（顶层目录固定为 zing-ccr，升级覆盖同一目录）
unzip -o zing-ccr-platform-v1.0.1.zip

# 2. 镜像不需要手工导入：tar 就在包内 image/ 下，
#    install.sh 发现本地没有镜像时会自动 docker load。
#    若包内没有 image/，在本机直接构建（用包内 jar，不需要 src/ 或 pom.xml）：
#      bash build-image.sh
#    它会实测本机已有镜像里哪个是 Java 21，找到就 --network=none 纯离线构建；
#    一个都没有时才提示你去 docker load 基础镜像：
#      docker pull eclipse-temurin:21-jre-alpine   # 在有外网的机器
#      docker save eclipse-temurin:21-jre-alpine -o temurin21.tar
#      docker load -i temurin21.tar                # 在现场机器
#    已有某个含 Java 21 的镜像（名字随意）时也可直接指定：
#      BASE_IMAGE=<镜像名:tag> bash build-image.sh
#
#    确实要手工导入时：
#    docker load -i zing-ccr/image/zing-ccr-platform-v1.0.1-image.tar

# 3. 一键安装（推荐；生配置、建库建表、起服务、等健康检查，见上节）
cd zing-ccr && bash setup.sh --env=ccr-install.conf

# —— 或手工分步 ——
# 3a. 准备配置与口令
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

# 2b. DBA 按目标库方言执行初始化
#    最省事的方式是执行打包时合成的那一份（17 份已合并，一条命令）：
#      mysql -h <HOST> -P <PORT> -u <USER> -p < sql/mysql/install-all.sql
#      disql <USER>/<PWD>@<HOST>:<PORT> `start sql/dm/install-all.sql`
#    也可在 sql/<dm|mysql>/ 下按编号逐份执行 001 到 014，一个都不能少。
#    DM8 先替换 001_schemas.sql 中的 <RESEARCH_RW_USER>（仅此一处，全量替换即可）
#    ⚠️ 这些脚本本身是裸 CREATE TABLE，但由 DbInit 执行时会「已存在就跳过」，
#       因此可重复执行；若用 mysql/disql 客户端直接跑 install-all.sql，
#       对象已存在会报错（那是客户端没有幂等分派，不是脚本坏了）。
#    只执行 001/002 会让 ETL 因任务队列表或 STG 表缺失而失败。
#    漏执行以下脚本不会让启动失败，但会静默失去对应能力：
#      011_etl_checkpoint  断点续跑（长装载中断后必须从头再来）
#      012_table_stat      首页统计快照（页面回退到对全表 COUNT，会很慢）
#      013_sys_user        登录账号表（**登录直接失败**，不是静默问题）
#      014_fact_revision   修订层（改值前的旧值无法落库，当前值统计不受影响）
#
#    单库方案：stg/core/derived/research 四个配置值均为 zing_ccr_db_prod，
#    四层靠 stg_ / dim_ / fact_ / derived_ / research_ / job_ 等表名前缀区分。
#    配置、建库和建表脚本统一裸写小写，不加双引号。
#    MySQL 侧 001 带 IF NOT EXISTS 可重跑；DM8 侧不支持该子句，重跑会报「模式已存在」。
#    后续建表脚本是否可重跑以各文件头部说明为准，不要盲目重复执行。

# 4. 启动（tag 必须与 docker load 后的实际镜像一致）
IMAGE=zing-ccr-platform:v1.0.0 sh run.sh
```

## 两项没有默认值的必填配置

以下两项**留空或填错都会让启动自检直接失败**，且失败原因各不相同。
它们不是「有默认值可以忽略」的选项——两院实测值完全不同，
猜错既不会报错，也只会让数据静默变化。

| 配置项 | 取值 | 填错的后果 |
|---|---|---|
| `datasources.icu.lis-sofa-codes` | 3 个 LIS 项目编码：血小板计数 / 总胆红素 / 肌酐 | 留空则 LIS 整表抽不出来（上亿行）；填成另一院的编码则**抽到 0 行，而对账仍显示「通过 0 = 0」**，`fact_lab` 永久为空且不报警 |
| `deid.hmac-key` | 至少 32 字节随机串，由 `ccr.env` 注入 | 启动即拒。**建库后不可更换**，换了等于全部患者标识重新脱敏，历史关联全断 |

**已实测的两院值**（按当前院选一组，不要混用）：

| 侧 | `lis-sofa-codes` |
|---|---|
| A 院（MariaDB） | `502227` / `502330` / `502338` |
| B 院（达梦） | `200050` / `100010` / `100210` |

> `datasources.icu.observe-source` 已删除，不再是配置项。5 张模块表统一取
> `_record`（实测均带业务键唯一键，本身就是当前值），`_history` 缺
> `item_unit` / `del_flag` 且不是全量。详见《开发任务清单》T3.1。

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
| 10 | 7 张事实表主键不含 `load_batch`（存量库未跑 020 即退出） | 应用启动 |

> 第 10 项为什么也做成硬失败：装载器已改用 `REPLACE INTO`，判重依据就是主键。
> 若库侧主键仍带着 `load_batch`，跨批次重复会**静默回归**——不报错，
> 只是查询时同一行被统计两遍。实测吃过这个亏：`fact_score` 曾静默积累
> 56 万条重复（占 98%）。见下节。

## 存量库升级：020 事实表主键迁移

**全新安装不需要做这一步**——`005_p2_facts.sql` 建表时主键已不含 `load_batch`。

只有「库是旧版本装的、代码升级到 v1.0.1 及以上」时才需要执行
`sql/{mysql,dm}/020_fact_pk_drop_batch.sql`：

```bash
# 1) 停服务。systemd 托管时必须用 systemctl，绝不能 pkill：
#    unit 里 Restart=always + RestartSec=10，pkill 后 10 秒自动拉起，
#    正好撞进 DM 侧「DROP 与 ADD 之间表无主键」的窗口 → 写入即产生重复行。
systemctl stop ccr-research
systemctl is-active ccr-research        # 验收：inactive
# 2) 跑第 0 节前置检查：要迁的那几张表都必须 total_rows = biz_keys
#    （有重复时 ADD PRIMARY KEY 会失败，别跳过这一步）
#    ⚠️ DM 侧时间列必须套 TO_CHAR，裸拼 TIMESTAMP 会报类型不匹配（018 同口径）
# 3) 留维护窗口执行迁移：只要迁第 0 节点名的那几张，不要 7 张全跑
#    （已迁移的表重跑只是白重建；7 张全量是 2,700,084 行 / 2.4 GB）
#    （逐步命令、逐表小节号与回滚方案见 docs/020主键迁移作业单.md）
#    ⚠️ DM 侧 DROP CONSTRAINT 与 ADD CONSTRAINT 是两条语句，必须逐条执行
# 4) 跑第 2 节复核：主键不应含 load_batch，且 load_batch 列必须仍然存在
```

> **只迁该迁的那几张。** `020` 脚本第 1 节列的是 7 张表的完整清单，为「一个都没迁」
> 的老库准备；现场通常只差 1~3 张（B 院与 NWSC-ICU-04 都是 `fact_input` /
> `fact_output` / `fact_medication` 三张）。`install.sh` 第 3 步的报错会直接点名
> 差哪几张、各自对应第 1 节的哪个小节（1.5 / 1.6 / 1.7）。
> 多跑不给任何好处，反而多担几次「DM 侧 DROP 与 ADD 之间表无主键」的窗口。
>
> **作业单以 DM8 + systemd 为主干**（NWSC-ICU-04 即此形态），MySQL / Docker
> 的差异集中在作业单 §11。两边的迁移语法**不通用**：DM 是两条语句、MySQL 一条。

该脚本**刻意不自动执行**（已登记在 `OPTIONAL_SQL_FILES`）：
迁移要重建整表，不能在无人值守的部署流程里跑。
但「不自动执行」不等于「可以忘」——漏跑会被启动自检第 10 项挡住，服务拒绝启动。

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
| `application.yml 未挂载` 但文件确实存在 | **SELinux enforcing**（麒麟 / RHEL 系）拒挂载，容器内看不到该文件 | 挂载改 `:ro,z`；install.sh 与 run.sh 已按 `/sys/fs/selinux/enforce` 自动追加 `:z` |
| `application.yml 不可读` | 宿主机文件权限 600 | `chmod 0644` 或属主改 10001 |
| `/app/data 不可写` | 宿主机目录属主不对 | `chown -R 10001:10001 /opt/ccr/data` |
| `deid.hmac-key 未配置` 或长度不足 | `ccr.env` 缺少有效 `CCR_DEID_KEY` | 注入至少 32 字节随机密钥并永久保管，不要在建库后更换 |
| `exec format error` | 镜像架构与宿主机不符（x86 出包 → ARM 麒麟） | `docker load` 不报错、`docker run` 才报。按 `VERSION.txt` 的 `image_arch` 换同架构的包；不要用 qemu 硬跑（ETL 跑不完）。install.sh 已按 `uname -m` 前置校验 |
| 反复重启、日志无自检输出 | 内存不足被 OOM kill | 查 `docker inspect ccr --format '{{.State.OOMKilled}}'` |
| 容器内存远超 4g、未被告警限制 | 内核未启用 cgroup memory，`--memory` 被静默忽略 | 安装时会检测并告警；cgroup v1 加 `cgroup_enable=memory swapaccount=1` 后重启 |
| 容器反复重启、`docker logs` 报 `时区仍为 … 而非 +0800` | 镜像缺 tzdata 且未传 `TZ`（entrypoint 的硬失败，防的是时序数据偏移 8 小时） | 补 `-e TZ=Asia/Shanghai`；离线构建时 entrypoint 已用 `TZ=CST-8` 兜底 |
| 服务正常但浏览器连不上 2003 | 麒麟默认 firewalld 拦 | `firewall-cmd --permanent --add-port=2003/tcp && firewall-cmd --reload`（install.sh 会探测并提示） |
| ETL 时序指标按天错位 | 系统时钟漂移（NTP 未同步） | `timedatectl set-ntp true`；内网有 NTP 服务器时先改 `/etc/systemd/timesyncd.conf`（install.sh 会探测并提示） |
| 达梦建表后中文注释乱码 | 系统 locale 非 UTF-8，`disql` 按客户端 locale 转码 | `export LANG=zh_CN.UTF-8` 后重跑（install.sh 会探测并提示） |
| `app.log` 写满根分区 | 无日志轮转，ETL 日志量大 | 已在 `application.yml` 内置 logback 轮转：单文件 100MB、总上限 2GB（`total-size-cap`），到限自动清最旧的 |

## 发行版差异（Debian 12 / 银河麒麟 V10 / 统信 UOS）

镜像与 jar 都是同一份，差异只在宿主机环境。install.sh 会就地探测，不按发行版 ID 分支。

| 项 | Debian 12 | 银河麒麟 V10 | 处置 |
|---|---|---|---|
| Docker | `docker.io` | `docker-ce`，或只给 podman / iSulad | 本项目按 docker CLI 语义编写（`--memory`/`--cpus`/`--env-file`/restart 策略）。检测到 podman/iSulad 而无 docker 时只告警并给出两条路，不自动转换 |
| 安全模块 | AppArmor（不影响挂载） | **SELinux / KySec** 可能拦挂载或拦执行 | 卷自动加 `:z`；KySec 执行控制可能拦 `java -cp` 的 DbInit 通道，需加白名单 |
| `awk` | 默认 **mawk** | gawk | install.sh 用最小用例判定 awk 能力（`sprintf("%c")` + 动态 `gsub`），不满足则要求装 gawk |
| `unzip` | 精简安装常缺 | 常缺 | 缺失且无 `jar` 时 JDBC 兜底通道失效，安装时明确告警并给出本机包管理器的安装命令 |
| Java | 默认 17 | 默认 8/11 或自带毕昇 JDK | 直连模式要求 21；否则走容器（镜像内已含 JRE 21） |
| `sh` | dash | bash 链为 sh | run.sh / entrypoint.sh 全 POSIX，无 bashism |
| 防火墙 | 默认无规则 | `firewalld` 默认拦 | 放行 2003 |
| 中文 zip 解压 | Info-ZIP 对 UTF-8 标志位支持不全 | 同上 | 包里中文文档名可能乱码，改用 `bsdtar -xf` 或 `python3 -m zipfile -e` |

**架构**：`VERSION.txt` 的 `image_arch` 记录了镜像架构（`pack.js` 从 `docker image inspect` 读）。
ARM 机型（飞腾 / 鲲鹏）必须在同架构机器上出包，或 `docker buildx --platform linux/arm64`（需 QEMU，且构建慢）。

## 离线添加数据库驱动（《离线添加驱动的步骤》）

**当前运行期只支持两种库：MariaDB 与达梦 DM8。** 判断依据是 `pom.xml` 里内置了
`org.mariadb.jdbc:mariadb-java-client` 与 `com.dameng:DmJdbcDriver18` —— 不是"文档说支持"，
而是"jar 在包里"。

页面上 `设置 → 数据源配置` 的其余九种类型仍可**登记、校验、导出**，但它们带
`仅配置留档，运行时未适配` 徽标。这个徽标不是保守，是实测口径：

> **无法实测的驱动等于制造"已支持"的假象，而打包漏驱动比根本没有驱动更糟。**
> 「没有」至少会在第一次选它的时候暴露；「漏打包」会在本地一切正常、交付到院方
> 一启动就 `ClassNotFoundException`，而那时已经没人记得当初为什么以为它支持。

### 步骤

1. **把 jar 拿到现场**（两条路，按驱动是否在中央仓库选）
   - 中央仓库有（Oracle / SQL Server / PostgreSQL / openGauss / SQLite / OceanBase）：
     在有外网的机器上 `mvn dependency:get -Dartifact=<group>:<artifact>:<version>`，
     从本地仓库 `~/.m2/repository/...` 取那个 jar。
   - 中央仓库没有（人大金仓 `kingbase8`、南大通用 GBase 8a）：只能向厂商或院方索取，
     版本必须与现场集群版本对应（金仓 V8 与 V7 的驱动类名不同）。
2. **进 pom 二选一，`scope` 必须是 `runtime`**

   ```xml
   <!-- 方式 A：jar 放到部署目录 lib/ 并用 system scope —— 不推荐，system 已废弃 -->
   <!-- 方式 B（推荐）：先装进本地仓库，再按普通依赖声明 -->
   ```

   ```bash
   mvn install:install-file \
     -Dfile=/path/ojdbc11.jar \
     -DgroupId=com.oracle.database.jdbc -DartifactId=ojdbc11 \
     -Dversion=23.4.0.24.05 -Dpackaging=jar
   ```

   ```xml
   <dependency>
     <groupId>com.oracle.database.jdbc</groupId>
     <artifactId>ojdbc11</artifactId>
     <version>23.4.0.24.05</version>
     <!-- 必须 runtime：既要在打包时进 BOOT-INF/lib，又不该被业务代码编译期引用 -->
     <scope>runtime</scope>
   </dependency>
   ```

3. **确认真的进了包**（这一步不能省，它就是本节存在的理由）

   ```bash
   unzip -l target/app.jar | grep -i ojdbc        # 期望看到 BOOT-INF/lib/ojdbc11-*.jar
   unzip -l dist/zing-ccr-platform-v*.zip | grep -i app.jar
   ```

   `mvn dependency:tree -Dincludes=<group>` 显示有依赖**不等于**进了包：
   `scope=provided`、`optional=true`、或 `spring-boot-maven-plugin` 的
   `<excludes>` 里写了它，都会让 jar 在编译期存在、运行期消失。

4. **补 `DatabaseCatalog` 的登记**（否则页面仍显示"未适配"）
   在 `src/main/java/com/ccr/web/settings/DatabaseCatalog.java` 里把对应那一行的
   `runtimeSupported` 改成 `true`，`runtimeNote` 改成实际驱动版本；
   若该库与 MySQL 的方言差异较大（分页、标识符引号、日期字面量、空串即 NULL），
   还要在 `QueryDialect` 里补方言分支 —— **只补驱动不补方言，症状是某一页
   偶发 SQL 语法错误，而不是启动失败。**

5. **实测三项**（本地跑通不算）
   - `GET /api/settings/datasources` 里该类型不再带徽标；
   - `POST /api/settings/datasources/check` 用真实地址能连上（不是只看配置合法）；
   - 用该库做一次真实抽取，确认分页与日期列没有偏移。

> ⚠️ **不要**为了让打包命令通过而把 `scope` 改成 `provided` 或加 `optional`。
> 包能出来、本地能跑、现场起不来 —— 这是最难查的一类交付事故。

## DM 侧列宽：研究侧 1:1 的已知偏差与现成 ALTER

**结论先说**：临床数据层（004/005/006）的 DM 脚本一直按「中文字符数 × 3」声明
`VARCHAR`（`LENGTH_IN_CHAR=0` 按字节计，依据
`docs/事实层与DQ列契约.md`「DM 侧长度一律是 MySQL 侧的 3 倍」）。
**研究侧（028/030）历史上是 1:1**，即 DM 的 `VARCHAR(128)` 只容 42 个汉字。
033/034/035/036/038 自本批起已按 ×3 对齐；**030 只有一个例外列
`job_notify_message.content` 改成了大文本**（见下），其余仍 1:1 ——
028/030 的**表结构未改**（已上线脚本不在这轮改整族结构，
避免既有库出现「脚本与库不一致」）。

**影响面**：真正的风险只在承载中文自由文本的列。各类 `*_code`、`status`、
`tenant_id`、`*_by` 都是 ASCII，按字节与按字符同宽，1:1 无风险 ——
所以下面的附录只列中文列。

**真正会撞的两处**：

1. `job_home_content.body`：原本 `VARCHAR(2000)`，DM 只容 666 个汉字，
   贴一条 700 字公告就会「MySQL 院正常、DM 院截断报错」。
   该列已改为 MySQL `TEXT` / DM `CLOB`（公告正文长度不可预估，用大文本比调大
   VARCHAR 更诚实），并在 `HomeService.saveContent` 补了标题 100 字、正文 20000 字
   的上限校验 —— 超限返回明确文案，不再让 DM 的截断错误顶到用户脸上。
2. `job_notify_message.content`：这一列装的是**模板渲染后的成品正文**，
   长度由规则模板决定：`MULTI-CHANNEL` 聚合类模板把多渠道报文拼成一段，
   轻易超过 666 个汉字。**截断一条通知正文比换个更宽的列危险得多** ——
   收件人看到的是被切掉一半的报文，且没有任何迹象表明它被切过。
   该列已改为 MySQL `TEXT` / DM `CLOB`；应用侧仍保留 2000 字符的防御上限
   （`NotifyEngine.insertRow` 的 `clip`），那是「本来就不该发这么长的通知」，
   与列宽是两件事：前者可观测，后者静默。

**需要现场手工执行时的现成语句**（DM8，`MODIFY` 是 Oracle 风格，本仓库
`dm/024_stay_flags_unknown.sql` 已在用）。改列宽会重写表，**先在备库跑、
确认耗时与锁影响**，再上生产：

```sql
-- 028 主题与成果（只列中文列）
ALTER TABLE zing_ccr_db_prod.research_topic MODIFY (topic_name VARCHAR(384));       -- MySQL 128
ALTER TABLE zing_ccr_db_prod.research_topic MODIFY (research_field VARCHAR(192));   -- MySQL 64
ALTER TABLE zing_ccr_db_prod.research_topic MODIFY (topic_desc VARCHAR(3000));      -- MySQL 1000
ALTER TABLE zing_ccr_db_prod.research_topic_tag MODIFY (tag_name VARCHAR(192));     -- MySQL 64
ALTER TABLE zing_ccr_db_prod.research_topic_tag MODIFY (tag_desc VARCHAR(1500));    -- MySQL 500
ALTER TABLE zing_ccr_db_prod.research_topic_achievement MODIFY (title VARCHAR(900));     -- MySQL 300
ALTER TABLE zing_ccr_db_prod.research_topic_achievement MODIFY (authors VARCHAR(1500));  -- MySQL 500
ALTER TABLE zing_ccr_db_prod.research_topic_achievement MODIFY (journal VARCHAR(600));   -- MySQL 200
ALTER TABLE zing_ccr_db_prod.research_topic_achievement MODIFY (note VARCHAR(3000));     -- MySQL 1000

-- 030 通知（只列中文列；content 不在其中，见下面单独一段）
ALTER TABLE zing_ccr_db_prod.job_notify_message MODIFY (title VARCHAR(600));        -- MySQL 200
ALTER TABLE zing_ccr_db_prod.job_notify_message MODIFY (send_detail VARCHAR(3000)); -- MySQL 1000
ALTER TABLE zing_ccr_db_prod.job_notify_rule MODIFY (rule_name VARCHAR(384));       -- MySQL 128
ALTER TABLE zing_ccr_db_prod.job_notify_rule MODIFY (title_template VARCHAR(600));  -- MySQL 200
ALTER TABLE zing_ccr_db_prod.job_notify_rule MODIFY (content_template VARCHAR(6000)); -- MySQL 2000
ALTER TABLE zing_ccr_db_prod.job_notify_rule MODIFY (remark VARCHAR(1500));         -- MySQL 500
ALTER TABLE zing_ccr_db_prod.job_notify_channel MODIFY (channel_name VARCHAR(384)); -- MySQL 128
ALTER TABLE zing_ccr_db_prod.job_notify_channel MODIFY (remark VARCHAR(3000));      -- MySQL 1000
```

`job_notify_message.content` 的宽列变更**不能**混进上面那段：
MySQL 一条 `MODIFY content TEXT` 就够，DM8 上 VARCHAR→CLOB 多数版本
不允许原地改（会报 ORA-22858 那一类错），需按「加临时列 → 搬数据 → 删旧列 → 改名」走：

```sql
-- MySQL / MariaDB（一条即可）
ALTER TABLE zing_ccr_db_prod.job_notify_message MODIFY content TEXT;

-- DM8：先试原地改
ALTER TABLE zing_ccr_db_prod.job_notify_message MODIFY (content CLOB);
-- 若报「不能更改数据类型」之类，改走四步（顺序不能换：
-- 先加列搬数据，再删旧列，最后一刻才改名，中途失败也能回退）
ALTER TABLE zing_ccr_db_prod.job_notify_message ADD (content_clob CLOB);
UPDATE zing_ccr_db_prod.job_notify_message SET content_clob = content;
COMMIT;
ALTER TABLE zing_ccr_db_prod.job_notify_message DROP COLUMN content;
ALTER TABLE zing_ccr_db_prod.job_notify_message ALTER COLUMN content_clob RENAME TO content;
COMMENT ON COLUMN zing_ccr_db_prod.job_notify_message.content
    IS '通知正文（CLOB；模板渲染后的成品，超长由应用侧截断并留痕），完整内容看关联对象';
```

改完用 `SELECT * FROM ALL_COL_COMMENTS WHERE TABLE_NAME='...'` 核对注释还在
（`MODIFY` 不会清掉注释，但重写表时值得看一眼），并按
`node tools/check-dbinit.js` 与一次真实写入回归。

> 新建库**不需要**执行上面这段：033/034/035/036/038 的 DM 脚本已经是 ×3，
> 030 的 `content` 建库就是 `CLOB`，028/030 其余列在建库时仍 1:1 ——
> 若这台库是本次新建且只装研究侧，直接按附录补齐即可。

## 尚未验证

本目录产物**未经实际构建验证**（当前环境无 Docker）。已验证项：脚本语法、关键约束逐项检查、YAML 结构、无硬编码凭据。

**首次构建后必须实测**：镜像体积是否 < 400 MB、`HEALTHCHECK` 是否正常、非 root 用户能否读写外挂卷。
