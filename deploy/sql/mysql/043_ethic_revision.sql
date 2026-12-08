-- 043：课题伦理与方案修订记录（追加式）。
-- 与 dm/043_ethic_revision.sql 逐列一致，仅自增写法与表选项不同。
--
-- 【为什么修订记录必须是追加式，而不是覆盖式】
-- 研究者原话是「方案版本、修订记录」——修订记录本身就是要审计的对象。
-- 覆盖式只存当前版本时，「方案从 v1 改到 v3，中间 v2 是什么」永远无法回答，
-- 而伦理申报与论文方法学恰好要回答这个。
--
-- 【为什么不用 research_project_step 的模式】
-- 029 的 research_project_step 是**覆盖式**的：一步一行，重复确认走 UPDATE，
-- 唯一键 (project_code, step_key)。它的注释写得很清楚——「这里记的是当前是否成立，
-- 不是流水账；需要流水账的是 job_audit_log」。
-- 伦理修订不是「当前是否成立」，它是一条不可改写的时间线：
-- 撤销不是把这一行删掉，而是记录「这条修订被撤销了」。
-- 故本表唯一键用 (project_code, revision_no)，且 del_flag 不参与唯一键——
-- 撤销后再加修订必须拿到新的 revision_no，而不是把旧行恢复。
-- 若 del_flag 参与唯一键，撤销后重开同一序号会撞键；
-- 若允许它恢复本行，则「改过两版」与「改过一版」在库里长得一样。
--
-- 【为什么不建外键】
-- 与 029 同一条理由：课题可能先被软删（del_flag='1'）而修订记录要留痕，
-- 硬外键会让「删课题」连带删掉修订历史，与「历史课题要留痕」相悖。
--
-- 【revision_no 为什么由应用层生成而不是自增】
-- 自增 id 是全表唯一序号，不能表达「这是该课题的第几次修订」。
-- 而 STROBE 流程图与伦理申报表要写的是「第 2 版方案」这种课题内的相对序号。
-- 应用层在同一事务里 `SELECT MAX(revision_no)+1` 并靠唯一键兜住并发冲突：
-- 撞键时 INSERT 失败，应用层重试取新号——比用数据库序列更可控，
-- 且两方言无需各配一套序列语法。

CREATE TABLE zing_ccr_db_prod.research_project_ethic_revision (
    id                BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    project_code      VARCHAR(64)  NOT NULL COMMENT '课题编码，对应 research_project.project_code；不建外键——课题软删后修订记录仍须留痕',
    revision_no       INT          NOT NULL COMMENT '该课题的第几次修订，从 1 起连续递增；应用层生成，靠 uq_research_project_ethic_rev 兜住并发冲突',
    revision_type     VARCHAR(24)  NOT NULL COMMENT '修订类型：protocol 方案修订 / ethic 伦理变更 / both 两者同时；不是枚举约束——取值由 Java 侧校验',
    protocol_version  VARCHAR(32)  NULL COMMENT '本次修订后的方案版本号快照；NULL 表示本次未涉及方案版本',
    ethic_status      VARCHAR(24)  NULL COMMENT '本次修订后的伦理状态快照；NULL 表示本次未涉及伦理状态——存快照而非外键，课题当前值后续还会变',
    ethic_no          VARCHAR(128) NULL COMMENT '本次修订后的伦理批件号快照；NULL 表示本次未涉及批件号',
    change_note       VARCHAR(1000) NOT NULL COMMENT '改了什么、为什么改；必填——空白的修订记录等于没有记录，三个月后无人能解释这次改动',
    effective_date    DATE         NULL COMMENT '本次修订的生效日期；NULL 表示未指定或即时生效，与 create_time 的区别是「业务生效」不等于「录入时刻」',
    del_flag          CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未撤销，1 已撤销；撤销不改写内容，只标记该条修订不再有效',
    del_by            VARCHAR(32)  NULL COMMENT '撤销人登录名',
    del_time          TIMESTAMP    NULL COMMENT '撤销时间',
    tenant_id         VARCHAR(32)  NULL COMMENT '租户标识',
    create_by         VARCHAR(32)  NULL COMMENT '创建人登录名：回答「谁在什么时候记了这条修订」',
    create_time       TIMESTAMP    NULL COMMENT '创建时间',
    update_by         VARCHAR(32)  NULL COMMENT '更新人',
    update_time       TIMESTAMP    NULL COMMENT '更新时间',
    sort_no           INT          NULL COMMENT '排序号',
    status            VARCHAR(16)  NULL COMMENT '状态',
    PRIMARY KEY (id),
    -- 【唯一键不含 del_flag，且是刻意的】
    -- 撤销一条修订后要再加修订，必须拿新的 revision_no。
    -- 若唯一键含 del_flag，撤销后重开同一序号会撞键；
    -- 若允许恢复本行，则「改过两版」与「改过一版」在库里长得一样。
    CONSTRAINT uq_research_project_ethic_rev UNIQUE (project_code, revision_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='课题伦理与方案修订记录（追加式流水，一行一次修订，不覆盖）';

-- 【索引：按课题取修订列表】
-- 详情页要按 project_code 取该课题的全部修订并按 revision_no 倒序展示。
-- 唯一键 (project_code, revision_no) 已经以 project_code 为前缀，
-- 故本查询能直接走唯一键索引，不需要额外的单列索引——
-- 再建一个 (project_code) 单列索引是冗余的，只会拖慢写入。
-- 这里建的是 (project_code, create_time)：服务「按录入时间看最近改动」，
-- 与按 revision_no 排序是两种查看方式（修订序号与录入顺序在并发下可能不一致）。
CREATE INDEX idx_ethic_rev_project_time
    ON zing_ccr_db_prod.research_project_ethic_revision (project_code, create_time);
