-- DM8：标签三类对象（035） —— 与 mysql/035_tags.sql 逐列同构
-- 差异只在：自增写法、无 ENGINE/CHARSET、注释独立成句、索引独立 CREATE。
-- 表结构、唯一键、索引列序必须与 MySQL 版完全一致（对照 §2.6 差异清单）。
--
-- 【VARCHAR 长度 ×3】DM 侧 VARCHAR(n) 在 LENGTH_IN_CHAR=0 下按字节计，而中文
-- UTF-8 占 3 字节，故一律按 MySQL 侧字符数的 3 倍声明（依据
-- docs/事实层与DQ列契约.md §62，做法同 dm/004_p1_dims.sql 文件头）。
-- 两版列宽看起来不同，实际字符容量相同，**不是不一致**，改动时须成对改。

CREATE TABLE zing_ccr_db_prod.research_tag_bind (
    id          BIGINT IDENTITY(1,1) NOT NULL,
    obj_type    VARCHAR(48) NOT NULL,
    obj_code    VARCHAR(192) NOT NULL,
    tag_code    VARCHAR(192) NOT NULL,
    tenant_id   VARCHAR(96),
    del_flag    CHAR(1)     DEFAULT '0' NOT NULL,
    del_by      VARCHAR(96),
    del_time    TIMESTAMP   NULL,
    create_by   VARCHAR(96),
    create_time TIMESTAMP   NULL,
    update_by   VARCHAR(96),
    update_time TIMESTAMP   NULL,
    sort_no     INT,
    status      VARCHAR(48),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_tag_bind UNIQUE (obj_type, obj_code, tag_code)
);

CREATE INDEX idx_research_tag_bind_tag ON zing_ccr_db_prod.research_tag_bind (tag_code, obj_type);
CREATE INDEX idx_research_tag_bind_obj ON zing_ccr_db_prod.research_tag_bind (obj_type, obj_code);

COMMENT ON TABLE zing_ccr_db_prod.research_tag_bind
    IS '标签与三类对象（主题/课题/数据集）的绑定；一张表统一计数，obj_type 三值封闭';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.id          IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.obj_type    IS '对象类型：TOPIC 主题 / PROJECT 课题 / DATASET 数据集；三值封闭，写入前在应用层校验';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.obj_code    IS '对象编码：obj_type=TOPIC 时为 topic_code，PROJECT 时为 project_code，DATASET 时为 dataset_code';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.tag_code    IS '标签编码，引用 research_topic_tag.tag_code；三类对象共用同一份字典';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.tenant_id   IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.del_flag    IS '删除标志：0 未删除，1 已解除；解除后再打同一标签是恢复本行，不插新行';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.del_by      IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.del_time    IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.create_by   IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.update_by   IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.update_time IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.sort_no     IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_tag_bind.status      IS '状态';

CREATE TABLE zing_ccr_db_prod.research_topic_dataset (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    topic_code    VARCHAR(192) NOT NULL,
    dataset_code  VARCHAR(192) NOT NULL,
    relation_type VARCHAR(48) DEFAULT 'CORE',
    tenant_id     VARCHAR(96),
    del_flag      CHAR(1)     DEFAULT '0' NOT NULL,
    del_by        VARCHAR(96),
    del_time      TIMESTAMP   NULL,
    create_by     VARCHAR(96),
    create_time   TIMESTAMP   NULL,
    update_by     VARCHAR(96),
    update_time   TIMESTAMP   NULL,
    sort_no       INT,
    status        VARCHAR(48),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_dataset UNIQUE (topic_code, dataset_code)
);

CREATE INDEX idx_research_topic_dataset_ds ON zing_ccr_db_prod.research_topic_dataset (dataset_code);

COMMENT ON TABLE zing_ccr_db_prod.research_topic_dataset
    IS '主题↔数据集关联（与 research_topic_project 同构）；主题详情据此列出数据集';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.id            IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.topic_code    IS '主题编码，引用 research_topic.topic_code';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.dataset_code  IS '数据集编码，引用 research_dataset.dataset_code；不建外键——数据集可软删后重建';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.relation_type IS '关系类型：CORE 主要数据 / RELATED 相关 / REFERENCE 仅引用；三值封闭';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.tenant_id     IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.del_flag      IS '删除标志：0 未删除，1 已解除';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.del_by        IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.del_time      IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.create_by     IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.create_time   IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.update_by     IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.update_time   IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.sort_no       IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_topic_dataset.status        IS '状态';

-- 老数据迁移（可重复执行）：已软删的行一起搬，理由见 MySQL 版注释
INSERT INTO zing_ccr_db_prod.research_tag_bind
    (obj_type, obj_code, tag_code, tenant_id, del_flag, del_by, del_time,
     create_by, create_time, update_by, update_time, sort_no, status)
SELECT 'TOPIC', r.topic_code, r.tag_code, r.tenant_id, r.del_flag, r.del_by, r.del_time,
       r.create_by, r.create_time, r.update_by, r.update_time, r.sort_no, r.status
  FROM zing_ccr_db_prod.research_topic_tag_rel r
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_tag_bind b
                    WHERE b.obj_type = 'TOPIC'
                      AND b.obj_code = r.topic_code
                      AND b.tag_code = r.tag_code);
