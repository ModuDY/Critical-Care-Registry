package com.ccr.etl.stg;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 分片批号语义（{@link StgExtractor#shardBatch}）。
 *
 * <p><b>守的是一个真机上踩过的数据覆盖事故。</b>LIS 按三个 {@code lis_item_code}
 * 分三片抽，每片执行前会「清理本批」再插入。批号若不含分片序号，
 * 第二片的清理会把第一片刚搬进来的行删掉——最后只留下一片的数据，
 * 而对账报的是「入仓比源多 N 行，疑似重复写入」，指向完全错误的方向。
 *
 * <p>本轮实际发生的是另一面：调用方逐片各传一个「单分片映射」，
 * 每次 {@code shardIndex} 恒为 0，三片全落在 {@code @s0} 上，
 * 于是三片互相覆盖，对账报「入仓比源多 3131 / 1653 / 2075 行」。
 * 因此这里同时钉住两件事：后缀必须随序号变化，且不含分片时批号不被改写。
 */
class StgShardBatchTest {

    @Test
    @DisplayName("不分片时批号原样返回——既有数据与对账记录不受影响")
    void noShardKeepsBatch() {
        assertEquals("full-20261101", StgExtractor.shardBatch("full-20261101", -1),
                "不分片却改写批号，会让历史批次的幂等清理找不到自己那批数据");
    }

    @Test
    @DisplayName("三片必须得到三个不同批号，否则后一片会删掉前一片的数据")
    void shardsGetDistinctBatches() {
        String s0 = StgExtractor.shardBatch("b", 0);
        String s1 = StgExtractor.shardBatch("b", 1);
        String s2 = StgExtractor.shardBatch("b", 2);

        assertEquals("b@s0", s0);
        assertEquals("b@s1", s1);
        assertEquals("b@s2", s2);
        assertEquals(3, java.util.Set.of(s0, s1, s2).size(),
                "三片批号必须互不相同——相同就意味着一片的清理会删掉另一片的数据");
    }

    @Test
    @DisplayName("分片批号必须以原批号为前缀——按批号前缀清理/统计才能覆盖全部片")
    void shardBatchKeepsPrefix() {
        for (int i = 0; i < 3; i++) {
            assertTrue(StgExtractor.shardBatch("full-20261101", i).startsWith("full-20261101"),
                    "分片批号丢了原批号前缀，就无法按批次整体统计本次抽取");
        }
    }
}
