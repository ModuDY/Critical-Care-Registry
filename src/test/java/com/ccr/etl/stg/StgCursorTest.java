package com.ccr.etl.stg;

import com.ccr.etl.EtlWatermark;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 复合游标 {@code (create_time, id)} —— B 院「抽取部分失败」的回归测试。
 *
 * <h2>被守的现场事实（全部来自 B 院达梦实例的连库实测）</h2>
 *
 * <p>13 张源表的 {@code id} 都是 {@code VARCHAR(128)}，同一列里混着两种编码：
 * <pre>
 *   patient_observe_module_item_record   19 位 9,641,428 行  32 位 31 行
 *   patient_info_diagnosis               19 位 2 行          32 位 100,343 行
 * </pre>
 * 32 位那些以 {@code 'F'} 开头（{@code FA11F7FE4467B311…}），
 * 而 19 位雪花 ID 以 {@code '2'} 开头。字典序 {@code 'F' > '2'}，于是：
 * <pre>
 *   MAX(id) = 'FA11F7FE…'  ← 水位线停在这里
 *   新写入   = '2125786791088852994'  ← 比水位线「小」，WHERE id &gt; 水位线 永远取不到
 * </pre>
 * 结果：64 秒跑完 13 个通道，库里只有建库后零星几行，页面全空，且不报错。
 *
 * <p><b>这一组测试的存在理由：</b>该缺陷的每一步都能被单测覆盖（纯字符串比较），
 * 却在此前六个版本里一直没被抓到——因为没有任何测试问过
 * 「字典序下 UUID 与雪花 ID 的先后关系是否与真实写入顺序一致」。
 * 下面每条断言都对应一个曾经真实发生过的错误判断。
 */
@DisplayName("复合游标 (create_time, id)")
class StgCursorTest {

    private static final String UUID_LIKE = "FA11F7FE4467B311319EF7223A9D4C6E";
    private static final String SNOWFLAKE = "2125786791088852994";

    private static StgCursor composite() {
        return StgCursor.of(StgMappings.observe());
    }

    private static StgCursor single() {
        return StgCursor.of(StgMappings.lis());
    }

    @Test
    @DisplayName("全部表都用复合游标；LIS 的第一段是 check_time 而不是 create_time")
    void allTablesUseCompositeCursor() {
        for (StgMapping m : StgMappings.all()) {
            assertTrue(m.compositeCursor(),
                    m.stgTable() + " 必须用复合游标：单列时间游标在同秒多行时会丢行"
                            + "（LIS 实测丢 19 行），裸 id 游标会让水位线停在 32 位 UUID 上"
                            + "（此后新雪花 ID 永远取不到）");
            assertEquals(EtlWatermark.TYPE_TIME_ID, m.cursorType(),
                    m.stgTable() + " 的游标类型必须是 time_id，否则水位线按纯时间解析会错位");
        }
    }

    @Test
    @DisplayName("LIS 的复合游标必须是 (check_time, id)，不能退化成 (create_time, check_time)")
    void lisCursorUsesCheckTimeAsFirstSegment() {
        // 2026-11-26 修复 compositeCursor() 时差点踩的坑：
        // 若 of() 统一写成 new StgCursor(TIME_COLUMN, mapping.cursorColumn())，
        // LIS 会拼出 (create_time, check_time) —— 两段都是时间，
        // create_time 在 LIS 表里不在 idx_pili_lic_ct 内，等于既丢索引又丢语义。
        assertEquals("check_time, id", single().orderBy(""),
                "LIS 的第一段必须是 check_time（在 idx_pili_lic_ct 内），第二段是 id");

        String b = single().lowerBound("", "2026-03-15 10:47:09|0000abc");
        assertTrue(b.contains("check_time > '2026-03-15 10:47:09'"),
                "LIS 下界必须按 check_time 比较，实得: " + b);
        assertTrue(b.contains("check_time = '2026-03-15 10:47:09'"),
                "LIS 下界必须含同秒分支，否则同秒剩余行被丢；实得: " + b);
        assertTrue(b.contains("id > '0000abc'"),
                "LIS 同秒内必须按 id 继续推进，实得: " + b);
        assertFalse(b.contains("create_time"),
                "LIS 的游标里不该出现 create_time，实得: " + b);
    }

