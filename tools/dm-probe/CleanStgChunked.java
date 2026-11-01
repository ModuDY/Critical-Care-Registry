import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

/**
 * 分块清理 A 院 stg_* 里的探针残留。
 *
 * <p><b>为什么分块 + 每批新连接 + 长 socketTimeout：</b>单条 DELETE 删几百万行会跑
 * 十几分钟，而站点 URL 带 {@code socketTimeout=15000}——那条连接会在删完之前
 * 就被客户端判超时断开（实测正因如此，上一版一次性 DELETE 有三张表直接报
 * {@code Socket timeout}，一行都没删掉）。
 *
 * <p>只按测试前缀删，不碰真实批次。
 */
public class CleanStgChunked {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[] TABLES = {
            "stg_observe_module_item_record", "stg_io_module_item_record",
            "stg_measure_module_item_record", "stg_crrt_module_item_record",
            "stg_ecmo_module_item_record", "stg_abs_record_item",
            "stg_patient_info_lis_item", "stg_patient_info",
            "stg_advice_execute", "stg_tube_record", "stg_doc_record_score"
    };

    private static final String[] PREFIXES = {
            "e2e_", "slow_", "tx_", "bt_", "st_", "ex_", "probe_", "smoke_"
    };

    private static final int CHUNK = 20000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");

        for (String t : TABLES) {
            long total = 0;
            while (true) {
                int n = deleteChunk(url, t);
                total += n;
                if (n < CHUNK) {
                    break;
                }
            }
            if (total > 0) {
                System.out.println("  " + t + " deleted " + total);
            }
        }

        System.out.println("--- 清理后 ---");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            for (String t : TABLES) {
                try (var rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t)) {
                    long n = rs.next() ? rs.getLong(1) : -1;
                    if (n != 0) {
                        System.out.println("  " + t + " = " + n);
                    }
                }
            }
            System.out.println("  其余为 0");
        }
    }

    private static int deleteChunk(String url, String table) throws Exception {
        StringBuilder where = new StringBuilder();
        for (String p : PREFIXES) {
            if (where.length() > 0) {
                where.append(" OR ");
            }
            where.append("load_batch LIKE '").append(p).append("%'");
        }
        String sql = "DELETE FROM " + DB + "." + table + " WHERE " + where + " LIMIT " + CHUNK;
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            return st.executeUpdate(sql);
        }
    }
}
