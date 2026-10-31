import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * 端到端验证 CORE 维表加载：抽 STG patient_info → 跑 CoreDimLoader → 核对三层规模。
 *
 * <p><b>为什么要走真库：</b>CoreDimPlanner 的 18 项单测只证明「给定输入算出正确结果」。
 * 真正容易出错的是它前后两段：STG 的时间列读出是否正常、
 * dim_patient 的 IDENTITY 代理键能否正确回读、三层的键是否接得上。
 * 这三件事都只在真库上才会暴露。
 *
 * <p>跑完核对三件事：
 * <ol>
 *   <li>dim_patient 行数 ≈ 源 distinct his_no（患者数不能等于停留数）；</li>
 *   <li>dim_encounter 行数 ≈ 源 distinct serial_no；</li>
 *   <li>dim_stay 行数 = 源有效停留数 − 排除数。</li>
 * </ol>
 * 若第二项等于患者数，说明又退回了用 in_hospital_no 当住院键。
 */
public class CoreDimLoadE2E {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    static final String BATCH = "20261031";

    /** 供 CoreDimRunner 等同类探针引用 */
    static String getBatch() {
        return BATCH;
    }

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        Class.forName("dm.jdbc.driver.DmDriver");

        try (PrintWriter out = new PrintWriter(
                new File("core-dim-load-e2e.txt"), StandardCharsets.UTF_8)) {

            out.println("load_batch = " + BATCH);

            out.println();
            out.println("########## A 院 MariaDB ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd())) {
                loadStg(out, c, true);
                CoreDimRunner.run(c, DmEnv.myUrl(), DmEnv.myUser(), DmEnv.myPwd(), out);
                verify(out, c);
            }

            out.println();
            out.println("########## B 院 达梦 ##########");
            try (Connection c = DriverManager.getConnection(
                    DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd())) {
                loadStg(out, c, false);
                CoreDimRunner.run(c, DmEnv.dmUrl(), DmEnv.dmUser(), DmEnv.dmPwd(), out);
                verify(out, c);
            }
        }
        System.out.println("已写入 core-dim-load-e2e.txt");
    }

    /** 先把 stg_patient_info 灌满（用 INSERT ... SELECT 全量搬，只有 6~7 千行） */
    private static void loadStg(PrintWriter out, Connection c, boolean mysql) {
        String cols = "src_record_id, in_hospital_no, in_hospital_serial_no, in_hospital_his_no,"
                + " gender, age, age_unit, birth_time, ward_code, ward_name,"
                + " in_hospital_time, out_hospital_time, in_depart_time, out_depart_time,"
                + " out_vest_type, src_del_flag, src_del_time, load_batch";
        String sel = "CAST(id AS VARCHAR(96)), CAST(in_hospital_no AS VARCHAR(96)),"
                + " CAST(in_hospital_serial_no AS VARCHAR(96)),"
                + " CAST(in_hospital_his_no AS VARCHAR(96)), CAST(gender AS VARCHAR(30)),"
                + " CAST(age AS VARCHAR(30)), CAST(age_unit AS VARCHAR(30)), birthday,"
                + " CAST(ward_code AS VARCHAR(96)), CAST(ward_name AS VARCHAR(150)),"
                + " in_hospital_time, out_hospital_time, in_depart_time, out_depart_time,"
                + " CAST(out_vest_type AS VARCHAR(1)), CAST(del_flag AS VARCHAR(1)),"
                + " del_time, '" + BATCH + "'";

        try (Statement st = c.createStatement()) {
            st.setQueryTimeout(180);
            int del = st.executeUpdate("DELETE FROM " + DB + ".stg_patient_info"
                    + " WHERE load_batch = '" + BATCH + "'");
            out.println("  清理旧批次 " + del + " 行");

            String sql = "INSERT INTO " + DB + ".stg_patient_info (" + cols + ")"
                    + " SELECT " + sel + " FROM " + SRC + ".patient_info WHERE del_flag = 0";
            int n = st.executeUpdate(sql);
            out.println("  stg_patient_info 本批写入 " + n + " 行");
        } catch (Exception e) {
            out.println("  STG 灌数失败: " + one(e.getMessage()));
        }
    }

    private static void verify(PrintWriter out, Connection c) {
        out.println("  --- 三层维表行数 ---");
        for (String t : new String[]{"dim_patient", "dim_encounter", "dim_stay",
                "map_stay", "map_patient", "map_encounter"}) {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + DB + "." + t)) {
                out.println("    " + String.format("%-16s", t) + " = "
                        + (rs.next() ? rs.getLong(1) : -1));
            } catch (Exception e) {
                out.println("    " + t + " -> " + one(e.getMessage()));
            }
        }

        out.println("  --- 基线（源侧去重数，供对照）---");
        String[] checks = {
                "源有效停留", "SELECT COUNT(*) FROM " + SRC + ".patient_info WHERE del_flag = 0",
                "源 distinct his_no", "SELECT COUNT(DISTINCT in_hospital_his_no) FROM " + SRC
                        + ".patient_info WHERE del_flag = 0",
                "源 distinct serial_no", "SELECT COUNT(DISTINCT in_hospital_serial_no) FROM " + SRC
                        + ".patient_info WHERE del_flag = 0",
                "源 distinct in_hospital_no", "SELECT COUNT(DISTINCT in_hospital_no) FROM " + SRC
                        + ".patient_info WHERE del_flag = 0",
        };
        for (int i = 0; i < checks.length; i += 2) {
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(checks[i + 1])) {
                out.println("    " + String.format("%-26s", checks[i]) + " = "
                        + (rs.next() ? rs.getLong(1) : -1));
            } catch (Exception e) {
                out.println("    " + checks[i] + " -> " + one(e.getMessage()));
            }
        }

        out.println("  --- map_stay 的匹配状态分布 ---");
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT match_status, COUNT(*) FROM " + DB
                     + ".map_stay GROUP BY match_status ORDER BY match_status")) {
            while (rs.next()) {
                out.println("    " + rs.getString(1) + " -> " + rs.getLong(2));
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }

        out.println("  --- dim_stay 结局分布（应与源 out_vest_type 分布一致）---");
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT outcome, COUNT(*) FROM " + DB
                     + ".dim_stay GROUP BY outcome ORDER BY outcome")) {
            while (rs.next()) {
                out.println("    " + rs.getString(1) + " -> " + rs.getLong(2));
            }
        } catch (Exception e) {
            out.println("    失败: " + one(e.getMessage()));
        }
    }

    static String one(String s) {
        if (s == null) {
            return "null";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }
}
