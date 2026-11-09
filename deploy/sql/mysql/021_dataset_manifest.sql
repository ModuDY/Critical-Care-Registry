-- ================================================================
-- 021 数据集快照 manifest（MySQL / MariaDB）
-- 与 dm/021_dataset_manifest.sql 逐列一致，仅自增写法、索引内联与表选项不同。
--
-- 【这张表回答的问题：论文被质疑时，能不能自证「这个数字是怎么算出来的」】
-- 现有 research_dataset 只记「框住了哪批人」（cohort_filter 是原始 JSON），
-- 没有记「用的是哪一版算法、哪一批数据、哪一版字典」。
-- 三年后重跑同一份 filter_json，结果不会一样——因为派生表被重算过、
-- 字典补过项、单位映射改过。那时无法回答审稿人的「请复现表 1」。
-- 本表就是那一次构建的**不可变证据包**。
--
-- 【为什么一行一个 dataset_code，而不是一行一次构建】
-- 数据集本身是「一次物化的产物」，table_name 里已带 yyyyMMddHHmmss，
-- 重建会生成新 code 与新表，旧行不动。把多次构建混在一张表里，
-- 「这个数字对应哪一版」立刻退化成时间轴推理。故 manifest 与 dataset 同粒度。
--
-- 【为什么证据项大量允许 NULL】
-- 现阶段有三样证据确实取不到（见下方各列注释），而**编造一个值比留空更危险**：
-- 留空能被读者看见并追问，编造的值会被当成事实写进论文方法学章节。
-- 因此本表的契约是：**取不到就写 NULL 并记入 evidence_note**，绝不填默认值。
-- 完整性由 evidence_ok / missing_evidence 两列显式表达，不靠 NULL 个数去猜。
-- ================================================================

