package com.ccr.startup;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.DeploymentProperties;
import com.ccr.config.EtlProperties;
import com.ccr.db.DataSourceRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 启动自检单测：验证「配置错了就不许启动」。
 * <p>
 * 这些用例不连数据库——只覆盖连接前的纯校验逻辑（只读标志、必填项、占位符）。
 * 连库部分由契约测试覆盖（需要真实实例，不进 CI）。
 */
class StartupVerifierTest {

    /** 构造一份「看起来合法但 url 为空」的配置 */
    private DataSourceProperties emptyConfig() {
        DataSourceProperties ds = new DataSourceProperties();
        ds.getIcu().setUrl("");
        ds.getDoctor().setUrl("");
        ds.getResearch().setUrl("");
        ds.getIcu().setSchema("");
        ds.getDoctor().setSchema("");
        return ds;
    }

    private StartupVerifier verifier(DataSourceProperties ds) {
        return new StartupVerifier(ds, new DeploymentProperties(), new EtlProperties(),
                new DataSourceRegistry(ds));
    }

    @Test
    @DisplayName("url/schema 未配置时拒绝启动，且报错点名具体键")
    void rejectsWhenRequiredFieldsMissing() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> verifier(emptyConfig()).run(null));
        assertTrue(ex.getMessage().contains("5"), "应报告 5 项缺失，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("目标库被标为只读时拒绝启动")
    void rejectsWhenResearchIsReadonly() {
        DataSourceProperties ds = emptyConfig();
        ds.getResearch().setReadonly(true);
        assertThrows(IllegalStateException.class, () -> verifier(ds).run(null));
    }

    @Test
    @DisplayName("源库被标为可写时拒绝启动——这是最危险的一种配错")
    void rejectsWhenSourceIsWritable() {
        DataSourceProperties ds = emptyConfig();
        ds.getIcu().setReadonly(false);
        assertThrows(IllegalStateException.class, () -> verifier(ds).run(null));
    }

    @Test
    @DisplayName("样例占位符未替换时拒绝启动")
    void rejectsUnreplacedPlaceholders() {
        DataSourceProperties ds = emptyConfig();
        // 其他必填项补齐，只留占位符问题，确保失败的确实是占位符这条规则
        ds.getIcu().setUrl("jdbc:dm://<ICU_HOST>:<ICU_PORT>");
        ds.getDoctor().setUrl("jdbc:dm://host:34567");
        ds.getResearch().setUrl("jdbc:dm://host:34567");
        ds.getIcu().setSchema("zing_icu_db_prod");
        ds.getDoctor().setSchema("zing_doctor_db_prod");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> verifier(ds).run(null));
        assertTrue(ex.getMessage().contains("占位符"), "应提示占位符未替换，实际: " + ex.getMessage());
    }
}
