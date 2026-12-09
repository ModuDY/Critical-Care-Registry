# 重症科研数据库（CCR）

重症医学科研数据平台。**一套程序 + 一份配置，装到一家医院只连该院的库。**

- 工程方案（唯一设计依据）：[docs/重症科研数据库工程方案.md](docs/重症科研数据库工程方案.md)
- 视觉规范（v4.0「墨蓝学术」）：[docs/design/视觉设计规范.md](docs/design/视觉设计规范.md)
- **打包与版本管理**：[docs/打包与版本管理规范.md](docs/打包与版本管理规范.md)
- **表与字段命名**：[docs/表与字段命名规范.md](docs/表与字段命名规范.md)
- **事实层与 DQ 列契约**：[docs/事实层与DQ列契约.md](docs/事实层与DQ列契约.md)
- **验收交底（对甲方）**：[docs/验收差距与补齐方案.md](docs/验收差距与补齐方案.md) —— 27 条清单逐条比对，**现状同步见其 §〇**
- **权限管理实现与验收**：[docs/权限管理实现与验收.md](docs/权限管理实现与验收.md)
- **抽取通道接入（观察项映射网关）**：[docs/抽取通道接入.md](docs/抽取通道接入.md)
- **1.10.0 升级作业单（方向 C 消费水位线）**：[docs/1.10.0-升级作业单-方向C.md](docs/1.10.0-升级作业单-方向C.md) —— **现场升级前必读**，尤其 `051_etl_batch_index.sql` 是必做项而非可选项
- 课题储备：[docs/科研课题储备清单.md](docs/科研课题储备清单.md)
- 开发任务：[docs/开发任务清单.md](docs/开发任务清单.md)
- 单容器部署：[deploy/README.md](deploy/README.md)
- 数据探针：[tools/dm-probe/README.md](tools/dm-probe/README.md)

## 打包速查

```bash
node tools/check-all.js                  # 一次跑完全部静态检查（推荐）
node tools/check-all.js --release        # 出包前，版本检查禁止 -SNAPSHOT

# 单项检查（排查时用）
node tools/check-version.js              # 版本一致性
node tools/check-naming.js               # 表/字段命名校验（对照 308 张源表规律）
node tools/check-eol.js                  # 交付脚本行尾（仓库内须 LF）
node tools/scan-secrets.js               # 涉密与敏感信息扫描
node tools/check-install-hints.js        # install.sh 印给现场的话与包内容是否对得上
```

`check-all.js` 汇总 **11 项**：命名、行尾、版本、涉密、建库幂等、页面脚本语法、
页面渲染断言、静态资源版本号、首帧底色一致、STG 批次取数区间、现场指引与包一致。任一阻断即退出码 1，
但**不会中断其余项**——一次就能看到全部问题。注意涉密扫描的【确认】项
（如文档里的 `<DM_HOST>` 占位示例）需人工判断，不是阻断。

> **`check-install-hints.js` 依赖宿主机的 `awk`**：它真跑一段 awk 去 `020` 脚本里解每张表的小节号。
> 在没有 awk/bash 的 Windows PowerShell 上，它会把「awk 不存在」报成
> 「解析不出小节号 ×7 张表 ×2 方言 = 14 处阻断」——**这是假红，不是脚本缺陷**。
> 判据：14 条全中且每条 stderr 为空，就先确认 `awk` 是否在 PATH 上，别去改 020 脚本。

交付包名固定为 **`zing-ccr-platform-v<版本>.zip`**（版本取自 `pom.xml`）。
当前 `pom.xml` 为 **`1.10.0`**，版本号只认这一处，其余位置（Dockerfile、run.sh）全部由构建参数注入。

**出包后必须核对包自证**（`unzip -p dist/<包名>.zip zing-ccr/VERSION.txt`）：
`version` / `pom_version` / `git_commit` 三者要自洽——按 `git_commit` 检出重建应得到同一版本号。
`pack.js` 的 `rmSync(zipPath,{force:true})` **不拦同名包**，同号重打会静默覆盖上一版，
版本号是唯一可靠的防线；因此**改过 `pom.xml` 就先提交再出包**，别拿未提交的版本号打包。

