# 达梦 DM8 / MariaDB 勘查探针

供《重症医学临床科研数据平台工程方案》v3.6 的实测取证使用。**全部脚本可复跑，均不修改业务库。**

## 环境

| 项 | 值 |
|---|---|
| 站点 B | DM8 `<DM_HOST>:<DM_PORT>`，实例 `DW_02`，版本 **8.1.4.80** |
| 站点 A | MariaDB `<MY_HOST>:<MY_PORT>`，版本 10.5.6（容器化部署，对外端口映射 23306→3306） |
| JDK | `D:\work\app\JDK\bin\java.exe`（21.0.7） |
| 达梦驱动 | `D:\work\ZING\lib\DmJdbcDriver18-8.1.3.140.jar` |
| MariaDB 驱动 | `C:\Users\11515\.m2\repository\org\mariadb\jdbc\mariadb-java-client\3.3.3\mariadb-java-client-3.3.3.jar` |

## 凭据状态

| 站点 | 账号 | 状态 |
|---|---|---|
| B（DM8） | `SYSDBA` / `<DM_PASSWORD>` | ✅ 已验证可用（`SYADBA` 是笔误，实为 `SYSDBA`） |
| A（MariaDB） | `root` / `zing@123` | ✅ 已验证可用 |

**两站均已连通，双库结构对比已完成**（`DmCompare.java` / `DmCompare2.java` / `DmColCheck.java`）。

> 排查过程留档：A 站先用 `SYADBA` / `SYSDBA` / `zing` / `root` 配 `<DM_PASSWORD>` 全部 `1045`，改用 `root` / `zing@123` 后通过。**两站账号体系不同，不要互相套用。**

## 脚本

| 文件 | 用途 | 写操作 |
|---|---|---|
| `DmProbe.java` | 服务端信息、版本、建库参数、schema/表清单、特性探测 | 无 |
| `DmProbe2.java` | 建库参数、字符集语义、MySQL 兼容模式实测、源库规模 | 无 |
| `DmProbe3.java` | 真实表结构（`patient_info` 全字段）、config 词典清单 | 无 |
| `DmProbe4.java` | 时间跨度、单位来源、索引与分区、预计算标签 | 无 |
| `DmProbe5.java` | `_record` vs `_history` 语义、空表比例、真实行数 | 无 |
| `DmProbe6.java` | 时间跨度真相、物理规模、**死亡结局分布** | 无 |
| `DmVerify.java` | 类型语义复核（`DATETIME` 精度 / `BOOLEAN` / 字符长度 / 分页） | 无 |
| `DmSmoke.java` | **DDL/DML 冒烟 35 条** | ⚠️ 建临时 schema `ICU_SMOKE`，跑完 `DROP ... CASCADE` |
| `DmCompare.java` | 双库表级结构对比（A vs B） | 无 |
| `DmCompare2.java` | **双库列级对比**（15 张核心表，判定能否共用一套模型） | 无 |
| `DmColCheck.java` | 关键列存在性 ASCII 复核（避免控制台转码误判） | 无 |
| `DmFinal.java` | 行粒度（停留 vs 住院）、结局字段总览、`patient_advice` 内容列 | 无 |
| `DmDeath.java` | **`dead_rate` 是否结局**、`is_ards` / `is_sepsis_shock` 两院分布 | 无 |
| `DmDeath2.java` | **按月收治 vs 死亡**，判定死亡是否未回填 | 无 |
| `DmOutcome.java` | 出院结局表 `patient_doc_out_hospital_case` 结构 | 无 |
| `DmOutcome2.java` | **`_record_v1` / `_record_v2` 行数与结构**（结局最后来源核查） | 无 |
| `DmEndpoint.java` | 替代终点首轮探查（**含大小写踩坑记录**） | 无 |
| `DmEndpoint2.java` | **替代终点可算性验证**（LOS / 通气 / 升压药 / CRRT / LIS） | 无 |
| `DmCols.java` | 关键表真实列名（`in_hospital_no` vs `in_hospital_his_no` 等） | 无 |
| `DmVerify2.java` | 三疑点核查：B 院通气位置、`execute_id` 指向、LIS 维度 | 无 |
| `DmVent.java` | **`observe.item_name` 全 NULL** 的发现 + 呼吸机 item 清单 | 无 |
| `DmVent2.java` | 呼吸机参数项覆盖、`oi_模式` 取值分布、两院对比 | 无 |
| `DmExec.java` | **`execute_id` 归属定位**（0 条 vs 137 万条） | 无 |
| `DmVaso.java` | 血管活性药三段 JOIN 尝试（**列名踩坑记录**） | 无 |
| `DmVaso2.java` | **血管活性药最终链路**（execute 表自带 `patient_id` + `drug_now_speed`） | 无 |
| `DmFinalEndpoint.java` | **五个替代终点最终口径**（含 LIS 收敛与泵速填充率） | 无 |
| `DmDeploy.java` | 部署形态探测首轮（**含 `ALL_USERS` 踩坑记录**） | 无 |
| `DmDeploy2.java` | **schema 枚举 + 跨库 JOIN + 方言识别指纹**（v3.5 核心证据） | 无 |
| `DmMeta.java` | **`DatabaseMetaData` 方言指纹与元数据差异**（v3.5 核心证据） | 无 |
| `MyAuth.java` | A 站账号小范围验证（避免锁定） | 无 |
| `DmSofaProbe.java` | **SOFA 取数前提勘查**（Q7–Q11：PaO2 来源、GCS 取值域、尿量口径、`param_` 前缀、升压药折算） | 无 |

