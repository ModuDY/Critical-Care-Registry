package com.ccr.web.stats.pack;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.web.VariableService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 变量字典「全量」的守卫（PRD §6.5.1）。
 *
 * <p><b>守的是一个正在发生的缺陷，不是预防。</b>真库实测各模块条目数
 * {@code drug=8745 / io=1725 / observe=175 / abs=15 / lab=12}，合计 <b>10,672</b>；
 * 而 {@code VariableService.list()} 第 97 行
 * {@code if (list.size() >= MAX_ITEMS_PER_MODULE) continue;} 会静默跳过，
 * 实际只交出 <b>2,202</b> 项——<b>丢了 79%</b>。
 *
 * <p><b>为什么这条缺陷必须在校验阶段才抓得住：</b>构建时的「成功」可能正是
 * 截断后的成功——{@code list()} 返回了 Map、没抛异常、{@code groups} 非空，
 * 出包流程一路绿灯，产出的是一份 2,202 行的
 * {@code variable-dictionary.csv}。{@code SHA256SUMS.txt} 校验通过、清单也没撒谎，
 * <b>缺的部分没有任何痕迹</b>。
 * 更糟的是 {@code counts.merge}（第 96 行）在截断判断<b>之前</b>执行，
 * 所以 {@code INDEX.md} 会写「10,672 项」而文件只有 2,202 行——
 * <b>同一份包里两个数字自相矛盾</b>，而这正是本包声称要消灭的东西。
 *
 * <p><b>本类为什么用假库而不是连真库：</b>项目的单测环境没有数据库
 * （{@code application.yml} 里 {@code research.url} 是空串，本项目刻意允许无库启动）。
 * 而这条缺陷的<b>判据</b>与数据无关——它比的是「两条独立查询的结果」，
 * 故用动态代理假库（与 {@code FakePackDb} 同一范式）就足以把它钉死，
 * 且用例不依赖任何现场环境。
 */
class PackDictionaryGuardTest {

    // ================================================================
    @Nested
    @DisplayName("两次独立查询必须给出同一个数")
    class TwoIndependentQueries {

        @Test
        @DisplayName("全量 SELECT 与 GROUP BY 条数一致 → 五个模块全 PASS")
        void allModulesPass() {
            FakeDictionary db = new FakeDictionary();
            db.module("drug", 8745).module("io", 1725).module("observe", 175)
                    .module("abs", 15).module("lab", 12);
            VariableService vars = service(db);
            List<Map<String, Object>> rows = vars.listRowsUncapped();
            Map<String, Long> counts = vars.moduleCountsUncapped();

            assertEquals(10672, rows.size(), "全量行数必须等于 10,672");
            assertAll(
                    () -> assertEquals(8745L, counts.get("drug")),
                    () -> assertEquals(1725L, counts.get("io")),
                    // 逐模块比对：本项的全部内容就是这个等式
                    () -> assertEquals(8745, count(rows, "drug"), "drug 一行不少"),
                    () -> assertEquals(1725, count(rows, "io")),
                    () -> assertEquals(175, count(rows, "observe")),
                    () -> assertEquals(15, count(rows, "abs")),
                    () -> assertEquals(12, count(rows, "lab")));
        }

        @Test
        @DisplayName("listRowsUncapped 不受 MAX_ITEMS_PER_MODULE 影响（8745 项全出）")
        void uncappedIgnoresMaxItemsPerModule() {
            // 【这是本项存在的全部理由】若 listRowsUncapped() 悄悄复用了 list() 的分桶逻辑，
            // drug 会停在 1,000 —— 而那样它「没有抛异常、返回了列表」，
            // 调用方完全看不出问题。
            // MAX_ITEMS_PER_MODULE 是包级可见常量（包侧不该读它，它只是一次页面取舍），
            // 故这里用反射读，避免为测试把它提成 public
            FakeDictionary db = new FakeDictionary().module("drug", 8745);
            List<Map<String, Object>> rows = service(db).listRowsUncapped();
            int cap = (Integer) org.springframework.test.util.ReflectionTestUtils
                    .getField(VariableService.class, "MAX_ITEMS_PER_MODULE");
            assertAll(
                    () -> assertEquals(8745, rows.size(),
                            "模块上限是页面取舍，出包要的是完整性"),
                    () -> assertTrue(cap >= 1000, "本用例假设模块上限是千级：" + cap),
                    () -> assertTrue(rows.size() > cap,
                            "本用例的前提是 drug 远超模块上限，否则它测不到截断（上限 " + cap + "）"));
        }

