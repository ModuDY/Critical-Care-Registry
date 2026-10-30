package com.ccr.dq;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * DQ 执行参数（方案 §6.2）。
 */
@ConfigurationProperties(prefix = "dq")
public class DqProperties {

    /**
     * 入科前容忍小时数。
     * <p>
     * 默认 6：急诊检验常在入 ICU 前完成，这是正常流程。
     * 设为 0 会把这类数据全判成异常，指标随即失去参考价值。
     */
    private int obsBeforeHours = 6;

    /**
     * 出科后容忍小时数。
     * <p>
     * 默认 24：出科后补录是常见做法，且跨越一个夜班。
     */
    private int obsAfterHours = 24;

    /**
     * 某项检查命中数超过此阈值视为需要关注（仅提示，不升级为阻断）。
     * <p>
     * 0 表示不做阈值提示。
     */
    private long warnThreshold = 0;

    public int getObsBeforeHours() { return obsBeforeHours; }
    public void setObsBeforeHours(int obsBeforeHours) { this.obsBeforeHours = obsBeforeHours; }

    public int getObsAfterHours() { return obsAfterHours; }
    public void setObsAfterHours(int obsAfterHours) { this.obsAfterHours = obsAfterHours; }

    public long getWarnThreshold() { return warnThreshold; }
    public void setWarnThreshold(long warnThreshold) { this.warnThreshold = warnThreshold; }

    /** 渲染 DQ 模板所需的占位符 */
    public java.util.Map<String, String> templateVars() {
        return java.util.Map.of(
                "hours_before", String.valueOf(obsBeforeHours),
                "hours_after", String.valueOf(obsAfterHours));
    }

    public List<String> validate() {
        List<String> errors = new ArrayList<>();
        if (obsBeforeHours < 0) {
            errors.add("dq.obsBeforeHours=" + obsBeforeHours + "，不能为负");
        }
        if (obsAfterHours < 0) {
            errors.add("dq.obsAfterHours=" + obsAfterHours + "，不能为负");
        }
        if (obsBeforeHours > 72) {
            // 容忍窗口大于 3 天时，"窗外"检查几乎永不命中，等于关掉了这条
            errors.add("dq.obsBeforeHours=" + obsBeforeHours
                    + "，超过 72 小时会让时间窗检查基本失效（请确认是否本意）");
        }
        if (obsAfterHours > 72) {
            errors.add("dq.obsAfterHours=" + obsAfterHours
                    + "，超过 72 小时会让时间窗检查基本失效（请确认是否本意）");
        }
        if (warnThreshold < 0) {
            errors.add("dq.warnThreshold=" + warnThreshold + "，不能为负");
        }
        return errors;
    }
}
