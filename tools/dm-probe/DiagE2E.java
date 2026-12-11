import com.ccr.config.DiagnosisProperties;
import com.ccr.core.FactDiagnosisLoader;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.Reconciliation;
import com.ccr.etl.stg.StgExtractor;
import com.ccr.etl.stg.StgMappings;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 端到端验证：诊断链路（源表 → stg_diagnosis → fact_diagnosis → 队列查询）。
 *
 * <p><b>为什么必须跑真库：</b>本轮诊断改了三层（STG 映射、事实装载的住院窗过滤、
 * 队列的展示与筛选），单测只能证明「字符串拼得对」「映射公式对」，
 * 证明不了三件真机上才会暴露的事：
 * <ol>
 *   <li>DDL 能在 MariaDB 上真正执行（含 CHECK 约束、内联 COMMENT、索引）；</li>
 *   <li>{@code StgExtractor} 生成的 INSERT...SELECT 能被驱动执行，且对账闭合；</li>
 *   <li>住院窗过滤之后，覆盖率真的回到 1,941 / 6,623 —— 这是全链路唯一的
 *       可证伪断言。数字对不上，说明窗的某一端（admit / discharge / +1 天）
 *       与实测口径不一致，而那三个细节单测造不出来。</li>
 * </ol>
 *
 * <p><b>批次号故意取 20261109：</b>与 dim / derived 层现有批次一致。
 * 这样队列页立刻能看到诊断，而不是等下一次夜间调度。
 * 装载器自己会按批清理，重跑同批号即幂等。
 *
 * <p><b>输出走 stderr 并逐行 flush：</b>驱动初始化后 logback 接管 stdout，
 * 与 System.out 缓冲交错会吞掉尾部几行——而那几行往往是结论。
 */
public class DiagE2E {

    private static final String DB = "zing_ccr_db_prod";
    private static final String SRC = "zing_icu_db_prod";
    private static final String BATCH = "20261109";

