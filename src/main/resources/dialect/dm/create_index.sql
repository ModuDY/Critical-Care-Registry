-- DM8 独立索引语句（方案 §17.7：建表内 KEY 会报 -2007，索引须独立创建）
-- 占位符：{index} 索引名、{table} 表名、{cols} 索引列清单
CREATE INDEX {index} ON {table} ({cols})
