-- DM8：研究包出包任务。
-- 与 mysql/022_research_pack_task.sql 逐列一致，仅自增写法、约束声明位置与注释写法不同。
--
-- 【这张表回答的问题：界面写着「已生成 18 / 24」时，那件事还在不在跑】
-- 出包是 40 秒左右的多步编排（取数 → 校验 → 24 件文件 → 落 ZIP → 写审计）。
-- 若任务只存内存，进程重启后用户看到的不是「任务丢了」，而是
-- 「已生成 18 / 24」停在那里，而且没有任何可重试的对象——它不在库里，
-- 连重试的目标都没有。本表把它落库后，历史任务列表跨重启成立，
-- 且启动时的僵尸清理有一个可操作的对象。
--
-- 【为什么重启后一律标 failed，而不「续跑」】
-- 包构建不可幂等续：已产出的 18 件在内存 Map 里，随进程消失；
-- 续跑必须重取全量数，等于重出。job_etl_task 那套租约续跑是为「夜间无人值守」，
-- 出包是用户在场的在线动作，重出一次 40 秒是最便宜的处置。
-- 故启动清理不看「心跳多久没更新」，只问「线程池是不是已经空了」——
-- 重启后一定是空的，任何残留的 queued/checking/building 都是死行。
--
-- 【为什么注释用 COMMENT ON 独立语句】
-- §4.1 方言对照实测：DM8 不支持 MySQL 的列内联 COMMENT 落库。
-- 行注释（-- 开头）只给人看，不进系统视图；DBA 用客户端看表结构时看到的是空白。
--
-- 【为什么本文件没有 CREATE TABLE IF NOT EXISTS】
-- DM8 不支持 CREATE TABLE IF NOT EXISTS（与 021 dm 版同一处理）。
-- 幂等的落点在工具侧：DbInit 执行前先查元数据，对象已存在则跳过并打印
-- 「[DB] 表已存在，跳过」。两套方言因此行为一致，而 SQL 保持各自方言的合法写法。

CREATE TABLE zing_ccr_db_prod.research_pack_task (
    id                BIGINT IDENTITY(1,1) NOT NULL,

    -- ① 出包对象：一次出包的输入快照
    dataset_code      VARCHAR(64)   NOT NULL,
    filter_json       TEXT,
    group_key         VARCHAR(64),

    -- ② 两个身份：pack_id 答「哪一份内容」，export_code 答「哪一次外发」
    pack_id           VARCHAR(32),
    export_code       VARCHAR(64)   NOT NULL,
    fingerprint       VARCHAR(64),

    -- ③ 外发审计：接收方与用途是必填
    recipient         VARCHAR(255)  NOT NULL,
    purpose           VARCHAR(1000) NOT NULL,
    pack_note         VARCHAR(1000),

    -- ④ 运行状态：界面唯一的真相来源
    run_status        VARCHAR(16)   DEFAULT 'queued' NOT NULL,
    done_count        INT           DEFAULT 0 NOT NULL,
    total_count       INT           DEFAULT 24 NOT NULL,
    file_count        INT           DEFAULT 0 NOT NULL,
    file_size         BIGINT        DEFAULT 0 NOT NULL,
    zip_path          VARCHAR(512),

    -- ⑤ 失联检测：心跳 + 原因
    heartbeat_time    TIMESTAMP     NULL,
    last_error        VARCHAR(2000),

    -- ⑥ 发起人：列表过滤与追责
    export_by         VARCHAR(64),
    export_ip         VARCHAR(128),

    tenant_id         VARCHAR(32),
    del_flag          CHAR(1)       DEFAULT '0' NOT NULL,
    del_by            VARCHAR(32),
    del_time          TIMESTAMP     NULL,
    create_by         VARCHAR(32),
    create_time       TIMESTAMP     NULL,
    update_by         VARCHAR(32),
    update_time       TIMESTAMP     NULL,
    sort_no           INT,
    status            VARCHAR(16),

    CONSTRAINT pk_research_pack_task PRIMARY KEY (id)
);

-- 三个索引各自对应一条真实查询，不建「以防万一」的索引：
--   dataset_code               → /app/datasets 行内结论、同一数据集的历史任务
--   export_code                → 与 research_export 按批次号关联取 pack_id / zip_path
--   (run_status, heartbeat_time)→ 僵尸清理与 stale 判定（先按状态筛，再看心跳）
CREATE INDEX idx_research_pack_ds
    ON zing_ccr_db_prod.research_pack_task (dataset_code);
CREATE INDEX idx_research_pack_export
    ON zing_ccr_db_prod.research_pack_task (export_code);
CREATE INDEX idx_research_pack_status
    ON zing_ccr_db_prod.research_pack_task (run_status, heartbeat_time);

COMMENT ON TABLE zing_ccr_db_prod.research_pack_task
    IS '研究包出包任务（状态机落库 + 心跳失联检测 + ZIP 路径）';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.id
    IS '自增主键；一次出包一行，重生成会新建一行而不是覆盖';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.dataset_code
    IS '数据集编码，存裸编码不带 pack: 前缀；任务表答「给哪个数据集出包」';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.filter_json
    IS '原始 filter_json 原样保存；checking 阶段据此还原同一套参数，不重拼请求';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.group_key
    IS '分组键（gender/ward/plannedAdmission/kdigo/deceased），与表1取值域一致';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.pack_id
    IS '可复现身份 pk+指纹前12位，只由文件内容决定；同一快照两次出包相同';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.export_code
    IS '审计批次号 PKyyyyMMddHHmmssSSSnnn；与 pack_id 含义不同，不可合并';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.fingerprint
    IS '计算指纹完整 SHA-256（不含产物字节）；判「数据变了」还是「功能坏了」的依据';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.recipient
    IS '数据接收方（必填，外发审计依据）';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.purpose
    IS '数据用途（必填，外发审计依据）';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.pack_note
    IS '用户备注；校验结论与口径回显另存 research_export.desensitize_note';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.run_status
    IS '运行状态 queued/checking/building/ready/failed；单向不回退';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.done_count
    IS '已产出文件数 0-24；与已确认产出的文件一一对应，不是估算';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.total_count
    IS '预期文件总数，固定 24；写初值而非运行时才算，列表页才能立即显示 0/24';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.file_count
    IS '成功包内实际文件数（应为 24）；失败包保留 0，不与预期总数混用';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.file_size
    IS 'ZIP 字节数；与导出审计同口径，0 视为未回填';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.zip_path
    IS 'ZIP 落盘路径；磁盘未命中走重生成而非报错，故路径失效不等于任务失效';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.heartbeat_time
    IS '最近一次心跳；超 60 秒未更新即判失联，界面显「生成中（已失联）」';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.last_error
    IS '失败原因摘要（不存栈）；「进程重启，任务中断」也写在这里';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.export_by
    IS '发起人账号；列表按本列过滤（研究者仅见自己，管理员可见全部）';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.export_ip
    IS '发起请求来源 IP；事后追责的定位依据';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.tenant_id
    IS '租户/院区标识；单院部署可为空';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.del_flag
    IS '软删除标记 0正常 1已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.del_by
    IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.del_time
    IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.create_by
    IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.create_time
    IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.update_by
    IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.update_time
    IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.sort_no
    IS '排序号（审计字段，本表不使用）';
COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.status
    IS '状态（审计字段，本表不使用，运行状态见 run_status）';
