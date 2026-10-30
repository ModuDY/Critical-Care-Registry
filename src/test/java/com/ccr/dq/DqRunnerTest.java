package com.ccr.dq;

import com.ccr.dialect.Dialect;
import com.ccr.dialect.SqlTemplateRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * DQ 执行器。
 * <p>
 * 这里守的核心是<b>「没跑成」与「跑了没有命中」必须可区分</b>。
 * 方案 §6.3 实测过这个坑：106/145 条质控指标因 Unknown column 失败，
 * 但报表上看起来只是"没有异常"，于是没人发现质控引擎其实废了。
 */
class DqRunnerTest {

    private static final Map<String, String> VARS =
            Map.of("hours_before", "6", "hours_after", "24");

    private final DqRunner runner = new DqRunner(new SqlTemplateRepository());

    /** 构造一个只认特定 SQL 片段的假连接 */
    private static Connection fakeConn(Map<String, Long> counts, List<String> executed)
            throws SQLException {
        var stmtHandler = (java.lang.reflect.InvocationHandler) (p, m, args) -> {
            switch (m.getName()) {
                case "executeQuery":
                    String sql = (String) args[0];
                    executed.add(sql);
                    for (Map.Entry<String, Long> e : counts.entrySet()) {
                        if (sql.contains(e.getKey())) {
                            return resultSet(e.getValue());
                        }
                    }
                    throw new SQLException("Unknown column", "42000");
                case "close":
                    return null;
                default:
                    return null;
            }
        };
        var connHandler = (java.lang.reflect.InvocationHandler) (p, m, args) -> {
            if (m.getName().equals("createStatement")) {
                return proxy(Statement.class, stmtHandler);
            }
            return null;
        };
        return proxy(Connection.class, connHandler);
    }

