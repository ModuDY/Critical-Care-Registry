package com.ccr.web.cohort;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DerivedSnapshot} 的语义守卫。
 *
 * <p><b>为什么这个类必须有自己的测试：</b>它是本轮「先钉批次、再聚合」的唯一入口。
 * 它错的方式不是抛异常，而是<b>安静地选错一批</b>——所有读取点都拿到一个合法批号，
 * 数字看起来完全正常，只是不对应任何一次真实装载。而下游 12 处读取点
 * （Table1 / Chart / DatasetBuilder / CohortFilterSql / 队列与质量页）
 * 全都无条件相信它返回的值，没有第二道校验。
 *
 * <p><b>三条判据，逐条对应用例：</b>
 * <ol>
 *   <li><b>交集，不是并集、也不是全局最新。</b>各表批次集合可能不同
 *       （实测某院三张表有 {@code full-20261101} 而 fluid 没有，fluid 另有一批
 *       {@code 20261106225000}）。取全局最新会选到某张表根本没有的批号，
 *       结果不是报错而是「那张表的列整列变 NULL」——把一个不一致问题
 *       换成一个更难发现的数据缺失问题。</li>
 *   <li><b>取「装载最晚」，不取字典序最大。</b>批号是字符串
 *       （{@code 20261109} / {@code fluid-dm-probe-20261108} / {@code full-20261101}），
 *       字典序把 {@code fluid-…} 排在 {@code 2026…} 之后纯属巧合，
 *       换个命名规则就反了。时间才是「新旧」的定义。</li>
 *   <li><b>解析不出就返回 null，绝不编造默认值。</b>null 会让下游不过滤
 *       （退回跨批口径），出包侧则把它记进 missing_evidence。
 *       返回一个"看起来合理"的批号会把这件事彻底藏起来。</li>
 * </ol>
 *
 * <p><b>替身方式：</b>JDBC 动态代理 + 由 SQL 文本里的表名决定返回哪张表的行集。
 * 与 {@code FakePackDb} 同一范式（同一项目不引第二种做法），也不为测试新增依赖。
 * 它只解释 {@code SELECT load_batch, MIN(create_time) FROM …} 这一种子集——
 * 这正是本类全部取数行为。
 */
class DerivedSnapshotTest {

    private static final String DB = "zing_ccr_db_prod";

    // ================================================================
    @Nested
    @DisplayName("filter：谓词只能内联一个已校验的批号")
    class Filter {

        @Test
        @DisplayName("null / 空白 ⇒ 空串，表示不钉批次")
        void blankMeansNoPin() {
            assertAll(
                    () -> assertEquals("", DerivedSnapshot.filter("d", null)),
                    () -> assertEquals("", DerivedSnapshot.filter("d", "")),
                    () -> assertEquals("", DerivedSnapshot.filter("d", "   ")));
        }

        @Test
        @DisplayName("正常批号 ⇒ 以 AND 开头，可直接接在既有 WHERE 之后")
        void pinnedAddsAndClause() {
            // 以 AND 开头而不是 WHERE：调用点的 WHERE 已经存在（del_flag='0'），
            // 若这里返回 WHERE 开头的片段，拼上去就是两个 WHERE，语法错误
            String f = DerivedSnapshot.filter("d", "20261109");
            assertEquals(" AND d.load_batch = '20261109'", f);
        }

        @Test
        @DisplayName("三级限定名（库.表.列）也能拼——子查询没有别名时用得上")
        void qualifiedNameWorks() {
            // Table1Service.cohortFromFull 的四段子查询就是这样传的：
            // 子查询里不能凭空加别名（会连带改 GROUP BY，守卫会红），
            // 故用 <db>.<table> 作限定名。<db>.<table>.load_batch 在 MySQL 与 DM8 都合法
            assertEquals(" AND zing_ccr_db_prod.derived_sofa.load_batch = '20261109'",
                    DerivedSnapshot.filter(DB + ".derived_sofa", "20261109"));
        }

        @Test
        @DisplayName("批号是拼进字面量的，故必须挡住注入与超长")
        void rejectsUnsafeBatch() {
            // 【这条是安全边界，不是洁癖】
            // 批号来自本库 load_batch 列，按理说"可信"。但一旦以"来自库所以安全"
            // 为由去掉校验，下一个把它接到用户输入或 URL 参数上的人就不会再想一遍。
            // 而串接点在 SQL 字面量里，错了就是注入面。
            assertAll(
                    () -> assertThrows(IllegalArgumentException.class,
                            () -> DerivedSnapshot.filter("d", "20261109' OR '1'='1")),
                    () -> assertThrows(IllegalArgumentException.class,
                            () -> DerivedSnapshot.filter("d", "2026 1109")),
                    () -> assertThrows(IllegalArgumentException.class,
                            () -> DerivedSnapshot.filter("d", "a".repeat(97))),
                    // 允许的字符集：字母数字与 . _ -
                    () -> assertTrue(DerivedSnapshot.filter("d", "fluid-dm-probe_20261108.v2")
                            .endsWith("'")));
        }
    }

