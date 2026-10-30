package com.ccr.extract;

/**
 * 一张源表的分类结论。
 * <p>
 * 必须带 {@code reason}：方案 §6.1 要求「每批对账，无法解释的差异不得通过」。
 * 当某张表没有进入数据集时，运维要能直接答出「它为什么不进来」，
 * 而不是靠人重新读一遍分类规则。
 *
 * @param table    源表名
 * @param category 分类
 * @param mode     抽取通道
 * @param reason   判定依据
 */
public record Classification(String table, TableCategory category, ExtractionMode mode,
                             String reason) {

    public boolean excluded() {
        return mode.excluded();
    }
}
