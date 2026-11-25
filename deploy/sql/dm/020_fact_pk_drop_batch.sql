-- ============================================================================
-- 020 事实表主键去掉 load_batch（**存量库升级脚本，全新库不需要**）
-- ============================================================================
-- 与 mysql/020_fact_pk_drop_batch.sql 逐表一致，仅 DROP/ADD 语法不同：
--   · MySQL  ：ALTER TABLE t DROP PRIMARY KEY, ADD PRIMARY KEY (...)  ← 可写在一条里
--   · DM8    ：DROP CONSTRAINT pk_xxx / ADD CONSTRAINT pk_xxx 必须分两条
--
-- 【为什么需要这份脚本】
-- 005_p2_facts.sql 已经把 7 张事实表的主键改成「只含业务键」，
-- 但那只对**新建的库**生效 —— 建表语句是裸 CREATE TABLE，表已存在就整条跳过。
-- 于是存量库出现一个危险的不一致：
--   · 代码侧：装载器已改 REPLACE INTO，按主键判重（假设主键不含 load_batch）
--   · 库侧：  主键仍是 (业务键..., load_batch)
-- 结果 REPLACE INTO 按旧主键判重：不同批次的同一条业务记录仍算两行，
-- **跨批次重复原样回归**，而且不报错。
--
-- 【为什么不能指望 BatchRetention 兜底】
-- 该类已从「消除重复」降级为「清理历史标记」：只有在装载成功且对账通过后
-- 才清理旧批次，且它明确不再用于 STG。主键不一致时，重复在两次清理之间
-- 就已经被查询统计进去了。唯一可靠的约束就是主键本身。
--
-- 【执行前提，三条都必须满足】
-- 1. **先停 ETL**。本侧 DROP 与 ADD 是两条语句，中间存在「表无主键」的窗口
--    （DM 不支持把 DROP CONSTRAINT 与 ADD CONSTRAINT 合进一条 ALTER）。
--    窗口内若有写入，重复行能直接插进去，随后建主键必然失败。
--    停 ETL 后该窗口无并发写入，才是安全的。
-- 2. **业务键重复必须为 0**。ADD CONSTRAINT ... PRIMARY KEY 遇到重复会直接失败。
--    第 0 节就是查这个，必须逐表确认 total = biz_keys 才能往下做。
--    若某表不为 0：先按 018_factor_batch_dedup.sql 的口径去重，再回来执行本脚本。
-- 3. **留维护窗口**。七张表合计 2,700,084 行 / 2.4 GB（2026-11-05 精确 COUNT），
--    改主键要重建表与索引。
--
-- 【可以重复执行，但别无谓重跑】
-- 每次 DROP 后紧接着 ADD 同名约束，故重跑不会报错；
-- 但每次都会重建表，已迁移过的表请不要再跑。
-- ============================================================================


-- ============ 第 0 节：前置检查（只读，必须全部 total = biz_keys）============
--
-- 【为什么用 GROUP BY 取组数，而不是 COUNT(DISTINCT 拼接串)】
-- 这份预检的唯一目的是**精确**回答「业务键有没有重复」——它的结论直接决定
-- 运维要不要去跑 018 去重（那是会 DELETE 的脚本）。判错的方向只有一种有害：
-- 把「没重复」误判成「有重复」→ 白跑一次会删数据的脚本。
--
-- 曾考虑两端都用 || 拼成串再 DISTINCT（018 就是这么写的），但那条路有两个坑：
--   ① 裸拼时间列：DM8 的 || 要求操作数能隐式转字符型，TIMESTAMP 不在其列，
--      直接 `item_time || '|'` 会报类型不匹配，整节一条结果都出不来。
--   ② 套 TO_CHAR 截断：TO_CHAR(t,'YYYY-MM-DD HH24:MI:SS') 只到秒。而主键里的
--      item_time 是完整精度，若数据带亚秒，两个**不同**的业务键会被截成同一个串，
--      biz_keys 于是算少 → 看起来像有重复 → 引导运维去跑会删数据的 018。
--      这个方向的错最危险，而且从结果上完全看不出是截断造成的。
--   ③ 换更长的格式串（如带小数秒）能绕开 ②，但那是在赌 DM 的格式符实现，
--      而我手边没有 DM 实例可以验证 —— 不赌。
--
-- GROUP BY 直接按列的**真实值**分组，不经过任何字符串转换：精度、格式、
-- 隐式转换全都不参与判断。这是唯一不需要额外假设的写法。
-- （MySQL 侧用 COUNT(DISTINCT a, b, c) 多列 DISTINCT，同样是按列值判，同样精确；
--   那是 MySQL 的扩展语法，DM 不支持，故两侧写法不同，但口径一致。）

