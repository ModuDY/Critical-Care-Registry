package com.ccr.web;

/**
 * 运行期方言持有者。
 * <p>
 * 启动自检判定出方言后写入这里，供设置页展示「当前连的是哪种库」。
 * 未判定前为 {@code unknown}，不猜测。
 */
public final class RuntimeDialect {

    private static volatile String current = "unknown";

    private RuntimeDialect() {
    }

    public static void set(String dialect) {
        if (dialect != null && !dialect.isBlank()) {
            current = dialect;
        }
    }

    public static String current() {
        return current;
    }
}
