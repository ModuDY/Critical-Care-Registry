import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 复现 A 院 LIS 真实写入的耗时曲线，定位 91 秒处断开的原因。
 *
 * <p><b>与 {@code LisShardTimingProbe} 的区别：</b>那个只跑 COUNT（骨架代价，0.5 秒/批），
 * 这个跑<b>完整的 INSERT ... SELECT</b>，与生产代码同形——回表取 20 多列再写本库，
 * 这才是真实代价。
 *
 * <p><b>要回答：</b>单批 INSERT 到底多少秒？若稳定在 3–5 秒而总时长在 91 秒断开，
 * 说明问题不在单批而在<b>累计</b>（服务端有会话级总时长限制）；
 * 若某批突然变慢到 15 秒以上，则是索引退化。
 * 这两种结论对应完全不同的处置，必须用数据区分。
 *
 * <p>写入临时批，跑完清理。
 */
public class LisInsertTimingProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "lis_" + System.currentTimeMillis() / 1000;
    private static final int CHUNK = 5_000;

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        try (PrintWriter out = new PrintWriter(
                new File("lis-insert-timing.txt"), StandardCharsets.UTF_8)) {

            String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=600000");
            out.println("load_batch = " + BATCH);
            out.println("socketTimeout=600000，每批 " + CHUNK + " 行，完整 INSERT");
            out.println();
            out.flush();

            String code = "502227";
            String where = "lis_item_code = '" + code + "' AND check_time >= '2024-10-01'";
            String last = null;
            long grand = 0;
            long tAll = System.currentTimeMillis();

            for (int b = 1; b <= 40; b++) {
                String w = where + (last == null ? "" : " AND check_time > '" + last + "'");
                String insert = "INSERT INTO " + DB + ".stg_patient_info_lis_item"
                        + " (src_record_id, in_hospital_no, in_hospital_serial_no, lis_code,"
                        + "  lis_item_code, lis_item_name, lis_item_result, lis_item_alarm_flag,"
                        + "  lis_item_unit, lis_item_low_value, lis_item_height_value,"
                        + "  check_time, save_time, src_del_flag, src_del_time, load_batch)"
                        + " SELECT CAST(id AS VARCHAR(96)), CAST(in_hospital_no AS VARCHAR(96)),"
                        + "  CAST(in_hospital_serial_no AS VARCHAR(96)), CAST(lis_code AS VARCHAR(96)),"
                        + "  CAST(lis_item_code AS VARCHAR(96)), CAST(lis_item_name AS VARCHAR(765)),"
                        + "  CAST(lis_item_result AS VARCHAR(765)),"
                        + "  CAST(lis_item_alarm_flag AS VARCHAR(96)),"
                        + "  CAST(lis_item_unit AS VARCHAR(96)),"
                        + "  CAST(lis_item_low_value AS VARCHAR(96)),"
                        + "  CAST(lis_item_height_value AS VARCHAR(96)),"
                        + "  check_time, save_time, CAST(del_flag AS VARCHAR(1)), del_time,"
                        + "  '" + BATCH + "'"
                        + " FROM " + SRC + ".patient_info_lis_item"
                        + " WHERE " + w + " ORDER BY check_time LIMIT " + CHUNK;

                long t0 = System.currentTimeMillis();
                try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
                    int n;
                    try (Statement st = c.createStatement()) {
                        st.setQueryTimeout(600);
                        n = st.executeUpdate(insert);
                    }
                    long ti = System.currentTimeMillis() - t0;
                    String next;
                    try (Statement st = c.createStatement();
                         ResultSet rs = st.executeQuery("SELECT MAX(check_time) FROM ("
                                 + " SELECT check_time FROM " + SRC + ".patient_info_lis_item"
                                 + " WHERE " + w + " ORDER BY check_time LIMIT " + CHUNK + ") t")) {
                        next = rs.next() ? rs.getString(1) : null;
                    }
                    long tc = System.currentTimeMillis() - t0 - ti;
                    grand += n;
                    out.println("  第 " + b + " 批 " + n + " 行，INSERT " + ti + " ms，游标 "
                            + tc + " ms，累计 " + grand + "，已耗 "
                            + (System.currentTimeMillis() - tAll) / 1000 + " s");
                    out.flush();
                    if (n < CHUNK || next == null) {
                        out.println("  末批");
                        break;
                    }
                    last = next;
                } catch (Exception e) {
                    out.println("  第 " + b + " 批【失败】"
                            + (System.currentTimeMillis() - t0) + " ms（累计已耗 "
                            + (System.currentTimeMillis() - tAll) / 1000 + " s）  " + one(e));
                    break;
                }
            }
            out.println();
            out.println("  累计 " + grand + " 行，总耗时 "
                    + (System.currentTimeMillis() - tAll) / 1000 + " s");

            cleanup(out, url);
        }
        System.out.println("已写入 lis-insert-timing.txt");
    }

    private static void cleanup(PrintWriter out, String url) {
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd());
             Statement st = c.createStatement()) {
            st.setQueryTimeout(600);
            int d = st.executeUpdate("DELETE FROM " + DB + ".stg_patient_info_lis_item"
                    + " WHERE load_batch = '" + BATCH + "'");
            out.println("  清理 " + d + " 行");
        } catch (Exception e) {
            out.println("  【清理失败】需手工删 load_batch='" + BATCH + "': " + one(e));
        }
    }

    private static String one(Exception e) {
        String s = e.getMessage() == null ? e.toString() : e.getMessage();
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 100 ? s.substring(0, 100) : s;
    }
}
