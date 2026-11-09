import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读探针：023 的两列是否已经落在 A 院库里。
 *
 * <p>先查再加，是因为 {@code ALTER TABLE ... ADD COLUMN} 不幂等：
 * 重复执行会报 Duplicate column，而 {@link SqlApply} 把单条失败记进日志后继续，
 * 看到 FAIL 的人未必分得清"本来就加过了"和"权限不够"。
 */
public class BatchColCheck {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[] TABLES = {"research_dataset", "research_dataset_manifest"};

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(
                DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {

            System.out.println("=== snapshot_batch 列现状（" + DB + "）");
            int found = 0;
            for (String t : TABLES) {
                String sql = "SELECT COUNT(*) FROM information_schema.columns"
                        + " WHERE table_schema = '" + DB + "'"
                        + " AND table_name = '" + t + "'"
                        + " AND column_name = 'snapshot_batch'";
                try (ResultSet rs = st.executeQuery(sql)) {
                    rs.next();
                    boolean has = rs.getInt(1) > 0;
                    if (has) {
                        found++;
                    }
                    System.out.printf("  %-28s %s%n", t, has ? "已有" : "缺失");
                }
            }
            System.out.println(found == TABLES.length ? "-> 两列都在，023 已被执行过"
                    : found == 0 ? "-> 两列都缺，需要执行 023"
                    : "-> 只加了一半，需人工核对（这正是 023 注释里说的分叉状态）");

            System.out.println("\n=== 两张表的行数（确认加列影响面）");
            for (String t : TABLES) {
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t)) {
                    rs.next();
                    System.out.printf("  %-28s %s%n", t, rs.getLong(1));
                }
            }

            // 老数据集的 snapshot_batch 必然是 NULL（023 之前建的，没人写过这一列）。
            // 这不是 bug，但会让人误以为改造已完成：出包侧读到 NULL 会退回
            // 跨批取 MAX，也就是改造前的口径。必须重建一次才会真正钉住。
            if (found == TABLES.length) {
                System.out.println("\n=== 现有数据集的快照批次");
                try (ResultSet rs = st.executeQuery(
                        "SELECT dataset_code, table_name, build_status, row_count,"
                                + " IFNULL(snapshot_batch, '<NULL>')"
                                + " FROM " + DB + ".research_dataset"
                                + " WHERE del_flag = '0' ORDER BY dataset_code")) {
                    while (rs.next()) {
                        System.out.printf("  %-22s %-40s %-8s n=%-6s batch=%s%n",
                                rs.getString(1), rs.getString(2), rs.getString(3),
                                rs.getString(4), rs.getString(5));
                    }
                }
                System.out.println("  （batch=<NULL> 表示这份数据集按旧口径读：跨批取 MAX）");
            }
        }
    }
}
