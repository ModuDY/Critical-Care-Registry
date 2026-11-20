-- ================================================================
-- 022 研究包出包任务（MySQL / MariaDB）
-- 与 dm/022_research_pack_task.sql 逐列一致，仅自增写法、索引内联与表选项不同。
--
-- 【这张表回答的问题：界面写着「已生成 18 / 24」时，那件事还在不在跑】
-- 出包是 40 秒左右的多步编排（取数 → 校验 → 24 件文件 → 落 ZIP → 写审计）。
-- 若任务只存内存，进程重启后用户看到的不是「任务丢了」，而是
-- 「已生成 18 / 24」停在那里，而且没有任何可重试的对象——它不在库里，
-- 连重试的目标都没有。库是既有基础设施，零新增运维面；
-- 附带收益是 /app/pack 的历史任务列表跨重启成立。
--
-- 【为什么重启后一律标 failed，而不「续跑」】
-- 包构建不可幂等续：已产出的 18 件在内存 Map 里，随进程消失；
-- 续跑必须重取全量数，等于重出。job_etl_task 那套租约续跑是为
-- 「夜间无人值守」，而出包是用户在场的在线动作，重出一次 40 秒是最便宜的处置。
-- 因此启动时的清理不看「心跳多久没更新」，只问「线程池是不是已经空了」——
-- 重启后一定是空的，任何残留的 queued/checking/building 都是死行。
--
-- 【为什么一个任务一行、状态只存库】
-- 包构建有 24 个可观测步骤，但它只有一次「外发」。
-- 拆成 24 行会让「一次外发」退化成 24 次，且 file_size 只有一个真实值。
-- 故进度用 done_count / total_count 两列表达，而不是多行。
--
-- 【为什么 ZIP 落盘、库里只存路径】
-- 下载时重生成会让等待从 8 秒变 40 秒，且这 40 秒里数据可能被重算——
-- 用户点「下载」拿到的是另一个指纹的包，比文件丢失更糟。
-- 磁盘上那份 ZIP 是「这一刻算出来的那一份」的物证；zip_path 指向它。
-- 文件名带 taskId 而不是只带 pack_id：pack_id 由内容派生（同一快照两次出包相同），
-- 只按 pack_id 命名会让第二个任务的 PACK-LOG.txt 覆盖第一个，
-- 而两条审计行都指向同一路径——审计与文件错位。
--
-- 【为什么表在 research_ 前缀下，而不是 job_】
-- job_ 的既有语义是「平台运维控制、不含研究资产」（job_etl_task / job_etl_watermark）；
-- 包任务与数据集、导出审计同生命周期、同可见面，放 job_ 会让这条心智失效。
-- ================================================================

