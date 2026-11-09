-- DM8：权限管理落地 —— 项目成员、数据集授权、操作审计。
--
-- 业务理由与 mysql/025 完全一致，这里只写方言差异，避免两份注释各自漂移：
--   ① 自增：BIGINT IDENTITY(1,1)
--   ② 索引：DESC 建表尾部的 KEY，改为独立 CREATE INDEX
--   ③ 注释：COMMENT ON，不是建表尾部的 COMMENT='...'
--   ④ 表选项：无 ENGINE/CHARSET
--
-- 存量兼容规则同 mysql 版：某课题在成员表里无记录 → 视为「尚未配置」，
-- 对所有已登录用户可见；加第一条成员记录后切换为「仅成员可见」。

CREATE TABLE zing_ccr_db_prod.research_project_member (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    project_code  VARCHAR(64)  NOT NULL,
    username      VARCHAR(64)  NOT NULL,
    -- PI / CO_PI / RA / ANALYST / VIEWER
    member_role   VARCHAR(32)  DEFAULT 'RA' NOT NULL,
    tenant_id     VARCHAR(32),
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL,
    del_by        VARCHAR(32),
    del_time      TIMESTAMP,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP,
    update_by     VARCHAR(32),
    update_time   TIMESTAMP,
    sort_no       INT,
    status        VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_project_member UNIQUE (project_code, username)
);

CREATE INDEX idx_research_project_member_user
    ON zing_ccr_db_prod.research_project_member (username);

COMMENT ON TABLE zing_ccr_db_prod.research_project_member
    IS '课题成员（项目级角色；无记录的课题按「未配置」对全员可见）';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.id
    IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.project_code
    IS '课题编码，引用 research_project.project_code；不建外键——课题可软删后复用编码，外键会让删了重建变成插入失败';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.username
    IS '登录名，引用 job_sys_user.username；刻意不用自增 id——id 随重装变化，而账号按登录名在对账与审计里被引用';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.member_role
    IS '项目内角色：PI/CO_PI/RA/ANALYST/VIEWER，与账号级 role 并存且可不同';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.tenant_id
    IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.del_flag
    IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.del_by
    IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.del_time
    IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.create_by
    IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.create_time
    IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.update_by
    IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.update_time
    IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.sort_no
    IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_project_member.status
    IS '状态';

CREATE TABLE zing_ccr_db_prod.research_dataset_acl (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    dataset_code  VARCHAR(64)  NOT NULL,
    -- USER / ROLE
    grantee_type  VARCHAR(16)  NOT NULL,
    grantee       VARCHAR(64)  NOT NULL,
    -- READ / EXPORT / EDIT，三级递进
    access_level  VARCHAR(16)  NOT NULL,
    granted_by    VARCHAR(64),
    granted_time  TIMESTAMP,
    tenant_id     VARCHAR(32),
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL,
    del_by        VARCHAR(32),
    del_time      TIMESTAMP,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP,
    update_by     VARCHAR(32),
    update_time   TIMESTAMP,
    sort_no       INT,
    status        VARCHAR(16),
    PRIMARY KEY (id),
    CONSTRAINT uq_research_dataset_acl UNIQUE (dataset_code, grantee_type, grantee)
);

CREATE INDEX idx_research_dataset_acl_grantee
    ON zing_ccr_db_prod.research_dataset_acl (grantee_type, grantee);

COMMENT ON TABLE zing_ccr_db_prod.research_dataset_acl
    IS '数据集访问授权（READ/EXPORT/EDIT 三级；无记录的按项目成员与账号角色回退）';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.id
    IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.dataset_code
    IS '数据集编码，引用 research_dataset.dataset_code';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.grantee_type
    IS '授权对象类型：USER 具体账号 / ROLE 账号级角色（按角色批量授权）';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.grantee
    IS '授权对象：USER 时为登录名，ROLE 时为 ADMIN/PI/RA/ANALYST/VIEWER';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.access_level
    IS '访问级别：READ 预览/EXPORT 导出/EDIT 重建删除，判定按「至少具备」比较';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.granted_by
    IS '授权人登录名';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.granted_time
    IS '授权时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.tenant_id
    IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.del_flag
    IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.del_by
    IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.del_time
    IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.create_by
    IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.create_time
    IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.update_by
    IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.update_time
    IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.sort_no
    IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.research_dataset_acl.status
    IS '状态';

CREATE TABLE zing_ccr_db_prod.job_audit_log (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    actor         VARCHAR(64)  NOT NULL,
    actor_role    VARCHAR(32),
    action        VARCHAR(64)  NOT NULL,
    target_type   VARCHAR(32),
    target_code   VARCHAR(128),
    detail        VARCHAR(2000),
    client_ip     VARCHAR(64),
    -- SUCCESS / DENIED / FAILED
    result        VARCHAR(16)  DEFAULT 'SUCCESS' NOT NULL,
    tenant_id     VARCHAR(32),
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL,
    del_by        VARCHAR(32),
    del_time      TIMESTAMP,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP,
    update_by     VARCHAR(32),
    update_time   TIMESTAMP,
    sort_no       INT,
    status        VARCHAR(16),
    PRIMARY KEY (id)
);

CREATE INDEX idx_job_audit_log_time
    ON zing_ccr_db_prod.job_audit_log (create_time);
CREATE INDEX idx_job_audit_log_actor
    ON zing_ccr_db_prod.job_audit_log (actor, create_time);
CREATE INDEX idx_job_audit_log_target
    ON zing_ccr_db_prod.job_audit_log (target_type, target_code);

COMMENT ON TABLE zing_ccr_db_prod.job_audit_log
    IS '操作审计（增删改与授权；导出另有 research_export 记数据出站）';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.id
    IS '自增主键';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.actor
    IS '操作人登录名；刻意不做外键——账号被删后审计仍须保留原值';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.actor_role
    IS '操作当时的角色快照，不取现值：事后改角色不应改写历史';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.action
    IS '动作码：USER_CREATE/USER_UPDATE/USER_DISABLE/PASSWORD_RESET/MEMBER_ADD/MEMBER_REMOVE/ACL_GRANT/ACL_REVOKE/PROJECT_UPDATE/PROJECT_DELETE/DATASET_DELETE/EXPORT/PACK_CREATE/LOGIN/LOGIN_FAIL';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.target_type
    IS '操作对象类型（user / project / dataset / pack 等），与 target_code 一起定位对象';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.target_code
    IS '操作对象编码；与 target_type 组成定位，对象删除后仍保留原值';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.detail
    IS '变更明细：变更前后的关键字段，限 2000 字符；超长截断而非报错——审计写失败不能反过来阻断业务动作';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.client_ip
    IS '客户端 IP，用于异常登录与越权操作的溯源';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.result
    IS 'SUCCESS 成功 / DENIED 权限不足 / FAILED 执行出错';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.tenant_id
    IS '租户标识';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.del_flag
    IS '删除标志：0 未删除，1 已删除';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.del_by
    IS '删除人';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.del_time
    IS '删除时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.create_by
    IS '创建人';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.create_time
    IS '创建时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.update_by
    IS '更新人';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.update_time
    IS '更新时间';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.sort_no
    IS '排序号';
COMMENT ON COLUMN zing_ccr_db_prod.job_audit_log.status
    IS '状态';