    @Test
    @DisplayName("非 id 的第一段不会被误替换成 create_time")
    void explicitTimeColumnIsRespected() {
        // 用 LIS 实例钉住「显式指定时间列」这条语义：
        // cursorColumn 返回 "check_time"（不是 "id"），故第一段用它本身
        assertEquals("check_time", StgMappings.lis().cursorColumn(),
                "LIS 声明的时间列就是 check_time");
        // 而默认表声明 "id"，第一段应替换为 create_time
        assertEquals("id", StgMappings.observe().cursorColumn(),
                "观测表声明 id 表示「不特别指定」");
        assertEquals("create_time, id", composite().orderBy(""),
                "声明 id 的表，第一段必须换成 create_time");
    }

    @Test
    @DisplayName("ORDER BY 必须先时间后 id，且 JOIN 场景带别名前缀")
    void orderByIsTimeThenId() {
        assertEquals("create_time, id", composite().orderBy(""),
                "排序主键必须是写入时间——它随时间单调，与 id 的编码形态无关");
        assertEquals("s.create_time, s.id", composite().orderBy("s."),
                "JOIN 场景每列都要带别名，否则 del_flag/id 这类同名列会报歧义");
        assertEquals("check_time, id", single().orderBy(""),
                "LIS 是 check_time + id（第二段用于同秒内定次序）");
    }

    @Test
    @DisplayName("下界必须写成 t>T OR (t=T AND id>I)，不能写成 t>T")
    void lowerBoundKeepsSameSecondRows() {
        String b = composite().lowerBound("", "2026-01-02 19:44:56|2007055501876592641");

        // 只写 create_time > T 会丢掉边界那一秒里剩下的行——
        // 实测观测表同一秒最多 80 行，丢的是真实检验/监护记录。
        assertTrue(b.contains("create_time > '2026-01-02 19:44:56'"),
                "下界必须含时间段的严格大于，实得: " + b);
        assertTrue(b.contains("create_time = '2026-01-02 19:44:56'"),
                "下界必须含「时间相等」分支，否则同秒剩余行被丢；实得: " + b);
        assertTrue(b.contains("id > '2007055501876592641'"),
                "同秒内必须按 id 继续推进，实得: " + b);
        // 达梦不认行值比较 (a,b) > (c,d)，只能用 OR 展开
        assertFalse(b.contains("(create_time, id) >"),
                "不能用行值比较语法，达梦不支持");
    }

    @Test
    @DisplayName("上下界必须严格互补，既不漏缝也不重叠")
    void boundsAreComplementary() {
        String cur = "2026-01-02 19:44:56|2007055501876592641";
        String lower = composite().lowerBound("", cur);
        String upper = composite().notAfter("", cur);
        // 下界用 >、上界用 <=，两者合起来把行集切成「已处理 / 未处理」两段。
        // 若上界错写成 <（少一行）或 <=（与下界重叠），对账分母与分子就圈不到同一批行，
        // 会报出看起来像丢数据的假差额。
        assertTrue(lower.contains(">") && !lower.contains("<="),
                "下界必须是严格大于，实得: " + lower);
        assertTrue(upper.contains("<") && upper.contains("<="),
                "上界必须是「小于，或同秒内 id <=」，实得: " + upper);
        assertTrue(upper.contains("id <= '2007055501876592641'"),
                "上界同秒分支必须含 id <=，实得: " + upper);
    }

    @Test
    @DisplayName("零哨兵只有时间段，必须小于任何真实游标")
    void zeroSentinelHasNoIdPart() {
        String z = composite().zero();
        assertEquals("1970-01-01 00:00:00", z,
                "哨兵不能带 id 段：填 '0' 会让以 '0' 开头的 32 位 UUID（如 0411F7FE…）"
                        + "恰好等于边界而被跳过");
        // 只给时间时下界退化成「时间严格大于」——此后写入的第一行一定能抓到
        String lower = composite().lowerBound("", z);
        assertEquals("create_time > '1970-01-01 00:00:00'", lower,
                "哨兵的下界必须是纯时间比较，实得: " + lower);

        // 哨兵早于任何真实游标这件事由 EtlWatermarkTest 覆盖
        // （compare 是包私有的，跨包断言会把测试挪到错误的包）
    }