> `DmSofaProbe` 与 `DmVent2` 的分工：后者解决「机械通气怎么算」，
> 前者解决「SOFA 六项各自从哪取」。失败模式不同——通气口径错了只是分母偏小，
> SOFA 映射错了会让**六项全变缺项且不报错**，DQ 显示"缺失率高"，看着像临床没测。
> 详见 `docs/SOFA取数映射.md` §2。

## 复跑方式

```powershell
cd d:/work/ResearchDataBase/tools/dm-probe

# 只读探针
& 'D:\work\app\JDK\bin\java.exe' `
  -cp 'D:\work\ZING\lib\DmJdbcDriver18-8.1.3.140.jar' `
  '-Dfile.encoding=UTF-8' DmProbe6.java > probe6.txt 2>&1
```

冒烟测试（**有写操作，会建临时 schema**）：

```powershell
& 'D:\work\app\JDK\bin\java.exe' `
  -cp 'D:\work\ZING\lib\DmJdbcDriver18-8.1.3.140.jar' `
  '-Dfile.encoding=UTF-8' DmSmoke.java > smoke.txt 2>&1
```

双库对比（需两个驱动）：

```powershell
$cp='C:\Users\11515\.m2\repository\org\mariadb\jdbc\mariadb-java-client\3.3.3\mariadb-java-client-3.3.3.jar;D:\work\ZING\lib\DmJdbcDriver18-8.1.3.140.jar'
& 'D:\work\app\JDK\bin\java.exe' -cp $cp '-Dfile.encoding=UTF-8' DmCompare2.java > compare2.txt 2>&1
```

SOFA 取数勘查（只读，输出 UTF-8 文件避免中文乱码）：

```powershell
cd d:/work/ResearchDataBase/tools/dm-probe
& 'D:\work\app\JDK\bin\java.exe' `
  -cp 'D:\work\ZING\lib\DmJdbcDriver18-8.1.3.140.jar' `
  '-Dfile.encoding=UTF-8' DmSofaProbe.java sofa-probe.txt 2>&1
```

> 需要 `dm-probe.local.properties` 或 `DM_URL` / `DM_USER` / `DM_PWD` 环境变量，
> 否则 `DmEnv` 会直接报缺参数。该文件已在 `.gitignore` 中，不入库。
>
> 输出直接写文件而不走控制台：Windows 控制台默认代码页会把中文 item_name
> 破坏成 `????`，之前多轮留档（`probe2.txt` 等）都有这个问题，导致结论无法复核。

## 输出文件

`probe-out.txt` / `probe2.txt` / `probe3.txt` / `probe4.txt` / `probe5.txt` / `probe6.txt` / `verify.txt` / `smoke.txt` / `compare.txt` / `compare2.txt` / `colcheck.txt` / `final.txt` / `death.txt` / `death2.txt` / `outcome.txt` / `outcome2.txt`

控制台中文可能被 PowerShell 转码成乱码，**以落盘文件为准**（程序内已 `-Dfile.encoding=UTF-8`）。`DmColCheck.java` 特意全用 ASCII 输出，用于交叉验证转码是否影响判断。

## 关键结论（详见方案 §17.7 / §17.9 / §17.11）

**达梦适配**：

- 冒烟 **通过 27 / 失败 8**。
- 必须分叉的 5 类语法：`GROUP_CONCAT`、`DATE_SUB/ADD`、`ON DUPLICATE KEY UPDATE`、`REPLACE INTO`、建表内 `KEY`+`ENGINE`+内联 `COMMENT`。
- 可直接用的：`LIMIT` / `IFNULL` / `DATE_FORMAT` / `JSON_EXTRACT` / `TIMESTAMPDIFF` / `REGEXP_LIKE` / `UPDATE JOIN` / `DELETE JOIN` / 反引号 / 混大小写表名 / 分区表 / 跨 schema `INSERT...SELECT`。
- `LENGTH_IN_CHAR=0` → `VARCHAR` 须按目标字符数 **×3** 声明；`CHAR(1)` 存不下 1 个汉字。
- `PAGE_SIZE=32768`、`COMPATIBLE_MODE=4`、`GLOBAL_STR_CASE_SENSITIVE=0`。
- `MERGE` 往 IDENTITY 列写入报 `-2723`。

