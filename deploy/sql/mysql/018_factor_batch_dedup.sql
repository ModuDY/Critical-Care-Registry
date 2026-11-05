-- ============================================================================
-- 017 清理跨批次重复的历史行（一次性数据修复，非结构变更）
-- ============================================================================
-- 【已在 2026-11-05 A 院真库执行完毕，本文件保留作为口径记录与复发时重跑】
--
-- 【为什么会有重复】
-- 批号由调度器按日期生成（yyyyMMdd），每天一个新批号；而各装载器只
-- `DELETE ... WHERE load_batch = ?`（只删本批）。换批号重跑时旧批次原地不动，
-- 事实表主键含 load_batch，于是新旧两批**静默共存**：不报错、不冲突，
-- 只是查询时同一行被算两遍。
--
-- 【执行前的实测规模】
--   fact_score     总 1,130,878  业务键 570,827  → 重复 560,051
--   fact_bloodgas  总   317,143  业务键 307,669  → 重复   9,474
--   其余 5 张事实表只有单批次，无重复。
-- 且每个批次**内部**行数 = 业务键数，说明重复 100% 来自跨批次。
--
-- 【执行结果】
--   七张事实表 业务键 = 总行数，重复全部归零，业务键一个未损。
--   fact_score 保留 287 行「仅存在于旧批次」的数据（那是真实增量，不能删）。
--
-- 【代码侧已修复】
-- BatchRetention：装载成功且对账通过后自动清理旧批次。
-- 本脚本只处理已经积累的历史脏数据。
--
-- 【业务键（= 各表主键去掉 load_batch）——必须与 005_p2_facts.sql 一致】
--   fact_observation : (stay_id, item_id, item_time, source_type, src_record_id)
--   fact_lab         : (encounter_id, item_id, check_time, source_type, src_record_id)
--   fact_bloodgas    : (stay_id, item_id, item_time, source_type, src_record_id)
--   fact_score       : (stay_id, score_code, score_time, src_record_id)
--   fact_input       : (stay_id, item_id, item_time, src_record_id)
--   fact_output      : (stay_id, item_id, item_time, src_record_id)
--   fact_medication  : (stay_id, execute_time, src_record_id)
--
-- 注意：fact_input / fact_output / fact_medication **没有 source_type 列**，
-- 三者主键都不含它（源表没有 is_auto 列，见 005 的注释）。
-- 我曾按「所有表都有 source_type」的假设写，真库直接报
-- 1054 Unknown column —— 教训：业务键必须逐表核对 DDL，不能类推。
-- ============================================================================


-- ============ 第 1 节：预演（只读）==========================================

SELECT 'fact_score' AS table_name, COUNT(*) AS total_rows,
       COUNT(DISTINCT CONCAT_WS('|', stay_id, score_code, score_time,
                                src_record_id)) AS biz_keys
  FROM fact_score
UNION ALL SELECT 'fact_bloodgas', COUNT(*),
       COUNT(DISTINCT CONCAT_WS('|', stay_id, item_id, item_time,
                                source_type, src_record_id))
  FROM fact_bloodgas
UNION ALL SELECT 'fact_observation', COUNT(*),
       COUNT(DISTINCT CONCAT_WS('|', stay_id, item_id, item_time,
                                source_type, src_record_id))
  FROM fact_observation
UNION ALL SELECT 'fact_lab', COUNT(*),
       COUNT(DISTINCT CONCAT_WS('|', encounter_id, item_id, check_time,
                                source_type, src_record_id))
  FROM fact_lab
UNION ALL SELECT 'fact_input', COUNT(*),
       COUNT(DISTINCT CONCAT_WS('|', stay_id, item_id, item_time, src_record_id))
  FROM fact_input
UNION ALL SELECT 'fact_output', COUNT(*),
       COUNT(DISTINCT CONCAT_WS('|', stay_id, item_id, item_time, src_record_id))
  FROM fact_output
UNION ALL SELECT 'fact_medication', COUNT(*),
       COUNT(DISTINCT CONCAT_WS('|', stay_id, execute_time, src_record_id))
  FROM fact_medication;
-- 判据：total_rows = biz_keys 即无重复。


-- ============ 第 2 节：清理 ===============================================

-- 2.1 判出保留批次（行数最多的那批 = 全量装载的那批）
--
-- 【不能直接按批号 MAX/MIN 取】
-- 实测 fact_bloodgas 只有 full-20261101(307,669) 与 prod-20261101(9,474)。
-- 字典序上 'prod' > 'full'，按 MAX 会保留仅有 9,474 行的 prod 批次，
-- 把 307,669 行全删掉——一次丢 97% 的数据。
-- 故按「行数最多」判定，批号只作并列时的次序。
CREATE TEMPORARY TABLE tmp_keep_bg AS
SELECT load_batch FROM (
    SELECT load_batch, ROW_NUMBER() OVER (ORDER BY COUNT(*) DESC, load_batch DESC) AS rn
      FROM fact_bloodgas GROUP BY load_batch
) t WHERE rn = 1;

-- 2.2 只删「保留批次里已存在」的行，不整批删
--
-- 【为什么不能整批删非保留批次】
-- 实测 fact_score 有 287 个业务键**仅在 full 批次**、10,489 个仅在 prod 批次。
-- 一律按批号删会直接抹掉这些真实增量。必须逐行判存在性。
--
-- 【为什么分批 5000 而不是一条语句】
-- 实测 56 万行一条 DELETE（元组 IN 子查询）撞 A 院约 15 秒单语句窗口，
-- 直接 Socket error。分批后每批可控，且失败不产生半删状态。
DELETE FROM fact_bloodgas
 WHERE load_batch NOT IN (SELECT load_batch FROM tmp_keep_bg)
   AND EXISTS (SELECT 1 FROM fact_bloodgas k
                WHERE k.load_batch IN (SELECT load_batch FROM tmp_keep_bg)
                  AND k.stay_id      = fact_bloodgas.stay_id
                  AND k.item_id      = fact_bloodgas.item_id
                  AND k.item_time    = fact_bloodgas.item_time
                  AND k.src_record_id = fact_bloodgas.src_record_id)
 LIMIT 5000;
-- ↑ 在客户端循环执行，直到影响行数为 0

-- 2.3 fact_score 同理（业务键不含 source_type）
--     备份表 + 索引能让 EXISTS 探测走索引而不是全表扫：
--       CREATE TABLE fact_score_bak_xxx AS SELECT d.* FROM fact_score d
--        WHERE d.load_batch='<非保留批>' AND EXISTS (...);
--       ALTER TABLE fact_score_bak_xxx
--         ADD INDEX idx_bak_key (stay_id, score_code, score_time, src_record_id);
--     再按上面的 DELETE ... EXISTS ... LIMIT 5000 循环。

-- 其余表（observation / lab / input / output / medication）
-- 按第 1 节判据确认确实存在重复后再处理，业务键见文件头清单。


-- ============ 第 3 节：复核 ================================================
-- 重跑第 1 节查询：total_rows 应等于 biz_keys。
-- 若某表仍不等，先查清重复形态，不要继续删。
--
-- 本次执行后的基线（2026-11-05）：
--   fact_score 570,827 / fact_bloodgas 307,669 / fact_observation 334,885
--   fact_lab 76,440 / fact_input 597,729 / fact_output 674,885
--   fact_medication 237,649
--   全部 total_rows = biz_keys
