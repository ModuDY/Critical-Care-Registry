package com.ccr.web.stats.pack;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.QueryDialect;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 出包审计的读回（既有 {@code research_export} 表 + 任务表 join）。
 *
 * <p><b>【本类的核心约束】查询必须用 {@code LIKE 'pack:%'} 正向过滤。</b>
 * <ul>
 *   <li><b>为什么不用反向过滤（{@code NOT LIKE 'chart:%'}）：</b>反向过滤的语义是
 *       「除了我知道的那一种，其余全算」。于是将来任何新增的 {@code dataset_code}
 *       形态（新的导出通路、临时的调试前缀、某次手工修数）都会<b>默认</b>被纳入
 *       出包列表，而没有人会记得回来改这个条件。正向过滤的失效方向相反：
 *       新增形态默认不进列表，最多是「新功能暂时看不到历史」——这种缺陷有人报，
 *       而前一种（列表里混进别人的导出记录）没有任何人会报，因为它看起来正常。</li>
 *   <li><b>为什么这条纪律必须真的这么写：</b>真库里存在 121 行 {@code chart:*}
 *       历史记录（图表导出每次都写一行）。正向过滤把它们全部容忍在外，
 *       而反向过滤只要有人加一个新前缀就破功。</li>
 * </ul>
 *
 * <p><b>为什么 {@code file_size = 0} 要读成 {@code null}：</b>该列
 * {@code DEFAULT 0}，而回填失败的路径只记日志（{@code ExportService} 的既有行为）。
 * 0 与「回填失败」在库里不可区分，界面若显示「0 B」会让接收方以为拿到了一个空包。
 * 故读取侧一律把 0 转成 null，由调用方显示「未知（回填失败）」——与 manifest
 * 缺失显示「(未取到)」是同一条纪律：<b>宁可说不知道，不可给一个假的确定值。</b>
 *
 * <p><b>为什么一次查询就 join 任务表，而不是先读审计再逐行查任务：</b>
 * 列表默认取最近 50 行，逐行查会变成 50 次往返；而这两张表靠
 * {@code export_code} 一一对应（任务表上该列有唯一约束）。
 * 用一条 {@code LEFT JOIN} 就够，且 {@code LEFT} 是必需的：审计行可能在
 * 任务行被清理之后仍然存在（审计只增不删），那时任务侧三列为 null，
 * 界面显示「记录在、文件不可下载」——这正是要表达的事实。
 */
@Service
public class PackAuditReader {

    /** 列表默认条数，与任务列表一致（分页属后续任务） */
    static final int LIST_LIMIT = 50;

    private final DataSourceRegistry registry;
    private final String db;

    public PackAuditReader(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        String schema = props.getResearch().getSchemas().getResearch();
        if (schema == null || schema.isBlank()) {
            throw new IllegalStateException(
                    "datasources.research.schemas.research 未配置，无法读取导出审计表");
        }
        this.db = schema;
    }

    /**
     * 一行出包审计。
     *
     * @param exportCode   批次号
     * @param datasetCode  数据集编码（已去掉 {@code pack:} 前缀）
     * @param packId       内容身份；任务行不存在时为 null
     * @param taskId       任务主键；任务行不存在时为 null
     * @param recipient    接收方
     * @param purpose      用途
     * @param exportBy     操作人
     * @param fileCount    包内文件数（该列存的是文件数，不是病例数）
     * @param fileSize     ZIP 字节数；<b>null 表示未知（回填失败）</b>，不是 0
     * @param createTime   外发时间
     * @param downloadable 磁盘上是否还有可下载的文件
     * @param note         审计说明原文（界面解析「校验=…」短码用）
     */
    public record AuditRow(String exportCode, String datasetCode, String packId, Long taskId,
                           String recipient, String purpose, String exportBy, int fileCount,
                           Long fileSize, Instant createTime, boolean downloadable, String note) {
    }

