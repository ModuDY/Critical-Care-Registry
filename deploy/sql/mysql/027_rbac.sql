-- 025：权限管理落地 —— 项目成员、数据集授权、操作审计。
--
-- 【为什么这三张表必须存在】
-- 原状态是「三个角色 + 端点级 if 判断」：ADMIN/RESEARCHER/VIEWER 写在
-- job_sys_user.role 上，ApiController/PackController/ChartExportController
-- 各写一份 requireWriter。它能拦住「只读用户不能建数据集」，
-- 但拦不住清单要求的另外三件事：
--   ① 项目级授权 —— 谁能看哪个课题（原先所有人可见）；
--   ② 数据集级授权 —— 只读 / 可导出 / 可编辑的分级（原先只有一个总开关）；
--   ③ 操作留痕 —— 谁改了什么（原先只有导出与出包两处写审计）。
-- 这三件事都需要实体，不能靠代码里的 if 表达。
--
-- 【为什么成员表不存 role 到 job_sys_user，而要单独一张】
-- 同一个人在不同课题里的身份不同：某课题的 PI，可能是另一课题的分析师。
-- 把角色放进账号表就等于全平台一个身份，那是 RBAC 而不是项目级授权。
--
-- 【存量兼容规则（重要，写在代码里的同一口径见 ProjectAccess）】
-- 某课题若在 research_project_member 里一条成员都没有，视为「尚未配置」，
-- 对所有已登录用户可见 —— 不做这件事，升级当天存量课题会全部对研究者消失。
-- 一旦为该课题添加了第一条成员记录，即切换为「仅成员可见」。
-- 这是有意的折中：宁可先兼容，也不让一次升级把正在写的论文课题锁掉。
--
-- 【为什么要 job_audit_log 而不是复用 research_export】
-- research_export 记的是「数据出站」这一件事，粒度是导出文件；
-- 而验收要的是「操作审计」：建账号、停用账号、改角色、加成员、授/撤权限、
-- 删数据集、改课题阶段。这些动作没有一份文件产出，research_export 装不下。

