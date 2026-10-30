package com.ccr.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * ETL 运行参数（方案 §3.5「单容器形态约束」）。
 * <p>
 * 在此之前 {@code application.yml} 里已存在 {@code etl:} 段却没有任何类绑定它——
 * 改配置不会生效，也无法校验。这里补上绑定与校验。
 */
@ConfigurationProperties(prefix = "etl")
public class EtlProperties {

    /**
     * ETL 线程池并发。
     * <p>
     * <b>固定为 1</b>：单容器部署下 ETL 与 Web 争同一份 CPU/内存（方案 §658 约束 2）。
     * 并发调大会让夜间抽取把页面拖到打不开，而这段时间恰好是护士交接班查数据的时候。
     * 真要并发，前提是先改成 ETL 与 Web 分离部署。
     */
    private int concurrency = 1;

    /** 单批行数上限。大结果集必须分页/游标，不许一次性 load（方案 §661） */
    private int batchSize = 50_000;

    private Window window = new Window();

    public int getConcurrency() { return concurrency; }
    public void setConcurrency(int concurrency) { this.concurrency = concurrency; }

    public int getBatchSize() { return batchSize; }
    public void setBatchSize(int batchSize) { this.batchSize = batchSize; }

    public Window getWindow() { return window; }
    public void setWindow(Window window) { this.window = window; }

    /**
     * 启动期校验。返回空列表表示通过。
     * <p>
     * 放在启动期而不是首次跑 ETL 时：配置错误要在部署当天就暴露，
     * 而不是等到半夜任务静默不跑、第二天发现数据没更新。
     */
    public List<String> validate() {
        List<String> errors = new ArrayList<>();

        if (concurrency != 1) {
            errors.add("etl.concurrency=" + concurrency
                    + "，单容器部署下必须为 1（方案 §658：ETL 与 Web 争 CPU/内存）");
        }
        if (batchSize <= 0) {
            errors.add("etl.batchSize=" + batchSize + "，必须大于 0");
        }

        errors.addAll(window.validate());

        return errors;
    }

    /** 夜间执行窗口 */
    public static class Window {

        private String start = "01:00";
        private String end = "06:00";

        public String getStart() { return start; }
        public void setStart(String start) { this.start = start; }
        public String getEnd() { return end; }
        public void setEnd(String end) { this.end = end; }

        /** 解析起点，格式 HH:mm */
        public LocalTime startTime() {
            return parse(start, "etl.window.start");
        }

        /** 解析终点，格式 HH:mm */
        public LocalTime endTime() {
            return parse(end, "etl.window.end");
        }

        /**
         * 给定时刻是否落在窗口内。
         * <p>
         * 必须处理<b>跨零点</b>：运维完全可能配 23:00–02:00。
         * 那种情况下 {@code t >= start && t < end} 恒为 false，
         * 任务永远不跑，而且日志上看不出任何异常——这是最难查的一类配置事故。
         */
        public boolean contains(LocalTime t) {
            LocalTime s = startTime();
            LocalTime e = endTime();
            if (s.equals(e)) {
                return true; // 起止相同视为全天，避免配置成 00:00–00:00 后完全停摆
            }
            if (s.isBefore(e)) {
                return !t.isBefore(s) && t.isBefore(e);
            }
            // 跨零点：23:00–02:00 同时包含 23:30 与 01:30
            return !t.isBefore(s) || t.isBefore(e);
        }

        public List<String> validate() {
            List<String> errors = new ArrayList<>();
            try {
                startTime();
            } catch (IllegalArgumentException e) {
                errors.add(e.getMessage());
            }
            try {
                endTime();
            } catch (IllegalArgumentException e) {
                errors.add(e.getMessage());
            }
            return errors;
        }

        private LocalTime parse(String v, String key) {
            if (v == null || v.isBlank()) {
                throw new IllegalArgumentException(key + " 未配置（格式 HH:mm）");
            }
            try {
                return LocalTime.parse(v.trim());
            } catch (DateTimeParseException e) {
                // 拦的是 "1点" / "01-00" / "1:00"(缺前导零) 这类写法：
                // 它们在 YAML 里都像模像样，但解析不出来，且不校验就只能在半夜静默不跑。
                throw new IllegalArgumentException(
                        key + "=\"" + v + "\" 不是合法时刻，格式应为 HH:mm（如 01:00）");
            }
        }
    }
}
