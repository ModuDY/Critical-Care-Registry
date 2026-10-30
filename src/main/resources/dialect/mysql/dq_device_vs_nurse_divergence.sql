-- DQ 5 设备值与护理值背离（方案 §6.2，warning）
-- 【方言分叉】小时分桶用 DATE_FORMAT(t,'%Y%m%d%H')。
--
-- 用 AVG(CASE WHEN ... END) 而非 <> 比较布尔表达式：
-- §6.2 函数对照表明确「为跨库与 JDBC 结果稳定，统一用 0/1 比较」。
-- 分母用 nur_avg：护理值是人工核对过的基准，不该用被怀疑的设备值做分母。
--
-- 分母用 NULLIF(nur_avg, 0)：尿量、引流量为 0 是常见真实值。
-- MySQL 下 x/0 本就返回 NULL 不报错，但 DM8 会抛错，且 SQL 不保证 WHERE 短路，
-- 另加 AND nur_avg <> 0 挡不住同一行里的除法。两侧统一用 NULLIF 保持语义一致。
SELECT 'device_vs_nurse_divergence' AS check_name, 'warning' AS level, COUNT(*) AS cnt
FROM (
    SELECT stay_id, item_id, DATE_FORMAT(item_time, '%Y%m%d%H') AS hh,
           AVG(CASE WHEN source_type = 'device' THEN item_value END) AS dev_avg,
           AVG(CASE WHEN source_type = 'nurse'  THEN item_value END) AS nur_avg
    FROM {schema_core}.fact_observation
    WHERE item_value IS NOT NULL
    GROUP BY stay_id, item_id, DATE_FORMAT(item_time, '%Y%m%d%H')
) t
WHERE dev_avg IS NOT NULL AND nur_avg IS NOT NULL
  AND ABS(dev_avg - nur_avg) / NULLIF(nur_avg, 0) > 0.3
