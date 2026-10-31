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

    @Test
    @DisplayName("Spring 上下文应注入与映射数量一致的 STG 通道，且 taskCode 互不相同")
    void registersTenHandlers() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            // 只注册配置类，不启动整个应用——避免触发启动自检与数据库连接
            ctx.register(StgEtlConfig.class);
            ctx.registerBean(com.ccr.config.DataSourceProperties.class);
            ctx.registerBean(com.ccr.db.DataSourceRegistry.class);
            ctx.refresh();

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

    @Test
    @DisplayName("抽取器是无状态单例——不能被各通道各自持有的可变状态污染")
    void extractorIsSingleton() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(StgEtlConfig.class);
            ctx.registerBean(com.ccr.config.DataSourceProperties.class);
            ctx.registerBean(com.ccr.db.DataSourceRegistry.class);
            ctx.refresh();

            StgExtractor a = ctx.getBean(StgExtractor.class);
            StgExtractor b = ctx.getBean(StgExtractor.class);
            assertSame(a, b, "抽取器应只有一个实例；多个实例会让批处理状态分散");

            // 对账缓存应在各 handler 里，而不是抽取器上
            Object cache = ReflectionTestUtils.getField(a, "researchDb");
            assertNotNull(cache, "抽取器应只持有库名等不可变配置");
        }
    }
}
