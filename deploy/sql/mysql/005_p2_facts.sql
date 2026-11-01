-- MariaDB/MySQL：P2 事实层 —— fact_observation（方案 §4.3）
--
-- 只实现 fact_observation：方案 §4.3 仅对这张表给了完整 DDL，
-- 其余 6 张只有文字规则、列清单未经确认，不臆造。见待确认事项 Q5。
--
-- MySQL 分区硬约束：分区列必须是每个唯一键的一部分。
-- 本表主键已含 item_time，满足要求（DM8 侧无此限制，但仍统一写法）。

CREATE TABLE zing_ccr_db_prod.fact_observation (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    item_time       TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP NULL,
    item_value      DECIMAL(12,4),
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    source_type     VARCHAR(16)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(32)   NOT NULL,
    load_batch      VARCHAR(32)   NOT NULL,
    -- 【主键必须含 load_batch】与 fact_bloodgas 同一理由，这里曾被漏掉：
    -- 原主键 (stay_id,item_id,item_time,source_type,src_record_id) 不含批号，
    -- 而装载器清理只 `DELETE ... WHERE load_batch = ?`。换批号重跑时同一源行
    -- 业务键完全相同 → 第一条 INSERT 就 Duplicate entry，整批装载失败。
    -- 对 fact_observation 尤其致命：它是 STG 1,812 万行的落点，
    -- 一次失败意味着几小时的搬运白做，且残留行让重跑继续失败。
    --
    -- 【试过改自增主键，结论是不值得】实测（真实 item_time，跨 4 个分区）：
    --   分区+复合主键              5,000 行 2,024 ms  ← 保持这个
    --   不分区+自增主键+唯一索引    5,000 行 1,770 ms  ← 只快 12%
    -- 一开始用假数据（全部时间落在同一分区）测出快 3.3 倍，
    -- 那是分区开销被消除后的假象；真实数据跨分区时优势基本消失。
    -- 为 12% 放弃时间分区不值得：分区让「按年份清理/查询」不必扫全表。
    PRIMARY KEY (stay_id, item_id, item_time, source_type, src_record_id, load_batch),
    -- 【必须有单独的 load_batch 索引】它是主键的最后一列，
    -- 所以 `WHERE load_batch = ?` 完全用不上主键前缀 → 全表扫描。
    -- 实测 6.5 万行扫 1,976 ms；而 fact_observation 是 1,812 万行的落点，
    -- 装载器每次重跑都要先按批号清一遍，会白等几十分钟。
    -- 这一列区分度极低（通常只有一两个批号），索引本身很小。
    KEY idx_fact_obs_load_batch (load_batch),
    KEY idx_fact_obs_item_time (item_id, item_time),
    KEY idx_fact_obs_stay_time (stay_id, item_time),
    KEY idx_fact_obs_encounter (encounter_id)</
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='观测事实（observe/measure/crrt/ecmo 当前值）'
-- RANGE 分区必须用整数边界。这里保留 TIMESTAMP 类型（规范 §3.3 禁 DATETIME），
-- 靠 UNIX_TIMESTAMP() 转成秒数做分区键 —— MariaDB 10.5 实测可用。
--
-- 两种看似更"标准"的写法都建不起来，且报错都不指向真实原因：
--   PARTITION BY RANGE (item_time) + ('2025-01-01 ...')  → 1697 "必须为 INT"
--   PARTITION BY RANGE COLUMNS (item_time)             → 1659
--       "item_time 的类型不允许此分区"（RANGE COLUMNS 不支持 TIMESTAMP）
-- 只有 RANGE COLUMNS + DATETIME 能用，但那要违反"时间列一律 TIMESTAMP"，
-- 所以选整数表达式分区。边界值即 UNIX 秒，皆为 UTC：
--   2025-01-01 = 1735689600 / 2026-01-01 = 1767225600 / 2027-01-01 = 1798761600
PARTITION BY RANGE (UNIX_TIMESTAMP(item_time)) (
    PARTITION p_2024h2 VALUES LESS THAN (1735689600),
    PARTITION p_2025   VALUES LESS THAN (1767225600),
    PARTITION p_2026   VALUES LESS THAN (1798761600),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

-- ============ fact_lab ============
-- 列契约 §2.1：复用 fact_observation 骨架，但
--   1. 无 stay_id —— 检验是住院级，停留归属由研究视图按
--      encounter_id + check_time + 出入科时间分配（方案 §4.4 规则 4）。
--      直接落 stay_id 会把「入 ICU 前的基线检验」强行塞进某个停留，
--      而基线肌酐正是 KDIGO 分期最敏感的一步。
--   2. check_time 替代 item_time。
--   3. 增 raw_value / comparator / parse_status / lis_item_code。
--
-- 不分区：方案 §13.4 要求容量按 ICU 白名单实测行数估算，
-- ICU 相关 LIS 规模在百万级而非亿级，分区收益不足以承担维护成本。
CREATE TABLE zing_ccr_db_prod.fact_lab (
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    check_time      TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP NULL,
    -- 解析后的数值部分；非数值或不可无损存储时为 NULL（见 parse_status）
    item_value      DECIMAL(12,4),
    -- 文本结果原文（阳性/阴性/描述）；数值型为 NULL，避免同一信息写两处
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    -- 源值原文，长度与源列 varchar(500) 对齐。永不修剪：
    -- 审计要看的是源里究竟写了什么，包括 "<0.01" 的符号与前后空格。
    raw_value       VARCHAR(500),
    -- 关系符：'<' / '<=' / '>' / '>='；无符号为 NULL。
    -- 判据见 LabComparator：<0.01 的数值是边界值而非精确测量值。
    comparator      VARCHAR(2),
    -- 解析状态，取值域见 LabParseStatus。这一列是本表的可靠性核心：
    -- 没有它，item_value 为 NULL 时无法区分「源里没有」「文本结果」「格式坏了」
    parse_status    VARCHAR(16),
    -- LIS 项目编码。与 item_id 并存：item_id 走本地字典归一，
    -- lis_item_code 保留源侧编码，便于与 LIS 原始系统对账
    lis_item_code   VARCHAR(64),
    source_type     VARCHAR(16)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(32)   NOT NULL,
    load_batch      VARCHAR(32)   NOT NULL,
    -- 【主键必须含 load_batch】同 fact_bloodgas 的理由（见那里的注释）：
    -- 不含批号时，清理按批号删不干净，换批号重跑会在第一条 INSERT 撞主键。
    PRIMARY KEY (encounter_id, item_id, check_time, source_type, src_record_id, load_batch),
    -- load_batch 在主键末列，按批号清理用不上前缀 → 必须单独索引（同 fact_observation）
    KEY idx_fact_lab_load_batch (load_batch),
    KEY idx_fact_lab_enc_time (encounter_id, check_time),
    KEY idx_fact_lab_item_time (item_id, check_time),
    KEY idx_fact_lab_lis (lis_item_code, check_time),
    -- 取值域约束：只允许 LabParseStatus / LabComparator 枚举内的值。
    -- 留自由文本的话，后续加一个拼写变体就会让下游过滤条件静默漏掉那一类。
    CONSTRAINT ck_fact_lab_comparator
        CHECK (comparator IS NULL OR comparator IN ('<', '<=', '>', '>=')),
    CONSTRAINT ck_fact_lab_parse_status
        CHECK (parse_status IS NULL OR parse_status IN
            ('numeric', 'below_limit', 'above_limit', 'text', 'empty',
             'overflow_scale', 'overflow_range'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='检验事实（原始值与解析结果并存）';

-- ============ fact_bloodgas ============
-- 列契约 §2.1：沿用 fact_observation 骨架，item_time 取血气采样时间，不增列。
-- 源表 patient_abs_record_item 无时间列（21 列实测确认），
-- 时点由上级 patient_abs_record.simple_time 回填（采样时间，不是 report_time）。
--
-- 源侧同一 item_code 有三种名称形态，是软件版本差异：
--   502842   病人温度校正氧分压 / PO2ct   ← PaO2
--   11010272 吸氧浓度 / FiO2              ← FiO2
--   505845   全血乳酸 / LA                ← Lac
-- item_id 只能由 item_code 映射。按 item_name 匹配只会命中当前版本那一小部分，
-- 历史数据整段丢失且不报错。
CREATE TABLE zing_ccr_db_prod.fact_bloodgas (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    item_time       TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP NULL,
    item_value      DECIMAL(12,4),
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    source_type     VARCHAR(16)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(32)   NOT NULL,
    load_batch      VARCHAR(32)   NOT NULL,
    -- 【主键必须含 load_batch】原主键 (stay_id,item_id,item_time,source_type,src_record_id)
    -- 不含批号，与装载器的幂等承诺相矛盾：
    --   装载器清理只 `DELETE ... WHERE load_batch = ?`，
    --   但换一个批号重跑时，同一源行的业务键完全相同 → 撞主键失败。
    -- 实测踩到：e2e-bg-20261101 的 9,474 行残留让 prod-20261101 整批装载
    -- 在第一条 INSERT 就报 Duplicate entry。
    -- 加上 load_batch 后，批号天然隔离，清理按批号就是完整的，
    -- 且不同批次各自保留（这正是 load_batch 存在的意义）。
    PRIMARY KEY (stay_id, item_id, item_time, source_type, src_record_id, load_batch),
    -- load_batch 在主键末列，按批号清理用不上前缀 → 必须单独索引（同 fact_observation）
    KEY idx_fact_bg_load_batch (load_batch),
    KEY idx_fact_bg_stay_time (stay_id, item_time),
    KEY idx_fact_bg_item_time (item_id, item_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='血气事实（PaO2/FiO2/Lac，时点为采样时间）'
-- 分区写法同 fact_observation，理由见那里的注释
PARTITION BY RANGE (UNIX_TIMESTAMP(item_time)) (
    PARTITION p_2024h2 VALUES LESS THAN (1735689600),
    PARTITION p_2025   VALUES LESS THAN (1767225600),
    PARTITION p_2026   VALUES LESS THAN (1798761600),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

-- ============ fact_score ============
-- 列契约 §2.1：用 score_time，增 score_code / score_value / score_json。
-- 但实测发现契约未覆盖的一点，按契约建表会静默丢绝大多数评分：
--
--   patient_doc_record_score.score_value 是 text，不是总分。
--   GCS 存分项编码串（E4VTM3 = E4 / V插管 / M3），CAM 存「无谵妄」。
--   实测 229,040 条 GCS 中 229,009 条（99.99%）非纯数值；
--   CAM 68,326 条中 68,324 条非纯数值。
--
-- 若只保留 score_value DECIMAL，GCS 会表现为「该院没有 GCS 数据」——
-- 解析不了就变 NULL，报表看到空而不是报错，这是本项目反复出现的失效模式。
-- 故三列并列：score_text 存原文、score_value 存解析值、parse_status 存原因。
--
-- GCS 实测出现 0 与 16（理论 3~15），属源数据缺陷，交 DQ 打标；
-- 不在 DDL 里夹 CHECK 范围——夹紧会把越界记录改成合法值，掩盖问题。
--
-- 时点不在明细表（13 列无时间列），score_time 回填上级
-- patient_doc_record.record_time（实测 1,039,905 行全非空）；
-- score_code 取上级 doc_code。
CREATE TABLE zing_ccr_db_prod.fact_score (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    score_time      TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP NULL,
    score_code      VARCHAR(32)   NOT NULL,
    score_value     DECIMAL(12,4),
    score_text      VARCHAR(150),
    score_json      VARCHAR(760),
    parse_status    VARCHAR(16),
    source_type     VARCHAR(16)   NOT NULL,
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(32)   NOT NULL,
    load_batch      VARCHAR(32)   NOT NULL,
    -- 同 fact_bloodgas：主键必须含 load_batch，否则换批号重跑撞键。
    -- 装载器清理按批号，批号不进主键时「幂等」只对同批号成立
    PRIMARY KEY (stay_id, score_code, score_time, src_record_id, load_batch),
    -- load_batch 在主键末列，按批号清理用不上前缀 → 必须单独索引（同 fact_observation）
    KEY idx_fact_score_load_batch (load_batch),
    KEY idx_fact_score_stay_time (stay_id, score_code, score_time),
    KEY idx_fact_score_code_time (score_code, score_time),
    -- 取值域与 Java 枚举 ScoreParseStatus 逐字对齐，理由同 fact_lab.parse_status
    CONSTRAINT ck_fact_score_parse_status
        CHECK (parse_status IS NULL OR parse_status IN
            ('numeric', 'coded', 'coded_partial', 'malformed',
             'out_of_range', 'text', 'empty', 'unknown'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='评分事实（GCS/RASS/CPOT/CAM 等文书评分）';

-- ============ fact_input / fact_output（出入量，方案 §4.x）============
-- 列契约：复用 fact_observation 骨架，但
--   1. 拆成两张物理表，方向由「表」承载而非列——出量（尿量/引流/超滤）查询
--      远多于入量，分开后液体平衡与 CRRT 超滤分析不必每次按方向过滤。
--   2. 无 source_type：源表 patient_io_module_item_record 没有 is_auto 列
--      （出入量只有手工/刷新两种记录模式，没有设备/护士之分）。
--      方向不靠前缀猜（实测出量项 ii_nl 尿量、ii_cll 超滤仍以 ii_ 开头），
--      唯一权威是 config_io_item.io_type，已沉淀到 dim_item.io_type。
--   3. 增 record_type：源侧记录模式（input=手工录入 / refresh=刷新同步）。
--      它只是数据来源标注，不进主键——同一时点同项目重录应覆盖而非并存。
--   4. item_value 量级更大：液体按 ml 计，超滤/引流量可上数千，DECIMAL(14,4)。
--   5. 主键含 load_batch：同 fact_score 的换批号重跑结论——批号不进主键时
--      「幂等」只对同批号成立，换批号重跑会撞键。
-- 分区写法同 fact_observation（RANGE + UNIX_TIMESTAMP 整数边界），理由见那里注释。
CREATE TABLE zing_ccr_db_prod.fact_input (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    item_time       TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP NULL,
    item_value      DECIMAL(14,4),
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    record_type     VARCHAR(16),
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(32)   NOT NULL,
    load_batch      VARCHAR(32)   NOT NULL,
    PRIMARY KEY (stay_id, item_id, item_time, src_record_id, load_batch),
    -- load_batch 在主键末列，按批号清理用不上前缀 → 必须单独索引（同 fact_observation）
    KEY idx_fact_input_load_batch (load_batch),
    KEY idx_fact_input_item_time (item_id, item_time),
    KEY idx_fact_input_stay_time (stay_id, item_time),
    KEY idx_fact_input_encounter (encounter_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='入量事实（液体入量，方向由表承载）'
PARTITION BY RANGE (UNIX_TIMESTAMP(item_time)) (
    PARTITION p_2024h2 VALUES LESS THAN (1735689600),
    PARTITION p_2025   VALUES LESS THAN (1767225600),
    PARTITION p_2026   VALUES LESS THAN (1798761600),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

CREATE TABLE zing_ccr_db_prod.fact_output (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NOT NULL,
    item_time       TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP NULL,
    item_value      DECIMAL(14,4),
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    record_type     VARCHAR(16),
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(32)   NOT NULL,
    load_batch      VARCHAR(32)   NOT NULL,
    PRIMARY KEY (stay_id, item_id, item_time, src_record_id, load_batch),
    -- load_batch 在主键末列，按批号清理用不上前缀 → 必须单独索引（同 fact_observation）
    KEY idx_fact_output_load_batch (load_batch),
    KEY idx_fact_output_item_time (item_id, item_time),
    KEY idx_fact_output_stay_time (stay_id, item_time),
    KEY idx_fact_output_encounter (encounter_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='出量事实（尿量/引流/超滤，方向由表承载）'
PARTITION BY RANGE (UNIX_TIMESTAMP(item_time)) (
    PARTITION p_2024h2 VALUES LESS THAN (1735689600),
    PARTITION p_2025   VALUES LESS THAN (1767225600),
    PARTITION p_2026   VALUES LESS THAN (1798761600),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);

-- ============ fact_medication（用药事实，方案 §4.3 + 实测订正）============
-- 骨架复用 fact_observation，差异只在：
--   1. 用 execute_time 替代 item_time（方案 §2.1 明确规定，下游必须按表选列）；
--   2. 增 advice_id / group_id / drug_code / drug_dose + drug_dose_unit +
--      speed + speed_unit（方案 §2.1）；
--   3. 无 source_type：源表没有 is_auto 列（同 fact_input/fact_output 的理由）；
--   4. 增 execute_id：一次泵注对应多条药品明细，它把同组明细串起来。
--
-- 【粒度：一条 drug 明细一行，不是一次给药一行】
-- 实测 1,847,402 行分布于 1,239,895 个 execute_id，一个 execute 最多挂 13 条。
-- 若按 execute 聚合，同一次泵注的多个组分（溶媒/主药/附加药）会互相覆盖，
-- 只剩最后一个——不报错，只是数据没了。
-- 因此主键含 src_record_id（源 drug 行 id），与骨架一致。
--
-- 【speed 是体积泵速，不是剂量速率】
-- 实测 drug_speed_unit 全部为 'ml/h'（1,569,157 行）。要得到 μg/kg/min
-- 的剂量速率必须用 drug_dose / liquid_amount 折算，而 liquid_amount
-- 实测 13.3% 为空或 0。所以 speed 如实存<b>源侧泵速原值</b>，
-- speed_unit 存源单位，折算可行性单列 speed_derivable——
-- 在事实层就换算会把「算不出来」与「算出来是 0」混为一谈。
--
-- 【item_id 可空，这是与骨架的唯一实质偏离】
-- 药品字典 config_drug（14,983 行）实测 drug_code 行级命中 97%，
-- 未命中的 3% 是「NS48ml+多巴胺2mg」这类<b>配方串</b>，不是规范编码。
-- 强制 NOT NULL 则这 3% 要么被丢弃（SOFA 循环项少一批），
-- 要么填 0（与 dim_item 左连接查出「未知项目」且全是同一项）——
-- 两种都在静默改数据。故允许 NULL，用 drug_code / drug_name 保留原始文本，
-- 让「有没有对上字典」是可查事实而不是靠填充值掩盖。
CREATE TABLE zing_ccr_db_prod.fact_medication (
    stay_id         BIGINT        NOT NULL,
    patient_id      BIGINT        NOT NULL,
    encounter_id    BIGINT        NOT NULL,
    item_id         BIGINT        NULL,
    execute_time    TIMESTAMP     NOT NULL,
    store_time      TIMESTAMP NULL,
    item_value      DECIMAL(14,4),
    item_json_value VARCHAR(255),
    item_unit       VARCHAR(32),
    advice_id       VARCHAR(96),
    group_id        VARCHAR(96),
    execute_id      VARCHAR(96),
    drug_code       VARCHAR(96),
    drug_name       VARCHAR(765),
    drug_dose       DECIMAL(14,4),
    drug_dose_unit  VARCHAR(32),
    speed           DECIMAL(14,4),
    speed_unit      VARCHAR(32),
    speed_derivable CHAR(1),
    del_flag        CHAR(1)       DEFAULT '0',
    src_record_id   VARCHAR(32)   NOT NULL,
    load_batch      VARCHAR(32)   NOT NULL,
    PRIMARY KEY (stay_id, execute_time, src_record_id, load_batch),
    -- load_batch 在主键末列，按批号清理用不上前缀 → 必须单独索引（同 fact_input）
    KEY idx_fact_medication_load_batch (load_batch),
    KEY idx_fact_medication_stay_time (stay_id, execute_time),
    KEY idx_fact_medication_drug (drug_code, execute_time),
    KEY idx_fact_medication_execute (execute_id),
    KEY idx_fact_medication_encounter (encounter_id),
    -- 取值域与 Java 侧常量逐字对齐；'n' 表示缺 drug_dose 或 liquid_amount，
    -- 无法折算剂量速率（不是「速率为 0」）
    CONSTRAINT ck_fact_medication_derivable
        CHECK (speed_derivable IS NULL OR speed_derivable IN ('y', 'n'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用药事实（泵注/医嘱执行明细）'
PARTITION BY RANGE (UNIX_TIMESTAMP(execute_time)) (
    PARTITION p_2024h2 VALUES LESS THAN (1735689600),
    PARTITION p_2025   VALUES LESS THAN (1767225600),
    PARTITION p_2026   VALUES LESS THAN (1798761600),
    PARTITION p_max    VALUES LESS THAN (MAXVALUE)
);
