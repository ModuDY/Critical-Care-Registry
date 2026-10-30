-- 分叉点 5：建表内联（方案 §3.6.3 / §17.7）
-- MySQL 允许在 CREATE TABLE 里内联 KEY、ENGINE、CHARSET 与列级 COMMENT；
-- DM8 上这样写实测报 -2007，必须把索引与注释拆成独立语句。
-- 占位符：{table} 表名、{columns} 列定义清单、{indexes} KEY 定义清单
CREATE TABLE {table} (
    {columns},
    {indexes}
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
