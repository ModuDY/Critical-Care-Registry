-- 分叉点 2：日期加减（方案 §3.6.3 / §17.7）
-- MariaDB 用 DATE_ADD / DATE_SUB；DM8 上实测报 -2007，改用 ± INTERVAL。
-- 占位符 {days} 由调用方直接填写整数（不经 JDBC 参数，因为它是语法的一部分，
-- 传参数会导致 DATE_ADD(col, INTERVAL ? DAY) 在部分版本上无法解析）
SELECT DATE_ADD({col}, INTERVAL {days} DAY) AS shifted
FROM {table}
