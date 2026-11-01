import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * 只读：勘查 {@code config_drug}，判断能否作为 {@code dim_item(source_module='drug')} 的来源。
 *
 * <p><b>为什么必须查它：</b>事实表骨架里 {@code item_id} 是 NOT NULL，
 * 指向 {@code dim_item}。药品要么有字典（{@code config_drug}）可同步成
 * {@code dim_item}，要么根本没有 {@code item_id} 可填——
 * 后者意味着 {@code fact_medication} 不能沿用骨架，必须单独设计。
 *
 * <p>同时核对 {@code drug_code} 能否与 {@code config_drug} 的编码对上：
 * 对不上时 {@code dim_item} 里就没有这一行，装载会把整表判成「非白名单」。
 *
 * <p>用法：{@code java DrugConfigProbe <A|B>}
 */
public class DrugConfigProbe {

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
            System.out.println("========== " + side + " 院 config_drug ==========");

            String metaSql = mysql
                    ? "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA='" + src + "' AND TABLE_NAME='config_drug'"
                    + " ORDER BY ORDINAL_POSITION"
                    : "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS WHERE OWNER='" + src
                    + "' AND TABLE_NAME='CONFIG_DRUG' ORDER BY COLUMN_ID";
            try (ResultSet rs = st.executeQuery(metaSql)) {
                while (rs.next()) {
                    System.out.println("    " + rs.getString(1) + "  " + rs.getString(2));
                }
            }

            System.out.println("--- 规模 ---");
            System.out.println("    总行=" + one(st, "SELECT COUNT(*) FROM " + src + ".config_drug"));
            System.out.println("    del_flag=0=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".config_drug WHERE del_flag=0"));

            System.out.println("--- 编码命中：drug 明细的 drug_code 在 config_drug 里 ---");
            System.out.println("    可用 code 数=" + one(st,
                    "SELECT COUNT(DISTINCT d.drug_code) FROM " + src
                            + ".patient_advice_execute_drug d WHERE d.del_flag=0"
                            + " AND d.drug_code<>'' AND EXISTS (SELECT 1 FROM " + src
                            + ".config_drug g WHERE g.drug_code = d.drug_code)"));

            System.out.println("--- 样本 ---");
            dump(st, "SELECT * FROM " + src + ".config_drug WHERE del_flag=0"
                    + (mysql ? " LIMIT 2" : " AND ROWNUM<=2"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            String m = e.getMessage() == null ? e.toString() : e.getMessage();
            return "ERR " + m.substring(0, Math.min(60, m.length()));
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
            System.out.println("      ERR " + e);
        }
    }
}