SELECT 'fact_observation' AS table_name, t.total_rows,
       (SELECT COUNT(*) FROM (SELECT 1 FROM zing_ccr_db_prod.fact_observation
                               GROUP BY stay_id, item_id, item_time, source_type, src_record_id) k) AS biz_keys
  FROM (SELECT COUNT(*) AS total_rows FROM zing_ccr_db_prod.fact_observation) t
UNION ALL SELECT 'fact_lab', t.total_rows,
       (SELECT COUNT(*) FROM (SELECT 1 FROM zing_ccr_db_prod.fact_lab
                               GROUP BY encounter_id, item_id, check_time, source_type, src_record_id) k)
  FROM (SELECT COUNT(*) AS total_rows FROM zing_ccr_db_prod.fact_lab) t
UNION ALL SELECT 'fact_bloodgas', t.total_rows,
       (SELECT COUNT(*) FROM (SELECT 1 FROM zing_ccr_db_prod.fact_bloodgas
                               GROUP BY stay_id, item_id, item_time, source_type, src_record_id) k)
  FROM (SELECT COUNT(*) AS total_rows FROM zing_ccr_db_prod.fact_bloodgas) t
UNION ALL SELECT 'fact_score', t.total_rows,
       (SELECT COUNT(*) FROM (SELECT 1 FROM zing_ccr_db_prod.fact_score
                               GROUP BY stay_id, score_code, score_time, src_record_id) k)
  FROM (SELECT COUNT(*) AS total_rows FROM zing_ccr_db_prod.fact_score) t
UNION ALL SELECT 'fact_input', t.total_rows,
       (SELECT COUNT(*) FROM (SELECT 1 FROM zing_ccr_db_prod.fact_input
                               GROUP BY stay_id, item_id, item_time, src_record_id) k)
  FROM (SELECT COUNT(*) AS total_rows FROM zing_ccr_db_prod.fact_input) t
UNION ALL SELECT 'fact_output', t.total_rows,
       (SELECT COUNT(*) FROM (SELECT 1 FROM zing_ccr_db_prod.fact_output
                               GROUP BY stay_id, item_id, item_time, src_record_id) k)
  FROM (SELECT COUNT(*) AS total_rows FROM zing_ccr_db_prod.fact_output) t
UNION ALL SELECT 'fact_medication', t.total_rows,
       (SELECT COUNT(*) FROM (SELECT 1 FROM zing_ccr_db_prod.fact_medication
                               GROUP BY stay_id, execute_time, src_record_id) k)
  FROM (SELECT COUNT(*) AS total_rows FROM zing_ccr_db_prod.fact_medication) t;
-- 判据：每一行 total_rows = biz_keys 才继续。有任一不等，停止执行。


-- ============ 第 1 节：迁移 ================================================
--
-- 约束名沿用 005 的 pk_<表名>。DM 删主键只能按约束名，不能像 MySQL 那样
-- 直接 DROP PRIMARY KEY —— 所以这里的名字必须与 005 完全一致，
-- 改名会让本脚本在存量库上报「约束不存在」。

-- 1.1 观测
ALTER TABLE zing_ccr_db_prod.fact_observation DROP CONSTRAINT pk_fact_observation;
ALTER TABLE zing_ccr_db_prod.fact_observation
    ADD CONSTRAINT pk_fact_observation
    PRIMARY KEY (stay_id, item_id, item_time, source_type, src_record_id);