⚠️ **1.10.0 包是 `--no-image` 产物**（打包机无 Docker）：`VERSION.txt` 里 `image_sha256=not-included`，
**只能宿主机直连部署**（解压后 `bash install.sh --direct`），容器模式装不上。需要容器交付时，
必须在有 Docker 的机器上重跑 `node tools/pack.js`（不带 `--no-image`），不要用同号覆盖——
重打前先把现有的 `--no-image` 包移到 `dist/_revoked/`，否则同名会被静默替换、两份包无从区分。

## 当前进度

| 模块 | 状态 | 实测证据 |
|---|---|---|
| 配置驱动三数据源 | ✅ | MariaDB / DM8 两套配置同一份代码；**达梦验证边界见下方专节** |
| 方言识别（`ProductName`） | ✅ | `MariaDB`→`mysql`，`DM DBMS`→`dm` |
| 同机/分机指纹判定 | ✅ | 同实例判「是」，跨库判「否」并拒绝启动 |
| 启动自检（9 项） | ✅ | 缺配置/只读错/占位符/指纹不符均拒绝启动 |
| 目标 schema 命名约束 | ✅ | 「误填存量库」事故已拦 |
| **登录 + 服务端鉴权** | ✅ | 浏览器实测：未登录 302、API 401 |
| **权限体系（RBAC / 项目成员 / 数据集 ACL / 审计 / 研究录入）** | ✅ | 2026-12-08：六角色 + `ResourceAccessInterceptor` 统一入口校验 + `046_research_data_entry.sql`；2211 项测试 0 失败，含真实浏览器；**未连生产库**（见权限文档「上线前置条件」） |
| **通知与提醒** | ✅ | 站内实测；伦理批件到期 `EthicScanner`（`048`）、里程碑临期三档（`049`）、DQ_ALERT 收件人修正（`047`）。**短信仅报文渲染未投递**、邮件默认 dry-run、移动推送未实现 |
| **20 个功能页面** | ✅ | 页面脚本语法门禁（26 文件 / 25 段脚本）+ 487 项渲染断言通过；浏览器验收覆盖见权限文档 |
| **视觉规范 v4.0「墨蓝学术」落地** | ✅ | 令牌/字号/骨架实测符合；首帧底色一致性门禁通过 |
| **队列：分析单位 / 索引病例 / 住院天数** | ✅ | v1.7.0：写进 `CohortFilter`，9 处调用点同源；`unit=patient` + `index=none` 后端 400 拦 |
| **伦理合规字段与修订记录** | ✅ | `042_project_ethics.sql` + 追加式修订记录；`pre_analysis` 为可选声明、非新必填门槛 |
| **抽取通道（观察项映射网关）** | ✅ | `044`/`045`：登记数据源 → 试抽 → 发布 → 血缘；**真实院方源库接入待现场**（见抽取通道文档） |
| **数据接入工作台（数据源 + 血缘合并）** | ✅ | v1.9.0（`806d77f`），此前两者分散在两页 |
| **单元测试** | ✅ | 2026-12-09 实测 **2266 项 / 0 失败 / 0 错误 / 10 跳过** |
| **仓库门禁** | ✅ | 11 项全通过（有 `awk` 的机器）；`check-install-hints.js` 在无 `awk` 的机器上报 14 条假红（见「打包速查」） |
| 单容器部署产物 | ⚠️ | jar 与离线包可构建（包内自带 JRE，现场无需联网/Docker）；**本机无 Docker，镜像与健康检查未实测** |
| 页面接入真实数据 | ✅ | `PlaceholderData` 已不含任何占位数据，各接口 `placeholder=false`；任务清单 T5.1 的 🔄 待回填 |
| 事实层（T3） | 🔄 | `fact_observation/lab/bloodgas` 取数口径已定案并收敛为单一路径；`fact_output/input/medication` 代码完成、**只做过一轮验证**；6 项 DQ 规则与时序对齐已完成 |
| 派生层（T4） | ⚠️ | SOFA 全链路已通；**APACHE II / KDIGO / 通气·液体平衡·血管活性药当量的临床口径缺陷已离线修正，旧数据须重算、未接取数** |
| **纳排漏斗（T5.6）** | ✅ | `/api/cohort/funnel` 逐级累加 + 自洽校验，15 项新测试 |
| **派生装载骨架收编（T5.7）** | ✅ | 4 份 → 1 份；四加载器内 addBatch/DELETE/Tally 计数归零 |
| 多数据库（Oracle / SQL Server 等 9 种） | ⏸ | 仅配置层留档，运行时未接入；**是否属合同范围待商务确认** |
| 正式账号体系（LDAP / 统一认证，T5.5） | ⬜ | 未做 |
| Docker 镜像实构建（T6.1） | ⬜ | 本机无 Docker |

