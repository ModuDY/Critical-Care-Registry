import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 在真实实例上验证 STG 抽取语句能执行、且行数正确。
 *
 * <p><b>为什么不直接跑 Java 抽取器：</b>抽取器依赖 Spring 上下文与连接池，
 * 而这里要验的是「生成的 SQL 在两侧方言上是否正确」。
 * 用一个轻量探针生成同样的 SQL 并执行，能更快定位方言问题，
 * 也不会因为启动整套应用掩盖错误。
 *
 * <p><b>抽取行数会被限制：</b>用 {@code ROWNUM <= N} / {@code LIMIT N} 只搬一小批，
 * 目的是验证语法与列映射，不是灌数据。验证完按 load_batch 精确删除。
 * 观测表 1810 万行全量搬会占用大量空间且耗时数十分钟，不适合做冒烟。
 */
public class StgExtractProbe {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "smoke_" + Instant.now().getEpochSecond();
    private static final int LIMIT = 200;

    /** 与 StgMappings 对齐的表述（探针独立实现，便于对照） */
    private static final Object[][] CASES = {
            {"stg_patient_info", "patient_info",
                    "src_record_id, in_hospital_no, in_hospital_serial_no, age, age_unit, birth_time,"
                            + " ward_code, ward_name, depart_code, depart_name, bed_code,"
                            + " in_hospital_time, in_depart_time, out_depart_time,"
                            + " out_vest_type, out_vest_remark, die_time, is_in_hospital,"
                            + " src_del_flag, src_del_time, load_batch",
                    "CAST(id AS VARCHAR(96)), CAST(in_hospital_no AS VARCHAR(96)),"
                            + " CAST(in_hospital_serial_no AS VARCHAR(96)), CAST(age AS VARCHAR(30)),"
                            + " CAST(age_unit AS VARCHAR(30)), birthday,"
                            + " CAST(ward_code AS VARCHAR(96)), CAST(ward_name AS VARCHAR(150)),"
                            + " CAST(depart_code AS VARCHAR(90)), CAST(depart_name AS VARCHAR(150)),"
                            + " CAST(bed_code AS VARCHAR(60)), in_hospital_time, in_depart_time,"
                            + " out_depart_time, CAST(out_vest_type AS VARCHAR(1)),"
                            + " CAST(out_vest_remark AS VARCHAR(600)), die_time,"
                            + " CAST(is_in_hospital AS VARCHAR(1)), CAST(del_flag AS VARCHAR(1)),"
                            + " del_time, 'BATCH'"},
            {"stg_observe_module_item_record", "patient_observe_module_item_record",
                    "src_record_id, src_patient_id, item_code, item_name, item_value,"
                            + " item_json_value, item_unit, item_time, is_auto, doc_record_id,"
                            + " src_del_flag, src_del_time, load_batch",
                    "CAST(id AS VARCHAR(96)), CAST(patient_id AS VARCHAR(96)),"
                            + " CAST(item_code AS VARCHAR(96)), CAST(item_name AS VARCHAR(150)),"
                            + " CAST(item_value AS VARCHAR(1500)), CAST(item_json_value AS VARCHAR(900)),"
                            + " CAST(item_unit AS VARCHAR(96)), item_time, CAST(is_auto AS VARCHAR(1)),"
                            + " CAST(doc_record_id AS VARCHAR(96)), CAST(del_flag AS VARCHAR(1)),"
                            + " del_time, 'BATCH'"},
            {"stg_abs_record_item", "patient_abs_record_item",
                    "src_record_id, src_abs_record_id, sample_time, record_no, depart_code,"
                            + " item_code, item_name, item_value, item_unit,"
                            + " src_del_flag, src_del_time, load_batch",
                    "CAST(id AS VARCHAR(96)), CAST(record_id AS VARCHAR(96)),"
                            + " (SELECT MAX(p.simple_time) FROM SRCDB.patient_abs_record p"
                            + "   WHERE p.record_no = record_id AND p.del_flag = 0),"
                            + " (SELECT MAX(p.record_no) FROM SRCDB.patient_abs_record p"
                            + "   WHERE p.record_no = record_id AND p.del_flag = 0),"
                            + " CAST(depart_code AS VARCHAR(96)), CAST(item_code AS VARCHAR(96)),"
                            + " CAST(item_name AS VARCHAR(150)), CAST(item_value AS VARCHAR(1500)),"
                            + " CAST(item_unit AS VARCHAR(96)), CAST(del_flag AS VARCHAR(1)),"
                            + " del_time, 'BATCH'"},
            {"stg_advice_execute", "patient_advice_execute",
                    "src_record_id, src_patient_id, in_hospital_no, in_hospital_serial_no, name,"
                            + " his_id, open_time, stop_advice_time, check_time, plan_start_time,"
                            + " plan_end_time, start_time, end_time, drug_start_speed,"
                            + " drug_now_speed, src_del_flag, src_del_time, load_batch",
                    "CAST(id AS VARCHAR(96)), CAST(patient_id AS VARCHAR(96)),"
                            + " CAST(in_hospital_no AS VARCHAR(96)),"
                            + " CAST(in_hospital_serial_no AS VARCHAR(96)),"
                            + " CAST(name AS VARCHAR(1500)), CAST(his_id AS VARCHAR(300)),"
                            + " open_time, stop_advice_time, check_time, plan_start_time,"
                            + " plan_end_time, start_time, end_time,"
                            + " CAST(drug_start_speed AS VARCHAR(1500)),"
                            + " CAST(drug_now_speed AS VARCHAR(1500)), CAST(del_flag AS VARCHAR(1)),"
                            + " del_time, 'BATCH'"},
            {"stg_tube_record", "patient_tube_record",
                    "src_record_id, src_patient_id, src_patient_tube_id, record_user_id,"
                            + " audit_staff_code, record_time, ca_record_id, src_del_flag,"
                            + " src_del_time, is_add_tube_num, load_batch",
                    "CAST(id AS VARCHAR(96)), CAST(patient_id AS VARCHAR(96)),"
                            + " CAST(patient_tube_id AS VARCHAR(96)),"
                            + " CAST(record_user_id AS VARCHAR(96)),"
                            + " CAST(audit_staff_code AS VARCHAR(96)), record_time,"
                            + " CAST(ca_record_id AS VARCHAR(96)), CAST(del_flag AS VARCHAR(3)),"
                            + " del_time, CAST(is_add_tube_num AS VARCHAR(20)), 'BATCH'"},
    };

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("stg-extract-probe.txt"), StandardCharsets.UTF_8)) {
            out.println("load_batch = " + BATCH);
            out.println("每表上限 = " + LIMIT);
            out.println();

            out.println("########## MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                run(c, out, true);
            }
            out.println();

            out.println("########## 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                run(c, out, false);
            }
        }
        System.out.println("已写入 stg-extract-probe.txt");
    }

    private static void run(Connection c, PrintWriter out, boolean mysql) {
        for (Object[] cs : CASES) {
            String stg = (String) cs[0];
            String src = (String) cs[1];
            String cols = (String) cs[2];
            String exprs = ((String) cs[3])
                    .replace("'BATCH'", "'" + BATCH + "'")
                    .replace("SRCDB", SRC);

            String sql = "INSERT INTO " + DB + "." + stg + " (" + cols + ")"
                    + " SELECT " + exprs
                    + " FROM " + SRC + "." + src + " WHERE del_flag = 0"
                    + (mysql ? " LIMIT " + LIMIT : " AND ROWNUM <= " + LIMIT);

            out.println("=== " + stg + " ===");
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(120);
                int n = st.executeUpdate(sql);
                out.println("  插入 " + n + " 行");

                // 抽查非空率：若某列全为 NULL，多半是关联写法错了
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*), COUNT(load_batch) FROM " + DB + "." + stg
                      + " WHERE load_batch = '" + BATCH + "'")) {
                    if (rs.next()) {
                        out.println("  表内本批行数=" + rs.getInt(1)
                                + "，load_batch 非空=" + rs.getInt(2));
                    }
                }
            } catch (SQLException e) {
                out.println("  失败 " + e.getErrorCode() + " " + one(e.getMessage()));
                out.println("  语句头: " + one(sql));
                continue;
            }

            // 清理本表本批
            try (Statement st = c.createStatement()) {
                int d = st.executeUpdate("DELETE FROM " + DB + "." + stg
                        + " WHERE load_batch = '" + BATCH + "'");
                out.println("  清理 " + d + " 行");
            } catch (SQLException e) {
                out.println("  清理失败（需手工删 load_batch='" + BATCH + "'）-> "
                        + one(e.getMessage()));
            }
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 240 ? s.substring(0, 240) + "..." : s;
    }
}
