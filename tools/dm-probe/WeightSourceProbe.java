import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：在两院的患者主表里找体重列，并统计有值率。
 *
 * <p><b>为什么找这里：</b>{@code dim_item(observe)} 里没有任何名称含「体重」的项目，
 * {@code fact_observation} 里也没有（即体重不是观测项）。
 * 方案 §13 写「实际体重实测 6,561/6,622（99.1%）有值」，
 * 那个比例只可能来自患者主表——一个患者一行，与 6,622 的停留数同量级。
 *
 * <p>先列出所有列名里含 weight / 体重 的列，再按有值率排序，
 * 用数据确定该用哪一列，而不是猜。
 */
public class WeightSourceProbe {

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");
        find("A(MySQL)", DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), true);
        find("B(DM)", DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), false);
    }

    private static void find(String side, String url, String user, String pwd, boolean mysql) {
        String u = url.replace("socketTimeout=15000", "socketTimeout=600000");
        System.out.println("========== " + side + " patient_info ==========");
        try (Connection c = DriverManager.getConnection(u, user, pwd);
             Statement st = c.createStatement()) {
            st.setQueryTimeout(300);
            String colSql = mysql
                    ? "SELECT COLUMN_NAME, COLUMN_TYPE FROM information_schema.COLUMNS"
                    + " WHERE TABLE_SCHEMA='zing_icu_db_prod' AND TABLE_NAME='patient_info'"
                    + " AND (LOWER(COLUMN_NAME) LIKE '%weight%'"
                    + " OR COLUMN_NAME LIKE '%体重%')"
                    : "SELECT COLUMN_NAME, DATA_TYPE FROM ALL_TAB_COLUMNS"
                    + " WHERE OWNER='ZING_ICU_DB_PROD' AND TABLE_NAME='PATIENT_INFO'"
                    + " AND (LOWER(COLUMN_NAME) LIKE '%weight%' OR COLUMN_NAME LIKE '%体重%')";
            java.util.List<String> cols = new java.util.ArrayList<>();
            try (ResultSet rs = st.executeQuery(colSql)) {
                while (rs.next()) {
                    cols.add(rs.getString(1));
                    System.out.println("  列: " + rs.getString(1) + "  " + rs.getString(2));
                }
            }
            if (cols.isEmpty()) {
                System.out.println("  （patient_info 里没有体重相关列）");
                return;
            }
            for (String col : cols) {
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*), SUM(CASE WHEN " + col + " IS NOT NULL"
                                + " AND " + col + " > 0 THEN 1 ELSE 0 END),"
                                + " MIN(" + col + "), MAX(" + col + ") FROM"
                                + " zing_icu_db_prod.patient_info")) {
                    if (rs.next()) {
                        System.out.printf("  %s：总 %,d，有值 %,d，范围 %s ~ %s%n",
                                col, rs.getLong(1), rs.getLong(2),
                                rs.getString(3), rs.getString(4));
                    }
                } catch (Exception e) {
                    System.out.println("  " + col + " 统计失败: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            System.out.println("  失败: " + e.getMessage());
        }
    }
}
