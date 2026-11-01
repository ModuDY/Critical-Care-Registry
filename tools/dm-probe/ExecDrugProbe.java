import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * 只读：确认 {@code patient_advice_execute_drug} 是否存在及其列。
 *
 * <p><b>为什么这张表决定 fact_medication 能否落地：</b>
 * {@code VasoactiveDose.concentrationFrom()} 的注释写「源表
 * {@code patient_advice_execute_drug} 有结构化的 drug_dose + drug_dose_unit 与 liquid」。
 * 若确实存在，药品编码/剂量就能按 {@code execute_id} 直接取，
 * 不需要对 740 万行 {@code patient_advice} 做名称全表扫（实测单条 LIKE 要 141 秒）。
 * 若不存在，注释就是一个从未验证的假设，必须先订正再写代码。
 *
 * <p>用法：{@code java ExecDrugProbe <A|B>}
 */
public class ExecDrugProbe {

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
            st.setQueryTimeout(300);
            System.out.println("========== " + side + " 院 找 execute_drug 系列表 ==========");

            String sql = mysql
                    ? "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='"
                    + src + "' AND TABLE_NAME LIKE 'patient_advice%' ORDER BY TABLE_NAME"
                    : "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + src
                    + "' AND TABLE_NAME LIKE 'PATIENT_ADVICE%' ORDER BY TABLE_NAME";
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    System.out.println("   " + rs.getString(1));
                }
            }

            for (String t : new String[]{"patient_advice_execute_drug"}) {
                System.out.println("--- " + t + " 列 ---");
                String metaSql = mysql
                        ? "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA='" + src + "' AND TABLE_NAME='" + t + "'"
                        + " ORDER BY ORDINAL_POSITION"
                        : "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS WHERE OWNER='"
                        + src + "' AND TABLE_NAME='" + t.toUpperCase() + "' ORDER BY COLUMN_ID";
                boolean any = false;
                try (ResultSet rs = st.executeQuery(metaSql)) {
                    while (rs.next()) {
                        any = true;
                        System.out.println("    " + rs.getString(1) + "  " + rs.getString(2));
                    }
                }
                if (!any) {
                    System.out.println("    （不存在）");
                    continue;
                }
                System.out.println("    行数=" + one(st, "SELECT COUNT(*) FROM " + src + "." + t));
                System.out.println("    样本:");
                dump(st, "SELECT * FROM " + src + "." + t
                        + (mysql ? " LIMIT 3" : " WHERE ROWNUM<=3"));
            }
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            return "ERR " + trim(e);
        }
    }

    private static void dump(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder("      ");
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    if (i > 1) {
                        sb.append(" | ");
                    }
                    String v = rs.getString(i);
                    sb.append(md.getColumnName(i)).append("=")
                            .append(v == null ? "null" : v.replaceAll("[\\r\\n]+", " "));
                }
                System.out.println(sb);
            }
        } catch (Exception e) {
            System.out.println("      ERR " + trim(e));
        }
    }

    private static String trim(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        m = m.replaceAll("\\s+", " ");
        return m.length() > 100 ? m.substring(0, 100) : m;
    }
}
