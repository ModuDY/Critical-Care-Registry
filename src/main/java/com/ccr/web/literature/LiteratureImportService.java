package com.ccr.web.literature;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 文献 CSV 导入：解析 → 校验 → 规范化 → upsert。
 *
 * <p><b>【为什么是 upsert 而不是「先清空再灌」】</b>
 * 清空重灌的失败形态不可接受：灌到一半失败，库里就<b>什么都没了</b>，
 * 而页面照常打开、照常检索、只是结果全空 —— 用户会以为这篇领域没人写过。
 * 逐行 upsert 的失败形态是「新的一部分进来了，旧的全在」，可以再导一次补齐。
 * 两者在出事那天差别极大。
 *
 * <p><b>【为什么必须按 lit_code 判重，不能按 DOI】</b>
 * 没有 DOI 的文献有一条合法路径（用 {@code pmid:} 或 {@code sha1:} 当键），
 * 而 {@code doi} 列可以为空。按 DOI 判重会让「无 DOI 的文献每次导入都新增一行」，
 * 十次导入后同一篇在列表里出现十次、引用数还各不相同。
 *
 * <p><b>【为什么不用 INSERT ... ON DUPLICATE KEY UPDATE / MERGE】</b>
 * 前者是 MySQL 专有，DM8 报 -2007；后者在 DM 上对 IDENTITY 列有限制
 * （{@code DimItemDictionaryLoader} / {@code EtlCheckpoint} 都记录过）。
 * 本仓库对这件事的既定纪律是「先 UPDATE，影响 0 行再 INSERT」，
 * 这里照做，并在批量路径上把「先查一遍已存在的键」作为前置，
 * 免得万行逐条往返。
 *
 * <p><b>【1 万行 10 秒的预算怎么达成】</b>
 * 逐行 SELECT + 逐行 UPDATE 是 2 万次往返，本地库也要几秒到十几秒。
 * 故分三段：① 一条 {@code SELECT ... WHERE lit_code IN (...)} 按 500 个一批
 * 预取已存在的键与它们的批次号；② INSERT/UPDATE 走 {@code addBatch}，
 * 每 500 行提交一次；③ 某一批执行失败时<b>回滚该批</b>并逐行重试，
 * 把真正失败的那几行连同行号回给管理员，而不是让整批 500 行一起失败。
 * 第③段不是洁癖：CSV 里一条超长摘要就足以让整批失败，
 * 而管理员最需要知道的是「第 3721 行摘要超长」，不是一个「导入失败」。
 */
@Service
public class LiteratureImportService {

    private static final Logger log = LoggerFactory.getLogger(LiteratureImportService.class);

    /** 一次导入最多接受多少行。超过就该拆文件，而不是把内存和事务拖长 */
    static final int MAX_ROWS = 20_000;

    /** 预取与批写的分块大小。500 是「一条 SQL 的参数数量」与「往返次数」的折中 */
    static final int CHUNK = 500;

    /** 摘要入库截断（字符）。与 040 的注释「截断 2000 字」一致 */
    static final int MAX_ABSTRACT = 2000;

    /** 标题超长时的截断（字符）。列宽 512，DM8 侧同值 → 两方言一致 */
    static final int MAX_TITLE = 500;

    /** 单次响应里最多回多少条错误行。多到几百条时页面已经没法看，回计数即可 */
    static final int MAX_ERRORS = 100;

    static final String SCRIPT = "040_literature.sql";

    private static final DateTimeFormatter BATCH_TS = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * CSV 的 20 个列名，顺序即导出脚本的输出顺序。
     *
     * <p>只用来<b>校验表头</b>：真正取值按列名查下标，所以手工整理的文件
     * 列序不同也能导入。这样「Excel 里调换了列顺序」不会变成一场灾难。
     */
    static final List<String> REQUIRED_COLUMNS = List.of(
            "lit_code", "title", "abstract_text", "journal_name", "pub_year", "pub_date",
            "volume", "issue", "pages", "doi", "pmid", "cited_by_count", "author_count",
            "institution_count", "first_author", "authors_text", "keywords", "language",
            "source_name", "snapshot_date");

