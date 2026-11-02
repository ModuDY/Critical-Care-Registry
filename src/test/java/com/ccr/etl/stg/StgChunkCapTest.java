package com.ccr.etl.stg;

import com.ccr.config.DataSourceProperties;
import com.ccr.config.EtlProperties;
import com.ccr.db.DataSourceRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 守住 {@code etl.batch-size} → STG 单批上限的语义（本轮新增）。
 *
 * <p><b>为什么这组用例必须存在：</b>这个配置项此前<b>写了但完全不生效</b>——
 * {@link StgExtractor} 只认 {@code mapping.chunkSize()}，{@code etl.batch-size}
 * 只有校验和启动自检在读取。运维把 50000 改成 5000 想减轻源库压力，
 * 实际一行都没少。而「看起来生效其实没有」的配置比它不存在更危险：
 * 人会据此认为「我已经调小了，可以放心跑」，于是不再回避临床高峰。
 *
 * <p>语义是<b>上限</b>（{@code min}）而不是<b>覆盖</b>，这一点尤其要钉住：
 * 若覆盖，LIS 表会从已实测安全的 5,000 被抬回 50,000
 * （实测该表 5 万/批必 {@code Socket error}），症状是「跑一半断开」，
 * 而排查者通常不会想到是「调大全局批量」导致的。
 */
class StgChunkCapTest {

    private static StgExtractor extractorWith(int batchSize) {
        DataSourceProperties props = new DataSourceProperties();
        props.getIcu().setUrl("jdbc:mariadb://localhost:3306/x");
        props.getIcu().setSchema("src_db");
        props.getResearch().getSchemas().setStg("stg_db");
        EtlProperties etl = new EtlProperties();
        etl.setBatchSize(batchSize);
        return StgExtractor.from(props, new DataSourceRegistry(props), etl);
    }

    /** 读私有字段，确认配置确实被接上（而不是构造完就被丢掉） */
    private static int maxChunkOf(StgExtractor ex) {
        Integer v = ReflectionTestUtils.getField(ex, "maxChunk") instanceof Integer i ? i : null;
        return v == null ? -1 : v;
    }

    @Test
    @DisplayName("etl.batch-size 应被接入抽取器，且沿用配置值")
    void wiredFromConfig() {
        assertEquals(5_000, maxChunkOf(extractorWith(5_000)));
        assertEquals(50_000, maxChunkOf(extractorWith(50_000)));
    }

    @Test
    @DisplayName("全局值只能往下压：调小时 LIS 跟随变小，普通表也变小")
    void capsDownward() {
        StgExtractor ex = extractorWith(1_000);
        // 普通表（表级 50,000）被压到 1,000
        assertEquals(1_000, effectiveChunk(ex, StgMappings.observe()));
        // LIS 表级已是 5,000，同样被压到 1,000
        assertEquals(1_000, effectiveChunk(ex, StgMappings.lis(StgMappings.LIS_SOFA_CODES)));
    }

    @Test
    @DisplayName("全局值不得把 LIS 抬回 50000：覆盖语义会让已知超时的批量复活")
    void neverRaisesLisChunk() {
        StgExtractor ex = extractorWith(100_000);
        // LIS 保持表级的 5,000（实测安全的那个值），不被全局 100,000 抬高
        assertEquals(StgMappings.lis(StgMappings.LIS_SOFA_CODES).chunkSize(),
                effectiveChunk(ex, StgMappings.lis(StgMappings.LIS_SOFA_CODES)));
        // 普通表同样保持表级 50,000：min 语义下全局值调大不会抬高任何表。
        // 这正是「上限」应有的表现——想加速只能改表级 chunkSize 并重新实测，
        // 不存在「改个全局数字就更快」的路径。
        assertEquals(StgMappings.observe().chunkSize(), effectiveChunk(ex, StgMappings.observe()));
    }

    @Test
    @DisplayName("非法批量（0 或负数）应在设置时就报错，而不是等到抽取时才炸")
    void rejectsNonPositive() {
        StgExtractor ex = extractorWith(50_000);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ex.setMaxChunk(0));
        assertTrue(e.getMessage().contains("必须大于 0"));
        assertThrows(IllegalArgumentException.class, () -> ex.setMaxChunk(-1));
    }

    /** 通过反射调用私有 effectiveChunk，避免为了测试把方法改成 public */
    private static int effectiveChunk(StgExtractor ex, StgMapping mapping) {
        return ReflectionTestUtils.invokeMethod(ex, "effectiveChunk", mapping);
    }
}