**两院同构**：

- `zing_icu_db_prod` A 842 表 / B 817 表，**799 张同名**；差异几乎全是 `_copy1` 备份表。
- 15 张核心表列级对比：**9 张完全一致，6 张仅差 1–2 列**。一套模型可覆盖两院。
- 唯一系统性类型差异：`double(8,2)` → `NUMBER(8,2)`，数值族内正常映射。

**数据事实**：

- `patient_info` 行粒度 = **一次 ICU 停留**，非一次住院（A 院 6,616 行 / 6,272 住院号）。
- `patient_doc_out_hospital_case` / `_record_v1` / `_record_v2` **两院全是空表**（A 0/0/0，B 0/1/0）→ `out_vest_type` 是唯一结局来源。
- `dead_rate` **不是结局**（出院患者也有 20.9 等值），已排除。
- 两院近月死亡数**均归零**（B 院 2026-06 起连续 5 月为 0，而收治 340–401/月）→ 结局未结算。
- B 院有效队列 **2026-01 起，约 10 个月**；A 院 2024-10 起，2 年。

**替代终点（B 院实测，方案 §4.6）**：

| 终点 | 覆盖 | 备注 |
|---|---|---|
| ICU LOS | **3,563 / 3,657 = 97.4%** | 剔除 6 例负值、标注 1 例 >365d |
| 机械通气 | **816 例停留** | `oi_模式`/`oi_peep`/`oi_vt`/`oi_Ppeak` 等 |
| 血管活性药 | **702 例 / 9,348 条** | 泵速填充 74.4%，单位 ml/h |
| CRRT | **241 例** | |
| ECMO | **5 例** | **样本过少，不可单独研究** |
| 乳酸 | **2,945 例 / 4 万条** | JOIN `patient_info` 后收敛 |
| 肌酐 | **2,945 例 / 1.4 万条** | 同上 |

**三处取数陷阱（方案 §4.7，会静默出错）**：

1. **`observe.item_name` 两院 100% 为 NULL** → 名称必须 JOIN `config_observe_item`。`WHERE item_name LIKE '%通气%'` 永远返回 0 行。
2. **LIS 是全院级**：`patient_info_lis_item` 有 **45.3 万**住院号，ICU 仅 3,230（8.4%）→ 必须 JOIN `patient_info`，否则数据量虚高两个数量级。
3. **血管活性药关联键**：`execute_id` 指向 **`patient_advice_execute`**（连 `patient_advice` 为 0 条）。该表自带 `patient_id`、`name`、`drug_now_speed`（ml/h），无需回连医嘱表。`name` 是配液全名（`5%葡萄糖 45ml+去甲…`），做剂量须换算浓度。

**A 院方言注意**：

- `lower_case_table_names=0`，**表名必须全小写**，否则报 `1146 Table doesn't exist`（`DmEndpoint.java` 首轮就踩了这个坑）。
- 表名是 `patient_advice`（非 `patient_order_record`）；医嘱执行关联用 `execute_id`（非 `advice_id`）。

**配置驱动 / 部署形态（方案 §3.4–§3.6，v3.5）**：

| 项 | 实测结论 |
|---|---|
| **方言识别** | `getDatabaseProductName()` 返回 **`MariaDB`** / **`DM DBMS`**，是唯一可靠判据 |
| **禁用探测 SQL** | `LIMIT` 在 DM8（`COMPATIBLE_MODE=4`）**也能跑**，判不出方言；报错可能是权限问题而非方言差异 |
| **同机跨读** | 重症库 + 医生库 单连接直接 JOIN 成功（A 院 SOFA 175 / APACHE 186；B 院 428 / 461） |
| **schema 枚举** | MariaDB `getSchemas()` **返回空**（把 database 当 catalog）；DM8 正常返回。**必须两套写法** |
| **schema 数量** | A 院 5 个 `zing_*`（含 `zing_ai_cdss_db_prod` 119 表）；**B 院只有 4 个，缺该库** |
| **标识符引号** | MariaDB `` ` ``；DM8 `"` |
| **大小写存储** | MariaDB 全是 `false`（混合）；DM8 `storesUpperCaseIdentifiers=true` |

> **`DmDeploy.java` 保留了两处踩坑**：① 用 `ALL_USERS` 枚举 DM8 schema 看不到 `zing_*`（要用 `ALL_TABLES.OWNER` 或 `SYSOBJECTS`）；② PowerShell 里 `-Dfile.encoding` 未加引号会被解析成变量而报 `ClassNotFoundException`。
