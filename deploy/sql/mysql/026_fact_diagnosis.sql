-- ============================================================================
-- 026 事实表：诊断（fact_diagnosis）
-- ============================================================================
-- 与 dm/026_fact_diagnosis.sql 逐列一致。
--
-- 【行粒度 = 一次住院（encounter），不是一次 ICU 停留】
-- 源表 patient_info_diagnosis 用 patient_info.id（= 一次 ICU 停留）做关联，
-- 看起来像停留级；实测却是「住院级甚至患者级的档案被塞进了停留字段」：
--   全表 69,974 条诊断，只对应 **1,969 个不同的 patient_info.id**，
--   平均每个停留 id 下挂 35 条。同一个 id 下堆的是该患者**历次住院**的诊断。
-- 因此本表的归属单位取 encounter_id，不取 stay_id。
--
-- 【两个时间窗必须分清——这是本表最容易搞错的一处】
--   ✗ ICU 停留窗 [in_depart_time, out_depart_time]
--     按它过滤只剩 619 条停留（9.3%）。出院诊断、他科会诊、门诊诊断全在窗之外，
--     而那 90.7% 是真实诊断，不是噪声。
--   ✓ 住院窗 [admit_time, discharge_time + 1 天]
--     按它过滤剩 1,941 条停留（29.3%），且**内容干净**。
--
-- 为什么必须加住院窗、而不是「只按 encounter 关联」——实测（A 院，6,623 停留）：
--   口径                                   停留覆盖      每次住院的主要诊断条数
--   只按 encounter 关联、不加窗             1,945 (29.4%)   1条:1,065 / 2条:324 / 3条:163 … 最多 78
--   加住院窗                                1,941 (29.3%)   1条:1,803 / 2条:29
-- 【这两列的单位不同，别相减】「停留覆盖 1,941」的单位是**条停留**（dim_stay 行数），
-- 「1条:1,803 / 2条:29」的单位是**个住院**，合计 1,832 个住院。差 109 不是丢失，
-- 而是「一次住院可以有多次 ICU 停留」：6,354 个住院各 1 次停留、118 个有 2 次、
-- 11 个有 3 次（6,354 + 236 + 33 = 6,623 条停留 / 6,483 个住院）。同一次住院的
-- 多次停留共享同一份出院诊断，故每条停留都算「有主要诊断」。按住院计覆盖率
-- 1,832/6,483 = 28.3%，按停留计 1,941/6,623 = 29.3%，两个都对但**分母不同不能混算**。
-- 「一次住院有 78 条主要诊断」在临床上不存在。不加窗时，4,532 个
-- (停留, 主要诊断) 配对里有 2,670 条（59%）的 diag_time 早于入院时间——
-- 那些是**上一次住院**的诊断。把它们挂到这次住院，等于把这个病人因骨折入院时
-- 的主要诊断「股骨粗隆间骨折」，写到这次因脓毒症入院的记录上。
-- 那比留空更糟：留空医生知道没数据，填错了他会写进论文。
-- 加窗的覆盖代价只有 4 条停留（0.2%），却把那批错误内容清掉。
--
-- 【两个百分比口径不同，引用时别混】
--   · 上面那个 59% 是 (停留, 主要诊断) 配对子集的比例，分母 4,532 是配对；
--   · 装载对账的行级比例实测是 50.7%（批号 20261109）：
--     源 69,974 行 → STG 69,973（1 行 4025 年脏时间在 STG 侧隔离）
--     → 事实层 69,973 = 33,332 入仓 + 35,508 过滤 + 1,133 隔离；
--     过滤 35,508 的构成是 35,507 行「早于入院」+ 1 行「晚于出院后 1 天」；
--     隔离 1,133 全部是「源停留不在 dim_stay」，涉及约 40 个 src_patient_id。
--   写成「59% 的行被过滤」是错的，行级是 50.7%。
--
-- 因此**过滤发生在装载期，不在这里的查询期**：本表只存住院窗内的诊断。
-- 窗外的行进不了表，也就无从被误取。装载对账里 `filtered` 因此占五成，
-- 那是正常形态，不是缺陷（见 FactDiagnosisLoader 类注释）。
--
-- 【is_primary 与 is_primary_final 两个标志，不是冗余】
-- 语义、判据与挑选顺序的**唯一真相**在 052_diag_primary_semantics.sql 与
-- DiagnosisProperties 的 Javadoc 里，此处只给一句话索引，不重抄（避免两处漂移）：
--   is_primary        = 该行类型在 diagnosis.primary-type-priority 候选列表内，可多条
--   is_primary_final  = 本次住院在候选中按四键挑出的唯一 winner，每次住院至多一行
--   不变式            = is_primary_final ⊆ is_primary
-- 为什么落成列而不是查询时现算：队列页要按停留显示「主要诊断」，
-- SQL 里现算需要 ORDER BY ... LIMIT 1，而 DM8 不支持 LIMIT、
-- MySQL 相关子查询里的 LIMIT 又极易写成扇出。落成列后
-- 显示侧只写 MAX(diag_name)，一次住院只命中一行，确定且可移植。
--
-- 【diag_level 这一列为什么也搬了，虽然全为 NULL】
-- 源注释说它是 01主要/02次要，实测 69,974 行无一非空。搬它是为了「源确实为空」
-- 这件事可验证——若在这里就丢掉，将来有人会以为是本平台没映射。
-- **任何按 diag_level 判主要诊断的写法都是错的**；同理也不按 diag_type
-- （实测那是西医/中医体系标记）。判据只有一个：diagnosis.primary-type-priority。
--
-- 【不做时间分区】
-- fact_medication 按 execute_time 做了 RANGE 分区，且分区上界写死到 2027。
-- 本表不跟：诊断行数只有万级，分区收益接近于零，而写死的上界会在越过最后
-- 分区时让装载整批失败。分区是给千万行表用的手段，不是风格。
-- ============================================================================