CREATE TABLE IF NOT EXISTS zing_ccr_db_prod.research_pack_task (
    id                BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键；一次出包一行，重生成会新建一行而不是覆盖',

    -- ---------- ① 出包对象：一次出包的输入快照 ----------
    -- 数据集编码。与 research_export.dataset_code = "pack:<ds>" 不同，
    -- 这里存裸编码（DS-...）：任务表答「给哪个数据集出包」，审计表答「哪次外发」。
    dataset_code      VARCHAR(64)   NOT NULL COMMENT '数据集编码；本列存裸编码，不带 pack: 前缀',
    -- 原始 filter_json 原样保存。checking 阶段的重跑必须用同一套参数，
    -- 而重跑只从库里的四列（dataset_code / filter_json / extra_figures_json / group_key）还原输入，
    -- 不从 HTTP 请求重拼——否则「重跑一次」可能跑成另一套条件，两次结论不同而无人发现。
    filter_json       TEXT COMMENT '原始 filter_json 原样保存；checking 阶段据此还原同一套参数，不重拼请求',
    -- 附加图规格原文，与 filter_json 同纪律：入库后不再向页面要。
    -- NULL/空串是升级前的老任务行，重放时归一成空列表，仍走 24 件路径、逐字节不变；
    -- 格式损坏时重放明确拒绝，不静默少几件图。
    extra_figures_json TEXT COMMENT '自助可视化附加图规格 JSON 数组（key/module/code/chartType/filterSummary/fileBase）；NULL/空为老任务，走 24 件路径',
    group_key         VARCHAR(64) COMMENT '分组键（gender/ward/plannedAdmission/kdigo/deceased），与 Table1Service 取值域一致',

    -- ---------- ② 两个身份：pack_id 答「哪一份内容」，export_code 答「哪一次外发」 ----------
    -- pack_id = "pk" + pack_fingerprint 前 12 位，只由文件内容决定，不是时间函数。
    pack_id           VARCHAR(32) COMMENT '可复现身份：pk + pack_fingerprint 前 12 位；同一快照两次出包相同',
    -- 导出批次号 PK + yyyyMMddHHmmssSSS + 3 位序号，沿用既有编码器。
    -- 与 pack_id 分开是刻意的：合成一个值，每次外发都变成新身份，
    -- 「两次出包 22 件相同」就永远无法用 pack_id 表述。
    export_code       VARCHAR(64)   NOT NULL COMMENT '审计批次号 PKyyyyMMddHHmmssSSSnnn；与 pack_id 含义不同，不可合并',
    -- compute_fingerprint 的完整 64 位（前 16 位进包内 22 件，完整值进 INDEX.md 与任务响应）。
    -- 存库是为了让「先比指纹、再比文件哈希」的两步判据有据可查：
    -- 指纹不同 = 数据变了属预期；指纹相同而哈希不同 = 功能缺陷。
    fingerprint       VARCHAR(64) COMMENT 'compute_fingerprint 完整 SHA-256（不含产物字节）；判「数据变了」还是「功能坏了」的依据',

    -- ---------- ③ 外发审计：接收方与用途是必填 ----------
    -- 与 research_export 同纪律：允许留空等于让审计退化成事后无法回答「给了谁」
    recipient         VARCHAR(255)  NOT NULL COMMENT '数据接收方（必填，外发审计依据）',
    purpose           VARCHAR(1000) NOT NULL COMMENT '数据用途（必填，外发审计依据）',
    pack_note         VARCHAR(1000) COMMENT '用户备注；与 research_export.desensitize_note 不同，后者装载校验结论与口径回显',

    -- ---------- ④ 运行状态：界面唯一的真相来源 ----------
    -- 状态机：queued → checking → building → ready | failed，单向，不回退。
    -- 回退会让「任务失败后又被谁改回成功」这类问题无法从状态看出；
    -- 重出必须新建一行（新 export_code），而不是把旧行改回 queued。
    run_status        VARCHAR(16)   DEFAULT 'queued' NOT NULL COMMENT '运行状态 queued/checking/building/ready/failed；单向不回退',
    -- 进度按文件粒度递增（24 件）。只在内存 Map 增长时 +1，磁盘全程零字节，
    -- 故 done_count 与「已确认产出的文件数」严格一一对应，不是估算。
    done_count        INT           DEFAULT 0 NOT NULL COMMENT '已产出的文件数（0–24）；与已确认产出的文件一一对应',
    -- 预期文件总数（24）。**刻意不给 DEFAULT**：给了默认值就等于让「24」在 DDL
    -- 与 Java 常量处各有一个真相来源，而两处失效方式不同且都难查——改 Java 忘改
    -- DDL 会让界面显示 24 而实际产 22；改 DDL 忘改 Java 会让实际产 24 而校验按 22
    -- 判定「缺失 2 件」，长得像构建失败。删掉默认值后，带外 INSERT 漏传这一列会
    -- 立即撞非空约束，而不是悄悄写进一个可能已过期的 24。
    total_count       INT           NOT NULL COMMENT '预期文件总数，固定 24；由 PackTaskStore.create(spec, exportCode, totalFiles) 显式传入，DDL 无默认值',
    file_count        INT           DEFAULT 0 NOT NULL COMMENT '成功包内实际文件数（应为 24）；留列以便失败包保留 0 而不与 total_count 混用',
    file_size         BIGINT        DEFAULT 0 NOT NULL COMMENT 'ZIP 字节数；与 research_export.file_size 同口径，0 视为未回填',
    zip_path          VARCHAR(512) COMMENT 'ZIP 落盘路径 runtime/packs/<pack_id>_<taskId>.zip；磁盘未命中走重生成而非报错',

    -- ---------- ⑤ 失联检测：心跳 + 原因 ----------
    -- 心跳独立于状态：状态答「在哪一步」，心跳答「这一步还活着吗」。
    -- 只有心跳能让界面说出「生成中（已失联）」而不是让用户对着「生成中」干等。
    heartbeat_time    TIMESTAMP     NULL COMMENT '最近一次心跳；超 60 s 未更新即判 stale，界面显「生成中（已失联）」',
    -- 列宽 2000 与 PackTaskStore.LAST_ERROR_MAX 一致：超长会让 UPDATE 直接失败，
    -- 而失败的那条恰是「为什么要标 failed」，于是任务会永远卡在 building。
    last_error        VARCHAR(2000) COMMENT '失败原因摘要（不存栈）；「进程重启，任务中断」也写在这里',

    -- ---------- ⑥ 发起人：列表过滤与追责 ----------
    export_by         VARCHAR(64) COMMENT '发起人账号；列表按本列过滤（RESEARCHER 仅见自己，ADMIN 可见全部）',
    export_ip         VARCHAR(128) COMMENT '发起请求来源 IP；事后追责的定位依据',

    tenant_id         VARCHAR(32) COMMENT '租户标识',
    del_flag          CHAR(1)       DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by            VARCHAR(32) COMMENT '删除人',
    del_time          TIMESTAMP     NULL COMMENT '删除时间',
    create_by         VARCHAR(32) COMMENT '创建人',
    create_time       TIMESTAMP     NULL COMMENT '创建时间',
    update_by         VARCHAR(32) COMMENT '更新人',
    update_time       TIMESTAMP     NULL COMMENT '更新时间',
    sort_no           INT COMMENT '排序号（审计字段，本表不使用）',
    status            VARCHAR(16) COMMENT '状态（审计字段，本表不使用，运行状态见 run_status）',
    PRIMARY KEY (id),
    -- 三个索引各自对应一条真实查询，不建「以防万一」的索引：
    --   dataset_code   → /app/datasets 行内结论、同一数据集的历史任务
    --   export_code    → 与 research_export 按批次号关联取 pack_id / zip_path（列表页 join 侧）
    --   (run_status, heartbeat_time) → 僵尸清理与 stale 判定，两者都按状态筛后再看心跳
    KEY idx_research_pack_ds (dataset_code),
    KEY idx_research_pack_status (run_status, heartbeat_time),
    -- 【为什么必须有唯一约束，不能只靠编码器保证】
    -- export_code 是「一次外发」的唯一标识（PRD 定义），审计模型整个建立在这条上：
    -- 下载权限核对、research_export 按批次号关联、重新生成时区分是哪一次外发，
    -- 全都读它。而编码器是 yyyyMMddHHmmssSSS + 3 位序号 —— 毫秒级碰撞是概率问题，
    -- 不是「不会发生」。research_export（016）就有这条约束；022 漏了它，
    -- 配上 idByExportCode 用 MAX(id) 反查重号，重号会被静默掩盖成「能用」，
    -- 然后在 join 出重复行时才暴露。约束在库层，是这层唯一不会被人绕过的地方。
    --
    -- 列导出索引（原 idx_research_pack_export (export_code)）**已被本条取代并删除**：
    -- UNIQUE KEY 自带索引，同一列挂两个索引只是让每次 INSERT 多维护一份。
    UNIQUE KEY uq_research_pack_task_export (export_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='研究包出包任务（状态机落库 + 心跳失联检测 + ZIP 路径）';
