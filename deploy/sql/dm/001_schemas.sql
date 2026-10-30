-- DM8：由 DBA 在科研目标实例执行一次。
--
-- 执行前只须改一处：把下面的 <RESEARCH_RW_USER> 换成
-- application.yml 里 datasources.research.username 的实际值。
-- 若修改了目标 schema 名，本脚本与 application.yml 的
-- datasources.research.schemas 必须同步改，否则启动自检会报「schema 不可见」。
--
-- 【为什么一律裸写小写，不加双引号】
-- DM8 对未加引号的标识符转大写存储（方案 §17.2：「DM 标识符默认大小写
-- 敏感且转大写，小写裸写会被折叠」）。所以 CREATE SCHEMA icu_stg
-- 实际建出的对象名是 ICU_STG。这不是缺陷，而是必须与全仓保持一致：
--
-- 002~006 建表脚本全部裸写（CREATE TABLE icu_core.map_patient），
-- 应用侧 SqlTemplate 的 SAFE_IDENTIFIER 只接受裸标识符、禁止引号，
-- 运行时拼出的也一定是裸的 icu_stg.map_patient。
-- 因此只有「建库、建表、运行期」三者都裸写，才落在同一个对象上。
--
-- 反例（曾误写，已改回）：若这里写成 CREATE SCHEMA "icu_stg"，
-- 引号会保留小写，建出的是小写对象；而 002~006 与运行期发的是裸
-- icu_stg，会被折叠成 ICU_STG。在 CASE_SENSITIVE=1 的实例上
-- 建库看似成功，之后每条语句都报「模式不存在」。
-- B 院实测 CASE_SENSITIVE=0（不区分，混写可访问），
-- 恰好掩盖这个错误——同一脚本换到敏感实例才炸，是最难排查的一类问题。
--
-- 结论：全仓统一「裸写小写」，不靠引号，也不靠实例参数宽容。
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

CREATE SCHEMA icu_stg      AUTHORIZATION <RESEARCH_RW_USER>;
CREATE SCHEMA icu_core     AUTHORIZATION <RESEARCH_RW_USER>;
CREATE SCHEMA icu_derived  AUTHORIZATION <RESEARCH_RW_USER>;
CREATE SCHEMA icu_research AUTHORIZATION <RESEARCH_RW_USER>;

-- 执行后验证：四条都应有返回行，缺任何一条即表示该 schema 未建成功。
-- 返回的 SCHEMA_NAME 会是 ICU_STG 这类大写——这是正常的，
-- 与 002~006 建表、运行期访问落在同一个对象上。
-- SELECT SCHEMA_NAME FROM ALL_SCHEMAS WHERE SCHEMA_NAME IN
--     ('icu_stg', 'icu_core', 'icu_derived', 'icu_research');
