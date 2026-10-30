package com.ccr.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 部署形态配置（方案 §3.4.3）。 */
@ConfigurationProperties(prefix = "deployment")
public class DeploymentProperties {

    /** colocated（同机，默认）| separated（分机） */
    private Mode mode = Mode.COLOCATED;

    /**
     * 是否跳过数据库相关的启动自检（仅开发/演示用）。
     * <p>
     * <b>默认 false，生产绝不可置 true</b>。存在的理由：目标 schema 尚未创建时，
     * 自检会正确拒绝启动，但这也让「登录→页面」流程无法被测试。
     * 置 true 后服务可在无库状态下启动，日志与设置页会持续显示警告。
     */
    private boolean skipDbChecks = false;

    public Mode getMode() { return mode; }
    public void setMode(Mode mode) { this.mode = mode; }

    public boolean isSkipDbChecks() { return skipDbChecks; }
    public void setSkipDbChecks(boolean skipDbChecks) { this.skipDbChecks = skipDbChecks; }

    public enum Mode {
        /** 科研库与业务库同一实例：跨 schema INSERT ... SELECT，无需同步工具 */
        COLOCATED,
        /** 独立实例：需 DataX / DMHS / Flink CDC */
        SEPARATED
    }
}