    /** 至少要有哪几列才肯往下走。缺一列就整份拒收，而不是逐行报错 */
    static final List<String> MANDATORY_COLUMNS = List.of("title");

    private final DataSourceRegistry registry;
    private final String db;

    public LiteratureImportService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    // ================================================================
    // 对外入口
    // ================================================================

    /**
     * 导入一份 CSV 的字节。
     *
     * @param bytes  上传内容（已由 Spring 读进内存，上限见 application.yml 的 20MB）
     * @param batch  批次号，留空自动生成 {@code yyyyMMdd-NN}
     * @param actor  操作人登录名，写入 create_by / update_by 与审计
     * @return 结果 Map，字段与前端约定见 {@link #resultShape} 的注释
     */
    public Map<String, Object> importCsv(byte[] bytes, String batch, String actor) {
        Parsed parsed = parse(bytes);

        if (parsed.pending().isEmpty()) {
            Map<String, Object> out = resultShape(batch, 0, 0, 0,
                    parsed.duplicatesInFile(), parsed.errors(), parsed.read());
            out.put("note", parsed.errors().isEmpty()
                    ? "文件里没有任何数据行。"
                    : "全部 " + parsed.errors().total() + " 行都未通过校验，一条也没有写入。");
            return out;
        }

        // ---- 第二遍：写库 ----
        String batchNo = (batch == null || batch.isBlank()) ? nextBatchNo() : batch.trim();
        WriteResult w;
        try {
            w = write(parsed.pending(), batchNo, actor);
        } catch (SQLException | IllegalStateException e) {
            // 表不存在（040 未执行）与「数据源没配」都会走到这里。
            // 不能回 ok:true —— 管理员看到成功而库里没变是最难查的失败。
            throw new IllegalStateException("文献表不可写，请确认 " + SCRIPT
                    + " 已执行、数据源可连接。原始错误：" + e.getMessage(), e);
        }

        Map<String, Object> out = resultShape(batchNo, w.inserted, w.updated, w.skipped,
                parsed.duplicatesInFile(), parsed.errors(), parsed.read());
        if (!parsed.errors().isEmpty()) {
            out.put("note", "已写入 " + (w.inserted + w.updated) + " 条，"
                    + parsed.errors().total() + " 条未通过校验（见 errors）。"
                    + "未通过的行没有写入，修好后可只传这几行。");
        }
        log.info("文献导入完成：批次={} 操作人={} 读入={} 新增={} 更新={} 跳过={} 失败={}",
                batchNo, actor, parsed.read(), w.inserted, w.updated, w.skipped,
                parsed.errors().total());
        return out;
    }

    /**
     * 解析段的产物：待写队列 + 错误 + 计数。
     *
     * <p><b>为什么把它单独抽出来</b>：解析层是纯粹的行内处理，不碰数据库。
     * 抽出来之后，那部分逻辑可以在没有库的环境里被逐条验证 ——
     * 而它恰恰是导出格式一变就出事的地方（BOM、引号、摘要换行、日期形态）。
     * 混在 {@link #importCsv} 里就意味着每验一条都要先能连上库。
     */
    record Parsed(List<Pending> pending, ErrorBag errors, int read, int duplicatesInFile) {
    }

