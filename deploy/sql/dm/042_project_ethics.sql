-- 042：课题补伦理与方案合规字段。
-- 与 mysql/042_project_ethics.sql 逐列一致，仅注释写法不同
-- （DM8 不支持 MySQL 的列内联 COMMENT，须用 COMMENT ON 独立语句）。
--
-- 【为什么是加列而不是新建一张伦理表】
-- 伦理状态是课题的**当前属性**：课题列表要按它筛选、课题详情要按它展示。
-- 放进新表会让「按伦理状态筛课题」变成 JOIN 或子查询，而 research_project
-- 已有 idx_research_project_stage (stage, project_status) 这样的复合索引可复用；
-- 新表则要额外维护关联，且 ProjectService.list 是一条平铺 SELECT，
-- 改成 JOIN 会让「课题列表」这个最基础的接口依赖第二张表是否存在。
-- 修订记录与之相反——它是流水，必须另起一张表（见 043）。
--
-- 【为什么列定义必须写全 NOT NULL / DEFAULT】
-- 本脚本服务于**已装库**（见 037 的说明：建表语句只对新库生效，编号脚本管已装）。
-- 已装库里 research_project 有真实课题行，ADD COLUMN 时若不给默认值，
-- 存量行会落 NULL，而 ethic_status 是要参与等值筛选的：
-- `WHERE ethic_status = 'not_submitted'` 筛不出 NULL 行（SQL 里 NULL 不等值匹配），
-- 于是「未提交」这批课题在筛选结果里凭空消失，而列表页总数没变——
-- 这类「筛掉了但没人发现」的失效比报错更难查。
--
-- 【ethic_status 为什么 NOT NULL DEFAULT 'not_submitted'，而 snapshot_batch 保持可空】
-- 032 对 snapshot_batch 的处理（保留 NULL 并要求读取侧明说「当时未记录」）是对的，
-- 因为那里的 NULL 承载真实历史信息：迁移前确实没记批号。
-- 伦理状态不同：迁移前没记是「不知道」，而**「不知道」不是一种伦理状态**。
-- 课题总归处于某个状态，给它一个明确取值比留 NULL 好——尤其是要筛选。
--
-- 【迁移推断：ethic_no 非空 → approved（产品裁决 Q5）】
-- 这条 UPDATE 是**推断，不是事实**。存量课题里 ethic_no 非空的那些，
-- 我们只能从「填了批件号」推出「已获批准」，而这两者严格来说不等价：
-- 可能有人填了申请号、或填了别人的号、或填了又撤回。
-- 故本脚本只做保守推断并把不确定处留给人工核对——
-- 课题列表会对「推断为 approved 但缺 ethic_approve_date」的记录显示警示
-- （见 projects.html），而不是自动降级成 not_submitted：
-- 自动降级会把「已批准」这个历史事实抹掉，而它可能确实成立。
--
-- 【consent_waiver 为什么独立成一列，而不是并进 ethic_status】
-- 两者正交：approved 且 required、approved 且 waived、exempt 且 waived 都是合法组合。
-- 合成一个枚举要列 8×4=32 种组合，而其中大部分没有独立含义，
-- 且「已批准且免知情同意」这种最常见的组合会变成一个冗长取值。
-- 与 CohortFilter.MatchMode 被三处共用的纪律同源：正交的语义就分两列。
--
-- 【哪些列可空、为什么】
-- 批件日期 / 有效期 / 方案版本 / 伦理负责人 / 数据使用范围 全部可空：
-- 它们只在特定状态下才有意义（未提交时没有批件日期），空 = 「尚未发生」，
-- 而不是「发生了但没记」。这与 ethic_status 的默认取值不同——
-- 状态必须有值，细节可以没有。

ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN ethic_status VARCHAR(24) DEFAULT 'not_submitted' NOT NULL;

ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN ethic_approve_date DATE NULL;

ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN ethic_expire_date DATE NULL;

ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN consent_waiver VARCHAR(24) DEFAULT 'unknown' NOT NULL;

ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN protocol_version VARCHAR(32) NULL;

ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN ethic_pi VARCHAR(64) NULL;

ALTER TABLE zing_ccr_db_prod.research_project
    ADD COLUMN data_use_scope VARCHAR(500) NULL;