### 达梦验证边界（交付话术必须按这个说）

两处文档对达梦的表述**不一致，尚未统一**，别在任何场合说「达梦已验证」或「双库均已跑通」：

- [docs/开发任务清单.md](docs/开发任务清单.md) T1.1 / T1.2 记：目标单库 `zing_ccr_db_prod` 已在 MariaDB 与 DM 8.1.4.80 两侧建成并验证可写，DM 建库参数（`CASE_SENSITIVE=0` / `LENGTH_IN_CHAR=0` / `PAGE_SIZE=32768` / `UNICODE_FLAG=1`）为实测值。
- [docs/验收差距与补齐方案.md](docs/验收差距与补齐方案.md) §七 记：**所有达梦结论来自文本对照 + 既有留档，从未在 DM 实例上执行过任何脚本**（含 `020` 主键迁移）。

对外一律采用后者较严的口径，并说明前者只覆盖「目标库建成与参数」这一段；**统一这两处表述是交付前的待办**。

## 构建与测试

```bash
mvn clean package            # 运行全量单测并产出 target/app.jar
mvn test                     # 仅运行全量单测（2026-12-09 实测：2266 项 / 0 失败 / 0 错误 / 10 跳过）

# 以下需先启动服务（连真实库，见下方「演示模式」说明）；脚本在 tests/e2e/，从仓库根执行
node tests/e2e/e2e-test.js         # 登录 → 各页面 → 鉴权 → 各接口契约 → 退出（只断结构，不断数量）
node tests/e2e/e2e-dom-test.js     # 脚本语法、页面结构、规范符合性
node tests/e2e/browser-verify.js   # 真实浏览器逐页导航（需 agent-browser）
node tests/e2e/permissions-browser.js  # 权限与研究录入的无头浏览器验收（由 PermissionHttpTest 桥接，不连现场库）
```

> **e2e 的项数不写进文档**：脚本刻意「只断言结构，不断言数量」（如「KPI 每项都带单位」而非「KPI 共 4 项」），
> 数据量会随 ETL 装载进度变化，把数量写进断言会导致每次装载都要改测试；同理，页面与接口在增加，
> 写死项数会让文档比脚本先过期。**要数字就跑一遍看输出。**
> `e2e-test.js` 必须连真实库才有意义；只验证页面与样式时跑 `e2e-dom-test.js`。
> 账号口令可用环境变量 `CCR_TEST_USER` / `CCR_TEST_PASS` 覆盖（默认 `admin` / `zing@123`）。
> 若部署时用 `CCR_ADMIN_PASS` 改过管理员口令，这里要用同一口令设置 `CCR_TEST_PASS`，否则 e2e 会在登录那一步失败。

前置：JDK 21、Maven 3.9+。达梦驱动不在 Maven 中央仓库，首次需装入本地仓库：

```bash
mvn install:install-file \
  -Dfile=/path/to/DmJdbcDriver18-8.1.3.140.jar \
  -DgroupId=com.dameng -DartifactId=DmJdbcDriver18 \
  -Dversion=8.1.3.140 -Dpackaging=jar
```

## 运行

```bash
java -jar target/app.jar --spring.config.additional-location=file:/app/config/application.yml
```

配置样例见 [deploy/application.example.yml](deploy/application.example.yml)。

**启动自检不通过会直接退出**，日志首部有醒目分隔线列出全部原因：

```
==================== 启动自检失败，拒绝启动 ====================
  1) datasources.icu.url 仍含未替换的占位符: jdbc:dm://<ICU_HOST>:<ICU_PORT>
  2) deployment.mode=colocated 但三个数据源指纹不一致，实际是分机部署
===============================================================
```

