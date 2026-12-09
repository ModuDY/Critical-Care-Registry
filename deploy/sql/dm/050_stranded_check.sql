-- ============================================================================
-- 050  搁浅诊断与验收判据（只读，DM8）
-- ============================================================================
-- 与 mysql/050_stranded_check.sql 口径一致，仅方言差异（TO_CHAR / ROWNUM / LISTAGG）。
--
-- 【本脚本只读】全部是 SELECT。可随时在生产库执行，不需要维护窗口、不改任何数据。
-- 它的用途有两个：
--   1. 验收：修复前后对比，证明"搁浅"确实消失了
--   2. 日常监控：每天跑一次，判据 1/4 不为 0 就说明有问题
--
-- 【判据必须能失败】每段都写明"什么情况算通过、什么情况算失败"。
-- 只写"查一下看看"等于没有判据 —— 这次事故的失效形态恰恰是
-- "两侧对账都显示通过，没有任何告警"（见 BatchRetention.java:60-80 的注释）。
--
-- 【背景】
--   EtlScheduler.java:314-318  skipStaleBatch 把 load_batch < 当前批 的 ready 任务置 skipped
--   CoreDimLoader.java:189     下游只读 WHERE load_batch = ?（只认本批）
--   StgExtractor.java:523      deleteBatch 只删本批，历史批次留在 STG
--   三者组合 → STG 有行、下游没读、也没人清理 = 永久搁浅
-- ============================================================================


