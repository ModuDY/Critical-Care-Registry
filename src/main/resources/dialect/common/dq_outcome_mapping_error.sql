-- DQ 1 结局映射错误（方案 §6.2，blocking）
-- dim_stay.outcome 必须与源 out_vest_type 的映射完全一致，任何不一致都意味着
-- 结局分析结论不可用。die_time 不参与本检查：两院实测它只覆盖 46/168 与 1/20，
-- 拿它当基准会把正确数据判成错误。
-- 方言中立：CASE 表达式与 JOIN 两库写法一致，不分叉。
SELECT 'outcome_mapping_error' AS check_name, 'blocking' AS level, COUNT(*) AS cnt
FROM ICU_CORE.dim_stay s
JOIN ICU_STG.stg_patient_info p ON p.id = s.src_stay_id
WHERE s.outcome <> CASE p.out_vest_type
    WHEN 3 THEN 'death' WHEN 4 THEN 'hospice' WHEN 1 THEN 'transfer_ward'
    WHEN 2 THEN 'discharge' WHEN 5 THEN 'transfer_hospital' ELSE 'unknown' END
