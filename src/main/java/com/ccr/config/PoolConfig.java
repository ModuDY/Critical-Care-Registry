package com.ccr.config;

/**
 * 单个数据源的连接池参数。
 * <p>
 * 《工程方案》未规定连接池参数，这里的默认值是按 ETL 的实际并发形态推出来的，
 * 不是照搬 Hikari 的默认值：
 * <ul>
 *   <li><b>源库 4 条</b>：ETL 在单容器内串行执行（{@code etl.concurrency=1}），
 *       同一时刻只有一个抽取线程在跑；4 条足够覆盖「抽取 + 对账 + 偶发人工查询」，
 *       再多只会白占源库的会话数——医院库的会话额度往往是被 DBA 卡死的资源。</li>
 *   <li><b>目标库 8 条</b>：同时承载 ETL 写入与页面查询，读写混用需要留余量。</li>
 *   <li><b>超时 10s</b>：不用 Hikari 默认的 30s。启动自检要快速失败，
 *       30 秒的等待会让「库不可达」在容器日志里表现得像「服务卡死了」。</li>
 * </ul>
 * 参数可按部署环境在 {@code datasources.<name>.pool.*} 覆盖。
 */
public class PoolConfig {

    /** 最大连接数 */
    private int maxSize = 4;

    /** 最小空闲连接数；源库只读，留 1 条常驻即可，避免空闲期反复建连 */
    private int minIdle = 1;

    /** 取连接超时（毫秒）。失败要快，否则启动期问题会被误读为卡死 */
    private long connectionTimeoutMs = 10_000L;

    public PoolConfig() {
    }

    public PoolConfig(int maxSize) {
        this.maxSize = maxSize;
    }

    public int getMaxSize() { return maxSize; }
    public void setMaxSize(int maxSize) { this.maxSize = maxSize; }

    public int getMinIdle() { return minIdle; }
    public void setMinIdle(int minIdle) { this.minIdle = minIdle; }

    public long getConnectionTimeoutMs() { return connectionTimeoutMs; }
    public void setConnectionTimeoutMs(long connectionTimeoutMs) { this.connectionTimeoutMs = connectionTimeoutMs; }
}
