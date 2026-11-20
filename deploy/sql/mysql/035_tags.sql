-- MariaDB/MySQL：标签三类对象（035） —— 统一绑定表 + 主题↔数据集 + 老表迁移
--
-- 【为什么不给 028 的 research_topic_tag_rel 加 target_type/target_code】
--   ① 028 的唯一键是 uq(topic_code, tag_code)。加列就必须改唯一键，而 DM8 改约束
--      要 drop + add（MySQL 可以 ALTER），一次升级多一步、中途失败会留下
--      "有列没约束"的中间态；新建表是纯 CREATE，可重复执行。
--   ② 三类对象要统一计数（决定一个标签能不能删）。同表一句 GROUP BY obj_type
--      就够；两张表要写 UNION，且以后加第四类对象要再改一次 SQL。
--   ③ topic_code 放进"数据集绑定"行里语义立刻失真 —— 数据集的编码叫
--      dataset_code。列名即文档：obj_type + obj_code 两头都对得上。
--
-- 【老表只读保留，不 DROP】回滚需要它；而且它证明"迁移前打过哪些标签"。
-- 迁移用 NOT EXISTS 而不是 INSERT IGNORE / ON DUPLICATE KEY：
-- 后者是 MySQL 专有写法，DM8 报 -2007，两版脚本就无法保持同构了。
--
-- 【软删不进唯一键】沿用 028 惯例：uq(obj_type, obj_code, tag_code) 不含 del_flag。
-- 于是"软删后再打同一标签"必须先 UPDATE 置 del_flag='0'，0 行受影响才 INSERT。
-- 这正是批次 1 在 research_topic_tag_rel 上修掉的那个坑，本次在新表上一次做对。
--
-- 授权约束：本表供研究侧读写（打标/筛对象），不涉及患者行级数据。

-- ---------- 标签绑定：三类对象一张表 ----------
CREATE TABLE zing_ccr_db_prod.research_tag_bind (
    id          BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    -- 对象类型：三值封闭，写入前必须校验（见 TagBindService.OBJ_TYPES）。
    -- 不建 CHECK 约束：MySQL 5.7 会忽略 CHECK、DM8 会真拦，两端行为不一致比不拦更糟
    obj_type    VARCHAR(16) NOT NULL COMMENT '对象类型：TOPIC 主题 / PROJECT 课题 / DATASET 数据集；三值封闭，写入前在应用层校验',
    -- 对象编码：按 obj_type 取 topic_code / project_code / dataset_code。
    -- 刻意不叫 topic_code —— 让数据集的行也叫 topic_code 是把列名当摆设
    obj_code    VARCHAR(64) NOT NULL COMMENT '对象编码：obj_type=TOPIC 时为 topic_code，PROJECT 时为 project_code，DATASET 时为 dataset_code',
    -- 标签编码：三类对象共用同一份标签字典（research_topic_tag），不各建一套
    tag_code    VARCHAR(64) NOT NULL COMMENT '标签编码，引用 research_topic_tag.tag_code；三类对象共用同一份字典',
    tenant_id   VARCHAR(32) COMMENT '租户标识',
    del_flag    CHAR(1)     DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已解除；解除后再打同一标签是恢复本行，不插新行',
    del_by      VARCHAR(32) COMMENT '删除人',
    del_time    TIMESTAMP   NULL COMMENT '删除时间',
    create_by   VARCHAR(32) COMMENT '创建人',
    create_time TIMESTAMP   NULL COMMENT '创建时间',
    update_by   VARCHAR(32) COMMENT '更新人',
    update_time TIMESTAMP   NULL COMMENT '更新时间',
    sort_no     INT         COMMENT '排序号',
    status      VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    -- 同一对象的同一标签只应有一条：重复会让「按标签筛对象」出现重复行
    CONSTRAINT uq_research_tag_bind UNIQUE (obj_type, obj_code, tag_code),
    -- 引用计数（能否删标签）与「按标签筛数据集」走这条
    KEY idx_research_tag_bind_tag (tag_code, obj_type),
    -- 取某对象的全部标签走这条（主题详情/课题详情/数据集详情都会调）
    KEY idx_research_tag_bind_obj (obj_type, obj_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='标签与三类对象（主题/课题/数据集）的绑定；一张表统一计数，obj_type 三值封闭';

-- ---------- 主题 ↔ 数据集 ----------
-- 与 research_topic_project 同构：主题详情按「课题 → 数据集 → 成果」三段读，
-- 两段的关系表结构一致，前端与后端都不必记两套字段名。
CREATE TABLE zing_ccr_db_prod.research_topic_dataset (
    id            BIGINT AUTO_INCREMENT NOT NULL COMMENT '自增主键',
    topic_code    VARCHAR(64) NOT NULL COMMENT '主题编码，引用 research_topic.topic_code',
    dataset_code  VARCHAR(64) NOT NULL COMMENT '数据集编码，引用 research_dataset.dataset_code；不建外键——数据集可软删后重建',
    -- 关系类型决定阅读顺序与口径提示：CORE 是这一主题的主数据，REFERENCE 只是引用
    relation_type VARCHAR(16) DEFAULT 'CORE' COMMENT '关系类型：CORE 主要数据 / RELATED 相关 / REFERENCE 仅引用；三值封闭',
    tenant_id     VARCHAR(32) COMMENT '租户标识',
    del_flag      CHAR(1)     DEFAULT '0' NOT NULL COMMENT '删除标志：0 未删除，1 已解除',
    del_by        VARCHAR(32) COMMENT '删除人',
    del_time      TIMESTAMP   NULL COMMENT '删除时间',
    create_by     VARCHAR(32) COMMENT '创建人',
    create_time   TIMESTAMP   NULL COMMENT '创建时间',
    update_by     VARCHAR(32) COMMENT '更新人',
    update_time   TIMESTAMP   NULL COMMENT '更新时间',
    sort_no       INT         COMMENT '排序号',
    status        VARCHAR(16) COMMENT '状态',
    PRIMARY KEY (id),
    CONSTRAINT uq_research_topic_dataset UNIQUE (topic_code, dataset_code),
    -- 「这个数据集被哪些主题引用」：数据集详情页与删除前的影响面检查都要走它
    KEY idx_research_topic_dataset_ds (dataset_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='主题↔数据集关联（与 research_topic_project 同构）；主题详情据此列出数据集';

-- ---------- 老数据迁移（可重复执行） ----------
-- 已软删的行也一起搬：搬 del_flag，不搬"只搬活行"。
-- 只搬活行会让"迁移前移除过某标签"这一事实消失，之后在新表上看不出它曾被移除，
-- 也无法解释老表里那行 del_flag='1' 是什么。
INSERT INTO zing_ccr_db_prod.research_tag_bind
    (obj_type, obj_code, tag_code, tenant_id, del_flag, del_by, del_time,
     create_by, create_time, update_by, update_time, sort_no, status)
SELECT 'TOPIC', r.topic_code, r.tag_code, r.tenant_id, r.del_flag, r.del_by, r.del_time,
       r.create_by, r.create_time, r.update_by, r.update_time, r.sort_no, r.status
  FROM zing_ccr_db_prod.research_topic_tag_rel r
 WHERE NOT EXISTS (SELECT 1 FROM zing_ccr_db_prod.research_tag_bind b
                    WHERE b.obj_type = 'TOPIC'
                      AND b.obj_code = r.topic_code
                      AND b.tag_code = r.tag_code);
