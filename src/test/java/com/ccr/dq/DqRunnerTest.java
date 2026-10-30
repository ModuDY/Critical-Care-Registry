package com.ccr.dq;

import com.ccr.config.DataSourceProperties;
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

    private static final DqProperties PROPS = new DqProperties();
    private static final DataSourceProperties DS = new DataSourceProperties();

    /** 完整占位符：容忍小时数 + 四项 schema（模板里不再写死 schema 名） */
    private static final Map<String, String> VARS =
            DqTemplateVars.build(PROPS, DS.getResearch().getSchemas());

    private final DqRunner runner =
            new DqRunner(new SqlTemplateRepository(), PROPS, DS);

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
        DqTemplateGuard guard =
                new DqTemplateGuard(new SqlTemplateRepository(), PROPS, DS);

        assertTrue(guard.validate().isEmpty(),
                "当前两方言应齐备: " + guard.validate());
    }

    @Test
    @DisplayName("模板不得写死 schema 名——改了配置就该生效（README 铁律 1）")
    void noHardcodedSchema() {
        SqlTemplateRepository repo = new SqlTemplateRepository();

        for (Dialect d : Dialect.values()) {
            for (DqCheck check : DqCheck.values()) {
                String body = repo.get(d, "dq_" + check.checkName()).body();
                assertFalse(body.contains("ICU_CORE") || body.contains("ICU_STG")
                                || body.contains("ICU_DERIVED") || body.contains("ICU_RESEARCH"),
                        d + " 的 " + check.checkName() + " 写死了 schema 名：" + body);
            }
        }
    }

    @Test
    @DisplayName("schema 改名后模板必须渲染出新名，否则换医院即整批 DQ 失败")
    void rendersConfiguredSchema() {
        SqlTemplateRepository repo = new SqlTemplateRepository();
        DataSourceProperties custom = new DataSourceProperties();
        custom.getResearch().getSchemas().setCore("CCR_CORE_X");
        custom.getResearch().getSchemas().setStg("CCR_STG_X");
        custom.getResearch().getSchemas().setDerived("CCR_DER_X");

        Map<String, String> vars =
                DqTemplateVars.build(PROPS, custom.getResearch().getSchemas());

        String orphan = repo.get(Dialect.DM, "dq_obs_orphan_stay").render(vars);
        assertTrue(orphan.contains("CCR_CORE_X.fact_observation"), orphan);
        assertFalse(orphan.contains("ICU_CORE"), "占位符没生效");

        String outcome = repo.get(Dialect.DM, "dq_outcome_mapping_error").render(vars);
        assertTrue(outcome.contains("CCR_STG_X.stg_patient_info"), outcome);

        String sofa = repo.get(Dialect.DM, "dq_sofa_missing_rate").render(vars);
        assertTrue(sofa.contains("CCR_DER_X.derived_sofa"), sofa);
    }

    @Test
    @DisplayName("schema 配置为空时必须在渲染前就报出配置项名，而不是模板占位符名")
    void emptySchemaReportsConfigKey() {
        DataSourceProperties broken = new DataSourceProperties();
        broken.getResearch().getSchemas().setCore("");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> DqTemplateVars.build(PROPS, broken.getResearch().getSchemas()));

        assertTrue(e.getMessage().contains("schemas.core"),
                "报错要点名配置项，否则运维会去查模板: " + e.getMessage());
    }

    @Test
    @DisplayName("占位符拼错时启动期守卫要拦住，不能留到夜间执行")
    void guardCatchesUnresolvedPlaceholder() {
        // 用一份引用不存在占位符的模板，验证守卫不只看"取得到"，还看"渲染得通"
        SqlTemplateRepository repo = new SqlTemplateRepository() {
            @Override
            public com.ccr.dialect.SqlTemplate get(Dialect dialect, String name) {
                com.ccr.dialect.SqlTemplate real = super.get(dialect, name);
                if ("dq_obs_orphan_stay".equals(name)) {
                    return new com.ccr.dialect.SqlTemplate(real.name(), real.dialect(),
                            real.body().replace("{schema_core}", "{schema_cor}"), real.source());
                }
                return real;
            }
        };

        List<String> errors = new DqTemplateGuard(repo, PROPS, DS).validate();

        assertFalse(errors.isEmpty(), "未填充的占位符必须被拦住");
        assertTrue(errors.stream().anyMatch(s -> s.contains("schema_cor")),
                "报错要指出是哪个占位符: " + errors);
    }

    /**
     * 结局映射必须显式覆盖 outcome IS NULL。
     * <p>
     * {@code NULL <> 'death'} 求值为 UNKNOWN，不计入 COUNT(*)——所以只写 {@code <>}
     * 的话，「结局未回填」这个最该被拦的情况会判通过。
     * 这不是理论问题：{@code dim_stay.outcome} 可空，而 ETL 分两步写
     * （先插停留、后算结局），中间态就是 NULL。
     */
    @Test
    @DisplayName("结局检查必须显式判 NULL，否则未回填的停留会被判通过")
    void outcomeCheckHandlesNull() {
        SqlTemplateRepository repo = new SqlTemplateRepository();

        String sql = repo.get(Dialect.DM, "dq_outcome_mapping_error").body();

        assertTrue(sql.contains("outcome IS NULL"), "缺 IS NULL 判定，未回填结局会漏检：" + sql);
        assertTrue(sql.contains("IS NULL") && sql.indexOf("IS NULL") < sql.indexOf("<>"),
                "IS NULL 必须与 <> 用 OR 并列，且不能只写在别的分支里");
    }

    /**
     * join 两侧必须显式转成字符再比。
     * <p>
     * {@code stg_patient_info.id} 是 BIGINT，{@code dim_stay.src_stay_id} 是 VARCHAR。
     * 直接比较会走隐式数值转换，源标识 {@code '123abc'} 被转成 {@code 123}，
     * 静默匹配到 id=123 的**另一条**停留——不报错、不留痕，
     * 结局检查因此对错误的行给出"一致"的结论。
     */
    @Test
    @DisplayName("src_stay_id 与 BIGINT 的 join 必须显式 CAST，否则脏标识静默匹配错行")
    void outcomeJoinCastsExplicitly() {
        String sql = new SqlTemplateRepository()
                .get(Dialect.DM, "dq_outcome_mapping_error").body();

        assertTrue(sql.contains("CAST("), "join 未显式转换，存在隐式数值转换风险：" + sql);
        assertFalse(sql.matches("(?s).*ON\\s+p\\.id\\s*=\\s*s\\.src_stay_id.*"),
                "仍是裸的 BIGINT = VARCHAR 比较");
    }

    /**
     * 除法分母必须防零。
     * <p>
     * 尿量、引流量为 0 是常见真实值。{@code nur_avg = 0} 时 MySQL 返回 NULL（静默漏检），
     * DM8 与 Oracle 兼容则直接抛错，使整条检查永远显示"未执行"。
     * 用 {@code NULLIF(x, 0)} 而非另加 {@code AND x <> 0}：SQL 不保证 WHERE 短路求值，
     * 后者挡不住同一行里的除法。
     */
    @Test
    @DisplayName("背离检查的除法必须防零，且用 NULLIF 而非依赖 WHERE 短路")
    void divergenceGuardsAgainstZeroDivisor() {
        SqlTemplateRepository repo = new SqlTemplateRepository();

        for (Dialect d : Dialect.values()) {
            String sql = repo.get(d, "dq_device_vs_nurse_divergence").body();

            assertTrue(sql.contains("NULLIF(nur_avg"), d + " 未防除零：" + sql);
            assertFalse(sql.matches("(?s).*/\\s*nur_avg\\s*>.*"),
                    d + " 仍在裸用 nur_avg 作分母：" + sql);
        }
    }
}
