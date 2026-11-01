import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：查 APACHE II 十二项生理指标在事实层里的可用性。
 *
 * <p><b>为什么先探再写：</b>APACHE II 需要体温/平均动脉压/心率/呼吸/氧合/pH/
 * 血钠/血钾/肌酐/红细胞压积/白细胞/GCS 共 12 项。它们的来源分散在
 * {@code fact_observation}（生命体征）、{@code fact_bloodgas}（pH/PaO2/FiO2）、
 * {@code fact_lab}（钠钾肌酐/压积/白细胞）、{@code fact_score}（GCS）四处。
 * 若某一项在事实层根本没有数据，硬写装载器只会得到 12 项全缺的结果——
 * 看起来像「算法没跑」，实际是「源头没数据」。
 *
 * <p>本探针按中文名在生产库里反查实际存在的项目，给出每个候选的行数，
 * 用来决定哪些项能算、哪些必须如实标缺。
 */
public class ApacheItemProbe {

    private static final String DB = "zing_ccr_db_prod";

    /** 关键词 → 这项属于哪个 APACHE 分量 */
    private static final String[][] KEYWORDS = {
            {"体温", "temp"},
            {"平均动脉压", "map"},
            {"动脉压", "map"},
            {"心率", "hr"},
            {"脉搏", "hr"},
            {"呼吸", "rr"},
            {"血氧饱和", "spo2"},
            {"红细胞压积", "hematocrit"},
            {"白细胞", "wbc"},
            {"血小板", "plt"},
            {"钠", "sodium"},
            {"钾", "potassium"},
            {"肌酐", "creatinine"},
            {"酸碱", "ph"},
            {"PH", "ph"}
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        show("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd());
        show("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd());
    }

    private static void show(String side, String url, String user, String pwd) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);

            System.out.println("  -- fact_observation 里候选项目（按名称，取前 3）--");
            try (ResultSet rs = st.executeQuery(
                    "SELECT i.item_code, i.item_name, COUNT(*) AS n"
                            + " FROM " + DB + ".fact_observation f"
                            + " JOIN " + DB + ".dim_item i ON i.id = f.item_id"
                            + " WHERE i.source_module = 'observe'"
                            + " GROUP BY i.item_code, i.item_name"
                            + " ORDER BY COUNT(*) DESC LIMIT 40")) {
                while (rs.next()) {
                    System.out.printf("     %-22s %-16s %,10d%n",
                            rs.getString(1), rs.getString(2), rs.getLong(3));
                }
            }

            System.out.println("  -- fact_bloodgas 的项目 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT i.item_code, i.item_name, COUNT(*) AS n"
                            + " FROM " + DB + ".fact_bloodgas f"
                            + " JOIN " + DB + ".dim_item i ON i.id = f.item_id"
                            + " GROUP BY i.item_code, i.item_name ORDER BY COUNT(*) DESC")) {
                while (rs.next()) {
                    System.out.printf("     %-12s %-16s %,10d%n",
                            rs.getString(1), rs.getString(2), rs.getLong(3));
                }
            }

            System.out.println("  -- fact_lab 的项目 --");
            try (ResultSet rs = st.executeQuery(
                    "SELECT i.item_code, i.item_name, COUNT(*) AS n"
                            + " FROM " + DB + ".fact_lab f"
                            + " JOIN " + DB + ".dim_item i ON i.id = f.item_id"
                            + " GROUP BY i.item_code, i.item_name ORDER BY COUNT(*) DESC")) {
                while (rs.next()) {
                    System.out.printf("     %-12s %-16s %,10d%n",
                            rs.getString(1), rs.getString(2), rs.getLong(3));
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}
