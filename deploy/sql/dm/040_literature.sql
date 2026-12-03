-- DM8：文献库（040） —— 与 mysql/040_literature.sql 逐列同构
-- 差异：自增写法、无 ENGINE/CHARSET、注释独立成句、索引独立 CREATE。
-- 设计理由与幂等说明见 MySQL 版文件头（DM8 不支持 CREATE TABLE IF NOT EXISTS）。
--
-- 【VARCHAR 长度 ×3】DM 侧 VARCHAR(n) 在 LENGTH_IN_CHAR=0 下按字节计，而中文
-- UTF-8 占 3 字节，故一律按 MySQL 侧字符数的 3 倍声明（依据
-- docs/事实层与DQ列契约.md §62，做法同 dm/038_variable_def.sql 文件头）。
-- 两版列宽看起来不同，实际字符容量相同，**不是不一致**，改动时须成对改。
--
--   只对「可能装中文」的列 ×3：title / title_norm / journal_name /
--   first_author / authors_text / keywords / volume / issue / pages。
--   lit_code / doi / pmid / language / source_name 是纯 ASCII 标识符，
--   按 3 倍放大只会白占空间（4000 字节的 DOI 列没有意义），故保持原值。
--   ⚠️ 这一条是**有意的例外**，不是漏改：判断依据是「这一列会不会装汉字」。

CREATE TABLE zing_ccr_db_prod.research_literature (
    id                  BIGINT IDENTITY(1,1) NOT NULL,
    lit_code            VARCHAR(160)   NOT NULL,
    title               VARCHAR(1536)  NOT NULL,
    abstract_text       CLOB,
    journal_name        VARCHAR(768),
    pub_year            SMALLINT,
    pub_date            DATE,
    volume              VARCHAR(96),
    issue               VARCHAR(96),
    pages               VARCHAR(192),
    doi                 VARCHAR(160),
    pmid                VARCHAR(32),
    cited_by_count      INT DEFAULT 0 NOT NULL,
    author_count        INT DEFAULT 0 NOT NULL,
    institution_count   INT DEFAULT 0 NOT NULL,
    first_author        VARCHAR(384),
    authors_text        VARCHAR(3000),
    keywords            VARCHAR(1536),
    language            VARCHAR(24),
    source_name         VARCHAR(96),
    snapshot_date       DATE,
    click_count         INT DEFAULT 0 NOT NULL,
    search_text         VARCHAR(6000),
    import_batch        VARCHAR(192),
    tenant_id    VARCHAR(96),
    del_flag     CHAR(1) DEFAULT '0' NOT NULL,
    del_by       VARCHAR(96),
    del_time     TIMESTAMP NULL,
    create_by    VARCHAR(96),
    create_time  TIMESTAMP NULL,
    update_by    VARCHAR(96),
    update_time  TIMESTAMP NULL,
    sort_no      INT,
    status       VARCHAR(48),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_literature_code UNIQUE (lit_code)
);

CREATE INDEX idx_lit_cited   ON zing_ccr_db_prod.research_literature (cited_by_count);
CREATE INDEX idx_lit_pubdate ON zing_ccr_db_prod.research_literature (pub_date);
CREATE INDEX idx_lit_authors ON zing_ccr_db_prod.research_literature (author_count);
CREATE INDEX idx_lit_click   ON zing_ccr_db_prod.research_literature (click_count);
CREATE INDEX idx_lit_year    ON zing_ccr_db_prod.research_literature (pub_year);

COMMENT ON TABLE zing_ccr_db_prod.research_literature
    IS '文献库（离线导入的参考资产；引用数为快照值，须与 snapshot_date 同显）';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.id                IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.lit_code          IS '业务唯一键：DOI 规范化小写；无 DOI 时 pmid:<pmid>；再退 sha1(标题+年份)';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.title             IS '标题';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.abstract_text     IS '摘要，截断 2000 字；仅用于卡片预览，检索走 search_text';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.journal_name      IS '期刊名';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.pub_year          IS '出版年';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.pub_date          IS '出版日期；缺失时回填当年 01-01，仅影响同年内排序';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.volume            IS '卷';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.issue             IS '期';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.pages             IS '页码';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.doi               IS 'DOI，小写；精确检索命中列之一';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.pmid              IS 'PubMed ID；精确检索命中列之一';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.cited_by_count    IS '被引次数：导入时快照，不实时更新';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.author_count      IS '作者数：团队规模排序依据';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.institution_count IS '机构数：仅展示，不作排序依据（去重不可靠）';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.first_author      IS '第一作者';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.authors_text      IS '作者展示串（前 10 位 + et al），完整列表不入库';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.keywords          IS '关键词，分号分隔';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.language          IS '语种：eng / chi / ...';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.source_name       IS '来源通道：epmc / openalex / pubmed / manual';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.snapshot_date     IS '引用数快照日期：页面必须与引用数同显，防止被当成实时值';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.click_count       IS '站内点击量：本平台自产，非外部热度';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.search_text       IS '检索文本：各字段截断后小写拼接（见文件头「检索文本怎么拼」）；模糊检索只扫这一列';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.import_batch      IS '导入批次号，如 20261203-01';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.tenant_id         IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.del_flag          IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.del_by            IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.del_time          IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.create_by         IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.create_time       IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.update_by         IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.update_time       IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.sort_no           IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_literature.status            IS '状态';