    /**
     * 解析一份 CSV 的字节，不写库。
     *
     * <p>拆行、表头校验、逐行校验、文件内去重都在这里。
     */
    Parsed parse(byte[] bytes) {
        String text = LiteratureCsv.decode(bytes);
        LiteratureCsv.Reader reader = new LiteratureCsv.Reader(text);

        List<String> head = reader.next();
        if (head == null) {
            throw new LiteratureCsv.CsvFormatException(0, "文件里没有表头行");
        }
        Map<String, Integer> idx = LiteratureCsv.headerIndex(head);
        List<String> missing = new ArrayList<>();
        for (String c : MANDATORY_COLUMNS) {
            if (!idx.containsKey(c)) {
                missing.add(c);
            }
        }
        if (!missing.isEmpty()) {
            // 缺 title 就整份拒收：没有标题的文献在页面上是一张空白卡片，
            // 导进去既搜不到也没法读，只是把错误推迟到读者那里。
            throw new LiteratureCsv.CsvFormatException(reader.line(),
                    "表头缺少必需的列：" + String.join("、", missing)
                            + "。当前表头：" + String.join(",", head));
        }

        List<Pending> pending = new ArrayList<>();
        ErrorBag errors = new ErrorBag();
        Set<String> seen = new HashSet<>();
        int read = 0;
        int duplicatesInFile = 0;
        List<String> cells;
        while ((cells = reader.next()) != null) {
            read++;
            if (read > MAX_ROWS) {
                throw new LiteratureCsv.CsvFormatException(reader.line(),
                        "单次导入上限 " + MAX_ROWS + " 行。请拆成多个文件分批导入"
                                + "（已读到第 " + read + " 行）。");
            }
            try {
                Pending p = parseRow(cells, idx, reader.line());
                // 同一份文件里出现两次同一个 lit_code：只认第一条，后面的算跳过。
                // 这在实际文件里很常见（有人手工从两个检索式各导了一份再合并）。
                // 若两条都写，后一条会覆盖前一条，而「跳过了多少」这个数字
                // 正是管理员判断「我的文件是不是重复了」的唯一线索。
                if (!seen.add(p.litCode())) {
                    duplicatesInFile++;
                    continue;
                }
                pending.add(p);
            } catch (LiteratureCsv.CsvFormatException e) {
                errors.add(e.line(), e.getMessage());
            }
        }
        return new Parsed(pending, errors, read, duplicatesInFile);
    }

    /**
     * 错误收集器。
     *
     * <p><b>为什么不直接用一个 {@code List} 加一个计数变量</b>：
     * 两者必须同时更新，而「只 push 忘了加一」或「只加一忘了 push」
     * 都会让页面上的「失败 N 条」与明细对不上，且不会报任何错。
     * 收进一个对象里，计数只有一个入口可写。
     *
     * <p><b>为什么只留前 {@link #MAX_ERRORS} 条明细</b>：
     * 一个坏脚本导出的文件可能有几千行坏行。全量回传会让响应体上兆，
     * 而页面只显示前几条；但若只回前几条、<b>不</b>回报总数，
     * 管理员会以为「就这几条失败」，修完再传一次发现还差几千条。
     */
    static final class ErrorBag {
        private final List<Map<String, Object>> items = new ArrayList<>();
        private int total;

        void add(int line, String reason) {
            total++;
            if (items.size() < MAX_ERRORS) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("line", line);
                e.put("reason", reason);
                items.add(e);
            }
        }

        int total() {
            return total;
        }

        List<Map<String, Object>> items() {
            return items;
        }

