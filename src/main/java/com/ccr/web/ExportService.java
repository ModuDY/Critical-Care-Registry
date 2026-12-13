package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 数据集导出：CSV / XLSX，带审计与脱敏说明。
 *
 * <p><b>为什么导出必须留审计：</b>数据集一旦离开本系统，就不再受本系统的
 * 权限、日志、脱敏控制。医院数据外流的事故里，绝大多数不是「被黑客拖库」，
 * 而是「某个人导了一份表，谁都不知道导了哪批人、导给了谁」。
 * 出事时唯一的追溯手段是 {@code research_export}：谁、什么时候、
 * 导了哪个数据集、多少行、给了谁、用途是什么。
 * 故 {@code recipient} 与 {@code purpose} <b>必填</b>，不填就不导。
 *
 * <p><b>为什么流式写而不先查完再写：</b>{@code fact_*} 级别的表是百万行。
 * 一次性把结果集装进 {@code List} 再序列化，会在数据量增长后直接 OOM ——
 * 而那时提示通常只是「请求超时」，完全看不出是内存问题。
 * 这里逐行读、逐行写，内存占用只跟单行宽度有关。
 *
 * <p><b>审计先写、后补大小：</b>先插入一条记录（此时 file_size=0），
 * 导出成功后回填真实大小与行数。这样即使导出中途客户端断开，
 * 「有人尝试导出」这件事仍然留痕。
 * 反过来（先导完再写审计）会丢掉所有失败尝试的痕迹，
 * 而失败尝试往往正是异常行为的信号。
 */
@Service
public class ExportService {

    private static final Logger log = LoggerFactory.getLogger(ExportService.class);

    private static final DateTimeFormatter CODE_SUFFIX =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    /**
     * 明文标识列名黑名单。
     *
     * <p>宽表由 {@link DatasetBuilderService} 生成，只含
     * {@code dim_patient.patient_hash}，理论上是安全的。
     * 但这里仍做一次检查，理由是：<b>导出是本系统风险最高的一个动作</b>，
     * 且将来可能有人手工建 research_* 表、或改构建器时不小心加了明文列。
     * 一处防御性检查的成本，远低于一次真实的明文外发事故。
     *
     * <p>匹配用包含而非全等：{@code patient_name} / {@code NAME} /
     * {@code id_card_no} 都要命中。
     */
    private static final List<String> PLAINTEXT_MARKERS = List.of(
            "patient_name", "pat_name", "id_card", "idcard", "phone", "tel_",
            "address", "addr", "real_name", "person_name", "email",
            "bed_no", "mrn", "in_hospital_no", "serial_no");

    /** 每批取多少行。不是越大越好：太大会让 MySQL 驱动在客户端堆积 */
    private static final int FETCH_SIZE = 500;

    /**
     * UTF-8 BOM 的三个字节。
     *
     * <p><b>不能用 {@code out.write('\uFEFF')} 顶替。</b>{@code OutputStream.write(int)}
     * 写入的是「一个字节」，字符 0xFEFF 会被截成 0xFF，落盘成孤立单字节。
     * 这既不是 BOM 也不是合法开头，Excel 照样按 GBK 解、中文照样乱码。
     * 字符 U+FEFF 只在 {@code Writer} 上才等价于 BOM，
     * 而本类全程在 {@code OutputStream} 上写字节。
     */
    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private final DataSourceRegistry registry;
    private final ManifestService manifest;
    private final String db;

    public ExportService(DataSourceRegistry registry, DataSourceProperties props,
                         ManifestService manifest) {
        this.registry = registry;
        this.manifest = manifest;
        this.db = props.getResearch().getSchemas().getResearch();
    }

