-- DM8：平台登录账号表 + 初始管理员。
-- 说明与 mysql 版一致，这里只写方言差异，避免两份注释各自漂移。
--
-- 【为什么这张表必须存在】
-- 原来登录账号写死在 AuthService 构造器里（admin/admin123 等三个），
-- 那是「跑通登录流程」的占位实现。要做权限就必须有用户实体：
-- 账号要能被停用、能改口令、以后要挂角色与数据范围授权。
--
-- 【方言差异（与 mysql/013 的四处不同）】
--   ① 自增：BIGINT IDENTITY(1,1)，不是 AUTO_INCREMENT
--   ② 主键：命名约束 CONSTRAINT pk_xxx PRIMARY KEY，不是行内 PRIMARY KEY (id)
--   ③ 注释：COMMENT ON TABLE/COLUMN 独立语句，不是建表尾部的 COMMENT='...'
--   ④ 时间：TIMESTAMP 不带 NULL（DM8 的 TIMESTAMP 本身可空），
--      且默认值 CURRENT_TIMESTAMP 在 INSERT 里给出，不在建表时声明 DEFAULT
--
-- 【口令不存明文】
-- 只存 SHA-256 摘要（与 AuthService 的比对逻辑一致，定长比对）。
-- 下面 INSERT 里的摘要是**默认口令**的哈希，明文写在注释里仅供首次登录；
-- 部署时用 CCR_ADMIN_PASS 覆盖（见本文件 INSERT 上方的说明）。
--
-- 【本表属运维层，故用 job_ 前缀】
-- 《表与字段命名规范》§2.2 只认 7 个层前缀，且禁止新增「看起来像层」的前缀。
-- 用户表不是临床数据层、也不该授予研究者，落运维层 job_ 是唯一合规选择
-- （直接叫 sys_user 会被 check-naming.js 拦下）。语义偏差见 mysql 版同段说明。
-- 授权约束：本表不得授予研究者，登录由应用自己完成。

CREATE TABLE zing_ccr_db_prod.job_sys_user (
    id            BIGINT IDENTITY(1,1) NOT NULL,
    -- 登录名。唯一
    username      VARCHAR(64)  NOT NULL,
    -- SHA-256 口令摘要（64 位十六进制小写）。不存明文，不可反推
    pwd_hash      CHAR(64)     NOT NULL,
    -- 页面显示名，如「系统管理员」
    display_name  VARCHAR(64),
    -- 角色：ADMIN（管理员）/ RESEARCHER（科研人员）/ VIEWER（只读查看）
    role          VARCHAR(32)  NOT NULL,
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
    CONSTRAINT pk_job_sys_user PRIMARY KEY (id),
    CONSTRAINT uq_job_sys_user_username UNIQUE (username)
);

COMMENT ON TABLE zing_ccr_db_prod.job_sys_user IS '平台登录账号（口令存 SHA-256 摘要，不存明文）';
COMMENT ON COLUMN zing_ccr_db_prod.job_sys_user.username IS '登录名，唯一';
COMMENT ON COLUMN zing_ccr_db_prod.job_sys_user.pwd_hash IS 'SHA-256 口令摘要（64 位十六进制）';
COMMENT ON COLUMN zing_ccr_db_prod.job_sys_user.role IS 'ADMIN / RESEARCHER / VIEWER';

-- 初始管理员：admin / zing@123（这是**默认值**，不是固定口令）
-- 摘要 = SHA-256('zing@123')，与 AuthService 的比对方式一致。
-- ⚠️ 部署时若设置了环境变量 CCR_ADMIN_PASS，install.sh 会在建库完成后
--    UPDATE 本行的 pwd_hash（同样取 SHA-256，明文不写进 SQL 也不写进日志）；
--    只有该变量为空时才沿用下面这条默认摘要。
-- ⚠️ 上线前必须改：默认值写在交付包内。
--
-- 【为什么写成 INSERT ... SELECT ... WHERE NOT EXISTS，而不是裸 INSERT】
-- 裸 INSERT 在「表已存在、admin 已存在」的重跑下必然撞 uq_job_sys_user_username，
-- 建库整轮以 rc=1 失败。而其余 218 条语句都已幂等（对象存在即跳过），
-- 只有这一条会让「断了就重跑」在最后一步前功尽弃 —— 现场看到的是
-- 「13/14 张表都建好了、只报一个唯一键冲突」，很难相信是这一行造成的。
--
-- 为什么不用 MERGE：§17.7 实测 DM8 的 MERGE 会对 IDENTITY 列报 -2723，
-- 而本表 id 是 IDENTITY。WHERE NOT EXISTS 全方言通用，两版脚本可保持同构。
INSERT INTO zing_ccr_db_prod.job_sys_user
    (username, pwd_hash, display_name, role, del_flag, status, create_by, create_time)
SELECT 'admin',
       '6fc14b5e05efbe1c8c1c5a63be84150ff395b65f9b84952486fca96f1845fce6',
       '系统管理员', 'ADMIN', '0', 'ACTIVE', 'install', CURRENT_TIMESTAMP
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user
                   WHERE username = 'admin');
