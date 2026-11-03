package com.ccr.web;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 页面查询层的方言 SQL 助手。
 *
 * <p><b>为什么必须有这个类：</b>本系统声称支持 MySQL/MariaDB（A 院）与 DM8（B 院）
 * 双方言（{@code Dialect} 枚举、{@code StartupVerifier} 的方言判定都在），
 * 但查询层曾只在单侧写死——首页趋势写 {@code DATE_FORMAT + LIMIT}、
 * 队列检索末尾拼 {@code LIMIT}、变量字典也拼 {@code LIMIT}，
 * 每一处都会在 B 院 DM8 上直接 SQL 报错。而 B 院才是默认部署目标之一，
 * 「一个院能用、另一个院页面全白」等于没做。
 *
 * <p><b>这类 SQL 不该靠「事后发现哪条挂了再补」：</b>所有页面查询入口集中在这一个类里
 * 取 SQL，方言判断也只认 {@code getDatabaseProductName()}——与 {@code Dialect}
 * 保持同一依据，避免「有的路径按产品名判断、有的路径按库名猜」。
 *
 * <p><b>只暴露查询层需要的形态，不试图抽象所有 SQL：</b>
 * 越通用越容易变成「每个新方法都要同时兼容两种方言」的负担，
 * 这里只固化「按月聚合 / 限 N 行」这两个页面侧反复出现的模式。
 */
public final class QueryDialect {

    private QueryDialect() {
    }

    /**
     * 取 {@code dim_stay} 按月聚合的近 N 个月入科人次。
     * <p>MySQL: {@code DATE_FORMAT} + {@code LIMIT}；DM8: {@code TO_CHAR} + {@code ROWNUM}。
     */
    public static String monthlyStayCount(String db, int months, boolean mysql) {
        if (mysql) {
            return "SELECT ym, n FROM ("
                    + " SELECT DATE_FORMAT(in_depart_time, '%Y-%m') AS ym, COUNT(*) AS n"
                    + " FROM " + db + ".dim_stay WHERE del_flag = '0'"
                    + " AND in_depart_time IS NOT NULL"
                    + " GROUP BY DATE_FORMAT(in_depart_time, '%Y-%m')"
                    + " ORDER BY ym DESC LIMIT " + months + ") t ORDER BY ym";
        }
        return "SELECT ym, n FROM ("
                + " SELECT ym, n FROM ("
                + " SELECT TO_CHAR(in_depart_time, 'YYYY-MM') AS ym, COUNT(*) AS n"
                + " FROM " + db + ".dim_stay WHERE del_flag = '0'"
                + " AND in_depart_time IS NOT NULL"
                + " GROUP BY TO_CHAR(in_depart_time, 'YYYY-MM')"
                + " ORDER BY ym DESC) WHERE ROWNUM <= " + months
                + ") t ORDER BY ym";
    }

    /**
     * 给已经带 {@code ORDER BY} 的 SELECT 追加「最多取 N 行」。
     * <p>MySQL: {@code ... ORDER BY x LIMIT N}；DM8: 外层包 {@code ROWNUM}。
     * DM8 的 {@code ROWNUM} 只能出现在 WHERE 子句，不能跟在 ORDER BY 后面，
     * 所以必须包一层，而不是改原 SQL。
     */
    public static String limit(String selectWithOrderBy, int n, boolean mysql) {
        if (mysql) {
            return selectWithOrderBy + " LIMIT " + n;
        }
        return "SELECT * FROM (" + selectWithOrderBy + ") WHERE ROWNUM <= " + n;
    }

    /**
     * 由连接元数据判定是否 MySQL 系（MariaDB/MySQL）。
     * <p>与 {@code Dialect} 同一依据：{@code getDatabaseProductName()}。
     * 取不到元数据时按 MySQL 处理——此时页面本来就会因拿不到连接而失败，
     * 方言猜错的代价远小于「连不上库却给出错误方言的报错」。
     */
    public static boolean isMysql(Connection c) {
        try {
            String product = c.getMetaData().getDatabaseProductName();
            return product != null
                    && (product.toLowerCase().contains("mysql")
                    || product.toLowerCase().contains("mariadb"));
        } catch (SQLException e) {
            return true;
        }
    }
}
