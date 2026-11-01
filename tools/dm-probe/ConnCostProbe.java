import java.sql.*;

/**
 * 测「每批新建连接」的成本，验证它是装载慢 3.5 倍的主因。
 *
 * <p>装载器每批读、写各建一条新连接（这是为了避开服务端切断长连接，
 * 那是有实测依据的必要设计）。但 1812 万行 ÷ 5,000 = 3,625 批，
 * 共 7,250 次建连 —— 若每次 200ms，光建连就吃掉 24 分钟。
 *
 * <p>实测：不建连接（复用）vs 每批新建，各跑 20 批。
 */
public final class ConnCostProbe {
    public static void main(String[] a) throws Exception {
        StringBuilder out = new StringBuilder();

        // 1) 纯建连成本
        long t0 = System.currentTimeMillis();
        int rounds = 20;
        for (int i = 0; i < rounds; i++) {
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                // 什么都不做，只建连
            }
        }
        long perConn = (System.currentTimeMillis() - t0) / rounds;
        out.append("建连成本: ").append(perConn).append(" ms/次\n");
        out.append("3,625 批 × 2 次 = 7,250 次建连 → ")
           .append(Math.round(7250 * perConn / 1000.0)).append(" 秒 ≈ ")
           .append(String.format("%.1f", 7250 * perConn / 1000.0 / 60)).append(" 分钟\n\n");

        // 2) 建连 + 一次简单查询的真实成本
        t0 = System.currentTimeMillis();
        for (int i = 0; i < rounds; i++) {
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
                 Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id FROM zing_ccr_db_prod.stg_observe_module_item_record"
                         + " WHERE load_batch='full-20261101' AND id > "
                         + (i * 5000) + " ORDER BY id LIMIT 5000")) {
                int n = 0;
                while (rs.next()) {
                    n++;
                }
            }
        }
        long perRead = (System.currentTimeMillis() - t0) / rounds;
        out.append("建连+读 5,000 行: ").append(perRead).append(" ms/批\n");
        out.append("3,625 批读取总计 ≈ ")
           .append(String.format("%.1f", 3625 * perRead / 1000.0 / 60)).append(" 分钟\n");

        java.nio.file.Files.writeString(
                java.nio.file.Paths.get("conn-cost.txt"), out.toString());
        System.out.println(out);
    }
}
