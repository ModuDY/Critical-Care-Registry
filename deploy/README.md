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
| `Dockerfile` | 运行镜像（多阶段，仅 jar + 前端静态资源） |
| `entrypoint.sh` | 容器内启动前置检查，失败即 `exit 1` |
| `application.example.yml` | 配置样例，**含占位符，实施时须替换** |
| `run.sh` | 宿主机启动脚本，带内存/CPU 限流 |
| `sql/<dm\|mysql>/001_schemas.sql` | DBA 首次创建四个科研 schema（全小写，DM 侧需替换账号占位符） |
| `sql/<dm\|mysql>/002_p1_identity.sql` | P1 患者/住院/停留 crosswalk |

## 部署步骤

```bash
# 1. 导入镜像（内网离线交付）
#    tar 名与 tag 均随版本变化，取交付包内 VERSION.txt 的值
docker load -i zing-ccr-platform-v1.0.0-image.tar

# 2. 准备配置与口令
mkdir -p /opt/ccr/{config,data,logs}
cp application.example.yml /opt/ccr/config/application.yml
vi /opt/ccr/config/application.yml      # 替换所有 <占位符>

cat > /opt/ccr/ccr.env <<'EOF'
ICU_PWD=xxx
DOC_PWD=xxx
RESEARCH_PWD=xxx
EOF
chmod 600 /opt/ccr/ccr.env

# 3. DBA 按目标库方言执行初始化（仅首次；脚本不会由应用自动执行）
#    DM8 先替换 001_schemas.sql 中的 <RESEARCH_RW_USER>（仅此一处，全量替换即可）
#    sql/<dm|mysql>/001_schemas.sql
#    P1 再执行 sql/<dm|mysql>/002_p1_identity.sql
#
#    注意：schema 名一律**全小写**（icu_stg/icu_core/icu_derived/icu_research），
#    必须与 application.yml 的 datasources.research.schemas 逐字一致。
#    DM8 侧脚本已用双引号强制保留小写——不加引号时 DM 会自动转大写存储，
#    与配置的小写对不上，应用启动报「模式不存在」。
#    MySQL 侧 001 带 IF NOT EXISTS 可重跑；DM8 侧不支持该子句，重跑会报「模式已存在」，
#    请先按脚本内的注释做执行前自检，只执行缺失的那几条。

# 4. 启动
sh run.sh
```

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
INFO  schemas: ICU_STG/ICU_CORE/ICU_DERIVED/ICU_RESEARCH 就绪
```

## 常见启动失败

| 现象 | 原因 | 处理 |
|---|---|---|
| `application.yml 未挂载` | 卷未挂载或路径错 | 检查 `-v /opt/ccr/config:/app/config:ro` |
| `application.yml 不可读` | 宿主机文件权限 600 | `chmod 0644` 或属主改 10001 |
| `/app/data 不可写` | 宿主机目录属主不对 | `chown -R 10001:10001 /opt/ccr/data` |
| 反复重启、日志无自检输出 | 内存不足被 OOM kill | 查 `docker inspect ccr --format '{{.State.OOMKilled}}'` |
| 时区 WARN | 未传 `TZ` | 补 `-e TZ=Asia/Shanghai` |

## 尚未验证

本目录产物**未经实际构建验证**（当前环境无 Docker）。已验证项：脚本语法、关键约束逐项检查、YAML 结构、无硬编码凭据。

**首次构建后必须实测**：镜像体积是否 < 400 MB、`HEALTHCHECK` 是否正常、非 root 用户能否读写外挂卷。
