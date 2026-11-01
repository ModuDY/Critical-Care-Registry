import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：{@code patient_advice_execute} 全量与 {@code patient_advice} 的关联覆盖率。
 *
 * <p>前一支探针已验证「{@code execute.group_id} → {@code advice.group_id}」对血管活性药
 * 命中 23,374/24,112（97%），而 {@code advice.id} 命中 0——方案里那句「不通过
 * {@code patient_advice.id} 错连」得到了实测印证。但那只是血管活性药子集。
 *
 * <p>本探针数全量覆盖率，用来决定 {@code fact_medication} 里
 * {@code drug_code / drug_dose} 两列该不该「有就填、没有留空」还是整体判不合格。
 *
 * <p>用法：{@code java AdviceCoverageProbe <A|B>}
 */
public class AdviceCoverageProbe {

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
            System.out.println("========== " + side + " 院 execute -> advice 覆盖率 ==========");

            System.out.println("  execute.del_flag=0 总数="
                    + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute WHERE del_flag=0"));

            System.out.println("  execute 中 group_id 非空="
                    + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute WHERE del_flag=0 AND group_id IS NOT NULL"
                    + " AND group_id <> ''"));

            // 用半连接（EXISTS）而不是 JOIN + COUNT(DISTINCT)，后者在 700 万行上会超时
            System.out.println("  group_id 能在 advice 里找到="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                    + " WHERE e.del_flag=0 AND e.group_id IS NOT NULL AND e.group_id <> ''"
                    + " AND EXISTS (SELECT 1 FROM " + src + ".patient_advice a"
                    + " WHERE a.group_id = e.group_id)"));

            System.out.println("  drug_code 可得的 exec 行="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                    + " WHERE e.del_flag=0 AND EXISTS (SELECT 1 FROM " + src
                    + ".patient_advice a WHERE a.group_id = e.group_id"
                    + " AND a.drug_code IS NOT NULL AND a.drug_code <> '')"));

            System.out.println("  drug_dose 可得的 exec 行="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                    + " WHERE e.del_flag=0 AND EXISTS (SELECT 1 FROM " + src
                    + ".patient_advice a WHERE a.group_id = e.group_id"
                    + " AND a.drug_dose IS NOT NULL)"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            m = m.replaceAll("\\s+", " ");
            return "ERR " + (m.length() > 100 ? m.substring(0, 100) : m);
        }
    }
}
