import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：{@code patient_advice_execute_drug} 的索引 + 血管活性药 scope 耗时。
 *
 * <p><b>为什么这一步决定 fact_medication 的抽取形状：</b>
 * drug 表 184 万行、execute 表 106 万行，两者要按 {@code execute_id} 关联。
 * 若 drug 表没有 {@code execute_id} 索引，JOIN 会退化成两次全表扫；
 * 若药名过滤（{@code drug_name LIKE '%去甲%'}）很慢，STG 抽取也不能带它。
 *
 * <p>用法：{@code java DrugScopeTimingProbe <A|B>}
 */
public class DrugScopeTimingProbe {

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

        String vaso = " (d.drug_name LIKE '%去甲%' OR d.drug_name LIKE '%肾上腺素%'"
                + " OR d.drug_name LIKE '%多巴胺%' OR d.drug_name LIKE '%多巴酚丁胺%')";

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(880);

            System.out.println("========== " + side + " 院 execute_drug 索引 ==========");
            String idxSql = mysql
                    ? "SELECT INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)"
                    + " AS cols FROM information_schema.STATISTICS WHERE TABLE_SCHEMA='"
                    + src + "' AND TABLE_NAME='patient_advice_execute_drug'"
                    + " GROUP BY INDEX_NAME ORDER BY INDEX_NAME"
                    : "SELECT INDEX_NAME, LISTAGG(COLUMN_NAME, ',')"
                    + " WITHIN GROUP (ORDER BY COLUMN_POSITION) AS cols"
                    + " FROM ALL_IND_COLUMNS WHERE TABLE_OWNER='" + src
                    + "' AND TABLE_NAME='PATIENT_ADVICE_EXECUTE_DRUG'"
                    + " GROUP BY INDEX_NAME ORDER BY INDEX_NAME";
            try (ResultSet rs = st.executeQuery(idxSql)) {
                while (rs.next()) {
                    System.out.println("    " + rs.getString(1) + " (" + rs.getString(2) + ")");
                }
            }

            System.out.println("========== 血管活性药 scope 耗时 ==========");
            long t0 = System.currentTimeMillis();
            System.out.println("  [1] drug 全表(del_flag=0)=" + one(st,
                    "SELECT COUNT(*) FROM " + src
                            + ".patient_advice_execute_drug WHERE del_flag=0")
                    + "  " + (System.currentTimeMillis() - t0) / 1000 + " s");

            t0 = System.currentTimeMillis();
            System.out.println("  [2] vaso 药名 scope 行数=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute_drug d"
                            + " WHERE d.del_flag=0 AND" + vaso)
                    + "  " + (System.currentTimeMillis() - t0) / 1000 + " s");

            t0 = System.currentTimeMillis();
            System.out.println("  [3] vaso scope JOIN execute（有效上级）=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice_execute_drug d"
                            + " JOIN " + src + ".patient_advice_execute e"
                            + " ON e.id = d.execute_id AND e.del_flag = 0"
                            + " WHERE d.del_flag=0 AND" + vaso)
                    + "  " + (System.currentTimeMillis() - t0) / 1000 + " s");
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
}
