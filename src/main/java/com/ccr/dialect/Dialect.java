package com.ccr.dialect;

/**
 * 方言枚举（方案 §3.6）。
 * <p>
 * 只认 {@link java.sql.DatabaseMetaData#getDatabaseProductName()} 的值，
 * <b>绝不用探测 SQL 判断</b>——实测 DM8 开 MySQL 兼容模式后 {@code LIMIT} 两边都能跑，
 * 而报错可能是权限不足而非方言差异。
 */
public enum Dialect {

    MYSQL("MariaDB", "MySQL"),
    DM("DM DBMS");

    private final String[] productNames;

    Dialect(String... productNames) {
        this.productNames = productNames;
    }

    /** 用于选择 SQL 模板目录：dialect/dm 或 dialect/mysql */
    public String templateDir() {
        return name().toLowerCase();
    }

    /**
     * 依据产品名判定方言。
     *
     * @throws IllegalStateException 遇到不认识的数据库，启动即失败（不降级、不猜测）
     */
    public static Dialect fromProductName(String productName) {
        if (productName == null) {
            throw new IllegalStateException("无法获取数据库产品名，拒绝启动");
        }
        for (Dialect d : values()) {
            for (String p : d.productNames) {
                if (p.equalsIgnoreCase(productName.trim())) {
                    return d;
                }
            }
        }
        throw new IllegalStateException("不支持的数据库产品: " + productName);
    }

    public boolean isDm() { return this == DM; }
    public boolean isMysql() { return this == MYSQL; }
}