-- ---------- 课题成员 ----------
CREATE TABLE zing_ccr_db_prod.research_project_member (
    id            BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    -- 课题编码，引用 research_project.project_code（不建外键：
    -- 课题可软删后复用编码，外键会让「删了重建」变成插入失败）
    project_code  VARCHAR(64)  NOT NULL COMMENT '课题编码，引用 research_project.project_code；不建外键——课题可软删后复用编码，外键会让删了重建变成插入失败',
    -- 登录名，引用 job_sys_user.username。刻意不用自增 id：
    -- id 会随重装变化，而账号按登录名在对账与审计里被引用
    username      VARCHAR(64)  NOT NULL COMMENT '登录名，引用 job_sys_user.username；刻意不用自增 id——id 随重装变化，而账号按登录名在对账与审计里被引用',
    -- 项目内角色：PI（负责人）/ CO_PI（共同负责人）/ RA（研究助理）
    --             / ANALYST（数据分析师）/ VIEWER（只读）
    -- 与账号级 role 并存且可不同：账号定「能做什么操作」，
    -- 这里定「在这个课题里能做什么」
    member_role   VARCHAR(32)  DEFAULT 'RA' NOT NULL COMMENT '项目内角色：PI/CO_PI/RA/ANALYST/VIEWER，与账号级 role 并存且可不同',
    tenant_id     VARCHAR(32) COMMENT '租户标识',
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by        VARCHAR(32) COMMENT '删除人',
    del_time      TIMESTAMP    NULL COMMENT '删除时间',
    create_by     VARCHAR(32) COMMENT '创建人',
    create_time   TIMESTAMP    NULL COMMENT '创建时间',
    update_by     VARCHAR(32) COMMENT '更新人',
    update_time   TIMESTAMP    NULL COMMENT '更新时间',
    sort_no       INT COMMENT '排序号',
    status        VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    -- 同一课题同一个人只应有一条有效记录。软删不进唯一键，
    -- 与 job_sys_user / research_project 的处理一致（移出后可再加回）
    CONSTRAINT uq_research_project_member UNIQUE (project_code, username),
    KEY idx_research_project_member_user (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='课题成员（项目级角色；无记录的课题按「未配置」对全员可见）';

-- ---------- 数据集授权 ----------
CREATE TABLE zing_ccr_db_prod.research_dataset_acl (
    id            BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    dataset_code  VARCHAR(64)  NOT NULL COMMENT '数据集编码，引用 research_dataset.dataset_code',
    -- 授权对象类型：USER（具体账号）/ ROLE（账号级角色，便于批量）
    grantee_type  VARCHAR(16)  NOT NULL COMMENT '授权对象类型：USER 具体账号 / ROLE 账号级角色（按角色批量授权）',
    -- 授权对象：USER 时为登录名，ROLE 时为 ADMIN/PI/RA/ANALYST/VIEWER
    grantee       VARCHAR(64)  NOT NULL COMMENT '授权对象：USER 时为登录名，ROLE 时为 ADMIN/PI/RA/ANALYST/VIEWER',
    -- 访问级别：READ（可预览、可建基线）/ EXPORT（可导出） / EDIT（可重建、可删除）
    -- 三级是递进的，判定时按「至少具备」比较，不写三列布尔
    access_level  VARCHAR(16)  NOT NULL COMMENT '访问级别：READ 预览/EXPORT 导出/EDIT 重建删除，判定按「至少具备」比较',
    granted_by    VARCHAR(64) COMMENT '授权人登录名',
    granted_time  TIMESTAMP    NULL COMMENT '授权时间',
    tenant_id     VARCHAR(32) COMMENT '租户标识',
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by        VARCHAR(32) COMMENT '删除人',
    del_time      TIMESTAMP    NULL COMMENT '删除时间',
    create_by     VARCHAR(32) COMMENT '创建人',
    create_time   TIMESTAMP    NULL COMMENT '创建时间',
    update_by     VARCHAR(32) COMMENT '更新人',
    update_time   TIMESTAMP    NULL COMMENT '更新时间',
    sort_no       INT COMMENT '排序号',
    status        VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    -- 同一数据集对同一对象只留一条：改级别用 UPDATE，不是叠加多条
    CONSTRAINT uq_research_dataset_acl UNIQUE (dataset_code, grantee_type, grantee),
    KEY idx_research_dataset_acl_grantee (grantee_type, grantee)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='数据集访问授权（READ/EXPORT/EDIT 三级；无记录的按项目成员与账号角色回退）';

-- ---------- 操作审计 ----------
CREATE TABLE zing_ccr_db_prod.job_audit_log (
    id            BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    -- 操作人登录名。刻意不做外键：账号被删后审计仍须保留原值
    actor         VARCHAR(64)  NOT NULL COMMENT '操作人登录名；刻意不做外键——账号被删后审计仍须保留原值',
    -- 操作人当时的角色快照。不 JOIN 账号表取现值 ——
    -- 事后改了角色，审计要反映「当时是什么身份做的」
    actor_role    VARCHAR(32) COMMENT '操作当时的角色快照，不取现值：事后改角色不应改写历史',
    -- 动作码：USER_CREATE / USER_UPDATE / USER_DISABLE / PASSWORD_RESET
    --        / MEMBER_ADD / MEMBER_REMOVE / ACL_GRANT / ACL_REVOKE
    --        / PROJECT_UPDATE / PROJECT_DELETE / DATASET_DELETE
    --        / EXPORT / PACK_CREATE / LOGIN / LOGIN_FAIL
    action        VARCHAR(64)  NOT NULL COMMENT '动作码：USER_CREATE/USER_UPDATE/USER_DISABLE/PASSWORD_RESET/MEMBER_ADD/MEMBER_REMOVE/ACL_GRANT/ACL_REVOKE/PROJECT_UPDATE/PROJECT_DELETE/DATASET_DELETE/EXPORT/PACK_CREATE/LOGIN/LOGIN_FAIL',
    target_type   VARCHAR(32) COMMENT '操作对象类型（user / project / dataset / pack 等），与 target_code 一起定位对象',
    target_code   VARCHAR(128) COMMENT '操作对象编码；与 target_type 组成定位，对象删除后仍保留原值',
    -- 明细：变更前后的关键字段，限 2000 字符。超长截断而非报错 ——
    -- 审计写失败不能反过来阻断业务动作
    detail        VARCHAR(2000) COMMENT '变更明细：变更前后的关键字段，限 2000 字符；超长截断而非报错——审计写失败不能反过来阻断业务动作',
    client_ip     VARCHAR(64) COMMENT '客户端 IP，用于异常登录与越权操作的溯源',
    -- 结果：SUCCESS / DENIED（权限不足）/ FAILED（执行出错）。
    -- 失败尝试往往比成功更有信号，故也记
    result        VARCHAR(16)  DEFAULT 'SUCCESS' NOT NULL COMMENT 'SUCCESS 成功 / DENIED 权限不足 / FAILED 执行出错',
    tenant_id     VARCHAR(32) COMMENT '租户标识',
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已删除',
    del_by        VARCHAR(32) COMMENT '删除人',
    del_time      TIMESTAMP    NULL COMMENT '删除时间',
    create_by     VARCHAR(32) COMMENT '创建人',
    create_time   TIMESTAMP    NULL COMMENT '创建时间',
    update_by     VARCHAR(32) COMMENT '更新人',
    update_time   TIMESTAMP    NULL COMMENT '更新时间',
    sort_no       INT COMMENT '排序号',
    status        VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    -- 审计页默认按时间倒序翻页
    KEY idx_job_audit_log_time (create_time),
    KEY idx_job_audit_log_actor (actor, create_time),
    KEY idx_job_audit_log_target (target_type, target_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='操作审计（增删改与授权；导出另有 research_export 记数据出站）';
