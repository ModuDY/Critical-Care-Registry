-- MariaDB/MySQL：修订层（方案 §4.3「修订层只回答当时记的是什么」）
--
-- 【为什么要有这张表】
-- 护士改数时，重症系统会把旧值追加进 *_module_item_history，并在 record 里
-- 原地更新成新值。只取 record 会让「改之前记的是什么」永久消失：
-- A 院实测被改写的旧值约 130 万行（observe 1,295,515 / io 162,015 /
-- crrt 26,651 / ecmo 2,614），这些旧值 del_flag 仍是 0，不会被动过滤掉，
-- 也就是说不看 history 根本察觉不到「少了东西」。
--
-- 【为什么不直接拿 history 当事实表】
-- 实测（2026-11-03，两院逐表核对 information_schema / ALL_TAB_COLUMNS）：
--   · observe / measure 的 history 只有 10 列，没有 item_unit / del_flag /
--     update_time；observe / measure / io 连 computer_record_id 都没有；
--   · measure 的 history（7,489,020）比 record（7,561,818）还少 7.3 万行，
--     覆盖不全，无法还原全部旧值 → measure 不建修订层；
--   · history 五张表一张唯一键都没有，同一业务键可以有多个版本。
-- 所以 history 只作修订追溯，当前值仍只来自 record。
--
-- 【为什么没有 STG 落地表 —— 这是一处刻意的架构例外】
-- 本项目其余事实表都是 STG -> CORE 两段。本层不走 STG，理由是成本不对称：
-- 四张 history 合计约 1,690 万行，落 STG 要占十几 GB、而 128MB buffer pool
-- 的实例上这本身就是伤害；而它唯一用途是筛出 130 万行旧值，
-- 相当于为 8% 的结果付 100% 的存储与一次额外全表扫描。
-- 因此本表由装载器直接按患者流式读源 history、在内存中按业务键去重后写入，
-- 中间不落盘。代价是它不能像 STG 那样重放，故装载器必须自己保证幂等
-- （按 load_batch 先清后插，与其余事实表一致的语义）。
--
-- 【只存「被改写掉」的版本】
-- 每个业务键在 history 里有多行，最新一行与 record 的当前值等价（冗余）。
-- 装载时按 (patient_id, item_code, item_time) 保留 create_time/id 最大的一行作为
-- 当前值，其余全部进本表 —— 它们才是「曾经存在、后来被改掉」的版本。
--
-- 【与 fact_observation 的关系】
-- 两者主键完全不同，不可混用：fact_observation 是「一套确定的当前值」，
-- 本表是「同一时点的历次旧值」。任何统计都应基于 fact_observation，
-- 本表只用于敏感度分析（例如「护士改数是否影响 SOFA 评分」）与审计追溯。
CREATE TABLE zing_ccr_db_prod.fact_observation_revision (
    id                BIGINT        AUTO_INCREMENT NOT NULL,
    -- 归属：与 fact_observation 同一套停留窗口口径。
    -- 口径不一致会让同一条观测在两张表里落到不同停留，交叉分析立刻失效。
    stay_id           BIGINT        NOT NULL,
    patient_id        BIGINT        NOT NULL,
    encounter_id      BIGINT        NOT NULL,
    item_id           BIGINT        NOT NULL,
    module            VARCHAR(16)   NOT NULL,
    -- 临床时点：同一业务键的历次版本共用同一个 item_time，
    -- 区分版本靠 record_time（该版本的写入时间）
    item_time         TIMESTAMP     NOT NULL,
    record_time       TIMESTAMP     NULL,
    item_value        DECIMAL(12,4),
    item_json_value   VARCHAR(255),
    item_unit         VARCHAR(32),
    -- device / nurse，来自源 is_auto；observe 的 history 没有该列，
    -- 由装载器按业务键回查 record 补齐，补不到则留空（不猜、不填默认值）
    source_type       VARCHAR(16),
    -- 该版本被哪一次改写取代（取同组下一个版本的 record_time）
    superseded_time   TIMESTAMP     NULL,
    src_record_id     VARCHAR(32)   NOT NULL,
    del_flag          CHAR(1)       DEFAULT '0',
    load_batch        VARCHAR(32)   NOT NULL,
    -- 【为什么用自增 id 而不是业务键复合主键】
    -- 同一业务键在本表本来就会有多行（历次旧值），业务键不唯一。
    -- 唯一性落在 (src_record_id, load_batch)：一条 history 行只能入仓一次。
    PRIMARY KEY (id),
    UNIQUE KEY uq_fact_obs_rev_src (src_record_id, load_batch),
    KEY idx_fact_obs_rev_stay (stay_id, item_time),
    KEY idx_fact_obs_rev_item (item_id, item_time),
    KEY idx_fact_obs_rev_batch (load_batch)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='观测修订层（仅被改写掉的旧值；统计须用 fact_observation）';
