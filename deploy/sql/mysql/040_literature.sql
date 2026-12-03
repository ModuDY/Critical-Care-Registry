-- MariaDB/MySQL：文献库（040） —— research_literature
--
-- 【这张表要解决的问题】
--   甲方要「文献检索 + 四维排序（点击量 / 最新 / 引用次数 / 团队规模）」。
--   本平台是内网部署，系统本身不能出网（tests/e2e/e2e-test.js 已把
--   「内网部署不允许任何外部资源」钉成断言），所以文献不可能实时检索
--   外部库，只能在能出网的办公机上抓成 CSV，拷进来由管理员导入。
--   本表就是那份离线数据的落地处。
--
-- 【为什么是「导入」而不是「逐条录入」】
--   现有运营内容（job_home_content）是表单逐条录入，因为一季也就几条。
--   文献不是这个量级：逐条录 500 条 = 500 次提交，录入的人不会做第二次，
--   于是三个月后库里还是那 30 条，而没有任何东西提示「这不是全集」。
--   页面照常检索、照常出结果，读者会把「库里没有」当成「这片领域没人写过」——
--   这个静默的不完整，比「检索功能不存在」代价更高。
--
-- 【为什么引用次数要配一个 snapshot_date】
--   引用次数站内无法产生，只能来自外部文献库的抓取值。它从导入那一刻起就
--   开始过时，且永远不可能在本平台上自动更新（内网出不去）。
--   只存一个 cited_by_count 而不存「截到哪天」，三个月后一定有人拿它当
--   实时数据质问，而系统里没有任何东西能自证它是快照。
--   故两列必须成对出现，页面渲染时也必须成对显示。
--
-- 【为什么机构数只展示、不排序】
--   机构名去重不可靠：「XX医院重症医学科」「XX医院ICU」「XX医院重症监护室」
--   是同一科室的三种写法，European PMC 里会原样返回三条。
--   author_count 是确定值（作者列表长度），institution_count 是估计值。
--   拿估计值做排序键，排出来的名次经不起追问，故只展示。
--
-- 【为什么模糊检索只扫 search_text 一列，而不是标题/摘要/作者各来一次 LIKE】
--   三个理由，每个都会单独构成否决：
--   ① 方言风险：摘要列是 TEXT/CLOB。MySQL 可以 LOWER(CLOB)，DM8 上
--      LOWER() 对 CLOB 的支持不确定 —— 一旦不支持，B 院检索直接抛异常，
--      而 A 院测试全绿。这种「只有另一个院会挂」的写法在本项目是明令禁止的。
--      只对 VARCHAR 列做比较，两种库都稳。
--   ② 参数个数：五个字段 × N 个词元 = 5N 个绑定参数，而「每个词元都必须命中
--      任一列」还要写成 (a LIKE ? OR b LIKE ? OR ...) 的笛卡尔式。SQL 会随着
--      用户输入变长，参数上限（MySQL 65535 / DM8 更紧）成了可用性隐患。
--      合成一列后，参数个数恒等于词元数。
--   ③ 语义更准：跨字段的命中（标题里一个词、摘要里另一个词）本来就该算命中，
--      分列写法要额外写 OR 组才能表达，而合并列天然满足。
--   代价是这一列占空间（摘要 2000 字 → 约 6 KB/行，722 行约 4 MB），
--   并且是小写化的副本 —— 原文字段仍完整保留，展示与精确匹配都用原文。
--   空间换「方言安全 + 参数稳定」，这个交换在几千行的量级上毫无疑问是值得的。
--
-- 【检索文本怎么拼（截断预算，改列宽前先读这段）】
--   search_text 必须是**有界 VARCHAR**，不能用 TEXT/CLOB。原因还是方言：
--   DM8 上对 CLOB 做 LIKE 的支持不确定，而 VARCHAR 一定可以。
--   MySQL 侧 VARCHAR(2000) 按字符计；DM8 侧 VARCHAR(6000) 按字节计
--   （2000 汉字 × 3 字节），两者容量相同。
--
--   拼接预算（字符数，合计不超过 1900，留 100 余量）：
--     标题        400      （绝大多数标题 < 300，400 已覆盖）
--     摘要        900      （取前 900 字：检索靠的是摘要开头给出的术语密度，
--                            后 1100 字多是讨论与局限，几乎没有新术语）
--     作者串      300
--     关键词      200
--     期刊名      100
--   ⚠️ 摘要在这里只留 900 字，而 {@code abstract_text} 存 2000 字 ——
--     两个数字不同是**有意的**：展示要完整，检索要能装进 VARCHAR。
--     若把 search_text 按 2000 字全文拼，总量会到 3000+ 字符，
--     DM8 侧要 VARCHAR(9000) 才够，而 DM8 VARCHAR 上限是 8188 字节 —— 直接建不出来。
--     也就是说「全文进检索列」在 DM8 上物理不可行，这不是取舍问题。
--
-- 【为什么 lit_code 拼进 search_text】
--   用户常用 PMID/DOI 直接搜，而 DOI 里有斜杠与点，按标点切词会被切碎。
--   把 lit_code 一并拼进去，搜「26903338」或「s00134-021-06506-y」都能命中。
--
-- 【唯一键为什么是 lit_code 而不是 doi】
--   ① DOI 可能缺失（中文文献、部分会议摘要），而唯一键不能为 NULL；
--   ② 同一篇文献从不同通道抓两次，DOI 大小写、带不带 https://doi.org/ 前缀
--      都可能不同。若直接拿 doi 做唯一键，同一篇会进库两遍，而两份记录的
--      引用数还不一样 —— 检索结果里出现两个条目，读者无从判断哪个准。
--   故 lit_code 由抓取脚本预先规范化：DOI 去前缀转小写；无 DOI 用 pmid:<id>；
--   再退 sha1(标题+年份)。这样「同一篇从哪来都只有一个 code」，
--   upsert 才真的能去重。
--
-- 【幂等说明】
--   本脚本不含 IF NOT EXISTS，理由同 038：MySQL 5.7 不支持
--   CREATE TABLE IF NOT EXISTS 以外的对象级幂等写法，写了就与 DM8 分叉。
--   幂等由 DbInit 保证（逐对象先查存在性再执行）。
--   用 DbRun 手工重跑本脚本会报「对象已存在」，这是预期行为。
--
-- 【本脚本为什么没有 ALTER 段】
--   040 只新建一张表，不改动任何既有表。没有新列自然没有 ALTER ——
--   为凑格式写一条空操作 ALTER 反而会在 DM8 上报「列已存在」。

