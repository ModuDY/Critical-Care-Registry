-- MariaDB/MySQL：课题研究步骤的证据记录
-- 与 dm/029_project_step.sql 逐列一致，仅自增写法与表选项不同。
--
-- 【为什么需要这张表】
-- 课题工作台把「一个课题怎么做」拆成五步：立题 → 定队列 → 定变量 → 出表 → 出包。
-- 但此前只有两步有客观落点：立题写在 research_project.description，
-- 定队列写在 cohort_filter + cohort_size。其余三步的「已完成」只存在浏览器
-- localStorage 里——换台机器就没了，换个浏览器就没了，两个研究者看到的进度
-- 还不一样。那不是一个进度，只是三个各自为政的本地开关。
--
-- 【为什么不是给 research_project 加三列】
-- 加三列只能记「做没做」，记不下「凭什么算做了」。而这一步的全部意义就在证据：
-- 「定变量」这一步若只记一个勾，三个月后没人能回答「当时覆盖率是多少、
-- 分母是哪批人」——那正是本项目反复要挡的那种失效（结论留下来了，依据没了）。
-- 一表一行一证据，才能让每一步都带着它当时的实测事实。
--
-- 【evidence_json 的定位，不许夸大】
-- 它记的是「页面当时看到了什么」（如覆盖率的分母人数、Table 1 的总行数、
-- 研究包的 pack_id），由前端提交，**不是权威数据源**。
-- 它的用途是回答「这一步是在什么状态下被确认的」，不是替代对事实表的查询。
-- 任何报表都不得把它当成「已验证的质量指标」——那会把一段界面快照
-- 变成一份看起来有依据的质量声明。
--
-- 【不加序号、不加权重、不设完成百分比】
-- 表里刻意没有 sort_no，也没有 weight：
-- 五步的先后由代码里的 STEPS 定义，不落库——落库就会出现「库里的顺序
-- 与页面顺序不一致」这种只有换人维护时才暴露的错位。
-- 更不设百分比：本项目已有一条禁令，不得把质量做成一个可排序的单一分数。
-- 「完成了 3/5 步」是计数，可核；「进度 60%」不是，60 和 80 之间没有定义。

CREATE TABLE zing_ccr_db_prod.research_project_step (
    id            BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    -- 课题编码，与 research_project.project_code 对应。
    -- 不加外键：课题可能先被软删（del_flag=1）而步骤记录要留痕，
    -- 硬外键会让「删课题」连带删掉进度证据，与「历史课题要留痕」相悖。
    project_code  VARCHAR(64)  NOT NULL COMMENT '课题编码，对应 research_project.project_code；不建外键——课题软删后步骤记录要留痕',
    -- 步骤键：pico（立题）/ cohort（定队列）/ vars（定变量）
    --        / table（出表）/ pack（出包）
    -- 与前端 STEPS[].key 字面一致，改一处必须改两处（Java 侧同一常量表校验）
    step_key      VARCHAR(16)  NOT NULL COMMENT '步骤键：pico 立题 / cohort 定队列 / vars 定变量 / table 出表 / pack 出包；与前端 STEPS[].key 字面一致',
    -- 这一步依据的实测事实（页面当时的界面快照）。可为空——
    -- 空的含义是「确认了但没有可记的数字」，不是「没有证据所以不算」。
    evidence_json TEXT COMMENT '这一步依据的实测事实（页面当时的界面快照），可为空；不是权威数据源，任何报表不得当作质量指标',
    -- 人工说明。用来回答「为什么现在可以认为这步成立」，
    -- 一段自由文本比一个枚举更诚实：判据因人而异的部分，不要假装它统一。
    note          VARCHAR(500) COMMENT '人工说明：为什么现在可以认为这步成立；判据因人而异的部分用自由文本，不假装统一',
    done_by       VARCHAR(64) COMMENT '确认人登录名：回答「谁在什么时候说这一步成立」',
    done_time     TIMESTAMP    NULL COMMENT '首次确认时间；内容未变时重复确认不改写它——它记的是「什么时候确认成立的」，不是「最后一次点它」',
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已撤销；撤销后再确认是恢复本行，不插新行',
    del_by        VARCHAR(32) COMMENT '删除人（撤销完成的人）',
    del_time      TIMESTAMP    NULL COMMENT '删除时间',
    create_by     VARCHAR(32) COMMENT '创建人',
    create_time   TIMESTAMP    NULL COMMENT '创建时间',
    update_by     VARCHAR(32) COMMENT '更新人',
    update_time   TIMESTAMP    NULL COMMENT '更新时间',
    PRIMARY KEY (id),
    -- 一步一行：同一课题的同一一步重复确认时走 UPDATE，不追加入新行。
    -- 为什么不保留历史：这里记的是「当前是否成立」，不是流水账；
    -- 需要流水账的是 job_audit_log（027），两者不要混成一张表。
    -- del_flag 不参与唯一键：撤销完成（置 del_flag='1'）后再标记完成，
    -- 必须是「把那一行恢复」，而不是插入第二行——否则唯一键会把它挡在门外。
    CONSTRAINT uq_research_project_step UNIQUE (project_code, step_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='课题研究步骤的完成证据（一表一行一证据，不设权重与百分比）';
