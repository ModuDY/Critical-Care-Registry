import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：{@code patient_advice} 自身的剂量列填充率（不做 JOIN，避免超时）。
 *
 * <p>前一支探针已确认 {@code execute.group_id} 全量能命中 {@code advice.group_id}
 * （1,056,850/1,056,850），但带 EXISTS 的计数会超时。这里只数 advice 表本身，
 * 用来回答「{@code drug_code / drug_dose} 到底有多少行有值」——
 * 决定 {@code fact_medication} 的这两列是「大部分有值」还是「大部分为空」。
 *
 * <p>用法：{@code java AdviceDoseProbe <A|B>}
 */
public class AdviceDoseProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=600000");
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        String src = mysql ? "zing_icu_db_prod" : "ZING_ICU_DB_PROD";

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            System.out.println("========== " + side + " 院 patient_advice 剂量列 ==========");
            System.out.println("  advice.del_flag=0 总数="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice WHERE del_flag=0"));
            System.out.println("  drug_code 非空="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice"
                    + " WHERE del_flag=0 AND drug_code IS NOT NULL AND drug_code <> ''"));
            System.out.println("  drug_dose 非空="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice"
                    + " WHERE del_flag=0 AND drug_dose IS NOT NULL"));
            System.out.println("  drug_dose_unit 非空="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice"
                    + " WHERE del_flag=0 AND drug_dose_unit IS NOT NULL"
                    + " AND drug_dose_unit <> ''"));
            System.out.println("  vaso 行 drug_code 非空="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice"
                    + " WHERE del_flag=0 AND (name LIKE '%去甲%' OR name LIKE '%肾上腺素%'"
                    + " OR name LIKE '%多巴胺%' OR name LIKE '%多巴酚丁胺%')"
                    + " AND drug_code IS NOT NULL AND drug_code <> ''"));
            System.out.println("  vaso 行 drug_dose 非空="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice"
                    + " WHERE del_flag=0 AND (name LIKE '%去甲%' OR name LIKE '%肾上腺素%'"
                    + " OR name LIKE '%多巴胺%' OR name LIKE '%多巴酚丁胺%')"
                    + " AND drug_dose IS NOT NULL"));
            System.out.println("  drug_dose_unit 分布="
                    + rows(st, "SELECT COALESCE(drug_dose_unit,'(null)') AS u, COUNT(*) AS n"
                    + " FROM " + src + ".patient_advice WHERE del_flag=0"
                    + " GROUP BY drug_dose_unit ORDER BY n DESC"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            m = m.replaceAll("\\s+", " ");
            return "ERR " + (m.length() > 90 ? m.substring(0, 90) : m);
        }
    }

    private static String rows(Statement st, String sql) {
        StringBuilder sb = new StringBuilder();
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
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
            return "ERR";
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }
}
