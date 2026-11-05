-- MariaDB/MySQL：增量抽取的表级水位线。
-- 与 dm/019_etl_watermark.sql 逐列一致，仅自增写法、表选项与注释写法不同。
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
-- 若同一 task_code 后来换了游标口径，读出来的字符串按旧类型解析会静默错位
-- （比如把时间戳当数字用）。类型不匹配时应当拒绝续跑而不是猜。
--
-- 【与 011 的分工】
--   011 (task_code, load_batch)  ：批次【内】的断点续跑（跑到一半中断）
--   019 (task_code, src_table)   ：批次【间】的增量起点（上次跑到哪）
-- 两层都必要且不重叠：011 管「这一次没跑完」，019 管「上一次跑到哪」。
--
-- 【注释为什么用内联 COMMENT 而不是 -- 行注释】
-- `--` 只是给人读的文本，不落库；`information_schema.COLUMNS.COLUMN_COMMENT`
-- 只有内联 COMMENT 才会填充。DM 不支持内联 COMMENT 落库（见 §4.1 方言对照），
-- 故 DM 侧改写为 COMMENT ON COLUMN 独立语句，两侧语义同构。

CREATE TABLE zing_ccr_db_prod.job_etl_watermark (
    id                 BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键，仅用于行标识',
    task_code          VARCHAR(64)   NOT NULL COMMENT '抽取任务编码，对应 job_etl_task.task_code',
    -- 源表名（不含库名）：同一任务可能读多张源表，各表水位线独立
    src_table          VARCHAR(128)  NOT NULL COMMENT '源表名（不含库名）；同一任务读多张源表时各表水位线独立',
    -- 增量起点（不含）。语义由 watermark_type 决定，读取方必须按同一类型解析
    watermark          VARCHAR(64)   NOT NULL COMMENT '增量起点（不含该值）；语义由 watermark_type 决定',
    -- 'id' | 'check_time'。类型不符时拒绝续跑，不做隐式转换
    watermark_type     VARCHAR(16)   NOT NULL COMMENT '游标类型 id / check_time；与记录不符时拒绝续跑，不做隐式转换',
    -- 累计已处理行数，仅用于运维观察，不参与增量边界判断
    loaded_count       BIGINT        DEFAULT 0 NOT NULL COMMENT '累计已处理行数，仅运维观察，不参与边界判断',
    update_time        TIMESTAMP     NULL COMMENT '记录更新时间（本条水位线最近一次推进的时间）',
    tenant_id          VARCHAR(32)   NULL COMMENT '租户/院区标识；单院部署可为空',
    del_flag           CHAR(1)       DEFAULT '0' NOT NULL COMMENT '软删除标记 0正常 1已删除',
    del_by             VARCHAR(32)   NULL COMMENT '删除人',
    del_time           TIMESTAMP     NULL COMMENT '删除时间',
    create_by          VARCHAR(32)   NULL COMMENT '创建人',
    create_time        TIMESTAMP     NULL COMMENT '创建时间',
    update_by          VARCHAR(32)   NULL COMMENT '更新人',
    sort_no            INT           NULL COMMENT '排序号（审计字段，本表不使用）',
    status             VARCHAR(16)   NULL COMMENT '状态（审计字段，本表不使用）',
    PRIMARY KEY (id),
    -- 同一任务同一源表只有一条水位线
    CONSTRAINT uq_job_etl_watermark_key UNIQUE (task_code, src_table)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='增量抽取的表级水位线（跨批次，不绑 load_batch）';