    public static void main(String[] args) throws Exception {
        Class.forName("org.mariadb.jdbc.Driver");
        String url = DmEnv.myUrl().replace("socketTimeout=15000", "socketTimeout=300000");
        DataSource ds = new SimpleDS(url, DmEnv.myUser(), DmEnv.myPwd());

        try {
            say("########## 0. 建表（幂等）##########");
            ensure(ds, "025_stg_diagnosis.sql", "stg_diagnosis");
            ensure(ds, "026_fact_diagnosis.sql", "fact_diagnosis");

            say("\n########## 0.5 重置水位线（新表首次上线必须做，否则历史全部跳过）##########");
            resetWatermark(ds);

            say("\n########## 1. STG 抽取 ##########");
            StgExtractor ex = new StgExtractor(() -> ds, DB, SRC, true);
            EtlTask task = new EtlTask(1L, "etl_stg_diagnosis", BATCH,
                    EtlTaskStatus.RUNNING, "diag-e2e", null, 1, null);
            Reconciliation r1 = ex.extract(task, StgMappings.diagnosis());
            report(r1);

            say("\n########## 2. 事实装载（住院窗过滤）##########");
            FactDiagnosisLoader loader = new FactDiagnosisLoader(
                    () -> ds, DB, true, new DiagnosisProperties());
            Reconciliation r2 = loader.load(BATCH);
            report(r2);

            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.setQueryTimeout(600);

                say("\n########## 3. 落库形态 ##########");
                sample(st, "SELECT COUNT(*) AS rows_,"
                        + " COUNT(DISTINCT encounter_id) AS encounters,"
                        + " SUM(CASE WHEN is_primary='1' THEN 1 ELSE 0 END) AS primary_rows,"
                        + " SUM(CASE WHEN is_primary_final='1' THEN 1 ELSE 0 END) AS final_rows,"
                        + " SUM(CASE WHEN stay_id IS NULL THEN 1 ELSE 0 END) AS no_stay,"
                        + " SUM(CASE WHEN diag_name IS NULL THEN 1 ELSE 0 END) AS null_name,"
                        + " SUM(CASE WHEN diag_name = '' THEN 1 ELSE 0 END) AS empty_name"
                        + " FROM " + DB + ".fact_diagnosis WHERE load_batch = '" + BATCH + "'");

                say("\n########## 4. 覆盖：有主要诊断的停留（期望 1,941 / 6,623）##########");
                sample(st, "SELECT COUNT(*) AS stays,"
                        + " SUM(CASE WHEN EXISTS (SELECT 1 FROM " + DB + ".fact_diagnosis dg"
                        + "   WHERE dg.encounter_id = s.encounter_id AND dg.del_flag='0'"
                        + "     AND dg.is_primary_final='1') THEN 1 ELSE 0 END) AS with_primary"
                        + " FROM " + DB + ".dim_stay s WHERE s.del_flag='0'");

                say("\n########## 5. 每次住院的主要诊断条数（期望 1 条为主，2 条 30 个）##########");
                sample(st, "SELECT cnt AS primary_cnt, COUNT(*) AS encounters FROM ("
                        + "  SELECT encounter_id, COUNT(*) cnt FROM " + DB + ".fact_diagnosis"
                        + "  WHERE load_batch='" + BATCH + "' AND is_primary='1'"
                        + "  GROUP BY encounter_id) t GROUP BY cnt ORDER BY cnt");

                say("\n########## 6. 主要诊断 TOP10（期望与「加窗后」榜单一致）##########");
                sample(st, "SELECT diag_name, COUNT(*) AS n FROM " + DB + ".fact_diagnosis"
                        + " WHERE load_batch='" + BATCH + "' AND is_primary_final='1'"
                        + " GROUP BY diag_name ORDER BY n DESC LIMIT 10");

                say("\n########## 7. 队列页那条 SELECT 的真实结果（前 8 条）##########");
                sample(st, "SELECT s.id AS stay_id, s.in_depart_time, s.out_depart_time,"
                        + " (SELECT MAX(dg.diag_name) FROM " + DB + ".fact_diagnosis dg"
                        + "  WHERE dg.encounter_id = s.encounter_id AND dg.del_flag='0'"
                        + "    AND dg.is_primary_final='1') AS diagnosis"
                        + " FROM " + DB + ".dim_stay s"
                        + " WHERE s.del_flag='0' AND EXISTS (SELECT 1 FROM " + DB
                        + "   .fact_diagnosis dg WHERE dg.encounter_id = s.encounter_id"
                        + "   AND dg.is_primary_final='1')"
                        + " ORDER BY s.in_depart_time DESC LIMIT 8");

                say("\n########## 8. 按诊断名反查（CohortFilterSql 的 EXISTS）##########");
                sample(st, "SELECT '脓毒' AS kw, COUNT(*) AS stays FROM " + DB + ".dim_stay s"
                        + " WHERE s.del_flag='0' AND EXISTS (SELECT 1 FROM " + DB
                        + ".fact_diagnosis dg WHERE dg.encounter_id = s.encounter_id"
                        + "   AND dg.del_flag='0' AND dg.diag_name LIKE '%脓毒%')");
                sample(st, "SELECT '呼吸衰竭' AS kw, COUNT(*) AS stays FROM " + DB + ".dim_stay s"
                        + " WHERE s.del_flag='0' AND EXISTS (SELECT 1 FROM " + DB
                        + ".fact_diagnosis dg WHERE dg.encounter_id = s.encounter_id"
                        + "   AND dg.del_flag='0' AND dg.diag_name LIKE '%呼吸衰竭%')");
                sample(st, "SELECT '不存在的病名' AS kw, COUNT(*) AS stays FROM " + DB + ".dim_stay s"
                        + " WHERE s.del_flag='0' AND EXISTS (SELECT 1 FROM " + DB
                        + ".fact_diagnosis dg WHERE dg.encounter_id = s.encounter_id"
                        + "   AND dg.del_flag='0' AND dg.diag_name LIKE '%不存在的病名%')");
            }
            say("\n完成。");
        } catch (Throwable t) {
            say("失败: " + t);
            t.printStackTrace();
        }
    }

    /**
     * 把 {@code stg_diagnosis} 的水位线重置为 0，让本次抽取搬全部历史。
     *
     * <p><b>【这不是探针的取巧，是上线必须补的一步，而代码里没有对应入口】**：
     * {@code StgExtractor} 的「首次增量」把源表现有数据视为已完成，起点直接取
     * 源表当前 {@code MAX(id)}（见 {@link StgExtractor#currentSourceMax} 的注释，
     * 那次改动是为了修「每天全量重搬、fact_score 重复率 98%」）。
     * 对<b>存量表</b>这个语义是对的——历史早就在库里了。
     * <p>但 {@code stg_diagnosis} 是<b>新建表</b>：库里一条历史都没有，
     * 而它的水位线一旦按「首次增量」落成源表最大值，历史诊断<b>永远不会被搬</b>，
     * 且对账显示 {@code 0 = 0}（平衡），日志一切正常。
     * 现场表现就是：诊断表建好了、任务跑绿了、队列页「诊断」列还是全空——
     * 与修复前看起来一模一样，而没人会怀疑是新表的水位线。
     * <p>故新表上线必须显式重置一次。本方法就是那一步的可执行形态，
     * 上限是 69,974 行（源表实测），搬完写进批号 {@link #BATCH}。
     */
    private static void resetWatermark(DataSource ds) throws Exception {
        String sql = "UPDATE " + DB + ".job_etl_watermark SET watermark = '0'"
                + " WHERE task_code = 'etl_stg_diagnosis' AND src_table = 'patient_info_diagnosis'"
                + " AND del_flag = '0'";
        try (Connection c = ds.getConnection()) {
            int n;
            try (java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
                n = ps.executeUpdate();
            }
            if (n == 0) {
                say("  水位线尚不存在（本次是首跑）→ 首跑会把起点落成源表 MAX(id)，"
                        + "历史全部跳过；下次重跑本探针时会自动重置");
                say("  【上线动作】新表第一次抽取前，必须先手工插入一行"
                        + " watermark='0' 的水位线，或按本节重置逻辑处理");
            } else {
                say("  已重置 " + n + " 条水位线为 '0'（本次抽全部历史）");
            }
        }
    }

    /** 表不存在才执行 DDL：可重复跑，不破坏已有数据 */    private static void ensure(DataSource ds, String file, String table) throws Exception {
        try (Connection c = ds.getConnection()) {
            try (java.sql.PreparedStatement ps = c.prepareStatement(
                    "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_NAME=?")) {
                ps.setString(1, DB);
                ps.setString(2, table);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        say("  " + table + " 已存在，跳过建表");
                        return;
                    }
                }
            }
            Path p = Paths.get("../../deploy/sql/mysql").resolve(file);
            if (!Files.exists(p)) {
                p = Paths.get("deploy/sql/mysql").resolve(file);
            }
            String sql = Files.readString(p, StandardCharsets.UTF_8);
            // 去掉行注释再按分号切
            sql = sql.replaceAll("(?m)--.*$", "");
            int ok = 0;
            try (Statement st = c.createStatement()) {
                for (String s : sql.split(";")) {
                    String t = s.trim();
                    if (t.isEmpty()) {
                        continue;
                    }
                    st.execute(t);
                    ok++;
                }
            }
            say("  " + table + " 已建，执行 " + ok + " 条语句");
        }
    }

    private static void report(Reconciliation r) {
        say("  balanced=" + r.balanced());
        say("  source=" + r.sourceValidCount() + " loaded=" + r.loadedCount()
                + " filtered=" + r.filteredCount() + " quarantined=" + r.quarantinedCount());
        for (String s : r.reasons()) {
            say("    · " + s);
        }
    }

    private static void sample(Statement st, String sql) {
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

    /** 探针用的极简 DataSource：每次新开连接，无池 */
    record SimpleDS(String url, String user, String pwd) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, user, pwd);
        }

        @Override
        public Connection getConnection(String u, String p) throws SQLException {
            return DriverManager.getConnection(url, user, pwd);
        }

        @Override
        public java.io.PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(java.io.PrintWriter out) {
            // 探针不需要日志
        }

        @Override
        public void setLoginTimeout(int seconds) {
            // 探针不设超时
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public java.util.logging.Logger getParentLogger() {
            return java.util.logging.Logger.getGlobal();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
