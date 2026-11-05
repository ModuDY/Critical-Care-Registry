package com.ccr.etl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;

/**
 * 增量抽取的<b>表级</b>水位线：记住「上次跑到哪」，跨批次有效。
 *
 * <p><b>为什么必须有这一层——现有 011 检查点的语义不够：</b>
 * {@link EtlCheckpoint} 的键是 {@code (task_code, load_batch)}，水位线<b>绑在批次上</b>。
 * 批号由调度器按日期生成（{@code yyyyMMdd}），每天一个新批号，
 * 于是「换批号 = 水位线归零 = 从 0 重新扫全表」。
 * 这就是每天全量重搬一遍、数据翻倍膨胀的根因（实测 STG 三批并存：
 * {@code 20261101}、{@code 20261105}、{@code full-20261101}）。
 *
 * <p>本类的键是 {@code (task_code, src_table)}：水位线跟着<b>源表</b>走。
 * 换批号不影响它，抽取从上次停下的位置继续。
 *
 * <p><b>两层分工（不是重复实现）：</b>
 * <table border="1">
 *   <tr><th>表</th><th>键</th><th>回答的问题</th></tr>
 *   <tr><td>{@code job_etl_checkpoint} (011)</td><td>(task, batch)</td>
 *       <td>这一次没跑完，从哪继续</td></tr>
 *   <tr><td>{@code job_etl_watermark} (019)</td><td>(task, src_table)</td>
 *       <td>上一次跑完了，下次从哪开始</td></tr>
 * </table>
 *
 * <p><b>为什么游标类型要显式存而不是靠猜：</b>
 * 观测/评分/出入量/用药用源表 {@code id}（BIGINT，严格递增）；
 * LIS 用 {@code check_time}（TIMESTAMP，因为它的源 id 是 32 位随机 UUID，无序）。
 * 两者都以 VARCHAR 存字符串无损表达，但若同一任务后来换了口径，
 * 按旧类型解析会<b>静默错位</b>——例如把 {@code 2026-11-05 12:00:00} 当数字用。
 * 类型不符时宁可拒绝续跑，也不能猜。
 */
public class EtlWatermark {

    /** 游标类型：源表自增 id，可直接按数值比较 */
    public static final String TYPE_ID = "id";
    /** 游标类型：时间戳，必须按时间类型比较与格式化 */
    public static final String TYPE_TIME = "check_time";

    private static final String TABLE = "job_etl_watermark";
    private static final Logger log = LoggerFactory.getLogger(EtlWatermark.class);

    private final String db;

    public EtlWatermark(String db) {
        if (db == null || db.isBlank()) {
            throw new IllegalArgumentException("科研库名不能为空");
        }
        this.db = db;
    }

