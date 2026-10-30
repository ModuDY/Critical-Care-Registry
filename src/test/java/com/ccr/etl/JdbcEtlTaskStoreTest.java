package com.ccr.etl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 守住防重入的 SQL 不变量。
 * <p>
 * 这些断言看起来"只是在检查字符串"，但它们守的是真实故障：
 * 把 {@code AND run_status='ready'} 从领取语句里删掉，代码照样编译、单线程测照样通过，
 * 只会在并发下偶发同一任务被执行两次——而这正是方案 §660 明令禁止的。
 * <p>
 * 真正的并发行为需要连库验证，当前目标 schema 尚未创建（T1.1 阻塞），此处不伪造结果。
 */
class JdbcEtlTaskStoreTest {

    @Test
    @DisplayName("领取必须是 CAS：带 run_status='ready' 条件与 id 定位")
    void claimIsCompareAndSet() {
        String sql = JdbcEtlTaskStore.SQL_CLAIM_CAS;

        assertTrue(sql.contains("run_status = 'ready'"),
                "领取语句必须带 run_status='ready' 条件，否则两个线程会同时抢到同一任务");
        assertTrue(sql.contains("WHERE id = ?"), "必须以 id 定位单行");
        assertTrue(sql.contains("attempt_count = attempt_count + 1"), "领取时自增尝试次数");
        assertTrue(sql.contains("lease_owner = ?"), "领取时必须写入持有者");
        assertTrue(sql.contains("lease_expire_time = ?"), "领取时必须写入租约到期时间");
    }

    @Test
    @DisplayName("回写结果必须校验租约持有者，阻止僵尸进程覆盖")
    void resultWriteChecksLeaseOwner() {
        assertTrue(JdbcEtlTaskStore.SQL_MARK_SUCCESS.contains("lease_owner = ?"),
                "成功回写必须校验 lease_owner：租约被回收后原进程不许再改状态");
        assertTrue(JdbcEtlTaskStore.SQL_MARK_SUCCESS.contains("run_status = 'running'"),
                "只能从 running 转为 success");

        assertTrue(JdbcEtlTaskStore.SQL_MARK_FAILED.contains("lease_owner = ?"));
        assertTrue(JdbcEtlTaskStore.SQL_MARK_FAILED.contains("run_status = 'running'"));
        assertTrue(JdbcEtlTaskStore.SQL_MARK_FAILED.contains("last_error = ?"));
    }

    @Test
    @DisplayName("回收只处理 running 且租约确实已过期，不碰 success/failed")
    void reclaimOnlyExpiredRunning() {
        String sql = JdbcEtlTaskStore.SQL_RECLAIM_EXPIRED;

        assertTrue(sql.contains("run_status = 'running'"),
                "回收对象必须限定为 running，否则会把已成功的任务重新执行");
        assertTrue(sql.contains("lease_expire_time IS NOT NULL"),
                "租约为空说明不是抢占态，不应被当作过期处理");
        assertTrue(sql.contains("lease_expire_time < ?"), "必须以当前时间为界判定过期");
        assertTrue(sql.contains("run_status = 'ready'"), "回收后置回 ready");
    }

    @Test
    @DisplayName("登记任务默认 ready、尝试次数 0、未删除")
    void enqueueDefaultsToReady() {
        String sql = JdbcEtlTaskStore.SQL_ENQUEUE;

        assertTrue(sql.contains("'ready'"));
        assertTrue(sql.contains("attempt_count"), "应显式写入尝试次数初值");
        assertTrue(sql.contains("del_flag"), "登记时需写入删除标记初值");
    }

    @Test
    @DisplayName("last_error 截断到列宽——超长会让 UPDATE 失败，任务永远卡在 running")
    void truncatesLastError() {
        String longMsg = "x".repeat(JdbcEtlTaskStore.LAST_ERROR_MAX + 500);

        String cut = JdbcEtlTaskStore.truncate(longMsg, JdbcEtlTaskStore.LAST_ERROR_MAX);

        assertEquals(JdbcEtlTaskStore.LAST_ERROR_MAX, cut.length());
        assertEquals("短消息", JdbcEtlTaskStore.truncate("短消息", 100));
        assertNull(JdbcEtlTaskStore.truncate(null, 100));
    }

    /**
     * SQL 常量里不得出现具体的 schema 名。
     * <p>
     * README 铁律 1：代码与镜像内不允许出现医院名、IP、schema 名。
     * 这里守的具体故障是：把 {@code ICU_STG} 写死后，换一家医院改了
     * {@code datasources.research.schemas.stg}，所有 ETL 队列操作都会以
     * 「表不存在」失败——而 ETL 夜间运行，要到第二天早上才被发现。
     */
    @Test
    @DisplayName("SQL 常量不得写死 schema 名，必须走占位符")
    void sqlTemplatesCarryNoSchemaName() {
        String[] templates = {
                JdbcEtlTaskStore.SQL_NEXT_READY_ID,
                JdbcEtlTaskStore.SQL_CLAIM_CAS,
                JdbcEtlTaskStore.SQL_FIND_BY_ID,
                JdbcEtlTaskStore.SQL_RECLAIM_EXPIRED,
                JdbcEtlTaskStore.SQL_MARK_SUCCESS,
                JdbcEtlTaskStore.SQL_MARK_FAILED,
                JdbcEtlTaskStore.SQL_ENQUEUE,
        };

        for (String sql : templates) {
            assertFalse(sql.contains("ICU_STG"),
                    "SQL 常量写死了 ICU_STG，换医院改配置后会以「表不存在」失败：" + sql);
            assertTrue(sql.contains("{schema}"),
                    "SQL 常量应带 {schema} 占位符，由构造时按配置填入：" + sql);
        }
    }

    @Test
    @DisplayName("占位符按配置替换，换一家医院的 schema 名也能用")
    void bindUsesConfiguredSchema() {
        String bound = JdbcEtlTaskStore.bind("ccr_stg_x", JdbcEtlTaskStore.SQL_ENQUEUE);

        assertTrue(bound.contains("INTO ccr_stg_x.job_etl_task"), bound);
        assertFalse(bound.contains("{schema}"), "占位符必须被完全替换掉：" + bound);
    }
}
