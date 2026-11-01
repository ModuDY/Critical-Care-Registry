package com.ccr.core;

import java.util.List;
import java.util.Map;

/**
 * 入量方向（{@code io_type='i'}）的映射器。
 *
 * <p>唯一职责：把「入量白名单」注入共享映射逻辑，并在对账原因里标注「入量」，
 * 让「这条液体记录为什么没进 fact_input」可读。方向分流的完整说明见
 * {@link FactIoMapper} 类注释。
 */
public class FactInputMapper extends FactIoMapper {

    public FactInputMapper(Map<Long, List<FactScoreMapper.StayWindow>> staysByPatientId,
                           Map<String, Long> itemIdsByCode, String loadBatch) {
        super(staysByPatientId, itemIdsByCode, loadBatch);
    }

    @Override
    String directionLabel() {
        return "入量";
    }
}