    // ================================================================
    @Nested
    @DisplayName("resolve：四表交集里装载最晚的那一批")
    class Resolve {

        @Test
        @DisplayName("交集为空 ⇒ null，绝不退化成并集或全局最新")
        void disjointYieldsNull() {
            // 实测的 B 院形态：三张表在 full-20261101，fluid 在另一批，互不相交。
            // 此时若"取全局最新"，会选到 fluid 的那一批，然后 sofa/apache2/kdigo
            // 三列整列变 NULL —— Table 1 会显示「SOFA 全缺失」，
            // 读者会以为装载失败，而真正的原因是选了一个它们没有的批号
            FakeDb db = new FakeDb()
                    .batches("derived_sofa", "full-20261101", "2026-11-01 23:10:05")
                    .batches("derived_apache2", "full-20261101", "2026-11-01 23:10:05")
                    .batches("derived_kdigo", "full-20261101", "2026-11-01 23:10:05")
                    .batches("derived_fluid", "fluid-dm-probe-20261108", "2026-11-08 21:31:59");
            assertNull(DerivedSnapshot.resolve(db.connection(), DB));
        }

        @Test
        @DisplayName("取交集，而不是某一张表的最新批")
        void intersectionNotGlobalLatest() {
            // sofa / apache2 / kdigo 有 {A, C}，fluid 只有 {A}。
            // C 比 A 新，但它不是公共批次 —— 结果必须是 A
            FakeDb db = new FakeDb()
                    .batches("derived_sofa", "A", "2026-11-01 10:00:00",
                            "C", "2026-11-09 10:00:00")
                    .batches("derived_apache2", "A", "2026-11-01 10:05:00",
                            "C", "2026-11-09 10:05:00")
                    .batches("derived_kdigo", "A", "2026-11-01 10:07:00",
                            "C", "2026-11-09 10:07:00")
                    .batches("derived_fluid", "A", "2026-11-01 10:09:00");
            assertEquals("A", DerivedSnapshot.resolve(db.connection(), DB));
        }

        @Test
        @DisplayName("多批公共时取装载最晚的那批，且按时间而非字典序")
        void latestByLoadTimeNotLexicographic() {
            // 【这一条守的是命名规则的偶然性】
            // 批号是自由字符串：实测并存 20261108 / 20261109 / full-20261101 /
            // 20261106225000 / fluid-dm-probe-20261108。字典序把 "fluid-…"
            // 排在 "2026…" 之后纯属巧合（f > 2），换成 "z-full-…" 就反了。
            // 这里故意让字典序与时间序相反：字典序最大的是 "z-late-name"，
            // 但真正最晚装载的是 "a-early-name"。
            FakeDb db = new FakeDb()
                    .batches("derived_sofa", "z-late-name", "2026-11-08 10:00:00",
                            "a-early-name", "2026-11-09 10:00:00")
                    .batches("derived_apache2", "z-late-name", "2026-11-08 10:01:00",
                            "a-early-name", "2026-11-09 10:01:00")
                    .batches("derived_kdigo", "z-late-name", "2026-11-08 10:02:00",
                            "a-early-name", "2026-11-09 10:02:00")
                    .batches("derived_fluid", "z-late-name", "2026-11-08 10:03:00",
                            "a-early-name", "2026-11-09 10:03:00");
            assertEquals("a-early-name", DerivedSnapshot.resolve(db.connection(), DB));
        }

        @Test
        @DisplayName("某张表一行都没有 ⇒ null（不是「跳过这张表」）")
        void emptyTableYieldsNull() {
            // 未装载或全被软删。此时若"跳过它继续算"，会得到一个只覆盖三张表的
            // 所谓公共批次，而读取侧照样往四张表上贴这个谓词 ——
            // 空表那张的列全 NULL，且没有任何一位说明为什么
            FakeDb db = new FakeDb()
                    .batches("derived_sofa", "A", "2026-11-01 10:00:00")
                    .batches("derived_apache2", "A", "2026-11-01 10:00:00")
                    .batches("derived_kdigo", "A", "2026-11-01 10:00:00")
                    .batches("derived_fluid");
            assertNull(DerivedSnapshot.resolve(db.connection(), DB));
        }

