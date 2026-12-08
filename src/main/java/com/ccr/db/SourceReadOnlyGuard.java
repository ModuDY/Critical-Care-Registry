package com.ccr.db;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 源库连接的只读强制与验证。
 * <p>
 * <b>为什么需要这个类：</b>部署允许用超级账号（DM 的 {@code SYSDBA}、MySQL 的 {@code root}）
 * 连接源库。超级账号在数据库层面没有任何限制，唯一的保护就是应用自己把连接钉成只读。
 * 实测发现两个驱动的行为并不一致，只写 {@code HikariConfig.setReadOnly(true)} 是不够的：
 *
 * <table>
 *   <tr><th>驱动</th><th>{@code setReadOnly(true)}</th><th>{@code SET SESSION TRANSACTION READ ONLY}</th></tr>
 *   <tr><td>DM 8.1.4.80</td><td><b>生效</b>，UPDATE 被 -6506 拒绝</td><td>不支持该语法（-2007 语法分析出错）</td></tr>
 *   <tr><td>MariaDB 10.5.6</td><td><b>不生效</b>，UPDATE 照常执行（只改客户端标志，不下发服务器）</td><td>生效，UPDATE 被 1792 拒绝，autocommit 下同样拦截</td></tr>
 * </table>
 *
 * 所以必须按方言分叉，且<b>建池后立刻验证</b>，不能假设配置已生效。
 *
 * <p><b>为什么验证不能靠 {@code isReadOnly()}：</b>MariaDB 上该调用返回 {@code true}
 * 而写入照样成功，这个标志只反映客户端属性。可执行证据只能用服务端状态：
 * DM 查 {@code V$SESSIONS.RDONLY}，MariaDB 查 {@code @@tx_read_only}。
 */
public final class SourceReadOnlyGuard {

    /** MariaDB 会话级只读语句；实测 autocommit=true 下同样拦截写入 */
    static final String MYSQL_SESSION_READ_ONLY = "SET SESSION TRANSACTION READ ONLY";

    /** DM：查当前会话是否只读；实测 setReadOnly(true) 后由 N 变 Y */
    static final String DM_RDONLY_QUERY =
            "SELECT RDONLY FROM V$SESSIONS WHERE SESS_ID = SESSID()";

    /** MariaDB：会话只读标志；实测 setReadOnly 后仍为 0，须显式下发语句才置 1 */
    static final String MYSQL_TX_READ_ONLY_QUERY = "SELECT @@tx_read_only";

    private SourceReadOnlyGuard() {
    }

    /**
     * 建池时需要的初始化语句；{@code null} 表示该方言无需额外下发。
     * <p>
     * <b>为什么按 URL 判断而不是按 {@link com.ccr.dialect.Dialect}：</b>建池发生在启动自检之前，
     * 此时还没连库、拿不到 {@code DatabaseMetaData.getDatabaseProductName()}。
     * 而项目的方言铁律是「只认元数据、禁用探测 SQL」——这里也不破例：
     * URL 是纯配置，判断它不需要连库，也不会被「MySQL 兼容模式」误导。
     * <p>
     * DM 返回 null：它的只读由 {@code HikariConfig.setReadOnly(true)} 交给驱动处理，
     * 实测有效，无需额外语句（DM 也不支持 {@code SET SESSION TRANSACTION READ ONLY}）。
     *
     * @param url JDBC URL
     * @return 需要执行的初始化 SQL，或 null
     */
    public static String initSqlFor(String url) {
        return isMysqlUrl(url) ? MYSQL_SESSION_READ_ONLY : null;
    }

    private static boolean isMysqlUrl(String url) {
        if (url == null) {
            return false;
        }
        String u = url.toLowerCase(java.util.Locale.ROOT);
        return u.startsWith("jdbc:mysql:") || u.startsWith("jdbc:mariadb:");
    }

    /**
     * 用服务端状态验证连接确实只读。
     * <p>
     * <b>这是本类存在的核心。</b>建池时的只读配置可能因为驱动版本差异而不生效，
     * 那种情况下应用会「看起来只读、实际可写」，直到某天一条误发的 UPDATE
     * 改掉生产数据才被发现。所以建池后必须拿一次真实的服务端读数。
     * <p>
     * <b>查不到不等于通过。</b>V$SESSIONS 需要一定权限，若查询失败本方法抛出异常，
     * 由调用方拒绝建池——「证明不了只读」和「证明只是只读」是两件事，
     * 用超级账号连生产库时不能把前者当后者。
     *
     * @return 服务端是否处于只读状态
     * @throws SQLException 查询失败（无法证明只读，按不通过处理）
     */
    public static boolean verify(Connection conn, boolean isMysql) throws SQLException {
        String sql = isMysql ? MYSQL_TX_READ_ONLY_QUERY : DM_RDONLY_QUERY;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            if (!rs.next()) {
                return false;
            }
            String v = rs.getString(1);
            if (v == null) {
                return false;
            }
            return "1".equals(v.trim()) || "Y".equalsIgnoreCase(v.trim());
        }
    }
}
