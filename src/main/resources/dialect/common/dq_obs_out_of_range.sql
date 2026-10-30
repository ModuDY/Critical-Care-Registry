-- DQ 2 观测值超出字典生理区间（方案 §6.2，warning）
-- 区间来自 config_*_item 的 min_value / max_value，是现成的生理合理区间（§4.2），
-- 不需要临床重新定义。
-- warning 而非 blocking：越界可能是真实的极端病例，拦掉等于把最重的病人排除在研究外。
-- 只查 source_type='device'：设备自动采集才有稳定的数值语义，
-- 护理手工录入的文本值（如"见面色"）不适用区间比较。
SELECT 'obs_out_of_range' AS check_name, 'warning' AS level, COUNT(*) AS cnt
FROM {schema_core}.fact_observation f
JOIN {schema_core}.dim_item i ON i.id = f.item_id
WHERE f.source_type = 'device' AND i.is_number = '1'
  AND (f.item_value < i.val_min OR f.item_value > i.val_max)