        @Test
        @DisplayName("读表失败 ⇒ null，不把「读不到」当成「没有」")
        void readFailureYieldsNull() {
            FakeDb db = new FakeDb()
                    .batches("derived_sofa", "A", "2026-11-01 10:00:00")
                    .batches("derived_apache2", "A", "2026-11-01 10:00:00")
                    .batches("derived_kdigo", "A", "2026-11-01 10:00:00")
                    .batches("derived_fluid", "A", "2026-11-01 10:00:00");
            db.failOn("derived_kdigo");
            assertNull(DerivedSnapshot.resolve(db.connection(), DB),
                    "读库失败必须返回 null：把失败当成「没有这一批」会让"
                            + "下游退回跨批 MAX，而现场看不到任何异常");
        }

        @Test
        @DisplayName("participates 的表清单必须包含 fluid —— 它不在 MetricRegistry 里")
        void includesFluid() {
            // 取证清单与解析清单共用同一份映射（DerivedSnapshot.keyToTable）。
            // fluid 承载 Table 1 的累积平衡列，不是可筛选指标，故不在
            // MetricRegistry 里；漏掉它，「各表是否同批」就少看一张表，
            // 而实测的分叉恰恰发生在「三张 registry 表 vs fluid」之间
            Map<String, String> m = DerivedSnapshot.keyToTable();
            assertAll(
                    () -> assertTrue(m.containsKey("fluid"), "必须包含 fluid"),
                    () -> assertEquals("derived_fluid", m.get("fluid")),
                    () -> assertEquals(MetricRegistry.all().size() + 1, m.size(),
                            "应当是注册表全部指标 + fluid 一项，不多不少"));
        }
    }

    // ================================================================
    /**
     * 只解释一种查询的 JDBC 替身：{@code SELECT load_batch, MIN(create_time) FROM <db>.<table>}。
     *
     * <p>行集由「SQL 里出现的表名」决定，不由方法名决定——这样被测代码若把表名
     * 写错、或漏掉某张表，行为就会真的变，而不会被替身悄悄补上。
     */
    private static final class FakeDb {

        private static final Pattern FROM = Pattern.compile("FROM\\s+(\\w+)\\.(\\w+)");

        /** 表名 → (批号 → MIN(create_time))。用 LinkedHashMap 保序，便于断言失败时看行集 */
        private final Map<String, Map<String, Timestamp>> tables = new LinkedHashMap<>();

        private String failTable;

        FakeDb batches(String table, String... batchThenTime) {
            Map<String, Timestamp> m = new LinkedHashMap<>();
            for (int i = 0; i + 1 < batchThenTime.length; i += 2) {
                m.put(batchThenTime[i], Timestamp.valueOf(batchThenTime[i + 1]));
            }
            tables.put(table, m);
            return this;
        }

        void failOn(String table) {
            this.failTable = table;
        }

        Connection connection() {
            return proxy(Connection.class, (p, method, args) -> {
                if ("prepareStatement".equals(method.getName())) {
                    return statement((String) args[0]);
                }
                return defaultValue(method.getReturnType());
            });
        }

        private PreparedStatement statement(String sql) throws SQLException {
            Matcher m = FROM.matcher(sql);
            if (!m.find()) {
                throw new SQLException("替身只认识 FROM <库>.<表> 形态的语句：" + sql);
            }
            String table = m.group(2);
            if (table.equals(failTable)) {
                throw new SQLException("模拟读表失败：" + table);
            }
            Map<String, Timestamp> rows = tables.getOrDefault(table, Map.of());
            List<String[]> result = new ArrayList<>();
            for (Map.Entry<String, Timestamp> e : rows.entrySet()) {
                result.add(new String[]{e.getKey(), e.getValue().toString()});
            }
            int[] cursor = {0};
            ResultSet rs = proxy(ResultSet.class, (p, method, args) -> switch (method.getName()) {
                case "next" -> ++cursor[0] <= result.size();
                case "getString" -> result.get(cursor[0] - 1)[0];
                case "getTimestamp" -> {
                    // 走真实解析路径：MIN(create_time) 回来的是 Timestamp，
                    // 替身若直接返回字符串，getTimestamp 的语义就没人验了
                    String s = result.get(cursor[0] - 1)[1];
                    yield Timestamp.valueOf(s);
                }
                case "close" -> null;
                default -> defaultValue(method.getReturnType());
            });
            return proxy(PreparedStatement.class, (p, method, args) ->
                    "executeQuery".equals(method.getName())
                            ? rs : defaultValue(method.getReturnType()));
        }

        private static <T> T proxy(Class<T> type, InvocationHandler h) {
            Object o = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, h);
            return type.cast(o);
        }

        private static Object defaultValue(Class<?> t) {
            if (!t.isPrimitive() || t == void.class) {
                return null;
            }
            if (t == boolean.class) {
                return false;
            }
            if (t == int.class) {
                return 0;
            }
            if (t == long.class) {
                return 0L;
            }
            return null;
        }
    }
}
