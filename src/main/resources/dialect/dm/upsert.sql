-- 分叉点 3：Upsert（方案 §3.6.3 / §17.7）
-- DM8 上 ON DUPLICATE KEY UPDATE 实测报 -2007。
--
-- 【关键陷阱】§17.7 第 4、6 项实测：DM8 的 IDENTITY 列不允许显式赋值，
-- MERGE 里一旦把自增 id 写进目标列清单会直接报 -2723。
-- 因此这里【绝不出现 id 列】——ON 条件用业务唯一键，SET 只更新业务列。
-- 若某张表没有业务唯一键、只能靠自增 id 去重，不要用本模板，
-- 改用 delete_row + insert_row 两步（见 replace_row.sql）。
--
-- 占位符：{table} 目标表、{key_col} 业务唯一键列、{set_col} 待更新列
MERGE INTO {table} t
USING (SELECT ? AS {key_col}, ? AS {set_col}, ? AS update_time FROM DUAL) s
ON (t.{key_col} = s.{key_col})
WHEN MATCHED THEN
    UPDATE SET t.{set_col} = s.{set_col}, t.update_time = s.update_time
WHEN NOT MATCHED THEN
    INSERT ({key_col}, {set_col}, update_time)
    VALUES (s.{key_col}, s.{set_col}, s.update_time)
