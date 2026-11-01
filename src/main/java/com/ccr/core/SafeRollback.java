package com.ccr.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 回滚辅助：绝不让「回滚失败」覆盖掉「真正的失败原因」。
 *
 * <p><b>这是实测踩到的坑，不是洁癖。</b>{@code fact_observation} 在 A 院跑了
 * 30 分钟后失败，最终异常是：
 * <pre>
 *   java.sql.SQLException: Connection is closed
 *       at ProxyConnection.rollback(...)
 *       at FactObservationLoader.insertChunkFresh(FactObservationLoader.java:282)
 * </pre>
 * 而第 282 行正是 {@code catch (...) { c.rollback(); throw e; }}。
 * 真正的失败（连接被服务端切断，或写超时）在 {@code rollback()} 那一行
 * 被第二个异常顶掉了——栈里只剩「回滚时说连接已关」，
 * 与「写数据时连接断了」是两件事，但日志上完全看不出区别。
 *
 * <p>这种「异常二次失败掩盖主因」在批量装载里必现：连接断掉的那一刻，
 * 回滚同样会失败。所以回滚必须当成「尽力而为」的动作，
 * 失败只作为 suppressed 挂在原异常上。
 */
final class SafeRollback {

    private static final Logger log = LoggerFactory.getLogger(SafeRollback.class);

    private SafeRollback() {
    }

    /**
     * 尝试回滚，失败则把回滚异常挂到原异常的 suppressed 上。
     *
     * @param c       事务连接（可能已经断开）
     * @param cause   正在向上抛出的原始异常，本方法不替换它
     */
    static void attempt(Connection c, Throwable cause) {
        try {
            c.rollback();
        } catch (SQLException | RuntimeException rollbackFailure) {
            // 不抛出：调用方要抛的是 cause，不是这个
            cause.addSuppressed(rollbackFailure);
            log.warn("回滚失败（已挂到原异常上，不覆盖主因）: {}", rollbackFailure.toString());
        }
    }
}
