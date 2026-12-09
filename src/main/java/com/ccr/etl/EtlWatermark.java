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
 * <p><b>【分片通道必须按片分开记账】</b>水位线的键里还编码了分片序号：
 * 分片通道的 {@code src_table} 存成 {@code patient_info_lis_item@s0} / {@code @s1}。
 * <b>三片共用一条水位线是一个会造成静默丢数据的真实缺陷</b>，见 {@link #shardKey}。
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
    /**
     * 游标类型：{@code (写入时间, 源主键)} 复合游标，编码为 {@code 时间|id}。
     *
     * <p><b>为什么需要第三种类型——单一 id 游标在 B 院根本不成立：</b>
     * 现场达梦 13 张源表的 {@code id} 全是 {@code VARCHAR(128)}，且同一列里
     * 混着 19 位雪花 ID 与 32 位大写 UUID（观测表 9,641,428 + 31 行）。
     * 字典序下 {@code 'F'(0x46) > '2'(0x32)}，于是 {@code MAX(id)} 停在 UUID 组，
     * 此后新写入的雪花 ID 比它小、永远取不到。
     * 按 {@code LENGTH(id), id} 排序也躲不开：19 位全排在 32 位之前，
     * 搬完之后水位线同样落在 UUID 组，增量照样断。
     * 只有换成随时间单调的 {@code create_time} 才与 id 的编码形态脱钩。
     *
     * <p>带 id 而不是只用时间，是因为实测同一秒最多 80 行——
     * 单列时间做边界必然丢行或重复。
     *
     * <p><b>类型必须显式存、不能靠猜：</b>这与 {@link #TYPE_ID} 的理由相同。
     * 存量库里这一批通道此前记的是 {@code "id"}，升级后读出来会与期望的
     * {@code "time_id"} 不符——{@link #read} 会抛异常要求人工确认，而不是
     * 把 {@code '2125...'} 当时间解析成垃圾值。本版本配套的手工处置步骤见
     * {@code docs/版本说明-v1.4.8.md}。
     */
    public static final String TYPE_TIME_ID = "time_id";

    /**
     * 游标类型：<b>已消费到哪一批</b>，值是批号（{@code yyyyMMdd} 或手工批号）。
     *
     * <p><b>它记的不是「抽到哪」，而是「下游读到哪」。</b>本类原有三种类型都描述
     * 抽取侧（源表游标），这一种描述装载侧：{@code etl_core_dims} 已经把 STG
     * 的哪些批次搬进事实层了。两者必须分开记，否则跨批数据会永久搁浅
     * （2026-12-09 事故：4,197 行患者留在 STG，而两侧对账都显示通过）。
     *
     * <p><b>为什么可以和抽取水位线放在同一张表：</b>{@code job_etl_watermark}
     * 的唯一键是 {@code (task_code, src_table)}，装载侧的 {@code task_code} 是
     * 下游任务（{@code etl_core_dims} 等）、抽取侧是 STG 任务（{@code etl_stg_*}），
     * 天然不冲突。靠 {@code watermark_type} 区分语义，<b>无需任何 DDL</b> ——
     * 与 {@link #SHARD_SEP} 复用同一张表的理由完全一致。
     *
     * <p><b>为什么按字符串比较而不是解析成日期</b>：批号不只有 {@code yyyyMMdd}，
     * 还有手工批号 {@code full-20261101} / {@code prod-*}（见
     * {@code JdbcEtlTaskStore.SQL_SKIP_STALE} 对「手工批号字典序更大」的说明）。
     * 而下游取数的 SQL 写的是 {@code load_batch > ?}，数据库对 {@code varchar}
     * 做的就是字符串比较 —— Java 侧若改成日期解析，两侧口径就不一致，
     * 边界会落在不同位置（与 UUID 那条是同一个道理，见 {@link #compare}）。
     * {@code yyyyMMdd} 定长，字符串序即时间序，这也是调度器敢用字典序的原因。
     */
    public static final String TYPE_LOAD_BATCH = "load_batch";

    private static final String TABLE = "job_etl_watermark";
    private static final Logger log = LoggerFactory.getLogger(EtlWatermark.class);

    /**
     * 分片水位线的键后缀分隔符。
     *
     * <p><b>为什么分片必须各记各的水位线（这是一个真实缺陷的修复）：</b>
     * LIS 通道按 {@code lis_item_code} 切成三片（s0/s1/s2），三片的
     * {@code check_time} 分布区间完全不同。若三片共用一条
     * {@code (task_code, src_table)} 水位线，会发生：
     * <pre>
     * s0 首跑：搬 0 行，把水位线推到 s0 区间内的 MAX(check_time)
     * s1 再跑：read 已非 null → 从 s0 的 MAX 之后开始
     *         → (s0max, s1max] 这段【历史】被当增量搬入（重复入库）
     * s2 同理
     * → advance 只前进不后退（见 {@link #advance}）
     * → 之后 s1/s2 的补录行（时间戳落在已越过区间）被【永久跳过】
     * → 且对账仍显示通过（分母按区间算，区间内确实"齐了"）
     * </pre>
     * 丢的是后续日期的补录检验行 → {@code fact_lab} → KDIGO/SOFA 输入，
     * 而且<b>没有告警</b>。这正是「水位线推得太快」那类安静错误。
     *
     * <p><b>为什么用 src_table 拼接而不是加一列：</b>
     * 加列要走 DDL 升级（存量库需维护窗口），而本类已在 019 有
     * {@code (task_code, src_table)} 唯一键。把分片序号编码进 {@code src_table}
     * 复用同一张表、同一唯一键，<b>无需任何 DDL</b>，升级即刻生效。
     * 源表名本身不含 {@code @}，因此后缀不会与真实表名冲突。
     */
    public static final String SHARD_SEP = "@s";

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
        return read(c, taskCode, srcTable, expectedType, -1);
    }

    /**
     * 把源表名与分片序号编成水位线键。
     *
     * <p>{@code shardIndex < 0}（不分片）时返回原表名，<b>与旧行为逐字节一致</b>——
     * 保证已上线的不分片通道不受本次修复影响。
     *
     * @param srcTable   源表名（不含库名）
     * @param shardIndex 分片序号；{@code -1} 表示不分片
     */
    static String shardKey(String srcTable, int shardIndex) {
        return shardIndex < 0 ? srcTable : srcTable + SHARD_SEP + shardIndex;
    }

    /**
     * 读增量起点（分片通道按片读）。
     *
     * <p><b>返回 {@code null} 表示首次运行</b>，调用方应据此决定起点
     * （通常是「源表现有最大游标」，把历史视为已完成，而不是从 0 重搬）。
     *
     * <p><b>表不存在时返回 {@code null} 并只打一次 WARN</b>：已有部署可能还没执行
     * 019 脚本。此时退化为全量是能跑的（只是浪费），而直接抛异常等于
     * 「没跑 DDL 整条通道不能用」。
     *
     * @param shardIndex 分片序号；{@code -1} 表示不分片
     * @param expectedType 调用方期望的游标类型；与库中记录不符时抛异常
     * @throws SQLException 类型不符、或游标不是该类型的合法值
     */
    public String read(Connection c, String taskCode, String srcTable, String expectedType,
                       int shardIndex)
            throws SQLException {
        String key = shardKey(srcTable, shardIndex);
        String sql = "SELECT watermark, watermark_type FROM " + db + "." + TABLE
                + " WHERE task_code = ? AND src_table = ? AND del_flag = '0'";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, taskCode);
            ps.setString(2, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String value = rs.getString(1);
                String storedType = rs.getString(2);
                // 类型不符必须拒绝：静默转换会把时间戳当数字，或把 bigint 当时间
                if (storedType != null && !storedType.equals(expectedType)) {
                    throw new SQLException("水位线类型不符，拒绝续跑：task=" + taskCode
                            + " 源表=" + key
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
        advance(c, taskCode, srcTable, watermarkType, newWatermark, deltaRows, -1);
    }

    /**
     * 推进水位线（分片通道按片推进）。
     *
     * <p><b>为什么必须传分片序号：</b>三片共用一条水位线时，先跑完的那片会把
     * 水位线推到「自己区间的最大值」，其余两片随后从该值继续，
     * 导致区间间的历史被当增量重搬、区间后的补录行被永久跳过。
     * 详见 {@link #SHARD_SEP} 的说明。
     *
     * @param shardIndex 分片序号；{@code -1} 表示不分片
     */
    public void advance(Connection c, String taskCode, String srcTable,
                        String watermarkType, String newWatermark, long deltaRows,
                        int shardIndex)
            throws SQLException {
        if (newWatermark == null || newWatermark.isBlank()) {
            return;
        }
        String key = shardKey(srcTable, shardIndex);
        String current = read(c, taskCode, srcTable, watermarkType, shardIndex);
        if (current != null && compare(watermarkType, newWatermark, current) <= 0) {
            log.debug("水位线未前进（{} {} 现值={} 本次={}），跳过", taskCode, key,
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
                ps.setString(6, key);
                affected = ps.executeUpdate();
            }
            if (affected == 0) {
                try (PreparedStatement ps = c.prepareStatement(insert)) {
                    ps.setString(1, taskCode);
                    ps.setString(2, key);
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
     * 读「下游已消费到哪一批」。
     *
     * <p>返回 {@code null} 表示<b>从未消费过</b>。调用方不能把它当成「从零开始」，
     * 也不能当成「全部已消费」—— 前者会把 1,753 万行重搬一遍，后者正是
     * 2026-12-09 事故的形态。正确做法见 {@code ConsumeStart.resolve}。
     *
     * <p>与 {@link #read} 同源，只是类型固定为 {@link #TYPE_LOAD_BATCH}：
     * 类型不符会抛异常而不是静默转换，理由见 {@link #read}。
     */
    public String readConsumed(Connection c, String taskCode, String srcTable)
            throws SQLException {
        return read(c, taskCode, srcTable, TYPE_LOAD_BATCH);
    }

    /**
     * 该 STG 表上<b>最落后</b>的那条消费水位线——不区分是哪个下游任务读的。
     *
     * <p><b>为什么需要「跨任务取最小」，而不是查某个任务的：</b>
     * 一张 STG 表可能被多个下游装载器消费（例如 {@code stg_patient_info}
     * 同时被 {@code etl_core_dims} 和别的任务读）。各任务各自推进自己的水位线，
     * 于是同一张表会有多条 {@code watermark_type='load_batch'} 记录。
     * 「这张表还有没有没被消费的区间」这个问题，答案是<b>由最落后的那个消费者决定</b>：
     * 只要还有一个任务没读到，这段数据就仍然算未消费完。
     *
     * <p><b>为什么用这个值当跨批重复的判据下界：</b>在「最小已消费批」之后、
     * 本批之前的那些批次，都是<b>某个下游已声明读过</b>的范围。
     * 本批的 {@code src_record_id} 若在那里也出现，就不是补搬，而是重复抽取——
     * 这正是事实层改成区间取数之后会被双倍搬入的那种数据。
     *
     * <p>返回 {@code null} 表示该表还没有任何消费记录（升级首跑）。
     *
     * <p><b>为什么按字符串比较取最小而不是 SQL 的 {@code MIN()}：</b>
     * MySQL 与达梦对 {@code VARCHAR} 的排序规则（collation / 大小写敏感）
     * 不完全一致，而批号是纯数字串与 {@code @s<i>} 后缀，字典序即正确次序。
     * 在 Java 侧用同一个 {@link #compare} 口径挑最小，避免「Java 认为 A 小、
     * SQL 认为 B 小」这类两边不一致——本类已经在游标比较上踩过同样的坑。
     */
    public String readMinConsumed(Connection c, String srcTable) throws SQLException {
        String sql = "SELECT watermark FROM " + db + "." + TABLE
                + " WHERE src_table = ? AND watermark_type = ? AND del_flag = '0'";
        String min = null;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, srcTable);
            ps.setString(2, TYPE_LOAD_BATCH);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String v = rs.getString(1);
                    if (v == null) {
                        continue;
                    }
                    if (min == null || compare(TYPE_LOAD_BATCH, v, min) < 0) {
                        min = v;
                    }
                }
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                // 与 read 同一取向：没跑 019 脚本不该让整条通道不能用。
                // 这里返回 null（= 未消费过），后果只是自检跳过，是安全侧。
                log.warn("水位线表 {}.{} 不存在，跨批重复自检将跳过", db, TABLE);
                return null;
            }
            throw e;
        }
        return min;
    }

    /**
     * 推进「已消费到哪一批」，<b>只前进不后退</b>（与 {@link #advance} 同一取向）。
     *
     * <p><b>为什么不能后退：</b>这一条被多个装载器共用，其中任何一个跑完都会推进它。
     * 若允许后退，某个只处理了部分区间的装载器（样本模式、手工补跑单块）
     * 会把已经消费完的批次重新标成未消费，下次别的装载器就会重搬一遍。
     * 与抽取水位线「回滚需人工介入、不该由自动流程决定」是同一条判断。
     *
     * @return 是否真的推进了（用于日志与断言）
     */
    public boolean advanceConsumed(Connection c, String taskCode, String srcTable,
                                   String batch) throws SQLException {
        if (batch == null || batch.isBlank()) {
            return false;
        }
        String current = readConsumed(c, taskCode, srcTable);
        if (current != null && compare(TYPE_LOAD_BATCH, batch, current) <= 0) {
            log.debug("消费水位线未前进（{} 现值={} 本次={}），跳过", taskCode, current, batch);
            return false;
        }
        advance(c, taskCode, srcTable, TYPE_LOAD_BATCH, batch, 0);
        return true;
    }

    /**
     * 把消费水位线<b>回退</b>到指定批次，仅供人工干预（补跑单批 / 重建）使用。
     *
     * <p><b>为什么不提供自动回退：</b>回退意味着「已消费的批次要重新消费」，
     * 而事实层的 {@code deleteBatch} 只删本批。自动回退会让同一段 STG 数据
     * 被两个批号各搬一次，重复行靠事实表主键才勉强挡住 —— 那是掩盖而不是修复。
     *
     * <p>传 {@code null} 表示清空（下一次按「首次升级」判据重新决定起点）。
     */
    public void resetConsumed(Connection c, String taskCode, String srcTable, String batch)
            throws SQLException {
        String sql = "UPDATE " + db + "." + TABLE
                + " SET watermark = ?, update_time = ?"
                + " WHERE task_code = ? AND src_table = ? AND watermark_type = ?";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, batch);
            ps.setTimestamp(2, Timestamp.from(Instant.now()));
            ps.setString(3, taskCode);
            ps.setString(4, srcTable);
            ps.setString(5, TYPE_LOAD_BATCH);
            int n = ps.executeUpdate();
            log.warn("消费水位线已人工回退：{} / {} → {}（影响 {} 行）",
                    taskCode, srcTable, batch == null ? "(清空)" : batch, n);
        }
    }

    /**
     * 比较两个游标值。
     *
     * <p><b>为什么时间类型不能直接字符串比较：</b>{@code '2026-11-5 9:00'} 与
     * {@code '2026-11-05 09:00:00'} 字典序与实际时间序相反。
     * 故时间类型先归一化成 {@link Timestamp}，解析失败一律抛异常（宁可拒绝续跑，
     * 也不能把无法解析的值静默当成 0——那等于水位线归零，下次从表头重搬全表）。
     *
     * <p><b>{@code id} 类型必须分两种情形，不能无条件按数值解析：</b>
     * <ul>
     *   <li><b>自增 bigint</b>（观测/出入量/评分等）→ 按数值比较。
     *       不能按字符串：{@code '9' > '10'} 为真，但 9 &lt; 10。</li>
     *   <li><b>源主键是 UUID 字符串</b>（如 {@code stg_diagnosis} 的 {@code id}、
     *       {@code stg_advice_execute} 一类，实测 {@code MAX(id)='ffffdf5f9d7d4164b2d3f127e829136d'}）
     *       → 退回字符串比较（字典序）。</li>
     * </ul>
     *
     * <p><b>为什么 UUID 这一类只能用字符串比较，且这不是妥协：</b>
     * 抽取侧 SQL 生成的是 {@code WHERE id > 'ffff...' ORDER BY id}，
     * 而数据库对 {@code varchar} 列做的是<b>字符串</b>比较。Java 侧若坚持按数值解析，
     * 与 SQL 侧口径就不一致——而水位线的唯一用途就是当作下一次 SQL 的下界，
     * 两侧口径不一致会让「翻页边界」在两边落在不同位置。
     * 十六进制 UUID 定长（32 位、实测该列为小写），字典序与 SQL 的比较结果一致；
     * 若将来出现大小写混合的取值，需先归一再比（MySQL 默认 ci 排序对大小写不敏感，
     * Java 的 {@link String#compareTo} 不是）。
     *
     * <p><b>一边能解析成数值、另一边不能时</b>（如 {@code '100'} 与 {@code 'abc'}）
     * 同样退回字符串比较，不抛异常：抛异常会让整条通道<b>永久卡在旧起点</b>
     * （{@code advance} 在比较处失败 → 数据已落库但水位线不动 → 每天重搬）。
     * 这个调用点已经在 {@code advance} 里，异常代价远大于「边界略偏」。
     *
     * @return 负数表示 {@code a} 早于 {@code b}
     */
    static int compare(String type, String a, String b) throws SQLException {
        if (a == null || b == null) {
            throw new SQLException("水位线值不能为空：" + a + " / " + b);
        }
        if (TYPE_ID.equals(type)) {
            return compareId(a, b);
        }
        if (TYPE_TIME_ID.equals(type)) {
            return compareTimeId(a, b);
        }
        if (TYPE_LOAD_BATCH.equals(type)) {
            // 批号按字典序比，与 SQL 的 `load_batch > ?` 口径一致。
            // 不能落到下面按时间解析：`20261208` 不是合法 Timestamp，
            // 会抛「水位线值无法按 load_batch 解析」，把整条通道卡在旧起点。
            return a.compareTo(b);
        }
        try {
            return Timestamp.valueOf(normalizeTime(a)).compareTo(Timestamp.valueOf(normalizeTime(b)));
        } catch (RuntimeException e) {
            throw new SQLException("水位线值无法按 " + type + " 解析：" + a + " / " + b, e);
        }
    }

    /**
     * 复合游标 {@code 时间|id} 的比较，次序必须与抽取 SQL 的
     * {@code ORDER BY create_time, id} 完全一致。
     *
     * <p><b>为什么次序错了就是丢数据：</b>水位线只有一个用途——当下次 SQL 的下界。
     * 若 Java 侧认为「A 已经越过 B」（例如按 id 先比），而 SQL 侧按时间排序
     * 把 B 排在 A 之后，那么 B 会被当成「已处理」永久跳过。
     * 两边必须逐级同序：先时间，再 id。
     *
     * <p><b>缺 id 段时视为「该时间点的最早位置」</b>：{@code 2026-01-01 00:00:00}
     * 小于 {@code 2026-01-01 00:00:00|abc}。零哨兵就是这种形态，
     * 它必须小于任何真实游标，否则首行会被判成「未前进」。
     */
    private static int compareTimeId(String a, String b) throws SQLException {
        String[] pa = splitCursor(a);
        String[] pb = splitCursor(b);
        int byTime;
        try {
            byTime = Timestamp.valueOf(normalizeTime(pa[0]))
                    .compareTo(Timestamp.valueOf(normalizeTime(pb[0])));
        } catch (RuntimeException e) {
            throw new SQLException("复合游标的时间段无法解析：" + a + " / " + b, e);
        }
        if (byTime != 0) {
            return byTime;
        }
        // 同一时刻：没有 id 段的一方排在前面（等价于 SQL 的「时间相同则比 id」，
        // 而缺省 id 代表「比任何具体 id 都早」）
        if (pa[1].isEmpty() || pb[1].isEmpty()) {
            return pa[1].isEmpty() && pb[1].isEmpty() ? 0 : (pa[1].isEmpty() ? -1 : 1);
        }
        // id 是 varchar：与 SQL 侧一致地按字典序比，不能按数值
        return pa[1].compareTo(pb[1]);
    }

    /** 拆分 {@code 时间|id}；无分隔符时 id 段为空串 */
    static String[] splitCursor(String v) {
        int i = v.indexOf('|');
        return i < 0
                ? new String[]{v.trim(), ""}
                : new String[]{v.substring(0, i).trim(), v.substring(i + 1).trim()};
    }

    /**
     * {@code id} 游标的比较：两边都是整数串时按数值，否则按字典序。
     *
     * <p>详见 {@link #compare} 的说明——UUID 主键必须与抽取侧 SQL 的
     * {@code varchar} 比较口径保持一致，否则翻页边界会错位。
     */
    private static int compareId(String a, String b) {
        Long na = parseLongOrNull(a);
        Long nb = parseLongOrNull(b);
        if (na != null && nb != null) {
            return Long.compare(na, nb);
        }
        return a.trim().compareTo(b.trim());
    }

    /** 能解析成 long 就返回数值，否则返回 {@code null}（交给调用方决定退路） */
    private static Long parseLongOrNull(String raw) {
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            // UUID / 十六进制主键：这里不是错误，只是「不是数值型游标」
            return null;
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
