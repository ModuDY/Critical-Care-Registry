import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：{@code config_drug} 里 {@code drug_code} 的重复形态。
 *
 * <p><b>为什么必须先量化再决定去重策略：</b>字典同步在去空格后报了重复，
 * 但「重复」有多种成因，处理方式完全不同：
 * <ul>
 *   <li>同一药品的多条记录仅因 {@code del_flag} 不同（作废与有效并存）
 *       → 只保留有效那条即可，属正常；</li>
 *   <li>同一编码对应<b>不同规格/不同单位</b>（如 1mg 与 5mg 两支）
 *       → 强行取一条会让剂量含义错误，必须保留差异或整体不入维度；</li>
 *   <li>纯脏数据（同码同名同单位）→ 取任意一条，但要记录数量。</li>
 * </ul>
 *
 * <p>用法：{@code java DrugDictDupProbe <A|B>}
 */
public class DrugDictDupProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        boolean mysql = "A".equals(side);
        String src = mysql ? "zing_icu_db_prod" : "ZING_ICU_DB_PROD";
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=600000");

        try (Connection c = DriverManager.getConnection(url,
                mysql ? DmEnv.myUser() : DmEnv.dmUser(),
                mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            System.out.println("========== " + side + " 院 config_drug 重复形态 ==========");

            System.out.println("  总行数=" + one(st, "SELECT COUNT(*) FROM " + src + ".config_drug"));
            System.out.println("  distinct drug_code=" + one(st,
                    "SELECT COUNT(DISTINCT drug_code) FROM " + src + ".config_drug"));
            System.out.println("  del_flag=0 行数=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".config_drug WHERE del_flag='0'"));
            System.out.println("  del_flag=0 的 distinct drug_code=" + one(st,
                    "SELECT COUNT(DISTINCT drug_code) FROM " + src
                            + ".config_drug WHERE del_flag='0'"));

            System.out.println("  每个 code 的行数分布=" + rows(st,
                    "SELECT cnt, COUNT(*) AS codes FROM (SELECT drug_code, COUNT(*) AS cnt"
                            + " FROM " + src + ".config_drug WHERE del_flag='0'"
                            + " GROUP BY drug_code) t GROUP BY cnt ORDER BY cnt"));

            System.out.println("  重复 code 的差异化程度（同码不同 unit_code 的个数）=" + rows(st,
                    "SELECT units, COUNT(*) AS codes FROM (SELECT drug_code,"
                            + " COUNT(DISTINCT unit_code) AS units FROM " + src
                            + ".config_drug WHERE del_flag='0' GROUP BY drug_code) t"
                            + " GROUP BY units ORDER BY units"));

            System.out.println("  -- 重复 code 样本（看是否同码不同规格）--");
            dump(st, "SELECT drug_code, drug_name, unit_code, dose, spec, del_flag"
                    + " FROM " + src + ".config_drug WHERE drug_code IN ("
                    + " SELECT drug_code FROM (SELECT drug_code, COUNT(*) AS cnt FROM " + src
                    + ".config_drug WHERE del_flag='0' GROUP BY drug_code) t"
                    + " WHERE cnt > 1 LIMIT 3)"
                    + " ORDER BY drug_code");
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            return "ERR " + trim(e);
        }
    }

    private static String rows(Statement st, String sql) {
        StringBuilder sb = new StringBuilder();
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            int shown = 0;
            while (rs.next() && shown++ < 15) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        sb.append("=");
                    }
                    sb.append(rs.getString(i));
                }
            }
        } catch (Exception e) {
            return "ERR " + trim(e);
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }

    private static void dump(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder("    ");
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        sb.append(" | ");
                    }
                    String v = rs.getString(i);
                    sb.append(v == null ? "null" : v.replaceAll("[\\r\\n]+", " "));
                }
                System.out.println(sb);
            }
        } catch (Exception e) {
            System.out.println("    ERR " + trim(e));
        }
    }

    private static String trim(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        m = m.replaceAll("\\s+", " ");
        return m.length() > 100 ? m.substring(0, 100) : m;
    }
}
