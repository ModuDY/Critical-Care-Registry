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

    @Test
    @DisplayName("ETL 连接必须替换站点 URL 里的 socketTimeout——否则大表单批必被切断")
    void etlReplacesSocketTimeout() {
        String site = "jdbc:mariadb://h:3306/?connectTimeout=8000&socketTimeout=15000&useSsl=false";

        String etl = DataSourceRegistry.withSocketTimeout(site, 600_000L);

        assertTrue(etl.contains("socketTimeout=600000"),
                "必须把站点的 15 秒换成 ETL 的 10 分钟，实际: " + etl);
        assertFalse(etl.contains("socketTimeout=15000"),
                "旧值必须被替换而不是并存（并存时驱动取哪个是不确定的）: " + etl);
        assertTrue(etl.contains("connectTimeout=8000") && etl.contains("useSsl=false"),
                "其余参数必须原样保留，不能覆盖运维配好的连接参数: " + etl);
    }

    @Test
    @DisplayName("URL 没有 socketTimeout 时追加，且不产生两个 ?")
    void appendsWhenAbsent() {
        // 用不带端口的占位主机：本用例只验拼接规则，与具体厂商端口无关
        assertEquals("jdbc:dm://example/socket-test?socketTimeout=600000",
                DataSourceRegistry.withSocketTimeout("jdbc:dm://example/socket-test", 600_000L));
        assertEquals("jdbc:dm://example/socket-test?a=1&socketTimeout=600000",
                DataSourceRegistry.withSocketTimeout("jdbc:dm://example/socket-test?a=1", 600_000L),
                "已有查询串时必须用 & 追加，不能出现第二个 ?");
    }

    @Test
    @DisplayName("空 URL 原样返回，交由调用方报出明确的未配置错误")
    void blankUrlPassesThrough() {
        assertNull(DataSourceRegistry.withSocketTimeout(null, 1L));
        assertEquals("", DataSourceRegistry.withSocketTimeout("", 1L));
    }

    @Test
    @DisplayName("ETL 连接寿命必须长于 30 分钟——不然全量装载每半小时断一次，永远装不完")
    void etlConnectionsOutliveHikariDefault() {
        // Hikari 默认 maxLifetime = 30 分钟，且带 0–2.5% 抖动，实际 1800–1845 秒。
        // 实测 A 院观测装载正是在第 1840 秒报 Connection is closed：
        // 池把正在用的物理连接关掉了，整批回滚、按批号重来，于是永远到不了终点。
        assertTrue(DataSourceRegistry.ETL_MAX_LIFETIME_MS > 30 * 60_000L,
                "ETL 连接寿命必须超过 Hikari 默认的 30 分钟，否则长装载必被腰斩；实际: "
                        + DataSourceRegistry.ETL_MAX_LIFETIME_MS + " ms");
    }

    @Test
    @DisplayName("ETL 连接寿命必须小于服务端 wait_timeout——否则池里留下服务端已断的僵尸连接")
    void etlMaxLifetimeBelowServerWaitTimeout() {
        // A 院实测 wait_timeout = 28800 s（8 小时）。Hikari 要求 maxLifetime
        // 明显小于它，否则会取到「池认为活着、服务端已断开」的连接，
        // 那类故障表现为随机的中途失败，比固定断点更难定位。
        long serverWaitTimeoutMs = 28_800L * 1000L;
        assertTrue(DataSourceRegistry.ETL_MAX_LIFETIME_MS < serverWaitTimeoutMs,
                "ETL 连接寿命必须小于服务端 wait_timeout（A 院 28800 s）；实际: "
                        + DataSourceRegistry.ETL_MAX_LIFETIME_MS + " ms");
    }
}
