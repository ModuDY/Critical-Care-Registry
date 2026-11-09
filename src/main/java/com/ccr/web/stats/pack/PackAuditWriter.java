package com.ccr.web.stats.pack;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ThreadLocalRandom;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.stats.export.ChartExportController;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 研究包的外发审计写入（复用既有的 {@code research_export} 表）。
 *
 * <p><b>为什么复用那张表，而不是新建一张 {@code research_pack_audit}：</b>
 * 那张表的建表注释已经把它的语义定死为「一行一次导出，用于事后追溯外发」。
 * 研究包也是一次外发，与数据集导出、图表导出是同构的三条通路。
 * 另建一张表等于把「谁在什么时候把什么给了谁」拆成两处，而事后追责时
 * 没有人会记得去第二张表里找——那正是外发审计最容易失效的形态。
 *
 * <p><b>为什么这里只写不删、且不提供任何删除入口：</b>
 * 能删的审计不叫审计。即使写错了也不删（删掉一行会让「有没有外发过」这个问题
 * 永远无法回答）；需要作废时另写一行说明，让两次记录并排存在。
 *
 * <p><b>为什么写入失败不回滚：</b>本类不参与任何事务。调用方的顺序是
 * 「任务落 ready → 写审计」，此时 ZIP 已在磁盘、任务记录可下载。
 * 若这里失败就回滚任务状态，会出现「磁盘上有包、界面说没出」——
 * 那份包会被用户从目录里找到并当作正式产出用，而系统里没有它的任何痕迹。
 * 故失败只做两件事：记 error 日志、向上抛出交给调用方记录。<b>已有的包不动。</b>
 *
 * <p><b>为什么批次号在这里生成、而不是由调用方传：</b>一个包一次外发一个批次号，
 * 而本类是唯一知道「这一次外发」的地方。放在调用方会让三个调用点（创建、
 * 重新下载、重新生成）各自取一次时钟，三者之间必然错开，于是同一份包在审计里
 * 看起来是三次不同的外发。
 */
@Service
public class PackAuditWriter {

    private static final Logger log = LoggerFactory.getLogger(PackAuditWriter.class);

    /** 审计行里 {@code dataset_code} 的前缀。包与图表、数据集导出靠它区分 */
    public static final String DATASET_PREFIX = "pack:";

    /**
     * {@code desensitize_note} 的字符上限，与列宽一致。
     *
     * <p>超长会让 INSERT 直接失败，而失败的那一行恰是「这次外发」的唯一证据。
     * 故写入前显式截断，并复用既有的 {@code clip()}（它会留下「已截断」的痕迹，
     * 而不是让人以为说明就这么多）。
     */
    static final int NOTE_MAX = 1000;

    /** 批次号时间部分。毫秒级：同一秒内两次出包必须能区分 */
    private static final DateTimeFormatter CODE_SUFFIX = DateTimeFormatter
            .ofPattern("yyyyMMddHHmmssSSS").withZone(ZoneId.systemDefault());

    /** 审计行里写的时间文本（人读） */
    private static final DateTimeFormatter HUMAN = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final DataSourceRegistry registry;
    private final String db;

    public PackAuditWriter(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        String schema = props.getResearch().getSchemas().getResearch();
        if (schema == null || schema.isBlank()) {
            throw new IllegalStateException(
                    "datasources.research.schemas.research 未配置，无法定位导出审计表");
        }
        this.db = schema;
    }

    /**
     * 生成一个出包批次号：{@code PK + yyyyMMddHHmmssSSS + 三位序号}。
     *
     * <p><b>为什么带毫秒与序号两段：</b>毫秒把碰撞概率压到接近零，序号处理
     * 「同一毫秒内重入」。两者都不是保证——唯一性的真正来源是
     * {@code research_export} 上的 {@code export_code} 唯一约束。
     * 这一点必须写明：只靠编码器「尽力而为」的写法，一旦碰撞就会静默写出两行，
     * 而审计 join 出重复记录时才暴露。
     */
    public static String nextExportCode() {
        return "PK" + CODE_SUFFIX.format(Instant.now())
                + String.format("%03d", ThreadLocalRandom.current().nextInt(1000));
    }

    /** 当前时刻的人读文本，供包内日志与审计说明共用，避免两处各取一次时钟 */
    public static String nowText() {
        return HUMAN.format(Instant.now());
    }

