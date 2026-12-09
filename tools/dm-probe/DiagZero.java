import java.sql.*;
import java.util.*;

/** 排查判据 6 为何 0 行。只读。 */
public class DiagZero {
    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (java.io.FileInputStream in = new java.io.FileInputStream(
                "tools/dm-probe/dm-probe.local.properties")) {
            p.load(in);
        }
        Class.forName("dm.jdbc.driver.DmDriver");
        try (Connection c = DriverManager.getConnection(
                p.getProperty("dm.url"), p.getProperty("dm.user"), p.getProperty("dm.pwd"))) {

            System.out.println("== 全部水位线的原始值（不做任何过滤）==");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                     "SELECT task_code, src_table, watermark, watermark_type, del_flag "
                   + "FROM zing_ccr_db_prod.job_etl_watermark ORDER BY task_code")) {
                while (rs.next()) {
                    System.out.printf("%-30s %-30s |%-32s| %-12s del=%s%n",
                            rs.getString(1), rs.getString(2),
                            "[" + rs.getString(3) + "]", rs.getString(4), rs.getString(5));
                }
            }

            System.out.println("\n== 单独测 watermark='0' 的匹配 ==");
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM zing_ccr_db_prod.job_etl_watermark WHERE watermark = '0'")) {
                rs.next();
                System.out.println("watermark='0' 命中: " + rs.getString(1));
            }
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM zing_ccr_db_prod.job_etl_watermark "
                   + "WHERE watermark LIKE '1970%'")) {
                rs.next();
                System.out.println("watermark LIKE '1970%' 命中: " + rs.getString(1));
            }
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                     "SELECT COUNT(*) FROM zing_ccr_db_prod.job_etl_watermark "
                   + "WHERE watermark_type='time_id'")) {
                rs.next();
                System.out.println("watermark_type='time_id' 命中: " + rs.getString(1));
            }
        }
    }
}