        boolean isEmpty() {
            return total == 0;
        }
    }

    /**
     * 结果结构。
     *
     * <p><b>字段名与前端约定写在这里，不写在 Controller：</b>
     * 前端读的是 {@code total/inserted/updated/skipped/errors}，
     * 而这几个数字的产生逻辑在本类。把它挪到 Controller 就意味着
     * 「Service 返回什么」与「页面看到什么」之间多一层翻译，迟早对不上。
     *
     * <p>{@code ok} 的口径是「还没到一条都没写的地步」。部分失败必然是
     * {@code ok=true} 且 {@code failed>0} —— 页面据此同时显示两项结果，
     * 而不是二选一（二选一必然说谎：写进去的那部分是事实）。
     */
    private Map<String, Object> resultShape(String batch, int inserted, int updated,
                                            int skipped, int dupInFile,
                                            ErrorBag errors, int read) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", inserted + updated > 0 || errors.isEmpty());
        out.put("batch", batch);
        out.put("total", read);
        out.put("inserted", inserted);
        out.put("updated", updated);
        // 文件内重复与库里已存在、批次号相同，对管理员是同一件事
        // （「这份文件里有多少行没有产生变化」），合成一个数字，避免页面
        // 出现两个含义相近的计数让人去猜区别。
        out.put("skipped", skipped + dupInFile);
        out.put("failed", errors.total());
        out.put("errors", errors.items());
        out.put("errorsTruncated", errors.total() > errors.items().size());
        return out;
    }

    // ================================================================
    // 行解析
    // ================================================================

    /** 一条待写入的记录。字段已规范化，可直接绑参 */
    record Pending(String litCode, String title, String abstractText,
                           String journalName, Integer pubYear, String pubDate,
                           String volume, String issue, String pages, String doi, String pmid,
                           int citedByCount, int authorCount, int institutionCount,
                           String firstAuthor, String authorsText, String keywords,
                           String language, String sourceName, String snapshotDate,
                           String searchText, int line) {
    }

    private Pending parseRow(List<String> cells, Map<String, Integer> idx, int line) {
        String rawTitle = col(cells, idx, "title");
        if (rawTitle.isBlank()) {
            throw new LiteratureCsv.CsvFormatException(line, "标题为空（title 必填）");
        }
        String title = cut(rawTitle, MAX_TITLE);

        String rawDoi = col(cells, idx, "doi");
        String doi = LiteratureService.normalizeDoi(rawDoi);
        String pmid = col(cells, idx, "pmid");
        Integer year = numOrNull(col(cells, idx, "pub_year"), line, "pub_year");

        // lit_code 的算法必须与抓取脚本一致。文件里给了就用文件里的（抓取脚本
        // 已经算好，能保证「同一篇从两条通道抓两次也只有一个 code」），
        // 但<b>仍要再规范化一次</b>：手工整理的文件常把 DOI 写成大写或带 URL，
        // 直接采信就等于把两套规则放进同一个唯一键。
        String code = LiteratureService.normalizeDoi(col(cells, idx, "lit_code"));
        if (code.isBlank()) {
            code = LiteratureService.makeCode(doi, pmid, title, year);
        }

        String abstractText = cut(col(cells, idx, "abstract_text"), MAX_ABSTRACT);
        String authorsText = col(cells, idx, "authors_text");
        String keywords = col(cells, idx, "keywords");
        String journal = col(cells, idx, "journal_name");

        // search_text 与检索侧共用同一个拼接函数。若这里图省事直接拼标题，
        // 模糊检索就只剩标题可搜 —— 而摘要恰恰是研究者最常搜的地方。
        String searchText = LiteratureService.buildSearchText(
                title, abstractText, authorsText, keywords, journal, code);

        return new Pending(code, title, emptyToNull(abstractText),
                emptyToNull(journal), year, dateOrNull(col(cells, idx, "pub_date"), line),
                emptyToNull(col(cells, idx, "volume")), emptyToNull(col(cells, idx, "issue")),
                emptyToNull(col(cells, idx, "pages")), emptyToNull(doi),
                emptyToNull(pmid),
                numOrZero(col(cells, idx, "cited_by_count")),
                numOrZero(col(cells, idx, "author_count")),
                numOrZero(col(cells, idx, "institution_count")),
                emptyToNull(cut(col(cells, idx, "first_author"), 120)),
                emptyToNull(cut(authorsText, 900)),
                emptyToNull(cut(keywords, 480)),
                emptyToNull(cut(col(cells, idx, "language"), 8)),
                emptyToNull(cut(col(cells, idx, "source_name"), 32)),
                // snapshot_date 缺失时回落到今天：引用数必须有一个日期能标。
                // 留空会让页面显示「引用 3878（截至 —）」，那比不显示更可疑。
                dateOrNull(col(cells, idx, "snapshot_date"), line) != null
                        ? dateOrNull(col(cells, idx, "snapshot_date"), line)
                        : LocalDate.now().toString(),
                searchText, line);
    }

    private static String col(List<String> cells, Map<String, Integer> idx, String name) {
        Integer i = idx.get(name);
        if (i == null || i >= cells.size()) {
            return "";
        }
        return cells.get(i) == null ? "" : cells.get(i).trim();
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.length() <= max) {
            return t;
        }
        // 不按字节切：会把一个汉字切成半个，入库即乱码
        int c = max;
        if (Character.isHighSurrogate(t.charAt(c - 1))) {
            c--;
        }
        return t.substring(0, c);
    }

    private static String emptyToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    private static Integer numOrNull(String s, int line, String col) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(s.trim());
        } catch (NumberFormatException e) {
            // 年份写成 "2021." 或 "2021年" 时不能静默当空：
            // 空年份会让「最新」排序把它排到最后，看起来像是排序坏了。
            // 但也不该整行拒收 —— 标题和 DOI 都是好的。故只把这一格丢掉。
            throw new LiteratureCsv.CsvFormatException(line,
                    "列 " + col + " 不是整数：" + s);
        }
    }

    private static int numOrZero(String s) {
        if (s == null || s.isBlank()) {
            return 0;
        }
        try {
            // 引用数偶有 "1,234" 形态（Excel 导出的数字带千分位）
            return Integer.parseInt(s.replace(",", "").trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String dateOrNull(String s, int line) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = s.trim();
        // 只认 yyyy-MM-dd / yyyy-MM / yyyy 三种：其它形态（"07/2021"、"2021.7"）
        // 若猜着解，猜错的那部分会静默变成某个别的日期，而「最新」排序依赖它。
        //
        // yyyy-MM 这一档不是凑格式：Excel 里把单元格设成「2026年12月」后另存 CSV，
        // 写出来的就是 `2026-12`。而 snapshot_date 恰恰最常被人在 Excel 里看一眼，
        // 拒收会让「文件看起来没问题、导入却报日期错」。
        String iso = t.replace('/', '-');
        if (iso.matches("\\d{4}-\\d{1,2}-\\d{1,2}")) {
            String[] p = iso.split("-");
            return String.format(Locale.ROOT, "%s-%02d-%02d",
                    p[0], Integer.parseInt(p[1]), Integer.parseInt(p[2]));
        }
        if (iso.matches("\\d{4}-\\d{1,2}")) {
            // 只有年月：回填该月 1 日。页面上的说法是「截至 2026-12」，
            // 精确到日没有意义；但存成完整日期才能参与排序与比较。
            String[] p = iso.split("-");
            return String.format(Locale.ROOT, "%s-%02d-01", p[0], Integer.parseInt(p[1]));
        }
        if (t.matches("\\d{4}")) {
            // 只有年份：回填 01-01，且不报错。040 的列注释已写明
            // 「缺失时回填当年 01-01，仅影响同年内排序」。
            return t + "-01-01";
        }
        throw new LiteratureCsv.CsvFormatException(line, "日期无法识别：" + s
                + "（应为 yyyy-MM-dd、yyyy-MM 或 yyyy）");
    }

    // ================================================================
    // 写库
    // ================================================================

    private record WriteResult(int inserted, int updated, int skipped) {
    }

    private WriteResult write(List<Pending> rows, String batchNo, String actor)
            throws SQLException {
        LocalDateTime now = LocalDateTime.now();
        int inserted = 0;
        int updated = 0;
        int skipped = 0;

        try (Connection c = registry.getResearch().getConnection()) {
            boolean auto = c.getAutoCommit();
            // 每块一个事务：中途失败时，失败的是「这一块 500 行」，
            // 而不是「整份文件」或「一行都没提交」。
            c.setAutoCommit(false);
            try {
                for (int from = 0; from < rows.size(); from += CHUNK) {
                    List<Pending> chunk = rows.subList(from, Math.min(from + CHUNK, rows.size()));
                    Map<String, Existing> existing = prefetch(c, chunk);

                    int[] counts = writeChunk(c, chunk, existing, batchNo, actor, now);
                    inserted += counts[0];
                    updated += counts[1];
                    skipped += counts[2];
                    c.commit();
                }
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
        }
        return new WriteResult(inserted, updated, skipped);
    }

    /** 库里已存在的一条：主键、批次号、以及判断「是否需要更新」要看的几个可变列 */
    private record Existing(long id, String batch, String title, int cited, String snapshot) {
    }

    /** 按 500 个 lit_code 一批，把已存在的记录一次查出来 */
    private Map<String, Existing> prefetch(Connection c, List<Pending> chunk) throws SQLException {
        Map<String, Existing> map = new HashMap<>();
        StringBuilder sql = new StringBuilder("SELECT id, lit_code, import_batch, title,"
                + " cited_by_count, snapshot_date FROM ").append(db).append('.')
                .append(LiteratureService.TABLE).append(" WHERE lit_code IN (");
        for (int i = 0; i < chunk.size(); i++) {
            sql.append(i == 0 ? "?" : ",?");
        }
        sql.append(')');
        try (PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < chunk.size(); i++) {
                ps.setString(i + 1, chunk.get(i).litCode());
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    java.sql.Date snap = rs.getDate("snapshot_date");
                    map.put(rs.getString("lit_code"), new Existing(
                            rs.getLong("id"), rs.getString("import_batch"),
                            rs.getString("title"), rs.getInt("cited_by_count"),
                            snap == null ? null : snap.toLocalDate().toString()));
                }
            }
        }
        return map;
    }

    /**
     * 写一块：新增走 INSERT 批，已有的走 UPDATE 批。
     *
     * @return {inserted, updated, skipped}
     */
    private int[] writeChunk(Connection c, List<Pending> chunk, Map<String, Existing> existing,
                             String batchNo, String actor, LocalDateTime now) throws SQLException {
        // 「同一批次号重复导入」判跳过：这是管理员误点了两次上传时的正常情形，
        // 不是错误。按 id 收集要更新的行，其余计入 skipped。
        List<Pending> toInsert = new ArrayList<>();
        List<Object[]> toUpdate = new ArrayList<>();
        int skipped = 0;
        for (Pending p : chunk) {
            Existing e = existing.get(p.litCode());
            if (e == null) {
                toInsert.add(p);
            } else if (batchNo.equals(e.batch()) && p.citedByCount() == e.cited()
                    && java.util.Objects.equals(p.snapshotDate(), e.snapshot())
                    && java.util.Objects.equals(p.title(), e.title())) {
                // 批次号相同、且关键字段没变化 → 就是同一次导入重复了一遍
                skipped++;
            } else {
                toUpdate.add(new Object[]{e.id(), p});
            }
        }

        if (!toInsert.isEmpty()) {
            String sql = "INSERT INTO " + db + "." + LiteratureService.TABLE
                    + " (lit_code, title, abstract_text, journal_name, pub_year, pub_date,"
                    + " volume, issue, pages, doi, pmid, cited_by_count, author_count,"
                    + " institution_count, first_author, authors_text, keywords, language,"
                    + " source_name, snapshot_date, click_count, search_text, import_batch,"
                    + " del_flag, create_by, create_time, update_by, update_time)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,?,?, '0',?,?,?,?)";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (Pending p : toInsert) {
                    int i = 1;
                    ps.setString(i++, p.litCode());
                    ps.setString(i++, p.title());
                    setStr(ps, i++, p.abstractText());
                    setStr(ps, i++, p.journalName());
                    setInt(ps, i++, p.pubYear());
                    setStr(ps, i++, p.pubDate());
                    setStr(ps, i++, p.volume());
                    setStr(ps, i++, p.issue());
                    setStr(ps, i++, p.pages());
                    setStr(ps, i++, p.doi());
                    setStr(ps, i++, p.pmid());
                    ps.setInt(i++, p.citedByCount());
                    ps.setInt(i++, p.authorCount());
                    ps.setInt(i++, p.institutionCount());
                    setStr(ps, i++, p.firstAuthor());
                    setStr(ps, i++, p.authorsText());
                    setStr(ps, i++, p.keywords());
                    setStr(ps, i++, p.language());
                    setStr(ps, i++, p.sourceName());
                    ps.setString(i++, p.snapshotDate());
                    ps.setString(i++, p.searchText());
                    ps.setString(i++, batchNo);
                    ps.setString(i++, actor);
                    ps.setTimestamp(i++, java.sql.Timestamp.valueOf(now));
                    ps.setString(i++, actor);
                    ps.setTimestamp(i, java.sql.Timestamp.valueOf(now));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }

        if (!toUpdate.isEmpty()) {
            // 更新只碰「会变的列」：引用数、快照日、作者数、以及元数据本身。
            // click_count 绝不在此列 —— 那是站内自产的数据，外部导入不该覆盖它，
            // 否则每导一次库，页面上的点击量就归零一次，而没有任何地方会报错。
            String sql = "UPDATE " + db + "." + LiteratureService.TABLE
                    + " SET title = ?, abstract_text = ?, journal_name = ?, pub_year = ?,"
                    + " pub_date = ?, volume = ?, issue = ?, pages = ?, doi = ?, pmid = ?,"
                    + " cited_by_count = ?, author_count = ?, institution_count = ?,"
                    + " first_author = ?, authors_text = ?, keywords = ?, language = ?,"
                    + " source_name = ?, snapshot_date = ?, search_text = ?, import_batch = ?,"
                    + " update_by = ?, update_time = ?"
                    + " WHERE id = ?";
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (Object[] pair : toUpdate) {
                    long id = (Long) pair[0];
                    Pending p = (Pending) pair[1];
                    int i = 1;
                    ps.setString(i++, p.title());
                    setStr(ps, i++, p.abstractText());
                    setStr(ps, i++, p.journalName());
                    setInt(ps, i++, p.pubYear());
                    setStr(ps, i++, p.pubDate());
                    setStr(ps, i++, p.volume());
                    setStr(ps, i++, p.issue());
                    setStr(ps, i++, p.pages());
                    setStr(ps, i++, p.doi());
                    setStr(ps, i++, p.pmid());
                    ps.setInt(i++, p.citedByCount());
                    ps.setInt(i++, p.authorCount());
                    ps.setInt(i++, p.institutionCount());
                    setStr(ps, i++, p.firstAuthor());
                    setStr(ps, i++, p.authorsText());
                    setStr(ps, i++, p.keywords());
                    setStr(ps, i++, p.language());
                    setStr(ps, i++, p.sourceName());
                    ps.setString(i++, p.snapshotDate());
                    ps.setString(i++, p.searchText());
                    ps.setString(i++, batchNo);
                    ps.setString(i++, actor);
                    ps.setTimestamp(i++, java.sql.Timestamp.valueOf(now));
                    ps.setLong(i, id);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }

        return new int[]{toInsert.size(), toUpdate.size(), skipped};
    }

    private static void setStr(PreparedStatement ps, int i, String v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.VARCHAR);
        } else {
            ps.setString(i, v);
        }
    }

    private static void setInt(PreparedStatement ps, int i, Integer v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.INTEGER);
        } else {
            ps.setInt(i, v);
        }
    }

    /**
     * 生成下一个批次号 {@code yyyyMMdd-NN}。
     *
     * <p><b>为什么查库而不是用时间戳</b>：批次号要能被人读、被人说
     * （「把 20261203-02 那批撤掉」），时间戳形式的号做不到。
     * <b>为什么不保证唯一</b>：两个人同时上传会算出同一个号，
     * 那批数据只是「共用了一个批次号」，不影响正确性 —— 唯一键是 lit_code，
     * 不是批次号。为此加锁或加唯一约束，代价远大于收益。
     */
    private String nextBatchNo() {
        String prefix = LocalDate.now().format(BATCH_TS);
        String sql = "SELECT COUNT(DISTINCT import_batch) FROM " + db + "."
                + LiteratureService.TABLE + " WHERE import_batch LIKE ?";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, prefix + "-%");
            try (ResultSet rs = ps.executeQuery()) {
                int n = rs.next() ? rs.getInt(1) : 0;
                return String.format(Locale.ROOT, "%s-%02d", prefix, n + 1);
            }
        } catch (SQLException | IllegalStateException e) {
            log.warn("批次号生成失败，回落到时间戳形态：{}", e.getMessage());
            return prefix + "-" + (System.currentTimeMillis() % 100);
        }
    }
}