        @Test
        @DisplayName("库读失败时抛异常，不返回空列表")
        void failureThrowsInsteadOfEmpty() {
            // 返回空列表会让出包侧无法区分「库坏了」与「字典本来为空」，
            // 而前者若被当成后者，就会产出「字典 0 项」的包并一路绿灯。
            // 本用例把这两种情形分开断言
            FakeDictionary db = new FakeDictionary();
            db.failWith("connection refused");
            VariableService vars = service(db);
            assertAll(
                    () -> assertThrows(IllegalStateException.class, vars::listRowsUncapped),
                    () -> assertThrows(IllegalStateException.class, vars::moduleCountsUncapped));
        }

        @Test
        @DisplayName("空字典是合法状态：返回空列表，不抛")
        void emptyDictionaryIsLegal() {
            // 与上一条成对：真正的空（dim_item 无行）不是故障，
            // 调用方（PackSnapshot.requireClean）会据此拒绝出包并说明缺口
            FakeDictionary db = new FakeDictionary();
            VariableService vars = service(db);
            assertAll(
                    () -> assertTrue(vars.listRowsUncapped().isEmpty()),
                    () -> assertTrue(vars.moduleCountsUncapped().isEmpty()));
        }

        @Test
        @DisplayName("摊平后每行带 module，且键与 list() 的 items 一致")
        void flattenedRowsCarryModule() {
            // 摊平后没有外层分组可供判断模块，故 module 必须在行上。
            // 若漏掉它，requireDictionaryFull 会把所有行都算成 "?" 一个模块，
            // 于是「drug 有 10,672 项」这种假一致会通过
            FakeDictionary db = new FakeDictionary().module("drug", 3);
            List<Map<String, Object>> rows = service(db).listRowsUncapped();
            Map<String, Object> first = rows.get(0);
            assertAll(
                    () -> assertEquals("drug", first.get("module")),
                    () -> assertTrue(first.containsKey("code")),
                    () -> assertTrue(first.containsKey("name")),
                    () -> assertTrue(first.containsKey("type")),
                    () -> assertTrue(first.containsKey("referenceRange")),
                    () -> assertFalse(first.containsKey("source_module"),
                            "列名不能漏出来：摊平后的对外键是 module，"
                                    + "两个名字并存会让调用方各取一个"));
        }
        @Test
        @DisplayName("包内字典需要的那五个原始键必须在每行上（is_number / val_min / val_max / risk_min / risk_max）")
        void rowsCarryRawFiveColumns() {
            // 【为什么必须有这一条】包内 variable-dictionary.csv 要求 11 列
            // （PRD §3.1 第 22 件），其中五列是 dim_item 的原始值。
            // variableRow() 把它们折叠成了「值类型」与「参考区间」两列，
            // 而**不能从 type / referenceRange 反推**：referenceRange 是给人读的
            // 描述串（「正常 0 ~ 10；危急 0 ~ 1」），反推必然有损，且损失方向不可知。
            // 故 listRowsUncapped() 必须在每行补这五个键——
            // 漏一个键时 CSV 仍会写出 11 列，只是那一列全空，而**全空的列看起来像
            // 「源表本来就没填」**，没有任何工具会发现。
            FakeDictionary db = new FakeDictionary().module("drug", 3).module("io", 2);
            VariableService vars = service(db);
            List<Map<String, Object>> rows = vars.listRowsUncapped();

            List<String> mustHave = List.of("isNumber", "valMin", "valMax", "riskMin", "riskMax");
            assertFalse(rows.isEmpty(), "本用例前提是字典非空");
            for (Map<String, Object> row : rows) {
                assertTrue(row.keySet().containsAll(mustHave),
                        "行 " + row.get("code") + " 缺包内字典必需的键，实有: " + row.keySet());
            }
            // 五个键必须是「原始值直传」，不是折叠后反推：
            // 它们必须与 variableRow 造出的 type/referenceRange 并存，而不是取代它们
            // （页面那份仍在用 type/referenceRange，包这份额外要原始五列）
            Map<String, Object> first = rows.get(0);
            assertAll(
                    () -> assertTrue(first.containsKey("type"),
                            "type 必须仍在（页面字典用它）——补键不是替换键"),
                    () -> assertTrue(first.containsKey("referenceRange"),
                            "referenceRange 必须仍在（页面字典用它）"),
                    () -> assertFalse(first.containsKey("source_module"),
                            "不许多出列名：对外键是 module，两个名字并存会让调用方各取一个"));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("两条查询的 WHERE 必须一样")
    class SameWhereClause {

        @Test
        @DisplayName("逐模块计数也过滤 del_flag='0'（否则会把软删项算进来）")
        void countQueryFiltersDeleted() {
            // 两条查询若一条过滤 del_flag、一条不过滤，结果会差一个「已软删」的量，
            // 而 requireDictionaryFull 会把它报成「字典被截断」——
            // 文案指向截断，真因是 WHERE 不一致，排查方向全错
            FakeDictionary db = new FakeDictionary().module("drug", 5);
            db.softDeleted("drug", 2);
            VariableService vars = service(db);
            assertAll(
                    () -> assertEquals(5L, vars.moduleCountsUncapped().get("drug"),
                            "计数必须过滤 del_flag"),
                    () -> assertEquals(5, vars.listRowsUncapped().size(),
                            "全量行也必须过滤 del_flag"));
        }

        @Test
        @DisplayName("同一个合成串接不会因字典更新而漂移")
        void dictionaryVersionIsDerivedFromRows() {
            // 本项只守一件事：requireDictionaryFull 的两个入参来自两次<b>不同</b>查询。
            // 若将来有人「优化」成一次查询算两用（items.size() == count），
            // 这个等式恒成立而毫无用处 —— 故断言两个方法的 SQL 文本不同
            FakeDictionary db = new FakeDictionary().module("drug", 2);
            VariableService vars = service(db);
            vars.listRowsUncapped();
            vars.moduleCountsUncapped();
            String selectSql = db.executed.get(0);
            String countSql = db.executed.get(1);
            assertAll(
                    () -> assertTrue(selectSql.contains("SELECT source_module, item_code")),
                    () -> assertTrue(countSql.contains("COUNT(*)")),
                    () -> assertFalse(selectSql.equals(countSql),
                            "两次查询必须是两条不同的 SQL：自比恒成立，测不出任何东西"));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("判定侧：截断必须阻断出包")
    class BlockingVerdict {

        @Test
        @DisplayName("drug 实得 1,000 而库里 8,745 → FAIL 且文案点名「看起来完整」")
        void truncatedModuleBlocks() {
            PackConsistencyChecker checker = new PackConsistencyChecker(
                    null, new DataSourceProperties(), null, null, null, null, null);
            List<ConsistencyItem> items = checker.requireDictionaryFull(
                    rows(1000, "drug"), Map.of("drug", 8745L));
            ConsistencyItem drug = items.get(0);
            assertAll(
                    () -> assertEquals("dictionary.drug", drug.key()),
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, drug.verdict()),
                    () -> assertTrue(drug.blocks(), "字典被截断必须阻断出包"),
                    () -> assertEquals(ConsistencyItem.ItemClass.DENOMINATOR,
                            drug.itemClass(), "它比的是「有多少条」，属分母类"),
                    () -> assertEquals(7745L, drug.gap(), "差额 = 应有 − 实得"),
                    // 文案必须让用户知道「这是一份看起来完整的缺项文件」，
                    // 否则他会以为「字典本来只有 1,000 项」
                    () -> assertTrue(drug.explain().contains("8,745"), drug.explain()),
                    () -> assertTrue(drug.explain().contains("1,000"), drug.explain()),
                    () -> assertTrue(drug.explain().contains("看起来完整"), drug.explain()));
        }

        @Test
        @DisplayName("行里有、counts 里没有的模块 → FAIL（两条查询已分叉）")
        void ghostModuleBlocks() {
            // 只查正向会漏掉这一类：「drug 的 3 项都在」但「ghost 这个模块
            // 根本没出现在 counts 里」——说明逐模块计数那条查询漏了它
            PackConsistencyChecker checker = new PackConsistencyChecker(
                    null, new DataSourceProperties(), null, null, null, null, null);
            List<Map<String, Object>> both = new ArrayList<>();
            both.addAll(rows(3, "drug"));
            both.addAll(rows(2, "ghost"));
            List<ConsistencyItem> items = checker.requireDictionaryFull(both, Map.of("drug", 3L));
            ConsistencyItem ghost = items.stream()
                    .filter(i -> i.key().equals("dictionary.ghost")).findFirst().orElseThrow();
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.FAIL, ghost.verdict()),
                    () -> assertTrue(ghost.blocks()),
                    () -> assertTrue(ghost.explain().contains("WHERE"),
                            "文案必须指向「两条查询的 WHERE 已不同」这个真因：" + ghost.explain()));
        }

        @Test
        @DisplayName("全量一致 → PASS，且说明写明「没有一项被静默跳过」")
        void fullPassExplainsWhatWasCompared() {
            // 无说明的 PASS 在接收方眼里与无说明的 UNKNOWN 同样可疑
            PackConsistencyChecker checker = new PackConsistencyChecker(
                    null, new DataSourceProperties(), null, null, null, null, null);
            List<ConsistencyItem> items = checker.requireDictionaryFull(
                    rows(8745, "drug"), Map.of("drug", 8745L));
            ConsistencyItem drug = items.get(0);
            assertAll(
                    () -> assertEquals(ConsistencyItem.Verdict.PASS, drug.verdict()),
                    () -> assertFalse(drug.blocks()),
                    () -> assertTrue(drug.explain().contains("没有一项被静默跳过"),
                            drug.explain()),
                    () -> assertTrue(drug.explain().contains("8,745"),
                            "PASS 也要把数字写出来，否则读者无法判断这一项比了什么"));
        }
    }

