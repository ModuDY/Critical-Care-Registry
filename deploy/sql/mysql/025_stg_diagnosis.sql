-- ============================================================================
-- 025 STG：患者诊断记录（源 patient_info_diagnosis）
-- ============================================================================
-- 与 dm/025_stg_diagnosis.sql 逐列一致；列裁剪理由见本文件，DM 侧不重复。
--
-- 【为什么现在才建这张表】
-- 源表在库，但 007~024 从未镜像它，于是队列检索里 diagnosis 一直是硬编码 null。
-- 页面显示「—」，注释写「事实层无来源」——医生看到的是「这个人没有诊断」，
-- 而真相是「我们没搬」。这两种情况在屏幕上长得一模一样，后果完全不同：
-- 前者会被当成临床事实写进论文的基线表。
--
-- 【源表 23 列，只保留 16 列】
-- 搬进来的都是「能回答问题」的列：
--   diag_name / diag_code       → 看诊断、按诊断反查病人
--   diag_type_name              → 判主要诊断（见下）
--   diag_type_code              → 编码体系（ICD-10 还是院内码）
--   diag_time                   → 与住院时间窗比对，判断这条诊断属不属于这次住院
--   in_hospital_no              → 与院方对账
--   src_patient_id              → 建档停留（patient_info.id），是定位住院的唯一可靠入口
-- 不搬的：
--   del_by / create_by / update_by  操作人，无分析价值且含人员标识
--   tenant_id                        多租户，本院单租户
--   create_time / update_time        行维护时间，不是临床时间；误当成诊断时间会全线错位
--
-- 【三个实测坑，写在这里避免后人重踩】
-- 1. **diag_level 全是 NULL**（69,974 行无一例外）。列注释写着
--    「01主要诊断、02次要诊断」，但源系统从未写入过。按它判主要诊断会得到
--    0 条主要诊断。唯一可用的是 diag_type_name='主要诊断'（4,613 条，6.6%）。
-- 2. **一个 patient_info.id 下堆的是该患者历次住院的诊断档案**。69,974 条诊断
--    只对应 1,969 个不同的 patient_info.id，平均 35 条/停留。所以「按停留 id 关联」
--    只是把范围收敛到了「这个病人」，不是「这次住院」——必须再用住院时间窗
--    （dim_encounter.admit_time ~ discharge_time）筛一次。取哪个窗见 026 文件头：
--    用**住院窗**（剩 29.3%），不能用 ICU 停留窗（剩 9.3%，且丢掉出院诊断）。
--    STG 层不做这个裁剪——STG 的职责是如实镜像源表，过滤属于事实层的语义判断。
-- 3. **年份断层**。源系统 2025 年才上线诊断：2020–2023 全为 0 例，2024 仅 13 例，
--    2025 覆盖 39%，2026 覆盖 91.8%。任何按诊断做的队列在研究设计上必须写清
--    时间窗，否则「筛不到病人」会被误读成「没有这类病人」。
--
-- 【src_status 与 src_sort_no 为什么改名】
-- 源表自带 status(1正常/0不启用) 与 sort_no，而本平台的 stg 表统一有同名审计列
-- （由 STG 层自己填）。同名不同义，混用会让「诊断已停用」被当成「行已停用」。
-- 故源侧两列加 src_ 前缀，平台两列保持原名。
-- ============================================================================

CREATE TABLE zing_ccr_db_prod.stg_diagnosis (
    id                BIGINT AUTO_INCREMENT NOT NULL COMMENT '代理主键',
    src_record_id     VARCHAR(96)   NOT NULL COMMENT '源 patient_info_diagnosis.id',
    in_hospital_no    VARCHAR(96)            COMMENT '住院号；A 院为病案号，跨住院不变，不能单独定位一次住院',
    src_patient_id    VARCHAR(96)            COMMENT '源 patient_id = patient_info.id = 一次 ICU 停留；诊断挂回住院的唯一可靠入口',
    diag_name         VARCHAR(150)           COMMENT '诊断名称',
    diag_code         VARCHAR(60)            COMMENT '诊断编码，兼容院内码与 ICD-10',
    diag_kind_code    VARCHAR(30)            COMMENT '诊断方式代码：1-西医 / 2-中医',
    diag_kind_name    VARCHAR(30)            COMMENT '诊断方式名称',
    diag_type_code    VARCHAR(150)           COMMENT '诊断类别代码',
    diag_type_name    VARCHAR(150)           COMMENT '诊断类别名称；判主要诊断的唯一依据',
    diag_level        VARCHAR(30)            COMMENT '源注释 01主要/02次要，实测 69,974 行全为 NULL，不可用',
    diag_time         TIMESTAMP     NULL     COMMENT '诊断时间；事实层按住院窗过滤的依据',
    is_auto           TINYINT                COMMENT '是否自动导入：1 自动 / 0 手工',
    diag_type         TINYINT                COMMENT '诊断类型：1 补充 / 2 修正；修正诊断与旧诊断共存不覆盖',
    src_status        VARCHAR(16)            COMMENT '源 status(1正常/0不启用)：与平台审计列 status 同名不同义，故加 src_ 前缀',
    src_sort_no       INT                    COMMENT '源 sort_no；同批多诊断时的源侧展示顺序',
    src_del_flag      CHAR(1)       DEFAULT '0' COMMENT '源 del_flag：0 正常 / 1 已删除',
    src_del_time      TIMESTAMP     NULL     COMMENT '源删除时间',
    load_batch        VARCHAR(96)   NOT NULL COMMENT '装载批次，按批清理与重做的依据',
    create_time       TIMESTAMP     NULL     COMMENT '本平台落库时间',
    tenant_id         VARCHAR(32)            COMMENT '租户标识，源侧字段',
    del_flag          CHAR(1)       DEFAULT '0' COMMENT '逻辑删除标记',
    del_by            VARCHAR(32)            COMMENT '删除人',
    del_time          TIMESTAMP     NULL     COMMENT '删除时间',
    create_by         VARCHAR(32)            COMMENT '创建人',
    update_by         VARCHAR(32)            COMMENT '更新人',
    update_time       TIMESTAMP     NULL     COMMENT '更新时间',
    sort_no           INT                    COMMENT '平台排序号',
    status            VARCHAR(16)            COMMENT '平台行状态',
    PRIMARY KEY (id),
    UNIQUE KEY uq_stg_diagnosis_src (src_record_id, load_batch),
    -- 装载器按它把诊断挂回停留，必须走索引（69,974 行全表扫不算贵，
    -- 但真正贵的是将来按停留批量回查时的重复扫描）
    KEY idx_stg_diagnosis_patient (src_patient_id),
    KEY idx_stg_diagnosis_inhosp (in_hospital_no),
    KEY idx_stg_diagnosis_time (diag_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='STG：患者诊断记录（源 patient_info_diagnosis，23 列中保留 16 列）';
