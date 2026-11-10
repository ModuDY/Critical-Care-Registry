-- DM8（达梦）：课题研究步骤的证据记录
-- 与 mysql/029_project_step.sql 逐列一致，仅自增写法与表选项不同。
-- DM8 用 IDENTITY(1,1) 自增；CLOB 承接长文本；不写 ENGINE / CHARSET；
-- 表与列的说明用 COMMENT ON（部分版本不支持内联 COMMENT）。
--
-- 【为什么两版必须同构】
-- 两版脚本一旦列名或类型不同，同一个 Java 实体在其中一侧就会静默丢字段。
-- 本表尤其不能不一致：它承载的是「这一步凭什么算完成」，
-- 一院能写、另一院写不进去，等于把某一家医院的进度证据整体丢掉，
-- 而这种丢失不会报错——只会表现为「那边的人从来不用点标记」。

CREATE TABLE zing_ccr_db_prod.research_project_step (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    project_code  VARCHAR(64)  NOT NULL,
    step_key      VARCHAR(16)  NOT NULL,
    evidence_json CLOB,
    note          VARCHAR(500),
    done_by       VARCHAR(64),
    done_time     TIMESTAMP    NULL,
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL,
    del_by        VARCHAR(32),
    del_time      TIMESTAMP    NULL,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP    NULL,
    update_by     VARCHAR(32),
    update_time   TIMESTAMP    NULL,
    PRIMARY KEY (id),
    CONSTRAINT uq_research_project_step UNIQUE (project_code, step_key)
);

COMMENT ON TABLE zing_ccr_db_prod.research_project_step IS '课题研究步骤的完成证据（一表一行一证据，不设权重与百分比）';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.project_code IS '课题编码，不加外键：课题软删后步骤证据仍须留痕';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.step_key IS 'pico/cohort/vars/table/pack，与前端 STEPS[].key 字面一致';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.evidence_json IS '页面当时的实测事实，非权威数据源，不得当作质量指标';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.note IS '人工说明：为什么现在可以认为这步成立';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.done_time IS '确认时间；查询以它为准，不用 create_time';

-- 字段注释（本批补齐）：DM8 里 -- 行注释不进 information_schema，
-- 现场查字段含义只认 COMMENT ON COLUMN。文案与 mysql 版逐字一致。
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.id IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.done_by IS '确认人登录名：回答「谁在什么时候说这一步成立」';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.del_flag IS '删除标志：0 未删除，1 已撤销；撤销后再确认是恢复本行，不插新行';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.del_by IS '删除人（撤销完成的人）';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_step.update_time IS '更新时间';

