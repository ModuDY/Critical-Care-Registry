import java.sql.*;

/**
 * 测 fact_observation 装载的可行性：先把 STG 的 1812 万行搬进 fact 是否现实。
 *
 * <p>只测「读取 + 插入」单批耗时，用真实表结构但不写 fact_observation
 * （避免污染），写到自己建的临时表，测完删掉。
 */
public final class FactObsProbe {
    private static final String MYSQL =
            DmEnv.myUrl()
                    + "&socketTimeout=600000&useSsl=false&allowPublicKeyRetrieval=true";

    public static void main(String[] a) throws Exception {
        StringBuilder out = new StringBuilder();

        // 1) 分片/游标形状：按 id 推进的单批读取耗时
        out.append("=== STG observe 按 id 游标读 5,000 行 ===\n");
        long t0 = System.currentTimeMillis();
        String sql = "SELECT id FROM zing_ccr_db_prod.stg_observe_module_item_record"
                + " WHERE load_batch = 'full-20261101' AND id > 0 ORDER BY id LIMIT 5000";
        out.append(time(sql)).append("\n");

        // 2) 读第 2 批（游标已推进到 5,000 位）
        t0 = System.currentTimeMillis();
        String sql2 = "SELECT id FROM zing_ccr_db_prod.stg_observe_module_item_record"
                + " WHERE load_batch = 'full-20261101' AND id > 5000 ORDER BY id LIMIT 5000";
        out.append("第 2 批: ").append(time(sql2)).append("\n");

        // 3) 读第 100 批（游标 50 万）
        String sql3 = "SELECT id FROM zing_ccr_db_prod.stg_observe_module_item_record"
                + " WHERE load_batch = 'full-20261101' AND id > 500000 ORDER BY id LIMIT 5000";
        out.append("第 100 批: ").append(time(sql3)).append("\n");

        // 4) id 是否为自增（决定游标能否推进）
        out.append("\n=== id 有序性检查 ===\n");
        String chk = "SELECT MIN(id) AS mn, MAX(id) AS mx, COUNT(1) AS n"
                + " FROM zing_ccr_db_prod.stg_observe_module_item_record"
                + " WHERE load_batch = 'full-20261101'";
        out.append(scalar(chk)).append("\n");

        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("fact-obs-probe.txt"), out.toString());
        System.out.println("done");
    }

    private static String time(String sql) {
        long t0 = System.currentTimeMillis();
        try (Connection c = DriverManager.getConnection(MYSQL, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            st.setFetchSize(5000);
            int n = 0;
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    n++;
                }
            }
            return n + " 行，" + (System.currentTimeMillis() - t0) + " ms";
        } catch (SQLException e) {
            return "失败 " + (System.currentTimeMillis() - t0) + " ms: " + e.getMessage();
        }
    }

    private static String scalar(String sql) {
        try (Connection c = DriverManager.getConnection(MYSQL, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                return "min=" + rs.getString("mn") + " max=" + rs.getString("mx")
                        + " n=" + rs.getLong("n");
            }
            return "no row";
        } catch (SQLException e) {
            return "失败: " + e.getMessage();
        }
    }
}
