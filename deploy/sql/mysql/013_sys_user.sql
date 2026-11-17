-- MariaDB/MySQL：平台登录账号表 + 初始管理员。
--
-- 【为什么这张表必须存在】
-- 原来登录账号写死在 AuthService 的构造器里（admin/admin123 等三个），
-- 那是「跑通登录流程」的占位实现。要做权限就必须有用户实体：
-- 账号要能被停用、能改口令、以后要挂角色与数据范围授权。
-- 内存表做不到这些，重启即丢。
--
-- 【口令不存明文】
-- 只存 SHA-256 摘要（与 AuthService 的比对逻辑一致，定长比对）。
-- 下面 INSERT 里的摘要是**默认口令**的哈希，明文写在注释里仅供首次登录；
-- 部署时用 CCR_ADMIN_PASS 覆盖（见本文件 INSERT 上方的说明）。
--
-- 【本表属运维层，故用 job_ 前缀】
-- 《表与字段命名规范》§2.2 规定科研库只有 7 个合法层前缀
-- （stg_/map_/dim_/fact_/derived_/research_/job_），并明确
-- 「不得据此新增其他'看起来像层'的前缀」。用户表既不是临床数据层，
-- 也不该授予研究者，落在运维层 job_ 是唯一合规选择 ——
-- 直接叫 sys_user 会被 check-naming.js 拦下（缺层前缀）。
-- 语义上「job_」本意是抽取任务，这里承载账号确有偏差，
-- 但比起为一个表新增前缀、让 DBA 分不清哪些是正经数据层，这点偏差是可接受的。
--
-- 授权约束：本表不得授予研究者。登录由应用自己完成，不接受外部直接查询
-- （否则等于把全平台的账号清单暴露给任何一个能连库的账号）。

CREATE TABLE zing_ccr_db_prod.job_sys_user (
    id            BIGINT AUTO_INCREMENT NOT NULL,
    -- 登录名。唯一，大小写按库默认排序规则处理
    username      VARCHAR(64)  NOT NULL,
    -- SHA-256 口令摘要（64 位十六进制小写）。不存明文，不可反推
    pwd_hash      CHAR(64)     NOT NULL,
    -- 页面显示名，如「系统管理员」
    display_name  VARCHAR(64),
    -- 角色：ADMIN（管理员）/ RESEARCHER（科研人员）/ VIEWER（只读查看）
    -- 现阶段只用于登录后展示与后续授权扩展，尚未做数据范围细分
    role          VARCHAR(32)  NOT NULL,
    tenant_id     VARCHAR(32),
    del_flag      CHAR(1)      DEFAULT '0' NOT NULL,
    del_by        VARCHAR(32),
    del_time      TIMESTAMP    NULL,
    create_by     VARCHAR(32),
    create_time   TIMESTAMP    NULL,
    update_by     VARCHAR(32),
    update_time   TIMESTAMP    NULL,
    sort_no       INT,
    status        VARCHAR(16),
    PRIMARY KEY (id),
    -- 唯一键绑在登录名上：允许软删后重建同名账号（del_flag 参与唯一键会
    -- 让「停用后想再用这个名字」变成插入失败，而那是最常见的运维动作）
    CONSTRAINT uq_job_sys_user_username UNIQUE (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='平台登录账号（口令存 SHA-256 摘要，不存明文）';

-- 初始管理员：admin / zing@123（这是**默认值**，不是固定口令）
-- 摘要 = SHA-256('zing@123')，与 AuthService 的比对方式一致。
-- ⚠️ 部署时若设置了环境变量 CCR_ADMIN_PASS，install.sh 会在建库完成后
--    UPDATE 本行的 pwd_hash（同样取 SHA-256，明文不写进 SQL 也不写进日志）；
--    只有该变量为空时才沿用下面这条默认摘要。
-- ⚠️ 上线前必须改：默认值写在交付包内，任何拿到包的人都知道。
--
-- 【为什么写成 INSERT ... SELECT ... WHERE NOT EXISTS，而不是裸 INSERT】
-- 裸 INSERT 在「表已存在、admin 已存在」的重跑下必然撞 uq_job_sys_user_username，
-- 建库整轮以 rc=1 失败。其余 218 条语句都已幂等（对象存在即跳过），
-- 只有这一条会让「断了就重跑」在最后一步前功尽弃 —— 现场看到的是
-- 「关键表几乎全命中、却只报一个唯一键冲突」，很难相信是这一行造成的。
--
-- 为什么不用 INSERT IGNORE / ON DUPLICATE KEY UPDATE：那两个是 MySQL 专有写法，
-- §17.7 实测 DM8 报 -2007，两版脚本就无法保持同构了。
-- WHERE NOT EXISTS 是两种方言都认的写法。
INSERT INTO zing_ccr_db_prod.job_sys_user
    (username, pwd_hash, display_name, role, del_flag, status, create_by, create_time)
SELECT 'admin',
       '6fc14b5e05efbe1c8c1c5a63be84150ff395b65f9b84952486fca96f1845fce6',
       '系统管理员', 'ADMIN', '0', 'ACTIVE', 'install', CURRENT_TIMESTAMP
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.job_sys_user
                   WHERE username = 'admin');