CREATE TABLE IF NOT EXISTS zing_ccr_db_prod.research_dataset_manifest (
    id                BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键；重建会生成新 dataset_code 与新行，本列只用于内部关联',

    -- ---------- 与数据集的一对一对应 ----------
    dataset_code      VARCHAR(64)   NOT NULL COMMENT '数据集编码，与 research_dataset.dataset_code 一一对应',
    table_name        VARCHAR(128)  NOT NULL COMMENT '物化宽表名（含时间戳）；重建生成新表新 code，旧行不动',

    -- ---------- ① 队列口径（可复现的「框住了谁」） ----------
    -- 原始 filter_json 原样保存，不从 research_dataset 反查：
    -- 那张表的 cohort_filter 列随后续改动而变化，manifest 必须自证
    cohort_filter     TEXT COMMENT '原始 filter_json 原样保存；不反查 research_dataset，manifest 须自证',
    -- 编译后的 WHERE 子句文本（只含列名与 ? 占位符，不含任何值）。
    -- 存它是因为「同一个 filter_json 在两版代码里可能编译成不同 SQL」——
    -- 若代码改过，filter_json 相同但结果不同，只有 SQL 文本能暴露这一点
    cohort_where_sql  TEXT COMMENT '编译后 WHERE 文本（只含列名与占位符）；同 filter_json 在不同代码版本可能编译成不同 SQL',
    -- 绑定参数的 JSON 数组。与上列配合才完整：光有 WHERE 没有值，
    -- 「≥2」到底是 2 还是 20 无从得知
    cohort_params     TEXT COMMENT '绑定参数 JSON 数组；与 WHERE 文本配合才完整',
    -- 分母口径：构建时的基线总数（未加条件前的停留数）。
    -- 排除率 = 1 - row_count / base_row_count，写论文的流程图要用
    base_row_count    BIGINT COMMENT '构建时的基线停留总数（未加条件前）；纳排流程图的分母',

    -- ---------- ② 数据水位（可复现的「同一批数据」） ----------
    -- 训练/推理时点。**仅当前数据装载按批次推进时可用**；
    -- 若 watermark 表为空（现状），本列写 NULL 并在 missing_evidence 记明
    source_watermark  VARCHAR(512) COMMENT '源数据抽取水位；watermark 表为空时写 NULL 并记入 missing_evidence',
    -- 逐指标装载来源：key=batch@装载时刻，多批用逗号、指标间用分号
    -- （如 sofa=full-20261101@2026-11-01 23:10:05;fluid=fluid-dm-probe-20261108@2026-11-08 21:31:59）。
    -- 【口径】只统计实际参与本次构建的行（stay_id IN 宽表），不是全库成功批次清单。
    -- 旧口径是全库 DISTINCT load_batch，在各表分批装载时会把 vintage 说反：
    -- 实测有一批数据的三张派生表来自某个在 job_etl_task 里没有 success 记录的批次，
    -- 旧口径于是列了六个无关批次、漏掉真正的那一个。
    -- 各指标批次不一致 ⇒ 该数据集跨快照，复现时须声明。
    load_batches      VARCHAR(512) COMMENT '逐指标装载来源（key=batch@装载时刻），分号分隔指标、逗号分隔多批；各指标批次不一致即说明跨快照',

    -- ---------- ③ 算法版本（可复现的「同一版算出来的」） ----------
    -- 形如 sofa_1996:first_24h_worst:icu_admission;apache2_1985:...
    -- 三件套（算法/窗口/基线）缺一不可：只记算法版本时，
    -- 「SOFA 用的是入科 24h 最差还是每日最差」仍然无法回答，而那直接改变结论
    algorithm_versions VARCHAR(1000) COMMENT '算法三件套（算法:窗口:基线），如 sofa_1996:first_24h_worst:icu_admission；缺一项则口径不可复现',

    -- ---------- ④ 代码与字典版本 ----------
    -- 应用版本号，取自 jar 的 Implementation-Version（pom 的 version）
    app_version       VARCHAR(64) COMMENT '应用版本号，取自 jar 的 Implementation-Version',
    -- 源码提交（git commit）。构建时从 jar 内的 build-info 读取；
    -- 未注入时写 NULL，不猜也不写 "unknown"——后者会被当成真的版本号
    git_commit        VARCHAR(64) COMMENT '源码提交；未注入时写 NULL，不猜也不写 unknown（会被当成真版本号）',
    -- 字典版本：dim_item 的指纹（行数 + 最大 update_time + 内容哈希）。
    -- 字典补项会让同一批 ID 的语义变化（如总胆红素后来才进白名单），
    -- 因此必须能比对「两次构建用的是不是同一版字典」
    dictionary_version VARCHAR(128) COMMENT '字典指纹（行数+最大更新时间+内容哈希）；字典补项会改变同一批 ID 的语义',

    -- ---------- ⑤ 数据指纹 ----------
    -- 宽表内容哈希：按 stay_id_key 升序，对每行全部列做规范化串接后取 SHA-256。
    -- 用途不是「校验完整性」，而是「证明两次构建产出的是同一份数据」——
    -- 行数相同但内容不同（如 SOFA 重算后 6 分变 7 分）时，只有哈希能发现
    content_hash      VARCHAR(64) COMMENT '宽表内容 SHA-256（按 stay_id_key 升序全列串接）；证明两次构建是同一份数据',
    -- 参与哈希的列清单，逗号分隔。哈希算法若改（如换了列序），
    -- 旧哈希与新哈希不可比，必须能从列清单看出原因
    hash_columns      VARCHAR(1000) COMMENT '参与哈希的列清单，逗号分隔；换列序后新旧哈希不可比，须能看出原因',
    hash_algorithm    VARCHAR(32) COMMENT '哈希算法标识（如 SHA-256）',

    -- ---------- ⑥ 环境（影响数字的解释） ----------
    -- 构建时区。跨时区会导致 DATE 边界差一天，而「入 ICU 日期」是纳排条件之一
    build_timezone    VARCHAR(32) COMMENT '构建时区；跨时区会让 DATE 边界差一天，而入 ICU 日期是纳排条件',
    build_time        TIMESTAMP     NULL COMMENT '构建时间',
    build_by          VARCHAR(64) COMMENT '构建发起人',

    -- ---------- 完整性声明 ----------
    -- 'complete' / 'partial'。**partial 不等于失败**：
    -- 数据集本身可用，只是证据链有缺口。允许发布，但必须在导出与论文里声明
    evidence_status   VARCHAR(16)   DEFAULT 'partial' NOT NULL COMMENT '证据状态 complete/partial；partial 不等于失败，但须在导出与论文中声明',
    -- 缺失的证据项清单，逗号分隔，如 source_watermark,giti_commit。
    -- 与 evidence_status 重复看似冗余，实际必要：
    -- 状态位只能回答「有没有缺口」，这一列才回答「缺哪几项、能不能补」
    missing_evidence  VARCHAR(512) COMMENT '缺失的证据项清单，逗号分隔；状态位只答有没有缺口，本列才答缺哪几项',
    -- 给数据使用者看的说明。导出 XLSX 时随「说明」sheet 一并给出
    evidence_note     VARCHAR(1000) COMMENT '给数据使用者看的证据说明；导出时随「数据说明」sheet 一并给出',

    tenant_id         VARCHAR(32) COMMENT '租户标识',
    del_flag          CHAR(1)       DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by            VARCHAR(32) COMMENT '删除人',
    del_time          TIMESTAMP     NULL COMMENT '删除时间',
    create_by         VARCHAR(32) COMMENT '创建人',
    create_time       TIMESTAMP     NULL COMMENT '创建时间',
    update_by         VARCHAR(32) COMMENT '更新人',
    update_time       TIMESTAMP     NULL COMMENT '更新时间',
    sort_no           INT COMMENT '排序号',
    status            VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    -- 一个数据集只能有一份 manifest。重建生成新 code，故不会冲突
    CONSTRAINT uq_research_ds_manifest_code UNIQUE (dataset_code),
    KEY idx_research_ds_manifest_hash (content_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据集快照 manifest（源水位/算法版本/代码版本/内容哈希，不可变）';
