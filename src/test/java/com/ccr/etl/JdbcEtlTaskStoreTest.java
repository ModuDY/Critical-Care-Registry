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
                JdbcEtlTaskStore.SQL_SKIP_STALE,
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

    /**
     * 领取时只看 {@code MIN(id)} 是一个真实缺陷：队列里残留昨天没跑完的 ready 任务时，
     * 今夜首轮会<b>先把昨天的批号连着跑一遍</b>，当天的新批次排在它们后面。
     * 实测现场某晚开工前积着 {@code ready=19}，全部是昨天的批号。
     */
    @Test
    @DisplayName("领取必须限定最新批次——否则首轮实际是『补跑昨天』而非当天批次")
    void claimRestrictedToLatestBatch() {
        String sql = JdbcEtlTaskStore.SQL_NEXT_READY_ID;

        assertTrue(sql.contains("load_batch"),
                "领取语句完全不看 load_batch，昨天残留的 ready 任务会抢占今天的窗口：" + sql);
        assertTrue(sql.contains("MAX(load_batch)"),
                "应以最新批次为限；不限定批次就失去『当天数据优先』的保证：" + sql);
    }

    /**
     * 「只领最新批」只能保证当天优先，挡不住旧批。
     *
     * <p>当天批次全部落成 success/failed 之后（都不再是 ready），
     * {@code MAX(load_batch)} 就只剩旧批的 ready 行，下一轮 tick 会开始领取旧批。
     * 它们带旧批号，写进事实层后按批号统计会被当成当天数据。
     * 所以必须有一条显式关门的语句。
     */
    @Test
    @DisplayName("旧批必须能显式置 skipped，且原因可查")
    void staleBatchCanBeSkipped() {
        String sql = JdbcEtlTaskStore.SQL_SKIP_STALE;

        assertTrue(sql.contains("'skipped'"), "旧批要置为独立状态 skipped：" + sql);
        assertTrue(sql.contains("run_status = 'ready'"),
                "只能动 ready 行；动 running 会与正在执行的任务抢状态：" + sql);
        // 【2026-12-09 事故后】原因从单一 ? 改为 CASE ... THEN ? ELSE ? END，
        // 断言随之收紧：不但要"写明原因"，还要"按层分开写"。
        assertTrue(sql.contains("last_error = CASE"),
                "跳过必须写明原因，否则运维只能翻日志猜「为什么这批没跑」：" + sql);
        assertTrue(sql.contains("task_code LIKE 'etl!_stg!_%' ESCAPE '!'"),
                "原因必须按 STG / 下游分开：STG 跳过是安全的（水位线不前进、下次重捞），"
                        + "下游跳过会让该批 STG 数据永久搁浅。两类写同一句话，"
                        + "危险的那一半就被藏起来了 —— 现场 24 条 skipped 里 19 条是下游，"
                        + "看起来却与安全的 5 条毫无区别：" + sql);
        assertTrue(sql.contains("del_flag = '0'"), "不得动已软删除的行：" + sql);
    }

    @Test
    @DisplayName("跳过判据必须是『早于当前批』——手工全量批字典序更大，绝不能误跳")
    void skipUsesStrictlyOlderThan() {
        String sql = JdbcEtlTaskStore.SQL_SKIP_STALE;

        assertTrue(sql.contains("load_batch < ?"),
                "判据必须是严格小于当前批。若写成 != 当前批，"
                        + "手工全量批 full-*/prod-*（字典序更大、代表人工显式发起）"
                        + "会被一起跳掉，等于把人工操作静默取消：" + sql);
        assertFalse(sql.contains("load_batch <> ?"), "不得用不等号：" + sql);
        assertFalse(sql.contains("NOT IN"), "不得用 NOT IN 排除式判据：" + sql);
    }

    @Test
    @DisplayName("跳过不改 attempt_count——一次都没执行过，加 1 会被误读成「跑过但失败」")
    void skipDoesNotTouchAttemptCount() {
        String sql = JdbcEtlTaskStore.SQL_SKIP_STALE;

        assertFalse(sql.contains("attempt_count"),
                "attempt_count 记录实际执行次数；skipped 一次都没执行，不该自增：" + sql);
    }

    @Test
    @DisplayName("领取不能只返回多行或依赖排序——候选必须唯一，否则 CAS 会反复打空")
    void candidateIsSingleRow() {
        String sql = JdbcEtlTaskStore.SQL_NEXT_READY_ID;

        // 用聚合而不是 ORDER BY ... LIMIT：LIMIT 是 MySQL/MariaDB 专有，
        // DM 上不可用；本项目两套方言并存，写死 LIMIT 会让 B 院直接报语法错误。
        assertTrue(sql.contains("MIN(id)"),
                "候选必须是单行 id；返回多行会让 claim 拿到错误的任务：" + sql);
        assertFalse(sql.toUpperCase().contains("LIMIT"),
                "LIMIT 是 MySQL 专有语法，DM 上会报错：" + sql);
        assertFalse(sql.toUpperCase().contains("ROW_NUMBER"),
                "窗口函数在 DM 老版本不可靠，统一用聚合保两方言同构：" + sql);
    }

    /**
     * 人工补跑旧批是<b>两个</b>条件共同失效才做得到的事，缺任何一个都补不动，
     * 而两种残缺的表现不同、都极难查：
     * <ol>
     *   <li>只修「领取」不修「清理」：重置后下一次 tick 立刻被重新跳过。
     *       现象是「点重跑，状态又变回 skipped」，看起来像按钮坏了。</li>
     *   <li>只修「清理」不修「领取」：状态稳稳停在 ready、永远不被领取。
     *       现象是「点了重跑，一直显示待执行」，比上一种更安静。</li>
     * </ol>
     * 故必须两条 SQL 同时带标记判据，且用同一个常量。
     */
    @Test
    @DisplayName("人工补跑必须同时豁免『只领最新批』与『旧批自动跳过』")
    void manualRerunIsExemptFromBothGuards() {
        String claim = JdbcEtlTaskStore.SQL_NEXT_READY_ID;
        String skip = JdbcEtlTaskStore.SQL_SKIP_STALE;
        String mark = JdbcEtlTaskStore.MANUAL_RERUN_MARK;

        assertTrue(claim.contains(mark),
                "领取语句没有补跑豁免：人工重置的旧批会被 MAX(load_batch) 挡在候选之外，"
                        + "状态 ready 却永远不被领取：" + claim);
        assertTrue(skip.contains(mark),
                "跳过语句没有补跑豁免：人工重置的旧批会被下一次 tick 立刻重新跳过，"
                        + "补跑永远跑不起来（点了重跑，状态又变回 skipped）：" + skip);
    }

    @Test
    @DisplayName("补跑豁免用 status 列承载，不得放宽 run_status 判据")
    void manualRerunKeepsStatusInvariants() {
        // 豁免用 status 列，绝不能把 run_status 的判断放宽成「skipped 也能领」——
        // 那会让所有被系统主动放弃的旧批任务在下一轮集体复活。
        assertTrue(JdbcEtlTaskStore.SQL_NEXT_READY_ID.contains("run_status = 'ready'"),
                "领取仍必须只认 ready：" + JdbcEtlTaskStore.SQL_NEXT_READY_ID);
        assertTrue(JdbcEtlTaskStore.SQL_SKIP_STALE.contains("run_status = 'ready'"),
                "清理仍必须只动 ready：" + JdbcEtlTaskStore.SQL_SKIP_STALE);
        // 豁免是一次性的：完成回写必须清掉标记，否则该批永久免于清理。
        assertTrue(JdbcEtlTaskStore.SQL_MARK_SUCCESS.contains("status = NULL"),
                "成功回写必须清除补跑标记，否则「放行一次」变成「永久免于清理」："
                        + JdbcEtlTaskStore.SQL_MARK_SUCCESS);
        assertTrue(JdbcEtlTaskStore.SQL_MARK_FAILED.contains("status = NULL"),
                "失败回写同样必须清除标记：" + JdbcEtlTaskStore.SQL_MARK_FAILED);
    }
}
