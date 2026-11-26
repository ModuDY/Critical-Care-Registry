package com.ccr.etl.stg;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * 分批抽取的游标渲染：{@code ORDER BY}、下界、上界、批尾定位、编解码。
 *
 * <p><b>为什么单独成类：</b>游标出现在六处 SQL 里——分批 INSERT 的 ORDER BY、
 * 增量下界、对账分母的上界、过滤数上界、归因统计的上界、首跑取源表表尾。
 * 这六处必须<b>用完全相同的比较口径</b>，否则「分母」与「分子」圈的不是同一批行，
 * 对账会报出看起来像丢数据的假差额。以前这六处各写一遍字符串拼接，
 * 改一处忘一处不会有任何测试变红，只会让对账数字慢慢偏掉。
 *
 * <h2>为什么是 (create_time, id) 而不是 id</h2>
 *
 * <p>B 院源库（达梦）13 张源表的 {@code id} 全是 {@code VARCHAR(128)}。
 * 实测各表的 id 长度分布：
 * <pre>
 *   patient_observe_module_item_record   19 位 9,641,428 行 + 32 位 31 行
 *   patient_info_diagnosis               19 位 2 行        + 32 位 100,343 行
 *   patient_observe_module_item_record   32 位样例：FA11F7FE4467B311319EF7223A9D4C6E
 * </pre>
 * 混杂的直接后果：{@code MAX(id)} 取到的是字典序最大的那个，而
 * {@code 'F'(0x46) > '2'(0x32)}，于是水位线停在 32 位 UUID 组上。
 * 此后新写入的行是 19 位雪花 ID，在字典序里<b>比水位线小</b>，
 * {@code WHERE id > 水位线} 永远取不到——数据一直进不来，且不报错。
 * 这就是「抽取部分失败」的完整机制。
 *
 * <p><b>复合游标能解决「搬不全」，但单独用它仍会留下「增量断点」：</b>
 * 若按 {@code LENGTH(id), id} 排序，19 位全部排在 32 位之前，
 * 全量搬完后水位线同样停在 32 位那一组，新雪花 ID 依然取不到。
 * 故排序主键必须换成<b>写入时间</b>——它随时间单调，与 id 的编码形态无关。
 *
 * <h2>为什么还要带 id 做次序</h2>
 *
 * <p>实测观测表 {@code create_time} 同一秒最多 80 行。只用时间做游标时，
 * 同一秒的边界处理必然是错的：用 {@code >} 丢掉同秒剩余行，用 {@code >=} 重复插入。
 * 带上 id 后边界可以精确到「本批最后一行」，同秒的行既不会丢也不会重。
 *
 * <h2>为什么 LIS 不用复合</h2>
 *
 * <p>LIS 游标本来就是 {@code check_time}，它在 {@code idx_pili_lic_ct}
 * 索引内、分片固定一个 code 后天然有序，单列即可。硬套复合会破坏索引顺序。
 */
final class StgCursor {

    /**
     * 复合游标的时间列。
     *
     * <p>选 {@code create_time} 的依据是现场实测，不是惯例：
     * 13 张源表全部存在该列、全部非空（{@code NULLABLE='N'}，唯一的
     * {@code patient_abs_record_item} 可空但 0 行），且取值覆盖全部历史
     * （观测表 2025-12-31 23:49:29 → 2026-11-26 11:00:41）。
     */
    /** 默认时间列：游标声明为 {@code id} 时，用写入时间做第一段 */
    static final String TIME_COLUMN = "create_time";

    /** 第二段固定是这个列名。它不是「表的主键名」，而是「同秒内的次序键」 */
    static final String ID_COLUMN = "id";

    /** 复合游标的水位线编码分隔符。时间戳与 id 都不含它，故不会歧义 */
    static final char SEP = '|';

    private final String timeCol;
    private final String idCol;

    private StgCursor(String timeCol, String idCol) {
        this.timeCol = timeCol;
        this.idCol = idCol;
    }

    /**
     * 按映射取游标。
     *
     * <p><b>{@code cursorColumn} 有两种语义，必须分开处理</b>：
     * <ul>
     *   <li>{@code "id"} —— 表示「没特别指定」，此时第一段取 {@code create_time}，
     *       第二段取 {@code id}。这是 12 张模块表的情形。</li>
     *   <li>其它列名（如 LIS 的 {@code "check_time"}）—— 表示「显式指定了时间列」，
     *       第一段就用它，第二段仍是 {@code id} 做同秒内的次序键。</li>
     * </ul>
     *
     * <p><b>不能统一写成 {@code new StgCursor(TIME_COLUMN, mapping.cursorColumn())}</b>：
     * 对 LIS 会拼出 {@code (create_time, check_time)} —— 两段都是时间，
     * {@code create_time} 在 LIS 表里甚至不在索引内，等于既丢索引又丢语义。
     * 2026-11-26 改 {@code compositeCursor()} 时差点这样接上，此处钉住。
     */
    static StgCursor of(StgMapping mapping) {
        if (!mapping.compositeCursor()) {
            return new StgCursor(mapping.cursorColumn(), null);
        }
        String declared = mapping.cursorColumn();
        String timeCol = ID_COLUMN.equals(declared) ? TIME_COLUMN : declared;
        return new StgCursor(timeCol, ID_COLUMN);
    }

    boolean composite() {
        return idCol != null;
    }

    /**
     * {@code ORDER BY} 的列清单，含调用方给的别名前缀（JOIN 场景传 {@code "s."}）。
     *
     * <p>复合时先时间后 id：这是游标推进的次序，也是「下一批从哪继续」的定义。
     */
    String orderBy(String prefix) {
        return composite()
                ? prefix + timeCol + ", " + prefix + idCol
                : prefix + timeCol;
    }

