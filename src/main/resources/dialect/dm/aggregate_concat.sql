-- 分叉点 1：分组拼接（方案 §3.6.3 / §17.7）
-- DM8 上 GROUP_CONCAT 实测报 -2207。LISTAGG 与 WM_CONCAT 均实测通过。
-- 这里用 LISTAGG：它是 SQL 标准写法，DM8 与未来可能的迁移目标都支持；
-- WM_CONCAT 是 Oracle 遗留的私有函数，不保证长期可用。
-- 注意 DM8 的 LISTAGG 用 ',' 作为字面量参数，与 GROUP_CONCAT 的 SEPARATOR 语法不同。
SELECT {group_col}, LISTAGG({value_col}, ',') WITHIN GROUP (ORDER BY {value_col}) AS concat_value
FROM {table}
GROUP BY {group_col}
