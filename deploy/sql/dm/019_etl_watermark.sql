-- DM8：增量抽取的表级水位线。
-- 与 mysql/019_etl_watermark.sql 逐列一致，仅自增写法与约束声明位置不同。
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
