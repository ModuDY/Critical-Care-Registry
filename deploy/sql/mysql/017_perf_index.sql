-- ================================================================
-- 017 查询侧索引补丁（MySQL / MariaDB）
--
-- 【本脚本默认不执行，需显式 opt-in】
-- 加索引不是「免费的优化」。每加一个索引：
--   ① 装载时每次 INSERT 都要多维护一棵 B+树；
--   ② 索引本身占磁盘与 buffer pool；
--   ③ 大表上 CREATE INDEX 本身就是一次全表扫描 + 排序。
-- 院方实例 innodb_buffer_pool_size 仅 128 MB，
-- 而 fact_observation 是 1,812 万行 / 8 GB —— 索引页放不进内存，
-- 这正是不加索引时装载吞吐只有 300–850 行/秒的原因。
-- 在 128 MB 的 buffer pool 上加第三个二级索引，
-- 很可能让装载更慢，而不是更快。
--
-- 因此：**先在业务低峰期单独执行下面每一条，并对比装载吞吐**。
-- 若装载明显变慢，DROP 掉即可（见文件末尾的回滚语句）。
--
-- 【什么时候值得加】
-- 判断依据不是「查询快了多少」，而是「查询频率 × 单次节省时间」
-- 是否大于「装载频率 × 单次维护成本」。
-- 本系统的装载是每天凌晨跑一轮（01:00–06:00），
-- 而页面查询是白天随时发生 —— 所以查询侧权重更高。
-- 但这只在「确实有大量该模式查询」时成立，故仍要求先测量。
-- ================================================================

-- ---------- 1. fact_observation 的变量覆盖率查询 ----------
-- 支撑：VariableService.stats(module) 的
--       SELECT item_id, COUNT(DISTINCT stay_id) FROM fact_observation
--       WHERE del_flag='0' AND item_id IN (...) GROUP BY item_id
--
-- 【为什么现有索引不够】
-- 现有 idx_fact_obs_item_time (item_id, item_time) 只含 item_id 与 item_time，
-- 不含 stay_id 也不含 del_flag。查询要取 stay_id 做 DISTINCT，
-- 优化器只能走「索引找到行 → 逐行回表读 stay_id」——
-- 1,812 万次随机回表，每次都可能在磁盘上。
--
-- 【为什么把 del_flag 与 stay_id 放在后面】
-- 前缀 (item_id) 保证 WHERE item_id IN (...) 能用索引；
-- 把 stay_id 纳入索引后，COUNT(DISTINCT stay_id) 变成「只读索引」，
-- 不再回表 —— 这是本补丁的主要收益来源。
-- del_flag 放在 stay_id 之后：若放在 stay_id 之前，
-- 索引变成 (item_id, del_flag, stay_id)，同样能用，
-- 但 del_flag 取值几乎全是 '0'，选择性为零，
-- 放在前面只会增加索引宽度而不带来过滤收益。
--
-- 【这是覆盖索引（covering index）】
-- 查询涉及的列 item_id / stay_id / del_flag 全部在索引里，
-- 优化器可以完全不碰表数据。代价是索引体积约为
-- 原表 (item_id, stay_id) 两列之和，对 1,812 万行约 200–300 MB。
CREATE INDEX idx_fact_obs_item_stay ON zing_ccr_db_prod.fact_observation
    (item_id, stay_id, del_flag);

-- ---------- 2. fact_lab 的变量覆盖率查询 ----------
-- 支撑：VariableService.stats('lab')
--       注意 fact_lab 的粒度是 encounter_id（没有 stay_id）
--
-- 现有 idx_fact_lab_item_time (item_id, check_time) 不含 encounter_id，
-- 同样需要逐行回表。fact_lab 是百万行级，收益小于 fact_observation
-- 但仍可观（回表次数从百万降到零）。
CREATE INDEX idx_fact_lab_item_enc ON zing_ccr_db_prod.fact_lab
    (item_id, encounter_id, del_flag);

-- ---------- 3. fact_input / fact_output ----------
-- 支撑：VariableService.stats('io') 的两个方向
-- 与 fact_observation 同形态；这两张表数十万行级，
-- 现有 (item_id, item_time) 已能定位，
-- 补覆盖索引的收益相对有限 —— 故默认注释掉，
-- 只在实测「io 的覆盖率查询明显慢」时再启用。
-- CREATE INDEX idx_fact_input_item_stay ON zing_ccr_db_prod.fact_input
--     (item_id, stay_id, del_flag);
-- CREATE INDEX idx_fact_output_item_stay ON zing_ccr_db_prod.fact_output
--     (item_id, stay_id, del_flag);

-- ---------- 回滚（若装载吞吐明显下降） ----------
-- DROP INDEX idx_fact_obs_item_stay ON zing_ccr_db_prod.fact_observation;
-- DROP INDEX idx_fact_lab_item_enc  ON zing_ccr_db_prod.fact_lab;

-- ---------- 验证建议 ----------
-- 加索引前先记录基线，加完后用同样的查询与装载任务对比：
--   -- 查询侧（应在加索引后从「秒级/超时」降到毫秒级）
--   EXPLAIN SELECT item_id, COUNT(DISTINCT stay_id), COUNT(*)
--     FROM zing_ccr_db_prod.fact_observation
--     WHERE del_flag='0' AND item_id IN (1,2,3) GROUP BY item_id;
--   关注 Extra 是否出现 "Using index"（覆盖索引生效）
--
--   -- 装载侧（对比加索引前后的行/秒）
--   观察 ETL 日志里 fact_observation 的装载吞吐
