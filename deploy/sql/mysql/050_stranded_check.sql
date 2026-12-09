-- ============================================================================
-- 050  搁浅诊断与验收判据（只读，MySQL / MariaDB）
-- ============================================================================
-- 与 dm/050_stranded_check.sql 口径一致，仅方言差异：
--   · DUAL            → 不需要（MySQL 可以直接 SELECT 常量）
--   · LISTAGG ... WITHIN GROUP → GROUP_CONCAT(... ORDER BY ... SEPARATOR ',')
--   · TO_CHAR(t,'fmt')         → DATE_FORMAT(t,'%Y-%m-%d')
--   · ROWNUM <= n              → LIMIT n
--   · NVL(a,b)                 → IFNULL(a,b)
--
-- 【本脚本只读】全部是 SELECT，可随时在生产库执行。
--
-- 【判据必须能失败】每段都写明"什么情况算通过"。只写"查一下看看"等于没有判据 ——
-- 这次事故的失效形态恰恰是"两侧对账都显示通过，没有任何告警"
-- （见 BatchRetention.java:60-80 的注释）。
-- ============================================================================


-- ============ 判据 1（核心）：STG 现存批次 vs 下游消费水位线 ================
--
-- 通过：本段返回 0 行
-- 失败：返回任意行 → 那行的批次有 STG 数据没被下游消费
SELECT 'STG 有最新批次但下游未消费' AS 问题,
       t.task_code,
       t.max_batch                                  AS stg最新批,
       COALESCE(w.watermark, '(无消费水位线)')       AS 已消费到
  FROM (SELECT SRC_TABLE_NAME AS task_code, MAX(LOAD_BATCH) AS max_batch
          FROM (
                SELECT 'stg_patient_info' AS SRC_TABLE_NAME, MAX(load_batch) AS LOAD_BATCH
                  FROM zing_ccr_db_prod.stg_patient_info
                UNION ALL SELECT 'stg_observe_module_item_record', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_observe_module_item_record
                UNION ALL SELECT 'stg_io_module_item_record', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_io_module_item_record
                UNION ALL SELECT 'stg_measure_module_item_record', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_measure_module_item_record
                UNION ALL SELECT 'stg_crrt_module_item_record', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_crrt_module_item_record
                UNION ALL SELECT 'stg_ecmo_module_item_record', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_ecmo_module_item_record
                UNION ALL SELECT 'stg_abs_record_item', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_abs_record_item
                UNION ALL SELECT 'stg_patient_info_lis_item', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_patient_info_lis_item
                UNION ALL SELECT 'stg_advice_execute', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_advice_execute
                UNION ALL SELECT 'stg_advice_execute_drug', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_advice_execute_drug
                UNION ALL SELECT 'stg_tube_record', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_tube_record
                UNION ALL SELECT 'stg_doc_record_score', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_doc_record_score
                UNION ALL SELECT 'stg_diagnosis', MAX(load_batch)
                  FROM zing_ccr_db_prod.stg_diagnosis
               ) u
         WHERE LOAD_BATCH IS NOT NULL
         GROUP BY SRC_TABLE_NAME) t
  LEFT JOIN zing_ccr_db_prod.job_etl_watermark w
    ON w.watermark_type = 'load_batch'
   AND w.del_flag = '0'
   AND w.src_table = t.task_code
 WHERE w.watermark IS NULL
    OR w.watermark < t.max_batch
 ORDER BY t.task_code;
-- 判据：0 行 = 通过。有行 = 这些 STG 表的最新批还没被下游消费（即搁浅）。
-- 注意：watermark_type='load_batch' 是方向 C 新增的取值。升级前该类型不存在，
--       所以本判据在升级前会把所有 STG 表都列出来 —— 那正是当前的搁浅现状。


-- ============ 判据 2：维表覆盖度 ===========================================
--
-- 通过：dim_patient 行数 >= stg_patient_info 的不同住院号数（留 5% 容差）
-- 失败：dim_patient 明显偏小（现场基线是 7 vs 3,718）
--
-- 【为什么用"不同 in_hospital_no"而不是行数】stg_patient_info 是住院级记录，
-- 一个患者可能多次住院。用行数做基准会恒等于"不通过"，判据就废了。
SELECT (SELECT COUNT(*) FROM zing_ccr_db_prod.dim_patient)                   AS 维表患者数,
       (SELECT COUNT(DISTINCT in_hospital_no)
          FROM zing_ccr_db_prod.stg_patient_info)                            AS STG不同住院号,
       (SELECT COUNT(DISTINCT in_hospital_serial_no)
          FROM zing_ccr_db_prod.stg_patient_info)                            AS STG不同流水号,
       (SELECT COUNT(*) FROM zing_ccr_db_prod.dim_stay)                      AS 维表停留数,
       (SELECT COUNT(*) FROM zing_ccr_db_prod.stg_patient_info)              AS STG记录数;


