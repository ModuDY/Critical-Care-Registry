import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：确认 B 院源库是否真有 {@code patient_advice_execute_drug} 这张表、有没有数据。
 *
 * <p><b>为什么要回到源库去查：</b>STG 层为 0 有两种完全不同的原因：
 * <ol>
 *   <li>源表本身为 0 行 → 院方没接入该模块，我们无能为力，需院方确认</li>
 *   <li>源表有数据但抽取失败 → 我方缺陷，必须修</li>
 * </ol>
 * 只盯着 STG 的 0 无法区分，而这两件事的后续动作完全相反。
 * 顺带查一下源表列名，确认 {@code StgMappings} 里的列映射与真实表一致。
 */
public class MedSourceProbe {

    private static final String ICU_DB = "zing_icu_db_prod";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        show("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void show(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " 源库 " + ICU_DB + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            for (String t : new String[]{"patient_advice_execute_drug", "patient_advice_execute"}) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM " + ICU_DB + "." + t)) {
                    System.out.printf("  %-32s = %,d 行%n", t, rs.next() ? rs.getLong(1) : -1);
                } catch (Exception e) {
                    System.out.printf("  %-32s 查询失败: %s%n", t, first(e.getMessage()));
                }
            }
            System.out.println("  -- patient_advice_execute_drug 的列 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT * FROM " + ICU_DB + ".patient_advice_execute_drug WHERE 1=0")) {
                var md = rs.getMetaData();
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    if (i > 1) {
                        sb.append(", ");
                    }
                    sb.append(md.getColumnName(i));
                }
                System.out.println("     " + sb);
            } catch (Exception e) {
                System.out.println("     失败: " + first(e.getMessage()));
            }
        } catch (Exception e) {
            System.out.println("  连接失败: " + first(e.getMessage()));
        }
    }

    private static String first(String m) {
        if (m == null) {
            return "";
        }
        m = m.replaceAll("\\s+", " ");
        return m.length() > 110 ? m.substring(0, 110) : m;
    }
}
