package com.ccr.etl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 批号（{@code load_batch}）作为水位线类型的比较口径。
 *
 * <p><b>为什么这个比较必须是字典序、且必须与 SQL 一致：</b>
 * 消费水位线的唯一用途是当下一次 {@code WHERE load_batch > ?} 的下界。
 * Java 侧若为了实现「更严谨」而把 {@code 20261209} 解析成日期再比，
 * 遇到手工批号 {@code full-20261101} 就解析失败；若解析失败后退回字符串比较，
 * 又与「定长 yyyyMMdd 的字典序等于时间序」这一前提脱钩。
 * 两侧口径不一致会让边界落在不同位置 —— 这就是丢数据。
 *
 * <p>因此这里钉死：<b>Java 的 compare 与数据库的字符串比较结果完全一致</b>。
 */
class LoadBatchCompareTest {

    private static final String T = EtlWatermark.TYPE_LOAD_BATCH;

    @Test
    @DisplayName("定长日期批号：字典序即时间序")
    void dateBatchesOrderChronologically() throws SQLException {
        assertTrue(EtlWatermark.compare(T, "20261208", "20261209") < 0);
        assertTrue(EtlWatermark.compare(T, "20261209", "20261210") < 0);
        // 跨年、跨月都要成立（定长补零是前提）
        assertTrue(EtlWatermark.compare(T, "20251231", "20260101") < 0);
        assertTrue(EtlWatermark.compare(T, "20260131", "20260201") < 0);
        assertEquals(0, EtlWatermark.compare(T, "20261209", "20261209"));
    }

    @Test
    @DisplayName("手工批号 full-* / prod-* 字典序大于日期批号，不会被当成旧批跳过")
    void manualBatchesSortAfterDateBatches() throws SQLException {
        // 这是既有约定（见 JdbcEtlTaskStore.SQL_SKIP_STALE 注释：
        // 手工全量批字典序更大、不会被误跳）。新增的水位线类型不能破坏它。
        assertTrue(EtlWatermark.compare(T, "full-20261101", "20261210") > 0);
        assertTrue(EtlWatermark.compare(T, "prod-20261101", "20261210") > 0);
    }

    @Test
    @DisplayName("空串小于任何批号 —— 「不限下界」靠这个语义成立")
    void emptyStringIsSmallest() throws SQLException {
        assertTrue(EtlWatermark.compare(T, "", "20261208") < 0);
        assertTrue(EtlWatermark.compare(T, "", "full-20261101") < 0);
    }

    @Test
    @DisplayName("空值必须抛异常，不能被当成 0 或空串")
    void nullIsRejected() {
        assertThrows(SQLException.class, () -> EtlWatermark.compare(T, null, "20261209"));
        assertThrows(SQLException.class, () -> EtlWatermark.compare(T, "20261209", null));
    }

    @Test
    @DisplayName("不能回落到时间解析：批号不是 Timestamp，会抛「无法按 load_batch 解析」")
    void doesNotFallThroughToTimestampParsing() {
        // 若 load_batch 分支没写、落到默认的时间戳解析，20261208 会抛异常。
        // 这个用例的存在是防止有人删掉 compare 里的 load_batch 分支。
        assertDoesNotThrow(() -> EtlWatermark.compare(T, "20261208", "20261209"));
    }
}