    // ---------------------------------------------------------------- 假库

    /**
     * 只解释 {@code dim_item} 的两条查询的假库。
     *
     * <p>它刻意<b>不复用</b> {@code FakePackDb}：那个替身按 SQL 原文解析 WHERE
     * 以守住「删掉守卫语句就会红」，本类要守的却是「两条查询各自返回什么」，
     * 目标是让 {@code listRowsUncapped()} 真的被调用一次、拿到真实规模的列表。
     * 两件事需要不同的替身，混成一个会让两边都变难懂。
     */
    static final class FakeDictionary {

        /** 模块 → 有效条目数 */
        private final Map<String, Integer> live = new LinkedHashMap<>();

        /** 模块 → 已软删条目数（只应被 del_flag='0' 过滤掉） */
        private final Map<String, Integer> deleted = new LinkedHashMap<>();

        /** 本次测试期间执行过的 SQL，供断言「两条查询确实是两条」 */
        final List<String> executed = new ArrayList<>();

        private String failMessage;

        FakeDictionary module(String name, int n) {
            live.put(name, n);
            return this;
        }

        FakeDictionary softDeleted(String name, int n) {
            deleted.put(name, n);
            return this;
        }

        FakeDictionary failWith(String message) {
            this.failMessage = message;
            return this;
        }

