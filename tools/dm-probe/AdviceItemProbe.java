import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * 只读：确认 {@code patient_advice_execute_item} 是否存在、有哪些列。
 *
 * <p><b>为什么要查这张表：</b>方案 §4.3 把 {@code fact_medication} 的来源写成
 * 「{@code patient_advice_execute} + {@code patient_advice_execute_item}」。
 * 前者已实测有泵速与药名，但<b>剂量</b>（{@code drug_dose}）没有独立列——
 * 药名是「0.9%氯化钠注射液 20ml+重酒石酸去甲肾上腺素注射液 30mg」这种自由文本。
 * 若明细表里有结构化剂量，就该从那里取；若没有，就只能如实留空而不是解析药名。
 *
 * <p>用法：{@code java AdviceItemProbe <A|B>}
 */
public class AdviceItemProbe {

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
            System.out.println("========== " + side + " 院 医嘱明细表勘查 ==========");
            for (String t : new String[]{"patient_advice_execute_item", "patient_advice"}) {
                System.out.println("--- " + t + " ---");
                String metaSql = mysql
                        ? "SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS"
                        + " WHERE TABLE_SCHEMA='" + src + "' AND TABLE_NAME='" + t + "'"
                        + " ORDER BY ORDINAL_POSITION"
                        : "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS"
                        + " WHERE OWNER='" + src + "' AND TABLE_NAME='"
                        + t.toUpperCase() + "' ORDER BY COLUMN_ID";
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
            }

            System.out.println("--- execute 表里剂量线索列（样本）---");
            dump(st, "SELECT id, group_id, his_id, name, "
                    + "CAST(liquid_amount AS CHAR(30)) AS liquid_amt, "
                    + "CAST(remain_amount AS CHAR(30)) AS remain_amt, "
                    + "CAST(drug_now_speed AS CHAR(30)) AS now_speed, drug_speed_unit "
                    + "FROM " + src + ".patient_advice_execute WHERE del_flag=0"
                    + (mysql ? " LIMIT 5" : " AND ROWNUM<=5"));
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
        return m.length() > 110 ? m.substring(0, 110) : m;
    }
}
