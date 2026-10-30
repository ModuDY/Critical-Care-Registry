-- DM8 独立注释语句（方案 §17.7：建表内联 COMMENT 会报 -2007，注释须独立执行）
-- 占位符：{table} 表名、{text} 注释文本。
--
-- 【注意】text 是本目录里唯一允许含非标识符字符的占位符——它是注释文本，不是结构。
-- 因此必须走 SqlTemplate#renderText（会转义单引号）而不是 render。
-- 直接拼进 '...' 里，一个撇号就能提前闭合字符串。
COMMENT ON TABLE {table} IS '{text}'
