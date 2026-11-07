import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：源库三项 LIS 的时间边界（轻量版）。
 *
 * <p><b>为什么不能用 COUNT(*)：</b>{@code patient_info_lis_item} 实测 8,125 万行，
 * 上一次带 {@code COUNT(*)} 的版本跑到 7 分钟被杀。{@code idx_pili_lic_ct
 * (lis_item_code, check_time)} 只覆盖 {@code MIN/MAX}，因此本版一条 {@code COUNT}
 * 都不做，全部用「索引区间里有没有行 + 边界值」来回答同一个问题。
 *
 * <p>要回答的只有一件事：<b>血小板在 2025-10 之前，源库里到底有没有数据。</b>
 * 有 → 我们没抽全（工程缺陷）；没有 → 数据现状（派生层无能为力）。
 */
public class LisSourceCheck2 {

    private static final String ICU_DB = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("/?", "/" + ICU_DB + "?")
                .replace("socketTimeout=15000", "socketTimeout=600000");
        try (PrintWriter out = new PrintWriter("lis-source-check2.txt", StandardCharsets.UTF_8);
             Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {

            section(out, "1. 血小板 502227：2025-10-01 之前有没有行（有则说明是我们漏抽）");
            ex(out, c, "SELECT COUNT(*) AS cnt FROM " + ICU_DB + ".patient_info_lis_item"
                    + " WHERE lis_item_code='502227' AND check_time < '2025-10-01'"
                    + " AND check_time >= '2024-10-01' LIMIT 1", true);

            section(out, "2. 血小板 502227：全库最早的一行是什么时候");
            ex(out, c, "SELECT MIN(check_time) AS t_min FROM " + ICU_DB
                    + ".patient_info_lis_item WHERE lis_item_code='502227'");

            section(out, "3. 胆红素 502330：2025-05-17 之后有没有行");
            ex(out, c, "SELECT MIN(check_time) AS t_min_after FROM " + ICU_DB
                    + ".patient_info_lis_item WHERE lis_item_code='502330'"
                    + " AND check_time > '2025-05-17'");

            section(out, "4. 胆红素 502330：全库最晚的一行");
            ex(out, c, "SELECT MAX(check_time) AS t_max FROM " + ICU_DB
                    + ".patient_info_lis_item WHERE lis_item_code='502330'");

            section(out, "5. 肌酐 502338：全库最早/最晚（对照组，它是连续的）");
            ex(out, c, "SELECT MIN(check_time) AS t_min FROM " + ICU_DB
                    + ".patient_info_lis_item WHERE lis_item_code='502338'");
            ex(out, c, "SELECT MAX(check_time) AS t_max FROM " + ICU_DB
                    + ".patient_info_lis_item WHERE lis_item_code='502338'");

            section(out, "6. 三项目录本身是否都在源表出现（排除编码写错）");
            ex(out, c, "SELECT lis_item_code, lis_item_name FROM " + ICU_DB
                    + ".patient_info_lis_item WHERE lis_item_code IN ('502227','502330','502338')"
                    + " AND check_time >= '2025-01-01' LIMIT 6", true);
        }
        System.out.println("done -> lis-source-check2.txt");
    }

    private static void section(PrintWriter out, String s) {
        out.println("\n########## " + s);
    }

    private static void ex(PrintWriter out, Connection c, String sql) {
        ex(out, c, sql, false);
    }

    private static void ex(PrintWriter out, Connection c, String sql, boolean limited) {
        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(120);
            try (ResultSet rs = st.executeQuery(sql)) {
                var md = rs.getMetaData();
                int n = md.getColumnCount();
                StringBuilder head = new StringBuilder("  ");
                for (int i = 1; i <= n; i++) {
                    head.append(String.format("%-24s", md.getColumnLabel(i)));
                }
                out.println(head);
                int rowCount = 0;
                while (rs.next()) {
                    StringBuilder line = new StringBuilder("  ");
                    for (int i = 1; i <= n; i++) {
                        String v = rs.getString(i);
                        line.append(String.format("%-24s", v == null ? "<null>" : v));
                    }
                    out.println(line);
                    if (++rowCount > 20) {
                        out.println("  ... (truncated)");
                        break;
                    }
                }
                if (rowCount == 0) {
                    out.println("  (no rows)");
                }
            }
            out.flush();
        } catch (Exception e) {
            out.println("  FAILED: " + e.getMessage());
            out.flush();
        }
    }
}
