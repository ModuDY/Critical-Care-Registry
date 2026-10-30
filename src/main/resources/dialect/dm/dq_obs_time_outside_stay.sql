-- DQ 4 观测时间落在停留窗外（方案 §6.2，warning）
-- 【方言分叉】DM 的 TIMESTAMP ± NUMBER 按天运算，所以 6 小时写成 6/24.0。
-- 不能写成 INTERVAL '6' HOUR——§17.7 实测 DATE_ADD/DATE_SUB 直接报 -2007。
--
-- 容忍区间：入科前 {hours_before} 小时、出科后 {hours_after} 小时。
-- 必须容忍：入科前的急诊检验、出科后的补录都是正常临床流程，
-- 不容忍会产生大量假阳性，最后没人再看这个指标。
-- out_depart_time 为空的停留（仍在院）不参与本检查：没有出科时间就没有"窗外"。
SELECT 'obs_time_outside_stay' AS check_name, 'warning' AS level, COUNT(*) AS cnt
FROM {schema_core}.fact_observation f
JOIN {schema_core}.dim_stay s ON s.id = f.stay_id
WHERE s.out_depart_time IS NOT NULL
  AND (f.item_time < s.in_depart_time - {hours_before}/24.0
       OR f.item_time > s.out_depart_time + {hours_after}/24.0)