    /**
     * 读增量起点。
     *
     * <p><b>返回 {@code null} 表示首次运行</b>，调用方应据此决定起点
     * （通常是「源表现有最大游标」，把历史视为已完成，而不是从 0 重搬）。
     *
     * <p><b>表不存在时返回 {@code null} 并只打一次 WARN</b>：已有部署可能还没执行
     * 019 脚本。此时退化为全量是能跑的（只是浪费），而直接抛异常等于
     * 「没跑 DDL 整条通道不能用」。
     *
     * @param expectedType 调用方期望的游标类型；与库中记录不符时抛异常
     * @throws SQLException 类型不符、或游标不是该类型的合法值
     */
    public String read(Connection c, String taskCode, String srcTable, String expectedType)
            throws SQLException {
        String sql = "SELECT watermark, watermark_type FROM " + db + "." + TABLE
                + " WHERE task_code = ? AND src_table = ? AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, taskCode);
            ps.setString(2, srcTable);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String value = rs.getString(1);
                String storedType = rs.getString(2);
                // 类型不符必须拒绝：静默转换会把时间戳当数字，或把 bigint 当时间
                if (storedType != null && !storedType.equals(expectedType)) {
                    throw new SQLException("水位线类型不符，拒绝续跑：task=" + taskCode
                            + " 源表=" + srcTable
                            + " 库中记录=" + storedType + " 本次期望=" + expectedType
                            + "。请人工确认该通道的游标口径后再改 job_etl_watermark");
                }
                return value;
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.warn("水位线表 {}.{} 不存在，本次将退化为全量抽取（无法增量）。"
                        + "请执行 deploy/sql/*/019_etl_watermark.sql", db, TABLE);
                return null;
            }
            throw e;
        }
    }

    /**
     * 推进水位线。必须在<b>数据提交之后</b>调用，否则崩溃会留下「已记录进度但数据没落库」。
     *
     * <p><b>只前进不后退</b>：若本次算出的新水位线不高于库中现值，静默保持原值。
     * 原因——回看窗口、补跑旧窗口、源表回滚等场景都会让本次算出的值更小；
     * 一旦把水位线往回写，下次会重搬一大段，而且这段在多次抖动后会反复重搬。
     * 真正的回滚需要人工介入，不该由自动流程决定。
     */
    public void advance(Connection c, String taskCode, String srcTable,
                        String watermarkType, String newWatermark, long deltaRows)
            throws SQLException {
        if (newWatermark == null || newWatermark.isBlank()) {
            return;
        }
        String current = read(c, taskCode, srcTable, watermarkType);
        if (current != null && compare(watermarkType, newWatermark, current) <= 0) {
            log.debug("水位线未前进（{} {} 现值={} 本次={}），跳过", taskCode, srcTable,
                    current, newWatermark);
            return;
        }
        Instant now = Instant.now();
        // 先 UPDATE，影响 0 行再 INSERT：DM 与 MariaDB 都不支持通用 UPSERT，
        // 而 MERGE 在 DM 上对 IDENTITY 列有限制（同 EtlCheckpoint 的处理）
        String update = "UPDATE " + db + "." + TABLE
                + " SET watermark = ?, watermark_type = ?, loaded_count = loaded_count + ?,"
                + " update_time = ?"
                + " WHERE task_code = ? AND src_table = ?";
        String insert = "INSERT INTO " + db + "." + TABLE
                + " (task_code, src_table, watermark, watermark_type, loaded_count,"
                + " del_flag, create_time, update_time)"
                + " VALUES (?, ?, ?, ?, ?, '0', ?, ?)";
        try {
            int affected;
            try (PreparedStatement ps = c.prepareStatement(update)) {
                ps.setString(1, newWatermark);
                ps.setString(2, watermarkType);
                ps.setLong(3, deltaRows);
                ps.setTimestamp(4, Timestamp.from(now));
                ps.setString(5, taskCode);
                ps.setString(6, srcTable);
                affected = ps.executeUpdate();
            }
            if (affected == 0) {
                try (PreparedStatement ps = c.prepareStatement(insert)) {
                    ps.setString(1, taskCode);
                    ps.setString(2, srcTable);
                    ps.setString(3, newWatermark);
                    ps.setString(4, watermarkType);
                    ps.setLong(5, deltaRows);
                    ps.setTimestamp(6, Timestamp.from(now));
                    ps.setTimestamp(7, Timestamp.from(now));
                    ps.executeUpdate();
                }
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                log.warn("水位线表不存在，跳过推进（本次数据已落库，但下次会从旧起点重搬）: {}",
                        e.getMessage());
                return;
            }
            throw e;
        }
    }

    /**
     * 比较两个游标值。
     *
     * <p><b>为什么时间类型不能直接字符串比较：</b>{@code '2026-11-5 9:00'} 与
     * {@code '2026-11-05 09:00:00'} 字典序与实际时间序相反。
     * 故时间类型先归一化成 {@link Timestamp}，id 类型按数值比较
     * （不能用字符串比较：{@code '9' > '10'} 为真，但 9 &lt; 10）。
     *
     * @return 负数表示 {@code a} 早于 {@code b}
     */
    static int compare(String type, String a, String b) throws SQLException {
        try {
            if (TYPE_ID.equals(type)) {
                return Long.compare(Long.parseLong(a.trim()), Long.parseLong(b.trim()));
            }
            return Timestamp.valueOf(normalizeTime(a)).compareTo(Timestamp.valueOf(normalizeTime(b)));
        } catch (RuntimeException e) {
            throw new SQLException("水位线值无法按 " + type + " 解析：" + a + " / " + b, e);
        }
    }

    /**
     * 把各种时间字符串归一成 {@code yyyy-MM-dd HH:mm:ss}，供 {@link Timestamp#valueOf} 解析。
     *
     * <p>JDBC 驱动、{@code toString()}、以及手写的 {@code '2026-11-5 9:00'} 形态都可能出现，
     * 直接 {@code valueOf} 会因位数不足抛异常。
     */
    private static String normalizeTime(String raw) {
        String s = raw.trim().replace('T', ' ');
        if (s.contains(".")) {
            s = s.substring(0, s.indexOf('.'));
        }
        String[] parts = s.split(" ");
        String date = parts[0];
        String time = parts.length > 1 ? parts[1] : "00:00:00";
        String[] d = date.split("-");
        String[] t = time.split(":");
        return String.format("%04d-%02d-%02d %02d:%02d:%02d",
                Integer.parseInt(d[0]), Integer.parseInt(d[1]), Integer.parseInt(d[2]),
                Integer.parseInt(t[0]),
                t.length > 1 ? Integer.parseInt(t[1]) : 0,
                t.length > 2 ? Integer.parseInt(t[2]) : 0);
    }

    private static boolean isMissingTable(SQLException e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String m = msg.toLowerCase();
        // MariaDB 1146 / DM -2107 表不存在；H2 42102
        return m.contains("doesn't exist") || m.contains("不存在")
                || m.contains("not found") || m.contains("1146") || m.contains("-2107");
    }
}
