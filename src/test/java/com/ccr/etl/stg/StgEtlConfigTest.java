package com.ccr.etl.stg;

import com.ccr.etl.EtlTaskHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证十个 STG 通道能被 Spring 正确注册与注入。
 * <p>
 * <b>为什么必须单独测这个：</b>配置类写错时最典型的失败<b>不会报错</b>——
 * 若把通道声明成 {@code List<StgTableHandler>} 类型的 Bean，
 * Spring 注入 {@code List<EtlTaskHandler>} 时不会展开它，
 * 调度器会收到空列表，所有通道静默不执行，启动一切正常。
 * 这种错误只能靠「数一数注入到了几个」发现。
 */
class StgEtlConfigTest {

    /**
     * 注册一个已配置 LIS 编码的上下文。
     *
     * <p>LIS 通道的 Bean 现在需要 {@code datasources.icu.lis-sofa-codes}，
     * 因为两院编码体系不同（A 院 502227/502330/502338，B 院 200050/100010/100210），
     * 写死一方会让另一方抽到 0 行且对账仍显示通过。
     */
    private static AnnotationConfigApplicationContext context() {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.register(StgEtlConfig.class);
        ctx.registerBean(com.ccr.config.DataSourceProperties.class, () -> {
            com.ccr.config.DataSourceProperties p = new com.ccr.config.DataSourceProperties();
            p.getIcu().setLisSofaCodes(StgMappings.LIS_SOFA_CODES);
            return p;
        });
        // stgExtractor 现在还需要 EtlProperties（读 etl.batch-size 作单批上限）。
        // 生产环境由 @ConfigurationPropertiesScan 扫描注册，这里手工注册一个即可；
        // 用默认值（batch-size=50000）比显式给数字更贴近真实部署。
        ctx.registerBean(com.ccr.config.EtlProperties.class);
        ctx.registerBean(com.ccr.db.DataSourceRegistry.class);
        ctx.refresh();
        return ctx;
    }

    @Test
    @DisplayName("Spring 上下文应注入与映射数量一致的 STG 通道，且 taskCode 互不相同")
    void registersTenHandlers() {
        try (AnnotationConfigApplicationContext ctx = context()) {
            List<EtlTaskHandler> handlers = ctx.getBeansOfType(EtlTaskHandler.class)
                    .values().stream().toList();

            int mapped = StgMappings.all().size();
            assertEquals(mapped, handlers.size(),
                    "注入的通道数必须等于映射表数量（当前 " + mapped + " 张）。若为 0，"
                            + "多半是把通道声明成了 List 类型的 Bean——"
                            + "Spring 不会把它展开成元素，调度器收到空列表且启动不报错");

            long distinct = handlers.stream().map(EtlTaskHandler::taskCode).distinct().count();
            assertEquals(mapped, distinct, "taskCode 必须互不相同，否则调度器构造时抛异常");

            for (EtlTaskHandler h : handlers) {
                assertTrue(h.taskCode().startsWith("etl_stg_"),
                        "通道标识应以 etl_stg_ 开头，便于从任务表反查表名，实际: " + h.taskCode());
            }
        }
    }

    /**
     * <b>未配置 LIS 编码时，LIS 通道必须建不出来。</b>
     * <p>
     * 这是「静默地什么都没取」的唯一防线：LIS 表 8,125 万行，没有 scope 抽不出来；
     * 配了错站点的 code 则抽到 0 行，而 scope 机制让对账报「通过 0 = 0」——
     * 等式闭合、范围外行数如实报告，一路绿灯，fact_lab 永久为空。
     * 所以宁可启动失败，也不能让它带着空范围跑起来。
     */
    @Test
    @DisplayName("未配置 LIS 项目编码时启动失败——不能静默抽 0 行")
    void failsFastWhenLisCodesMissing() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(StgEtlConfig.class);
            ctx.registerBean(com.ccr.config.DataSourceProperties.class);
            ctx.registerBean(com.ccr.db.DataSourceRegistry.class);
            // 必须给 EtlProperties：否则 refresh 会先因「缺 EtlProperties」失败，
            // 本用例就变成在验证另一个错误，反而不检查 LIS 编码缺失这条真正要守的
            ctx.registerBean(com.ccr.config.EtlProperties.class);

            Exception ex = assertThrows(Exception.class, ctx::refresh);
            String msg = String.valueOf(ex.getMessage())
                    + String.valueOf(ex.getCause() == null ? "" : ex.getCause().getMessage());
            assertTrue(msg.contains("LIS") || msg.contains("lis"),
                    "报错必须点明是 LIS 编码缺失，否则排查会从别处开始: " + msg);
        }
    }

    @Test
    @DisplayName("抽取器是无状态单例——不能被各通道各自持有的可变状态污染")
    void extractorIsSingleton() {
        try (AnnotationConfigApplicationContext ctx = context()) {
            StgExtractor a = ctx.getBean(StgExtractor.class);
            StgExtractor b = ctx.getBean(StgExtractor.class);
            assertSame(a, b, "抽取器应只有一个实例；多个实例会让批处理状态分散");

            // 对账缓存应在各 handler 里，而不是抽取器上
            Object cache = ReflectionTestUtils.getField(a, "researchDb");
            assertNotNull(cache, "抽取器应只持有库名等不可变配置");
        }
    }
}