### 演示模式（仅流程测试）

仅做页面和接口流程测试时，可临时跳过连库检查：

```yaml
deployment:
  mode: colocated
  skip-db-checks: true     # 生产必须为 false
```

跳过时**日志打出醒目告警框，设置页常驻黄色警示条**。配置合法性（只读标志、必填项、占位符、schema 命名）仍会校验，只跳过连库部分。

> 这一步的诱惑在于「让自检通过」。**它不验证任何数据库能力**，不能作为交付依据。
> 正式测试或生产部署必须关闭该开关，完成单库 `zing_ccr_db_prod` 初始化，并注入有效的 `CCR_DEID_KEY`。

## 登录账号

账号存在数据库表 `job_sys_user`（由 `sql/{mysql,dm}/013_sys_user.sql` 建表并插入初始管理员），
**不再写死在代码里**。口令只存 SHA-256 摘要，不存明文。

| 账号 | 密码 | 角色 | 来源 |
|---|---|---|---|
| `admin` | 默认 `zing@123`，部署时可用 `CCR_ADMIN_PASS` 覆盖 | ADMIN | `013_sys_user.sql` 的初始 INSERT（默认值）+ `install.sh` 的覆盖 UPDATE |

登录时现查数据库，因此：账号可直接在表里停用（`status='DISABLED'`）或删除（`del_flag='1'`），
改动立即生效，不需要重启服务。

**角色与权限**：账号页 `/app/admin` 可建号、改角色、停用；角色共六类
`ADMIN / PI / RA / ANALYST / VIEWER / ENTERER`（能力矩阵读 `/api/roles`，与后端同源）。
权限判定在服务端（`AuthInterceptor` + `ResourceAccessInterceptor`），课题成员与数据集 ACL 决定资源范围，
敏感操作进 `job_audit_log`；判不了时 **fail-closed（拒绝）**。实现、验收与上线前置条件见
[docs/权限管理实现与验收.md](docs/权限管理实现与验收.md)。

**部署时改口令**：设置环境变量 `CCR_ADMIN_PASS` 后运行 `install.sh`，脚本会在建库完成后
用同一 SHA-256 算法更新 `job_sys_user.pwd_hash`；明文不写进 SQL、命令行或日志。
该变量为空时沿用上表默认值，`install.sh` 结尾会打印醒目提醒。

> **上线前必须改口令**：默认的 `zing@123` 写在交付包内，拿到包的人都知道。
> 已部署的环境要单独改时，才手工算摘要更新 `job_sys_user.pwd_hash`：
> ```sql
> -- 例：把 admin 的摘要改成新值（摘要算法见 AuthService.sha256）
> UPDATE zing_ccr_db_prod.job_sys_user
>    SET pwd_hash = '<新口令的 SHA-256 十六进制>', update_time = CURRENT_TIMESTAMP
>  WHERE username = 'admin';
> ```
> 注意：`CCR_ADMIN_PASS` 是**应用登录**口令，与数据库的 `RESEARCH_PWD` / `INIT_PWD`
> 不是一回事；后两者是连库凭证，改错位置会导致下一次连库直接失败。
> 接院方统一认证（LDAP）后可整体替换本表读取逻辑（见任务 T5.5）。

## 铁律

1. **代码与镜像内不允许出现医院名、IP、schema 名**——全部来自配置（方案 §3.4.1）。
2. **方言只认 `DatabaseMetaData.getDatabaseProductName()`**，禁用探测 SQL（§3.6.2）。
3. **配置与实际部署不符时拒绝启动**，绝不进入「起来了但不可用」状态（§16.1.3）。
4. **源库只读**，所有写入只落自建 `ICU_*` schema。
5. 表名与字段名**必须沿用重症系统的命名**：全小写、主键 `id`、用 `patient_id` / `item_time` / `ward_code`。
   **禁止 MIMIC-IV 词汇**（`subject_id` / `charttime` / `careunit` / `intime`）。
   依据是 308 张实测源表，不是行业惯例——见[表与字段命名规范](docs/表与字段命名规范.md)。

## 目录

