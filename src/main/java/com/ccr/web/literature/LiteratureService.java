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
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 文献检索：精确/模糊双模式 + 四维排序 + 分页。
 *
 * <p><b>【本模块为什么是「离线导入」而不是「在线检索」】</b>
 * 本系统内网部署，不能出网（{@code tests/e2e/e2e-test.js} 把
 * 「内网部署不允许任何外部资源」钉成了断言）。所以文献只能在能出网的办公机上
 * 抓成 CSV，拷进来由管理员导入。本类做的是<b>在本地库上检索和排序</b>，
 * 不发起任何网络请求。
 *
 * <p><b>【引用次数为什么必须带着日期一起返回】</b>
 * {@code cited_by_count} 是导入那一刻的快照，站内无法产生、也无法自动更新。
 * 只返回数字而不返回 {@code snapshot_date}，三个月后一定有人拿它当实时值追问，
 * 而系统里没有任何东西能自证它是快照。故检索结果的每一行都同时带
 * {@code citedByCount} 与 {@code snapshotMonth}，页面必须成对显示。
 *
 * <p><b>【模糊检索为什么只扫 search_text 一列】</b>
 * 三个理由（完整论证见 {@code 040_literature.sql} 文件头）：
 * ① 摘要列在 DM8 上是 CLOB，{@code LOWER(CLOB)} 支持不确定，一旦不支持
 *    B 院检索直接抛异常而 A 院全绿 —— 这种「只有另一个院会挂」的写法禁止；
 * ② 五列 × N 词元 = 5N 个参数，SQL 随用户输入变长，参数上限成了隐患；
 * ③ 跨字段命中（标题一个词、摘要另一个词）本来就该算命中，合并列天然满足。
 * 故检索时只对 VARCHAR 的 {@code search_text} 做 {@code LIKE}。
 *
 * <p><b>【分页为什么在 Java 侧截断】</b>
 * {@code LIMIT n OFFSET m} 在 DM8 上的支持面不确定：工程方案 §11 写着「DM8 支持」，
 * 而 {@code 增量设计_清单补齐.md:178} 明确记录「不做事 LIMIT/OFFSET，语法不同」，
 * {@code NotifyService} 也因此改成 Java 侧截断。两处说法冲突时，选<b>不依赖方言</b>
 * 的那条：把当前结果集取回内存再切片。
 * <b>失效条件</b>：文献量超过 5 万行、或单次检索超过 500 ms 时，
 * 必须改为 SQL 侧分页 + 应用层倒排索引，而不是继续放宽 {@link #MAX_SCAN_ROWS}。
 */
@Service
public class LiteratureService {

    private static final Logger log = LoggerFactory.getLogger(LiteratureService.class);

    /** 本功能依赖的脚本编号。降级提示里必须点名它，否则运维不知道要跑哪一份 */
    static final String SCRIPT = "040_literature.sql";

    /** 表名（与 040 脚本一致） */
    static final String TABLE = "research_literature";

    /**
     * 单次检索最多取回多少行到内存切片。
     *
     * <p>取 5000 而不是无限：分页在 Java 侧做，全量取回会让「第 1 页」
     * 也要搬运整张表。5000 行 × 约 1.2 KB（列表列不含摘要与检索文本）≈ 6 MB，
     * 单请求可接受。超出这个量就该上倒排索引，而不是把数字调大。
     */
    static final int MAX_SCAN_ROWS = 5000;

    /** 每页默认条数。20 条 ≈ 一屏半，比 10 条少翻一半的页 */
    static final int DEFAULT_PAGE_SIZE = 20;

    /** 每页条数上限。前端传 1000 也不给 —— 那是「一次拉全量」的另一种写法 */
    static final int MAX_PAGE_SIZE = 100;

    // ---------------------------------------------------------------
    // search_text 拼接预算。与 040 文件头「检索文本怎么拼」必须一致。
    // ---------------------------------------------------------------
    /** 标题进检索文本的字符数上限 */
    static final int BUDGET_TITLE = 400;
    /** 摘要进检索文本的字符数上限。注意 abstract_text 存 2000，这里只留 900 */
    static final int BUDGET_ABSTRACT = 900;
    /** 作者串进检索文本的字符数上限 */
    static final int BUDGET_AUTHORS = 300;
    /** 关键词进检索文本的字符数上限 */
    static final int BUDGET_KEYWORDS = 200;
    /** 期刊名进检索文本的字符数上限 */
    static final int BUDGET_JOURNAL = 100;

    /**
     * 四个排序键 + 一个默认，与 040 的四个索引一一对应。
     *
     * <p>用枚举而不是字符串白名单：排序字段要拼进 SQL（{@code ORDER BY} 无法参数化），
     * 靠字符串比较挡注入容易漏（大小写、空格、别名）。枚举的 {@link #orderBy()}
     * 是硬编码常量，用户输入只用于 {@link #of(String)} 的查找，<b>永远不进 SQL</b>。
     */
    enum Sort {
        /** 默认：按引用数降序。没有专门的「相关度」索引，但这个默认要能被解释 */
        RELEVANCE("相关度", "cited_by_count DESC, id ASC", false),
        CITED("引用次数", "cited_by_count DESC, id ASC", true),
        NEWEST("最新", "pub_date DESC, id DESC", true),
        AUTHORS("团队规模", "author_count DESC, id ASC", true),
        CLICKS("点击量", "click_count DESC, id ASC", true);

        private final String label;
        private final String orderBy;
        private final boolean pickable;

        Sort(String label, String orderBy, boolean pickable) {
            this.label = label;
            this.orderBy = orderBy;
            this.pickable = pickable;
        }

        String label() {
            return label;
        }

        /** 已含 {@code ORDER BY} 之后的子句，纯常量，绝不含用户输入 */
        String orderBy() {
            return orderBy;
        }

        /** 是否出现在「排序条」上。RELEVANCE 是默认行为，不作为可选项 */
        boolean pickable() {
            return pickable;
        }

        /**
         * 解析用户传来的排序键。
         *
         * <p><b>无法识别时回落到 RELEVANCE 而不是报错</b>：排序键拼错
         * （或前端版本错位）不该让页面整块打不开，回落到默认排序是安全侧。
         * 但 {@link #pickable()} 为 false 的（RELEVANCE）也不接受外部传入 ——
         * 它只是「没选排序」时的落点，不是一个可选项。
         */
        static Sort of(String raw) {
            if (raw == null || raw.isBlank()) {
                return RELEVANCE;
            }
            String k = raw.trim().toUpperCase(Locale.ROOT);
            for (Sort s : values()) {
                if (s.name().equals(k) && s.pickable) {
                    return s;
                }
            }
            return RELEVANCE;
        }
    }

    private final DataSourceRegistry registry;
    private final String db;

    public LiteratureService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    // ================================================================
    // 规范化与切词（纯函数，便于单测）
    // ================================================================

    /**
     * DOI 规范化：去 {@code https://doi.org/} 等前缀、去空白、转小写。
     *
     * <p><b>为什么必须做</b>：用户从网页上复制 DOI，粘进来的常常是完整 URL
     * （{@code https://doi.org/10.1007/s00134-021-06506-y}），而库里存的是
     * 裸 DOI 小写。不规范化就「明明有这篇却搜不到」，而这恰恰是精确检索
     * 唯一的用途。前端也做一次同样的处理，但后端不能信任前端。
     */
    static String normalizeDoi(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        for (String p : new String[]{"https://doi.org/", "http://doi.org/",
                "https://dx.doi.org/", "http://dx.doi.org/", "doi.org/", "doi:"}) {
            if (s.toLowerCase(Locale.ROOT).startsWith(p)) {
                s = s.substring(p.length()).trim();
            }
        }
        return s.toLowerCase(Locale.ROOT);
    }

    /**
     * 关键词切分：按空白与中英文标点切开，去空、去重、保序。
     *
     * <p><b>中文为什么只能按标点切</b>：本合同不引入分词器（DM8 全文索引能力弱，
     * 上 ES 是新增中间件，见计划 §2.2）。所以「脓毒症休克」是一个词元，
     * {@code LIKE '%脓毒症休克%'} 只能命中连续出现该串的文本；而
     * 「休克 脓毒症」是两个词元，能命中。这个边界必须写在页面上
     * （「多个关键词用空格分开」），否则用户搜一整句得到 0 条，
     * 会认为库里没有这篇 —— 那是比「检索不好用」更坏的误判。
     *
     * <p><b>词元上限 8 个</b>：超过这个数的查询几乎必然是粘贴了一整段话，
     * 而 AND 语义下 8 个词元已经极难同时命中（结果注定为 0）。
     * 截断而不是报错：用户不该因为多打几个字收到一个红框。
     */
    static List<String> tokenize(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String t : raw.split("[\\s,;，；、。！？!?：:\"'“”‘’（）()\\[\\]【】<>《》/\\\\|]+")) {
            String s = t.trim();
            if (s.isEmpty() || out.contains(s)) {
                continue;
            }
            out.add(s);
            if (out.size() >= 8) {
                break;
            }
        }
        return out;
    }

    /**
     * 把词元转成 {@code LIKE} 的模式串，并转义通配符。
     *
     * <p><b>为什么必须转义</b>：用户搜「50%」或「a_b」，若不转义，
     * {@code %} 与 {@code _} 会被当成通配符 —— 「50%」变成「以 50 开头」，
     * 而用户以为在搜字面的百分号。这不是注入（参数已绑定），
     * 是<b>语义错误</b>：结果集不对，却不报错，最难发现。
     * 转义字符用 {@code \}，与 MySQL / DM8 的默认 {@code ESCAPE} 一致，
     * 故不额外写 {@code ESCAPE} 子句 —— 少一处方言分叉。
     */
    static String likePattern(String token) {
        String esc = token.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + esc.toLowerCase(Locale.ROOT) + "%";
    }

    /** 纯数字视为 PMID（{@code 1～12} 位），其余不按 PMID 匹配 */
    static boolean looksLikePmid(String s) {
        return s != null && s.matches("\\d{1,12}");
    }

    /**
     * 计算业务唯一键 {@code lit_code}。
     *
     * <p><b>规则必须与抓取脚本完全一致</b>（{@code scripts/lit_export_seed.py}
     * 的 {@code make_code}）：DOI 规范化小写 → {@code pmid:<pmid>} →
     * {@code sha1:<标题小写|年份> 前 32 位}。
     *
     * <p><b>为什么两侧各实现一次而不是「只信 CSV 里那列」</b>：CSV 的
     * {@code lit_code} 是抓取脚本算好的，正常路径直接用它。但管理员也可能
     * 手工整理一份 CSV（补几个中文文献）、或从旧表格转格式 —— 那份文件里
     * 不会有 {@code lit_code}。此时必须由导入端算，且算出来要与脚本一致，
     * 否则「同一篇从两条路径进来」就变成两行，而引用数还不一样。
     * 这条一致性由 {@code LiteratureServiceTest} 钉住。
     *
     * @param doi   可为空
     * @param pmid  可为空
     * @param title 必填（标题为空的记录在导入时已被拒绝）
     * @param year  可为空；参与哈希，保证「同标题不同年」是两条
     * @return 非空的唯一键
     */
    static String makeCode(String doi, String pmid, String title, Integer year) {
        String d = normalizeDoi(doi);
        if (!d.isEmpty()) {
            return d;
        }
        if (pmid != null && !pmid.isBlank()) {
            return "pmid:" + pmid.trim();
        }
        String norm = (title == null ? "" : title.trim().toLowerCase(Locale.ROOT))
                + "|" + (year == null ? "" : year);
        return "sha1:" + sha1Hex32(norm);
    }

    /**
     * 取 SHA-1 十六进制的前 32 位。
     *
     * <p>不用 {@code MessageDigest} 的 40 位全串：32 位十六进制已有 128 bit
     * 空间，对「几千到几万条文献」而言碰撞概率可忽略，而列宽省下 8 个字符。
     * <b>与 Python 侧 {@code hexdigest()[:32]} 对齐</b> —— 位数不同会导致
     * 同一篇在两套实现下算出不同 code，是最隐蔽的一类不一致。
     */
    private static String sha1Hex32(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] dig = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(40);
            for (byte b : dig) {
                sb.append(String.format("%02x", b));
            }
            return sb.substring(0, 32);
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-1 是 JDK 必备算法，取不到说明运行环境被裁剪过。
            // 此时不能退回「用标题当 code」—— 那会把标题里的特殊字符带进唯一键，
            // 并且在 DOI 变化时产生重复行。宁可失败。
            throw new IllegalStateException("运行环境缺少 SHA-1，无法生成文献唯一键", e);
        }
    }

    /**
     * 拼检索文本：各字段截断后小写、去标点，用空格连接。
     *
     * <p><b>为什么在这里拼、而不是查的时候拼</b>：查的时候拼意味着每行都要
     * 做一次多字段拼接与 LOWER，那等于放弃索引（虽然 LIKE 前导通配本来就用不上
     * 索引，但代价是每行多算 5 次函数）。更重要的是<b>方言</b>：拼接要跨字段，
     * 而 CLOB 在 DM8 上能否参与 {@code LOWER}/{@code REPLACE} 不确定。
     * 导入时在 Java 里算一次，存成 VARCHAR，检索侧只做一次 LIKE —— 两个院都稳。
     *
     * <p><b>标点替换成空格而不是删除</b>：删除会把「sepsis-induced」变成
     * 「sepsisinduced」，导致搜「sepsis」命中不到（因为不再是独立的词边界）。
     * 换成空格后，{@code likePattern} 的 {@code %sepsis%} 才符合直觉。
     *
     * <p>预算见 {@link #BUDGET_TITLE} 等常量，合计不超过 1900 字符，
     * 与 040 的 {@code VARCHAR(2000) / VARCHAR(6000)} 对应。
     */
    static String buildSearchText(String title, String abstractText, String authorsText,
                                 String keywords, String journalName, String litCode) {
        StringBuilder sb = new StringBuilder(1900);
        appendPart(sb, litCode, 80);
        appendPart(sb, title, BUDGET_TITLE);
        appendPart(sb, abstractText, BUDGET_ABSTRACT);
        appendPart(sb, authorsText, BUDGET_AUTHORS);
        appendPart(sb, keywords, BUDGET_KEYWORDS);
        appendPart(sb, journalName, BUDGET_JOURNAL);
        return sb.toString();
    }

    /** 归一一段文本并追加，超长按字符截断（不按字节，避免切坏多字节字符） */
    private static void appendPart(StringBuilder sb, String raw, int max) {
        if (raw == null) {
            return;
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return;
        }
        if (t.length() > max) {
            // 不能按字节切：会把一个汉字切成半个，入库即乱码。
            // 字符级截断 + 去掉尾部可能被切断的代理对，是最省事的稳妥做法。
            int cut = max;
            if (Character.isHighSurrogate(t.charAt(cut - 1))) {
                cut--;
            }
            t = t.substring(0, cut);
        }
        // 标点/符号统一换成空格，保证词边界；连续空白最后压成一个
        String norm = t.toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Punct}&&[^%._\\-/]]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (!norm.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(norm);
        }
    }

    // ================================================================
    // 数据模型
    // ================================================================

    /**
     * 一条检索结果。
     *
     * <p>{@code citedByCount} 与 {@code snapshotMonth} <b>必须一起用</b>：
     * 单看数字会被当成实时值。{@code snapshotMonth} 取 {@code yyyy-MM}，
     * 因为页面上的说法是「截至 2026-12」，精确到日没有意义还占地方。
     *
     * <p>{@code abstractText} 只在详情里非 null（列表不取，见 {@link #detail}）。
     */
    record Row(long id, String litCode, String title, String journalName, Integer pubYear,
               String pubDate, String volume, String issue, String pages,
               String doi, String pmid, int citedByCount, int authorCount,
               int institutionCount, String firstAuthor, String authorsText,
               String keywords, String language, String snapshotMonth,
               int clickCount, String abstractText) {
    }

    // ================================================================
    // 检索
    // ================================================================

    /**
     * 检索入口。
     *
     * @param mode {@code EXACT} / {@code FUZZY}，其它值按 FUZZY 处理
     * @param q    关键词。EXACT 下是一个 DOI/PMID/标题；FUZZY 下可含多个词元
     * @param sort 排序键，见 {@link Sort#of}
     * @param page 页码，从 1 开始；越界会被夹到合法范围
     * @param size 每页条数
     */
    public Map<String, Object> search(String mode, String q, String sort, int page, int size) {
        String m = "EXACT".equalsIgnoreCase(mode) ? "EXACT" : "FUZZY";
        int sz = clampSize(size);
        Sort s = Sort.of(sort);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", m);
        out.put("sort", s.name());
        out.put("sortLabel", s.label());
        out.put("sorts", sortOptions());

        // 空查询：不返回任何行，也不报错。但要说清「库里有 N 篇」——
        // 否则「0 条」会被读成「库里没东西」，那正是本模块要消灭的误判。
        if (q == null || q.isBlank()) {
            int total = countAll();
            out.put("rows", List.of());
            out.put("total", 0);
            out.put("rowTotal", total);
            out.put("page", 1);
            out.put("size", sz);
            out.put("pages", 0);
            out.put("truncated", false);
            out.put("note", total == 0
                    ? "库中暂无文献。请联系管理员导入（页面底部有上传入口）。"
                    : "请输入关键词开始检索。库中共 " + total + " 篇文献。");
            return out;
        }

        List<String> tokens = "EXACT".equals(m) ? List.of() : tokenize(q);
        List<Row> rows;
        boolean truncated = false;
        try {
            if ("EXACT".equals(m)) {
                rows = scanExact(q.trim(), s);
            } else if (tokens.isEmpty()) {
                // 全是标点：按「没有有效词元」处理，不拼一条恒真的 SQL
                rows = new ArrayList<>();
            } else {
                ScanResult r = scanFuzzy(tokens, s);
                rows = r.rows();
                truncated = r.truncated();
            }
        } catch (SQLException | IllegalStateException e) {
            // 表不存在是预期内情形（040 未执行）：降级成空结果 + 明说原因，绝不 500。
            // 一次未执行的迁移脚本不该变成一个打不开的页面。
            //
            // 【为什么还要捕 IllegalStateException】DataSourceRegistry 在
            // 「数据源 url 没配置」时抛的是 IllegalStateException（不是 SQLException），
            // 它继承 RuntimeException，不受 catch(SQLException) 管辖 —— 于是
            // 类注释里那句「绝不 500」在同一份文件里就是假的：开发期默认配置
            // 的 url 为空串，任何一次检索都会 500。AuditService 早就按同一纪律
            // 写成 `SQLException | IllegalStateException`，此处对齐。
            log.warn("文献检索失败，降级为空结果: {}", e.getMessage());
            out.put("degraded", true);
            out.put("rows", List.of());
            out.put("total", 0);
            out.put("page", 1);
            out.put("size", sz);
            out.put("pages", 0);
            out.put("truncated", false);
            out.put("note", "文献表不可读，请确认 " + SCRIPT + " 已执行。原始错误："
                    + e.getMessage());
            return out;
        }

        int total = rows.size();
        int pages = total == 0 ? 0 : (total + sz - 1) / sz;
        int p = pages == 0 ? 1 : Math.max(1, Math.min(page, pages));
        int from = Math.min((p - 1) * sz, total);
        int to = Math.min(from + sz, total);

        out.put("rows", rows.subList(from, to));
        out.put("total", total);
        out.put("page", p);
        out.put("size", sz);
        out.put("pages", pages);
        out.put("truncated", truncated);
        if (truncated) {
            // 截断必须说出来：不说的话「共 5000 条」会被当成全量，
            // 而实际库里可能有 5 万条 —— 这是「静默的不完整」，
            // 与本模块存在的理由（避免把「库里没有」读成「领域没人写」）同一个道理。
            out.put("note", "结果超过 " + MAX_SCAN_ROWS + " 条，仅统计前 "
                    + MAX_SCAN_ROWS + " 条。请增加关键词缩小范围。");
        }
        if (rows.isEmpty()) {
            int libTotal = countAll();
            out.put("rowTotal", libTotal);
            out.put("note", libTotal == 0
                    ? "库中暂无文献。请联系管理员导入。"
                    : "没有匹配的文献（库中共 " + libTotal + " 篇）。"
                      + "多个关键词请用空格分开；AND 语义要求每个词都出现在同一篇里。");
        }
        out.put("tokens", tokens);
        return out;
    }

    private int clampSize(int size) {
        if (size <= 0) {
            return DEFAULT_PAGE_SIZE;
        }
        return Math.min(size, MAX_PAGE_SIZE);
    }

    /** 库内总篇数。用于「0 条结果」时区分「库里空」与「关键词没命中」 */
    public int countAll() {
        String sql = "SELECT COUNT(*) FROM " + db + "." + TABLE + " WHERE del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException | IllegalStateException e) {
            log.warn("文献总数读取失败（{} 可能未执行）: {}", SCRIPT, e.getMessage());
            return 0;
        }
    }

    /**
     * 全库聚合：年份分布 / 来源通道 / 来源期刊 Top10。检索页首屏概览图的数据源。
     *
     * <p><b>为什么必须单独一个聚合接口，而不是前端拿当前页画</b>：列表一次只回
     * 一页（默认 20 行），拿一页画「全库年份分布」是把样本当总体 —— 那是
     * 「静默的错图」，比没图更坏。聚合在 SQL 侧 GROUP BY，结果集只有几百行，
     * 不触碰 {@link #MAX_SCAN_ROWS} 的扫描预算。
     *
     * <p><b>为什么期刊只回 Top10 而 SQL 里不写 LIMIT</b>：DM8 的 LIMIT 方言不可靠
     * （与本类注释「分页在 Java 侧截断」同一理由），故按计数降序取回后由 Java 截前 10。
     *
     * <p>降级纪律与 {@link #search} 一致：表不存在（040 未执行）返回
     * {@code degraded:true} + 原因，绝不 500。
     */
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        try (Connection c = registry.getResearch().getConnection()) {
            out.put("total", countAll());
            // 年份按年升序：时间轴的读法是「从左到右看趋势」，
            // 与期刊榜「从大到小看排名」是两种读法，不能用一个顺序。
            out.put("byYear", groupCounts(c, "pub_year",
                    "pub_year IS NOT NULL", null, true));
            out.put("bySource", groupCounts(c, "source_name",
                    "source_name IS NOT NULL AND source_name <> ''", null, false));
            out.put("byJournal", groupCounts(c, "journal_name",
                    "journal_name IS NOT NULL AND journal_name <> ''", 10, false));
        } catch (SQLException | IllegalStateException e) {
            log.warn("文献聚合失败（{} 可能未执行）: {}", SCRIPT, e.getMessage());
            out.clear();
            out.put("degraded", true);
            out.put("note", "文献表不可读，请确认 " + SCRIPT + " 已执行。原始错误："
                    + e.getMessage());
        }
        return out;
    }

    /**
     * 单列计数聚合。列名与过滤条件是<b>硬编码常量</b>（调用方只从 stats() 的三处
     * 传入），用户输入永远不进 SQL —— 与 {@link Sort#orderBy} 同一纪律。
     *
     * @param topN 只保留前 N 组（按计数降序）；{@code null} 表示全量返回
     * @param ascByKey {@code true} 按分组键升序（时间轴用），{@code false} 按计数降序
     */
    private List<Map<String, Object>> groupCounts(Connection c, String column,
                                                  String whereExtra, Integer topN,
                                                  boolean ascByKey) throws SQLException {
        String sql = "SELECT " + column + " AS k, COUNT(*) AS n FROM " + db + "." + TABLE
                + " WHERE del_flag = '0' AND " + whereExtra
                + " GROUP BY " + column
                + (ascByKey ? " ORDER BY k ASC" : " ORDER BY n DESC");
        List<Map<String, Object>> out = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                if (topN != null && out.size() >= topN) {
                    // 不 break：游标必须读完（DM8 驱动对半读的 ResultSet
                    // 关闭时会警告），只是不再收集
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("key", rs.getString("k"));
                m.put("n", rs.getLong("n"));
                out.add(m);
            }
        }
        return out;
    }

    /**
     * 精确检索。
     *
     * <p>三路 OR：DOI 相等 / PMID 相等 / 标题相等（忽略大小写）。
     * 用 OR 而不是「先判形态再决定查哪一列」，是为了让「我粘了标题」
     * 和「我粘了 DOI」都能命中，不必让用户先选对类型。
     *
     * <p>{@code LOWER(title)} 对 VARCHAR 在两种库上都是安全操作
     * （title 是 VARCHAR 而非 CLOB），故这里可以带函数。它走不了索引，
     * 但精确检索返回 0～1 行，加索引毫无意义。
     */
    private List<Row> scanExact(String raw, Sort s) throws SQLException {
        String doi = normalizeDoi(raw);
        String sql = "SELECT " + SELECT_COLS + " FROM " + db + "." + TABLE
                + " WHERE del_flag = '0' AND ("
                + "LOWER(doi) = ? OR pmid = ? OR LOWER(title) = ?)"
                + " ORDER BY " + s.orderBy();
        List<Row> out = new ArrayList<>();
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, doi);
            // 不是纯数字时给一个不可能命中的哨兵值，而不是 null：
            // `pmid = NULL` 在 SQL 里恒为 UNKNOWN，会让整条 OR 组失效
            // （三路只剩两路，且大括号逻辑看起来还在）。哨兵值不会命中也无害。
            ps.setString(2, looksLikePmid(raw) ? raw : "\u0000no-pmid");
            ps.setString(3, raw.toLowerCase(Locale.ROOT));
            // 精确命中天然 0～1 行，但用户可能粘的是某个通用词当标题，
            // 那样会命中很多行。限制数量防止把整库拉回来。
            ps.setMaxRows(MAX_SCAN_ROWS + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next() && out.size() < MAX_SCAN_ROWS) {
                    out.add(toRow(rs, false));
                }
            }
        }
        return out;
    }

    /**
     * 模糊检索。
     *
     * <p><b>AND 语义</b>：每个词元都必须命中 {@code search_text}。
     * 搜「脓毒症 液体复苏」的人要的是<b>同时讲这两件事</b>的文献；
     * 用 OR 会把只要沾一个词的全捞出来 —— 那不是检索，是倒垃圾。
     *
     * <p>因为分页在 Java 侧做，「总数」就是取回的行数；超过上限时为
     * {@link #MAX_SCAN_ROWS} 并标记 {@code truncated}。
     */
    private ScanResult scanFuzzy(List<String> tokens, Sort s) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT ").append(SELECT_COLS)
                .append(" FROM ").append(db).append(".").append(TABLE)
                .append(" WHERE del_flag = '0'");
        for (int i = 0; i < tokens.size(); i++) {
            sql.append(" AND search_text LIKE ?");
        }
        sql.append(" ORDER BY ").append(s.orderBy());

        List<Row> rows = new ArrayList<>();
        boolean truncated = false;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < tokens.size(); i++) {
                // 参数绑定，绝不拼串：关键词来自用户输入，拼进 SQL 就是注入
                ps.setString(i + 1, likePattern(tokens.get(i)));
            }
            // 多取一行用于判断「是否还有更多」：结果恰好等于上限时
            // 不该报截断，那会让人白白去加关键词。
            ps.setMaxRows(MAX_SCAN_ROWS + 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rows.size() >= MAX_SCAN_ROWS) {
                        truncated = true;
                        break;
                    }
                    rows.add(toRow(rs, false));
                }
            }
        }
        return new ScanResult(rows, truncated);
    }

    /** 一次扫描的结果：行 + 是否被上限截断（总数即 {@code rows.size()}） */
    private record ScanResult(List<Row> rows, boolean truncated) {
    }

    /** 列表列。不取 abstract_text 与 search_text：卡片不显示，白占带宽 */
    private static final String SELECT_COLS = "id, lit_code, title, journal_name, pub_year,"
            + " pub_date, volume, issue, pages, doi, pmid, cited_by_count, author_count,"
            + " institution_count, first_author, authors_text, keywords, language,"
            + " snapshot_date, click_count";

    /**
     * 详情：按 id 取一条，含摘要。
     *
     * <p><b>为什么列表不带摘要、详情才带</b>：列表一次 20 行 × 2 KB 摘要 = 40 KB，
     * 而卡片上根本不显示摘要全文。这是本项目在队列页学到的教训 ——
     * 「一次渲染 200 行」的代价不在数据库，在浏览器。
     *
     * @return 找不到返回 {@code null}（调用方据此回 404，而不是空对象）
     */
    public Row detail(long id) {
        String sql = "SELECT " + SELECT_COLS + ", abstract_text FROM " + db + "." + TABLE
                + " WHERE id = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? toRow(rs, true) : null;
            }
        } catch (SQLException | IllegalStateException e) {
            log.warn("文献详情读取失败（id={}）: {}", id, e.getMessage());
            return null;
        }
    }

    /**
     * 行映射。
     *
     * @param withAbstract 是否读取 {@code abstract_text}。
     *                     <b>必须显式传</b>而不是试读：列表 SQL 里没有这一列，
     *                     {@code rs.getString} 对不存在的列会抛异常，
     *                     而那种异常发生在遍历途中，表现为「第 21 行开始报错」——
     *                     即分页第一页正常、第二页 500，极难定位。
     */
    private Row toRow(ResultSet rs, boolean withAbstract) throws SQLException {
        Object year = rs.getObject("pub_year");
        java.sql.Date snap = rs.getDate("snapshot_date");
        return new Row(
                rs.getLong("id"),
                rs.getString("lit_code"),
                rs.getString("title"),
                rs.getString("journal_name"),
                year == null ? null : ((Number) year).intValue(),
                dateText(rs.getDate("pub_date")),
                rs.getString("volume"),
                rs.getString("issue"),
                rs.getString("pages"),
                rs.getString("doi"),
                rs.getString("pmid"),
                rs.getInt("cited_by_count"),
                rs.getInt("author_count"),
                rs.getInt("institution_count"),
                rs.getString("first_author"),
                rs.getString("authors_text"),
                rs.getString("keywords"),
                rs.getString("language"),
                snap == null ? null : snap.toLocalDate().toString().substring(0, 7),
                rs.getInt("click_count"),
                withAbstract ? rs.getString("abstract_text") : null);
    }

    private static String dateText(java.sql.Date d) {
        return d == null ? null : d.toLocalDate().toString();
    }

    // ================================================================
    // 排序选项（给前端渲染排序条）
    // ================================================================

    // ================================================================
    // 点击计数
    // ================================================================

    /**
     * 5 分钟去重窗口：同一用户同一篇只计一次。
     *
     * <p><b>【为什么在内存里而不落库】</b>
     * 这个 Map 的唯一用途是「别让同一个人连点十次算十次」。它丢失的代价是
     * 某次重启后 5 分钟内的重复点击可能被多算一两次 —— 与落一张
     * {@code lit_click_log} 表、为它写清理任务相比，这个代价可以接受。
     * 点击量本身是「这篇被谁关注过」的粗略信号，不是需要精确对账的记账。
     *
     * <p><b>【为什么必须有容量上限】</b>
     * 无上限的 Map 在长期运行里就是内存泄漏：每个 (用户, 文献) 组合一条，
     * 一年下来几十万条。故超过 {@link #CLICK_WINDOW_MAX} 时整体清空 ——
     * 清空的后果只是「某个用户这 5 分钟内可能被重复计一次」，
     * 比 OOM 好得多，也比写一个 LRU 简单（这里不需要 LRU 的精度）。
     */
    private final Map<String, Long> clickWindow = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long CLICK_WINDOW_MS = 5 * 60 * 1000L;
    private static final int CLICK_WINDOW_MAX = 20_000;

    /**
     * 记一次点击。
     *
     * <p><b>【为什么返回 boolean 而不是 void】</b>
     * 接口不需要它（前端静默），但测试需要区分「计了」与「被窗口挡了」——
     * 没有这个区分，「连点 10 次只加 1」这条判据就只能靠查库来验。
     *
     * @param user 登录名；null 或空表示未登录，直接不计数
     * @return 是否真的累加了
     */
    public boolean recordClick(long id, String user) {
        if (user == null || user.isBlank()) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (clickWindow.size() > CLICK_WINDOW_MAX) {
            clickWindow.clear();
        }
        String key = user + "\u0000" + id;
        Long prev = clickWindow.get(key);
        if (prev != null && now - prev < CLICK_WINDOW_MS) {
            return false;
        }
        clickWindow.put(key, now);

        String sql = "UPDATE " + db + "." + TABLE
                + " SET click_count = click_count + 1 WHERE id = ? AND del_flag = '0'";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, id);
            return ps.executeUpdate() > 0;
        } catch (SQLException | IllegalStateException e) {
            // 计数失败绝不能让「打开一篇文献」失败。这里连 WARN 都很少见地
            // 降到 debug：表没建时每次点击都会打一行，而那不是需要人处理的事。
            log.debug("文献点击计数失败（id={}）: {}", id, e.getMessage());
            return false;
        }
    }

    /**
     * 可选的排序键，供页面渲染排序条。
     *
     * <p>与 {@link Sort} 单一来源：前端不维护第二份列表，否则「加了一个排序键
     * 但页面没显示」这种不一致迟早发生，而表现是「接口支持、界面看不到」。
     */
    public List<Map<String, Object>> sortOptions() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Sort s : Sort.values()) {
            if (!s.pickable()) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", s.name());
            m.put("label", s.label());
            out.add(m);
        }
        return out;
    }
}