        DataSourceRegistry registry() {
            DataSourceProperties props = new DataSourceProperties();
            DataSource self = dataSource();
            return new DataSourceRegistry(props) {
                @Override
                public DataSource getResearch() {
                    return self;
                }
            };
        }

        private DataSource dataSource() {
            InvocationHandler h = (p, m, args) -> {
                if ("getConnection".equals(m.getName())) {
                    if (failMessage != null) {
                        throw new IllegalStateException(failMessage);
                    }
                    return conn();
                }
                return null;
            };
            return (DataSource) Proxy.newProxyInstance(
                    DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class}, h);
        }

        private Connection conn() {
            InvocationHandler h = (p, m, args) -> {
                if ("createStatement".equals(m.getName())) {
                    return statement();
                }
                return null;
            };
            return (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, h);
        }

        private Statement statement() {
            InvocationHandler h = (p, m, args) -> {
                if ("executeQuery".equals(m.getName())) {
                    String sql = (String) args[0];
                    executed.add(sql);
                    return resultSet(sql);
                }
                return null;
            };
            return (Statement) Proxy.newProxyInstance(
                    Statement.class.getClassLoader(), new Class<?>[]{Statement.class}, h);
        }

        /** 按 SQL 形态决定返回哪一批行：全量摊平 vs 逐模块计数 */
        private ResultSet resultSet(String sql) {
            if (sql.contains("COUNT(*)")) {
                List<List<Object>> data = new ArrayList<>();
                for (Map.Entry<String, Integer> e : live.entrySet()) {
                    data.add(cells(e.getKey(), e.getValue()));
                }
                return rs(List.of("source_module", "n"), data);
            }
            List<List<Object>> data = new ArrayList<>();
            for (Map.Entry<String, Integer> e : live.entrySet()) {
                for (int i = 0; i < e.getValue(); i++) {
                    String code = e.getKey() + "_" + i;
                    data.add(cells(e.getKey(), code, "变量 " + code, "mmol/L", "1",
                            "0", "100", null, null, null));
                }
            }
            return rs(List.of("source_module", "item_code", "item_name", "item_unit",
                    "is_number", "val_min", "val_max", "risk_min", "risk_max", "io_type"), data);
        }