    private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler h) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[]{type}, h));
    }

    private static ResultSet resultSet(long cnt) {
        var h = (java.lang.reflect.InvocationHandler) (p, m, args) -> {
            switch (m.getName()) {
                case "next":
                    return true;
                case "getLong":
                    return cnt;
                case "close":
                    return null;
                default:
                    return null;
            }
        };
        return proxy(ResultSet.class, h);
    }

    @Test
    @DisplayName("6 项检查全部执行，且无一漏跑")
    void runsAllSix() throws SQLException {
        List<String> executed = new java.util.ArrayList<>();
        // 让所有检查都返回 0，模拟健康库
        Connection conn = alwaysZero(executed);

        List<DqResult> rs = runner.runAll(conn, Dialect.DM, VARS);

        assertEquals(6, rs.size(), "方案 §6.2 定义了 6 项，少一项就是漏检");
        assertEquals(6, executed.size());
        for (DqResult r : rs) {
            assertTrue(r.executed(), r.check() + " 未执行: " + r.error());
        }
    }

    private Connection alwaysZero(List<String> executed) throws SQLException {
        var stmtHandler = (java.lang.reflect.InvocationHandler) (p, m, args) -> {
            if (m.getName().equals("executeQuery")) {
                executed.add("x");
                return resultSet(0);
            }
            return null;
        };
        var connHandler = (java.lang.reflect.InvocationHandler) (p, m, args) ->
                m.getName().equals("createStatement") ? proxy(Statement.class, stmtHandler) : null;
        return proxy(Connection.class, connHandler);
    }

    @Test
    @DisplayName("单条检查 SQL 失败不影响其余 5 条——一条缺列不该让整批 DQ 停摆")
    void oneFailureDoesNotAbortOthers() throws SQLException {
        List<String> executed = new java.util.ArrayList<>();
        // 只有 sofa 那条能跑通；其余因匹配不到片段而抛 SQLException
        Connection conn = fakeConn(Map.of("'sofa_missing_rate'", 3L), executed);

        List<DqResult> rs = runner.runAll(conn, Dialect.DM, VARS);

        assertEquals(6, rs.size(), "失败的检查也必须产出结果，否则会被误认为通过");
        DqResult sofa = rs.stream().filter(r -> r.check() == DqCheck.SOFA_MISSING_RATE)
                .findFirst().orElseThrow();
        assertTrue(sofa.executed());
        assertEquals(3L, sofa.count());

        long failed = rs.stream().filter(r -> !r.executed()).count();
        assertEquals(5, failed, "其余 5 项应记录为失败而不是消失");
    }

    @Test
    @DisplayName("未执行的检查不得被当作通过——这是质控报表「看着正常实际全废」的成因")
    void unexecutedIsNotPass() throws SQLException {
        Connection conn = fakeConn(Map.of(), new java.util.ArrayList<>());

        List<DqResult> rs = runner.runAll(conn, Dialect.DM, VARS);
        String reason = DqRunner.blockingReason(rs);

        assertNotNull(reason, "6 项全没跑成，绝不能判定通过");
        assertTrue(reason.contains("未执行"), reason);
    }

    @Test
    @DisplayName("阻断项命中时给出检查名与命中数")
    void blockingViolationIsReported() throws SQLException {
        Connection conn = fakeConn(Map.of("'obs_orphan_stay'", 17L), new java.util.ArrayList<>());

        List<DqResult> rs = runner.runAll(conn, Dialect.DM, VARS);

        DqResult orphan = rs.stream().filter(r -> r.check() == DqCheck.OBS_ORPHAN_STAY)
                .findFirst().orElseThrow();
        assertTrue(orphan.blockingViolation());
        String reason = DqRunner.blockingReason(rs);
        assertNotNull(reason);
        assertTrue(reason.contains("obs_orphan_stay=17"), reason);
    }

    @Test
    @DisplayName("warning 项命中不阻断入仓——越界可能是真实极端病例")
    void warningDoesNotBlock() throws SQLException {
        Connection conn = fakeConn(Map.of("'obs_out_of_range'", 500L), new java.util.ArrayList<>());

        List<DqResult> rs = runner.runAll(conn, Dialect.DM, VARS);
        DqResult oor = rs.stream().filter(r -> r.check() == DqCheck.OBS_OUT_OF_RANGE)
                .findFirst().orElseThrow();

        assertTrue(oor.warningHit());
        assertFalse(oor.blockingViolation(), "warning 不得升级为阻断");
    }

    @Test
    @DisplayName("全部 0 行且都执行成功时，判定通过")
    void allZeroPasses() throws SQLException {
        Connection conn = alwaysZero(new java.util.ArrayList<>());

        assertNull(DqRunner.blockingReason(runner.runAll(conn, Dialect.DM, VARS)));
    }

    @Test
    @DisplayName("时间窗参数按小时渲染，且只接受整数——否则可注入")
    void rendersToleranceHours() {
        SqlTemplateRepository repo = new SqlTemplateRepository();

        String dm = repo.get(Dialect.DM, "dq_obs_time_outside_stay").render(VARS);
        String my = repo.get(Dialect.MYSQL, "dq_obs_time_outside_stay").render(VARS);

        assertTrue(dm.contains("6/24.0"), "DM 按天运算，6 小时 = 6/24.0");
        assertFalse(dm.contains("DATE_SUB"), "DM 上 DATE_SUB 实测报 -2007");
        assertTrue(my.contains("DATE_SUB"), "MySQL 用 DATE_SUB");

        assertThrows(IllegalArgumentException.class,
                () -> repo.get(Dialect.DM, "dq_obs_time_outside_stay")
                        .render(Map.of("hours_before", "6 OR 1=1", "hours_after", "24")));
    }

    @Test
    @DisplayName("小时分桶：DM 用 TO_CHAR，MySQL 用 DATE_FORMAT")
    void hourBucketDiffersPerDialect() {
        SqlTemplateRepository repo = new SqlTemplateRepository();

        String dm = repo.get(Dialect.DM, "dq_device_vs_nurse_divergence").body();
        String my = repo.get(Dialect.MYSQL, "dq_device_vs_nurse_divergence").body();

        assertTrue(dm.contains("TO_CHAR"), dm);
        assertFalse(dm.contains("DATE_FORMAT"));
        assertTrue(my.contains("DATE_FORMAT"), my);
    }

    @Test
    @DisplayName("方言中立项两库同文，不分叉（§11：中立写法能跑就不该分叉）")
    void neutralChecksAreShared() {
        SqlTemplateRepository repo = new SqlTemplateRepository();

        for (String name : new String[]{"dq_outcome_mapping_error", "dq_obs_orphan_stay",
                "dq_obs_out_of_range", "dq_sofa_missing_rate"}) {
            assertEquals(repo.get(Dialect.DM, name).body(),
                    repo.get(Dialect.MYSQL, name).body(),
                    name + " 是方言中立写法，不该分叉");
        }
    }

    @Test
    @DisplayName("模板内嵌的 check_name 必须与枚举一致——否则结果表按名聚合会张冠李戴")
    void checkNameMatchesTemplate() {
        SqlTemplateRepository repo = new SqlTemplateRepository();

        for (Dialect d : Dialect.values()) {
            for (DqCheck check : DqCheck.values()) {
                String body = repo.get(d, "dq_" + check.checkName()).body();
                assertTrue(body.contains("'" + check.checkName() + "'"),
                        d + " 的 " + check.checkName() + " 模板内 check_name 不一致");
                assertTrue(body.contains("'" + check.level().code() + "'"),
                        d + " 的 " + check.checkName() + " 模板内 level 与枚举不一致："
                                + check.level().code());
            }
        }
    }

    @Test
    @DisplayName("启动期模板守卫能发现缺失，而不是运行时才发现")
    void guardDetectsMissing() {
        DqTemplateGuard guard = new DqTemplateGuard(new SqlTemplateRepository());

        assertTrue(guard.validate().isEmpty(),
                "当前两方言应齐备: " + guard.validate());
    }
}
