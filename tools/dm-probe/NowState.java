import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：快速看两侧「事实层行数 + 各批次行数 + 正在跑的语句」，判断长任务进度。
 */
public class NowState {

    private static final String DB = "zing_ccr_db_prod";

    private static final String[] TABLES = {
            "dim_item", "fact_observation", "fact_lab", "fact_bloodgas", "fact_score",
            "fact_io", "fact_output", "fact_input", "fact_medication", "derived_sofa"
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        side("A", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        side("B", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void side(String s, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + s + " 院 ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            for (String t : TABLES) {
                st.setQueryTimeout(180);
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t)) {
                    System.out.println("  " + t + " = " + (rs.next() ? rs.getLong(1) : -1));
                } catch (Exception e) {
                    System.out.println("  " + t + " = ERR " + first(e.getMessage()));
                }
            }
            System.out.println("  --- 各表批号分布（近期）---");
            for (String t : new String[]{"fact_observation", "fact_lab", "fact_bloodgas",
                    "fact_score", "fact_io", "fact_output", "fact_input", "stg_patient_info_lis_item"}) {
                st.setQueryTimeout(180);
                try (ResultSet rs = st.executeQuery(
                        "SELECT load_batch, COUNT(*) FROM " + DB + "." + t
                                + " GROUP BY load_batch ORDER BY COUNT(*) DESC LIMIT 6")) {
                    StringBuilder sb = new StringBuilder();
                    while (rs.next()) {
                        sb.append("\n      ").append(rs.getString(1)).append(" = ").append(rs.getLong(2));
                    }
                    System.out.println("    " + t + ":" + (sb.length() == 0 ? " （空）" : sb));
                } catch (Exception e) {
                    System.out.println("    " + t + ": ERR " + first(e.getMessage()));
                }
            }
            if ("A".equals(s)) {
                System.out.println("  --- 正在执行的语句 ---");
                try (ResultSet rs = st.executeQuery(
                        "SELECT TIME, STATE, LEFT(INFO,200) FROM information_schema.PROCESSLIST"
                                + " WHERE INFO IS NOT NULL AND INFO NOT LIKE '%PROCESSLIST%'"
                                + " AND INFO NOT LIKE '%COUNT(*) FROM%' ORDER BY TIME DESC LIMIT 6")) {
                    boolean any = false;
                    while (rs.next()) {
                        any = true;
                        System.out.println("    " + rs.getInt(1) + "s [" + rs.getString(2) + "] "
                                + rs.getString(3));
                    }
                    if (!any) {
                        System.out.println("    （无）");
                    }
                } catch (Exception e) {
                    System.out.println("    ERR " + first(e.getMessage()));
                }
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
        return m.length() > 90 ? m.substring(0, 90) : m;
    }
}
