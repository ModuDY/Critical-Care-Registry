-- 分叉点 1：分组拼接（方案 §3.6.3 / §17.7）
-- MariaDB 用 GROUP_CONCAT；DM8 上实测报 -2207，改用 LISTAGG / WM_CONCAT。
-- 占位符：{table} 源表、{group_col} 分组列、{value_col} 待拼接列、{sep} 分隔符（由调用方传入字面量）
SELECT {group_col}, GROUP_CONCAT({value_col} SEPARATOR ',') AS concat_value
FROM {table}
GROUP BY {group_col}