-- ============ 判据 1（核心）：STG 现存批次 vs 下游消费水位线 ================
--
-- 通过：本段返回 0 行
-- 失败：返回任意行 → 那行的批次有 STG 数据没被下游消费
--
-- 【为什么用 MAX(load_batch) 比较而不是逐批枚举】
-- 下游是"按批推进"的，只要 STG 的最新批号已经落在消费水位线内，
-- 更早的批次必然也已被覆盖（水位线单调递增）。
-- 这样判据不受批次数量影响，也不会因为历史批次的正常积压误报。
SELECT 'STG 有最新批次但下游未消费' AS 问题,
       t.task_code,
       t.max_batch                                  AS stg最新批,
       COALESCE(w.watermark, '(无消费水位线)')       AS 已消费到
  FROM (SELECT SRC_TABLE_NAME AS task_code, MAX(LOAD_BATCH) AS max_batch
          FROM (
                -- 逐表取最新批号。分支写法是因为 DM 不支持 VALUES 表构造器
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


-- ============ 判据 2：维表覆盖度 ===========================================
--
-- 通过：dim_patient 行数 >= stg_patient_info 的不同患者数
-- 失败：dim_patient 明显偏小（本次事故现场是 7 vs 3,712）
--
-- 【为什么用"不同 in_hospital_no"做基准】stg_patient_info 是住院级记录，
-- 一个患者可能多次住院，所以行数 > 患者数。dim_patient 按患者去重，
-- 用行数比会恒等于"不通过"，判据就废了。
SELECT (SELECT COUNT(*) FROM zing_ccr_db_prod.dim_patient)                AS 维表患者数,
       (SELECT COUNT(DISTINCT in_hospital_no)
          FROM zing_ccr_db_prod.stg_patient_info)                          AS STG不同住院号,
       (SELECT COUNT(DISTINCT in_hospital_serial_no)
          FROM zing_ccr_db_prod.stg_patient_info)                          AS STG不同流水号,
       (SELECT COUNT(*) FROM zing_ccr_db_prod.dim_stay)                     AS 维表停留数,
       (SELECT COUNT(*) FROM zing_ccr_db_prod.stg_patient_info)             AS STG记录数
  FROM DUAL;
-- 判据：维表患者数 应接近 STG不同住院号（留 5% 容差给隔离行）。
--       现场基线（2026-12-09）：7 / 3,718 / 3,460 / 8 / 4,205 —— 明显不通过。


-- ============ 判据 3：事实层时间窗口覆盖 ===================================
--
-- 通过：事实表的时间跨度与 dim_stay 的时间跨度大致匹配
-- 失败：事实表时间跨度远窄于入科时间分布 → 大量数据因"找不到停留"被丢弃
--
-- 【这是本次事故最隐蔽的一面】602 行 fact_observation 全部落在
-- 2026-12-08 17:00 ~ 2026-12-09 07:00，而 STG 观测数据跨 2025-03 ~ 2026-12。
-- 时间窗不重叠 → 1753 万行里只有 596 行能映射上停留。
-- 没有报错、没有告警，只是"样本量悄悄变小"。
SELECT 'dim_stay' AS 层,
       COUNT(*)                            AS 行数,
       TO_CHAR(MIN(in_depart_time), 'YYYY-MM-DD') AS 最早,
       TO_CHAR(MAX(NVL(out_depart_time, in_depart_time)), 'YYYY-MM-DD') AS 最晚
  FROM zing_ccr_db_prod.dim_stay
UNION ALL
SELECT 'fact_observation',
       COUNT(*),
       TO_CHAR(MIN(item_time), 'YYYY-MM-DD'),
       TO_CHAR(MAX(item_time), 'YYYY-MM-DD')
  FROM zing_ccr_db_prod.fact_observation
UNION ALL
SELECT 'stg_observe_module_item_record',
       COUNT(*),
       TO_CHAR(MIN(item_time), 'YYYY-MM-DD'),
       TO_CHAR(MAX(item_time), 'YYYY-MM-DD')
  FROM zing_ccr_db_prod.stg_observe_module_item_record;
-- 判据：fact_observation 的时间跨度应与 stg_observe 大致同量级。
--       若 fact 只有几天而 stg 有两年 → 维表没建全（判据 2 的后果）


-- ============ 判据 4：任务表里的「下游被跳过」组合 ==========================
--
-- 通过：0 行
-- 失败：某批次有下游通道被 skipped
--
-- 【为什么要区分 STG 与下游】
-- STG 层跳过是【安全】的：水位线不推进，下次会重捞。
-- 下游跳过是【危险】的：STG 的数据不会被任何人消费，永久搁浅。
-- 所以判据只盯非 stg_ 通道。
SELECT LOAD_BATCH                                     AS 批次,
       COUNT(*)                                       AS 被跳过的下游通道数,
       LISTAGG(TASK_CODE, ',') WITHIN GROUP (ORDER BY TASK_CODE) AS 通道清单
  FROM zing_ccr_db_prod.job_etl_task
 WHERE run_status = 'skipped'
   AND del_flag = '0'
   AND task_code NOT LIKE 'etl_stg_%'
 GROUP BY LOAD_BATCH
 ORDER BY LOAD_BATCH DESC;
-- 判据：0 行 = 通过。有行 = 那些批次的下游没跑，需确认对应 STG 是否有数据。
--       现场基线（2026-12-08）：24 个下游通道被跳过 → 不通过。


-- ============ 判据 5：STG 跨批重复（方向 C 的前置条件） ====================
--
-- 通过：重复行数 = 0
-- 失败：同一 src_record_id 在多个批次里出现
--
-- 【为什么这条重要】STG 唯一键是 (src_record_id, load_batch) —— 含批号，
-- 所以同一业务记录跨批出现是【结构上允许】的，不会报错。
-- 但若下游改成按区间取数（方向 C），这些重复会双倍灌进事实表。
-- 现场实测（2026-12-09）：抽样 1,000 个 src_record_id，1,000 个都在两批里出现。
--
-- 【为什么只抽样不 COUNT(DISTINCT)】观测表 1753 万行上 COUNT(DISTINCT)
-- 实测超时（>600 秒）。抽样 1,000 行足够判断"有没有重复"，且秒级返回。
SELECT COUNT(*) AS 抽样数,
       SUM(CASE WHEN EXISTS (
             SELECT 1 FROM zing_ccr_db_prod.stg_observe_module_item_record b
              WHERE b.load_batch <> a.load_batch
                AND b.src_record_id = a.src_record_id)
           THEN 1 ELSE 0 END) AS 跨批重复数
  FROM (SELECT src_record_id, load_batch
          FROM zing_ccr_db_prod.stg_observe_module_item_record
         WHERE ROWNUM <= 1000) a;
-- 判据：跨批重复数 = 0 才算干净。
--       现场基线：1,000 / 1,000 —— 全部重复，方向 C 上线前必须先清理。


-- ============ 判据 6：水位线零位 ===========================================
--
-- 通过：零位的通道对应源表确实是 0 行
-- 失败：零位但 STG 有行 → 水位线被重置过，数据会被重搬
--
-- 【不要按 watermark_type 分别判断 —— 这里踩过一次】
-- 最初的写法是 `(type='id' AND watermark='0') OR (type='check_time' AND watermark LIKE '1970%')`，
-- 上线验证时返回 0 行，而库里明明有一条 1970-01-01。
-- 原因是现场 15 条水位线的 type 全是 `time_id`（复合游标 时间|id），
-- 既不是 'id' 也不是 'check_time' —— 判据把真实的零位漏掉了，
-- 一个「查不到问题」的判据比没有判据更危险。
--
-- 因此这里的判据【不看 type，只看值】：
--   · 数值型零哨兵：watermark = '0'
--   · 时间型零哨兵：watermark 以 1970 开头（复合游标形如 '1970-01-01 00:00:00'，无 id 段）
SELECT w.task_code,
       w.src_table,
       w.watermark,
       w.watermark_type,
       TO_CHAR(w.update_time, 'YYYY-MM-DD HH24:MI:SS') AS 更新时间
  FROM zing_ccr_db_prod.job_etl_watermark w
 WHERE w.del_flag = '0'
   AND ( w.watermark = '0' OR w.watermark LIKE '1970%' )
 ORDER BY w.task_code;
-- 判据：这些通道对应的 STG 表应当为 0 行。
--       现场基线：etl_stg_abs_record_item 零位（'1970-01-01 00:00:00'，type=time_id），
--       且 stg_abs_record_item = 0 行、源表 patient_abs_record_item = 0 行
--       → 正常（空表哨兵），不构成问题。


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
