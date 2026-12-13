package com.ccr.web;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.cohort.CohortFilter;
import com.ccr.web.cohort.CohortFilterSql;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 变量字典：分组概览、变量详见（类型/单位/参考区间/缺失率）。
 *
 * <p><b>为什么把「列表」与「统计」拆成两个接口：</b>
 * 列表只读 {@code dim_item}（几百行），毫秒级；统计要扫
 * {@code fact_observation}（1,812 万行）等事实表，几百毫秒到数秒。
 * 合并成一个接口会让「打开变量字典页」这件事取决于事实表有多大 ——
 * 数据一多，页面白屏十几秒，用户以为系统挂了。
 *
 * <p>故：{@code /api/variables} 只给列表（页面立即可渲染），
 * {@code /api/variables/{module}/stats} 给该模块的覆盖率（用户点开才查）。
 *
 * <p><b>缺失率的口径见 {@link VariableCatalog#valueStatsSql}：</b>
 * 按「覆盖实体数 / 分母实体数」，不按行数。按行算会把
 * 「1 个病人测了 10 次」当成覆盖良好，而科研关心的是有多少病例有该变量。
 */
@Service
public class VariableService {

    private static final Logger log = LoggerFactory.getLogger(VariableService.class);

    /** 单模块一次最多返回的变量数。dim_item 单模块最大约 750 项，这里取全量 */
    static final int MAX_ITEMS_PER_MODULE = 1000;
    static final int MAX_SEARCH_ITEMS = 100;

    /** 覆盖率查询超时（秒）。事实表可能是千万行，超时就降级而不是让页面一直转 */
    static final int STATS_TIMEOUT_SECONDS = 20;

    /**
     * 覆盖率分批的批大小（item 个数）。
     *
     * <p>为什么分批、为什么是 50：见
     * {@link #coverageByItemId} 的说明。取值过大（如 500）会让
     * {@code item_id IN (...)} 过长，优化器可能放弃索引改走全表扫；
     * 过小则往返次数过多。50 让单模块（最多约 750 项）分约 15 批。
     */
    static final int COVERAGE_BATCH = 50;

    private final DataSourceRegistry registry;
    private final String db;

    /**
     * 变量定义覆盖层。
     *
     * <p><b>字段注入而不是构造器参数</b>：{@link VariableService} 的构造器是
     * 两参数，{@code PackDictionaryGuardTest} 等用例直接 {@code new} 它。
     * 加第三个位置参数要改所有调用点，而位置错位不会报错（都是服务对象）——
     * 这类「静默用错服务」的错在本项目出现过，故沿用按需注入。
     *
     * <p>为 null（单测未注入）时一律走代码兜底：输出与改动前逐字段相同。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private VariableDefService defs;

    public VariableService(DataSourceRegistry registry, DataSourceProperties props) {
        this.registry = registry;
        this.db = props.getResearch().getSchemas().getCore();
    }

    /**
     * 变量列表：按模块分组，每组给出变量详见表。
     *
     * <p><b>为什么一次把全部模块的变量都查出来，而不是按模块分页：</b>
     * {@code dim_item} 总量是几百到两千行级，一次读完全部变量
     * 比「先查分组、再逐组查变量」少 N 次往返（N=模块数）。
     * 而且前端一次拿到全部就能本地筛选，不必再发请求。
     * 这与事实表的统计是两回事 —— 后者才是必须拆开的。
     */
    public Map<String, Object> list() {
        return list(false);
    }

    /** 变量中心在浏览器分批渲染，需要完整字典才能搜索和还原已选编码。 */
    public Map<String, Object> list(boolean complete) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        List<Map<String, Object>> groups = new ArrayList<>();

        // 【DB 配置优先、代码兜底】
        // 038 未执行或表内无数据时 loadDefsSafe() 返回空 Map，
        // 下面的循环一个分支都不会进 —— 输出与改动前逐字段相同。
        // 这条是硬要求：一次未执行的迁移脚本不许让变量字典页变样。
        Map<String, VariableDefService.Def> defsByKey =
                defs == null ? Map.of() : defs.loadDefsSafe();
        int defApplied = 0;

        String sql = "SELECT source_module, item_code, item_name, item_unit, is_number,"
                + " val_min, val_max, risk_min, risk_max, io_type"
                + " FROM " + db + ".dim_item WHERE del_flag = '0'"
                + " ORDER BY source_module, item_code";
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {

            // 按模块分桶。用一个 LinkedHashMap 保序：
            // 直接按 SQL 的 ORDER BY 顺序追加，分组顺序稳定，页面不会每次刷新换序
            Map<String, List<Map<String, Object>>> buckets = new LinkedHashMap<>();
            Map<String, Long> counts = new LinkedHashMap<>();
            while (rs.next()) {
                String module = rs.getString("source_module");
                String code = rs.getString("item_code");
                VariableDefService.Def def = defsByKey.get(module + "|" + code);
                // 配成「停用」的变量既不进清单也不计入条目数：
                // 计入会让组头写着「1,200 项」而下表只有 1,180 行，
                // 读的人会以为表格少渲染了
                if (def != null && !def.enabled()) {
                    continue;
                }
                List<Map<String, Object>> list = buckets.computeIfAbsent(module,
                        k -> new ArrayList<>());
                counts.merge(module, 1L, Long::sum);
                if (!complete && list.size() >= MAX_ITEMS_PER_MODULE) {
                    continue;
                }
                Map<String, Object> row = variableRow(rs);
                if (def != null) {
                    VariableDefService.applyDef(row, def);
                    defApplied++;
                }
                list.add(row);
            }

            for (Map.Entry<String, List<Map<String, Object>>> e : buckets.entrySet()) {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("module", e.getKey());
                g.put("name", VariableCatalog.label(e.getKey()));
                g.put("count", counts.get(e.getKey()));
                g.put("items", e.getValue());
                // 该模块能否算覆盖率。不能的（如 measure）前端不显示统计按钮，
                // 而不是点了才报「不支持」
                g.put("statsSupported", VariableCatalog.supported(e.getKey()));
                groups.add(g);
            }

            m.put("groups", groups);
            if (groups.isEmpty()) {
                m.put("degraded", true);
                m.put("note", "dim_item 为空：需先跑各模块的字典同步任务");
            }
        } catch (SQLException e) {
            log.error("变量目录查询失败", e);
            m.put("error", "数据库查询失败：" + e.getMessage());
            m.put("groups", List.of());
        }
        // 只有真的用了配置才下发这个计数：无配置时不加键，
        // 「清空配置后输出与改动前逐字段一致」才对得上
        if (defApplied > 0) {
            m.put("defApplied", defApplied);
            m.put("defSource", "DB");
        }
        return m;
    }

    /** Search the complete synchronized dictionary, including items beyond the page-list cap. */
    public Map<String, Object> search(String module, String query, boolean exactCode) {
        Map<String, Object> out = new LinkedHashMap<>();
        String mod = module == null ? "" : module.trim().toLowerCase(java.util.Locale.ROOT);
        String term = query == null ? "" : query.trim();
        Set<String> allowed = new LinkedHashSet<>(VariableDefService.modules());
        allowed.add("measure");
        if (!allowed.contains(mod)) {
            out.put("error", "未知的数据类型模块：" + mod);
            out.put("items", List.of());
            return out;
        }
        if (term.isEmpty() || (!exactCode && term.length() < 2)) {
            out.put("items", List.of());
            out.put("note", "请输入至少两个字符搜索变量名称或编码");
            return out;
        }

        String sql = "SELECT source_module, item_code, item_name, item_unit, is_number,"
                + " val_min, val_max, risk_min, risk_max, io_type FROM " + db
                + ".dim_item WHERE del_flag = '0' AND source_module = ?"
                + (exactCode ? " AND item_code = ?"
                        : " AND (LOWER(item_code) LIKE ? ESCAPE '!' OR LOWER(item_name) LIKE ? ESCAPE '!')")
                + " ORDER BY item_name, item_code";
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, VariableDefService.Def> definitions = defs == null
                ? Map.of() : defs.loadDefsSafe();
        String pattern = "%" + term.toLowerCase(java.util.Locale.ROOT)
                .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, mod);
            ps.setString(2, exactCode ? term : pattern);
            if (!exactCode) ps.setString(3, pattern);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString("item_code");
                    VariableDefService.Def def = definitions.get(mod + "|" + code);
                    if (!exactCode && def != null && !def.enabled()) continue;
                    if (items.size() == MAX_SEARCH_ITEMS) {
                        out.put("truncated", true);
                        break;
                    }
                    Map<String, Object> row = variableRow(rs);
                    row.put("module", mod);
                    if (def != null) VariableDefService.applyDef(row, def);
                    items.add(row);
                }
            }
            out.put("items", items);
            out.putIfAbsent("truncated", false);
        } catch (SQLException e) {
            log.warn("变量字典搜索失败 module={}：{}", mod, e.getMessage());
            out.put("error", "变量字典搜索失败：" + e.getMessage());
            out.put("items", List.of());
        }
        return out;
    }

    /**
     * 变量字典<b>全量</b>摊平：一行一个变量，<b>不经过</b>
     * {@link #MAX_ITEMS_PER_MODULE} 的截断分支。
     *
     * <p><b>为什么必须存在这个方法（这是正在发生的缺陷，不是预防）：</b>
     * {@link #list()} 第 97 行是 {@code if (list.size() >= MAX_ITEMS_PER_MODULE) continue;}
     * —— {@code continue} 就是悄悄跳过，不报任何错。真库实测各模块条目数
     * {@code drug=8745 / io=1725 / observe=175 / abs=15 / lab=12} 合计 <b>10,672</b>，
     * 而 {@code list()} 只交出 <b>2,202</b> 项，<b>丢了 79%</b>。
     *
     * <p>研究包要求字典全量进包（PRD §6.5），若复用 {@code list()} 的
     * {@code items}，包里就会是一份 2,202 行的 {@code variable-dictionary.csv}：
     * {@code SHA256SUMS.txt} 校验通过、清单也没撒谎，<b>缺的部分没有任何痕迹</b>。
     * 更糟的是 {@code counts.merge}（第 96 行）在截断判断<b>之前</b>执行，
     * 所以 {@code count} 仍然准确 —— {@code INDEX.md} 写「10,672 项」而
     * 文件只有 2,202 行，<b>同一份包里两个数字自相矛盾</b>，
     * 而这正是本包声称要消灭的东西。
     *
     * <p><b>为什么必须 {@code public}：</b>包服务位于 {@code com.ccr.web.stats.pack}，
     * 与本类不同包。<b>{@code static} 不等于 {@code public}</b>，
     * 包可见时包侧根本调不到，唯一出路就是再抄一份带截断的查询——
     * 那等于把本项要拦的形态重新引入。
     *
     * <p><b>为什么不复用 {@link #list()} 的 SQL 后再补查：</b>截断发生
     * 在内存里（{@code list} 里那个 {@code continue}），SQL 本身是全量的，
     * 但「先截断再补」要判断「补哪些」——而截断没有留痕，事后无法知道缺了谁。
     * 故这里是<b>独立的全量查询</b>，并把 {@code list()} 那边一行不改：
     * 页面用 {@code list()}（它有明确的性能上限，那是对的取舍），
     * 出包用本方法（它要的是完整性）。
     *
     * @return 逐行变量元数据，键与 {@link #list()} 的 {@code items} 完全一致
     *         （{@code code / name / unit / type / referenceRange / direction / ioType}）
     *         外加 {@code module}，因为摊平后没有外层分组可供判断模块
     * @throws IllegalStateException 读库失败时抛出。**与 {@code list()} 不同，
     *         这里不返回空列表**：出包侧无法用「空字典」区分「库坏了」与
     *         「字典本来为空」，而前者若被当成后者，就会产出
     *         「字典模块 0 项」的包并一路绿灯
     */
    public List<Map<String, Object>> listRowsUncapped() {
        List<Map<String, Object>> out = new ArrayList<>();
        String sql = "SELECT source_module, item_code, item_name, item_unit, is_number,"
                + " val_min, val_max, risk_min, risk_max, io_type"
                + " FROM " + db + ".dim_item WHERE del_flag = '0'"
                + " ORDER BY source_module, item_code";
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                // 复用同一个 variableRow：两份行装配会让「页面显示的变量」
                // 与「包里的变量」在单位/类型/参考区间的表现上分叉，
                // 而那种分叉没人比对过——包的字典会被当成页面的字典
                Map<String, Object> v = variableRow(rs);
                v.put("module", rs.getString("source_module"));
                // 【包内字典要原始五列，故在此补上——不改 variableRow 一行】
                // 本方法的 SQL（上面那条 SELECT）本来就把这五列查出来了，
                // 只是 variableRow 把它们折叠成了「值类型」（三态）与
                // 「参考区间」（一段给人读的描述串）。
                // **不能从 type 与 referenceRange 反推**：那是「把描述串还原成
                // 结构化字段」，而 referenceRange 是人读的区间文本（如
                // 「正常 0 ~ 10；危急 0 ~ 1」），不是可解析的边界；
                // 反推必然有损，且损失的方向不可知（写进包里的字典会被读成
                // 「原始值就是这样」，而实际是反推出来的）。
                // 为什么补在这里而不是改 variableRow：variableRow 是页面变量字典
                // 也在用的同一实现（第 176-179 行注释），改它会让页面
                // 跟着变——而页面那侧有既有基线。补在 listRowsUncapped 里，
                // 影响的只有出包路径。
                // isNumber 原样传（可能是 NULL）：NULL 表示「字典没声明」，
                // 与 '0'（明确是文本）是两件事（见 variableRow 第 211-215 行注释）
                v.put("isNumber", rs.getString("is_number"));
                v.put("valMin", rs.getString("val_min"));
                v.put("valMax", rs.getString("val_max"));
                v.put("riskMin", rs.getString("risk_min"));
                v.put("riskMax", rs.getString("risk_max"));
                out.add(v);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取变量字典全量失败：" + e.getMessage(), e);
        }
        return out;
    }

    /** 逐模块条目数（全量口径）。供出包侧核对「库里有多少项」 */
    public Map<String, Long> moduleCountsUncapped() {
        Map<String, Long> m = new LinkedHashMap<>();
        try (Connection c = registry.getResearch().getConnection();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT source_module, COUNT(*) AS n FROM " + db + ".dim_item"
                             + " WHERE del_flag = '0' GROUP BY source_module")) {
            while (rs.next()) {
                m.put(rs.getString(1), rs.getLong(2));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取变量字典逐模块条目数失败：" + e.getMessage(), e);
        }
        return m;
    }

    private Map<String, Object> variableRow(ResultSet rs) throws SQLException {
        Map<String, Object> v = new LinkedHashMap<>();
        String module = rs.getString("source_module");
        String code = rs.getString("item_code");
        String unit = rs.getString("item_unit");
        // 【不要把 NULL 折成 false】原写法是
        //   boolean isNumber = "1".equals(...)
        // NULL 与 '0' 都被压成 false，导致「字典没声明」与「明确是文本」
        // 无法区分，10662 项全被标成文本型。这里原样传 NULL 下去。
        String isNumber = rs.getString("is_number");

        v.put("code", code);
        v.put("name", rs.getString("item_name"));
        v.put("unit", unit);
        // 界面别名和展示单位允许覆盖，取数必须使用原始字典单位。
        v.put("sourceUnit", unit);
        v.put("type", VariableCatalog.valueType(isNumber, unit != null && !unit.isBlank()));
        v.put("referenceRange", VariableCatalog.referenceRange(
                rs.getString("val_min"), rs.getString("val_max"),
                rs.getString("risk_min"), rs.getString("risk_max")));
        String ioType = rs.getString("io_type");
        if ("io".equals(module) && ioType != null) {
            v.put("direction", switch (ioType) {
                case "i" -> "入量";
                case "o" -> "出量";
                default -> ioType;
            });
        }
        // 内部字段：统计要按 io 方向选事实表。前端也用得上，故放在同一层
        if (ioType != null) {
            v.put("ioType", ioType);
        }
        return v;
    }

    /**
     * 单模块变量覆盖率统计。
     *
     * <p><b>按事实表分组一次性扫，不按变量逐条查：</b>
     * 见 {@link VariableCatalog#coverageSql} —— N 个变量逐条查是 N 次索引扫描，
     * 按 {@code item_id} 分组一次扫完。对 1,812 万行的 {@code fact_observation}
     * 这个差别是「秒级」与「分钟级」。
     *
     * <p><b>超时降级而不是让用户干等：</b>事实表规模随数据增长，
     * 今天 2 秒的查询，数据翻倍后可能 20 秒。
     * {@code setQueryTimeout} 到点后抛异常，这里转成
     * {@code degraded + note}，页面显示「统计超时」而不是一直转圈。
     */
    public Map<String, Object> stats(String module) {
        return stats(module, null, null);
    }

    public Map<String, Object> stats(String module, CohortFilter filter) {
        return stats(module, filter, null);
    }

    /**
     * 按队列口径统计变量覆盖率。
     *
     * <p><b>为什么必须带队列（本轮联动修复的核心一项）：</b>此前本方法
     * <b>根本不接收筛选条件</b>，分母恒为全库 6,623 个停留。于是
     * 「从课题进来点开变量页」看到的是全院覆盖率，却挂着课题的名字——
     * 用户以为在评估自己那 200 人的数据完整性，其实看的是全院。
     * 这个错误不会报错、不会显示 0，只会安静地给出一个与课题无关的数字，
     * 是这套系统里最难被发现的一类错。
     *
     * <p><b>空条件与不传等同</b>：{@link CohortFilter#empty()} 时
     * 生成的 SQL 与改动前<b>逐字相同</b>——不因为是新路径就多加一层
     * {@code AND 1=1}，那会让执行计划与历史记录对不上。
     *
     * @param filter 队列条件；null 或空条件 = 全库口径
     * @param batch  派生批次；null = 不钉批次（含派生指标的筛选条件会跨批取 MAX）
     */
    public Map<String, Object> stats(String module, CohortFilter filter, String batch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        m.put("module", module);

        if (!VariableCatalog.supported(module)) {
            m.put("unsupported", true);
            m.put("note", "模块「" + VariableCatalog.label(module)
                    + "」暂无对应的事实表，无法计算覆盖率。"
                    + "这类字典项本身不产事实数据（如描述项），不是数据缺失。");
            m.put("items", List.of());
            return m;
        }

        CohortFilter f = filter == null ? CohortFilter.empty() : filter;

        try (Connection c = registry.getResearch().getConnection()) {
            // 队列条件只编译一次：分母与每个批次的覆盖数必须来自同一段 WHERE，
            // 各自编译一遍是「分母 200 人、覆盖数却按 6,623 人算」的成因
            Scope scope = Scope.of(c, f, db, batch);
            m.put("scope", scope.label());
            m.put("filtered", !scope.global());

            // 分母：该模块对应的实体总数（停留数或住院数），按维表真实行数
            long baseCount = countBase(c, module, scope);

            List<Map<String, Object>> items = new ArrayList<>();
            // io 模块两个方向各一张表，各自统计后合并
            List<VariableCatalog.Grain> grains = grainsFor(module);
            Map<String, Map<String, Object>> byCode = new LinkedHashMap<>();
            List<String> warnings = new ArrayList<>();

            for (VariableCatalog.Grain g : grains) {
                Map<Long, ItemMeta> metas = itemsOf(c, module, g.ioType());
                CoverageResult res = coverageByItemId(
                        c, g, new ArrayList<>(metas.keySet()), warnings, scope);

                for (Map.Entry<Long, ItemMeta> e : metas.entrySet()) {
                    long id = e.getKey();
                    long[] cov = res.data().get(id);
                    Map<String, Object> row = new LinkedHashMap<>();
                    ItemMeta meta = e.getValue();
                    row.put("code", meta.code());
                    row.put("name", meta.name());
                    row.put("unit", meta.unit());

                    // 【关键区分：两种「0」含义完全不同】
                    //   ① SQL 成功执行、但结果里没有这个 item_id
                    //      → 该变量在事实表中确实一行都没有。covered=0 是事实。
                    //   ② 该 item_id 所在的批次执行失败 / 超时
                    //      → 我们根本不知道它有多少行。此时填 0 是在撒谎。
                    //
                    // 原实现一律 `cov == null ? 0`，把 ② 伪装成 ①：
                    // 用户看到「覆盖 0 / 6623，共 0 条记录」，
                    // 会以为这个指标全都没采，实际是统计没跑成。
                    // 这正是「不显示假值」要避免的情形。
                    if (cov == null && res.failedIds().contains(id)) {
                        row.put("notCounted", true);
                        // 不给 covered / factRows —— 前端据此显示「未统计」，
                        // 而不是渲染出一个看起来确定无疑的 0
                        row.put("covered", null);
                        row.put("factRows", null);
                        row.put("missingRate", null);
                    } else {
                        long covered = cov == null ? 0 : cov[0];
                        long rows = cov == null ? 0 : cov[1];
                        row.put("covered", covered);
                        row.put("factRows", rows);
                        row.put("missingRate", baseCount == 0 ? null
                                : round((1.0 - (double) covered / baseCount) * 100));
                    }
                    byCode.put(meta.code(), row);
                }
            }

            // 按 dim_item 的编码顺序输出，保证与列表接口的顺序一致
            for (ItemMeta meta : orderedItems(c, module)) {
                Map<String, Object> row = byCode.get(meta.code());
                if (row != null) {
                    items.add(row);
                }
            }

            m.put("items", items);
            m.put("baseCount", baseCount);
            m.put("baseLabel", baseLabel(module));
            if (baseCount == 0) {
                m.put("degraded", true);
                // 分母为 0 有两种原因，报文必须分开说：
                // 维表真的空（一个病人没有）与「队列条件筛出 0 人」。
                // 只说「维表为空」会让用户去查装载，而他其实只是条件太严
                m.put("note", scope.global()
                        ? "分母维表为空，无法计算覆盖率"
                        : "当前队列条件筛出 0 个" + baseLabel(module)
                        + "，覆盖率无从计算。请放宽条件，而不是去查数据装载——"
                        + "这条说明的对象是筛选，不是数据。");
            }
            if (!warnings.isEmpty()) {
                // 部分批次失败时仍返回已算出的项，但明确告知缺了哪一批。
                // 静默返回不完整的覆盖率，会让「某变量缺失 100%」被当真
                m.put("degraded", true);
                m.put("partialNote", String.join("；", warnings)
                        + "。这些批次的变量覆盖率为 0，是「未统计」而非「确实没数据」");
            }
        } catch (SQLException e) {
            boolean timeout = e.getMessage() != null
                    && (e.getMessage().toLowerCase().contains("timeout")
                    || e.getMessage().contains("超时"));
            log.warn("变量覆盖率统计失败: module={}", module, e);
            m.put("degraded", true);
            m.put("note", timeout
                    ? "统计超时（事实表数据量较大）。覆盖率需要扫描事实表，"
                    + "可稍后重试，或通过数据集导出后在本地计算。"
                    : "统计失败：" + e.getMessage());
            m.put("items", List.of());
        }
        return m;
    }

    /** 分母描述，让页面能说清「缺失率的分母是谁」 */
    private static String baseLabel(String module) {
        return "lab".equals(module) ? "住院人次" : "ICU 停留";
    }

    private long countBase(Connection c, String module, Scope scope) throws SQLException {
        List<VariableCatalog.Grain> gs = grainsFor(module);
        VariableCatalog.Grain g = gs.isEmpty() ? null : gs.get(0);
        String baseTable = g == null ? "dim_stay" : g.baseTable();
        String sql = "SELECT COUNT(*) FROM " + db + "." + baseTable + " WHERE del_flag = '0'"
                + scope.basePredicate(g);
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            scope.bind(ps);
            ps.setQueryTimeout(STATS_TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /** 该模块对应的事实表口径。io 有两条（入量/出量） */
    private static List<VariableCatalog.Grain> grainsFor(String module) {
        if ("io".equals(module)) {
            return List.of(VariableCatalog.grain("io", "i"), VariableCatalog.grain("io", "o"));
        }
        VariableCatalog.Grain g = VariableCatalog.grain(module, null);
        return g == null ? List.of() : List.of(g);
    }

    /**
     * 按 item_id 统计覆盖实体数与行数。
     *
     * <p>返回 {@code item_id -> [covered, total]}。
     *
     * <p><b>分批而不是一条整表 GROUP BY：</b>见
     * {@link VariableCatalog#coverageSql} 的说明 ——
     * {@code fact_observation} 1,812 万行且索引不含 {@code stay_id}，
     * 整表聚合是 1,812 万次回表。限定 {@code item_id IN (...)} 后
     * 走 {@code (item_id, item_time)} 索引的等值前缀，每次只扫本批 item 的行。
     *
     * <p><b>批大小为什么是 50：</b>IN 列表过长会让优化器放弃索引改走全表扫
     * （尤其 DM8）；太短则往返次数多。50 是「索引仍被选中」与
     * 「往返次数可接受」之间的折中：单模块最多约 750 项 → 15 批。
     *
     * <p>每批单独设超时：整批超时会让整个模块失败，
     * 而逐批超时只影响该批，其余批次的覆盖率仍能返回 ——
     * 部分结果加一条「部分批次超时」的说明，比整页失败有用。
     */
    private CoverageResult coverageByItemId(Connection c, VariableCatalog.Grain g,
                                            List<Long> itemIds, List<String> warnings,
                                            Scope scope)
            throws SQLException {
        Map<Long, long[]> map = new LinkedHashMap<>();
        // 失败批次里的 id 单独收集。返回调用方后用于区分
        // 「查了但没有」与「没查成」——两者的 0 含义完全不同
        Set<Long> failed = new LinkedHashSet<>();
        boolean mysql = QueryDialect.isMysql(c);

        String cohortPredicate = scope.coveragePredicate(g);

        for (int from = 0; from < itemIds.size(); from += COVERAGE_BATCH) {
            List<Long> batch = itemIds.subList(from,
                    Math.min(from + COVERAGE_BATCH, itemIds.size()));
            StringBuilder in = new StringBuilder();
            for (int i = 0; i < batch.size(); i++) {
                if (i > 0) {
                    in.append(',');
                }
                in.append(batch.get(i));
            }
            String sql = VariableCatalog.coverageSql(db, g, mysql, in.toString(), cohortPredicate);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                scope.bind(ps);
                ps.setQueryTimeout(STATS_TIMEOUT_SECONDS);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        map.put(rs.getLong("item_id"),
                                new long[]{rs.getLong("covered"), rs.getLong("total")});
                    }
                }
            } catch (SQLException e) {
                // 单批失败不影响其余批次：覆盖率是逐项独立的，
                // 一批超时不该让整页空白
                failed.addAll(batch);
                log.warn("覆盖率批次失败: table={}, itemIds={}..{}, 原因={}",
                        g.factTable(), batch.get(0), batch.get(batch.size() - 1), e.getMessage());
                warnings.add(g.factTable() + " 第 " + (from / COVERAGE_BATCH + 1)
                        + " 批统计失败（" + e.getMessage() + "）");
            }
        }
        return new CoverageResult(map, failed);
    }

    /**
     * 变量覆盖率的「口径」：队列条件编译一次，分母与各批次覆盖数共用。
     *
     * <p><b>为什么单独成对象、而不在每处各拼一遍 SQL：</b>分母与覆盖数必须来自
     * 同一段 {@code WHERE}。各拼一遍是本项目已经踩过的坑——
     * {@code CohortFilterSql} 的类注释记着「两处各写一遍是漏斗与总数悄悄不一致的
     * 唯一成因」。这里把它收成一个对象，调用方只能拿到谓词、拿不到另写的机会。
     *
     * <p><b>主键表达式为何按 {@code grainColumn} 分叉：</b>事实表的行粒度不同——
     * 观测/血气/出入量/用药挂在 {@code stay_id}（ICU 停留），
     * 检验挂在 {@code encounter_id}（一次住院），而一次住院可含多次 ICU 停留。
     * 队列条件是在<b>停留</b>上表达的，故：
     * <ul>
     *   <li>停留粒度：直接把命中的 {@code s.id} 拿来比对；</li>
     *   <li>住院粒度：把命中的停留折算成其 {@code s.encounter_id}——
     *       一个住院只要有<b>任一</b>停留落在队列里，该住院就属于这个队列。
     *       这不是折中，而是与「分母按住院数」这个既定口径自洽的唯一选法。</li>
     * </ul>
     *
     * <p><b>只用 {@code LEFT JOIN} 连患者维表</b>，与 {@code Table1Service}
     * 的 {@code cohortFromLite()} 一致：用 {@code INNER JOIN} 会让
     * 患者维表缺行的那部分停留被静默剔出分母，而它们在队列页是算在内的。
     */
    public static final class Scope {
        private final String db;
        private final CohortFilter filter;
        private final CohortFilterSql.Compiled compiled;
        private final boolean global;

        private Scope(String db, CohortFilter filter, CohortFilterSql.Compiled compiled,
                      boolean global) {
            this.db = db;
            this.filter = filter;
            this.compiled = compiled;
            this.global = global;
        }

        static Scope of(Connection c, CohortFilter f, String db) {
            return of(c, f, db, null);
        }

        /**
         * @param batch 派生批次。为 null 时由内容自行解析——但那会让含 SOFA /
         *              APACHE II / KDIGO 区间的条件<b>跨批次取 MAX</b>
         *              （见 {@code CohortFilterSql.scoreSub}），
         *              于是本页的分母与队列页的人数可能不是同一批人。
         *              按课题快照取数时应由调用方传入该课题记录的批次。
         */
        public static Scope of(Connection c, CohortFilter f, String db, String batch) {
            if (f == null || f.isEmpty()) {
                return new Scope(db, CohortFilter.empty(),
                        new CohortFilterSql.Compiled("", List.of()), true);
            }
            // 批次缺省时传 null：由 CohortFilterSql 按「不钉批次」编译。
            // 注意这与「由服务侧解析当前批次」不是同一个意思——
            // 后者是 DerivedSnapshot.resolve 的职责，由调用方决定要不要做
            boolean mysql = QueryDialect.isMysql(c);
            return new Scope(db, f, CohortFilterSql.compile(f, db, mysql, batch), false);
        }

        public boolean global() {
            return global;
        }

        /**
         * 页面上的口径说明。空条件时写明「全库」，不留空白让人猜。
         *
         * <p>直接取 {@link CohortFilter#describe()}，不在这里另写一套中文译法：
         * 队列页、图表页、出包页都在用那一份措辞，各写一套的后果是
         * 「同一个条件在三个页面叫三个名字」，用户会以为是三件事。
         */
        public String label() {
            return global ? "全库（未按队列筛选）"
                    : String.join("；", filter.describe());
        }

        /** 事实表侧的队列谓词：{@code " AND stay_id IN (…)"}；全库口径返回空串 */
        public String coveragePredicate(VariableCatalog.Grain g) {
            if (global) {
                return "";
            }
            return " AND " + g.grainColumn() + " IN (" + keysSub(keyExpr(g.grainColumn())) + ")";
        }

        /**
         * 分母侧（维表）的队列谓词。维表主键两张表都叫 {@code id}，
         * 故这里的列名固定，只有子查询选出的键随粒度变化。
         */
        public String basePredicate(VariableCatalog.Grain g) {
            if (global || g == null) {
                return "";
            }
            return " AND id IN (" + keysSub(keyExpr(g.grainColumn())) + ")";
        }

        /** 绑定队列条件参数。全库口径无参数，调用它也不会出错 */
        public void bind(PreparedStatement ps) throws SQLException {
            List<Object> params = compiled.params();
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
        }

        private static String keyExpr(String grainColumn) {
            return "encounter_id".equals(grainColumn) ? "s.encounter_id" : "s.id";
        }

        private String keysSub(String keyExpr) {
            return "SELECT " + keyExpr + " FROM " + db + ".dim_stay s"
                    + " LEFT JOIN " + db + ".dim_patient p ON p.id = s.patient_id"
                    // 软删的停留不算：队列页的人数是这么数的，
                    // 这里漏掉就会「分母比队列页多几个」
                    + " WHERE s.del_flag = '0'"
                    + (compiled.hasWhere() ? " AND (" + compiled.whereClause() + ")" : "");
        }
    }

    /**
     * 覆盖率查询的结果。
     *
     * @param data      成功统计到的 {@code item_id -> [covered, total]}
     * @param failedIds 因批次异常而<b>没有统计到</b>的 item_id。
     *                  <p>必须与「查了但没数据」分开：前者是未知，后者是 0。
     *                  混在一起会让一个失败的批次看起来像「这批指标全都没采」。
     */
    private record CoverageResult(Map<Long, long[]> data, Set<Long> failedIds) {
    }

    private record ItemMeta(String code, String name, String unit) {
    }

    /** 该模块（及 io 方向）的变量元数据：id → 编码/名称/单位 */
    private Map<Long, ItemMeta> itemsOf(Connection c, String module, String ioType)
            throws SQLException {
        Map<Long, ItemMeta> map = new LinkedHashMap<>();
        String sql = "SELECT id, item_code, item_name, item_unit FROM " + db + ".dim_item"
                + " WHERE del_flag = '0' AND source_module = ?"
                + (ioType == null ? "" : " AND io_type = ?");
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, module);
            if (ioType != null) {
                ps.setString(2, ioType);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    map.put(rs.getLong("id"), new ItemMeta(
                            rs.getString("item_code"),
                            rs.getString("item_name"),
                            rs.getString("item_unit")));
                }
            }
        }
        return map;
    }

    /** 按编码排序的变量清单，用于结果稳定排序 */
    private List<ItemMeta> orderedItems(Connection c, String module) throws SQLException {
        List<ItemMeta> list = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT item_code, item_name, item_unit FROM " + db + ".dim_item"
                        + " WHERE del_flag = '0' AND source_module = ? ORDER BY item_code")) {
            ps.setString(1, module);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(new ItemMeta(rs.getString(1), rs.getString(2), rs.getString(3)));
                }
            }
        }
        return list;
    }

    /** 单变量深度统计：数值范围与空值行数。用户点开某个变量才查 */
    public Map<String, Object> detail(String module, String code) {
        return detail(module, code, null, null);
    }

    public Map<String, Object> detail(String module, String code, CohortFilter filter) {
        return detail(module, code, filter, null);
    }

    /**
     * 单变量深度统计，按队列口径。
     *
     * @param filter 队列条件；null 或空条件 = 全库口径（SQL 与改动前逐字相同）
     */
    public Map<String, Object> detail(String module, String code, CohortFilter filter,
                                      String batch) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("placeholder", false);
        m.put("module", module);
        m.put("code", code);

        // 先查字典拿 item_id 与 io_type：io 的方向决定该查哪张事实表，
        // 而 (source_module, item_code) 有唯一约束，所以这里拿到的是唯一一行
        long itemId;
        String ioType;
        try (Connection c = registry.getResearch().getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "SELECT id, io_type FROM " + db + ".dim_item WHERE del_flag = '0'"
                             + " AND source_module = ? AND item_code = ?")) {
            ps.setString(1, module);
            ps.setString(2, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    m.put("unsupported", true);
                    m.put("note", "字典中未找到该变量：" + code);
                    return m;
                }
                itemId = rs.getLong(1);
                ioType = rs.getString(2);
            }
        } catch (SQLException e) {
            m.put("degraded", true);
            m.put("note", "查询字典失败：" + e.getMessage());
            return m;
        }

        VariableCatalog.Grain g = VariableCatalog.grain(module, ioType);
        if (g == null) {
            m.put("unsupported", true);
            m.put("note", "该变量暂无对应事实表，无法统计数值范围");
            return m;
        }

        // 直接用已知的 item_id，不再套一层子查询：
        // 子查询会让优化器少一个常量条件，在千万行表上等价于放弃索引
        try (Connection c = registry.getResearch().getConnection()) {
            Scope scope = Scope.of(c, filter == null ? CohortFilter.empty() : filter, db, batch);
            m.put("scope", scope.label());
            m.put("filtered", !scope.global());

            String sql = VariableCatalog.valueStatsSql(db, g, itemId,
                    scope.coveragePredicate(g));
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                scope.bind(ps);
                ps.setQueryTimeout(STATS_TIMEOUT_SECONDS);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long covered = rs.getLong("covered");
                        long total = rs.getLong("total");
                        long nullRows = rs.getLong("nullRows");
                        m.put("covered", covered);
                        m.put("factRows", total);
                        m.put("nullRows", nullRows);
                        m.put("valueMin", rs.getString("vmin"));
                        m.put("valueMax", rs.getString("vmax"));
                        // 行级空值率与实体级覆盖率是两个不同的问题：
                        // 前者反映「录进来的值有多少是空的」，后者反映「多少病例有这个变量」
                        m.put("nullRowRate", total == 0 ? null
                                : round((double) nullRows / total * 100));
                        if (total == 0) {
                            // 「全院都没有」与「你这一队里没有」是两件事，
                            // 后者往往只说明条件太严，报文不能混着说
                            m.put("note", scope.global()
                                    ? "该变量在事实表中没有任何记录"
                                    : "当前队列条件下该变量没有任何记录"
                                    + "（全库可能有数据，请对照覆盖率判断是否条件过严）");
                        }
                    }
                }
            }
        } catch (SQLException e) {
            m.put("degraded", true);
            m.put("note", "统计失败：" + e.getMessage());
        }
        return m;
    }

    /** 保留一位小数。页面上 33.3% 比 33.33333333% 好读，也避免误导精度 */
    private static double round(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
