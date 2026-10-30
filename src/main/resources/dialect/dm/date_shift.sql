-- 分叉点 2：日期加减（方案 §3.6.3 / §17.7）
-- DM8 上 DATE_ADD / DATE_SUB 实测报 -2007。
-- 两种可用写法：+ INTERVAL '7' DAY（实测通过）或 + 7/24.0（纯算术）。
-- 这里用 ± INTERVAL：可读性更好，且 §17.7 已实测通过。
-- 与 MySQL 的关键差别：DM 的 INTERVAL 修饰量是字符串字面量 '7'，不是裸整数 7。
SELECT {col} + INTERVAL '{days}' DAY AS shifted
FROM {table}
