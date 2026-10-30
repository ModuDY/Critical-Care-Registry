package com.ccr.db;

import com.ccr.config.DataSourceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 连接池注册表的单测。
 * <p>
 * 这些用例<b>不连数据库</b>：只验证「不该建池的时候绝不建池」与「该报错时报清楚」。
 * 真实连通性由启动自检在生产环境验证。
 */
class DataSourceRegistryTest {

    private DataSourceProperties blankConfig() {
        return new DataSourceProperties();
    }

    @Test
    @DisplayName("构造注册表不建池——开发模式（skip-db-checks）才能无库启动")
    void doesNotCreatePoolOnConstruction() {
        DataSourceProperties ds = new DataSourceProperties();
        DataSourceRegistry registry = new DataSourceRegistry(ds);

        assertEquals(0, registry.poolCount(),
                "仅构造注册表就建池的话，deployment.skip-db-checks=true 的开发模式会直接启动失败");
    }

    @Test
    @DisplayName("url 为空时取连接报明确错误，而不是把空串丢给驱动")
    void failsFastWhenUrlBlank() {
        DataSourceRegistry registry = new DataSourceRegistry(blankConfig());

        IllegalStateException ex = assertThrows(IllegalStateException.class, registry::getIcu);
        assertTrue(ex.getMessage().contains("icu"), "报错应点明是哪个数据源: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("url"), "报错应点明是 url 未配置: " + ex.getMessage());
    }

    @Test
    @DisplayName("未知数据源名直接拒绝，避免拼错键名后静默连错库")
    void rejectsUnknownName() {
        DataSourceRegistry registry = new DataSourceRegistry(blankConfig());

        assertThrows(IllegalArgumentException.class, () -> registry.get("icu_prod"));
    }

    @Test
    @DisplayName("目标库池容量大于源库——读写混用与只读抽取的负载不同")
    void researchPoolIsLargerThanSource() {
        DataSourceProperties ds = new DataSourceProperties();

        assertTrue(ds.getResearch().getPool().getMaxSize() > ds.getIcu().getPool().getMaxSize(),
                "目标库同时承载 ETL 写入与页面查询，池应大于只读源库");
    }
}
