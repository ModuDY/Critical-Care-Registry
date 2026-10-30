-- DM8：由 DBA 在科研目标实例执行一次。
--
-- 执行前只须改一处：把下面的 <RESEARCH_RW_USER> 换成
-- application.yml 里 datasources.research.username 的实际值。
-- 若修改了目标 schema 名，本脚本与 application.yml 的
-- datasources.research.schemas 必须同步改，否则启动自检会报「schema 不可见」。
--
-- 【为什么 schema 名加双引号强制小写】
-- DM8 对未加引号的标识符**自动转大写存储**（方案 §17.2：
-- 「DM 标识符默认大小写敏感且转大写，小写裸写会被折叠」）。
-- 于是 CREATE SCHEMA ICU_STG 实际建出的对象名是 "ICU_STG"；
-- 而配置里写的是 icu_stg，应用按 icu_stg 访问会报「模式不存在」。
-- 若实例开了 CASE_SENSITIVE=0（不区分），两种写法都能用，
-- 于是同一套脚本在两院表现不同——这正是最难排查的一类问题。
-- 加双引号后对象名被原样保留为小写，与配置、DDL 一致，
-- 且在不区分大小写的实例上同样可用。
--
-- 注意：启动自检 SchemaVerifier 比较时统一 toUpperCase，
-- 所以它**通过并不代表对象真能按配置名访问**。
--
-- 【为什么 AUTHORIZATION 指向应用账号，而不是 SYSDBA】
-- CREATE SCHEMA ... AUTHORIZATION u 之后 schema 归 u 所有，u 才能在其中建表；
-- 归 SYSDBA 则应用账号无权建表，ETL 第一次写入就报权限不足，
-- 而建库本身看起来是成功的。早期版本就是这么错的。
--
-- 【为什么不用 IF NOT EXISTS】
-- DM8 的 CREATE SCHEMA 不支持该子句——tools/dm-probe/smoke.txt 仅实测过
-- 基础写法（A1 CREATE SCHEMA ok），未验证 IF NOT EXISTS，
-- 故不凭推测写进可执行脚本。因此本脚本**不可重复执行**：
-- 第二次运行报「模式已存在」。重跑时先做执行前自检，
-- 只挑缺失的那几条执行。
--
-- 【本脚本不做的事】
-- 1. 不建表：表结构由 002~006 脚本负责，本脚本只建空 schema。
-- 2. 不建表空间：方案 §8.1 建议 ICU_CORE/DERIVED/RESEARCH 各建独立表空间，
--    但 TABLESPACE 建法未经冒烟实测，不写进可执行脚本，
--    交由 DBA 按实例实际情况规划。
-- 3. 不授予研究者只读权限：方案 §7 要求研究者只读 icu_research，
--    属按项目授权，需在数据就绪后单独配置。

-- 执行前自检：确认哪些 schema 已存在（只读，可安全执行）
-- 注意用「应用账号」查，而不是 SYSDBA——授权归 SYSDBA 的模式，
-- 应用账号在 ALL_SCHEMAS 里可能看不到，那样即使建了也会在启动自检处失败。
-- SELECT SCHEMA_NAME FROM ALL_SCHEMAS WHERE SCHEMA_NAME IN
--     ('icu_stg', 'icu_core', 'icu_derived', 'icu_research');

CREATE SCHEMA "icu_stg"     AUTHORIZATION <RESEARCH_RW_USER>;
CREATE SCHEMA "icu_core"    AUTHORIZATION <RESEARCH_RW_USER>;
CREATE SCHEMA "icu_derived" AUTHORIZATION <RESEARCH_RW_USER>;
CREATE SCHEMA "icu_research" AUTHORIZATION <RESEARCH_RW_USER>;

-- 执行后验证：四条都应有返回行，缺任何一条即表示该 schema 未建成功。
-- 同时确认名称确为小写——若返回 ICU_STG，说明双引号没生效，配置将访问不到。
-- SELECT SCHEMA_NAME FROM ALL_SCHEMAS WHERE SCHEMA_NAME IN
--     ('icu_stg', 'icu_core', 'icu_derived', 'icu_research');
