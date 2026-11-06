package com.ccr.etl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 分片水位线键（{@link EtlWatermark#shardKey}）。
 *
 * <p><b>守的是一个「跑起来全绿、但会慢慢丢数据」的缺陷。</b>
 *
 * <p>LIS 通道按三个 {@code lis_item_code} 切成 s0/s1/s2，三片的
 * {@code check_time} 分布区间完全不同。而水位线的键原本只有
 * {@code (task_code, src_table)}——三片共用同一条：
 *
 * <pre>
 * s0 首跑：搬 0 行，把水位线推到 s0 区间内的 MAX(check_time)
 * s1 再跑：read 已非 null → 从 s0 的 MAX 之后开始
 *         → (s0max, s1max] 这段【历史】被当增量搬入（重复入库）
 * s2 同理
 * </pre>
 *
 * <p>更糟的是 {@link EtlWatermark#advance} 只前进不后退，于是 s1/s2 之后
 * 写入的、时间戳落在已越过区间的<b>补录行</b>会被永久跳过，
 * 而对账按「区间内是否齐了」计算仍然通过——没有任何告警。
 * 丢的是补录检验行 → {@code fact_lab} → KDIGO / SOFA 输入。
 *
 * <p>因此这里钉住：分片键必须互不相同、必须保留原表名为前缀、
 * 且<b>不分片时与旧行为逐字节一致</b>（否则已上线的不分片通道会被误改）。
 */
class EtlWatermarkShardKeyTest {

    @Test
    @DisplayName("不分片时键就是源表名——已上线的不分片通道行为不得改变")
    void noShardKeepsSrcTable() {
        assertEquals("observe_module_item_record",
                EtlWatermark.shardKey("observe_module_item_record", -1),
                "不分片却改写键，会让存量装好的水位线全部读不到，退化成全量重搬");
    }

    @Test
    @DisplayName("三片必须得到三个不同的键，否则先跑完的那片会污染其余两片的起点")
    void shardsGetDistinctKeys() {
        String k0 = EtlWatermark.shardKey("patient_info_lis_item", 0);
        String k1 = EtlWatermark.shardKey("patient_info_lis_item", 1);
        String k2 = EtlWatermark.shardKey("patient_info_lis_item", 2);

        assertEquals("patient_info_lis_item@s0", k0);
        assertEquals("patient_info_lis_item@s1", k1);
        assertEquals("patient_info_lis_item@s2", k2);
        assertEquals(3, java.util.Set.of(k0, k1, k2).size(),
                "三片键必须互不相同——相同就意味着一片推进的水位线会成为另一片的起点");
    }

    @Test
    @DisplayName("分片键以原表名为前缀——运维按表名排查时仍能一眼看出是哪张表")
    void shardKeyKeepsPrefix() {
        for (int i = 0; i < 3; i++) {
            assertTrue(EtlWatermark.shardKey("patient_info_lis_item", i)
                            .startsWith("patient_info_lis_item"),
                    "分片键丢了原表名前缀，就从任务表反查不出它对应哪张源表");
        }
    }

    @Test
    @DisplayName("分片键不得与任何不分片的源表名相同——否则会读到别人的水位线")
    void shardKeyNeverCollidesWithPlainTable() {
        String plain = "patient_info_lis_item";
        for (int i = 0; i < 3; i++) {
            assertNotEquals(plain, EtlWatermark.shardKey(plain, i),
                    "分片键与不分片表名相同时，两条通道会互相覆盖水位线");
        }
    }

    @Test
    @DisplayName("分隔符不含空格与引号——它会原样写进 SQL 参数与日志")
    void separatorIsPlain() {
        assertTrue(EtlWatermark.SHARD_SEP.startsWith("@"),
                "分隔符应可辨识（@ 让日志里一眼看出这是分片键）");
        assertFalse(EtlWatermark.SHARD_SEP.isBlank());
        assertFalse(EtlWatermark.SHARD_SEP.contains(" "),
                "含空格的分隔符在日志与 SQL 里容易被误读");
    }
}
