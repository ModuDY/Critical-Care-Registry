-- 分叉点 5：建表内联（方案 §3.6.3 / §17.7）
-- DM8 上 MySQL 风格的 KEY / ENGINE / CHARSET / 内联 COMMENT 实测报 -2007。
-- 正确写法：CREATE TABLE 只写列，索引用独立的 CREATE INDEX，注释用 COMMENT ON。
--
-- 【两条 DDL 硬规则，来自 §17.6 与 §17.7】
-- 1. 中文列一律按「目标字符数 × 3」声明 VARCHAR：
--    LENGTH_IN_CHAR=0，VARCHAR(128) 只能存 42 个汉字，CHAR(1) 连一个汉字都存不下（-6169）。
-- 2. 自增列写 IDENTITY(1,1)，且该列不允许显式赋值（MERGE 写回会报 -2723）。
--
-- 占位符：{table} 表名、{columns} 列定义清单（不含索引与注释）
CREATE TABLE {table} (
    {columns}
)
