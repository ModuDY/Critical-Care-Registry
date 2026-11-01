package com.ccr.core;

import java.util.List;
import java.util.Map;

/**
 * 出量方向（{@code io_type='o'}）的映射器。
 *
 * <p>唯一职责：把「出量白名单」（尿量 {@code ii_nl}、引流 {@code tube_*}、
 * 超滤 {@code ii_cll} 等）注入共享映射逻辑，并在对账原因里标注「出量」。
 * 方向分流的完整说明见 {@link FactIoMapper} 类注释。
 */
public class FactOutputMapper extends FactIoMapper {

    public FactOutputMapper(Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId,
                            Map<String, Long> itemIdsByCode, String loadBatch) {
        super(staysByPatientId, itemIdsByCode, loadBatch);
    }

    @Override
    String directionLabel() {
        return "出量";
    }
}
