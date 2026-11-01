import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：核对 {@code stg_advice_execute} 两侧是否有数据、批号分布与血管活性药命中。
 *
 * <p>落 {@code fact_medication} 前必须先确认 STG 里真的搬过来了本批数据——
 * STG 空表会让装载器报「源批次为空」而对账「通过」，看起来一切正常，
 * 但事实表永远是 0 行。这类「静默地什么都没取」比丢数据更难发现。
 *
 * <p>用法：{@code java AdviceStgProbe <A|B> [batch]}
 */
public class AdviceStgProbe {

    private static final String DB = "zing_ccr_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        String side = args.length > 0 ? args[0].toUpperCase() : "A";
        String batch = args.length > 1 ? args[1] : "full-20261101";
        boolean mysql = "A".equals(side);
        String url = (mysql ? DmEnv.myUrl() : DmEnv.dmUrl())
                .replace("socketTimeout=15000", "socketTimeout=600000");

        try (Connection c = DriverManager.getConnection(url,
                mysql ? DmEnv.myUser() : DmEnv.dmUser(),
                mysql ? DmEnv.myPwd() : DmEnv.dmPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            System.out.println("========== " + side + " 院 stg_advice_execute ==========");
            System.out.println("  总行数=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute"));
            System.out.println("  本批(" + batch + ")=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute WHERE load_batch='" + batch + "'"));
            System.out.println("  批次分布=" + rows(st, "SELECT load_batch, COUNT(*) AS n FROM " + DB
                    + ".stg_advice_execute GROUP BY load_batch ORDER BY n DESC"));
            System.out.println("  本批血管活性药行数=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute WHERE load_batch='" + batch + "'"
                    + " AND (name LIKE '%去甲%' OR name LIKE '%肾上腺素%'"
                    + " OR name LIKE '%多巴胺%' OR name LIKE '%多巴酚丁胺%')"));
            System.out.println("  本批 start_time 为空=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute WHERE load_batch='" + batch
                    + "' AND start_time IS NULL"));
            System.out.println("  本批 drug_now_speed 非空=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute WHERE load_batch='" + batch
                    + "' AND drug_now_speed IS NOT NULL"));
            System.out.println("  本批 group_id 非空=" + one(st, "SELECT COUNT(*) FROM " + DB
                    + ".stg_advice_execute WHERE load_batch='" + batch
                    + "' AND group_id IS NOT NULL AND group_id <> ''"));
            System.out.println("  patient_id 形态（本批前 5）=" + rows(st, "SELECT src_patient_id,"
                    + " LENGTH(src_patient_id) AS len FROM " + DB + ".stg_advice_execute"
                    + " WHERE load_batch='" + batch + "'"
                    + (mysql ? " LIMIT 5" : " AND ROWNUM<=5")));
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
            return "ERR " + trim(e);
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }

    private static String trim(Exception e) {
        String m = e.getMessage() == null ? e.toString() : e.getMessage();
        m = m.replaceAll("\\s+", " ");
        return m.length() > 110 ? m.substring(0, 110) : m;
    }
}
