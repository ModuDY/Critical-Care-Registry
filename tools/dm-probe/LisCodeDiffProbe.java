import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核查 B 院 LIS 为何在 SOFA 三个 code 的取数范围内是 0 行。
 *
 * <p><b>为什么必须查：</b>全量抽取后 A 院 LIS 失败（另因），而 B 院 LIS 报
 * 「对账通过 0 = 0；范围外 22,825,989 行」——范围外 2,282 万说明表里有数据，
 * 但 {@code lis_item_code IN ('502227','502330','502338')} 在
 * {@code check_time >= '2024-10-01'} 下<b>一行都没有</b>。
 *
 * <p>A 院这三个 code 是实测确认的（血小板/总胆红素/肌酐）。B 院若一个都没有，
 * 只有两种可能：编码体系不同，或该院 LIS 项目编码整体是另一套。
 * 若不查清就上线，B 院的 fact_lab 会以「对账平衡」的姿态永久为空——
 * SOFA 的凝血/肝/肾三项全部缺失，而不报任何错。
 *
 * <p>只发 SELECT。
 */
public class LisCodeDiffProbe {

    private static final String SRC = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        System.out.println("########## A 院 MariaDB ##########");
        diff(DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        System.out.println();
        System.out.println("########## B 院 达梦 ##########");
        diff(DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void diff(String url, String user, String pwd) {
        String longUrl = url.replace("socketTimeout=15000", "socketTimeout=600000");
        try (Connection c = DriverManager.getConnection(longUrl, user, pwd);
             Statement st = c.createStatement()) {

            p(st, "LIS 总行数            ", "SELECT COUNT(*) FROM " + SRC + ".patient_info_lis_item");
            p(st, "check_time 范围       ", "SELECT CONCAT(MIN(check_time),' ~ ',MAX(check_time))"
                    + " FROM " + SRC + ".patient_info_lis_item");
            p(st, "distinct lis_item_code", "SELECT COUNT(DISTINCT lis_item_code) FROM "
                    + SRC + ".patient_info_lis_item");

            System.out.println("  -- SOFA 三项在 A 院用的 code 在 B 院是否有 --");
            for (String code : new String[]{"502227", "502330", "502338"}) {
                p(st, "  code " + code + " 全表行数   ",
                        "SELECT COUNT(*) FROM " + SRC + ".patient_info_lis_item"
                                + " WHERE lis_item_code = '" + code + "'");
            }

            System.out.println("  -- 按名称找（用于确认 B 院实际用哪个 code）--");
            nameLookup(st, "血小板");
            nameLookup(st, "胆红素");
            nameLookup(st, "肌酐");
        } catch (Exception e) {
            System.out.println("  【失败】" + one(e));
        }
    }

    /** 按名称模糊找 code —— 只用于人工比对，不作为取数依据 */
    private static void nameLookup(Statement st, String keyword) {
        String sql = "SELECT lis_item_code, lis_item_name, COUNT(*) c"
                + " FROM " + SRC + ".patient_info_lis_item"
                + " WHERE lis_item_name LIKE '%" + keyword + "%'"
                + " GROUP BY lis_item_code, lis_item_name ORDER BY c DESC LIMIT 6";
        try {
            st.setQueryTimeout(180);
            try (ResultSet rs = st.executeQuery(sql)) {
                boolean any = false;
                while (rs.next()) {
                    any = true;
                    System.out.println("     " + keyword + "  → code=" + rs.getString(1)
                            + "  name=" + rs.getString(2) + "  行数=" + rs.getLong(3));
                }
                if (!any) {
                    System.out.println("     " + keyword + "  → 无匹配（该院可能不用这个名称）");
                }
            }
        } catch (Exception e) {
            System.out.println("     " + keyword + "  → 查询失败：" + one(e));
        }
    }

    private static void p(Statement st, String label, String sql) {
        try {
            st.setQueryTimeout(300);
            try (ResultSet rs = st.executeQuery(sql)) {
                System.out.println("  " + label + " = " + (rs.next() ? rs.getString(1) : "null"));
            }
        } catch (Exception e) {
            System.out.println("  " + label + " 【失败】" + one(e));
        }
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 70 ? s.substring(0, 70) : s;
    }
}
