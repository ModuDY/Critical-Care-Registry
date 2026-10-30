-- 与 replace_row.sql 配套的插入语句（两库通用，不过 IDENTITY 列）。
-- 占位符 {cols} 为列清单、{ph} 为与列数相等的 ? 占位串，由调用方按实际列生成。
INSERT INTO {table} ({cols}) VALUES ({ph})
