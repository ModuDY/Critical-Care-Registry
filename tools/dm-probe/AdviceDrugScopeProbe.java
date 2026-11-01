import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：测 `patient_advice` 按血管活性药名称过滤的耗时。
 *
 * <p><b>为什么这一个数字决定整个 fact_medication 的方案：</b>
 * 药品编码与剂量在 `patient_advice`，不在 `patient_advice_execute`。
 * 要铺平到事实层，必须先把药品行搬进 STG。而 `name LIKE '%去甲%'` 带前导 %
 * 用不上 `idx_pa_name`，等于对 740 万行做一次全表扫。
 *
 * <ul>
 *   <li>若单次扫在百秒内 → 可以直接按名称 scope 抽取，方案成立；</li>
 *   <li>若远超 → 改为按 group_id 半连接（实测 43 秒）；</li>
 *   <li>若两者都不可行 → 承认 drug_code/drug_dose 取不到，事实表不带这两列。</li>
 * </ul>
 *
 * <p>用法：{@code java AdviceDrugScopeProbe <A|B>}
 */
public class AdviceDrugScopeProbe {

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

        String vaso = " (name LIKE '%去甲%' OR name LIKE '%肾上腺素%'"
                + " OR name LIKE '%多巴胺%' OR name LIKE '%多巴酚丁胺%')";

        try (Connection c = DriverManager.getConnection(url, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(880);
            System.out.println("========== " + side + " 院 patient_advice 名称过滤耗时 ==========");

            long t0 = System.currentTimeMillis();
            System.out.println("  [1] 单条 LIKE 去甲（is_master=0）=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice WHERE del_flag=0"
                            + " AND is_master=0 AND name LIKE '%去甲%'")
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");

            t0 = System.currentTimeMillis();
            System.out.println("  [2] 四药并集（is_master=0）=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice WHERE del_flag=0"
                            + " AND is_master=0 AND" + vaso)
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");

            t0 = System.currentTimeMillis();
            System.out.println("  [3] 四药并集（不限 is_master）=" + one(st,
                    "SELECT COUNT(*) FROM " + src + ".patient_advice WHERE del_flag=0 AND" + vaso)
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");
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
