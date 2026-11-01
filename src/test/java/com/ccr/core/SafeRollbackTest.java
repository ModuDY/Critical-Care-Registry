package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 「回滚失败不得覆盖主因」的回归测试。
 *
 * <p><b>实测场景：</b>A 院 {@code fact_observation} 跑了 30 分钟后失败，
 * 最终异常是 {@code Connection is closed}，栈顶是
 * {@code ProxyConnection.rollback(...)} 与
 * {@code FactObservationLoader.insertChunkFresh} 里的 {@code c.rollback()}。
 * 真正的失败原因（写数据时连接被切断）在那一行被第二个异常顶掉了。
 *
 * <p>后果不是「多一条不准确的日志」：批量装载里连接断掉时回滚<b>必然</b>也失败，
 * 于是一整类故障（服务端切断、写超时、网络抖动）在日志里全都长得一模一样，
 * 排查会从「查为什么断连」被误导到「查为什么回滚时连接是关的」。
 */
class SafeRollbackTest {

    @Test
    @DisplayName("回滚成功时不影响原异常")
    void rollbackSuccessKeepsOriginal() throws Exception {
        Connection c = mock(Connection.class);
        SQLException original = new SQLException("写入失败");

        SafeRollback.attempt(c, original);

        verify(c).rollback();
        assertSame(original, original);
        assertEquals(0, original.getSuppressed().length);
    }

    @Test
    @DisplayName("回滚失败时把回滚异常挂为 suppressed，主因保持可见")
    void rollbackFailureIsSuppressed() throws Exception {
        Connection c = mock(Connection.class);
        SQLException original = new SQLException("写数据时连接断开");
        SQLException rollbackFailure = new SQLException("Connection is closed");
        doThrow(rollbackFailure).when(c).rollback();

        // 关键断言：本方法不抛异常，调用方仍抛出 original
        assertDoesNotThrow(() -> SafeRollback.attempt(c, original));

        assertEquals(1, original.getSuppressed().length,
                "回滚异常必须以 suppressed 形式保留，便于排查同时能看到两次失败");
        assertSame(rollbackFailure, original.getSuppressed()[0]);
        assertEquals("写数据时连接断开", original.getMessage(),
                "主因必须仍是写入失败，而不是被替换成回滚失败");
    }

    @Test
    @DisplayName("回滚抛运行时异常也不外泄")
    void runtimeRollbackFailureIsSuppressed() throws Exception {
        Connection c = mock(Connection.class);
        SQLException original = new SQLException("写入失败");
        doThrow(new IllegalStateException("pool 已关闭")).when(c).rollback();

        assertDoesNotThrow(() -> SafeRollback.attempt(c, original));
        assertEquals(1, original.getSuppressed().length);
    }
}