    /**
     * 导出前的校验与元数据准备，与真正写文件分开。
     *
     * <p>拆开的原因：{@code HttpServletResponse} 一旦开始写字节，
     * 就再也改不了状态码。所以所有可能失败的判断（数据集不存在、
     * 表未生成、审计必填项缺失、存在明文列）都必须在写第一个字节前完成。
     * 否则用户会拿到一个 200 的、内容是半截 CSV 的文件 ——
     * 比明确失败更糟，因为他会以为导出成功了。
     */
    public record Prepared(String exportCode, String datasetName, String tableName,
                           List<String> columns) {
    }

    /**
     * 校验并准备导出。
     *
     * @return 成功时返回 {@code Prepared}；失败时抛 {@link ExportException}，
     *         由 Controller 转成 400 并在写任何字节之前返回
     */
    public Prepared prepare(String datasetCode, String recipient, String purpose) {
        if (datasetCode == null || datasetCode.isBlank()) {
            throw new ExportException("缺少数据集编码");
        }
        // 审计必填。允许留空等于让审计表变成一堆 NULL —— 那种记录
        // 事后无法回答「给了谁」，等于没有审计
        if (recipient == null || recipient.isBlank()) {
            throw new ExportException("必须填写数据接收方（导出的审计依据）");
        }
        if (purpose == null || purpose.isBlank()) {
            throw new ExportException("必须填写数据用途（导出的审计依据）");
        }

        String tableName;
        String datasetName;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT table_name, dataset_name, build_status FROM " + db
                             + ".research_dataset WHERE dataset_code = ? AND del_flag = '0'")) {
            ps.setString(1, datasetCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ExportException("未找到数据集：" + datasetCode);
                }
                tableName = rs.getString(1);
                datasetName = rs.getString(2);
                String status = rs.getString(3);
                if (!"ready".equals(status)) {
                    throw new ExportException("数据集状态为 " + status
                            + "，只有构建成功（ready）的数据集才能导出");
                }
            }
        } catch (SQLException e) {
            if (ProjectService.isMissingTable(e)) {
                throw new ExportException("数据集登记表尚未创建，请先执行 016_research_export.sql");
            }
            throw new ExportException("查询数据集失败：" + e.getMessage());
        }

        if (tableName == null || !tableName.matches("[a-z0-9_]{1,64}")) {
            throw new ExportException("该数据集的物理表名不合法或为空：" + tableName);
        }

        // 先取列名并做明文标识检查
        List<String> columns = new ArrayList<>();
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT * FROM " + db + "." + tableName);
             ResultSet rs = ps.executeQuery()) {
            ResultSetMetaData md = rs.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                columns.add(md.getColumnLabel(i));
            }
        } catch (SQLException e) {
            throw new ExportException("读取宽表结构失败（表可能已丢失）：" + e.getMessage());
        }

        if (columns.isEmpty()) {
            throw new ExportException("宽表没有列，可能已被删除");
        }

        List<String> risky = new ArrayList<>();
        for (String col : columns) {
            String low = col.toLowerCase();
            for (String marker : PLAINTEXT_MARKERS) {
                if (low.contains(marker)) {
                    risky.add(col);
                    break;
                }
            }
        }
        if (!risky.isEmpty()) {
            throw new ExportException("宽表包含疑似明文标识列：" + String.join("、", risky)
                    + "。导出会外发这些明文，已拒绝。若确认这些列不敏感，"
                    + "请从数据集定义中移除，或改用脱敏后的列。");
        }

        // 导出批次号不在这里生成：审核记录与文件下载必须用同一个编码，
        // 由 Controller 生成一次并传下来，避免两处各自取时间戳而错开一秒
        return new Prepared(null, datasetName, tableName, columns);
    }

    /** 生成导出批次号：EX-yyyyMMddHHmmss-NNN。一次导出一个批次 */
    public static String nextExportCode(int seq) {
        return String.format("EX-%s-%03d",
                LocalDateTime.now().format(CODE_SUFFIX), seq);
    }

    /**
     * 写入审计记录，返回记录可回填。
     *
     * <p>file_size / row_count 先写 0，导出完成后回填。
     */
    public void insertAudit(String exportCode, String datasetCode, Proposed meta,
                            String format, String recipient, String purpose,
                            String note, String user, String ip) throws SQLException {
        try (Connection c = registry.getResearch().getConnection()) {
            insertAudit(c, exportCode, datasetCode, meta, format, recipient, purpose, note, user, ip);
        }
    }

    private void insertAudit(Connection c, String exportCode, String datasetCode, Proposed meta, String format,
                             String recipient, String purpose, String note, String user, String ip) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO " + db + ".research_export "
                             + "(export_code, dataset_code, table_name, row_count, column_count, "
                             + " file_format, file_size, recipient, purpose, desensitize_note, "
                             + " export_by, export_ip, del_flag, create_by, create_time) "
                             + "VALUES (?,?,?,0,?,?,0,?,?,?,?,?,'0',?,?)")) {
            ps.setString(1, exportCode);
            ps.setString(2, datasetCode);
            ps.setString(3, meta.tableName());
            ps.setInt(4, meta.columns().size());
            ps.setString(5, format);
            ps.setString(6, recipient);
            ps.setString(7, purpose);
            ps.setString(8, note);
            ps.setString(9, user);
            ps.setString(10, ip);
            ps.setString(11, user);
            ps.setTimestamp(12, java.sql.Timestamp.from(Instant.now()));
            ps.executeUpdate();
        }
    }

    record Tab(String code, String name, String title, String table, List<String> fields, List<String> labels) {}
    record Workbook(String id, Map<String, Prepared> sources, List<Tab> tabs, List<String[]> notes) {}

    Workbook prepareWorkbook(List<String> codes, boolean split, String recipient, String purpose)
            throws SQLException, IOException {
        var sources = new LinkedHashMap<String, Prepared>();
        var tabs = new ArrayList<Tab>();
        var notes = new ArrayList<String[]>();
        for (String code : codes) {
            var source = prepare(code, recipient, purpose);
            sources.put(code, source);
            var fields = source.columns();
            if (fields.stream().anyMatch(f -> !f.matches("[a-zA-Z0-9_]+"))) throw new ExportException("物理列名无效");
            List<String> labels;
            try (var c = openConnection()) {
                labels = BaselineSnapshots.exportHeaders(c, db, code, source.tableName(), fields);
            }
            var idColumns = new ArrayList<Integer>();
            var groups = new LinkedHashMap<String, List<Integer>>();
            for (int i = 0; i < fields.size(); i++) {
                String field = fields.get(i).toLowerCase(java.util.Locale.ROOT);
                if (split && List.of("stay_id_key","subject_id","enrollment_time","main_diagnosis",
                        "c_age","c_gender","age","gender","in_depart_time").contains(field)) {
                    idColumns.add(i);
                } else {
                    String item = split ? labels.get(i).split(" · ", 2)[0] : source.datasetName();
                    groups.computeIfAbsent(item, ignored -> new ArrayList<>()).add(i);
                }
            }
            if (groups.isEmpty()) groups.put("患者信息", List.of());
            for (var group : groups.entrySet()) {
                var indices = new ArrayList<>(idColumns);
                indices.addAll(group.getValue());
                String title = code + " · " + source.datasetName() + (split ? " · " + group.getKey() : "");
                String name = (tabs.size() + 1) + " " + group.getKey().replaceAll("[^\\p{L}\\p{N} ._-]", "_");
                if (name.length() > 31) name = name.substring(0, 31);
                tabs.add(new Tab(code, name, title, source.tableName(), indices.stream().map(fields::get).toList(),
                        indices.stream().map(labels::get).toList()));
            }
            notes.add(new String[]{"数据集", code + " · " + source.datasetName()});
            notes.addAll(manifestRows(code));
        }
        if (tabs.isEmpty() || tabs.size() > 100) throw new ExportException("一次可导出 1 至 100 张工作表，请减少项目");
        return new Workbook("EX-" + java.util.UUID.randomUUID(), sources, tabs, notes);
    }

    void auditWorkbook(Workbook book, String recipient, String purpose, String user, String ip) throws SQLException {
        try (var c = openConnection()) {
            c.setAutoCommit(false);
            try {
                int i = 0;
                for (var entry : book.sources().entrySet()) {
                    var source = entry.getValue();
                    insertAudit(c, book.id() + "-" + (++i), entry.getKey(),
                            new Proposed(source.tableName(), source.columns()), "xlsx", recipient, purpose,
                            desensitizeNote(source.columns()), user, ip);
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    Map<String, Long> writeWorkbook(Workbook book, OutputStream out) throws SQLException, IOException {
        var counts = new LinkedHashMap<String, Long>();
        var first = book.tabs().getFirst();
        var names = book.tabs().stream().map(Tab::name).toList();
        try (var c = openConnection();
             var writer = new XlsxWriter(out, first.labels(), book.notes(), names, first.title())) {
            for (var tab : book.tabs()) {
                if (tab != first) writer.nextSheet(tab.labels(), tab.title());
                String sql = "SELECT " + String.join(",", tab.fields()) + " FROM " + db + "." + tab.table();
                if (tab.fields().stream().anyMatch(f -> f.equalsIgnoreCase("stay_id_key"))) sql += " ORDER BY stay_id_key";
                long rows = 0;
                try (var ps = c.prepareStatement(sql)) {
                    ps.setFetchSize(FETCH_SIZE);
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            Object[] values = new Object[tab.fields().size()];
                            for (int i = 0; i < values.length; i++) values[i] = rs.getObject(i + 1);
                            writer.writeRow(values);
                            rows++;
                        }
                    }
                }
                Long previous = counts.putIfAbsent(tab.code(), rows);
                if (previous != null && previous != rows) throw new SQLException("导出过程中数据集行数发生变化");
            }
        }
        return counts;
    }

    /** 审计元数据。与 Prepared 分开，因为 Prepared 未携带数据集编码 */
    public record Proposed(String tableName, List<String> columns) {
    }

    /**
     * 流式写 CSV 到输出流。
     *
     * <p><b>必须写 UTF-8 BOM。</b>Excel 打开「无 BOM 的 UTF-8 CSV」时
     * 会按系统默认编码（中文 Windows 是 GBK）解码，
     * 结果整份表的中文全是乱码 —— 而用户会以为是导出坏了。
     * BOM 是让 Excel 正确识别 UTF-8 的唯一可靠方式。
     *
     * <p><b>BOM 必须写成三个字节，不能靠 OutputStream.write(int) 写字符。</b>
     * 那一步只写一个字节：{@code '\uFEFF'}（0xFEFF）被截成 0xEF 之前的低八位 0xFF，
     * 落盘是孤立的 {@code FF}，既不是 UTF-8 BOM 也不是任何合法开头。
     * 后果与「没写 BOM」几乎等价：Excel 仍按 GBK 解，中文照样乱码，
     * 而文件头多了一个怪字节，连「无 BOM 的 UTF-8」都不算 —— 更难排查。
     * 这里显式写出 0xEF 0xBB 0xBF 三个字节。
     *
     * @return 实际写出的数据行数（不含表头）
     */
    public long writeCsv(Connection c, String tableName, List<String> columns,
                         OutputStream out) throws SQLException, IOException {
        return writeCsv(c, tableName, columns, out, null);
    }

    /**
     * 流式写 CSV，并在文件头附上证据注释。
     *
     * <p><b>注释头写在 BOM 之后、表头之前</b>：BOM 必须是文件的第一个字节，
     * 否则 Excel 不认。注释放在两者之间既不破坏 BOM 的识别，
     * 也保证「打开文件先看到口径、再看到列名」。
     *
     * @param datasetCode 数据集编码；为 null 时不写证据注释头（供无 manifest 的旧路径）
     */
    public long writeCsv(Connection c, String tableName, List<String> physicalColumns,
                         OutputStream out, String datasetCode) throws SQLException, IOException {
        var columns = BaselineSnapshots.exportHeaders(c, db, datasetCode, tableName, physicalColumns);
        out.write(UTF8_BOM); // 三字节 UTF-8 BOM：EF BB BF
        if (datasetCode != null) {
            out.write(csvEvidenceHeader(datasetCode).getBytes(StandardCharsets.UTF_8));
        }
        out.write(CsvFormatter.header(columns).getBytes(StandardCharsets.UTF_8));

        long rows = 0;
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM " + db + "." + tableName)) {
            ps.setFetchSize(FETCH_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    final ResultSet rr = rs;
                    out.write(CsvFormatter.row(physicalColumns, col -> valueOf(rr, col))
                            .getBytes(StandardCharsets.UTF_8));
                    rows++;
                }
            }
        }
        return rows;
    }

    /**
     * 流式写 XLSX 到输出流。
     *
     * <p>行数超过 Excel 上限（1,048,576）时抛 {@link IllegalStateException}，
     * 提示改用 CSV。不静默截断 —— 截断的文件看起来「导出成功」，
     * 但少了后面的行，接收方拿去算分母会得到错误结论且无从发现。
     */
    public long writeXlsx(Connection c, String tableName, List<String> columns,
                          OutputStream out) throws SQLException, IOException {
        return writeXlsx(c, tableName, columns, out, null);
    }

    /**
     * 流式写 XLSX，并附「数据说明」sheet。
     *
     * <p>证据放在同一个工作簿的第二个 sheet，不另发文件：
     * 导出后的文件会被转发、改名，附带的说明几乎必然与数据分离。
     *
     * @param datasetCode 数据集编码；为 null 时只写数据 sheet（旧路径兼容）
     */
    public long writeXlsx(Connection c, String tableName, List<String> columns,
                          OutputStream out, String datasetCode) throws SQLException, IOException {
        long rows = 0;
        List<String[]> notes = datasetCode == null ? List.of() : manifestRows(datasetCode);
        var headers = BaselineSnapshots.exportHeaders(c, db, datasetCode, tableName, columns);
        try (XlsxWriter x = new XlsxWriter(out, headers, notes);
             PreparedStatement ps = c.prepareStatement("SELECT * FROM " + db + "." + tableName)) {
            ps.setFetchSize(FETCH_SIZE);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    final ResultSet rr = rs;
                    Object[] vals = new Object[columns.size()];
                    for (int i = 0; i < columns.size(); i++) {
                        vals[i] = valueOf(rr, columns.get(i));
                    }
                    x.writeRow(vals);
                    rows++;
                }
            }
        }
        return rows;
    }

    /**
     * 打开一条科研库连接供流式写出使用。
     *
     * <p><b>为什么连接由服务提供而不是让 Controller 自己取：</b>
     * 研究库的 schema 名与 dataSource 名称是这个服务的内部知识。
     * Controller 自己去 {@code registry.getResearch()} 就把这份知识
     * 泄露到了接口层，换库时容易只改一处。
     *
     * <p>调用方必须 try-with-resources 关闭它 —— 流式导出可能持续数十秒，
     * 泄漏连接会在连接池耗尽后让整个应用停止响应。
     */
    public Connection openConnection() throws SQLException {
        return registry.getResearch().getConnection();
    }

    /** 回填审计的 file_size 与 row_count */
    public void completeAudit(String exportCode, long rows, long bytes) {
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE " + db + ".research_export "
                             + "SET row_count = ?, file_size = ?, update_time = ? "
                             + "WHERE export_code = ?")) {
            ps.setLong(1, rows);
            ps.setLong(2, bytes);
            ps.setTimestamp(3, java.sql.Timestamp.from(Instant.now()));
            ps.setString(4, exportCode);
            ps.executeUpdate();
        } catch (SQLException e) {
            // 回填失败不影响已发出的文件，只记日志。
            // 抛异常会让用户以为导出失败，而文件其实已经在他手里了
            log.warn("回填导出审计失败: exportCode={}, rows={}, bytes={}",
                    exportCode, rows, bytes, e);
        }
    }

    /** 脱敏说明。导出给院外时必须能回答「做了哪些处理」 */
    public static String desensitizeNote(List<String> columns) {
        List<String> notes = new ArrayList<>();
        for (String col : columns) {
            if (col.contains("subject_id") || col.contains("patient_hash")) {
                notes.add(col + " 为 HMAC-SHA256 脱敏值（64 位十六进制），不含原始患者号");
            }
            if (col.contains("stay_id")) {
                notes.add(col + " 为内部行标识，不含床号/住院号等可直接识别信息");
            }
        }
        if (notes.isEmpty()) {
            return "本数据集不含患者标识列";
        }
        return String.join("；", notes);
    }

    /**
     * 从结果集取单个值。
     *
     * <p>时间戳转 {@link String} 而不是保留 {@link java.sql.Timestamp}：
     * CSV 里 {@code toString()} 的 {@code yyyy-MM-dd HH:mm:ss.f} 是通用格式；
     * XLSX 里作为 inlineStr 写入，接收方看到的就是可读时间。
     * 若留 Timestamp 对象，CSV 会变成毫秒数字，XLSX 会走数值分支显示成 46xxx。
     */
    private static Object valueOf(ResultSet rs, String col) {
        try {
            Object v = rs.getObject(col);
            if (v instanceof java.sql.Timestamp ts) {
                return ts.toString();
            }
            if (v instanceof java.sql.Date d) {
                return d.toString();
            }
            return v;
        } catch (SQLException e) {
            return null;
        }
    }

    /** 导出被拒绝时的异常。Controller 转 400，且必须在写响应体之前抛出 */
    public static class ExportException extends RuntimeException {
        public ExportException(String message) {
            super(message);
        }
    }

    /**
     * 把 manifest 摊成「标签/值」两列，供 XLSX 的数据说明 sheet 与 CSV 的注释头使用。
     *
     * <p><b>为什么证据必须跟着文件走，而不是提供一个查询接口就够：</b>
     * 数据一旦导出就脱离本系统，文件会被转发、改名、丢进共享盘。
     * 半年后拿到这份 xlsx 的人不会回来查接口，他只会看文件本身。
     * 文件里没有的口径，对他来说就不存在。
     *
     * <p><b>缺失项在导出里必须显眼。</b>{@code evidence_status=partial} 时，
     * 第一行就是醒目提示，而不是把缺口埋在若干行证据后面 ——
     * 论文方法学章节里被漏掉的那句话，往往就是这里没被看见。
     */
    public List<String[]> manifestRows(String datasetCode) {
        List<String[]> rows = new ArrayList<>();
        Map<String, Object> m = manifest.load(datasetCode);

        boolean available = Boolean.TRUE.equals(m.get("available"));
        String status = available ? String.valueOf(m.get("evidenceStatus")) : null;
        boolean complete = "complete".equals(status);

        rows.add(new String[]{"证据状态", !available
                ? "无快照 manifest —— 无法证明用的是哪批数据、哪版算法，不应声称可复现"
                : complete
                ? "完整"
                : "不完整（缺项见下方清单；数据集可用，但论文须声明缺口）"});

        if (available) {
            rows.add(new String[]{"数据集编码", String.valueOf(m.get("datasetCode"))});
            rows.add(new String[]{"物理表名", String.valueOf(m.get("tableName"))});
            rows.add(new String[]{"基线停留数（分母）", String.valueOf(m.get("baseRowCount"))});
            rows.add(new String[]{"队列筛选条件", String.valueOf(m.get("cohortFilter"))});
            rows.add(new String[]{"编译后 WHERE", String.valueOf(m.get("cohortWhereSql"))});
            rows.add(new String[]{"绑定参数", String.valueOf(m.get("cohortParams"))});
            rows.add(new String[]{"源抽取水位", String.valueOf(m.get("sourceWatermark"))});
            rows.add(new String[]{"ETL 批次", String.valueOf(m.get("loadBatches"))});
            rows.add(new String[]{"算法版本（算法:窗口:基线）", String.valueOf(m.get("algorithmVersions"))});
            rows.add(new String[]{"应用版本", String.valueOf(m.get("appVersion"))});
            rows.add(new String[]{"源码提交", String.valueOf(m.get("gitCommit"))});
            rows.add(new String[]{"字典版本", String.valueOf(m.get("dictionaryVersion"))});
            rows.add(new String[]{"内容哈希（" + m.get("hashAlgorithm") + "）",
                    String.valueOf(m.get("contentHash"))});
            rows.add(new String[]{"哈希覆盖列", String.valueOf(m.get("hashColumns"))});
            rows.add(new String[]{"构建时区", String.valueOf(m.get("buildTimezone"))});
            rows.add(new String[]{"构建时间", String.valueOf(m.get("buildTime"))});
            rows.add(new String[]{"构建人", String.valueOf(m.get("buildBy"))});
            rows.add(new String[]{"缺失证据项", String.valueOf(m.get("missingEvidence"))});
            rows.add(new String[]{"证据说明", String.valueOf(m.get("evidenceNote"))});
        } else {
            rows.add(new String[]{"说明", String.valueOf(m.get("note"))});
        }

        // 「null」字符串是 Java 的 Map.get 返回 null 被 String.valueOf 后的产物。
        // 换成更明确的写法：读者需要知道这一项是「没取到」而不是「值恰好是 null」
        List<String[]> fixed = new ArrayList<>(rows.size());
        for (String[] r : rows) {
            fixed.add(new String[]{r[0], r[1] == null || "null".equals(r[1]) ? "(未取到)" : r[1]});
        }
        return fixed;
    }

    /**
     * CSV 的证据注释头。
     *
     * <p><b>为什么 CSV 也必须有：</b>CSV 是研究者最常用的格式（SPSS/R 直读），
     * 而它没有多 sheet 可用。若只在 XLSX 放证据，等于「用 CSV 的人拿不到证据」——
     * 而实际情况恰恰相反：统计分析几乎都用 CSV。
     *
     * <p>写成 {@code #} 前缀的注释行（不是独立文件），原因同 XLSX：
     * 证据要与数据同生同灭。多数 CSV 读入工具支持跳过注释行
     * （R 的 {@code comment.char='#'}、pandas 的 {@code comment='#'}）。
     * 这一段的代价是几行额外内容，收益是「文件自带口径」。
     */
    public String csvEvidenceHeader(String datasetCode) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 数据集快照证据（由系统生成，请勿删除）\n");
        for (String[] kv : manifestRows(datasetCode)) {
            sb.append("# ").append(kv[0]).append(": ").append(kv[1]).append('\n');
        }
        sb.append("#\n");
        return sb.toString();
    }

    /** 数据集元数据 + 导出所需字段，供 Controller 一次性取得 */
    public Map<String, Object> exportOptions(String datasetCode) {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            Prepared p = prepare(datasetCode, "预检查", "预检查");
            m.put("datasetCode", datasetCode);
            m.put("datasetName", p.datasetName());
            m.put("tableName", p.tableName());
            m.put("columns", p.columns());
            m.put("desensitizeNote", desensitizeNote(p.columns()));
            // 把证据一并给前端：使用者在点「导出」之前就应看到
            // 这份数据能不能自证，而不是导出后才发现
            m.put("manifest", manifest.load(datasetCode));
        } catch (ExportException e) {
            m.put("error", e.getMessage());
        }
        return m;
    }
}