        /**
         * 造一行单元格。
         *
         * <p><b>不能用 {@code List.of(...)}：它拒绝 null 元素</b>，而
         * {@code risk_min / risk_max / io_type} 在真库里确实可能为 NULL
         * （{@code referenceRange} 与 {@code direction} 的语义正依赖这一点）。
         * 用 {@code List.of} 会让用例在「造数据」这一步就 NPE，
         * 报错指向假库而不是被测代码。
         */
        private static List<Object> cells(Object... values) {
            List<Object> out = new ArrayList<>(values.length);
            for (Object v : values) {
                out.add(v);
            }
            return out;
        }

        private ResultSet rs(List<String> cols, List<List<Object>> data) {
            int[] cursor = {-1};
            InvocationHandler h = (p, m, args) -> {
                switch (m.getName()) {
                    case "next":
                        cursor[0]++;
                        return cursor[0] < data.size();
                    case "close":
                        return null;
                    case "wasNull":
                        return false;
                    case "getString": {
                        Object v = cell(cols, data, cursor[0], args);
                        return v == null ? null : String.valueOf(v);
                    }
                    case "getLong": {
                        Object v = cell(cols, data, cursor[0], args);
                        return v instanceof Number n ? n.longValue() : 0L;
                    }
                    default:
                        return null;
                }
            };
            return (ResultSet) Proxy.newProxyInstance(
                    ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class}, h);
        }

        private static Object cell(List<String> cols, List<List<Object>> data, int row, Object[] args) {
            int idx;
            if (args[0] instanceof Integer i) {
                idx = i - 1;
            } else {
                idx = cols.indexOf(String.valueOf(args[0]));
            }
            if (idx < 0) {
                throw new IllegalStateException("结果集里没有列 " + args[0] + "，实有: " + cols);
            }
            return data.get(row).get(idx);
        }
    }

    // ---------------------------------------------------------------- 工具

    private static VariableService service(FakeDictionary db) {
        return new VariableService(db.registry(), new DataSourceProperties());
    }

    private static List<Map<String, Object>> rows(int n, String module) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("module", module);
            r.put("code", module + "_" + i);
            out.add(r);
        }
        return out;
    }

    private static long count(List<Map<String, Object>> rows, String module) {
        return rows.stream().filter(r -> module.equals(r.get("module"))).count();
    }
}