-- 【索引：按伦理状态筛课题】
-- 列表页要按 ethic_status 筛选（研究者明确要求「后续无法审计或筛选」）。
-- 单独建索引而不是并进 idx_research_project_stage：
-- 那个索引服务于「按阶段+状态看进度」，与伦理筛选是两种查询，
-- 合成一个三列索引会让「只按阶段筛」也付出额外的索引宽度。
-- 院内课题量是百级，本索引的收益主要在「筛出未提交课题」这类合规盘点上。
CREATE INDEX idx_research_project_ethic
    ON zing_ccr_db_prod.research_project (ethic_status);

-- 【迁移：推断 ethic_no 非空者为 approved】
-- 重复执行本脚本时本条是幂等的：已置 approved 的行不会变，
-- 而后续被人工改成 rejected/withdrawn 的行**会被这条 UPDATE 改回 approved**——
-- 这是本脚本唯一的重跑风险，故限定 `ethic_status = 'not_submitted'`
-- 这样一个显式的「仍是初始推断值」条件：只有从未被人工触碰过的行才重新推断，
-- 人工修正过的行（无论改成什么）都不再被覆盖。
--
-- 【为什么保留 NOT NULL 条件而不是无条件覆盖】
-- 042 是增量脚本，install.sh 会重跑（DbInit 幂等）。无条件 UPDATE 会让
-- 「人工已修正为 rejected 的课题」在每次重装时被悄悄改回 approved，
-- 而这正是本项目最忌讳的「重跑改写历史」。
-- 【为什么只判 `IS NOT NULL` 而不加 TRIM / `<> ''`】
-- 本项目在 SQL 侧刻意不做字符串归一：FactDiagnosisMapper.emptyToNull 的注释
-- 写明「下游不止一个消费者，每处各加一次 NULLIF(TRIM(...)) 迟早会漂」，
-- 故归一统一放在 Java 写入侧。TRIM 在本仓库的 SQL 脚本里零先例，
-- 而它又是一个方言敏感点（DM8 的 TRIM 语义与 MySQL 的空白字符集不完全一致）——
-- 在一条**迁移语句**里引入一个未经现场验证的函数，风险远大于收益。
-- 至于「ethic_no 存的是纯空格」这种脏数据：由 Java 侧 trim 后再存，
-- 存量若有此类行，迁移后会落在 not_submitted 并在列表页显示，
-- 由人工核对修正——那是如实记录，而不是静默推断成「已批准」。
UPDATE zing_ccr_db_prod.research_project
   SET ethic_status = 'approved'
 WHERE del_flag = '0'
   AND ethic_no IS NOT NULL
   AND ethic_status = 'not_submitted';

-- ====================================================================
-- 列注释（DM8 不支持列内联 COMMENT，须独立成句）
-- DbInit 对 COMMENT ON COLUMN 有幂等处理：目标列不存在时跳过
-- （DbInit.ensureCommentColumn），故本段可安全重跑。
-- ====================================================================

COMMENT ON COLUMN zing_ccr_db_prod.research_project.ethic_status
    IS '伦理状态：not_submitted 未提交 / pre_analysis 探索性预分析 / pending 待审 / approved 已批准 / rejected 已驳回 / withdrawn 已撤回 / exempt 豁免 / waived 免知情同意；取值由 Java 侧枚举校验，本列不落 CHECK 约束';

COMMENT ON COLUMN zing_ccr_db_prod.research_project.ethic_approve_date
    IS '伦理批件日期（批准日）；NULL 表示尚未获批或未登记——approved 但本列为空时列表页显示警示';

COMMENT ON COLUMN zing_ccr_db_prod.research_project.ethic_expire_date
    IS '伦理批件有效期至；NULL 表示批件未注明有效期或尚未获批，不等于「长期有效」';

COMMENT ON COLUMN zing_ccr_db_prod.research_project.consent_waiver
    IS '知情同意状态：unknown 未记录 / required 需知情同意 / waived 免知情同意 / exempt 豁免；与 ethic_status 正交，故独立成列';

COMMENT ON COLUMN zing_ccr_db_prod.research_project.protocol_version
    IS '当前方案版本号（如 v1.0）；只存当前值，历次修订见 research_project_ethic_revision——只记当前版本不记修订，得到的是一个无法解释的版本号';

COMMENT ON COLUMN zing_ccr_db_prod.research_project.ethic_pi
    IS '伦理负责人姓名；与课题负责人 owner_name 是两个人——伦理申报的联系人常不是课题 PI';

COMMENT ON COLUMN zing_ccr_db_prod.research_project.data_use_scope
    IS '数据使用范围（如「仅限本院回顾性分析，不得外发」）；外发数据时伦理办必查';
