import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：把「{@code execute_drug} 在 {@code execute} 里找不到」的 26.2 万行归因。
 *
 * <p><b>为什么不能静默过滤：</b>这些行占 drug 总量的 14.2%，远超过去重噪声的量级。
 * 若直接 INNER JOIN 装载，它们会从 fact_medication 里彻底消失，而对账若只报
 * 「过滤 N 行」则看不出是「上级已作废」还是「上级压根不存在」——
 * 前者是我们主动执行的规则，后者是源数据缺陷需要院方核查。
 * 两类必须分开计数（同 {@code stg_abs_record_item} 的先例）。
 *
 * <p>用法：{@code java ExecDrugOrphanProbe <A|B>}
 */
public class ExecDrugOrphanProbe {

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
            System.out.println("========== " + side + " 院 execute_drug 孤儿归因 ==========");

            System.out.println("  drug(del_flag=0) 总行="
                    + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"));

            // 1) 上级存在但被逻辑删除
            System.out.println("  [A] 上级存在但 del_flag<>0="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice_execute_drug d"
                    + " WHERE d.del_flag=0 AND EXISTS (SELECT 1 FROM " + src
                    + ".patient_advice_execute e WHERE e.id = d.execute_id AND e.del_flag<>0)"
                    + " AND NOT EXISTS (SELECT 1 FROM " + src
                    + ".patient_advice_execute e WHERE e.id = d.execute_id AND e.del_flag=0)"));

            // 2) 上级根本不存在
            System.out.println("  [B] 上级完全不存在="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice_execute_drug d"
                    + " WHERE d.del_flag=0 AND NOT EXISTS (SELECT 1 FROM " + src
                    + ".patient_advice_execute e WHERE e.id = d.execute_id)"));

            // 3) execute_id 为空
            System.out.println("  [C] execute_id 为空="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice_execute_drug"
                    + " WHERE del_flag=0 AND (execute_id IS NULL OR execute_id='')"));

            // 4) 上级表自身规模，确认分母
            System.out.println("  execute 总行(del_flag=0)="
                    + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute WHERE del_flag=0"));

            System.out.println("  -- [B] 类样本 --");
            dump(st, "SELECT d.id, d.execute_id, d.drug_name, d.drug_dose, d.create_time"
                    + " FROM " + src + ".patient_advice_execute_drug d"
                    + " WHERE d.del_flag=0 AND NOT EXISTS (SELECT 1 FROM " + src
                    + ".patient_advice_execute e WHERE e.id = d.execute_id)"
                    + (mysql ? " LIMIT 3" : " AND ROWNUM<=3"));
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