    @Test
    @DisplayName("编码/解码：id 段可缺省，含分隔符的值不被误拆")
    void encodeDecodeRoundTrip() {
        String enc = StgCursor.encode("2026-01-02 19:44:56", SNOWFLAKE);
        assertEquals("2026-01-02 19:44:56|" + SNOWFLAKE, enc);
        String[] p = StgCursor.split(enc);
        assertEquals("2026-01-02 19:44:56", p[0]);
        assertEquals(SNOWFLAKE, p[1]);

        // 只有时间（零哨兵形态）
        assertArrayEquals(new String[]{"1970-01-01 00:00:00", ""},
                StgCursor.split("1970-01-01 00:00:00"));

        // id 为空 → 只保留时间，与哨兵同形
        assertEquals("2026-01-02 19:44:56", StgCursor.encode("2026-01-02 19:44:56", null));
        assertEquals("2026-01-02 19:44:56", StgCursor.encode("2026-01-02 19:44:56", " "));
    }

    private static void assertArrayEquals(String[] a, String[] b) {
        assertEquals(a.length, b.length);
        for (int i = 0; i < a.length; i++) {
            assertEquals(a[i], b[i], "第 " + i + " 段不符");
        }
    }

    @Test
    @DisplayName("字典序陷阱取证：裸 id 游标为何必然失效")
    void lexicographicTrapIsReal() {
        // 这是缺陷的根因本身，不依赖任何代码——JVM 与数据库共用同一套字典序
        assertTrue(SNOWFLAKE.compareTo(UUID_LIKE) < 0,
                "字典序下雪花 ID '" + SNOWFLAKE + "' 必须小于 UUID '" + UUID_LIKE
                        + "'（'2' < 'F'）——这正是 MAX(id) 停在 UUID 组、"
                        + "此后新数据永远取不到的根因");
        // 反过来：UUID 那行的 create_time 更早，所以它在正确次序里应当靠前，
        // 而不是因为 'F' 排到末尾。这个对比就是「按 id」与「按时间」的分歧点。
        assertTrue(java.sql.Timestamp.valueOf("2026-10-26 19:52:59")
                        .before(java.sql.Timestamp.valueOf("2026-11-26 11:00:41")),
                "UUID 行的 create_time 早于雪花 ID 行，故按时间排序时它必须靠前");
    }

    @Test
    @DisplayName("游标从结果集读出：时间列为空时返回 null（按区间为空处理）")
    void readReturnsNullOnEmptyTime() throws Exception {
        try (java.sql.ResultSet rs = fakeResultSet(new String[]{null, SNOWFLAKE})) {
            assertNull(composite().read(rs),
                    "时间列为空的行没有可用游标，必须返回 null 让调用方走「区间为空」分支，"
                            + "而不是拼出 'null|id' 这种无法解析的值");
        }
        try (java.sql.ResultSet rs = fakeResultSet(
                new String[]{"2026-01-02 19:44:56", SNOWFLAKE})) {
            assertEquals("2026-01-02 19:44:56|" + SNOWFLAKE, composite().read(rs));
        }
    }

    /**
     * 只实现 {@code next()} 与 {@code getString(int)} 的结果集桩。
     *
     * <p>用动态代理而不是手写整个 {@code ResultSet}：接口有上百个方法，
     * 一个个写会淹没真正要读的那两行，且每次 JDK 升级都可能要跟着补。
     */
    private static java.sql.ResultSet fakeResultSet(String[] row) {
        final int[] pos = {-1};
        return (java.sql.ResultSet) java.lang.reflect.Proxy.newProxyInstance(
                StgCursorTest.class.getClassLoader(),
                new Class<?>[]{java.sql.ResultSet.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "next" -> ++pos[0] < 1;
                    case "getString" -> args != null && args[0] instanceof Integer i
                            ? row[i - 1] : null;
                    case "close" -> null;
                    case "toString" -> "FakeResultSet" + java.util.Arrays.toString(row);
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
