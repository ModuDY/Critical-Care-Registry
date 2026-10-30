-- DQ 6 派生指标缺失项占比：SOFA 缺 ≥2 项（方案 §6.2，warning）
-- 对应 §6.3 第一条实测问题：84 条记录中 resp/coag/liver 为 null 仍给 0 分，
-- 缺 3 项的患者得 3 分，误跨 Sepsis-3 阈值。
-- 这条检查抓住的就是「缺失被静默记成 0 分」的情况。
-- 方言中立：纯 COUNT + WHERE，不分叉。
SELECT 'sofa_missing_rate' AS check_name, 'warning' AS level, COUNT(*) AS cnt
FROM {schema_derived}.derived_sofa
WHERE missing_item_count >= 2