-- ============ 判据 3：事实层时间窗口覆盖 ===================================
--
-- 通过：fact_observation 的时间跨度与 stg_observe 大致同量级
-- 失败：fact 只有几天而 stg 有两年 → 维度没建全，大量行因"找不到停留"被丢弃
SELECT 'dim_stay' AS 层, COUNT(*) AS 行数,
       DATE_FORMAT(MIN(in_depart_time), '%Y-%m-%d') AS 最早,
       DATE_FORMAT(MAX(IFNULL(out_depart_time, in_depart_time)), '%Y-%m-%d') AS 最晚
  FROM zing_ccr_db_prod.dim_stay
UNION ALL
SELECT 'fact_observation', COUNT(*),
       DATE_FORMAT(MIN(item_time), '%Y-%m-%d'),
       DATE_FORMAT(MAX(item_time), '%Y-%m-%d')
  FROM zing_ccr_db_prod.fact_observation
UNION ALL
SELECT 'stg_observe_module_item_record', COUNT(*),
       DATE_FORMAT(MIN(item_time), '%Y-%m-%d'),
       DATE_FORMAT(MAX(item_time), '%Y-%m-%d')
  FROM zing_ccr_db_prod.stg_observe_module_item_record;


-- ============ 判据 4：任务表里的「下游被跳过」组合 ==========================
--
-- 通过：0 行
-- 失败：某批次有下游通道被 skipped
--
-- 【为什么要区分 STG 与下游】
-- STG 层跳过是【安全】的：水位线不推进，下次会重捞。
-- 下游跳过是【危险】的：STG 的数据不会被任何人消费，永久搁浅。
SELECT load_batch                                      AS 批次,
       COUNT(*)                                        AS 被跳过的下游通道数,
       GROUP_CONCAT(task_code ORDER BY task_code SEPARATOR ',') AS 通道清单
  FROM zing_ccr_db_prod.job_etl_task
 WHERE run_status = 'skipped'
   AND del_flag = '0'
   AND task_code NOT LIKE 'etl_stg_%'
 GROUP BY load_batch
 ORDER BY load_batch DESC;


-- ============ 判据 5：STG 跨批重复（方向 C 的前置条件） ====================
--
-- 通过：跨批重复数 = 0
-- 失败：同一 src_record_id 在多个批次里出现
--
-- 【为什么这条重要】STG 唯一键是 (src_record_id, load_batch) —— 含批号，
-- 所以跨批重复不会报错。但下游若改成按区间取数，重复会双倍灌进事实表。
-- 现场实测（2026-12-09）：抽样 1,000 个，1,000 个都在两批里出现。
SELECT COUNT(*) AS 抽样数,
       SUM(CASE WHEN EXISTS (
             SELECT 1 FROM zing_ccr_db_prod.stg_observe_module_item_record b
              WHERE b.load_batch <> a.load_batch
                AND b.src_record_id = a.src_record_id)
           THEN 1 ELSE 0 END) AS 跨批重复数
  FROM (SELECT src_record_id, load_batch
          FROM zing_ccr_db_prod.stg_observe_module_item_record
         LIMIT 1000) a;


-- ============ 判据 6：水位线零位 ===========================================
--
-- 通过：零位的通道对应源表确实是 0 行
-- 失败：零位但 STG 有行 → 水位线被重置过，数据会被重搬
--
-- 【不要按 watermark_type 分别判断 —— 这里踩过一次】
-- 最初写成 `(type='id' AND watermark='0') OR (type='check_time' AND watermark LIKE '1970%')`，
-- 在达梦现场验证时返回 0 行，而库里明明有一条 1970-01-01。
-- 原因是现场 15 条水位线的 type 全是 `time_id`（复合游标 时间|id），
-- 既不是 'id' 也不是 'check_time' —— 判据把真实的零位漏掉了。
-- 一个「查不到问题」的判据比没有判据更危险。
--
-- 因此这里【不看 type，只看值】：
--   · 数值型零哨兵：watermark = '0'
--   · 时间型零哨兵：watermark 以 1970 开头（复合游标形如 '1970-01-01 00:00:00'，无 id 段）
SELECT task_code,
       src_table,
       watermark,
       watermark_type,
       DATE_FORMAT(update_time, '%Y-%m-%d %H:%i:%s') AS 更新时间
  FROM zing_ccr_db_prod.job_etl_watermark
 WHERE del_flag = '0'
   AND ( watermark = '0' OR watermark LIKE '1970%' )
 ORDER BY task_code;
-- 现场基线：etl_stg_abs_record_item 零位，且源表 patient_abs_record_item = 0 行
--           → 正常（空表哨兵）


-- ============ 附：现场基线（2026-12-09 实测，供对比） ======================
--
--   job_etl_task        批 20261208：skipped 24 / success 8
--                       批 20261209：success 32
--   stg_patient_info    20261208: 4,197   20261209: 8      合计 4,205
--   dim_patient         7                （应为 ~3,712）
--   dim_stay            8                （应为 ~3,454）
--   fact_observation    596              （涉及 7 患者 / 7 停留）
--   stg_observe         20261208: 7,500,000  20261209: 10,034,667
--                       → 两批 item_time 区间都从 2025-03-30 起，跨批重复
--   源 patient_info     4,217（del_flag=0: 4,208 / =1: 10）
--   源 patient_info_lis_item  25,170,637（最新 check_time 2026-12-09 11:01）
