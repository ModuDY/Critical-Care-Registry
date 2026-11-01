import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * 只读：勘查 {@code patient_advice_execute} 的列与样本，用于落 {@code fact_medication}。
 *
 * <p><b>为什么必须先勘查而不是照方案写：</b>方案只给了「增 advice_id / group_id /
 * drug_code / drug_dose + drug_dose_unit / speed + speed_unit」这句文字，
 * 列名到底叫 {@code drug_code} 还是 {@code his_id}、剂量与单位是数值列还是字符串、
 * {@code group_id} 在 execute 表里有没有——这些都不实测就会写错，
 * 而写错的表现是「装载成功但整表为空」，看不出问题。
 *
 * <p>用法：{@code java AdviceExecuteProbe <A|B>}
 */
public class AdviceExecuteProbe {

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
            st.setQueryTimeout(300);
            System.out.println("========== " + side + " 院 patient_advice_execute ==========");

            System.out.println("--- 1. 列清单 ---");
            try (ResultSet rs = st.executeQuery("SELECT * FROM " + src
                    + ".patient_advice_execute WHERE ROWNUM <= 0")) {
            } catch (Exception ignore) {
                // DM 不支持 ROWNUM<=0，改走元数据
            }
            String metaSql = mysql
                    ? "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA='" + src + "'"
                    + " AND TABLE_NAME='patient_advice_execute' ORDER BY ORDINAL_POSITION"
                    : "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS"
                    + " WHERE OWNER='" + src + "' AND TABLE_NAME='PATIENT_ADVICE_EXECUTE'"
                    + " ORDER BY COLUMN_ID";
            try (ResultSet rs = st.executeQuery(metaSql)) {
                while (rs.next()) {
                    System.out.println("    " + rs.getString(1) + "  " + rs.getString(2));
                }
            }

            System.out.println("--- 2. 总行数 / 药品名非空 ---");
            System.out.println("    总行=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute WHERE del_flag='0'"));
            System.out.println("    name 非空=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute WHERE del_flag='0' AND name IS NOT NULL"
                    + " AND name <> ''"));

            System.out.println("--- 3. 血管活性药命中与泵速填充 ---");
            String vaso = " (name LIKE '%去甲%' OR name LIKE '%肾上腺素%'"
                    + " OR name LIKE '%多巴胺%' OR name LIKE '%多巴酚丁胺%'"
                    + " OR name LIKE '%异丙肾上腺素%' OR name LIKE '%米力农%'"
                    + " OR name LIKE '%血管加压素%' OR name LIKE '%垂体后叶%')";
            System.out.println("    vaso 行数=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute WHERE del_flag='0' AND" + vaso));
            System.out.println("    vaso 停留数=" + one(st, "SELECT COUNT(DISTINCT patient_id) FROM "
                    + src + ".patient_advice_execute WHERE del_flag='0' AND" + vaso));

            System.out.println("--- 4. 血管活性药样本行（含速率与单位）---");
            dump(st, "SELECT id, patient_id, in_hospital_no, in_hospital_serial_no, name,"
                    + " CAST(drug_start_speed AS CHAR(40)) AS start_speed,"
                    + " CAST(drug_now_speed AS CHAR(40)) AS now_speed,"
                    + " start_time, end_time, open_time"
                    + " FROM " + src + ".patient_advice_execute"
                    + " WHERE del_flag='0' AND" + vaso + " AND drug_now_speed IS NOT NULL"
                    + (mysql ? " LIMIT 6" : " AND ROWNUM<=6"));

            System.out.println("--- 5. 时间列填充率（execute_time 从哪来）---");
            for (String col : new String[]{"start_time", "end_time", "open_time",
                    "plan_start_time", "plan_end_time", "stop_advice_time"}) {
                System.out.println("    " + col + " 非空=" + one(st, "SELECT COUNT(*) FROM " + src
                        + ".patient_advice_execute WHERE del_flag='0' AND " + col + " IS NOT NULL"));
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
                StringBuilder sb = new StringBuilder("    ");
                for (int i = 1; i <= md.getColumnCount(); i++) {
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
        return m.length() > 120 ? m.substring(0, 120) : m;
    }
}
