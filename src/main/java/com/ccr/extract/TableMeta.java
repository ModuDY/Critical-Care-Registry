package com.ccr.extract;

import java.util.Locale;
import java.util.Set;

/**
 * 分类所需的源表元数据。
 * <p>
 * 只取分类真正用到的三项：表名、表注释、列名。
 * 不含行数——「有没有数据」必须在抽取时实时判定，
 * 不能把某次采样的行数固化进分类规则（生产数据会变）。
 *
 * @param name    源表名
 * @param comment 表注释，可能为 null
 * @param columns 列名集合（大小写不敏感）
 */
public record TableMeta(String name, String comment, Set<String> columns) {

    public TableMeta {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("表名不能为空");
        }
        columns = columns == null ? Set.of() : columns;
    }

    /** 表名小写形式，规则匹配一律用它，避免源库大小写差异导致漏判 */
    public String lowerName() {
        return name.toLowerCase(Locale.ROOT);
    }

    /** 注释是否包含任一关键词；注释可能为 null */
    public boolean commentContains(String... keywords) {
        if (comment == null) {
            return false;
        }
        for (String k : keywords) {
            if (comment.contains(k)) {
                return true;
            }
        }
        return false;
    }

    /** 是否含有任一指定列（大小写不敏感） */
    public boolean hasAnyColumn(String... names) {
        for (String c : columns) {
            String lower = c.toLowerCase(Locale.ROOT);
            for (String n : names) {
                if (lower.equals(n)) {
                    return true;
                }
            }
        }
        return false;
    }
}
