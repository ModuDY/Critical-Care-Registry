import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 只读：{@code fact_medication} 落地前的两处结构性前置。
 *
 * <p><b>一、药品有没有字典表。</b>{@code fact_observation} 骨架里 {@code item_id} 是
 * NOT NULL，事实表的项目一律指向 {@code dim_item}。药品若没有对应字典，
 * 就没有 {@code dim_item} 行可指，{@code item_id} 无处可填——
 * 这不是可以「先填 0 后面补」的事：填 0 会让 {@code fact_medication} 与
 * {@code dim_item} 的左连接查出「未知项目」，而全表都是同一个未知项目。
 *
 * <p><b>二、{@code del_flag} 的取值域。</b>同模块的 {@code patient_tube_record}
 * 是 0/1/2（2 表示已拔管，属正常业务状态）。若 drug 表也如此，
 * 只按 {@code del_flag=0} 过滤会把「有意义的行」当删除丢掉。
 *
 * <p>用法：{@code java DrugDictProbe <A|B>}
 */
public class DrugDictProbe {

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
            st.setQueryTimeout(300);
            System.out.println("========== " + side + " 院 药品字典勘查 ==========");

            System.out.println("--- 1. 源库里的 config_* 字典表 ---");
            String tSql = mysql
                    ? "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='"
                    + src + "' AND TABLE_NAME LIKE 'config%' ORDER BY TABLE_NAME"
                    : "SELECT TABLE_NAME FROM ALL_TABLES WHERE OWNER='" + src
                    + "' AND TABLE_NAME LIKE 'CONFIG%' ORDER BY TABLE_NAME";
            try (ResultSet rs = st.executeQuery(tSql)) {
                while (rs.next()) {
                    System.out.println("    " + rs.getString(1));
                }
            }

            System.out.println("--- 2. drug 表 del_flag 取值域 ---");
            System.out.println("    " + rows(st, "SELECT del_flag, COUNT(*) AS n FROM " + src
                    + ".patient_advice_execute_drug GROUP BY del_flag ORDER BY del_flag"));

            System.out.println("--- 3. drug 表 is_master / is_liquid 分布 ---");
            System.out.println("    is_master: " + rows(st, "SELECT is_master, COUNT(*) AS n FROM "
                    + src + ".patient_advice_execute_drug WHERE del_flag=0"
                    + " GROUP BY is_master ORDER BY is_master"));
            System.out.println("    is_liquid: " + rows(st, "SELECT is_liquid, COUNT(*) AS n FROM "
                    + src + ".patient_advice_execute_drug WHERE del_flag=0"
                    + " GROUP BY is_liquid ORDER BY is_liquid"));

            System.out.println("--- 4. drug_code 规模（能否作为 dim_item 的 item_code）---");
            System.out.println("    distinct drug_code=" + one(st,
                    "SELECT COUNT(DISTINCT drug_code) FROM " + src
                            + ".patient_advice_execute_drug WHERE del_flag=0"));
            System.out.println("    drug_code 为空=" + one(st, "SELECT COUNT(*) FROM " + src
                    + ".patient_advice_execute_drug WHERE del_flag=0"
                    + " AND (drug_code IS NULL OR drug_code='')"));
            System.out.println("    drug_code 长度上限=" + rows(st,
                    "SELECT MAX(LENGTH(drug_code)) AS max_len, MIN(LENGTH(drug_code)) AS min_len"
                            + " FROM " + src + ".patient_advice_execute_drug WHERE del_flag=0"));
        }
    }

    private static String one(Statement st, String sql) {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(空)";
        } catch (Exception e) {
            return "ERR";
        }
    }

    private static String rows(Statement st, String sql) {
        StringBuilder sb = new StringBuilder();
        try (ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            int shown = 0;
            while (rs.next() && shown++ < 25) {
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
            return "ERR";
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }
}
