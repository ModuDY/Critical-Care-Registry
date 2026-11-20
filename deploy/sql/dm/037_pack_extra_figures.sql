-- 037：研究包任务加 extra_figures_json —— 自助图件可选纳入研究包。
-- 与 mysql/037_pack_extra_figures.sql 语义逐字一致，仅注释写法不同
-- （DM8 不支持 MySQL 的列内联 COMMENT，须用 COMMENT ON 独立语句）。
--
-- 为什么必须有 037、而不是只在 022 的建表语句里加一列：
-- 022 的 CREATE TABLE 只对新库生效。已装的那套库早跑过 022，表在、
-- 语句被 DbInit 判为「对象已存在」直接跳过，新列永远不会出现。
-- 后果是实测到的：GET /api/pack/tasks 报 500，
-- 「Unknown column 'extra_figures_json' in 'field list'」——
-- PackTaskStore 的选列清单已带上该列（不写 *，让列与映射显式对应）。
-- 建表语句里的列服务「新装」，编号脚本里的 ADD COLUMN 服务「已装」，
-- 缺任何一个都只覆盖一半现场。与 032 同一处理。
--
-- NULL 语义：本列加上之前创建的出包任务为 NULL/空，含义是「这类任务
-- 不含附加图」，与「用户明确要求不含附加图」行为等价：都走 24 件路径、
-- 字节不变。故不回填 —— 回填只能编造一个"当时的要求"。
ALTER TABLE zing_ccr_db_prod.research_pack_task
    ADD COLUMN extra_figures_json TEXT;

COMMENT ON COLUMN zing_ccr_db_prod.research_pack_task.extra_figures_json
    IS '自助可视化附加图规格 JSON 数组（key/module/code/chartType/filterSummary/fileBase）；NULL/空为老任务，走 24 件路径';