CREATE TABLE zing_ccr_db_prod.fact_diagnosis (
    encounter_id      BIGINT        NOT NULL COMMENT '住院维度；诊断的归属单位是这次住院，不是这次 ICU 停留',
    patient_id        BIGINT        NOT NULL COMMENT 'dim_patient.id',
    stay_id           BIGINT        NULL     COMMENT '建档停留，仅溯源；诊断归属按 encounter_id，不按此列',
    diag_code         VARCHAR(60)            COMMENT '诊断编码，兼容院内码与 ICD-10',
    diag_name         VARCHAR(150)           COMMENT '诊断名称',
    diag_type_name    VARCHAR(150)           COMMENT '诊断类别名称；判据见 052_diag_primary_semantics.sql（不再写死取值）',
    diag_type_code    VARCHAR(150)           COMMENT '诊断类别代码；判据见 052_diag_primary_semantics.sql（B 院按 code 配）',
    diag_kind_name    VARCHAR(30)            COMMENT '诊断方式名称：西医/中医',
    diag_level        VARCHAR(30)            COMMENT '源 diag_level，实测全为 NULL，不可用于判定主要诊断',
    diag_time         TIMESTAMP     NULL     COMMENT '诊断时间，可空；【装载不按它过滤】空值仅在挑 is_primary_final 时视为最旧',
    is_primary        CHAR(1)       DEFAULT '0' COMMENT '1=该行类型在候选列表内，可多条；判据与选口径见 052_diag_primary_semantics.sql',
    is_primary_final  CHAR(1)       DEFAULT '0' COMMENT '1=本次住院唯一挑定的主要诊断，每次住院至多一行；挑选顺序见 052_diag_primary_semantics.sql',
    src_status        VARCHAR(16)            COMMENT '源 status(1正常/0不启用)；与平台审计列 status 不同义',
    del_flag          CHAR(1)       DEFAULT '0' COMMENT '逻辑删除标记',
    src_record_id     VARCHAR(96)   NOT NULL COMMENT '源 patient_info_diagnosis.id',
    load_batch        VARCHAR(96)   NOT NULL COMMENT '装载批次，按批清理与重做的依据',
    create_time       TIMESTAMP     NULL     COMMENT '本平台落库时间',
    PRIMARY KEY (encounter_id, src_record_id),
    -- 队列页按停留取主要诊断：先按 encounter_id 收敛，再命中 final 标志
    KEY idx_fact_diagnosis_primary (encounter_id, is_primary_final),
    -- 按诊断名反查病人（LIKE '%x%' 用不上索引，但等值匹配与去重列表用得上）
    KEY idx_fact_diagnosis_name (diag_name),
    KEY idx_fact_diagnosis_patient (patient_id),
    KEY idx_fact_diagnosis_stay (stay_id),
    KEY idx_fact_diagnosis_time (diag_time),
    KEY idx_fact_diagnosis_load_batch (load_batch),
    -- 取值域与 Java 侧常量逐字对齐；不写 CHECK 会允许 'y'/'Y'/'true' 混入，
    -- 而查询只认 '1'，混入的值会让「主要诊断」静默消失
    CONSTRAINT ck_fact_diagnosis_primary
        CHECK (is_primary IN ('0', '1') AND is_primary_final IN ('0', '1'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='诊断事实（行粒度=一次住院，仅含住院窗内的诊断；源 patient_info_diagnosis）';