CREATE TABLE zing_ccr_db_prod.research_literature (
    id                  BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    lit_code            VARCHAR(160)  NOT NULL COMMENT '业务唯一键：DOI 规范化小写；无 DOI 时 pmid:<pmid>；再退 sha1(标题+年份)',
    title               VARCHAR(512)  NOT NULL COMMENT '标题',
    abstract_text       TEXT          COMMENT '摘要，截断 2000 字；仅用于卡片预览，检索走 search_text',
    journal_name        VARCHAR(256)  COMMENT '期刊名',
    pub_year            SMALLINT      COMMENT '出版年',
    pub_date            DATE          COMMENT '出版日期；缺失时回填当年 01-01，仅影响同年内排序',
    volume              VARCHAR(32)   COMMENT '卷',
    issue               VARCHAR(32)   COMMENT '期',
    pages               VARCHAR(64)   COMMENT '页码',
    doi                 VARCHAR(160)  COMMENT 'DOI，小写；精确检索命中列之一',
    pmid                VARCHAR(32)   COMMENT 'PubMed ID；精确检索命中列之一',
    cited_by_count      INT DEFAULT 0 NOT NULL COMMENT '被引次数：导入时快照，不实时更新',
    author_count        INT DEFAULT 0 NOT NULL COMMENT '作者数：团队规模排序依据',
    institution_count   INT DEFAULT 0 NOT NULL COMMENT '机构数：仅展示，不作排序依据（去重不可靠）',
    first_author        VARCHAR(128)  COMMENT '第一作者',
    authors_text        VARCHAR(1000) COMMENT '作者展示串（前 10 位 + et al），完整列表不入库',
    keywords            VARCHAR(512)  COMMENT '关键词，分号分隔',
    language            VARCHAR(8)    COMMENT '语种：eng / chi / ...',
    source_name         VARCHAR(32)   COMMENT '来源通道：epmc / openalex / pubmed / manual',
    snapshot_date       DATE          COMMENT '引用数快照日期：页面必须与引用数同显，防止被当成实时值',
    click_count         INT DEFAULT 0 NOT NULL COMMENT '站内点击量：本平台自产，非外部热度',
    search_text         VARCHAR(2000) COMMENT '检索文本：各字段截断后小写拼接（见文件头「检索文本怎么拼」）；模糊检索只扫这一列',
    import_batch        VARCHAR(64)   COMMENT '导入批次号，如 20261203-01',
    -- 以下审计 10 件套（规范 §3.1，check-naming 强校验）
    tenant_id    VARCHAR(32)  COMMENT '租户标识',
    del_flag     CHAR(1) DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by       VARCHAR(32)  COMMENT '删除人',
    del_time     TIMESTAMP    NULL COMMENT '删除时间',
    create_by    VARCHAR(32)  COMMENT '创建人',
    create_time  TIMESTAMP    NULL COMMENT '创建时间',
    update_by    VARCHAR(32)  COMMENT '更新人',
    update_time  TIMESTAMP    NULL COMMENT '更新时间',
    sort_no      INT          COMMENT '排序号',
    status       VARCHAR(16)  COMMENT '状态',
    PRIMARY KEY (id),
    -- 唯一键落在 lit_code 上：导入走 upsert，靠它判「这篇是不是已经在库里」。
    -- 约束名带表名而不是只叫 uq_lit_code，避免与将来别的表撞名
    -- （MySQL 的约束名在库内唯一）。
    CONSTRAINT uq_research_literature_code UNIQUE (lit_code),
    -- 以下四个索引一一对应四个排序键。少一个，那个排序就会在几千行上做
    -- filesort —— 量小时看不出来，量到 5 万就会变成「点一下排序转两秒」。
    KEY idx_lit_cited (cited_by_count),
    KEY idx_lit_pubdate (pub_date),
    KEY idx_lit_authors (author_count),
    KEY idx_lit_click (click_count),
    -- pub_year 单独建：按年筛选/分桶用它，而 pub_date 缺失时回填 01-01，
    -- 按年范围查如果走 pub_date 会多一层函数包裹，索引用不上。
    KEY idx_lit_year (pub_year)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='文献库（离线导入的参考资产；引用数为快照值，须与 snapshot_date 同显）';
