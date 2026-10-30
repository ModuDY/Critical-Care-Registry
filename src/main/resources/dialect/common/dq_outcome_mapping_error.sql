-- DQ 1 结局映射错误（方案 §6.2，blocking）
-- dim_stay.outcome 必须与源 out_vest_type 的映射完全一致，任何不一致都意味着
-- 结局分析结论不可用。die_time 不参与本检查：两院实测它只覆盖 46/168 与 1/20，
-- 拿它当基准会把正确数据判成错误。
-- 方言中立：CASE 表达式与 JOIN 两库写法一致，不分叉。
--
-- 两处细节都是为了避免"检查看着跑了、实际漏了"：
-- 1. join 两侧显式 CAST 成字符再比。p.id 是 BIGINT、s.src_stay_id 是 VARCHAR，
--    直接比较会走隐式数值转换，'123abc' 被转成 123，静默匹配到 id=123 的另一条停留，
--    不报错也不留痕。转成字符比较后，这类异常行不会命中等值，自然落进异常集合。
--    CAST 必须带长度：DM 沿用 Oracle 语义，裸 CHAR 按 CHAR(1) 处理，
--    那样 '12345' 会被截成 '1'，反倒制造出新的静默错配。
--    BIGINT 最长 19 位，取 32 留余量，与 src_stay_id 的 VARCHAR(32) 同宽。
-- 2. 必须显式判 outcome IS NULL。NULL <> 'death' 求值为 UNKNOWN，不计入 COUNT，
--    于是"结局未回填"这个最该拦的情况反而判通过。
-- 3. schema 名一律走占位符，不写死 ICU_CORE / ICU_STG。
--    目标 schema 是配置项（datasources.research.schemas.*），写死会让
--    换一家医院改名后 DQ 报「表不存在」，又一次「未执行」伪装成「无异常」。
SELECT 'outcome_mapping_error' AS check_name, 'blocking' AS level, COUNT(*) AS cnt
FROM {schema_core}.dim_stay s
JOIN {schema_stg}.stg_patient_info p ON CAST(p.id AS CHAR(32)) = s.src_stay_id
WHERE s.outcome IS NULL
   OR s.outcome <> CASE p.out_vest_type
    WHEN 3 THEN 'death' WHEN 4 THEN 'hospice' WHEN 1 THEN 'transfer_ward'
    WHEN 2 THEN 'discharge' WHEN 5 THEN 'transfer_hospital' ELSE 'unknown' END
