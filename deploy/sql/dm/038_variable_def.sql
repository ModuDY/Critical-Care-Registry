-- DM8：变量字典可配置（038） —— 与 mysql/038_variable_def.sql 逐列同构
-- 差异：自增写法、无 ENGINE/CHARSET、注释独立成句、索引独立 CREATE。
-- 设计理由与幂等说明见 MySQL 版文件头（DM8 不支持 CREATE TABLE IF NOT EXISTS）。
--
-- 【VARCHAR 长度 ×3】DM 侧 VARCHAR(n) 在 LENGTH_IN_CHAR=0 下按字节计，而中文
-- UTF-8 占 3 字节，故一律按 MySQL 侧字符数的 3 倍声明（依据
-- docs/事实层与DQ列契约.md §62，做法同 dm/004_p1_dims.sql 文件头）。
-- 两版列宽看起来不同，实际字符容量相同，**不是不一致**，改动时须成对改。
-- 例：display_name 在 MySQL 是 VARCHAR(128)（128 个汉字），这里 384（字节）。

CREATE TABLE zing_ccr_db_prod.research_variable_def (
    id             BIGINT IDENTITY(1,1) NOT NULL,
    var_code       VARCHAR(192)  NOT NULL,
    display_name   VARCHAR(384) NOT NULL,
    module         VARCHAR(96)  NOT NULL,
    fact_table     VARCHAR(192),
    value_column   VARCHAR(192),
    unit           VARCHAR(96),
    group_name     VARCHAR(192),
    io_type        VARCHAR(24),
    enabled        CHAR(1)      DEFAULT '1' NOT NULL,
    sort_no        INT,
    remark         VARCHAR(1500),
    tenant_id      VARCHAR(96),
    del_flag       CHAR(1)      DEFAULT '0' NOT NULL,
    del_by         VARCHAR(96),
    del_time       TIMESTAMP    NULL,
    create_by      VARCHAR(96),
    create_time    TIMESTAMP    NULL,
    update_by      VARCHAR(96),
    update_time    TIMESTAMP    NULL,
    status         VARCHAR(48),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_variable_def_mc UNIQUE (module, var_code)
);

CREATE INDEX idx_research_variable_def_state
    ON zing_ccr_db_prod.research_variable_def (enabled, module, sort_no);

COMMENT ON TABLE zing_ccr_db_prod.research_variable_def
    IS '变量字典覆盖层（只覆盖 dim_item 已有变量的显示属性；不新增变量）';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.id           IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.var_code     IS '变量编码，对应 dim_item.item_code；与 module 联合唯一';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.display_name IS '显示名：覆盖 dim_item.item_name，供研究者阅读';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.module       IS '来源模块：只允许 VariableCatalog 白名单内的值（observe/lab/abs/io/drug）';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.fact_table   IS '事实表名：留空=按模块默认；不得自行编造，写入时按白名单校验';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.value_column IS '取值列名：留空=按模块默认 item_value；事实表里统一叫 item_value，别的列名一律拒绝';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.unit         IS '单位：覆盖 dim_item.item_unit；同一指标出现两种单位时在这里定稿';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.group_name   IS '展示分组，如「感染指标」「肝肾功」；留空则归入模块默认组';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.io_type      IS '仅 io 模块使用：i 入量 / o 出量；其它模块留空';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.enabled      IS '是否启用：1 进变量清单 / 0 从清单隐藏（不删数据，随时可恢复）';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.sort_no      IS '排序号：小的在前；留空按编码排序。分组内排序也用它';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.remark       IS '备注：为什么改这个名字/单位，如「源库单位 ×10^9/L，统一折成 10^9/L」';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.tenant_id    IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.del_flag     IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.del_by       IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.del_time     IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.create_by    IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.create_time  IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.update_by    IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.update_time  IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_variable_def.status       IS '状态';