-- 1.2 检验
ALTER TABLE zing_ccr_db_prod.fact_lab DROP CONSTRAINT pk_fact_lab;
ALTER TABLE zing_ccr_db_prod.fact_lab
    ADD CONSTRAINT pk_fact_lab
    PRIMARY KEY (encounter_id, item_id, check_time, source_type, src_record_id);

-- 1.3 血气
ALTER TABLE zing_ccr_db_prod.fact_bloodgas DROP CONSTRAINT pk_fact_bloodgas;
ALTER TABLE zing_ccr_db_prod.fact_bloodgas
    ADD CONSTRAINT pk_fact_bloodgas
    PRIMARY KEY (stay_id, item_id, item_time, source_type, src_record_id);

-- 1.4 评分
ALTER TABLE zing_ccr_db_prod.fact_score DROP CONSTRAINT pk_fact_score;
ALTER TABLE zing_ccr_db_prod.fact_score
    ADD CONSTRAINT pk_fact_score
    PRIMARY KEY (stay_id, score_code, score_time, src_record_id);

-- 1.5 入量（无 source_type 列）
ALTER TABLE zing_ccr_db_prod.fact_input DROP CONSTRAINT pk_fact_input;
ALTER TABLE zing_ccr_db_prod.fact_input
    ADD CONSTRAINT pk_fact_input
    PRIMARY KEY (stay_id, item_id, item_time, src_record_id);

-- 1.6 出量（无 source_type 列）
ALTER TABLE zing_ccr_db_prod.fact_output DROP CONSTRAINT pk_fact_output;
ALTER TABLE zing_ccr_db_prod.fact_output
    ADD CONSTRAINT pk_fact_output
    PRIMARY KEY (stay_id, item_id, item_time, src_record_id);

-- 1.7 用药
ALTER TABLE zing_ccr_db_prod.fact_medication DROP CONSTRAINT pk_fact_medication;
ALTER TABLE zing_ccr_db_prod.fact_medication
    ADD CONSTRAINT pk_fact_medication
    PRIMARY KEY (stay_id, execute_time, src_record_id);


-- ============ 第 2 节：复核（只读）==========================================
--
-- 2.1 主键里不应再出现 load_batch。
--     DM 用 ALL_CONS_COLUMNS（MySQL 用 KEY_COLUMN_USAGE），约束类型 P = 主键。
SELECT c.TABLE_NAME,
       LISTAGG(c.COLUMN_NAME, ',') WITHIN GROUP (ORDER BY c.POSITION) AS pk_columns
  FROM ALL_CONS_COLUMNS c
  JOIN ALL_CONSTRAINTS k
    ON k.OWNER = c.OWNER AND k.CONSTRAINT_NAME = c.CONSTRAINT_NAME
 WHERE UPPER(c.OWNER) = 'ZING_CCR_DB_PROD'
   AND k.CONSTRAINT_TYPE = 'P'
   AND UPPER(c.TABLE_NAME) IN ('FACT_OBSERVATION', 'FACT_LAB', 'FACT_BLOODGAS',
                               'FACT_SCORE', 'FACT_INPUT', 'FACT_OUTPUT', 'FACT_MEDICATION')
 GROUP BY c.TABLE_NAME
 ORDER BY c.TABLE_NAME;
-- 判据：7 行的 pk_columns 都不含 load_batch。

-- 2.2 load_batch 列必须**仍然存在**（只是退出主键，不是删列）。
--     它仍被装载器写入、被按批统计与清理使用；若误删，装载器会直接报列不存在。
SELECT TABLE_NAME, COUNT(*) AS has_load_batch
  FROM ALL_TAB_COLUMNS
 WHERE UPPER(OWNER) = 'ZING_CCR_DB_PROD'
   AND UPPER(COLUMN_NAME) = 'LOAD_BATCH'
   AND UPPER(TABLE_NAME) IN ('FACT_OBSERVATION', 'FACT_LAB', 'FACT_BLOODGAS',
                             'FACT_SCORE', 'FACT_INPUT', 'FACT_OUTPUT', 'FACT_MEDICATION')
 GROUP BY TABLE_NAME;
-- 判据：7 行都存在（has_load_batch = 1）。

-- 2.3 重新用第 0 节跑一遍，确认迁移过程没有引入重复。
