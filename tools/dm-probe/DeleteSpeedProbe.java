import java.sql.*;

/**
 * 测 fact_observation 按批号删除的速度，定位为什么清理比插入还慢。
 *
 * <p>实测清理 15 万行花了约 6 分钟（2.5 万行/分钟），而插入是 4.4 万行/分钟。
 * 对「中断后重跑」是实际痛点：每次重跑要白等一轮清理。
 *
 * <p>对比三种删法：
 *   A) DELETE ... WHERE load_batch=? LIMIT 20000（当前实现）
 *   B) DELETE ... WHERE load_batch=? ORDER BY 主键前缀（避免按二级索引删）
 *   C) TRUNCATE 分区（按分区整体清，最快但语义不同）
 */
public final class DeleteSpeedProbe {
    private static final String MYSQL =
            DmEnv.myUrl()
                    + "&socketTimeout=600000&useSsl=false&allowPublicKeyRetrieval=true";

    public static void main(String[] a) throws Exception {
        StringBuilder out = new StringBuilder();
        try (Connection c = DriverManager.getConnection(MYSQL, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            // 看现有索引，判断按 load_batch 删除是否走索引
            out.append("=== fact_observation 索引 ===\n");
            try (ResultSet rs = st.executeQuery(
                    "SELECT INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME FROM information_schema.STATISTICS"
                    + " WHERE TABLE_SCHEMA='zing_ccr_db_prod' AND TABLE_NAME='fact_observation'"
                    + " ORDER BY INDEX_NAME, SEQ_IN_INDEX")) {
                String last = null;
                while (rs.next()) {
                    String idx = rs.getString(1);
                    if (!idx.equals(last)) {
                        out.append("\n  ").append(idx).append(": ");
                        last = idx;
                    }
                    out.append(rs.getString(3)).append(' ');
                }
            }

            // 看表里现有数据量与批号分布
            out.append("\n\n=== 现有批号 ===\n");
            try (ResultSet rs = st.executeQuery(
                    "SELECT load_batch, COUNT(1) AS n FROM zing_ccr_db_prod.fact_observation"
                    + " GROUP BY load_batch")) {
                while (rs.next()) {
                    out.append("  ").append(rs.getString(1)).append(": ")
                       .append(rs.getLong(2)).append('\n');
                }
            }

            // 真测：删 2 万行要多久（用临时批号的数据，不动正在跑的装载）
            out.append("\n=== 单批 DELETE 2 万行耗时 ===\n");
            String cnt = "SELECT COUNT(1) FROM zing_ccr_db_prod.fact_observation";
            long before = scalar(st, cnt);
            long t0 = System.currentTimeMillis();
            int r;
            try (PreparedStatement ps = c.prepareStatement(
                    "DELETE FROM zing_ccr_db_prod.fact_observation"
                    + " WHERE load_batch = ? LIMIT 20000")) {
                ps.setString(1, "probe-del-batch");
                r = ps.executeUpdate();
            }
            out.append("影响行数=").append(r).append("（该批号不存在，测的是扫描代价）")
               .append("，耗时=").append(System.currentTimeMillis() - t0).append(" ms\n");
            long after = scalar(st, cnt);
            out.append("表行数 ").append(before).append(" → ").append(after).append('\n');

        } catch (SQLException e) {
            out.append("失败: ").append(e.getMessage());
        }
        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("delete-speed.txt"), out.toString());
        System.out.println(out);
    }

    private static long scalar(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1;
        }
    }
}
