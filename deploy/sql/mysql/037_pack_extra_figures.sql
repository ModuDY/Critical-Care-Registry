-- 037：研究包任务加 extra_figures_json —— 自助图件可选纳入研究包。
--
-- 【为什么必须有 037，而不是只在 022 的建表语句里加一列】
-- 022 的 CREATE TABLE 只对新库生效。院内已装的那套库早就跑过 022，
-- 表在、语句被 DbInit 判为「对象已存在」直接跳过，于是新加的这一列
-- 永远不会出现在已装库上。后果是 E2E 实测到的那条：
--   GET /api/pack/tasks → 500
--   Unknown column 'extra_figures_json' in 'field list'
-- 因为 PackTaskStore 的 SELECT 列清单里已经带上了它（选列不写 *，
-- 目的是让列顺序与映射关系显式化），库里的表却没有这一列。
--
-- 结论：建表语句里的列服务于「新装」，编号脚本里的 ADD COLUMN 服务于
-- 「已装」。两者必须同时存在，缺任何一个都只覆盖一半现场。
-- 与 032 同一处理（research_project 的 snapshot_batch 也是这样补的）。
--
-- 【NULL 的语义】
-- 本列加上之前创建的出包任务为 NULL/空，含义是「这类任务不含附加图」，
-- 与「用户明确要求不含附加图」在行为上等价：都走 24 件路径、字节不变。
-- 这不是信息缺失，故不加默认值、不回填 —— 回填只能编造一个"当时的要求"。
ALTER TABLE zing_ccr_db_prod.research_pack_task
    ADD COLUMN extra_figures_json TEXT
    COMMENT '自助可视化附加图规格 JSON 数组（key/module/code/chartType/filterSummary/fileBase）；NULL/空为老任务，走 24 件路径';
