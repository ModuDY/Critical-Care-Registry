-- MariaDB/MySQL：由 DBA 在科研目标实例执行一次。
--
-- 本脚本无需替换任何占位符。若 application.yml 修改了 schema 名，
-- 本脚本与 datasources.research.schemas 必须同步修改。
--
-- 【为什么一律写小写】
-- 方案 §11 方言铁律⑤：A 院 MariaDB 为 lower_case_table_names=0，
-- 表名/schema 名**大小写敏感**——配置写 icu_stg 而对象名叫 ICU_STG 时，
-- 查询报 1146「表不存在」。若实例是 lower_case_table_names=1，
-- 大写会被静默折叠成小写、看起来又能用，于是同一套脚本在两院表现不同。
-- 只有「配置、建库脚本、DDL 全部小写」在两种配置下都稳定。
--
-- 注意：启动自检 SchemaVerifier 比较时统一 toUpperCase，
-- 所以它**通过并不代表对象可访问**——那只说明名字"对得上"，
-- 不代表 MariaDB 大小写敏感下真能打开。这两件事别混为一谈。
--
-- 【schema 与账号的归属关系】
-- MySQL 里 database 就是 schema，CREATE DATABASE 不需要 AUTHORIZATION。
-- 但应用账号 datasources.research.username 必须被授予这些库的读写权限，
-- 否则建库成功、表也建好，应用一写入仍报 1142（拒绝访问）。
-- 授权语句需 DBA 按院内规范执行（grant 范围不宜在此写死）：
--     GRANT ALL PRIVILEGES ON icu_stg.*      TO '<RESEARCH_RW_USER>'@'<HOST>';
--     GRANT ALL PRIVILEGES ON icu_core.*     TO '<RESEARCH_RW_USER>'@'<HOST>';
--     GRANT ALL PRIVILEGES ON icu_derived.*  TO '<RESEARCH_RW_USER>'@'<HOST>';
--     GRANT ALL PRIVILEGES ON icu_research.* TO '<RESEARCH_RW_USER>'@'<HOST>';
--
-- 【utf8mb4 不可省】
-- 默认字符集若是 utf8（即 utf8mb3），存不下 emoji 与部分生僻汉字，
-- 写入报 1366「Incorrect string value」。icu_unit 这类列会出现
-- μmol/L 等特殊符号，必须用 utf8mb4。
--
-- 【幂等性】
-- MySQL 的 CREATE DATABASE 不带 IF NOT EXISTS 时重跑报 1007，
-- 加了则静默跳过。这里加，因为重跑是常见操作（例如新增第四个库后整脚本再跑）。
-- DM8 侧不支持该子句，故两侧脚本形态不同，属方言差异而非不一致。

CREATE DATABASE IF NOT EXISTS icu_stg      CHARACTER SET utf8mb4;
CREATE DATABASE IF NOT EXISTS icu_core     CHARACTER SET utf8mb4;
CREATE DATABASE IF NOT EXISTS icu_derived  CHARACTER SET utf8mb4;
CREATE DATABASE IF NOT EXISTS icu_research CHARACTER SET utf8mb4;

-- 执行后验证（应返回 4 行，且 SCHEMA_NAME 为小写）：
-- SELECT SCHEMA_NAME FROM information_schema.SCHEMATA
--  WHERE SCHEMA_NAME IN ('icu_stg','icu_core','icu_derived','icu_research');
