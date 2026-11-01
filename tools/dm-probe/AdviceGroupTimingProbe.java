import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：测「{@code patient_advice} 按 group_id 聚合」在两个院的实际耗时。
 *
 * <p><b>为什么必须先测：</b>{@code fact_medication} 要把药品编码与剂量铺进
 * execute 行，只能靠 JOIN 一个按 group_id 聚合的子查询（不能逐行标量子查询，
 * 740 万行上会跑成小时级）。这个聚合是整条链路里唯一的重活，
 * 若耗时超过 ETL 池的 socketTimeout，抽取会以「Connection is closed」失败，
 * 而那时已经跑了很久，看不出是卡在聚合。
 *
 * <p>用法：{@code java AdviceGroupTimingProbe <A|B>}
 */
public class AdviceGroupTimingProbe {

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
            st.setQueryTimeout(800);
            System.out.println("========== " + side + " 院 聚合耗时 ==========");

            // 1) 纯粹按 group_id 聚合（全表）
            long t0 = System.currentTimeMillis();
            System.out.println("  [1] 全表 GROUP BY group_id 组数=" + one(st,
                    "SELECT COUNT(*) FROM (SELECT group_id FROM " + src
                            + ".patient_advice WHERE del_flag=0 GROUP BY group_id) t")
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");

            // 2) 真正要用的形状：带聚合列 + 附加药计数
            t0 = System.currentTimeMillis();
            System.out.println("  [2] 带聚合列（含 is_master 计数）行数=" + one(st,
                    "SELECT COUNT(*) FROM (SELECT group_id,"
                            + " SUM(CASE WHEN is_master=0 THEN 1 ELSE 0 END) AS extra_cnt,"
                            + " MAX(CASE WHEN is_master=0 THEN drug_code END) AS code,"
                            + " MAX(CASE WHEN is_master=0 THEN drug_dose END) AS dose"
                            + " FROM " + src + ".patient_advice WHERE del_flag=0"
                            + " GROUP BY group_id) t")
                    + "  耗时 " + (System.currentTimeMillis() - t0) / 1000 + " s");

            // 3) 附加药条数分布：>1 意味着一个 group 里有多种附加药，
            //    取 MAX 会丢药，必须让事实层看到这个数并裁决
            System.out.println("  [3] 每个 group 的附加药条数分布=" + rows(st,
                    "SELECT extra_cnt, COUNT(*) AS groups FROM (SELECT group_id,"
                            + " SUM(CASE WHEN is_master=0 THEN 1 ELSE 0 END) AS extra_cnt"
                            + " FROM " + src + ".patient_advice WHERE del_flag=0"
                            + " GROUP BY group_id) t ORDER BY extra_cnt"));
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
        return m.length() > 100 ? m.substring(0, 100) : m;
    }
}
