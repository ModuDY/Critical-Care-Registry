import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * 诊断时间的可表示性排查（只读）。
 *
 * <p><b>起因是一真事故：</b>{@code stg_diagnosis} 全量抽取时报
 * <pre>
 *   Error: 1292-22007: Incorrect datetime value: '4025-07-11 16:14:00'
 *   for column `zing_ccr_db_prod`.`stg_diagnosis`.`diag_time` at row 10577
 * </pre>
 * 源表里存在<b>年份写错</b>的诊断时间（4025 年，写了 1000 年的偏移），
 * 而 STG 的 {@code diag_time} 是 {@code TIMESTAMP}（可表示范围 1970-01-01 ~ 2038-01-19），
 * 装不进去 → 整块 5 万行一起回滚，抽取任务直接失败。
 *
 * <p><b>为什么以前没暴露：</b>这张 STG 表从来没跑过全量，一直停在「首次增量」的
 * 0 行状态。所以这不是「回归」，是「第一次真的搬数据才发现源里本来就有这种值」。
 *
 * <p>本探针只回答三件事，用来决定怎么修（而不是先猜再改）：
 * <ol>
 *   <li>这种越界值到底有几行——1 行还是几百行，修法完全不同；</li>
 *   <li>越界的是「太晚」（2038 之后）还是「太早」（1970 之前），还是两者都有；</li>
 *   <li>这些行的诊断名是不是正常内容——若名字正常、只是时间错，那它们本该
 *       在事实层被「住院窗」过滤掉，属于不影响结论的行。</li>
 * </ol>
 *
 * <p>输出走 stderr 逐行 flush，理由同其它探针（logback 接管 stdout 会吞尾部结论）。
 */
public class DiagTimeSanity {

    private static final String SRC = "zing_icu_db_prod";
    private static final String T = "patient_info_diagnosis";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=300000");
        try (Connection c = DriverManager.getConnection(url, DmEnv.myUser(), DmEnv.myPwd())) {
            try (Statement st = c.createStatement()) {
                st.setQueryTimeout(300);

                say("########## 1. 源列类型 ##########");
                q(st, "列定义", "SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE"
                        + " FROM information_schema.COLUMNS WHERE TABLE_SCHEMA='" + SRC
                        + "' AND TABLE_NAME='" + T + "' AND COLUMN_NAME IN ('diag_time','id','diag_name')");

                say("\n########## 2. 时间范围与越界计数 ##########");
                q(st, "范围与越界", "SELECT COUNT(*) AS total,"
                        + " MIN(diag_time) AS min_t, MAX(diag_time) AS max_t,"
                        + " SUM(CASE WHEN diag_time IS NULL THEN 1 ELSE 0 END) AS null_t,"
                        + " SUM(CASE WHEN diag_time < '1970-01-01 00:00:01' THEN 1 ELSE 0 END) AS before_1970,"
                        + " SUM(CASE WHEN diag_time >= '2038-01-19 03:14:08' THEN 1 ELSE 0 END) AS after_2038,"
                        + " SUM(CASE WHEN diag_time >= '2038-01-19 03:14:08'"
                        + "       OR diag_time < '1970-01-01 00:00:01' THEN 1 ELSE 0 END) AS out_of_range"
                        + " FROM " + SRC + "." + T);

                say("\n########## 3. 越界行的年份分布（看是不是同一个错法）##########");
                q(st, "越界年份", "SELECT YEAR(diag_time) AS y, COUNT(*) AS n"
                        + " FROM " + SRC + "." + T
                        + " WHERE diag_time >= '2038-01-19 03:14:08'"
                        + "    OR diag_time < '1970-01-01 00:00:01'"
                        + " GROUP BY YEAR(diag_time) ORDER BY y");

                say("\n########## 4. 越界行的明细（最多 30 条）##########");
                q(st, "越界明细", "SELECT id, patient_id, diag_time, diag_name, diag_type_name, del_flag"
                        + " FROM " + SRC + "." + T
                        + " WHERE diag_time >= '2038-01-19 03:14:08'"
                        + "    OR diag_time < '1970-01-01 00:00:01'"
                        + " ORDER BY diag_time LIMIT 30");

                say("\n########## 5. 这些行的患者是否有别的正常诊断（判断丢弃的代价）##########");
                q(st, "越界患者的诊断数", "SELECT t2.pid, COUNT(d2.id) AS all_diag,"
                        + " SUM(CASE WHEN d2.diag_time BETWEEN '1970-01-01 00:00:01'"
                        + "   AND '2038-01-19 03:14:08' THEN 1 ELSE 0 END) AS normal_time"
                        + " FROM (SELECT DISTINCT patient_id AS pid FROM " + SRC + "." + T
                        + "   WHERE diag_time >= '2038-01-19 03:14:08'"
                        + "      OR diag_time < '1970-01-01 00:00:01') t2"
                        + " JOIN " + SRC + "." + T + " d2 ON d2.patient_id = t2.pid"
                        + " GROUP BY t2.pid ORDER BY t2.pid LIMIT 30");

                say("\n########## 6. 若按「越界即 NULL」处理，事实层的覆盖会不会变 ##########");
                q(st, "越界且主要诊断", "SELECT COUNT(*) AS n FROM " + SRC + "." + T
                        + " WHERE diag_type_name = '主要诊断'"
                        + "   AND (diag_time >= '2038-01-19 03:14:08'"
                        + "     OR diag_time < '1970-01-01 00:00:01')");
            }
        } catch (Throwable t) {
            say("失败: " + t);
            t.printStackTrace();
        }
    }

    private static void q(Statement st, String label, String sql) {
        say("[" + label + "]");
        try (ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            StringBuilder head = new StringBuilder();
            for (int i = 1; i <= n; i++) {
                if (i > 1) {
                    head.append(" | ");
                }
                head.append(md.getColumnLabel(i));
            }
            say("  " + head);
            int rows = 0;
            while (rs.next() && rows < 40) {
                StringBuilder line = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    if (i > 1) {
                        line.append(" | ");
                    }
                    line.append(rs.getString(i));
                }
                say("  " + line);
                rows++;
            }
            if (rows == 0) {
                say("  （无行）");
            }
        } catch (Throwable t) {
            say("  查询失败: " + t);
        }
    }

    private static void say(String s) {
        System.err.println(s);
        System.err.flush();
    }
}