    /** 倒序，用于取本批最后一行（批尾定位） */
    String orderByDesc(String prefix) {
        return composite()
                ? prefix + timeCol + " DESC, " + prefix + idCol + " DESC"
                : prefix + timeCol + " DESC";
    }

    /**
     * 游标下界（严格大于 {@code encoded}）。
     *
     * <p>复合时<b>必须写成 {@code t > T OR (t = T AND id > I)}</b>，
     * 不能写成 {@code (t, id) > (T, I)}——达梦不认行值比较。
     * 也不能只写 {@code t > T}：那会丢掉边界那一秒里剩下的行（实测最多 80 行）。
     */
    String lowerBound(String prefix, String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return "";
        }
        if (!composite()) {
            return prefix + timeCol + " > " + quote(encoded);
        }
        String[] parts = split(encoded);
        String t = quote(parts[0]);
        if (parts[1].isEmpty()) {
            // 只填了时间：表示「时间严格大于即可」，用于零哨兵
            return prefix + timeCol + " > " + t;
        }
        return "(" + prefix + timeCol + " > " + t
                + " OR (" + prefix + timeCol + " = " + t
                + " AND " + prefix + idCol + " > " + quote(parts[1]) + "))";
    }

    /**
     * 游标上界（小于等于 {@code encoded}），用于对账分母与归因的同口径界定。
     *
     * <p>与 {@link #lowerBound} 严格互补：下界是 {@code >}，这里是 {@code <=}，
     * 两者合起来把行集切成「已处理」与「未处理」两段，不留缝也不重叠。
     */
    String notAfter(String prefix, String encoded) {
        if (encoded == null || encoded.isBlank()) {
            return "";
        }
        if (!composite()) {
            return prefix + timeCol + " <= " + quote(encoded);
        }
        String[] parts = split(encoded);
        String t = quote(parts[0]);
        if (parts[1].isEmpty()) {
            return prefix + timeCol + " <= " + t;
        }
        return "(" + prefix + timeCol + " < " + t
                + " OR (" + prefix + timeCol + " = " + t
                + " AND " + prefix + idCol + " <= " + quote(parts[1]) + "))";
    }

    /**
     * 批尾定位：在「同样的 WHERE + ORDER BY + LIMIT」下取本批最后一行的游标。
     *
     * <p><b>不能取全表 MAX。</b>那是真机踩过的严重缺陷：第一轮插入最小的 10 万行后，
     * 游标直接跳到全表最大值，第二轮 {@code WHERE > 全表最大} 得到空集就退出——
     * 81 万行的表只搬了 10 万行，然后对账报「71 万行去向不明」。
     *
     * <p><b>为什么要三层嵌套</b>（这是达梦语法的硬约束，实测确认）：
     * {@code ROWNUM} 在 {@code ORDER BY} 之前赋值，直接写
     * {@code SELECT ... ORDER BY ... WHERE ROWNUM <= n} 会取到未排序的前 n 行。
     * 必须内层排序、中层截断、外层再倒序取 1。
     *
     * <p>成本实测：观测表 964 万行、5 万/批，本语句 3.1 秒。
     * 每批多这 3 秒，观测表 193 批合计约 10 分钟——换来的是「本批到底推进到哪」
     * 这个唯一可信的答案，值得。
     */
    String tailSql(String selectFromWhere, int chunk, boolean mysqlDialect) {
        String cols = composite() ? timeCol + ", " + idCol : timeCol;
        if (mysqlDialect) {
            return "SELECT " + cols + " FROM (" + selectFromWhere
                    + " ORDER BY " + cols + " LIMIT " + chunk + ") t"
                    + " ORDER BY " + (composite()
                            ? timeCol + " DESC, " + idCol + " DESC" : timeCol + " DESC")
                    + " LIMIT 1";
        }
        return "SELECT " + cols + " FROM ("
                + "SELECT " + cols + " FROM (" + selectFromWhere
                + " ORDER BY " + cols + ") WHERE ROWNUM <= " + chunk
                + " ORDER BY " + (composite()
                        ? timeCol + " DESC, " + idCol + " DESC" : timeCol + " DESC")
                + ") WHERE ROWNUM <= 1";
    }

    /**
     * 从结果集读出一行的游标并编码。
     *
     * @return 编码后的游标；时间列为空时返回 {@code null}
     *         （该行没有可用游标，调用方按「区间为空」处理）
     */
    String read(ResultSet rs) throws SQLException {
        String t = rs.getString(1);
        if (t == null || t.isBlank()) {
            return null;
        }
        return composite() ? encode(t, rs.getString(2)) : t;
    }

    /** 编码成 {@code 时间|id}；id 为空时只保留时间（与零哨兵同形） */
    static String encode(String time, String id) {
        return id == null || id.isBlank() ? time : time + SEP + id;
    }

    /** 拆分；索引 1 保证非 null（只有时间时为空串） */
    static String[] split(String encoded) {
        int i = encoded.indexOf(SEP);
        return i < 0
                ? new String[]{encoded.trim(), ""}
                : new String[]{encoded.substring(0, i).trim(),
                               encoded.substring(i + 1).trim()};
    }

    /**
     * 空表（scope 内无行）时的起点哨兵。
     *
     * <p>只给时间、不给 id，{@link #lowerBound} 会退化成「时间严格大于」——
     * 这样此后写入的第一行（无论 id 是什么形态）都落在水位线之后。
     * 若把 id 段填成 {@code '0'}，以 {@code '0'} 开头的 32 位 UUID
     * 会恰好等于边界而被跳过。
     */
    String zero() {
        return "1970-01-01 00:00:00";
    }

    private static String quote(String v) {
        return "'" + v.replace("'", "''") + "'";
    }
}
