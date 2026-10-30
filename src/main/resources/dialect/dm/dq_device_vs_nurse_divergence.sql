-- DQ 5 设备值与护理值背离（方案 §6.2，warning）
-- 【方言分叉】小时分桶：DM 用 TO_CHAR(t,'YYYYMMDDHH24')（Oracle 风格格式串），
-- MySQL 的 DATE_FORMAT('%Y%m%d%H') 在 DM 上不存在。
--
-- 用 AVG(CASE WHEN ... END) 而非 <> 比较布尔表达式：
-- §6.2 函数对照表明确「为跨库与 JDBC 结果稳定，统一用 0/1 比较」。
-- 分母用 nur_avg 而非 dev_avg：护理值是人工核对过的基准，
-- 设备漂移是要发现的问题，不该用被怀疑的一方做分母。
--
-- 分母用 NULLIF(nur_avg, 0) 而不是另加 AND nur_avg <> 0：
-- SQL 不保证 WHERE 的短路求值，把 <> 0 写在前面也挡不住同一行里的除法，
-- DM8 与 Oracle 兼容，除零会直接抛错使整条检查失败。
-- NULLIF 让 x/0 变成 x/NULL = NULL，比较结果为 UNKNOWN 自然不计入，
-- 且它是 SQL 标准函数，两库行为一致，不需要分支。
-- 尿量、引流量为 0 是常见真实值，不是脏数据，必须能在不报错的前提下跳过。
SELECT 'device_vs_nurse_divergence' AS check_name, 'warning' AS level, COUNT(*) AS cnt
FROM (
    SELECT stay_id, item_id, TO_CHAR(item_time, 'YYYYMMDDHH24') AS hh,
           AVG(CASE WHEN source_type = 'device' THEN item_value END) AS dev_avg,
           AVG(CASE WHEN source_type = 'nurse'  THEN item_value END) AS nur_avg
    FROM {schema_core}.fact_observation
    WHERE item_value IS NOT NULL
    GROUP BY stay_id, item_id, TO_CHAR(item_time, 'YYYYMMDDHH24')
) t
WHERE dev_avg IS NOT NULL AND nur_avg IS NOT NULL
  AND ABS(dev_avg - nur_avg) / NULLIF(nur_avg, 0) > 0.3
