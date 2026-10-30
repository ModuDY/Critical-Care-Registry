-- DQ 3 孤儿观测：stay_id 找不到对应停留（方案 §6.2，blocking）
-- 孤儿行无法归属任何病人，进了事实表只会污染统计分母，
-- 且下游按 stay 聚合时它们会静默消失，导致「入仓数 ≠ 分析可用数」而无人察觉。
SELECT 'obs_orphan_stay' AS check_name, 'blocking' AS level, COUNT(*) AS cnt
FROM {schema_core}.fact_observation f
LEFT JOIN {schema_core}.dim_stay s ON s.id = f.stay_id
WHERE s.id IS NULL
