-- DM8：增量抽取的表级水位线。
-- 与 mysql/019_etl_watermark.sql 逐列一致，仅自增写法、约束声明位置与注释写法不同。
-- 命名遵循《表与字段命名规范》：全小写、主键 id、时间字段 _time 结尾、审计字段全套。
--
-- 【为什么需要这张表，而不是复用 011 的 job_etl_checkpoint】
-- 011 的键是 (task_code, load_batch)：水位线被绑在批次上。
-- 而批次号由调度器按日期生成（yyyyMMdd），每天一个新批号，
-- 于是「换批号 = 水位线归零 = 从 0 重新扫全表」。
-- 这正是每天全量重搬一遍、数据翻倍膨胀的根因。
--
-- 本表的键是 (task_code, src_table)：水位线跟着【源表】走，不跟批次走。
-- 换批号不影响水位线，抽取从上次停下的位置继续。
--
-- 【为什么 watermark_type 单列存】
-- 各通道游标类型不同：观测/评分/出入量/用药用源表 id（BIGINT，递增）；
-- LIS 用 check_time（TIMESTAMP，因为源 id 是 32 位随机 UUID，无序）。
-- 两者都存 VARCHAR 无损表达，但**必须显式声明类型**：
-- 若同一 task_code 后来换了游标口径，读出来的字符串按旧类型解析会静默错位。
-- 类型不匹配时应当拒绝续跑而不是猜。
--
-- 【与 011 的分工】
--   011 (task_code, load_batch)  ：批次【内】的断点续跑（跑到一半中断）
--   019 (task_code, src_table)   ：批次【间】的增量起点（上次跑到哪）
-- 两层都必要且不重叠。
--
-- 【注释为什么用 COMMENT ON 独立语句而不是内联】
-- §4.1 方言对照实测：DM8 不支持 MySQL 的列内联 COMMENT 落库。
-- 只用 `--` 行注释则什么都不落库（information_schema 里查不到）。
-- 故本侧用 COMMENT ON TABLE / COLUMN 独立语句，与 MySQL 侧语义同构。
--
-- 授权提示：与 job_etl_task 同属运维层，研究者账号不应授予本表权限。
CREATE TABLE zing_ccr_db_prod.job_etl_watermark (
    id                 BIGINT IDENTITY(1,1) NOT NULL,
    task_code          VARCHAR(64)   NOT NULL,
    -- 源表名（不含库名）：同一任务可能读多张源表，各表水位线独立
    src_table          VARCHAR(128)  NOT NULL,
    -- 增量起点（不含）。语义由 watermark_type 决定，读取方必须按同一类型解析
    watermark          VARCHAR(64)   NOT NULL,
    -- 'id' | 'check_time'。类型不符时拒绝续跑，不做隐式转换
    watermark_type     VARCHAR(16)   NOT NULL,
    -- 累计已处理行数，仅用于运维观察，不参与增量边界判断
    loaded_count       BIGINT        DEFAULT 0 NOT NULL,
    update_time        TIMESTAMP,
    tenant_id          VARCHAR(32),
    del_flag           CHAR(1)       DEFAULT '0' NOT NULL,
    del_by             VARCHAR(32),
    del_time           TIMESTAMP,
    create_by          VARCHAR(32),
    create_time        TIMESTAMP,
    update_by          VARCHAR(32),
    sort_no            INT,
    status             VARCHAR(16),
    CONSTRAINT pk_job_etl_watermark PRIMARY KEY (id),
    -- 同一任务同一源表只有一条水位线
    CONSTRAINT uq_job_etl_watermark_key UNIQUE (task_code, src_table)
);

COMMENT ON TABLE zing_ccr_db_prod.job_etl_watermark IS '增量抽取的表级水位线（跨批次，不绑 load_batch）';

COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.id IS '自增主键，仅用于行标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.task_code IS '抽取任务编码，对应 job_etl_task.task_code';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.src_table IS '源表名（不含库名）；同一任务读多张源表时各表水位线独立';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.watermark IS '增量起点（不含该值）；语义由 watermark_type 决定';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.watermark_type IS '游标类型 id / check_time；与记录不符时拒绝续跑，不做隐式转换';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.loaded_count IS '累计已处理行数，仅运维观察，不参与边界判断';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.update_time IS '记录更新时间（本条水位线最近一次推进的时间）';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.tenant_id IS '租户/院区标识；单院部署可为空';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.del_flag IS '软删除标记 0正常 1已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.del_by IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.del_time IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.create_by IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.create_time IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.update_by IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.sort_no IS '排序号（审计字段，本表不使用）';
COMMENT ON COLUMN zing_ccr_db_prod.job_etl_watermark.status IS '状态（审计字段，本表不使用）';
