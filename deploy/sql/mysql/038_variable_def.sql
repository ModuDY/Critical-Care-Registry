-- MariaDB/MySQL：变量字典可配置（038） —— research_variable_def
--
-- 【这张表要解决的问题】
--   变量字典（dim_item）是抽取层同步过来的：item_name / item_unit 直接取自
--   源库字段名，读起来是「PLT」「BIL-T」「CRRT_FLOW_RATE」这种给工程师看的串。
--   研究者在课题里挑变量时，看到的是同一份串，于是每次都要靠猜。
--   更麻烦的是「单位」：源库有的项单位写成 "×10^9/L"、有的写 "10^9/L"、
--   有的干脆空着 —— 直接进 Table 1 会让同一列出现两种单位。
--   这些都不是抽取能修的（源库就那样），只能靠一层「人工定稿的显示字典」。
--
-- 【为什么是覆盖层（overlay），不是第二份字典】
--   本表只覆盖 dim_item 已有变量的「显示属性」（显示名 / 单位 / 分组 / 排序 /
--   是否启用），不新增变量。理由：
--     ① 变量能不能统计覆盖率，取决于它有没有 item_id 与对应事实表。
--        凭空加一行只有编码的配置，页面上会出现一个点开就报错的变量。
--     ② 一旦允许本表新增变量，dim_item 与本表就变成两套并行真相，
--        「谁多谁少」要靠人工比对 —— 这正是本项目一直在消灭的形态。
--   配置了 dim_item 里不存在的编码时，管理页会标「dim_item 无此编码」，
--   不进变量清单 —— 宁可让人去核对编码，也不造一条查不到数据的行。
--
-- 【为什么 fact_table / value_column 只能填白名单里的值】
--   这两个字段决定「覆盖率去查哪张表、取哪一列」。若允许自由填写，
--   运维填一个不存在的表名，得到的是运行期 SQL 报错或（更糟）一张空表上的
--   「覆盖 0 / 6623」——后者看起来像「这个变量一条数据都没有」，
--   而真相是表名拼错了。故写入时按 VariableCatalog 的模块→事实表映射校验，
--   不在白名单内一律拒绝，并回传可选值。
--
-- 【幂等说明】
--   本脚本不含 IF NOT EXISTS：MySQL 5.7 不支持 ADD COLUMN IF NOT EXISTS，
--   DM8 不支持 CREATE TABLE IF NOT EXISTS，写了就两端分叉。
--   幂等由 DbInit 保证（逐对象先查存在性再执行，见 023 文件头与
--   DbInitIdempotentTest）。用 DbRun 手工重跑本脚本会报「对象已存在」，
--   这是预期行为，不是缺陷。
--
-- 【本脚本为什么没有 ALTER 段】
--   038 只新建一张表，不改动任何既有表：变量字典的覆盖层是「只读既有表 +
--   自己一张新表」，既有表的列一个都不用动。没有新列自然没有 ALTER ——
--   为凑格式写一条空操作 ALTER 反而会在 DM8 上报「列已存在」。

CREATE TABLE zing_ccr_db_prod.research_variable_def (
    id             BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    var_code       VARCHAR(64)  NOT NULL COMMENT '变量编码，对应 dim_item.item_code；与 module 联合唯一',
    display_name   VARCHAR(128) NOT NULL COMMENT '显示名：覆盖 dim_item.item_name，供研究者阅读',
    module         VARCHAR(32)  NOT NULL COMMENT '来源模块：只允许 VariableCatalog 白名单内的值（observe/lab/abs/io/drug）',
    fact_table     VARCHAR(64)  COMMENT '事实表名：留空=按模块默认；不得自行编造，写入时按白名单校验',
    value_column   VARCHAR(64)  COMMENT '取值列名：留空=按模块默认 item_value；事实表里统一叫 item_value，别的列名一律拒绝',
    unit           VARCHAR(32)  COMMENT '单位：覆盖 dim_item.item_unit；同一指标出现两种单位时在这里定稿',
    group_name     VARCHAR(64)  COMMENT '展示分组，如「感染指标」「肝肾功」；留空则归入模块默认组',
    io_type        VARCHAR(8)   COMMENT '仅 io 模块使用：i 入量 / o 出量；其它模块留空',
    enabled        CHAR(1)      DEFAULT '1' NOT NULL COMMENT '是否启用：1 进变量清单 / 0 从清单隐藏（不删数据，随时可恢复）',
    sort_no        INT          COMMENT '排序号：小的在前；留空按编码排序。分组内排序也用它',
    remark         VARCHAR(500) COMMENT '备注：为什么改这个名字/单位，如「源库单位 ×10^9/L，统一折成 10^9/L」',
    tenant_id      VARCHAR(32)  COMMENT '租户标识',
    del_flag       CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by         VARCHAR(32)  COMMENT '删除人',
    del_time       TIMESTAMP    NULL COMMENT '删除时间',
    create_by      VARCHAR(32)  COMMENT '创建人',
    create_time    TIMESTAMP    NULL COMMENT '创建时间',
    update_by      VARCHAR(32)  COMMENT '更新人',
    update_time    TIMESTAMP    NULL COMMENT '更新时间',
    status         VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    -- 唯一键取 (module, var_code) 而不是 var_code 单列：
    -- dim_item 的唯一约束就是 (source_module, item_code)，同一个编码在
    -- 两个模块里并存是合法的（源库两套字典各有一个 "1"）。按单列唯一
    -- 会让第二条永远存不进去，而错误信息只会说「重复」。
    CONSTRAINT uq_research_variable_def_mc UNIQUE (module, var_code),
    -- 清单侧每次按 (enabled, module) 取全集，排序靠 sort_no，故索引带上三列
    KEY idx_research_variable_def_state (enabled, module, sort_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='变量字典覆盖层（只覆盖 dim_item 已有变量的显示属性；不新增变量）';