```
docs/                    设计与规范文档（唯一的书面依据集中于此）
├── 重症科研数据库工程方案.md
├── 表与字段命名规范.md / 打包与版本管理规范.md / 事实层与DQ列契约.md
├── 验收差距与补齐方案.md（对甲方交底）/ 权限管理实现与验收.md / 抽取通道接入.md
├── 科研课题储备清单.md / 开发任务清单.md / 表分类自动归类实测报告.md
└── design/              视觉规范与风格选型稿

deploy/                  单容器部署：Dockerfile / entrypoint.sh / run.sh / install.sh
├── sql/{dm,mysql}/      建表脚本，两方言语义一致（mysql 50 份 / dm 51 份；
│                        `039_v148_full_reload_prep.sql` **仅 dm**，已登记为不自动执行）
└── 020主键迁移作业单.md 等现场作业单

src/main/java/com/ccr/
├── config/     DataSourceProperties / DeploymentProperties
├── dialect/    Dialect（方言判定）/ InstanceFingerprint（实例指纹）
│              SqlTemplateRepository（模板加载）/ SqlTemplate（渲染与注入防护）
├── db/         DataSourceRegistry（三数据源连接池，惰性建池）
├── etl/        EtlScheduler（夜间窗口）/ EtlTaskStore（CAS 抢占 + 租约）/ EtlTaskHandler
├── extract/    TableClassifier（表分类 → 四通道）/ TableMeta / Classification
├── core/       HmacHasher（脱敏）/ CrosswalkResolver（患者-住院-停留映射）/ LabValue（检验值解析）
├── derived/    派生指标计算与装载（SOFA / APACHE II / KDIGO / 通气·液体平衡·血管活性药）
├── dq/         DqRunner（6 项检查）/ DqCheck / DqTemplateGuard（启动期模板完整性）
├── schedule/   MilestoneScanner（里程碑临期分档）/ EthicScanner（伦理批件到期）
├── startup/    StartupVerifier（启动自检）/ SchemaVerifier / TargetSchemaGuard
├── stats/      统计计算：Descriptive / Distributions / EffectSize / HypothesisTest
├── web/        AuthService / AuthController / AuthInterceptor / PageController / ApiController
│              └── auth/（UserService、RolePolicy、ResourceAccessInterceptor、AuditService、
│                      DeniedAuditAdvice、ResearchEntryService/Controller）
│                  cohort/ home/ lineage/ literature/ notify/ settings/ stats/（含 pack 出包） topic/
└── CcrApplication.java

src/main/resources/dialect/    SQL 模板：common/ 通用，dm/ 与 mysql/ 仅覆盖 5 类分叉
src/main/resources/static/
├── login.html          登录页
├── css/app.css         视觉规范 v4.0 落地（全部令牌、字号阶梯、分节与度量带）
├── js/app.js           共享骨架 / 鉴权跳转 / 度量带与表注构造器
└── app/                20 个功能页面
    guide / dashboard / cohort / datasets / variables / projects / topics / workspace
    etl / gateway / quality / pack / charts / visualize / literature / baseline
    notify / admin / entry / settings

tests/e2e/               HTTP / DOM / 真实浏览器三层端到端验证（含 permissions-browser.js）
tools/                   11 项门禁（check-all.js 汇总）+ pack.js 出包 + 渲染检查脚本
                         + qa-mutate 变异测试 + dm-probe 数据探针 + db-init / db-run
```

> 根目录只放项目元数据（`README.md`、`pom.xml`、`.gitignore`、`.gitattributes`）。
> 文档一律进 `docs/`，测试一律进 `tests/`——否则根目录会逐渐变成什么都能丢的地方。

> `CcrApplication` 排除了 `DataSourceAutoConfiguration`：本项目连接在运行时按配置创建，
> 保留自动配置会让框架报错抢先、把「配置没填」的真实原因淹没掉。

## 两条容易走偏的界线

1. **鉴权必须在服务端拦**（`AuthInterceptor`）。只在前端写跳转，直接输入 URL 就能绕过。
2. **占位数据必须显式标注**（`placeholder: true` + 界面「演示数据」条）。
   不标注的假数据一旦被当成真实统计拿去用，比没有页面更糟。