    /**
     * 写一行「一个包一次外发」的审计记录。
     *
     * <p><b>{@code row_count} 写包内文件数（24），不写 0：</b>该列
     * {@code DEFAULT 0 NOT NULL}，写 NULL 不可行；而 0 与「这一行未统计」在查询侧
     * 无法区分，24 至少有确切含义。代价是它与列注释「导出时的行数快照」不符，
     * 故 {@code desensitize_note} 开头第一句就把这件事说清——允许不完美，不允许不说明。
     *
     * <p><b>{@code column_count} 写 0 且不解释：</b>该行不来自任何物理表，
     * 没有列数可言。写 0 是唯一诚实的取值（写 24 会被读成「24 列」）。
     *
     * @param exportCode 批次号，来自 {@link #nextExportCode()} 或任务记录
     * @param datasetCode 数据集编码（裸编码，本类自己加 {@code pack:} 前缀）
     * @param recipient   数据接收方
     * @param purpose     数据用途
     * @param note        用户备注；可为 null
     * @param user        操作人
     * @param ip          来源 IP
     * @param fileCount   包内文件数
     * @param bytes       ZIP 字节数；0 表示未回填（读取侧按「未知」显示）
     * @param verdictCode 校验结论短码（{@code PASS} / {@code FAIL}）
     * @param at          本次出包时间文本
     * @param extra       追加说明（如「重新生成」）；可为 null
     * @throws SQLException 写不进去时抛出，由调用方记录；<b>本类不回滚任何东西</b>
     */
    public void writePack(String exportCode, String datasetCode, String recipient,
                          String purpose, String note, String user, String ip,
                          int fileCount, long bytes, String verdictCode, String at,
                          String extra) throws SQLException {
        String desens = ChartExportController.clip(noteText(fileCount, verdictCode, at, extra, note));
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO " + db + ".research_export "
                             + "(export_code, dataset_code, table_name, row_count, column_count, "
                             + " file_format, file_size, recipient, purpose, desensitize_note, "
                             + " export_by, export_ip, del_flag, create_by, create_time) "
                             + "VALUES (?,?,?,?,0,?,?,?,?,?,?,?,'0',?,?)")) {
            ps.setString(1, exportCode);
            ps.setString(2, DATASET_PREFIX + datasetCode);
            // table_name 写空串而不是 NULL：该列可空，但空串能表达
            // 「本行不来自任何物理表」，NULL 会与「没填」混淆
            ps.setString(3, "");
            ps.setInt(4, fileCount);
            ps.setString(5, "pack-zip");
            ps.setLong(6, bytes);
            ps.setString(7, recipient);
            ps.setString(8, purpose);
            ps.setString(9, desens);
            ps.setString(10, user);
            ps.setString(11, ip);
            ps.setString(12, user);
            ps.setTimestamp(13, Timestamp.from(Instant.now()));
            ps.executeUpdate();
        }
        log.info("出包审计已写入（批次 {}，数据集 {}，{} 字节）", exportCode, datasetCode, bytes);
    }

    /**
     * 审计说明正文。
     *
     * <p><b>为什么第一句必须解释 {@code row_count}：</b>读这一行的人会看到
     * 一个装满病例的数据集，而 {@code row_count} 只有 24。若不解释，
     * 他会以为导出漏掉了 6,599 例——而这个误解会直接进方法学章节。
     *
     * <p>文案里不出现库名、宽表名与内网地址：这一行会被导出、被复制到邮件里。
     */
    static String noteText(int fileCount, String verdictCode, String at, String extra, String note) {
        StringBuilder sb = new StringBuilder(160);
        sb.append("本行导出的是一份研究包（ZIP 压缩包），row_count=").append(fileCount)
                .append(" 为包内文件数，不是病例数；column_count 未使用（本行不来自任何物理表）。")
                // 【「22 件」不许写死，也不许换成 VERIFIED_PATHS.size()】
                // 这两个都不是「校验的依据」：
                //   · 字面量 22 —— 有人改 VERIFIED_TOTAL 之后，这里不会跟着变；
                //   · VERIFIED_PATHS.size() —— 它是**另一处独立手写的清单**，
                //     与 PackFile.VERIFIED_TOTAL 之间没有编译期约束，可能各说各的。
                // 真正被 requireCount(files, VERIFIED_FILES, …) 拿去校验的期望值是
                // PackBuilder.VERIFIED_FILES（= PackFile.VERIFIED_TOTAL），
                // 所以这里引用它 —— **文案与被校验的那个数同源**，这才是消除分叉，
                // 而不是「把写死改成动态」。
                //
                // 不加 assertEquals：断言会把「此刻的文件数」升级成契约，
                // 它红了以后第一个动作是改断言，不是查为什么变了。
                .append("包内被校验文件 ").append(PackBuilder.VERIFIED_FILES).append(" 件。")
                // 【原来这里写「病例数见包内队列分母 N」——那是错的，已撤】
                // 「队列分母」（PackBuilder 的 denom("cohort", "队列停留数", …)）是**停留数**。
                // 这句话不是「包里没有患者数」这种沉默，是**主动指路指向一个错的数**：
                // 有人照它写方法学，「共纳入 N 例」就出去了，而那个数在包里长得完全正常、
                // 旁边没有任何东西提示它是停留数。
                // 待 denominators[] 真的有一项患者数（COUNT(DISTINCT patient_id)）之后，
                // 这句才改回「见包内患者分母」；在那之前只能如实说包里没有。
                .append("本包各项分母均按停留计，不含患者数——患者数见队列检索页。")
                .append("校验=").append(verdictCode == null ? "UNKNOWN" : verdictCode)
                .append(";at=").append(at == null ? "(未记录)" : at);
        if (extra != null && !extra.isBlank()) {
            sb.append(";说明=").append(extra);
        }
        if (note != null && !note.isBlank()) {
            sb.append(";备注=").append(note);
        }
        return sb.toString();
    }
}
