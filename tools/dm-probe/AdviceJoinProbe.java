import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：验证 {@code patient_advice_execute} 与 {@code patient_advice} 的关联键。
 *
 * <p><b>为什么必须先在真库验证再写代码：</b>方案 §4.3 只写了一句「不通过
 * {@code patient_advice.id} 错连」，但没说正确键是什么。候选有三个：
 * {@code execute.group_id}、{@code execute.his_id}、
 * {@code execute.in_hospital_no + in_hospital_serial_no}。
 * <p>错连的表现是<b>剂量全为 NULL 或接错患者</b>，而两条路径都不会报错——
 * 剂量 NULL 会被当作「无剂量」静默跳过，SOFA 循环项于是永远是 0 分，
 * 看起来像「这批患者确实没用升压药」。
 *
 * <p>本探针把三个候选键的命中率都数出来，选命中率最高且语义唯一的那个。
 *
 * <p>用法：{@code java AdviceJoinProbe <A|B>}
 */
public class AdviceJoinProbe {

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
            System.out.println("========== " + side + " 院 医嘱关联键验证 ==========");

            // 只看血管活性药执行行：这是 fact_medication 唯一被下游真正用到的子集
            String vasoExec = "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                    + " WHERE e.del_flag=0 AND (e.name LIKE '%去甲%'"
                    + " OR e.name LIKE '%肾上腺素%' OR e.name LIKE '%多巴胺%'"
                    + " OR e.name LIKE '%多巴酚丁胺%')";

            System.out.println("  vaso 执行行=" + one(st, vasoExec));

            System.out.println("  [键1] execute.group_id -> advice.id 命中="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                    + " WHERE e.del_flag=0 AND (e.name LIKE '%去甲%'"
                    + " OR e.name LIKE '%肾上腺素%' OR e.name LIKE '%多巴胺%'"
                    + " OR e.name LIKE '%多巴酚丁胺%')"
                    + " AND EXISTS (SELECT 1 FROM " + src + ".patient_advice a"
                    + " WHERE a.id = e.group_id)"));

            System.out.println("  [键2] execute.group_id -> advice.group_id 命中="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                    + " WHERE e.del_flag=0 AND (e.name LIKE '%去甲%'"
                    + " OR e.name LIKE '%肾上腺素%' OR e.name LIKE '%多巴胺%'"
                    + " OR e.name LIKE '%多巴酚丁胺%')"
                    + " AND EXISTS (SELECT 1 FROM " + src + ".patient_advice a"
                    + " WHERE a.group_id = e.group_id)"));

            System.out.println("  [键3] execute.his_id -> advice.his_id 命中="
                    + one(st, "SELECT COUNT(*) FROM " + src + ".patient_advice_execute e"
                    + " WHERE e.del_flag=0 AND (e.name LIKE '%去甲%'"
                    + " OR e.name LIKE '%肾上腺素%' OR e.name LIKE '%多巴胺%'"
                    + " OR e.name LIKE '%多巴酚丁胺%')"
                    + " AND EXISTS (SELECT 1 FROM " + src + ".patient_advice a"
                    + " WHERE a.his_id = e.his_id AND a.del_flag=0)"));

            System.out.println("  [键2 唯一性] 一个 group_id 对应 advice 行数分布="
                    + rows(st, "SELECT cnt, COUNT(*) AS groups FROM (SELECT a.group_id,"
                    + " COUNT(*) AS cnt FROM " + src + ".patient_advice a WHERE a.del_flag=0"
                    + " AND a.group_id IS NOT NULL GROUP BY a.group_id) t"
                    + " ORDER BY cnt"));

            System.out.println("  [剂量可用性] advice 里 vaso 行的 drug_code/drug_dose 填充="
                    + rows(st, "SELECT COUNT(*) AS vaso_advice,"
                    + " SUM(CASE WHEN drug_code IS NOT NULL AND drug_code<>'' THEN 1 ELSE 0 END)"
                    + " AS has_code,"
                    + " SUM(CASE WHEN drug_dose IS NOT NULL THEN 1 ELSE 0 END) AS has_dose,"
                    + " SUM(CASE WHEN drug_dose_unit IS NOT NULL AND drug_dose_unit<>''"
                    + " THEN 1 ELSE 0 END) AS has_unit"
                    + " FROM " + src + ".patient_advice WHERE del_flag=0"
                    + " AND (name LIKE '%去甲%' OR name LIKE '%肾上腺素%'"
                    + " OR name LIKE '%多巴胺%' OR name LIKE '%多巴酚丁胺%')"));

            System.out.println("  [每小时明细] execute_item 覆盖="
                    + rows(st, "SELECT COUNT(*) AS item_rows,"
                    + " COUNT(DISTINCT execute_id) AS exec_ids,"
                    + " SUM(CASE WHEN execute_hour IS NOT NULL THEN 1 ELSE 0 END) AS has_hour,"
                    + " SUM(CASE WHEN amount IS NOT NULL THEN 1 ELSE 0 END) AS has_amount"
                    + " FROM " + src + ".patient_advice_execute_item"));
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
