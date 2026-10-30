-- 分叉点 3：Upsert（方案 §3.6.3 / §17.7）
-- MariaDB 用 ON DUPLICATE KEY UPDATE；DM8 上实测报 -2007，改 MERGE。
-- 占位符：{table} 目标表、{key_col} 唯一键列、{set_col} 待更新列
INSERT INTO {table} ({key_col}, {set_col}, update_time)
VALUES (?, ?, ?)
ON DUPLICATE KEY UPDATE {set_col} = VALUES({set_col}), update_time = VALUES(update_time)
