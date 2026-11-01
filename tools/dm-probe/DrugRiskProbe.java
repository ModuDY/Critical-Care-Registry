import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：{@code patient_advice_execute_drug} 的落库风险检查。
 *
 * <p><b>三件事必须先查清，否则装载会以「整批失败」或「静默留空」收场：</b>
 * <ol>
 *   <li>时间越界：源 {@code create_time} 是 datetime（到 9999），目标列是 TIMESTAMP
 *       （上界 2038-01-19）。{@code stg_advice_execute} 已实测存在 3025 年录入错误，
 *       同一模块的 drug 表很可能也有，而<b>一行越界就会让整批 INSERT 回滚</b>；</li>
 *   <li>{@code drug_dose} 是 varchar，数值解析失败的行有多少——
 *       这些不能当作「无剂量」丢掉，要如实带原值；</li>
 *   <li>{@code liquid_amount} 为 0 或空的比例：浓度折算的分母，为 0 就不能算。</li>
 * </ol>
 *
 * <p>用法：{@code java DrugRiskProbe <A|B>}
 */
public class DrugRiskProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=900000");
        String user = mysql ? DmEnv.myUser() : DmEnv.dmUser();
        String pwd = mysql ? DmEnv.myPwd() : DmEnv.dmPwd();
        String src = mysql ? "zing_icu_db_prod" : "ZING_ICU_DB_PROD";

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            System.out.println("========== " + side + " 院 execute_drug 落库风险 ==========");

            System.out.println("  总行(del_flag=0)=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"));

            System.out.println("  create_time 为空=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0 AND create_time IS NULL"));

            System.out.println("  create_time 超出 2038-01-19=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute_drug"
                            + " WHERE del_flag=0 AND create_time > '2038-01-19 03:14:07'"));

            System.out.println("  create_time 最小值/最大值=" + rows(st,
                    "SELECT MIN(create_time) AS mn, MAX(create_time) AS mx FROM " + src
                            + ".patient_advice_execute_drug WHERE del_flag=0"));

            System.out.println("  drug_dose 为空=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"
                    + " AND (drug_dose IS NULL OR drug_dose='')"));

            System.out.println("  drug_dose 非数值样本=" + rows(st,
                    "SELECT drug_dose, COUNT(*) AS n FROM " + src
                            + ".patient_advice_execute_drug WHERE del_flag=0"
                            + " AND drug_dose IS NOT NULL AND drug_dose<>''"
                            + (mysql ? " AND drug_dose NOT REGEXP '^[0-9]+(\\\\.)?[0-9]*$'"
                                     : " AND drug_dose NOT LIKE '%.%' AND drug_dose NOT LIKE '%0%'")
                            + " GROUP BY drug_dose ORDER BY n DESC"));

            System.out.println("  drug_dose_unit 分布=" + rows(st,
                    "SELECT COALESCE(drug_dose_unit,'(null)') AS u, COUNT(*) AS n FROM " + src
                            + ".patient_advice_execute_drug WHERE del_flag=0"
                            + " GROUP BY drug_dose_unit ORDER BY n DESC"));

            System.out.println("  liquid_amount 为空或 0=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"
                    + " AND (liquid_amount IS NULL OR liquid_amount = 0)"));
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
            int shown = 0;
            while (rs.next() && shown++ < 30) {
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

    private static String trim(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        m = m.replaceAll("\\s+", " ");
        return m.length() > 90 ? m.substring(0, 90) : m;
    }
}
