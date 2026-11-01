package com.ccr.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 批号归一化的回归测试。
 *
 * <p><b>它防的是一类「数据在、但永远取不到」的静默故障。</b>实测过程：
 * 补抽 A 院肌酐片时，调用方手工把批号拼成 {@code lis-verify-20261101@s2}，
 * 而 {@code StgExtractor} 又按单元素映射的下标加了一层，最终落库是
 * {@code lis-verify-20261101@s2@s0}。
 *
 * <p>原来的 {@code baseBatch()} 只截到第一个 {@code @}，得到
 * {@code lis-verify-20261101}，拼出的匹配条件是
 * {@code = 'lis-verify-20261101'} 或 {@code LIKE 'lis-verify-20261101@s_'}，
 * <b>两者都匹配不到 {@code ...@s2@s0}</b>。
 *
 * <p>后果：41 万行肌酐抽进了 STG、字典也补好了，但 {@code fact_lab} 一行都取不到。
 * 对账仍然平衡（源 0 = 入仓 0），没有任何报错；
 * 唯一可见的症状是「KDIGO 6,623 个停留全部缺肌酐」。
 */
class FactLabBatchNormalizeTest {

    @Test
    @DisplayName("无后缀时原样返回")
    void plainBatch() {
        assertEquals("lis-verify-20261101", FactLabLoader.baseBatch("lis-verify-20261101"));
    }

    @Test
    @DisplayName("单层分片后缀被剥掉")
    void singleSuffix() {
        assertEquals("lis-verify-20261101", FactLabLoader.baseBatch("lis-verify-20261101@s0"));
        assertEquals("lis-verify-20261101", FactLabLoader.baseBatch("lis-verify-20261101@s2"));
    }

    @Test
    @DisplayName("双层分片后缀也被完全剥掉——这正是踩过的坑")
    void doubleSuffix() {
        assertEquals("lis-verify-20261101",
                FactLabLoader.baseBatch("lis-verify-20261101@s2@s0"),
                "只截第一个 @ 会漏掉这批数据：41 万行肌酐抽进来了却装不进 fact_lab，"
                        + "而对账显示 0 = 0 通过");
    }

    @Test
    @DisplayName("批号本身含 @ 但不是分片后缀时，不误剥")
    void batchWithAtNotSuffix() {
        assertEquals("full@2026", FactLabLoader.baseBatch("full@2026"),
                "结尾不是 s<数字> 说明 @ 是批号本身的一部分，不能当成后缀剥掉");
    }

    @Test
    @DisplayName("空值返回空，不抛异常")
    void nullBatch() {
        assertEquals(null, FactLabLoader.baseBatch(null));
    }
}
