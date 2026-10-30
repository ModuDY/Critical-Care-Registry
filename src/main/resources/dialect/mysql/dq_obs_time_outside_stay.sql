-- DQ 4 观测时间落在停留窗外（方案 §6.2，warning）
-- 【方言分叉】MySQL/MariaDB 用 DATE_SUB / DATE_ADD 配 INTERVAL 写法。
--
-- 容忍区间：入科前 {hours_before} 小时、出科后 {hours_after} 小时。
-- 必须容忍：入科前的急诊检验、出科后的补录都是正常临床流程。
-- out_depart_time 为空的停留（仍在院）不参与本检查。
SELECT 'obs_time_outside_stay' AS check_name, 'warning' AS level, COUNT(*) AS cnt
FROM {schema_core}.fact_observation f
JOIN {schema_core}.dim_stay s ON s.id = f.stay_id
WHERE s.out_depart_time IS NOT NULL
  AND (f.item_time < DATE_SUB(s.in_depart_time, INTERVAL {hours_before} HOUR)
       OR f.item_time > DATE_ADD(s.out_depart_time, INTERVAL {hours_after} HOUR))
