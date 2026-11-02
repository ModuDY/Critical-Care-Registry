package com.ccr.core;

import com.ccr.config.DataSourceProperties;
import com.ccr.db.DataSourceRegistry;
import com.ccr.etl.EtlTaskHandler;
import com.ccr.etl.EtlScheduler;
import com.ccr.etl.EtlTask;
import com.ccr.etl.EtlTaskStatus;
import com.ccr.etl.stg.StgEtlConfig;
import com.ccr.etl.stg.StgMappings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CORE 通道的注册、依赖声明与执行顺序。
 *
 * <p><b>为什么顺序必须由调度器保证，而不是靠 {@code @Order}：</b>
 * 实测 {@code @Order} 标在 {@code @Bean} 方法上对注入顺序不生效：
 * 改值没反应，而对调两个 {@code @Configuration} 的注册顺序，
 * CORE 会从第 11 位跳到第 1 位。生产环境里类名字典序恰好让 CORE 排前面，
 * 于是它会先于 STG 被领取，每轮都因前置不满足而失败。
 *
 * <p>所以本测试断言的是<b>调度器排出来的顺序</b>，并且刻意用「CORE 在前」的
 * 输入去构造，证明排序逻辑真的在生效——如果只断言「注入顺序对」，
 * 那条断言在注册顺序变了之后会静默失效（我自己第一版就是这样写成假测试的）。
 */
class CoreDimHandlerTest {

    @Test
    @DisplayName("即便 CORE 排在输入最前面，调度器也必须把它排到全部 STG 之后")
    void schedulerPutsCoreAfterAllStg() {
        Map<String, EtlTaskHandler> byCode = new LinkedHashMap<>();
        CoreDimHandler core = new CoreDimHandler(null);
        // 故意先放 CORE：这模拟生产环境的类名扫描顺序
        byCode.put(core.taskCode(), core);
        for (EtlTaskHandler h : stgHandlers()) {
            byCode.put(h.taskCode(), h);
        }

        List<String> ordered = EtlScheduler.topologicalOrder(byCode);
        int coreIdx = ordered.indexOf("etl_core_dims");

        assertEquals(ordered.size() - 1, coreIdx,
                "CORE 必须是最后一个，实际顺序: " + ordered);
        assertEquals(StgMappings.all().size() + 1, ordered.size(),
                "应为全部 STG 表 + 1 个 CORE，实际顺序: " + ordered);
    }

    @Test
    @DisplayName("CORE 的前置依赖 = 实际注册的十张 STG 通道，标识逐字一致")
    void dependsOnAllStgChannels() {
        CoreDimHandler core = new CoreDimHandler(null);
        Set<String> expected = new java.util.LinkedHashSet<>();
        for (EtlTaskHandler h : stgHandlers()) {
            expected.add(h.taskCode());
        }

        assertEquals(StgMappings.all().size(), expected.size(),
                "STG 通道数必须等于映射表数量");
        assertEquals(expected, core.requiredPredecessors(),
                "两边各拼一次字符串，拼法不同就会让闸门永远判不满足，"
                        + "CORE 从此不再执行，而任务表只显示「前置未成功」");
    }

    @Test
    @DisplayName("依赖了未注册的通道时启动即报错，不留到运行时每轮失败")
    void unknownPredecessorFailsFast() {
        EtlTaskHandler bogus = new EtlTaskHandler() {
            @Override
            public String taskCode() {
                return "etl_bogus";
            }

            @Override
            public void execute(EtlTask task) {
            }

            @Override
            public Set<String> requiredPredecessors() {
                return Set.of("etl_does_not_exist");
            }
        };

        Map<String, EtlTaskHandler> byCode = new LinkedHashMap<>();
        byCode.put("etl_bogus", bogus);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EtlScheduler.topologicalOrder(byCode));
        assertTrue(ex.getMessage().contains("etl_does_not_exist"), ex.getMessage());
    }

    @Test
    @DisplayName("循环依赖启动即报错，而不是死循环或静默跳过")
    void cycleFailsFast() {
        Map<String, EtlTaskHandler> byCode = new LinkedHashMap<>();
        byCode.put("a", dep("a", "b"));
        byCode.put("b", dep("b", "a"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> EtlScheduler.topologicalOrder(byCode));
        assertTrue(ex.getMessage().contains("循环依赖"), ex.getMessage());
    }

    @Test
    @DisplayName("无依赖的通道保持输入顺序，便于日志与任务表比对")
    void independentChannelsKeepInputOrder() {
        Map<String, EtlTaskHandler> byCode = new LinkedHashMap<>();
        byCode.put("c3", dep("c3"));
        byCode.put("c1", dep("c1"));
        byCode.put("c2", dep("c2"));

        assertEquals(List.of("c3", "c1", "c2"), EtlScheduler.topologicalOrder(byCode));
    }

    @Test
    @DisplayName("未执行时 reconcile 返回 null，不得返回假的对账通过")
    void reconcileNullBeforeRun() {
        CoreDimHandler core = new CoreDimHandler(null);

        assertNull(core.reconcile(task()),
                "没跑过就返回 balanced 结果，会让空批次显示为对账通过");
        assertNull(core.lastReconciliation());
    }

    @Test
    @DisplayName("任务标识固定为 etl_core_dims，便于从任务表反查")
    void taskCodeIsStable() {
        assertEquals("etl_core_dims", new CoreDimHandler(null).taskCode());
    }

    // ---------- 辅助 ----------

    /** 从只注册两个配置类的最小上下文里取 STG 通道 */
    private static List<EtlTaskHandler> stgHandlers() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(StgEtlConfig.class, CoreEtlConfig.class);
            // LIS 的项目编码由部署方给出（两院编码体系不同、无交集）。
            // 这里用 A 院实测编码，模拟一份真实配置；不给编码时 StgMappings.lis
            // 会直接抛错——这是有意的，避免「静默取到 0 行」。
            ctx.registerBean(DataSourceProperties.class, () -> {
                DataSourceProperties p = new DataSourceProperties();
                p.getIcu().setLisSofaCodes(
                        java.util.List.of("502227", "502330", "502338"));
                return p;
            });
            ctx.registerBean(DataSourceRegistry.class);
            // stgExtractor 依赖 EtlProperties（etl.batch-size 作单批上限）。
            // 生产环境由 @ConfigurationPropertiesScan 注册，最小上下文里手工补上。
            ctx.registerBean(com.ccr.config.EtlProperties.class);
            ctx.registerBean(HmacHasher.class,
                    () -> new HmacHasher(new DeidentificationProperties()));
            ctx.refresh();

            return ctx.getBeansOfType(EtlTaskHandler.class).values().stream()
                    .filter(h -> h instanceof com.ccr.etl.stg.StgTableHandler)
                    .toList();
        }
    }

    private static EtlTaskHandler dep(String code, String... predecessors) {
        return new EtlTaskHandler() {
            @Override
            public String taskCode() {
                return code;
            }

            @Override
            public void execute(EtlTask task) {
            }

            @Override
            public Set<String> requiredPredecessors() {
                return Set.of(predecessors);
            }
        };
    }

    private static EtlTask task() {
        return new EtlTask(1L, "etl_core_dims", "20261031",
                EtlTaskStatus.RUNNING, "w", null, 1, null);
    }
}