    /**
     * 读取出包审计。
     *
     * <p><b>账号过滤是权限边界，不是便利功能：</b>接收方与用途属于外发信息，
     * {@code RESEARCHER} 只能看到自己发起的那些；{@code ADMIN} 可看全部。
     * 传 {@code scope=all} 而 {@code admin=false} 时明确抛错而不是静默降级——
     * 静默降级会让调用方以为「看的是全部」，从而在界面上给出错误的范围声明。
     *
     * @param scope {@code mine} | {@code all}
     * @param user  当前账号；{@code scope=mine} 时必填
     * @param admin 是否管理员
     */
    public List<AuditRow> list(String scope, String user, boolean admin) {
        boolean all = "all".equalsIgnoreCase(scope == null ? "" : scope.trim());
        if (all && !admin) {
            throw new IllegalArgumentException("scope=all 需要管理员权限；研究者只能看自己的出包记录");
        }
        if (!all && (user == null || user.isBlank())) {
            throw new IllegalArgumentException("scope=mine 需要当前账号，否则无法过滤");
        }

        String sql = "SELECT e.export_code, e.dataset_code, e.recipient, e.purpose, "
                // row_count 必须出现在这里：readRow 要读它，漏选时 rs.getLong("row_count")
                // 直接抛「Unknown label」，整个审计列表 500，而 SQL 本身语法完全正确——
                // 这种错不会在编译期暴露，只能靠端点测试发现。
                + "       e.export_by, e.row_count, e.create_time, e.file_size, e.desensitize_note, "
                + "       t.id AS task_id, t.pack_id, t.zip_path, t.run_status "
                + "FROM " + db + ".research_export e "
                + "LEFT JOIN " + db + ".research_pack_task t ON t.export_code = e.export_code "
                // 【正向过滤，理由见类注释】条件是常量，不接受任何调用方拼入
                + "WHERE e.dataset_code LIKE 'pack:%' AND e.del_flag = '0' "
                + (all ? "" : "AND e.export_by = ? ")
                + "ORDER BY e.create_time DESC, e.id DESC";

        DataSource ds = registry.getResearch();
        try (Connection c = ds.getConnection()) {
            // 两个方言的「限 N 行」不同（LIMIT / ROWNUM），必须按连接方言选
            String limited = QueryDialect.limit(sql, LIST_LIMIT, QueryDialect.isMysql(c));
            try (PreparedStatement ps = c.prepareStatement(limited)) {
                if (!all) {
                    ps.setString(1, user);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<AuditRow> out = new ArrayList<>();
                    while (rs.next()) {
                        out.add(readRow(rs));
                    }
                    return out;
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取出包审计失败: " + e.getMessage(), e);
        }
    }

    private static AuditRow readRow(ResultSet rs) throws SQLException {
        String rawDs = rs.getString("dataset_code");
        String ds = rawDs == null ? "" : rawDs;
        if (ds.startsWith(PackAuditWriter.DATASET_PREFIX)) {
            ds = ds.substring(PackAuditWriter.DATASET_PREFIX.length());
        }
        long size = rs.getLong("file_size");
        // 0 == 未回填（理由见类注释），读成 null 而不是 0
        Long sizeOrNull = rs.wasNull() || size == 0 ? null : size;

        long taskId = rs.getLong("task_id");
        Long taskOrNull = rs.wasNull() ? null : taskId;
        String packId = rs.getString("pack_id");
        String zipPath = rs.getString("zip_path");
        String status = rs.getString("run_status");
        boolean ready = PackStatus.READY.code().equals(status);
        boolean downloadable = ready && zipPath != null && !zipPath.isBlank();

        Timestamp created = rs.getTimestamp("create_time");
        return new AuditRow(rs.getString("export_code"), ds, packId, taskOrNull,
                rs.getString("recipient"), rs.getString("purpose"), rs.getString("export_by"),
                (int) rs.getLong("row_count"), sizeOrNull,
                created == null ? null : created.toInstant(), downloadable,
                rs.getString("desensitize_note"));
    }

    /**
     * 从审计说明里取校验结论短码（{@code PASS} / {@code FAIL}）。
     *
     * <p><b>解析失败一律返回 {@code null}，由调用方显示「未预检」。</b>
     * 保守方向是硬要求：说明列是自由文本，格式在将来可能变；把解析失败
     * 猜成「可出包」会让用户在数据集列表上看到一个并不存在的结论。
     * 而「未预检」是中性两字，没有警告色，也不是错误——它只说明「这次没有结论」。
     */
    public static String verdictOf(String note) {
        if (note == null) {
            return null;
        }
        int i = note.indexOf("校验=");
        if (i < 0) {
            return null;
        }
        String rest = note.substring(i + "校验=".length());
        int end = rest.indexOf(';');
        String code = end < 0 ? rest : rest.substring(0, end);
        code = code.trim();
        return "PASS".equals(code) || "FAIL".equals(code) ? code : null;
    }
}
